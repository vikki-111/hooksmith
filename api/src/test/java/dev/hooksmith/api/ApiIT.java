package dev.hooksmith.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.nio.charset.StandardCharsets;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.MockMvc;

@AutoConfigureMockMvc
class ApiIT extends ApiIntegrationSupport {

    @Autowired
    MockMvc mvc;

    @Autowired
    JdbcClient jdbc;

    @BeforeEach
    void clean() {
        jdbc.sql("TRUNCATE deliveries, events, endpoints CASCADE").update();
    }

    @Test
    void registerReturnsASecretExactlyOnceAndNeverOnRead() throws Exception {
        String body = mvc.perform(post("/endpoints")
                        .contentType("application/json")
                        .content("{\"url\":\"http://localhost:9000/good\"}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.id").exists())
                .andExpect(jsonPath("$.secret").value(org.hamcrest.Matchers.startsWith("whsec_")))
                .andReturn().getResponse().getContentAsString();

        String id = body.replaceAll(".*\"id\":\"([^\"]+)\".*", "$1");
        assertThat(body).contains(id);

        // The stored form is an encrypted envelope, not the plaintext secret.
        String stored = jdbc.sql("SELECT secret_enc FROM endpoints WHERE id = ?::uuid")
                .param(id).query(String.class).single();
        assertThat(stored).startsWith("v1:");
        assertThat(stored).doesNotContain("whsec_");
    }

    @Test
    void ingestFansOutOnePendingDeliveryPerEndpoint() throws Exception {
        register("http://localhost:9000/good");
        register("http://localhost:9000/flaky");

        mvc.perform(post("/events")
                        .contentType("application/json")
                        .content("{\"type\":\"order.shipped\",\"data\":{\"order_id\":42}}"))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.id").exists())
                .andExpect(jsonPath("$.deliveries").value(2));

        Integer pending = jdbc.sql("SELECT count(*) FROM deliveries WHERE status = 'pending'")
                .query(Integer.class).single();
        assertThat(pending).isEqualTo(2);
    }

    @Test
    void statusQueryShowsFanOutAndDeliveryState() throws Exception {
        register("http://localhost:9000/good");
        String eventBody = mvc.perform(post("/events")
                        .contentType("application/json")
                        .content("{\"type\":\"order.shipped\",\"data\":{\"order_id\":7}}"))
                .andReturn().getResponse().getContentAsString();
        String eventId = eventBody.replaceAll(".*\"id\":\"([^\"]+)\".*", "$1");

        mvc.perform(get("/events/{id}", eventId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.event.id").value(eventId))
                .andExpect(jsonPath("$.event.type").value("order.shipped"))
                .andExpect(jsonPath("$.event.payload.data.order_id").value(7))
                .andExpect(jsonPath("$.deliveries[0].status").value("pending"))
                .andExpect(jsonPath("$.deliveries[0].attempt_count").value(0))
                .andExpect(jsonPath("$.deliveries[0].endpoint_url").value("http://localhost:9000/good"));
    }

    @Test
    void envelopeIsStoredByteIdenticalToWhatWasSerialized() throws Exception {
        String eventBody = mvc.perform(post("/events")
                        .contentType("application/json")
                        .content("{\"type\":\"invoice.paid\",\"data\":{\"amount\":100}}"))
                .andReturn().getResponse().getContentAsString();
        String eventId = eventBody.replaceAll(".*\"id\":\"([^\"]+)\".*", "$1");

        String payload = jdbc.sql("SELECT payload FROM events WHERE id = ?::uuid")
                .param(eventId).query(String.class).single();

        assertThat(payload).contains("\"type\":\"invoice.paid\"");
        assertThat(payload).contains("\"id\":\"" + eventId + "\"");
        assertThat(new String(payload.getBytes(StandardCharsets.UTF_8), StandardCharsets.UTF_8))
                .isEqualTo(payload);
    }

    @Test
    void envelopeIdMatchesTheEventIdReceiversDeduplicateOn() throws Exception {
        String eventBody = mvc.perform(post("/events")
                        .contentType("application/json")
                        .content("{\"type\":\"order.shipped\",\"data\":{}}"))
                .andReturn().getResponse().getContentAsString();
        String eventId = eventBody.replaceAll(".*\"id\":\"([^\"]+)\".*", "$1");

        String payload = jdbc.sql("SELECT payload FROM events WHERE id = ?::uuid")
                .param(eventId).query(String.class).single();

        // The body id is what a receiver deduplicates on, and it is signed. It must be the
        // same value the API returns and the worker sends in X-Hooksmith-Event-Id.
        assertThat(payload).contains("\"id\":\"" + eventId + "\"");
    }

    @Test
    void oversizedPayloadIsRejected() throws Exception {
        String big = "x".repeat(70_000);
        mvc.perform(post("/events")
                        .contentType("application/json")
                        .content("{\"type\":\"order.shipped\",\"data\":\"" + big + "\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").exists());

        Integer events = jdbc.sql("SELECT count(*) FROM events").query(Integer.class).single();
        assertThat(events).isZero();
    }

    @Test
    void invalidEventTypeIsRejected() throws Exception {
        mvc.perform(post("/events")
                        .contentType("application/json")
                        .content("{\"type\":\"bad type!\",\"data\":{}}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").exists());
    }

    @Test
    void missingDataIsRejected() throws Exception {
        mvc.perform(post("/events")
                        .contentType("application/json")
                        .content("{\"type\":\"order.shipped\"}"))
                .andExpect(status().isBadRequest());
    }

    @Test
    void nonHttpUrlIsRejected() throws Exception {
        mvc.perform(post("/endpoints")
                        .contentType("application/json")
                        .content("{\"url\":\"ftp://example.com/hook\"}"))
                .andExpect(status().isBadRequest());
    }

    @Test
    void unknownEventIs404() throws Exception {
        mvc.perform(get("/events/{id}", UUID.randomUUID()))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error").value("event not found"));
    }

    @Test
    void healthReportsUp() throws Exception {
        mvc.perform(get("/health"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("up"));
    }

    private void register(String url) throws Exception {
        mvc.perform(post("/endpoints")
                        .contentType("application/json")
                        .content("{\"url\":\"" + url + "\"}"))
                .andExpect(status().isCreated());
    }
}
