package dev.hooksmith.api.endpoint;

import dev.hooksmith.core.secret.SecretCipher;
import java.net.URI;
import java.net.URISyntaxException;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.HexFormat;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class EndpointService {

    private static final int SECRET_BYTES = 32;

    private final EndpointRepository repository;
    private final SecretCipher cipher;
    private final SecureRandom random = new SecureRandom();

    public EndpointService(EndpointRepository repository, SecretCipher cipher) {
        this.repository = repository;
        this.cipher = cipher;
    }

    @Transactional
    public Registered register(String url) {
        validateUrl(url);
        UUID id = UUID.randomUUID();
        Instant now = Instant.now();
        String secret = "whsec_" + HexFormat.of().formatHex(randomBytes(SECRET_BYTES));
        repository.insert(id, url, cipher.encrypt(secret), now);
        return new Registered(id, url, secret, now);
    }

    private void validateUrl(String url) {
        try {
            URI uri = new URI(url);
            String scheme = uri.getScheme();
            if (scheme == null || !(scheme.equals("http") || scheme.equals("https"))) {
                throw new IllegalArgumentException("url must be an absolute http or https URL");
            }
            if (uri.getHost() == null) {
                throw new IllegalArgumentException("url must include a host");
            }
        } catch (URISyntaxException e) {
            throw new IllegalArgumentException("url is not a valid URI: " + url);
        }
    }

    private byte[] randomBytes(int n) {
        byte[] bytes = new byte[n];
        random.nextBytes(bytes);
        return bytes;
    }

    public record Registered(UUID id, String url, String secret, Instant createdAt) {
    }
}
