package dev.hooksmith.core.secret;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.security.SecureRandom;
import java.util.Base64;
import org.junit.jupiter.api.Test;

class SecretCipherTest {

    private static final byte[] KEY = new byte[32];

    static {
        new SecureRandom().nextBytes(KEY);
    }

    private final SecretCipher cipher = new SecretCipher(KEY);

    @Test
    void roundTripsAPlaintext() {
        String secret = "whsec_0123456789abcdef";
        String stored = cipher.encrypt(secret);

        assertThat(stored).startsWith("v1:");
        assertThat(stored).doesNotContain(secret);
        assertThat(cipher.decrypt(stored)).isEqualTo(secret);
    }

    @Test
    void producesADifferentEnvelopeEachTime() {
        String secret = "whsec_same";
        assertThat(cipher.encrypt(secret)).isNotEqualTo(cipher.encrypt(secret));
    }

    @Test
    void rejectsTamperedCiphertext() {
        String stored = cipher.encrypt("whsec_secret");
        String body = stored.substring("v1:".length());
        byte[] packed = java.util.Base64.getDecoder().decode(body);
        packed[packed.length / 2] ^= 0x01;
        String tampered = "v1:" + java.util.Base64.getEncoder().encodeToString(packed);

        assertThatThrownBy(() -> cipher.decrypt(tampered))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("decryption failed");
    }

    @Test
    void rejectsWrongKey() {
        byte[] otherKey = new byte[32];
        otherKey[0] = 1;
        String stored = cipher.encrypt("whsec_secret");

        assertThatThrownBy(() -> new SecretCipher(otherKey).decrypt(stored))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void rejectsNonV1Envelope() {
        assertThatThrownBy(() -> cipher.decrypt("v2:whatever"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void rejectsWrongKeyLength() {
        assertThatThrownBy(() -> new SecretCipher(new byte[16]))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void buildsFromBase64() {
        String encoded = Base64.getEncoder().encodeToString(KEY);
        SecretCipher fromString = SecretCipher.fromBase64(encoded);

        assertThat(fromString.decrypt(cipher.encrypt("whsec_x"))).isEqualTo("whsec_x");
    }

    @Test
    void rejectsMissingBase64Key() {
        assertThatThrownBy(() -> SecretCipher.fromBase64(" "))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("required");
    }

    @Test
    void preservesNonAsciiPlaintext() {
        String secret = "whsec_ünïcode_✓";
        assertThat(cipher.decrypt(cipher.encrypt(secret))).isEqualTo(secret);
        assertThat(cipher.encrypt(secret).getBytes(UTF_8)).isNotEmpty();
    }
}
