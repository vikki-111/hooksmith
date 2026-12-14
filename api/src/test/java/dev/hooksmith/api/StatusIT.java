package dev.hooksmith.api;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.MockMvc;

@AutoConfigureMockMvc
class StatusIT extends ApiIntegrationSupport {

    @Autowired
    MockMvc mvc;

    @Autowired
    JdbcClient jdbc;

    @BeforeEach
    void clean() {
        jdbc.sql("TRUNCATE delivery_attempts, deliveries, events, endpoints, worker_heartbeat CASCADE")
                .update();
    }

    @Test
    void degradedWhenNoWorkerHasEverBeat() throws Exception {
        mvc.perform(get("/status"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("degraded"))
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("no worker heartbeat")))
                .andExpect(jsonPath("$.backlog").value(0));
    }

    @Test
    void upWhenAHeartbeatIsFresh() throws Exception {
        jdbc.sql("INSERT INTO worker_heartbeat (worker_id, heartbeat) VALUES ('w1', now())").update();

        mvc.perform(get("/status"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("up"))
                .andExpect(jsonPath("$.last_heartbeat").exists());
    }

    @Test
    void degradedWhenTheHeartbeatIsStale() throws Exception {
        jdbc.sql("INSERT INTO worker_heartbeat (worker_id, heartbeat) VALUES ('w1', ?)")
                .param(java.time.OffsetDateTime.ofInstant(
                        Instant.now().minus(5, ChronoUnit.MINUTES), java.time.ZoneOffset.UTC))
                .update();

        mvc.perform(get("/status"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("degraded"));
    }

    @Test
    void reportsBacklogInFlightAndDeadCounts() throws Exception {
        UUID endpoint = endpoint();
        delivery(endpoint, "pending", 0);
        delivery(endpoint, "pending", 0);
        delivery(endpoint, "sending", 1);
        delivery(endpoint, "dead", 5);

        mvc.perform(get("/status"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.backlog").value(2))
                .andExpect(jsonPath("$.in_flight").value(1))
                .andExpect(jsonPath("$.dead").value(1))
                .andExpect(jsonPath("$.oldest_due").exists());
    }

    @Test
    void endpointDeliveriesAreListedNewestFirstWithPagination() throws Exception {
        UUID endpoint = endpoint();
        for (int i = 0; i < 3; i++) {
            delivery(endpoint, "delivered", 1);
        }

        mvc.perform(get("/endpoints/{id}/deliveries", endpoint).param("limit", "2"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(2))
                .andExpect(jsonPath("$[0].endpoint_id").value(endpoint.toString()))
                .andExpect(jsonPath("$[0].event_type").value("order.shipped"))
                .andExpect(jsonPath("$[0].status").value("delivered"));

        mvc.perform(get("/endpoints/{id}/deliveries", endpoint)
                        .param("limit", "2").param("offset", "2"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(1));
    }

    private UUID endpoint() {
        UUID id = UUID.randomUUID();
        jdbc.sql("INSERT INTO endpoints (id, url, secret_enc) VALUES (?, ?, 'v1:x')")
                .params(id, "http://localhost:9000/good").update();
        return id;
    }

    private void delivery(UUID endpointId, String status, int attempts) {
        UUID event = UUID.randomUUID();
        jdbc.sql("INSERT INTO events (id, type, payload) VALUES (?, 'order.shipped', '{}')")
                .param(event).update();
        UUID delivery = UUID.randomUUID();
        String nextAttempt = "pending".equals(status) ? "now()" : "null";
        jdbc.sql("""
                INSERT INTO deliveries (id, event_id, endpoint_id, status, attempt_count, next_attempt_at)
                VALUES (?, ?, ?, ?, ?, %s)
                """.formatted(nextAttempt))
                .params(delivery, event, endpointId, status, attempts).update();
    }
}
