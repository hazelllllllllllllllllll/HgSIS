package org.hydrogen.hub.ingest;

import java.nio.charset.StandardCharsets;
import java.security.InvalidKeyException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * Verifies inbound HMAC-SHA256 signatures and replay windows for County Hub snapshot ingestion.
 *
 * <p>Wire contract matches {@code WebhookSigner}:
 * <ul>
 *   <li>{@value #HEADER_TIMESTAMP}: unsigned ASCII epoch seconds, accepted only within {@code ±5}
 *       minutes (configurable) of the hub server clock.
 *   <li>{@value #HEADER_SIGNATURE}: {@code sha256=<64 hex chars>} over {@code HMAC-SHA256(secret,
 *       "<timestamp>.<raw body bytes>")}, verified with constant-time {@link
 *       MessageDigest#isEqual(byte[], byte[])}.
 * </ul>
 *
 * <p>Per-district secrets are resolved from {@code hydrogen.hub.ingest.secrets.<districtSlug>}.
 * Unknown or unconfigured districts fail closed.
 */
public final class CountyIngestSignatureVerifier {

    public static final String HEADER_TIMESTAMP = "X-Hydrogen-Timestamp";
    public static final String HEADER_SIGNATURE = "X-Hydrogen-Signature-256";
    public static final String HEADER_DISTRICT = "X-Hydrogen-District";
    public static final String SIGNATURE_PREFIX = "sha256=";
    public static final Duration DEFAULT_TOLERANCE = Duration.ofMinutes(5);

    private static final String HMAC_ALGORITHM = "HmacSHA256";
    private static final int MAX_TIMESTAMP_DIGITS = 12;
    private static final int MAC_HEX_LENGTH = 64;

    public enum VerificationStatus {
        VALID,
        MALFORMED_TIMESTAMP,
        MALFORMED_SIGNATURE,
        UNKNOWN_OR_UNCONFIGURED_DISTRICT,
        SIGNATURE_MISMATCH,
        TIMESTAMP_OUTSIDE_WINDOW
    }

    private final Map<String, byte[]> secretsByDistrict;
    private final Clock clock;
    private final Duration tolerance;

    public CountyIngestSignatureVerifier(CountyIngestProperties properties, Clock clock) {
        this(
                Objects.requireNonNull(properties, "properties").getSecrets(),
                clock,
                properties.getMaxClockSkew());
    }

    public CountyIngestSignatureVerifier(Map<String, String> secretsByDistrict, Clock clock, Duration tolerance) {
        Objects.requireNonNull(secretsByDistrict, "secretsByDistrict");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.tolerance = Objects.requireNonNull(tolerance, "tolerance");
        if (tolerance.isNegative()) {
            throw new IllegalArgumentException("tolerance must be non-negative");
        }
        Map<String, byte[]> normalized = new LinkedHashMap<>();
        for (Map.Entry<String, String> entry : secretsByDistrict.entrySet()) {
            String slug = entry.getKey();
            String rawSecret = entry.getValue();
            if (slug != null && !slug.isBlank() && rawSecret != null && !rawSecret.isBlank()) {
                normalized.put(
                        slug.trim().toLowerCase(Locale.ROOT),
                        rawSecret.trim().getBytes(StandardCharsets.UTF_8));
            }
        }
        this.secretsByDistrict = Map.copyOf(normalized);
    }

    /** Returns {@code true} if {@code header} is syntactically a valid epoch-seconds timestamp. */
    public static boolean isValidTimestampHeader(String header) {
        return parseTimestamp(header) != null;
    }

    /** Returns {@code true} if {@code header} is syntactically {@code sha256=<64 hex chars>}. */
    public static boolean isValidSignatureHeader(String header) {
        return parseSignature(header) != null;
    }

    /**
     * Verifies HMAC-SHA256 signature and symmetric replay window against the exact raw request
     * bytes. Never throws for untrusted header or body content.
     */
    public VerificationStatus verify(
            String districtSlug, String timestampHeader, String signatureHeader, byte[] rawBody) {
        return verifyAt(districtSlug, timestampHeader, signatureHeader, rawBody, Instant.now(clock));
    }

    /** Overload accepting an explicit reference instant for deterministic testing. */
    public VerificationStatus verifyAt(
            String districtSlug,
            String timestampHeader,
            String signatureHeader,
            byte[] rawBody,
            Instant now) {
        Objects.requireNonNull(now, "now");
        byte[] body = rawBody == null ? new byte[0] : rawBody;

        Long timestamp = parseTimestamp(timestampHeader);
        if (timestamp == null) {
            return VerificationStatus.MALFORMED_TIMESTAMP;
        }
        byte[] presented = parseSignature(signatureHeader);
        if (presented == null) {
            return VerificationStatus.MALFORMED_SIGNATURE;
        }
        if (districtSlug == null || districtSlug.isBlank()) {
            return VerificationStatus.UNKNOWN_OR_UNCONFIGURED_DISTRICT;
        }
        byte[] secretBytes = secretsByDistrict.get(districtSlug.trim().toLowerCase(Locale.ROOT));
        if (secretBytes == null || secretBytes.length == 0) {
            return VerificationStatus.UNKNOWN_OR_UNCONFIGURED_DISTRICT;
        }

        byte[] expected = computeMac(secretBytes, timestampHeader, body);
        if (!MessageDigest.isEqual(expected, presented)) {
            return VerificationStatus.SIGNATURE_MISMATCH;
        }

        long skewSeconds = Math.abs(now.getEpochSecond() - timestamp);
        if (skewSeconds > tolerance.getSeconds()) {
            return VerificationStatus.TIMESTAMP_OUTSIDE_WINDOW;
        }
        return VerificationStatus.VALID;
    }

    /** Computes the {@code sha256=<hex>} signature for {@code timestamp + "." + rawBody}. */
    public static String sign(String secret, long epochSeconds, byte[] rawBody) {
        Objects.requireNonNull(secret, "secret");
        byte[] body = rawBody == null ? new byte[0] : rawBody;
        byte[] mac = computeMac(
                secret.getBytes(StandardCharsets.UTF_8), Long.toString(epochSeconds), body);
        return SIGNATURE_PREFIX + HexFormat.of().formatHex(mac);
    }

    public boolean hasSecretForDistrict(String districtSlug) {
        if (districtSlug == null || districtSlug.isBlank()) {
            return false;
        }
        return secretsByDistrict.containsKey(districtSlug.trim().toLowerCase(Locale.ROOT));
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
        if (header == null
                || !header.startsWith(SIGNATURE_PREFIX)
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

    private static byte[] computeMac(byte[] secretBytes, String timestamp, byte[] body) {
        byte[] keyCopy = Arrays.copyOf(secretBytes, secretBytes.length);
        try {
            Mac mac = Mac.getInstance(HMAC_ALGORITHM);
            mac.init(new SecretKeySpec(keyCopy, HMAC_ALGORITHM));
            mac.update(timestamp.getBytes(StandardCharsets.US_ASCII));
            mac.update((byte) '.');
            mac.update(body);
            return mac.doFinal();
        } catch (NoSuchAlgorithmException | InvalidKeyException e) {
            throw new IllegalStateException("HmacSHA256 unavailable", e);
        } finally {
            Arrays.fill(keyCopy, (byte) 0);
        }
    }

    @Override
    public String toString() {
        return "CountyIngestSignatureVerifier[configuredDistricts="
                + secretsByDistrict.size()
                + ", tolerance="
                + tolerance
                + "]";
    }
}
