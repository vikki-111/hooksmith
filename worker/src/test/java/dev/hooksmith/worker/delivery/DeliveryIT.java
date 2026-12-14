package dev.hooksmith.worker.delivery;

import static org.assertj.core.api.Assertions.assertThat;

import com.sun.net.httpserver.HttpServer;
import dev.hooksmith.core.retry.Backoff;
import dev.hooksmith.core.secret.SecretCipher;
import dev.hooksmith.core.sign.HmacSigner;
import dev.hooksmith.worker.config.WorkerProperties;
import dev.hooksmith.worker.support.PostgresSupport;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class DeliveryIT extends PostgresSupport {

    private static final byte[] KEY = new byte[32];
    private static final String SECRET = "whsec_test_secret";
    private static final String BODY = "{\"id\":\"e1\",\"type\":\"order.shipped\",\"data\":{}}";

    static {
        ThreadLocalRandom.current().nextBytes(KEY);
    }

    private HttpServer server;
    private final Map<String, AtomicInteger> counts = new ConcurrentHashMap<>();
    private DeliveryWorker worker;
    private SecretCipher cipher;

    @BeforeEach
    void setUp() throws IOException {
        truncateAll();
        counts.clear();
        cipher = new SecretCipher(KEY);
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(java.util.concurrent.Executors.newCachedThreadPool());
        server.start();
    }

    @AfterEach
    void tearDown() {
        server.stop(0);
    }

    @Test
    void goodEndpointDeliversOnTheFirstAttemptAndIsNeverRetried() {
        handler("/good", 200, Integer.MAX_VALUE);
        UUID id = registerAndFanOut("/good");

        runWorkerUntilTerminal(id, new WorkerProperties(1, 5, 100, 1_000, 2_000, 7_000, 20_000, 500, 5_000, 2, 5_000));

        assertThat(counts.get("/good").get()).isEqualTo(1);
        Map<String, Object> row = row(id);
        assertThat(row.get("status")).isEqualTo("delivered");
        assertThat(row.get("attempt_count")).isEqualTo(1);
        assertThat(row.get("last_status")).isEqualTo(200);
        assertThat(row.get("delivered_at")).isNotNull();
    }

    @Test
    void flakyEndpointSucceedsOnTheThirdAttempt() {
        handler("/flaky", 500, 2);
        UUID id = registerAndFanOut("/flaky");

        runWorkerUntilTerminal(id, new WorkerProperties(1, 5, 50, 200, 2_000, 7_000, 20_000, 50, 5_000, 2, 5_000));

        assertThat(counts.get("/flaky").get()).isEqualTo(3);
        Map<String, Object> row = row(id);
        assertThat(row.get("status")).isEqualTo("delivered");
        assertThat(row.get("attempt_count")).isEqualTo(3);
        assertThat(row.get("last_status")).isEqualTo(200);
    }

    @Test
    void graveyardEndpointReachesTheCapAndGoesDead() {
        handler("/graveyard", 500, Integer.MAX_VALUE);
        UUID id = registerAndFanOut("/graveyard");

        runWorkerUntilTerminal(id, new WorkerProperties(1, 5, 10, 30, 2_000, 7_000, 20_000, 20, 5_000, 2, 5_000));

        assertThat(counts.get("/graveyard").get()).isEqualTo(5);
        Map<String, Object> row = row(id);
        assertThat(row.get("status")).isEqualTo("dead");
        assertThat(row.get("attempt_count")).isEqualTo(5);
        assertThat(row.get("next_attempt_at")).isNull();

        // Nothing else may be sent once terminal.
        runWorkerUntilTerminal(id, new WorkerProperties(1, 5, 10, 30, 2_000, 7_000, 20_000, 20, 5_000, 2, 5_000));
        assertThat(counts.get("/graveyard").get()).isEqualTo(5);
    }

    @Test
    void connectionRefusedIsRecordedAsAFailureWithoutStatus() throws IOException {
        int deadPort;
        try (java.net.ServerSocket socket = new java.net.ServerSocket(0)) {
            deadPort = socket.getLocalPort();
        }
        UUID eventId = insertEvent("order.shipped", BODY);
        UUID endpointId = UUID.randomUUID();
        jdbc().sql("INSERT INTO endpoints (id, url, secret_enc) VALUES (?, ?, ?)")
                .params(endpointId, "http://127.0.0.1:" + deadPort, cipher.encrypt(SECRET))
                .update();
        UUID id = insertDelivery(eventId, endpointId, "pending", 0, Instant.now().minusSeconds(1), null);

        runWorkerUntilTerminal(id, new WorkerProperties(1, 3, 10, 30, 2_000, 2_000, 20_000, 20, 5_000, 2, 5_000));

        Map<String, Object> row = row(id);
        assertThat(row.get("status")).isEqualTo("dead");
        assertThat(row.get("attempt_count")).isEqualTo(3);
        assertThat(row.get("last_status")).isNull();
        assertThat((String) row.get("last_error")).contains("ConnectException");
    }

    @Test
    void receiverSeesAValidSignatureAndStableIdentity() {
        AtomicInteger verified = new AtomicInteger();
        server.createContext("/verify", exchange -> {
            String ts = exchange.getRequestHeaders().getFirst(DeliverySender.HEADER_TIMESTAMP);
            String sig = exchange.getRequestHeaders().getFirst(DeliverySender.HEADER_SIGNATURE);
            String eventHeader = exchange.getRequestHeaders().getFirst(DeliverySender.HEADER_EVENT_ID);
            String deliveryHeader = exchange.getRequestHeaders().getFirst(DeliverySender.HEADER_DELIVERY_ID);
            byte[] body = exchange.getRequestBody().readAllBytes();

            boolean ok = HmacSigner.verify(SECRET, Long.parseLong(ts), body, sig)
                    && eventHeader != null && deliveryHeader != null
                    && Math.abs(Instant.now().getEpochSecond() - Long.parseLong(ts)) <= 300;
            if (ok) {
                verified.incrementAndGet();
            }
            exchange.sendResponseHeaders(ok ? 200 : 400, -1);
            exchange.close();
        });
        UUID id = registerAndFanOut("/verify");

        runWorkerUntilTerminal(id, new WorkerProperties(1, 5, 100, 1_000, 2_000, 7_000, 20_000, 500, 5_000, 2, 5_000));

        assertThat(verified.get()).isEqualTo(1);
        assertThat(row(id).get("status")).isEqualTo("delivered");
    }

    @Test
    void goneIsPermanentAndSkipsTheRetryLadder() {
        handler("/gone", 410, Integer.MAX_VALUE);
        UUID id = registerAndFanOut("/gone");

        runWorkerUntilTerminal(id, new WorkerProperties(1, 5, 50, 200, 2_000, 7_000, 20_000, 50, 5_000, 2, 5_000));

        // Exactly one attempt: 410 means stop, not retry four more times.
        assertThat(counts.get("/gone").get()).isEqualTo(1);
        Map<String, Object> row = row(id);
        assertThat(row.get("status")).isEqualTo("dead");
        assertThat(row.get("attempt_count")).isEqualTo(1);
        assertThat((String) row.get("last_error")).contains("410");
    }

    @Test
    void otherClientErrorsAreStillRetried() {
        handler("/forbidden", 403, Integer.MAX_VALUE);
        UUID id = registerAndFanOut("/forbidden");

        runWorkerUntilTerminal(id, new WorkerProperties(1, 3, 10, 30, 2_000, 7_000, 20_000, 20, 5_000, 2, 5_000));

        assertThat(counts.get("/forbidden").get()).isEqualTo(3);
        assertThat(row(id).get("status")).isEqualTo("dead");
    }

    @Test
    void attemptsArePersistedForEveryTry() {
        handler("/retry-attempts", 500, Integer.MAX_VALUE);
        UUID id = registerAndFanOut("/retry-attempts");

        runWorkerUntilTerminal(id, new WorkerProperties(1, 3, 10, 30, 2_000, 7_000, 20_000, 20, 5_000, 2, 5_000));

        Integer attempts = jdbc().sql("SELECT count(*) FROM delivery_attempts WHERE delivery_id = ?")
                .param(id).query(Integer.class).single();
        assertThat(attempts).isEqualTo(3);
        List<Map<String, Object>> rows = jdbc().sql("""
                SELECT attempt, http_status, outcome FROM delivery_attempts
                WHERE delivery_id = ? ORDER BY attempt
                """).param(id).query().listOfRows();
        assertThat(rows).extracting(r -> r.get("http_status")).containsExactly(500, 500, 500);
        assertThat(rows).extracting(r -> r.get("outcome")).containsExactly("failed", "failed", "failed");
    }

    @Test
    void timeoutIsClassifiedAndRetried() {
        // Accepts the connection but never answers.
        server.createContext("/hang", exchange -> {
            counts.computeIfAbsent("/hang", k -> new AtomicInteger()).incrementAndGet();
            try {
                Thread.sleep(5_000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                exchange.close();
            }
        });
        UUID id = registerAndFanOut("/hang");

        runWorkerUntilTerminal(id, new WorkerProperties(1, 2, 10, 30, 2_000, 300, 20_000, 20, 5_000, 2, 5_000));

        Map<String, Object> row = row(id);
        assertThat(row.get("status")).isEqualTo("dead");
        assertThat(row.get("attempt_count")).isEqualTo(2);
        assertThat(row.get("last_status")).isNull();
        assertThat((String) row.get("last_error")).containsAnyOf("HttpTimeoutException", "Timeout");
    }

    private void handler(String path, int status, int failTimes) {
        AtomicInteger seen = counts.computeIfAbsent(path, k -> new AtomicInteger());
        server.createContext(path, exchange -> {
            int n = seen.incrementAndGet();
            int code = n <= failTimes ? status : 200;
            exchange.getRequestBody().readAllBytes();
            exchange.sendResponseHeaders(code, -1);
            exchange.close();
        });
    }

    private UUID registerAndFanOut(String path) {
        UUID eventId = insertEvent("order.shipped", BODY);
        UUID endpointId = UUID.randomUUID();
        String url = "http://127.0.0.1:" + server.getAddress().getPort() + path;
        jdbc().sql("INSERT INTO endpoints (id, url, secret_enc) VALUES (?, ?, ?)")
                .params(endpointId, url, cipher.encrypt(SECRET))
                .update();
        return insertDelivery(eventId, endpointId, "pending", 0, Instant.now().minusSeconds(1), null);
    }

    /** Runs the worker until the row is terminal, tolerating backoff gaps. */
    private void runWorkerUntilTerminal(UUID deliveryId, WorkerProperties properties) {
        worker = new DeliveryWorker(new DeliveryRepository(jdbc()), new DeliverySender(
                java.net.http.HttpClient.newBuilder()
                        .connectTimeout(Duration.ofMillis(properties.connectTimeoutMs()))
                        .followRedirects(java.net.http.HttpClient.Redirect.NEVER)
                        .build()),
                cipher,
                new Backoff(Duration.ofMillis(properties.backoffBaseMs()),
                        Duration.ofMillis(properties.backoffCapMs()),
                        properties.maxAttempts(), ThreadLocalRandom.current()),
                properties,
                transactionTemplate());

        long deadline = System.currentTimeMillis() + 30_000;
        while (System.currentTimeMillis() < deadline) {
            worker.poll();
            if (terminal(deliveryId)) {
                return;
            }
            try {
                Thread.sleep(10);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
        throw new AssertionError("delivery did not reach a terminal state: " + row(deliveryId));
    }

    private boolean terminal(UUID deliveryId) {
        String status = jdbc().sql("SELECT status FROM deliveries WHERE id = ?")
                .param(deliveryId).query(String.class).single();
        return status.equals("delivered") || status.equals("dead");
    }

    private Map<String, Object> row(UUID id) {
        return jdbc().sql("""
                SELECT status, attempt_count, last_status, last_error, next_attempt_at, delivered_at
                FROM deliveries WHERE id = ?
                """).param(id).query().singleRow();
    }
}
