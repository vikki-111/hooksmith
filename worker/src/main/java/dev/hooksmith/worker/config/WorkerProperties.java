package dev.hooksmith.worker.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "hooksmith.worker")
public record WorkerProperties(
        int poolSize,
        int maxAttempts,
        long backoffBaseMs,
        long backoffCapMs,
        long connectTimeoutMs,
        long requestTimeoutMs,
        long leaseMs,
        long pollMs,
        long reclaimMs,
        int perEndpointLimit,
        long heartbeatMs) {
}
