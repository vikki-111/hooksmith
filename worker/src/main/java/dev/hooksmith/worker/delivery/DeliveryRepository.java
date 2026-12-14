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
     * Atomically claims up to {@code limit} due rows, holding each endpoint to
     * {@code perEndpointLimit} total in-flight deliveries. Locking happens before ranking:
     * the first CTE locks due rows with SKIP LOCKED, the second ranks them per endpoint
     * (including rows already in flight), and the outer UPDATE flips only the rows that fit.
     *
     * <p>Ranking after locking matters. Filtering on a count of already-{@code sending} rows
     * would not bound a single claim statement, because those rows are still {@code pending}
     * when the statement starts.
     */
    public List<Claimed> claim(int limit, int perEndpointLimit) {
        return jdbc.sql("""
                UPDATE deliveries d
                SET status = 'sending',
                    claimed_at = now(),
                    next_attempt_at = NULL,
                    attempt_count = d.attempt_count + 1
                FROM (
                  WITH due AS (
                    SELECT id, endpoint_id
                    FROM deliveries
                    WHERE status = 'pending'
                      AND next_attempt_at <= now()
                    ORDER BY next_attempt_at, id
                    FOR UPDATE SKIP LOCKED
                    LIMIT ?
                  ),
                  ranked AS (
                    SELECT due.id,
                           due.endpoint_id,
                           (SELECT count(*) FROM deliveries s
                             WHERE s.endpoint_id = due.endpoint_id
                               AND s.status = 'sending')
                             + row_number() OVER (PARTITION BY due.endpoint_id
                                                  ORDER BY due.id) AS slot
                    FROM due
                  )
                  SELECT id FROM ranked
                  WHERE slot <= ?
                  ORDER BY id
                  LIMIT ?
                ) due
                WHERE d.id = due.id
                RETURNING d.id, d.event_id, d.endpoint_id, d.attempt_count
                """)
                .params(limit, perEndpointLimit, limit)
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

    /**
     * Records one attempt. Called in the same transaction as the outcome update, so the
     * attempt row exists only if the outcome was actually applied (the fencing token passed).
     */
    public void insertAttempt(UUID deliveryId, int attempt, java.time.Instant startedAt,
                             long durationMs, Integer httpStatus, String error, String outcome) {
        jdbc.sql("""
                INSERT INTO delivery_attempts
                    (delivery_id, attempt, started_at, duration_ms, http_status, error, outcome)
                VALUES (?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT (delivery_id, attempt) DO NOTHING
                """)
                .params(deliveryId, attempt,
                        java.time.OffsetDateTime.ofInstant(startedAt, java.time.ZoneOffset.UTC),
                        (int) Math.min(durationMs, Integer.MAX_VALUE), httpStatus, error, outcome)
                .update();
    }

    public java.util.List<AttemptRow> findAttempts(UUID deliveryId) {
        return jdbc.sql("""
                SELECT attempt, started_at, duration_ms, http_status, error, outcome
                FROM delivery_attempts
                WHERE delivery_id = ?
                ORDER BY attempt
                """)
                .param(deliveryId)
                .query((rs, n) -> new AttemptRow(
                        rs.getInt("attempt"),
                        rs.getObject("started_at", java.time.OffsetDateTime.class).toInstant(),
                        rs.getInt("duration_ms"),
                        (Integer) rs.getObject("http_status"),
                        rs.getString("error"),
                        rs.getString("outcome")))
                .list();
    }

    /**
     * Creates a fresh delivery for an existing (event, endpoint), replaying a dead one.
     * The original row is untouched: it stays dead as history, and the new row is a normal
     * delivery that the claim query will pick up, so retry and lease handling need no changes.
     *
     * @return the new delivery id
     */
    public UUID replay(UUID deadDeliveryId) {
        return jdbc.sql("""
                INSERT INTO deliveries
                    (id, event_id, endpoint_id, status, attempt_count, next_attempt_at,
                     created_at, replay_of, replayed_at)
                SELECT gen_random_uuid(), event_id, endpoint_id, 'pending', 0, now(),
                       now(), id, now()
                FROM deliveries
                WHERE id = ? AND status = 'dead'
                RETURNING id
                """)
                .param(deadDeliveryId)
                .query(UUID.class)
                .optional()
                .orElseThrow(() -> new IllegalStateException(
                        "delivery " + deadDeliveryId + " is not dead or does not exist"));
    }

    public record AttemptRow(int attempt, java.time.Instant startedAt, int durationMs,
                             Integer httpStatus, String error, String outcome) {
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

    /**
     * Records the attempt a crashed worker never finished. The attempt already consumed budget
     * at claim time; this makes the missing outcome visible in history instead of only in logs.
     */
    public void insertLeaseExpiredAttempts(List<Reclaimed> reclaimed) {
        for (Reclaimed row : reclaimed) {
            insertAttempt(row.id(), row.attempt(), Instant.now(), 0, null,
                    "lease expired: no outcome recorded", "lease_expired");
        }
    }

    public record Claimed(UUID id, UUID eventId, UUID endpointId, int attempt) {
    }

    public record Payload(String body, String url, String secretEnc) {
    }

    public record Reclaimed(UUID id, int attempt, String status) {
    }
}
