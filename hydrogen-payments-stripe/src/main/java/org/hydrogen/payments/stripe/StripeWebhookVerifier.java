package org.hydrogen.payments.stripe;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.hydrogen.spi.payments.PaymentGatewayProvider;
import org.hydrogen.spi.payments.PaymentGatewayProvider.VerifiedWebhookEvent;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Cryptographic verifier and event normalizer for inbound Stripe Checkout webhooks.
 *
 * <p>Enforces:
 * <ul>
 *   <li>Case-insensitive lookup of the {@code Stripe-Signature} header;</li>
 *   <li>Parsing of {@code t=<epoch>} and all {@code v1=<hex>} signatures (supporting Stripe
 *       webhook signing secret rotation);</li>
 *   <li>Replay tolerance of {@code ±300} seconds against the supplied {@link Clock};</li>
 *   <li>Constant-time {@link MessageDigest#isEqual(byte[], byte[])} verification of
 *       {@code HMAC-SHA256(t + "." + rawBody, webhookSecret)};</li>
 *   <li>Normalization of Stripe event types to {@link PaymentGatewayProvider} constants.</li>
 * </ul>
 */
public final class StripeWebhookVerifier {

    public static final String SIGNATURE_HEADER = "Stripe-Signature";
    public static final long DEFAULT_TOLERANCE_SECONDS = 300L;

    private StripeWebhookVerifier() {}

    /**
     * Computes a {@code Stripe-Signature} header value ({@code t=<epoch>,v1=<hex>}) for the given
     * webhook secret, epoch timestamp, and raw UTF-8 body bytes.
     */
    public static String signHeader(String webhookSecret, long timestampEpochSec, byte[] rawBody) {
        Objects.requireNonNull(webhookSecret, "webhookSecret");
        Objects.requireNonNull(rawBody, "rawBody");
        if (webhookSecret.isBlank()) {
            throw new IllegalArgumentException("webhookSecret must not be blank.");
        }
        byte[] mac = computeHmacSha256(webhookSecret, timestampEpochSec, rawBody);
        return "t=" + timestampEpochSec + ",v1=" + HexFormat.of().formatHex(mac);
    }

    /**
     * Verifies signature and replay tolerance using {@link #DEFAULT_TOLERANCE_SECONDS} and normalizes
     * the Stripe JSON event payload into a {@link VerifiedWebhookEvent}.
     */
    public static VerifiedWebhookEvent verifyAndParse(
            Map<String, String> headers,
            byte[] rawBody,
            String webhookSecret,
            Clock clock,
            ObjectMapper objectMapper) {
        return verifyAndParse(headers, rawBody, webhookSecret, clock, objectMapper, DEFAULT_TOLERANCE_SECONDS);
    }

    /**
     * Verifies signature and replay tolerance with an explicit tolerance bound and normalizes
     * the Stripe JSON event payload into a {@link VerifiedWebhookEvent}.
     */
    public static VerifiedWebhookEvent verifyAndParse(
            Map<String, String> headers,
            byte[] rawBody,
            String webhookSecret,
            Clock clock,
            ObjectMapper objectMapper,
            long toleranceSeconds) {
        Objects.requireNonNull(clock, "clock");
        Objects.requireNonNull(objectMapper, "objectMapper");
        if (rawBody == null || rawBody.length == 0) {
            throw new IllegalArgumentException("Webhook body is empty.");
        }
        if (webhookSecret == null || webhookSecret.isBlank()) {
            throw new SecurityException("Stripe webhook secret is not configured.");
        }
        if (toleranceSeconds < 0) {
            throw new IllegalArgumentException("toleranceSeconds must be non-negative.");
        }

        String signatureHeader = findHeaderIgnoreCase(headers, SIGNATURE_HEADER);
        if (signatureHeader == null || signatureHeader.isBlank()) {
            throw new SecurityException("Missing Stripe-Signature header.");
        }

        ParsedSignature parsed = parseSignatureHeader(signatureHeader);
        long nowEpochSec = clock.instant().getEpochSecond();
        if (Math.abs(nowEpochSec - parsed.timestampEpochSec()) > toleranceSeconds) {
            throw new SecurityException(
                    "Stripe webhook timestamp is outside the ±" + toleranceSeconds + "s replay tolerance.");
        }

        byte[] expectedMac = computeHmacSha256(webhookSecret, parsed.timestampEpochSec(), rawBody);
        boolean matched = false;
        for (String candidateHex : parsed.v1Signatures()) {
            byte[] candidateBytes = tryDecodeHex(candidateHex);
            if (candidateBytes != null && MessageDigest.isEqual(expectedMac, candidateBytes)) {
                matched = true;
                break;
            }
        }
        if (!matched) {
            throw new SecurityException("Stripe webhook signature verification failed.");
        }

        return parseEventPayload(rawBody, clock, objectMapper);
    }

    private static VerifiedWebhookEvent parseEventPayload(
            byte[] rawBody, Clock clock, ObjectMapper objectMapper) {
        final JsonNode root;
        try {
            root = objectMapper.readTree(rawBody);
        } catch (JacksonException e) {
            throw new IllegalArgumentException("Malformed Stripe webhook JSON payload.", e);
        }
        if (root == null || !root.isObject()) {
            throw new IllegalArgumentException("Stripe webhook payload must be a JSON object.");
        }

        String eventId = root.path("id").asString("").trim();
        String rawType = root.path("type").asString("").trim();
        if (eventId.isEmpty() || rawType.isEmpty()) {
            throw new IllegalArgumentException("Stripe webhook payload is missing required 'id' or 'type' field.");
        }

        long createdEpoch = root.path("created").asLong(0L);
        Instant occurredAt = createdEpoch > 0 ? Instant.ofEpochSecond(createdEpoch) : clock.instant();

        JsonNode obj = root.path("data").path("object");
        JsonNode metadata = obj.path("metadata");

        String intentUuid = firstNonBlank(
                metadata.path("intent_uuid").asString(""),
                obj.path("client_reference_id").asString(""),
                metadata.path("intentUuid").asString(""));

        String providerSessionId = rawType.startsWith("checkout.session.")
                ? firstNonBlank(obj.path("id").asString(""), metadata.path("provider_session_id").asString(""))
                : firstNonBlank(obj.path("checkout_session").asString(""), metadata.path("provider_session_id").asString(""));

        String providerPaymentRef = firstNonBlank(
                obj.path("payment_intent").asString(""),
                obj.path("charge").asString(""),
                obj.path("id").asString(""));

        int amountCents = resolveAmountCents(obj, rawType);
        String normalizedType = normalizeEventType(rawType);
        String summary = providerPaymentRef != null
                ? "Stripe " + rawType + " (" + providerPaymentRef + ")"
                : "Stripe " + rawType;

        return new VerifiedWebhookEvent(
                eventId,
                normalizedType,
                intentUuid,
                providerSessionId,
                providerPaymentRef,
                amountCents,
                occurredAt,
                summary);
    }

    private static int resolveAmountCents(JsonNode obj, String rawType) {
        if ("charge.refunded".equals(rawType) && obj.has("amount_refunded") && obj.path("amount_refunded").isNumber()) {
            return obj.path("amount_refunded").asInt(0);
        }
        if (obj.has("amount_total") && obj.path("amount_total").isNumber()) {
            return obj.path("amount_total").asInt(0);
        }
        if (obj.has("amount") && obj.path("amount").isNumber()) {
            return obj.path("amount").asInt(0);
        }
        if (obj.has("amount_refunded") && obj.path("amount_refunded").isNumber()) {
            return obj.path("amount_refunded").asInt(0);
        }
        return 0;
    }

    static String normalizeEventType(String rawStripeType) {
        return switch (rawStripeType) {
            case "checkout.session.completed" -> PaymentGatewayProvider.EVENT_CHECKOUT_COMPLETED;
            case "checkout.session.expired" -> PaymentGatewayProvider.EVENT_CHECKOUT_EXPIRED;
            case "charge.refunded", "refund.created" -> PaymentGatewayProvider.EVENT_REFUND_SUCCEEDED;
            case "charge.dispute.created" -> PaymentGatewayProvider.EVENT_DISPUTE_CREATED;
            default -> rawStripeType;
        };
    }

    private record ParsedSignature(long timestampEpochSec, List<String> v1Signatures) {}

    private static ParsedSignature parseSignatureHeader(String headerValue) {
        Long timestamp = null;
        List<String> v1Sigs = new ArrayList<>();

        for (String part : headerValue.split(",")) {
            String trimmed = part.trim();
            if (trimmed.isEmpty()) {
                continue;
            }
            int eq = trimmed.indexOf('=');
            if (eq <= 0 || eq == trimmed.length() - 1) {
                continue;
            }
            String key = trimmed.substring(0, eq).trim();
            String value = trimmed.substring(eq + 1).trim();
            if ("t".equals(key)) {
                try {
                    long parsedTs = Long.parseLong(value);
                    if (timestamp != null && timestamp != parsedTs) {
                        throw new SecurityException("Conflicting timestamps in Stripe-Signature header.");
                    }
                    timestamp = parsedTs;
                } catch (NumberFormatException e) {
                    throw new SecurityException("Invalid timestamp in Stripe-Signature header.", e);
                }
            } else if ("v1".equals(key) && !value.isEmpty()) {
                v1Sigs.add(value);
            }
        }

        if (timestamp == null || v1Sigs.isEmpty()) {
            throw new SecurityException("Malformed Stripe-Signature header: expected t=<epoch> and v1=<hex>.");
        }
        return new ParsedSignature(timestamp, List.copyOf(v1Sigs));
    }

    private static byte[] computeHmacSha256(String secret, long timestampEpochSec, byte[] rawBody) {
        byte[] prefix = (timestampEpochSec + ".").getBytes(StandardCharsets.UTF_8);
        byte[] signedPayload = new byte[prefix.length + rawBody.length];
        System.arraycopy(prefix, 0, signedPayload, 0, prefix.length);
        System.arraycopy(rawBody, 0, signedPayload, prefix.length, rawBody.length);
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return mac.doFinal(signedPayload);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("HmacSHA256 algorithm is unavailable.", e);
        }
    }

    private static byte[] tryDecodeHex(String hex) {
        if (hex == null || hex.isEmpty() || (hex.length() & 1) != 0) {
            return null;
        }
        try {
            return HexFormat.of().parseHex(hex);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static String findHeaderIgnoreCase(Map<String, String> headers, String target) {
        if (headers == null || headers.isEmpty()) {
            return null;
        }
        for (var entry : headers.entrySet()) {
            if (entry.getKey() != null && entry.getKey().equalsIgnoreCase(target)) {
                return entry.getValue();
            }
        }
        return null;
    }

    private static String firstNonBlank(String... values) {
        for (String v : values) {
            if (v != null && !v.isBlank()) {
                return v.trim();
            }
        }
        return null;
    }
}
