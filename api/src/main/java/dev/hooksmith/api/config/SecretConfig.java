package dev.hooksmith.api.config;

import dev.hooksmith.core.secret.SecretCipher;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class SecretConfig {

    @Bean
    public SecretCipher secretCipher(@Value("${hooksmith.secret-key}") String base64Key) {
        return SecretCipher.fromBase64(base64Key);
    }
}
