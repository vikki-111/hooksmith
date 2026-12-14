package dev.hooksmith.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.MockMvc;

@AutoConfigureMockMvc
class DeadLetterIT extends ApiIntegrationSupport {

    @Autowired
    MockMvc mvc;

    @Autowired
    JdbcClient jdbc;

    @BeforeEach
    void clean() {
        jdbc.sql("TRUNCATE delivery_attempts, deliveries, events, endpoints CASCADE").update();
    }

    @Test
    void deadDeliveriesAreListable() throws Exception {
        UUID dead = deadDelivery();
        deadDelivery();

        mvc.perform(get("/dead"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(2))
                .andExpect(jsonPath("$[0].status").doesNotExist())
                .andExpect(jsonPath("$[0].attempt_count").value(5))
                .andExpect(jsonPath("$[0].last_status").value(500));
        assertThat(dead).isNotNull();
    }

    @Test
    void replayCreatesANewDeliveryAndKeepsTheOriginal() throws Exception {
        UUID dead = deadDelivery();

        String body = mvc.perform(post("/deliveries/{id}/replay", dead))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.delivery_id").exists())
                .andExpect(jsonPath("$.replay_of").value(dead.toString()))
                .andExpect(jsonPath("$.status").value("pending"))
                .andReturn().getResponse().getContentAsString();

        String replayed = body.replaceAll(".*\"delivery_id\":\"([^\"]+)\".*", "$1");

        var row = jdbc.sql("""
                SELECT status, attempt_count, replay_of, event_id, endpoint_id
                FROM deliveries WHERE id = ?::uuid
                """).param(replayed).query().singleRow();

        assertThat(row.get("status")).isEqualTo("pending");
        assertThat(row.get("attempt_count")).isEqualTo(0);
        assertThat(row.get("replay_of")).isEqualTo(dead);

        // The original stays dead and keeps its history.
        var original = jdbc.sql("SELECT status, attempt_count FROM deliveries WHERE id = ?")
                .param(dead).query().singleRow();
        assertThat(original.get("status")).isEqualTo("dead");
        assertThat(original.get("attempt_count")).isEqualTo(5);
    }

    @Test
    void replayReusesTheSameEventSoReceiverDedupeStillApplies() throws Exception {
        UUID dead = deadDelivery();
        UUID originalEvent = jdbc.sql("SELECT event_id FROM deliveries WHERE id = ?")
                .param(dead).query(UUID.class).single();

        mvc.perform(post("/deliveries/{id}/replay", dead)).andExpect(status().isOk());

        UUID replayedEvent = jdbc.sql("SELECT event_id FROM deliveries WHERE replay_of = ?")
                .param(dead).query(UUID.class).single();
        assertThat(replayedEvent).isEqualTo(originalEvent);
    }

    @Test
    void replayingAnUnknownDeliveryIs404() throws Exception {
        mvc.perform(post("/deliveries/{id}/replay", UUID.randomUUID()))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error").value("delivery not found"));
    }

    @Test
    void replayingANonDeadDeliveryIs400() throws Exception {
        UUID pending = pendingDelivery();

        mvc.perform(post("/deliveries/{id}/replay", pending))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").exists());
    }

    @Test
    void attemptHistoryIsExposedPerDelivery() throws Exception {
        UUID dead = deadDelivery();
        for (int i = 1; i <= 3; i++) {
            jdbc.sql("""
                    INSERT INTO delivery_attempts
                        (delivery_id, attempt, started_at, duration_ms, http_status, error, outcome)
                    VALUES (?, ?, now(), ?, ?, ?, 'failed')
                    """)
                    .params(dead, i, 100 + i, 500 + i, "HTTP " + (500 + i))
                    .update();
        }

        mvc.perform(get("/deliveries/{id}/attempts", dead))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(3))
                .andExpect(jsonPath("$[0].attempt").value(1))
                .andExpect(jsonPath("$[0].http_status").value(501))
                .andExpect(jsonPath("$[2].attempt").value(3))
                .andExpect(jsonPath("$[2].outcome").value("failed"));
    }

    @Test
    void attemptsForUnknownDeliveryIs404() throws Exception {
        mvc.perform(get("/deliveries/{id}/attempts", UUID.randomUUID()))
                .andExpect(status().isNotFound());
    }

    private UUID deadDelivery() {
        UUID endpoint = registerEndpoint();
        UUID event = UUID.randomUUID();
        jdbc.sql("INSERT INTO events (id, type, payload) VALUES (?, 'order.shipped', '{}')")
                .param(event).update();
        UUID delivery = UUID.randomUUID();
        jdbc.sql("""
                INSERT INTO deliveries (id, event_id, endpoint_id, status, attempt_count,
                                        last_status, last_error)
                VALUES (?, ?, ?, 'dead', 5, 500, 'HTTP 500')
                """)
                .params(delivery, event, endpoint).update();
        return delivery;
    }

    private UUID pendingDelivery() {
        UUID endpoint = registerEndpoint();
        UUID event = UUID.randomUUID();
        jdbc.sql("INSERT INTO events (id, type, payload) VALUES (?, 'order.shipped', '{}')")
                .param(event).update();
        UUID delivery = UUID.randomUUID();
        jdbc.sql("""
                INSERT INTO deliveries (id, event_id, endpoint_id, status, attempt_count, next_attempt_at)
                VALUES (?, ?, ?, 'pending', 0, now())
                """)
                .params(delivery, event, endpoint).update();
        return delivery;
    }

    private UUID registerEndpoint() {
        UUID id = UUID.randomUUID();
        jdbc.sql("INSERT INTO endpoints (id, url, secret_enc) VALUES (?, ?, 'v1:x')")
                .params(id, "http://localhost:9000/graveyard").update();
        return id;
    }
}
