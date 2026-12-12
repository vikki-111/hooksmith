package dev.hooksmith.core.retry;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.concurrent.ThreadLocalRandom;
import org.junit.jupiter.api.Test;

class BackoffTest {

    private static final Duration BASE = Duration.ofSeconds(2);
    private static final Duration CAP = Duration.ofSeconds(60);
    private static final int MAX_ATTEMPTS = 5;

    private final Backoff backoff = new Backoff(BASE, CAP, MAX_ATTEMPTS, ThreadLocalRandom.current());

    @Test
    void delaysStayInsideTheJitterWindowForEveryLevel() {
        assertBounds(1, Duration.ofSeconds(2), Duration.ofSeconds(4));
        assertBounds(2, Duration.ofSeconds(4), Duration.ofSeconds(8));
        assertBounds(3, Duration.ofSeconds(8), Duration.ofSeconds(16));
        assertBounds(4, Duration.ofSeconds(16), Duration.ofSeconds(32));
    }

    @Test
    void delayNeverExceedsTheCap() {
        Backoff capped = new Backoff(Duration.ofSeconds(40), CAP, MAX_ATTEMPTS, ThreadLocalRandom.current());
        for (int i = 0; i < 10_000; i++) {
            assertThat(capped.delayAfter(2)).isLessThanOrEqualTo(CAP);
        }
        assertThat(capped.nominalMillis(2)).isEqualTo(60_000);
        assertThat(capped.nominalMillis(3)).isEqualTo(60_000);
    }

    @Test
    void jitterActuallyVaries() {
        long first = backoff.delayAfter(1).toMillis();
        boolean sawDifferent = false;
        for (int i = 0; i < 100 && !sawDifferent; i++) {
            if (backoff.delayAfter(1).toMillis() != first) {
                sawDifferent = true;
            }
        }
        assertThat(sawDifferent).isTrue();
    }

    @Test
    void nominalIsExponential() {
        assertThat(backoff.nominalMillis(1)).isEqualTo(2_000);
        assertThat(backoff.nominalMillis(2)).isEqualTo(4_000);
        assertThat(backoff.nominalMillis(3)).isEqualTo(8_000);
        assertThat(backoff.nominalMillis(4)).isEqualTo(16_000);
    }

    @Test
    void rejectsOutOfRangeAttempts() {
        assertThatThrownBy(() -> backoff.delayAfter(0)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> backoff.delayAfter(MAX_ATTEMPTS)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void rejectsInvalidConfiguration() {
        assertThatThrownBy(() -> new Backoff(Duration.ZERO, CAP, 5, ThreadLocalRandom.current()))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new Backoff(Duration.ofSeconds(10), Duration.ofSeconds(1), 5, ThreadLocalRandom.current()))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new Backoff(BASE, CAP, 0, ThreadLocalRandom.current()))
                .isInstanceOf(IllegalArgumentException.class);
    }

    private void assertBounds(int attempt, Duration lower, Duration upper) {
        for (int i = 0; i < 10_000; i++) {
            Duration delay = backoff.delayAfter(attempt);
            assertThat(delay).isGreaterThanOrEqualTo(lower);
            assertThat(delay).isLessThan(upper);
        }
    }
}
