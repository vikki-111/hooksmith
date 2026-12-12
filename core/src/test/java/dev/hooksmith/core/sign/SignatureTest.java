package dev.hooksmith.core.sign;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

/**
 * The vector in SPEC.md §2.4 was verified independently with openssl and Python hmac.
 * If this test passes, the Java signer has to agree with two non-Java implementations.
 */
class SignatureTest {

    private static final String SECRET = "whsec_test_secret_123";
    private static final long TIMESTAMP = 1700000000L;
    private static final byte[] BODY = "{\"type\":\"order.shipped\",\"order_id\":42}".getBytes(UTF_8);
    private static final String EXPECTED =
            "v1=37333f76add3277fd6d4821ad6e9809bb13ea348b1904584c486751b6dc086df";

    @Test
    void knownVectorProducesTheExactHeader() {
        assertThat(HmacSigner.sign(SECRET, TIMESTAMP, BODY)).isEqualTo(EXPECTED);
    }

    @Test
    void changingTheTimestampChangesTheSignature() {
        assertThat(HmacSigner.sign(SECRET, TIMESTAMP + 1, BODY)).isNotEqualTo(EXPECTED);
    }

    @Test
    void changingTheBodyChangesTheSignature() {
        assertThat(HmacSigner.sign(SECRET, TIMESTAMP, "{}".getBytes(UTF_8))).isNotEqualTo(EXPECTED);
    }

    @Test
    void verifyAcceptsTheCorrectHeaderAndRejectsEverythingElse() {
        assertThat(HmacSigner.verify(SECRET, TIMESTAMP, BODY, EXPECTED)).isTrue();
        assertThat(HmacSigner.verify("whsec_wrong", TIMESTAMP, BODY, EXPECTED)).isFalse();
        assertThat(HmacSigner.verify(SECRET, TIMESTAMP + 1, BODY, EXPECTED)).isFalse();
        assertThat(HmacSigner.verify(SECRET, TIMESTAMP, "{}".getBytes(UTF_8), EXPECTED)).isFalse();
    }

    @Test
    void verifyRejectsUppercaseHex() {
        String uppercase = "v1=" + EXPECTED.substring(3).toUpperCase();

        assertThat(HmacSigner.verify(SECRET, TIMESTAMP, BODY, uppercase)).isFalse();
    }

    @Test
    void verifyRejectsMalformedOrMissingHeaders() {
        assertThat(HmacSigner.verify(SECRET, TIMESTAMP, BODY, null)).isFalse();
        assertThat(HmacSigner.verify(SECRET, TIMESTAMP, BODY, "")).isFalse();
        assertThat(HmacSigner.verify(SECRET, TIMESTAMP, BODY, "v1=")).isFalse();
        assertThat(HmacSigner.verify(SECRET, TIMESTAMP, BODY, "v1=zz")).isFalse();
        assertThat(HmacSigner.verify(SECRET, TIMESTAMP, BODY, "v2=" + EXPECTED.substring(3))).isFalse();
        assertThat(HmacSigner.verify(SECRET, TIMESTAMP, BODY, EXPECTED + "00")).isFalse();
    }

    @Test
    void signedHeaderIsExactlySixtySevenChars() {
        String header = HmacSigner.sign(SECRET, TIMESTAMP, BODY);

        assertThat(header).hasSize(3 + 64).startsWith("v1=");
    }
}
