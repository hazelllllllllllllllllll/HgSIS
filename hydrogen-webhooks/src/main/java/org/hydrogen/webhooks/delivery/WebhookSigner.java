package org.hydrogen.webhooks.delivery;

import java.nio.charset.StandardCharsets;
import java.security.InvalidKeyException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Objects;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * Signs and verifies webhook deliveries.
 *
 * <p>{@code X-Hydrogen-Timestamp} is epoch seconds; {@code X-Hydrogen-Signature-256} and the Rails/5b
 * {@code X-Hydrogen-Signature} both carry {@code sha256=<lowercase hex>} of
 * {@code HMAC-SHA256(secret, "<timestamp>.<raw body bytes>")}. The HMAC key is the UTF-8 bytes of the full
 * {@code whsec_...} string, exactly as Rails' {@code OpenSSL::HMAC.hexdigest} uses it; it is not base64-decoded. Receivers must
 * verify against the exact bytes received, not a re-serialised form. Verification is constant-time on the MAC and
 * rejects timestamps outside a symmetric replay window.
 */
public final class WebhookSigner {

    public static final String HEADER_TIMESTAMP = "X-Hydrogen-Timestamp";
    public static final String HEADER_SIGNATURE = "X-Hydrogen-Signature-256";
    /**
     * The header name of the deployed Rails/5b contract. The dispatcher sends it alongside {@link #HEADER_SIGNATURE}
     * with the identical {@code sha256=<hex>} value, so existing receivers keep verifying after the cutover.
     */
    public static final String HEADER_SIGNATURE_5B = "X-Hydrogen-Signature";
    public static final String SIGNATURE_PREFIX = "sha256=";
    public static final Duration DEFAULT_TOLERANCE = Duration.ofSeconds(300);

    private static final String HMAC = "HmacSHA256";
    private static final int MAX_TIMESTAMP_DIGITS = 12;
    private static final int MAC_HEX_LENGTH = 64;

    public record SignedHeaders(String timestamp, String signature) {}

    public enum Verification {
        VALID,
        MALFORMED_TIMESTAMP,
        MALFORMED_SIGNATURE,
        SIGNATURE_MISMATCH,
        TIMESTAMP_OUTSIDE_WINDOW
    }

    private WebhookSigner() {}

    public static SignedHeaders sign(SigningSecret secret, long epochSeconds, byte[] rawBody) {
        String timestamp = Long.toString(epochSeconds);
        byte[] mac = mac(secret, timestamp, rawBody);
        return new SignedHeaders(timestamp, SIGNATURE_PREFIX + HexFormat.of().formatHex(mac));
    }

    public static SignedHeaders sign(SigningSecret secret, long epochSeconds, String rawBody) {
        return sign(secret, epochSeconds, rawBody.getBytes(StandardCharsets.UTF_8));
    }

    /** Total: never throws for any header or body content, only returns a {@link Verification}. */
    public static Verification verify(SigningSecret secret, String timestampHeader, String signatureHeader,
                                      byte[] rawBody, Instant now, Duration tolerance) {
        Objects.requireNonNull(secret, "secret");
        Objects.requireNonNull(now, "now");
        Objects.requireNonNull(tolerance, "tolerance");
        byte[] body = rawBody == null ? new byte[0] : rawBody;

        Long timestamp = parseTimestamp(timestampHeader);
        if (timestamp == null) {
            return Verification.MALFORMED_TIMESTAMP;
        }
        byte[] presented = parseSignature(signatureHeader);
        if (presented == null) {
            return Verification.MALFORMED_SIGNATURE;
        }
        byte[] expected = mac(secret, timestampHeader, body);
        if (!MessageDigest.isEqual(expected, presented)) {
            return Verification.SIGNATURE_MISMATCH;
        }
        long skew = Math.abs(now.getEpochSecond() - timestamp);
        if (skew > tolerance.getSeconds()) {
            return Verification.TIMESTAMP_OUTSIDE_WINDOW;
        }
        return Verification.VALID;
    }

    public static Verification verify(SigningSecret secret, String timestampHeader, String signatureHeader,
                                      String rawBody, Instant now, Duration tolerance) {
        byte[] body = rawBody == null ? new byte[0] : rawBody.getBytes(StandardCharsets.UTF_8);
        return verify(secret, timestampHeader, signatureHeader, body, now, tolerance);
    }

    public static boolean isValid(SigningSecret secret, String timestampHeader, String signatureHeader,
                                  String rawBody, Instant now) {
        return verify(secret, timestampHeader, signatureHeader, rawBody, now, DEFAULT_TOLERANCE)
                == Verification.VALID;
    }

    private static Long parseTimestamp(String header) {
        if (header == null || header.isEmpty() || header.length() > MAX_TIMESTAMP_DIGITS) {
            return null;
        }
        for (int i = 0; i < header.length(); i++) {
            char c = header.charAt(i);
            if (c < '0' || c > '9') {
                return null;
            }
        }
        return Long.parseLong(header);
    }

    private static byte[] parseSignature(String header) {
        if (header == null || !header.startsWith(SIGNATURE_PREFIX)
                || header.length() != SIGNATURE_PREFIX.length() + MAC_HEX_LENGTH) {
            return null;
        }
        String hex = header.substring(SIGNATURE_PREFIX.length());
        for (int i = 0; i < hex.length(); i++) {
            char c = hex.charAt(i);
            boolean ok = (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F');
            if (!ok) {
                return null;
            }
        }
        return HexFormat.of().parseHex(hex);
    }

    private static byte[] mac(SigningSecret secret, String timestamp, byte[] body) {
        try {
            Mac mac = Mac.getInstance(HMAC);
            mac.init(new SecretKeySpec(secret.keyBytes(), HMAC));
            mac.update(timestamp.getBytes(StandardCharsets.US_ASCII));
            mac.update((byte) '.');
            mac.update(body);
            return mac.doFinal();
        } catch (NoSuchAlgorithmException | InvalidKeyException e) {
            throw new IllegalStateException("HmacSHA256 unavailable", e);
        }
    }
}
