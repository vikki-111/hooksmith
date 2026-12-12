package dev.hooksmith.core.sign;

/**
 * Contract: SPEC.md §2.2.
 * Stub only — the test below is the gate. Implementation is Vikki's.
 */
public final class HmacSigner {

    private HmacSigner() {
    }

    /**
     * @return {@code "v1=" + lowercase_hex(HMAC-SHA256(secret, timestamp + "." + body))}
     */
    public static String sign(String secret, long timestamp, byte[] body) {
        throw new UnsupportedOperationException("not implemented yet");
    }

    /**
     * Recomputes the signature and compares in constant time.
     */
    public static boolean verify(String secret, long timestamp, byte[] body, String signatureHeader) {
        throw new UnsupportedOperationException("not implemented yet");
    }
}
