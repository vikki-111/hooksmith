package dev.hooksmith.worker.config;

import dev.hooksmith.core.retry.Backoff;
import dev.hooksmith.core.secret.SecretCipher;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.concurrent.ThreadLocalRandom;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class WorkerConfig {

    private static final Logger log = LoggerFactory.getLogger(WorkerConfig.class);

    @Bean
    public SecretCipher secretCipher(@Value("${hooksmith.secret-key}") String base64Key) {
        return SecretCipher.fromBase64(base64Key);
    }

    /**
     * The lease must outlive a single request, otherwise a healthy in-flight attempt is
     * reclaimed while its HTTP call is still on the wire. That produces a duplicate, and in the
     * worst case a delivery that is marked dead for being slow rather than failing.
     *
     * <p>Checked at startup because a misconfigured lease is silent: everything looks fine until
     * an endpoint is slower than expected.
     */
    @Bean
    public LeaseGuard leaseGuard(WorkerProperties properties) {
        long minimum = properties.requestTimeoutMs() + properties.connectTimeoutMs();
        if (properties.leaseMs() < minimum) {
            throw new IllegalStateException(
                    "HOOKSMITH_LEASE_MS (" + properties.leaseMs() + ") must be at least the connect "
                            + "plus request timeout (" + minimum + " ms), or live attempts will be "
                            + "reclaimed mid-call");
        }
        log.info("lease {}ms covers the {}ms request budget", properties.leaseMs(), minimum);
        return new LeaseGuard(properties.leaseMs());
    }

    @Bean
    public Backoff backoff(WorkerProperties properties) {
        return new Backoff(
                Duration.ofMillis(properties.backoffBaseMs()),
                Duration.ofMillis(properties.backoffCapMs()),
                properties.maxAttempts(),
                ThreadLocalRandom.current());
    }

    @Bean
    public HttpClient httpClient(WorkerProperties properties) {
        return HttpClient.newBuilder()
                .connectTimeout(Duration.ofMillis(properties.connectTimeoutMs()))
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
    }

    /** Marker bean so the lease check runs at startup rather than on first use. */
    public record LeaseGuard(long leaseMs) {
    }
}
