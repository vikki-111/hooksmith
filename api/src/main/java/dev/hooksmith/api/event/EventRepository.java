package dev.hooksmith.api.event;

import dev.hooksmith.api.endpoint.EndpointRepository;
import dev.hooksmith.api.endpoint.EndpointRepository.EndpointRef;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Repository
public class EventRepository {

    private final JdbcClient jdbc;

    public EventRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public void insertEvent(UUID id, String type, String payload, Instant createdAt) {
        jdbc.sql("INSERT INTO events (id, type, payload, created_at) VALUES (?, ?, ?, ?)")
                .params(id, type, payload, offset(createdAt))
                .update();
    }

    /** Postgres needs an explicit type; Instant has no JDBC mapping the driver will infer. */
    private static java.time.OffsetDateTime offset(Instant instant) {
        return java.time.OffsetDateTime.ofInstant(instant, java.time.ZoneOffset.UTC);
    }

    public void insertDelivery(UUID id, UUID eventId, UUID endpointId, Instant nextAttemptAt) {
        jdbc.sql("""
                INSERT INTO deliveries (id, event_id, endpoint_id, status, attempt_count,
                                        next_attempt_at, created_at)
                VALUES (?, ?, ?, 'pending', 0, ?, now())
                """)
                .params(id, eventId, endpointId, offset(nextAttemptAt))
                .update();
    }

    public EventRow findEvent(UUID id) {
        return jdbc.sql("SELECT id, type, payload, created_at FROM events WHERE id = ?")
                .param(id)
                .query((rs, n) -> new EventRow(
                        rs.getObject("id", UUID.class),
                        rs.getString("type"),
                        rs.getString("payload"),
                        rs.getObject("created_at", java.time.OffsetDateTime.class).toInstant()))
                .optional()
                .orElse(null);
    }

    public List<DeliveryRow> findDeliveries(UUID eventId) {
        return jdbc.sql("""
                SELECT d.id, d.endpoint_id, e.url AS endpoint_url, d.status, d.attempt_count,
                       d.last_status, d.last_error, d.next_attempt_at, d.claimed_at,
                       d.delivered_at, d.created_at, d.replay_of, d.replayed_at
                FROM deliveries d
                JOIN endpoints e ON e.id = d.endpoint_id
                WHERE d.event_id = ?
                ORDER BY d.created_at, d.id
                """)
                .param(eventId)
                .query((rs, n) -> new DeliveryRow(
                        rs.getObject("id", UUID.class),
                        rs.getObject("endpoint_id", UUID.class),
                        rs.getString("endpoint_url"),
                        rs.getString("status"),
                        rs.getInt("attempt_count"),
                        (Integer) rs.getObject("last_status"),
                        rs.getString("last_error"),
                        instant(rs, "next_attempt_at"),
                        instant(rs, "claimed_at"),
                        instant(rs, "delivered_at"),
                        instant(rs, "created_at"),
                        rs.getObject("replay_of", UUID.class),
                        instant(rs, "replayed_at")))
                .list();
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
                        instant(rs, "started_at"),
                        rs.getInt("duration_ms"),
                        (Integer) rs.getObject("http_status"),
                        rs.getString("error"),
                        rs.getString("outcome")))
                .list();
    }

    public DeliveryState findDelivery(UUID deliveryId) {
        return jdbc.sql("""
                SELECT d.id, d.event_id, d.endpoint_id, e.url AS endpoint_url, d.status,
                       d.attempt_count, d.last_status, d.last_error, d.created_at
                FROM deliveries d
                JOIN endpoints e ON e.id = d.endpoint_id
                WHERE d.id = ?
                """)
                .param(deliveryId)
                .query((rs, n) -> new DeliveryState(
                        rs.getObject("id", UUID.class),
                        rs.getObject("event_id", UUID.class),
                        rs.getObject("endpoint_id", UUID.class),
                        rs.getString("endpoint_url"),
                        rs.getString("status"),
                        rs.getInt("attempt_count"),
                        (Integer) rs.getObject("last_status"),
                        rs.getString("last_error"),
                        instant(rs, "created_at")))
                .optional()
                .orElse(null);
    }

    /** SCOPE R2: a replay is a new delivery row for the same event and endpoint. */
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
                .orElse(null);
    }

    public java.util.List<DeliveryState> findDead(int limit) {
        return jdbc.sql("""
                SELECT d.id, d.event_id, d.endpoint_id, e.url AS endpoint_url, d.status,
                       d.attempt_count, d.last_status, d.last_error, d.created_at
                FROM deliveries d
                JOIN endpoints e ON e.id = d.endpoint_id
                JOIN events ev ON ev.id = d.event_id
                WHERE d.status = 'dead'
                ORDER BY d.created_at DESC
                LIMIT ?
                """)
                .param(limit)
                .query((rs, n) -> new DeliveryState(
                        rs.getObject("id", UUID.class),
                        rs.getObject("event_id", UUID.class),
                        rs.getObject("endpoint_id", UUID.class),
                        rs.getString("endpoint_url"),
                        rs.getString("status"),
                        rs.getInt("attempt_count"),
                        (Integer) rs.getObject("last_status"),
                        rs.getString("last_error"),
                        instant(rs, "created_at")))
                .list();
    }

    /** timestamptz arrives as OffsetDateTime; Instant is what the API returns. */
    private static Instant instant(java.sql.ResultSet rs, String column) throws java.sql.SQLException {
        java.time.OffsetDateTime value = rs.getObject(column, java.time.OffsetDateTime.class);
        return value == null ? null : value.toInstant();
    }

    public record EventRow(UUID id, String type, String payload, Instant createdAt) {
    }

    public record DeliveryRow(
            UUID id,
            UUID endpointId,
            String endpointUrl,
            String status,
            int attemptCount,
            Integer lastStatus,
            String lastError,
            Instant nextAttemptAt,
            Instant claimedAt,
            Instant deliveredAt,
            Instant createdAt,
            UUID replayOf,
            Instant replayedAt) {
    }

    public record AttemptRow(int attempt, Instant startedAt, int durationMs,
                             Integer httpStatus, String error, String outcome) {
    }

    public record DeliveryState(UUID id, UUID eventId, UUID endpointId, String endpointUrl,
                                String status, int attemptCount, Integer lastStatus,
                                String lastError, Instant createdAt) {
    }
}
