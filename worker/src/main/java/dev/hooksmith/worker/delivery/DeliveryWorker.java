package dev.hooksmith.worker.delivery;

import dev.hooksmith.core.retry.Backoff;
import dev.hooksmith.core.secret.SecretCipher;
import dev.hooksmith.worker.config.WorkerProperties;
import jakarta.annotation.PreDestroy;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicInteger;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Poll loop plus delivery pool. SPEC.md §5.1. The poller claims only into free slots, so a
 * claimed row always has a thread ready to send it; that keeps the lease margin meaningful.
 */
@Component
public class DeliveryWorker {

    private static final Logger log = LoggerFactory.getLogger(DeliveryWorker.class);
    private static final String IDENTITY = hostname() + ":" + ProcessHandle.current().pid();

    private final DeliveryRepository repository;
    private final DeliverySender sender;
    private final SecretCipher cipher;
    private final Backoff backoff;
    private final WorkerProperties properties;
    private final ExecutorService pool;
    private final AtomicInteger inFlight = new AtomicInteger();

    public DeliveryWorker(DeliveryRepository repository, DeliverySender sender, SecretCipher cipher,
                          Backoff backoff, WorkerProperties properties) {
        this.repository = repository;
        this.sender = sender;
        this.cipher = cipher;
        this.backoff = backoff;
        this.properties = properties;
        AtomicInteger threadIndex = new AtomicInteger();
        ThreadFactory factory = runnable -> {
            Thread t = new Thread(runnable, "delivery-" + threadIndex.incrementAndGet());
            t.setDaemon(true);
            return t;
        };
        this.pool = Executors.newFixedThreadPool(properties.poolSize(), factory);
    }

    @Scheduled(fixedDelayString = "${hooksmith.worker.poll-ms}")
    public void poll() {
        int free = properties.poolSize() - inFlight.get();
        if (free <= 0) {
            return;
        }
        List<DeliveryRepository.Claimed> claimed = repository.claim(free);
        for (DeliveryRepository.Claimed delivery : claimed) {
            inFlight.incrementAndGet();
            pool.submit(() -> {
                try {
                    attempt(delivery);
                } catch (RuntimeException e) {
                    log.error("worker {} delivery={} attempt={} crashed",
                            IDENTITY, delivery.id(), delivery.attempt(), e);
                } finally {
                    inFlight.decrementAndGet();
                }
            });
        }
    }

    void attempt(DeliveryRepository.Claimed delivery) {
        DeliveryRepository.Payload payload;
        try {
            payload = repository.loadPayload(delivery.eventId(), delivery.endpointId());
        } catch (RuntimeException e) {
            log.error("worker {} delivery={} could not load payload: {}",
                    IDENTITY, delivery.id(), e.getMessage());
            // The row stays 'sending' and the lease reclaimer will bring it back.
            return;
        }

        String secret;
        try {
            secret = cipher.decrypt(payload.secretEnc());
        } catch (IllegalArgumentException e) {
            log.error("worker {} delivery={} secret decrypt failed, recording failure",
                    IDENTITY, delivery.id());
            recordFailure(delivery, null, "secret decrypt failed");
            return;
        }

        log.info("worker {} claimed delivery={} event={} endpoint={} attempt={}/{}",
                IDENTITY, delivery.id(), delivery.eventId(), delivery.endpointId(),
                delivery.attempt(), properties.maxAttempts());

        DeliverySender.Outcome outcome = sender.send(
                payload.url(), secret, payload.body(),
                delivery.eventId().toString(), delivery.id().toString(),
                Duration.ofMillis(properties.requestTimeoutMs()));

        if (outcome.success()) {
            int updated = repository.markDelivered(delivery.id(), delivery.attempt(), outcome.httpStatus());
            if (updated == 0) {
                log.warn("worker {} stale outcome dropped delivery={} attempt={} (delivered)",
                        IDENTITY, delivery.id(), delivery.attempt());
                return;
            }
            log.info("worker {} attempt delivery={} attempt={}/{} -> {} ({} ms) delivered",
                    IDENTITY, delivery.id(), delivery.attempt(), properties.maxAttempts(),
                    outcome.httpStatus(), outcome.elapsedMs());
        } else {
            recordFailure(delivery, outcome.httpStatus(), outcome.error());
            log.info("worker {} attempt delivery={} attempt={}/{} -> {} ({} ms) {}",
                    IDENTITY, delivery.id(), delivery.attempt(), properties.maxAttempts(),
                    outcome.httpStatus() == null ? "-" : outcome.httpStatus(),
                    outcome.elapsedMs(), outcome.error());
        }
    }

    private void recordFailure(DeliveryRepository.Claimed delivery, Integer httpStatus, String error) {
        boolean exhausted = delivery.attempt() >= properties.maxAttempts();
        long delayMs = exhausted ? 0 : backoff.delayAfter(delivery.attempt()).toMillis();
        int updated = repository.markFailed(
                delivery.id(), delivery.attempt(), properties.maxAttempts(), delayMs, httpStatus, error);
        if (updated == 0) {
            log.warn("worker {} stale outcome dropped delivery={} attempt={} (failed)",
                    IDENTITY, delivery.id(), delivery.attempt());
            return;
        }
        if (exhausted) {
            log.info("worker {} attempt delivery={} attempt={}/{} attempts exhausted -> dead",
                    IDENTITY, delivery.id(), delivery.attempt(), properties.maxAttempts());
        } else {
            log.info("worker {} delivery={} retry_in={}ms", IDENTITY, delivery.id(), delayMs);
        }
    }

    @PreDestroy
    void shutdown() throws InterruptedException {
        log.info("worker {} shutting down, waiting for {} in-flight attempts",
                IDENTITY, inFlight.get());
        pool.shutdown();
        pool.awaitTermination(properties.leaseMs(), java.util.concurrent.TimeUnit.MILLISECONDS);
    }

    private static String hostname() {
        String host = System.getenv("HOSTNAME");
        return host == null || host.isBlank() ? "local" : host;
    }
}
