package dev.hooksmith.core.sign;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Objects;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * Contract: SPEC.md §2.2. The vector in SPEC.md §2.4 is the gate.
 */
public final class HmacSigner {

    private static final String ALGORITHM = "HmacSHA256";
    private static final String PREFIX = "v1=";
    private static final int SIGNATURE_BYTES = 32;

    private HmacSigner() {
    }

    /**
     * @return {@code "v1=" + lowercase_hex(HMAC-SHA256(secret, timestamp + "." + body))}
     */
    public static String sign(String secret, long timestamp, byte[] body) {
        return PREFIX + HexFormat.of().formatHex(hmac(secret, timestamp, body));
    }

    /**
     * Recomputes the raw HMAC and compares 32 bytes in constant time.
     * The provided header is decoded first, so comparison length never depends on
     * attacker-controlled input. Malformed hex is rejected immediately.
     */
    public static boolean verify(String secret, long timestamp, byte[] body, String signatureHeader) {
        if (signatureHeader == null || !signatureHeader.startsWith(PREFIX)) {
            return false;
        }
        String hex = signatureHeader.substring(PREFIX.length());
        if (!isLowercaseHex(hex)) {
            return false;
        }
        byte[] provided;
        try {
            provided = HexFormat.of().parseHex(hex);
        } catch (IllegalArgumentException e) {
            return false;
        }
        if (provided.length != SIGNATURE_BYTES) {
            return false;
        }
        return MessageDigest.isEqual(hmac(secret, timestamp, body), provided);
    }

    private static boolean isLowercaseHex(String s) {
        if (s.length() != SIGNATURE_BYTES * 2) {
            return false;
        }
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (!((c >= '0' && c <= '9') || (c >= 'a' && c <= 'f'))) {
                return false;
            }
        }
        return true;
    }

    private static byte[] hmac(String secret, long timestamp, byte[] body) {
        Objects.requireNonNull(secret, "secret");
        Objects.requireNonNull(body, "body");

        byte[] timestampBytes = Long.toString(timestamp).getBytes(StandardCharsets.US_ASCII);
        byte[] canonical = new byte[timestampBytes.length + 1 + body.length];
        System.arraycopy(timestampBytes, 0, canonical, 0, timestampBytes.length);
        canonical[timestampBytes.length] = '.';
        System.arraycopy(body, 0, canonical, timestampBytes.length + 1, body.length);

        try {
            Mac mac = Mac.getInstance(ALGORITHM);
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), ALGORITHM));
            return mac.doFinal(canonical);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(ALGORITHM + " not available", e);
        }
    }
}
