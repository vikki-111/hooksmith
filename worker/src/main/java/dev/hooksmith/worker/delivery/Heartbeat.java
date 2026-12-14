package dev.hooksmith.worker.delivery;

import dev.hooksmith.worker.config.WorkerProperties;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Writes a heartbeat so the api can tell "the worker is running" from "events are piling up
 * because nothing is delivering". One row per worker; stale rows are harmless.
 */
@Component
public class Heartbeat {

    private final JdbcClient jdbc;
    private final String workerId;
    private final long intervalMs;

    public Heartbeat(JdbcClient jdbc, WorkerProperties properties) {
        this.jdbc = jdbc;
        String host = System.getenv("HOSTNAME");
        this.workerId = (host == null || host.isBlank() ? "local" : host)
                + ":" + ProcessHandle.current().pid();
        this.intervalMs = properties.heartbeatMs();
    }

    @Scheduled(fixedDelayString = "${hooksmith.worker.heartbeat-ms}")
    public void beat() {
        jdbc.sql("""
                INSERT INTO worker_heartbeat (worker_id, heartbeat)
                VALUES (?, now())
                ON CONFLICT (worker_id) DO UPDATE SET heartbeat = now()
                """)
                .param(workerId)
                .update();
    }

    public long intervalMs() {
        return intervalMs;
    }
}
