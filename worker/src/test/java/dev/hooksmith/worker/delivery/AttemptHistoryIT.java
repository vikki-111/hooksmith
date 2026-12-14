package dev.hooksmith.worker.delivery;

import static org.assertj.core.api.Assertions.assertThat;

import dev.hooksmith.worker.support.PostgresSupport;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class AttemptHistoryIT extends PostgresSupport {

    private DeliveryRepository repository;

    @BeforeEach
    void clean() {
        truncateAll();
        repository = new DeliveryRepository(jdbc());
    }

    @Test
    void attemptsAreRecordedInOrderWithTheirOutcomes() {
        UUID id = dueRow();
        repository.claim(1, 2);

        repository.markFailed(id, 1, 5, 100, 500, "HTTP 500");
        repository.insertAttempt(id, 1, Instant.now().minusMillis(120), 120, 500, "HTTP 500", "failed");

        // Simulate the retry being claimed and then delivered.
        jdbc().sql("UPDATE deliveries SET status='pending', next_attempt_at=now() - interval '1 second' WHERE id=?").param(id).update();
        repository.claim(1, 2);
        repository.markDelivered(id, 2, 200);
        repository.insertAttempt(id, 2, Instant.now().minusMillis(80), 80, 200, null, "delivered");

        List<DeliveryRepository.AttemptRow> attempts = repository.findAttempts(id);

        assertThat(attempts).hasSize(2);
        assertThat(attempts.get(0).attempt()).isEqualTo(1);
        assertThat(attempts.get(0).httpStatus()).isEqualTo(500);
        assertThat(attempts.get(0).outcome()).isEqualTo("failed");
        assertThat(attempts.get(1).attempt()).isEqualTo(2);
        assertThat(attempts.get(1).httpStatus()).isEqualTo(200);
        assertThat(attempts.get(1).outcome()).isEqualTo("delivered");
    }

    @Test
    void attemptRowsAreUniquePerAttemptNumber() {
        UUID id = dueRow();
        repository.claim(1, 2);

        repository.insertAttempt(id, 1, Instant.now(), 10, 500, "HTTP 500", "failed");
        repository.insertAttempt(id, 1, Instant.now(), 10, 500, "HTTP 500", "failed");

        assertThat(repository.findAttempts(id)).hasSize(1);
    }

    @Test
    void attemptsAreDeletedWithTheirDelivery() {
        UUID id = dueRow();
        repository.claim(1, 2);
        repository.insertAttempt(id, 1, Instant.now(), 10, 500, "HTTP 500", "failed");

        jdbc().sql("DELETE FROM deliveries WHERE id = ?").param(id).update();

        Integer remaining = jdbc().sql("SELECT count(*) FROM delivery_attempts WHERE delivery_id = ?")
                .param(id).query(Integer.class).single();
        assertThat(remaining).isZero();
    }

    private UUID dueRow() {
        UUID eventId = insertEvent("order.shipped", "{}");
        UUID endpointId = insertEndpoint("http://localhost:9000/good");
        return insertDelivery(eventId, endpointId, "pending", 0, Instant.now().minusSeconds(1), null);
    }
}
