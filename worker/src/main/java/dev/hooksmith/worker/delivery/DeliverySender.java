package dev.hooksmith.worker.delivery;

import dev.hooksmith.core.sign.HmacSigner;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.springframework.stereotype.Component;

/** Performs one signed POST. Contract: SPEC.md §2 and §5.3. */
@Component
public class DeliverySender {

    public static final String HEADER_EVENT_ID = "X-Hooksmith-Event-Id";
    public static final String HEADER_DELIVERY_ID = "X-Hooksmith-Delivery-Id";
    public static final String HEADER_TIMESTAMP = "X-Hooksmith-Timestamp";
    public static final String HEADER_SIGNATURE = "X-Hooksmith-Signature";

    private final HttpClient http;

    public DeliverySender(HttpClient http) {
        this.http = http;
    }

    public Outcome send(String url, String secret, String body, String eventId, String deliveryId,
                        Duration requestTimeout) {
        long timestamp = Instant.now().getEpochSecond();
        String signature = HmacSigner.sign(secret, timestamp, body.getBytes(StandardCharsets.UTF_8));

        HttpRequest request = HttpRequest.newBuilder(URI.create(url))
                .timeout(requestTimeout)
                .header("Content-Type", "application/json")
                .header("User-Agent", "hooksmith/1.0")
                .header(HEADER_EVENT_ID, eventId)
                .header(HEADER_DELIVERY_ID, deliveryId)
                .header(HEADER_TIMESTAMP, Long.toString(timestamp))
                .header(HEADER_SIGNATURE, signature)
                .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
                .build();

        long start = System.nanoTime();
        try {
            CompletableFuture<HttpResponse<Void>> future =
                    http.sendAsync(request, HttpResponse.BodyHandlers.discarding());
            HttpResponse<Void> response = future.get(requestTimeout.toMillis(), TimeUnit.MILLISECONDS);
            long elapsedMs = (System.nanoTime() - start) / 1_000_000;
            int status = response.statusCode();
            if (status >= 200 && status < 300) {
                return new Outcome(true, false, status, null, elapsedMs);
            }
            // 410 Gone is the receiver explicitly saying "stop sending this". Every other
            // non-2xx is retried (SPEC 7), including other 4xx.
            boolean permanent = status == 410;
            return new Outcome(false, permanent, status,
                    permanent ? "HTTP 410 Gone (permanent)" : "HTTP " + status, elapsedMs);
        } catch (java.util.concurrent.TimeoutException e) {
            return failure("HttpTimeoutException: request exceeded " + requestTimeout.toMillis() + " ms", start);
        } catch (java.util.concurrent.ExecutionException e) {
            return failure(describe(e.getCause()), start);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return failure("InterruptedException: send interrupted", start);
        } catch (IllegalArgumentException e) {
            return failure("IllegalArgumentException: " + e.getMessage(), start);
        }
    }

    private Outcome failure(String error, long start) {
        long elapsedMs = (System.nanoTime() - start) / 1_000_000;
        return new Outcome(false, false, null, truncate(error), elapsedMs);
    }

    private static String describe(Throwable t) {
        if (t == null) {
            return "unknown failure";
        }
        if (t instanceof java.net.http.HttpConnectTimeoutException) {
            return "HttpConnectTimeoutException: " + t.getMessage();
        }
        if (t instanceof java.net.http.HttpTimeoutException) {
            return "HttpTimeoutException: " + t.getMessage();
        }
        if (t instanceof java.net.UnknownHostException) {
            return "UnknownHostException: " + t.getMessage();
        }
        if (t instanceof java.net.ConnectException) {
            return "ConnectException: " + t.getMessage();
        }
        if (t instanceof javax.net.ssl.SSLException) {
            return "SSLException: " + t.getMessage();
        }
        if (t instanceof IOException) {
            return "IOException: " + t.getMessage();
        }
        return t.getClass().getSimpleName() + ": " + t.getMessage();
    }

    private static String truncate(String s) {
        return s.length() <= 500 ? s : s.substring(0, 500);
    }

    /**
     * @param success      true for 2xx
     * @param permanent    true only for 410: do not retry, go straight to dead
     * @param httpStatus   response code, or null when no response arrived
     * @param error        classification for failures, null on success
     * @param elapsedMs    wall time of the attempt
     */
    public record Outcome(boolean success, boolean permanent, Integer httpStatus,
                          String error, long elapsedMs) {
    }
}
