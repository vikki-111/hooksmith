package dev.hooksmith.worker.delivery;

import static org.assertj.core.api.Assertions.assertThat;

import dev.hooksmith.worker.support.PostgresSupport;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class LeaseIT extends PostgresSupport {

    private DeliveryRepository repository;

    @BeforeEach
    void clean() {
        truncateAll();
        repository = new DeliveryRepository(jdbc());
    }

    @Test
    void expiredLeaseReturnsToPendingWithTheNextAttemptNumber() {
        UUID id = insertDelivery(insertEvent("order.shipped", "{}"),
                insertEndpoint("http://localhost:9000/good"),
                "sending", 1, null, Instant.now().minusSeconds(60));

        List<DeliveryRepository.Reclaimed> reclaimed = repository.reclaimExpired(5, 20_000);

        assertThat(reclaimed).hasSize(1);
        assertThat(reclaimed.getFirst().status()).isEqualTo("pending");
        assertThat(rowStatus(id)).isEqualTo("pending");
        assertThat(rowAttempt(id)).isEqualTo(1);
        assertThat(rowNext(id)).isNotNull();
    }

    @Test
    void liveLeaseIsUntouched() {
        UUID id = insertDelivery(insertEvent("order.shipped", "{}"),
                insertEndpoint("http://localhost:9000/good"),
                "sending", 1, null, Instant.now().minusSeconds(1));

        assertThat(repository.reclaimExpired(5, 20_000)).isEmpty();
        assertThat(rowStatus(id)).isEqualTo("sending");
    }

    @Test
    void finalAttemptExpiryGoesDead() {
        UUID id = insertDelivery(insertEvent("order.shipped", "{}"),
                insertEndpoint("http://localhost:9000/good"),
                "sending", 5, null, Instant.now().minusSeconds(60));

        List<DeliveryRepository.Reclaimed> reclaimed = repository.reclaimExpired(5, 20_000);

        assertThat(reclaimed).hasSize(1);
        assertThat(reclaimed.getFirst().status()).isEqualTo("dead");
        assertThat(rowStatus(id)).isEqualTo("dead");
        String error = jdbc().sql("SELECT last_error FROM deliveries WHERE id = ?")
                .param(id).query(String.class).single();
        assertThat(error).contains("lease expired");
    }

    @Test
    void reclaimIsIdempotent() {
        insertDelivery(insertEvent("order.shipped", "{}"),
                insertEndpoint("http://localhost:9000/good"),
                "sending", 1, null, Instant.now().minusSeconds(60));

        assertThat(repository.reclaimExpired(5, 20_000)).hasSize(1);
        assertThat(repository.reclaimExpired(5, 20_000)).isEmpty();
    }

    @Test
    void expiredLeaseIsRecordedInAttemptHistory() {
        UUID id = insertDelivery(insertEvent("order.shipped", "{}"),
                insertEndpoint("http://localhost:9000/good"),
                "sending", 1, null, Instant.now().minusSeconds(60));

        List<DeliveryRepository.Reclaimed> reclaimed = repository.reclaimExpired(5, 20_000);
        repository.insertLeaseExpiredAttempts(reclaimed);

        List<DeliveryRepository.AttemptRow> attempts = repository.findAttempts(id);
        assertThat(attempts).hasSize(1);
        assertThat(attempts.getFirst().outcome()).isEqualTo("lease_expired");
        assertThat(attempts.getFirst().attempt()).isEqualTo(1);
        assertThat(attempts.getFirst().error()).contains("lease expired");
    }

    @Test
    void reclaimedRowCanBeClaimedAgain() {
        UUID eventId = insertEvent("order.shipped", "{}");
        UUID endpointId = insertEndpoint("http://localhost:9000/good");
        UUID id = insertDelivery(eventId, endpointId, "sending", 1, null, Instant.now().minusSeconds(60));

        repository.reclaimExpired(5, 20_000);
        List<DeliveryRepository.Claimed> claimed = repository.claim(1, 2);

        assertThat(claimed).hasSize(1);
        assertThat(claimed.getFirst().id()).isEqualTo(id);
        assertThat(claimed.getFirst().attempt()).isEqualTo(2);
    }

    private String rowStatus(UUID id) {
        return jdbc().sql("SELECT status FROM deliveries WHERE id = ?").param(id).query(String.class).single();
    }

    private int rowAttempt(UUID id) {
        return jdbc().sql("SELECT attempt_count FROM deliveries WHERE id = ?").param(id).query(Integer.class).single();
    }

    private Instant rowNext(UUID id) {
        return jdbc().sql("SELECT next_attempt_at FROM deliveries WHERE id = ?")
                .param(id).query(Instant.class).optional().orElse(null);
    }
}
