package dev.hooksmith.worker.delivery;

import static org.assertj.core.api.Assertions.assertThat;

import dev.hooksmith.worker.support.PostgresSupport;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * The stalled-owner scenario from SPEC.md §5.4: worker A claims attempt 1, the lease expires,
 * worker B claims attempt 2, then A's late outcome arrives. The fencing token must discard it.
 */
class FencingIT extends PostgresSupport {

    private DeliveryRepository repository;

    @BeforeEach
    void clean() {
        truncateAll();
        repository = new DeliveryRepository(jdbc());
    }

    @Test
    void staleSuccessDoesNotClobberTheReclaimedAttempt() {
        UUID deliveryId = dueRow();

        List<DeliveryRepository.Claimed> first = repository.claim(1, 2);
        assertThat(first.getFirst().attempt()).isEqualTo(1);

        // Simulate lease expiry and a second claim by another worker.
        jdbc().sql("UPDATE deliveries SET claimed_at = now() - interval '1 hour' WHERE id = ?")
                .param(deliveryId).update();
        List<DeliveryRepository.Reclaimed> reclaimed = repository.reclaimExpired(5, 20_000);
        assertThat(reclaimed).hasSize(1);

        List<DeliveryRepository.Claimed> second = repository.claim(1, 2);
        assertThat(second.getFirst().attempt()).isEqualTo(2);

        // A wakes up and records its success against attempt 1.
        int updated = repository.markDelivered(deliveryId, 1, 200);

        assertThat(updated).isZero();
        Map<String, Object> row = row(deliveryId);
        assertThat(row.get("status")).isEqualTo("sending");
        assertThat(row.get("attempt_count")).isEqualTo(2);
        assertThat(row.get("last_status")).isNull();
    }

    @Test
    void staleFailureDoesNotRescheduleUnderTheLiveAttempt() {
        UUID deliveryId = dueRow();

        repository.claim(1, 2);
        jdbc().sql("UPDATE deliveries SET claimed_at = now() - interval '1 hour' WHERE id = ?")
                .param(deliveryId).update();
        repository.reclaimExpired(5, 20_000);
        repository.claim(1, 2);

        int updated = repository.markFailed(deliveryId, 1, 5, 2_000, 500, "HTTP 500");

        assertThat(updated).isZero();
        Map<String, Object> row = row(deliveryId);
        assertThat(row.get("status")).isEqualTo("sending");
        assertThat(row.get("attempt_count")).isEqualTo(2);
        assertThat(row.get("next_attempt_at")).isNull();
    }

    @Test
    void theLiveOwnerCanStillRecordItsOutcome() {
        UUID deliveryId = dueRow();

        repository.claim(1, 2);
        jdbc().sql("UPDATE deliveries SET claimed_at = now() - interval '1 hour' WHERE id = ?")
                .param(deliveryId).update();
        repository.reclaimExpired(5, 20_000);
        repository.claim(1, 2);

        int stillHeld = repository.markDelivered(deliveryId, 2, 204);

        assertThat(stillHeld).isOne();
        assertThat(row(deliveryId).get("status")).isEqualTo("delivered");
    }

    private UUID dueRow() {
        UUID eventId = insertEvent("order.shipped", "{}");
        UUID endpointId = insertEndpoint("http://localhost:9000/good");
        return insertDelivery(eventId, endpointId, "pending", 0, Instant.now().minusSeconds(1), null);
    }

    private Map<String, Object> row(UUID id) {
        return jdbc().sql("""
                SELECT status, attempt_count, last_status, next_attempt_at
                FROM deliveries WHERE id = ?
                """).param(id).query().singleRow();
    }
}
