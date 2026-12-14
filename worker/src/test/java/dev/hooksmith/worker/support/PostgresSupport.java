package dev.hooksmith.worker.support;

import java.time.Instant;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * One Postgres for the whole worker suite. Flyway runs once; tests truncate between cases.
 * Compressed backoff (100ms base) is applied by the tests that need speed, not here.
 */
public abstract class PostgresSupport {

    protected static final PostgreSQLContainer POSTGRES;

    static {
        POSTGRES = new PostgreSQLContainer("postgres:16.15")
                .withDatabaseName("hooksmith")
                .withUsername("hooksmith")
                .withPassword("hooksmith");
        POSTGRES.start();
        Flyway.configure()
                .dataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())
                .locations("classpath:db/migration")
                .load()
                .migrate();
    }

    protected javax.sql.DataSource dataSource() {
        return new org.springframework.jdbc.datasource.DriverManagerDataSource(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
    }

    protected JdbcClient jdbc() {
        return JdbcClient.create(dataSource());
    }

    protected org.springframework.transaction.support.TransactionTemplate transactionTemplate() {
        return new org.springframework.transaction.support.TransactionTemplate(
                new org.springframework.jdbc.datasource.DataSourceTransactionManager(dataSource()));
    }

    protected void truncateAll() {
        JdbcClient jdbc = jdbc();
        jdbc.sql("TRUNCATE delivery_attempts, deliveries, events, endpoints, worker_heartbeat RESTART IDENTITY CASCADE").update();
    }

    protected UUID insertEndpoint(String url) {
        UUID id = UUID.randomUUID();
        jdbc().sql("INSERT INTO endpoints (id, url, secret_enc) VALUES (?, ?, ?)")
                .params(id, url, "v1:not-used-in-these-tests")
                .update();
        return id;
    }

    protected UUID insertEvent(String type, String payload) {
        UUID id = UUID.randomUUID();
        jdbc().sql("INSERT INTO events (id, type, payload) VALUES (?, ?, ?)")
                .params(id, type, payload)
                .update();
        return id;
    }

    protected UUID insertDelivery(UUID eventId, UUID endpointId, String status, int attemptCount,
                                  Instant nextAttemptAt, Instant claimedAt) {
        UUID id = UUID.randomUUID();
        jdbc().sql("""
                INSERT INTO deliveries (id, event_id, endpoint_id, status, attempt_count,
                                        next_attempt_at, claimed_at)
                VALUES (?, ?, ?, ?, ?, ?, ?)
                """)
                .params(id, eventId, endpointId, status, attemptCount,
                        nextAttemptAt == null ? null : java.time.OffsetDateTime.ofInstant(nextAttemptAt, java.time.ZoneOffset.UTC),
                        claimedAt == null ? null : java.time.OffsetDateTime.ofInstant(claimedAt, java.time.ZoneOffset.UTC))
                .update();
        return id;
    }
}
