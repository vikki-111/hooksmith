package dev.hooksmith.worker.delivery;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/**
 * All SQL for the delivery lifecycle. SPEC.md §5. Every state transition is a single
 * statement; the claim and the reclaim rely on row locks, the outcome updates rely on the
 * fencing token.
 */
@Repository
public class DeliveryRepository {

    private final JdbcClient jdbc;

    public DeliveryRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * Atomically claims up to {@code limit} due rows. The inner SELECT locks candidates with
     * SKIP LOCKED, so concurrent workers step over each other's rows; the outer UPDATE flips
     * exactly the rows this statement locked and returns the attempt number that acts as the
     * fencing token.
     */
    public List<Claimed> claim(int limit) {
        return jdbc.sql("""
                UPDATE deliveries d
                SET status = 'sending',
                    claimed_at = now(),
                    next_attempt_at = NULL,
                    attempt_count = d.attempt_count + 1
                FROM (
                  SELECT id
                  FROM deliveries
                  WHERE status = 'pending'
                    AND next_attempt_at <= now()
                  ORDER BY next_attempt_at, id
                  FOR UPDATE SKIP LOCKED
                  LIMIT ?
                ) due
                WHERE d.id = due.id
                RETURNING d.id, d.event_id, d.endpoint_id, d.attempt_count
                """)
                .param(limit)
                .query((rs, n) -> new Claimed(
                        rs.getObject("id", UUID.class),
                        rs.getObject("event_id", UUID.class),
                        rs.getObject("endpoint_id", UUID.class),
                        rs.getInt("attempt_count")))
                .list();
    }

    public Payload loadPayload(UUID eventId, UUID endpointId) {
        return jdbc.sql("""
                SELECT e.payload, ep.url, ep.secret_enc
                FROM events e, endpoints ep
                WHERE e.id = ? AND ep.id = ?
                """)
                .params(eventId, endpointId)
                .query((rs, n) -> new Payload(
                        rs.getString("payload"),
                        rs.getString("url"),
                        rs.getString("secret_enc")))
                .optional()
                .orElseThrow(() -> new IllegalStateException(
                        "event or endpoint vanished for delivery claim"));
    }

    /** @return rows affected: 1 when this attempt still owned the row, 0 when fenced out */
    public int markDelivered(UUID deliveryId, int attempt, int httpStatus) {
        return jdbc.sql("""
                UPDATE deliveries
                SET status = 'delivered',
                    claimed_at = NULL,
                    next_attempt_at = NULL,
                    last_status = ?,
                    last_error = NULL,
                    delivered_at = now()
                WHERE id = ? AND status = 'sending' AND attempt_count = ?
                """)
                .params(httpStatus, deliveryId, attempt)
                .update();
    }

    /** @return rows affected: 1 when this attempt still owned the row, 0 when fenced out */
    public int markFailed(UUID deliveryId, int attempt, int maxAttempts, long delayMs,
                          Integer httpStatus, String error) {
        return jdbc.sql("""
                UPDATE deliveries
                SET status = CASE WHEN attempt_count >= ? THEN 'dead' ELSE 'pending' END,
                    claimed_at = NULL,
                    next_attempt_at = CASE WHEN attempt_count >= ? THEN NULL
                                           ELSE now() + (? * interval '1 millisecond') END,
                    last_status = ?,
                    last_error = ?
                WHERE id = ? AND status = 'sending' AND attempt_count = ?
                """)
                .params(maxAttempts, maxAttempts, delayMs, httpStatus, error, deliveryId, attempt)
                .update();
    }

    /**
     * Flips expired leases. Rows whose attempt budget is spent become dead because the
     * outcome is unknown and no attempt remains. The reclaimer creates state, so it needs no
     * fencing token.
     */
    public List<Reclaimed> reclaimExpired(int maxAttempts, long leaseMs) {
        return jdbc.sql("""
                UPDATE deliveries
                SET status = CASE WHEN attempt_count >= ? THEN 'dead' ELSE 'pending' END,
                    claimed_at = NULL,
                    next_attempt_at = CASE WHEN attempt_count >= ? THEN NULL ELSE now() END,
                    last_error = 'lease expired: no outcome recorded'
                WHERE status = 'sending'
                  AND claimed_at < now() - (? * interval '1 millisecond')
                RETURNING id, attempt_count, status
                """)
                .params(maxAttempts, maxAttempts, leaseMs)
                .query((rs, n) -> new Reclaimed(
                        rs.getObject("id", UUID.class),
                        rs.getInt("attempt_count"),
                        rs.getString("status")))
                .list();
    }

    public record Claimed(UUID id, UUID eventId, UUID endpointId, int attempt) {
    }

    public record Payload(String body, String url, String secretEnc) {
    }

    public record Reclaimed(UUID id, int attempt, String status) {
    }
}
