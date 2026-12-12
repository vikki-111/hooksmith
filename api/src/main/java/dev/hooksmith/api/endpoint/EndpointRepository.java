package dev.hooksmith.api.endpoint;

import dev.hooksmith.core.secret.SecretCipher;
import java.net.URI;
import java.net.URISyntaxException;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Repository
public class EndpointRepository {

    private final JdbcClient jdbc;

    public EndpointRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public Endpoint insert(UUID id, String url, String secretEnc, Instant createdAt) {
        jdbc.sql("INSERT INTO endpoints (id, url, secret_enc, created_at) VALUES (?, ?, ?, ?)")
                .params(id, url, secretEnc, java.time.OffsetDateTime.ofInstant(createdAt, java.time.ZoneOffset.UTC))
                .update();
        return new Endpoint(id, url, secretEnc, createdAt);
    }

    /** Endpoint IDs and URLs only; the secret is not needed for fan-out. */
    public List<EndpointRef> findAllRefs() {
        return jdbc.sql("SELECT id, url FROM endpoints ORDER BY created_at, id")
                .query((rs, n) -> new EndpointRef(rs.getObject("id", UUID.class), rs.getString("url")))
                .list();
    }

    public record Endpoint(UUID id, String url, String secretEnc, Instant createdAt) {
    }

    public record EndpointRef(UUID id, String url) {
    }
}
