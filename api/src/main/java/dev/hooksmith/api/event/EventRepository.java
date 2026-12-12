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
                .params(id, type, payload, createdAt)
                .update();
    }

    public void insertDelivery(UUID id, UUID eventId, UUID endpointId, Instant nextAttemptAt) {
        jdbc.sql("""
                INSERT INTO deliveries (id, event_id, endpoint_id, status, attempt_count,
                                        next_attempt_at, created_at)
                VALUES (?, ?, ?, 'pending', 0, ?, now())
                """)
                .params(id, eventId, endpointId, nextAttemptAt)
                .update();
    }

    public EventRow findEvent(UUID id) {
        return jdbc.sql("SELECT id, type, payload, created_at FROM events WHERE id = ?")
                .param(id)
                .query((rs, n) -> new EventRow(
                        rs.getObject("id", UUID.class),
                        rs.getString("type"),
                        rs.getString("payload"),
                        rs.getObject("created_at", Instant.class)))
                .optional()
                .orElse(null);
    }

    public List<DeliveryRow> findDeliveries(UUID eventId) {
        return jdbc.sql("""
                SELECT d.id, d.endpoint_id, e.url AS endpoint_url, d.status, d.attempt_count,
                       d.last_status, d.last_error, d.next_attempt_at, d.claimed_at,
                       d.delivered_at, d.created_at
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
                        rs.getObject("next_attempt_at", Instant.class),
                        rs.getObject("claimed_at", Instant.class),
                        rs.getObject("delivered_at", Instant.class),
                        rs.getObject("created_at", Instant.class)))
                .list();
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
            Instant createdAt) {
    }
}
