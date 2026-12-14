package dev.hooksmith.worker.delivery;

import static org.assertj.core.api.Assertions.assertThat;

import dev.hooksmith.worker.support.PostgresSupport;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * SCOPE D1: a graveyard endpoint must not consume the whole pool. The claim query excludes any
 * endpoint already at its in-flight cap, while other endpoints keep getting served.
 */
class IsolationIT extends PostgresSupport {

    private DeliveryRepository repository;

    @BeforeEach
    void clean() {
        truncateAll();
        repository = new DeliveryRepository(jdbc());
    }

    @Test
    void oneEndpointCannotExceedItsInFlightCap() {
        UUID graveyard = insertEndpoint("http://localhost:9000/graveyard");
        for (int i = 0; i < 5; i++) {
            insertDeliveryForNewEvent(graveyard);
        }

        List<DeliveryRepository.Claimed> first = repository.claim(8, 2);

        assertThat(first).hasSize(2);
        assertThat(first).allMatch(c -> c.endpointId().equals(graveyard));
    }

    @Test
    void aCappedEndpointDoesNotBlockOtherEndpoints() {
        UUID graveyard = insertEndpoint("http://localhost:9000/graveyard");
        UUID good = insertEndpoint("http://localhost:9000/good");
        for (int i = 0; i < 5; i++) {
            insertDeliveryForNewEvent(graveyard);
        }
        insertDeliveryForNewEvent(good);

        repository.claim(2, 2); // saturate the graveyard
        List<DeliveryRepository.Claimed> next = repository.claim(8, 2);

        assertThat(next).hasSize(1);
        assertThat(next.getFirst().endpointId()).isEqualTo(good);
    }

    @Test
    void capacityIsReleasedWhenAnAttemptFinishes() {
        UUID graveyard = insertEndpoint("http://localhost:9000/graveyard");
        for (int i = 0; i < 4; i++) {
            insertDeliveryForNewEvent(graveyard);
        }

        List<DeliveryRepository.Claimed> claimed = repository.claim(8, 2);
        assertThat(claimed).hasSize(2);

        // One attempt fails and is rescheduled; a slot at the endpoint frees up immediately.
        repository.markFailed(claimed.getFirst().id(), claimed.getFirst().attempt(), 5, 10_000, 500, "HTTP 500");
        jdbc().sql("UPDATE deliveries SET next_attempt_at = now() - interval '1 second' WHERE id = ?")
                .param(claimed.getFirst().id()).update();

        List<DeliveryRepository.Claimed> next = repository.claim(8, 2);
        assertThat(next).hasSize(1);
    }

    @Test
    void theCapDoesNotAffectEndpointsBelowIt() {
        UUID a = insertEndpoint("http://localhost:9000/a");
        UUID b = insertEndpoint("http://localhost:9000/b");
        UUID c = insertEndpoint("http://localhost:9000/c");
        insertDeliveryForNewEvent(a);
        insertDeliveryForNewEvent(b);
        insertDeliveryForNewEvent(c);

        List<DeliveryRepository.Claimed> claimed = repository.claim(8, 2);

        assertThat(claimed).hasSize(3);
        assertThat(claimed).extracting(DeliveryRepository.Claimed::endpointId)
                .containsExactlyInAnyOrder(a, b, c);
    }

    /** Each delivery needs its own event: one original per (event, endpoint) is enforced. */
    private UUID insertDeliveryForNewEvent(UUID endpointId) {
        UUID eventId = insertEvent("order.shipped", "{}");
        return insertDelivery(eventId, endpointId, "pending", 0, Instant.now().minusSeconds(1), null);
    }
}
