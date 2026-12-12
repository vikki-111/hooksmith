package dev.hooksmith.worker.config;

import dev.hooksmith.core.retry.Backoff;
import dev.hooksmith.core.secret.SecretCipher;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.concurrent.ThreadLocalRandom;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class WorkerConfig {

    @Bean
    public SecretCipher secretCipher(@Value("${hooksmith.secret-key}") String base64Key) {
        return SecretCipher.fromBase64(base64Key);
    }

    @Bean
    public Backoff backoff(WorkerProperties properties) {
        return new Backoff(
                Duration.ofMillis(properties.backoffBaseMs()),
                Duration.ofMillis(properties.backoffCapMs()),
                properties.maxAttempts(),
                ThreadLocalRandom.current());
    }

    @Bean
    public HttpClient httpClient(WorkerProperties properties) {
        return HttpClient.newBuilder()
                .connectTimeout(Duration.ofMillis(properties.connectTimeoutMs()))
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
    }
}
