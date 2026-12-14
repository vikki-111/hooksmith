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
    private final org.springframework.transaction.support.TransactionTemplate transaction;
    private final ExecutorService pool;
    private final AtomicInteger inFlight = new AtomicInteger();

    public DeliveryWorker(DeliveryRepository repository, DeliverySender sender, SecretCipher cipher,
                          Backoff backoff, WorkerProperties properties,
                          org.springframework.transaction.support.TransactionTemplate transaction) {
        this.repository = repository;
        this.sender = sender;
        this.cipher = cipher;
        this.backoff = backoff;
        this.properties = properties;
        this.transaction = transaction;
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
        List<DeliveryRepository.Claimed> claimed =
                repository.claim(free, properties.perEndpointLimit());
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
            // A decrypt failure is a platform/key problem, not the receiver's fault. Retrying
            // gives an operator time to correct the key; it must not burn the delivery.
            log.error("worker {} delivery={} secret decrypt failed, retrying",
                    IDENTITY, delivery.id());
            recordFailure(delivery, java.time.Instant.now(),
                    new DeliverySender.Outcome(false, false, null,
                            "secret decrypt failed (platform key mismatch)", 0));
            return;
        }

        log.info("worker {} claimed delivery={} event={} endpoint={} attempt={}/{}",
                IDENTITY, delivery.id(), delivery.eventId(), delivery.endpointId(),
                delivery.attempt(), properties.maxAttempts());

        java.time.Instant startedAt = java.time.Instant.now();
        DeliverySender.Outcome outcome = sender.send(
                payload.url(), secret, payload.body(),
                delivery.eventId().toString(), delivery.id().toString(),
                Duration.ofMillis(properties.requestTimeoutMs()));

        if (outcome.success()) {
            if (!recordAttempt(delivery, startedAt, outcome, "delivered")) {
                log.warn("worker {} stale outcome dropped delivery={} attempt={} (delivered)",
                        IDENTITY, delivery.id(), delivery.attempt());
                return;
            }
            log.info("worker {} attempt delivery={} attempt={}/{} -> {} ({} ms) delivered",
                    IDENTITY, delivery.id(), delivery.attempt(), properties.maxAttempts(),
                    outcome.httpStatus(), outcome.elapsedMs());
        } else {
            recordFailure(delivery, startedAt, outcome);
        }
    }

    /**
     * Applies the outcome and records the attempt in one transaction. If the fencing token
     * rejects the outcome, the attempt row is not written either: an attempt we do not own
     * must not appear in history.
     *
     * @return true when the outcome was applied
     */
    private boolean recordAttempt(DeliveryRepository.Claimed delivery, java.time.Instant startedAt,
                                  DeliverySender.Outcome outcome, String attemptOutcome) {
        // A permanent failure (410) skips the retry ladder and goes straight to dead.
        boolean exhausted = outcome.permanent() || delivery.attempt() >= properties.maxAttempts();
        long delayMs = exhausted ? 0 : backoff.delayAfter(delivery.attempt()).toMillis();
        return transaction.execute(status -> {
            int updated = "delivered".equals(attemptOutcome)
                    ? repository.markDelivered(delivery.id(), delivery.attempt(), outcome.httpStatus())
                    : repository.markFailed(delivery.id(), delivery.attempt(),
                            exhausted ? delivery.attempt() : properties.maxAttempts(),
                            delayMs, outcome.httpStatus(), outcome.error());
            if (updated == 0) {
                status.setRollbackOnly();
                return false;
            }
            repository.insertAttempt(delivery.id(), delivery.attempt(), startedAt,
                    outcome.elapsedMs(), outcome.httpStatus(), outcome.error(), attemptOutcome);
            return true;
        });
    }

    private void recordFailure(DeliveryRepository.Claimed delivery, java.time.Instant startedAt,
                               DeliverySender.Outcome outcome) {
        boolean exhausted = outcome.permanent() || delivery.attempt() >= properties.maxAttempts();
        long delayMs = exhausted ? 0 : backoff.delayAfter(delivery.attempt()).toMillis();
        boolean applied = recordAttempt(delivery, startedAt, outcome, "failed");
        if (!applied) {
            log.warn("worker {} stale outcome dropped delivery={} attempt={} (failed)",
                    IDENTITY, delivery.id(), delivery.attempt());
            return;
        }
        if (exhausted) {
            log.info("worker {} attempt delivery={} attempt={}/{} {} -> dead",
                    IDENTITY, delivery.id(), delivery.attempt(), properties.maxAttempts(),
                    outcome.permanent() ? "permanent failure" : "attempts exhausted");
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
