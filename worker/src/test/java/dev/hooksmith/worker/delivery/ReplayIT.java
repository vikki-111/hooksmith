package dev.hooksmith.worker.delivery;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.hooksmith.worker.support.PostgresSupport;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * SCOPE R2: replay reuses the event ID in a new delivery row. The original dead row stays as
 * history, and receiver-side dedupe on the event ID still suppresses the side effect.
 */
class ReplayIT extends PostgresSupport {

    private DeliveryRepository repository;

    @BeforeEach
    void clean() {
        truncateAll();
        repository = new DeliveryRepository(jdbc());
    }

    @Test
    void replayCreatesANewPendingDeliveryPointingAtTheDeadOne() {
        UUID dead = deadDelivery();

        UUID replayed = repository.replay(dead);

        assertThat(replayed).isNotEqualTo(dead);
        var row = jdbc().sql("""
                SELECT event_id, endpoint_id, status, attempt_count, replay_of, replayed_at
                FROM deliveries WHERE id = ?
                """).param(replayed).query().singleRow();

        assertThat(row.get("status")).isEqualTo("pending");
        assertThat(row.get("attempt_count")).isEqualTo(0);
        assertThat(row.get("replay_of")).isEqualTo(dead);
        assertThat(row.get("replayed_at")).isNotNull();
    }

    @Test
    void replayKeepsTheSameEventAndEndpointSoDedupeStillWorks() {
        UUID dead = deadDelivery();
        var original = jdbc().sql("SELECT event_id, endpoint_id FROM deliveries WHERE id = ?")
                .param(dead).query().singleRow();

        UUID replayed = repository.replay(dead);
        var replayedRow = jdbc().sql("SELECT event_id, endpoint_id FROM deliveries WHERE id = ?")
                .param(replayed).query().singleRow();

        assertThat(replayedRow.get("event_id")).isEqualTo(original.get("event_id"));
        assertThat(replayedRow.get("endpoint_id")).isEqualTo(original.get("endpoint_id"));
    }

    @Test
    void theOriginalDeadRowIsUntouched() {
        UUID dead = deadDelivery();

        repository.replay(dead);

        var row = jdbc().sql("SELECT status, attempt_count, last_status FROM deliveries WHERE id = ?")
                .param(dead).query().singleRow();
        assertThat(row.get("status")).isEqualTo("dead");
        assertThat(row.get("attempt_count")).isEqualTo(5);
        assertThat(row.get("last_status")).isEqualTo(500);
    }

    @Test
    void replayedDeliveryIsClaimedAndDeliveredNormally() {
        UUID dead = deadDelivery();
        UUID replayed = repository.replay(dead);

        var claimed = repository.claim(1, 2);

        assertThat(claimed).hasSize(1);
        assertThat(claimed.getFirst().id()).isEqualTo(replayed);
        assertThat(claimed.getFirst().attempt()).isEqualTo(1);
    }

    @Test
    void replayOnlyAppliesToDeadDeliveries() {
        UUID eventId = insertEvent("order.shipped", "{}");
        UUID endpointId = insertEndpoint("http://localhost:9000/good");
        UUID pending = insertDelivery(eventId, endpointId, "pending", 0, Instant.now(), null);

        assertThatThrownBy(() -> repository.replay(pending))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("not dead");
    }

    @Test
    void aDeliveryCanBeReplayedMoreThanOnce() {
        UUID dead = deadDelivery();

        UUID first = repository.replay(dead);
        jdbc().sql("UPDATE deliveries SET status='dead' WHERE id = ?").param(first).update();
        UUID second = repository.replay(dead);
        jdbc().sql("UPDATE deliveries SET status='dead' WHERE id = ?").param(second).update();
        UUID third = repository.replay(dead);

        assertThat(jdbc().sql("SELECT count(*) FROM deliveries WHERE replay_of = ?")
                .param(dead).query(Integer.class).single()).isEqualTo(3);
        assertThat(third).isNotEqualTo(first).isNotEqualTo(second);
    }

    @Test
    void onlyOneOriginalDeliveryMayExistPerEventAndEndpoint() {
        UUID eventId = insertEvent("order.shipped", "{}");
        UUID endpointId = insertEndpoint("http://localhost:9000/good");
        insertDelivery(eventId, endpointId, "pending", 0, Instant.now(), null);

        assertThatThrownBy(() -> insertDelivery(eventId, endpointId, "pending", 0, Instant.now(), null))
                .isInstanceOf(org.springframework.dao.DuplicateKeyException.class);
    }

    private UUID deadDelivery() {
        UUID eventId = insertEvent("order.shipped", "{}");
        UUID endpointId = insertEndpoint("http://localhost:9000/graveyard");
        UUID id = insertDelivery(eventId, endpointId, "pending", 0, Instant.now().minusSeconds(1), null);
        jdbc().sql("""
                UPDATE deliveries
                SET status = 'dead', attempt_count = 5, last_status = 500, last_error = 'HTTP 500'
                WHERE id = ?
                """).param(id).update();
        return id;
    }
}
