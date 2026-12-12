package dev.hooksmith.core.retry;

import java.time.Duration;
import java.util.random.RandomGenerator;

/**
 * Retry ladder from SPEC.md §6. Delays are {@code [nominal, 2*nominal)} where
 * {@code nominal = base * 2^(attempt-1)}, capped. Jitter decorrelates deliveries that
 * failed at the same instant.
 */
public final class Backoff {

    private final Duration base;
    private final Duration cap;
    private final int maxAttempts;
    private final RandomGenerator random;

    public Backoff(Duration base, Duration cap, int maxAttempts, RandomGenerator random) {
        if (base.isNegative() || base.isZero()) {
            throw new IllegalArgumentException("base must be positive");
        }
        if (cap.compareTo(base) < 0) {
            throw new IllegalArgumentException("cap must be >= base");
        }
        if (maxAttempts < 1) {
            throw new IllegalArgumentException("maxAttempts must be >= 1");
        }
        this.base = base;
        this.cap = cap;
        this.maxAttempts = maxAttempts;
        this.random = random;
    }

    public int maxAttempts() {
        return maxAttempts;
    }

    /**
     * @param attemptFailed the attempt that just failed, 1-based
     * @return delay before the next attempt
     */
    public Duration delayAfter(int attemptFailed) {
        if (attemptFailed < 1 || attemptFailed >= maxAttempts) {
            throw new IllegalArgumentException("attemptFailed out of range: " + attemptFailed);
        }
        long nominalMs = nominalMillis(attemptFailed);
        long upperMs = Math.min(cap.toMillis(), nominalMs * 2);
        if (upperMs <= nominalMs) {
            return Duration.ofMillis(nominalMs);
        }
        long delayMs = nominalMs + random.nextLong(upperMs - nominalMs);
        return Duration.ofMillis(delayMs);
    }

    /** Nominal delay before jitter for the attempt that just failed. Visible for tests. */
    public long nominalMillis(int attemptFailed) {
        if (attemptFailed < 1) {
            throw new IllegalArgumentException("attemptFailed must be >= 1");
        }
        long ms = base.toMillis();
        for (int i = 1; i < attemptFailed && ms < cap.toMillis(); i++) {
            ms *= 2;
        }
        return Math.min(ms, cap.toMillis());
    }
}
