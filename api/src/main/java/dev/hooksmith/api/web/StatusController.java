package dev.hooksmith.api.web;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * SCOPE S2: while the worker is down, events are accepted and nothing is delivered. The api
 * must say so plainly instead of presenting a queue that looks fine.
 */
@RestController
public class StatusController {

    /** A heartbeat older than this means no worker is delivering. */
    static final Duration STALE_AFTER = Duration.ofSeconds(30);

    private final JdbcClient jdbc;

    public StatusController(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @GetMapping("/status")
    public Dtos.PlatformStatus status() {
        Instant lastHeartbeat = jdbc.sql("SELECT max(heartbeat) FROM worker_heartbeat")
                .query(Instant.class)
                .optional()
                .orElse(null);

        boolean workerUp = lastHeartbeat != null
                && Duration.between(lastHeartbeat, Instant.now()).compareTo(STALE_AFTER) < 0;

        int backlog = jdbc.sql("SELECT count(*) FROM deliveries WHERE status = 'pending'")
                .query(Integer.class).single();
        int inFlight = jdbc.sql("SELECT count(*) FROM deliveries WHERE status = 'sending'")
                .query(Integer.class).single();
        int dead = jdbc.sql("SELECT count(*) FROM deliveries WHERE status = 'dead'")
                .query(Integer.class).single();

        Instant oldestDue = jdbc.sql("""
                SELECT min(next_attempt_at) FROM deliveries WHERE status = 'pending'
                """).query(Instant.class).optional().orElse(null);

        String message = workerUp
                ? "worker is running"
                : "no worker heartbeat within " + STALE_AFTER.toSeconds()
                        + "s; pending deliveries are not being attempted";

        return new Dtos.PlatformStatus(
                workerUp ? "up" : "degraded",
                message,
                lastHeartbeat,
                backlog,
                inFlight,
                dead,
                oldestDue);
    }

    @GetMapping("/endpoints/{id}/deliveries")
    public List<Dtos.DeliveryStateView> endpointDeliveries(
            @PathVariable java.util.UUID id,
            @RequestParam(defaultValue = "0") int offset,
            @RequestParam(defaultValue = "50") int limit) {
        int boundedLimit = Math.max(1, Math.min(limit, 200));
        int boundedOffset = Math.max(0, offset);
        return jdbc.sql("""
                SELECT d.id, d.event_id, ev.type AS event_type, d.endpoint_id, e.url AS endpoint_url,
                       d.status, d.attempt_count, d.last_status, d.last_error, d.created_at
                FROM deliveries d
                JOIN endpoints e ON e.id = d.endpoint_id
                JOIN events ev ON ev.id = d.event_id
                WHERE d.endpoint_id = ?
                ORDER BY d.created_at DESC, d.id
                OFFSET ? LIMIT ?
                """)
                .params(id, boundedOffset, boundedLimit)
                .query((rs, n) -> new Dtos.DeliveryStateView(
                        rs.getObject("id", java.util.UUID.class),
                        rs.getObject("event_id", java.util.UUID.class),
                        rs.getString("event_type"),
                        rs.getObject("endpoint_id", java.util.UUID.class),
                        rs.getString("endpoint_url"),
                        rs.getString("status"),
                        rs.getInt("attempt_count"),
                        (Integer) rs.getObject("last_status"),
                        rs.getString("last_error"),
                        rs.getObject("created_at", java.time.OffsetDateTime.class).toInstant()))
                .list();
    }
}
