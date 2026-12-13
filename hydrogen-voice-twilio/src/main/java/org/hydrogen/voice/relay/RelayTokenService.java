package org.hydrogen.voice.relay;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Issues and verifies short-lived HMAC-SHA256 signed relay tokens binding a Twilio
 * ConversationRelay WebSocket session to a specific {@code (districtSlug, callSid, expiresAt)}.
 */
public final class RelayTokenService {

    private static final String HMAC_SHA256 = "HmacSHA256";
    private static final Base64.Encoder URL_ENCODER = Base64.getUrlEncoder().withoutPadding();
    private static final Base64.Decoder URL_DECODER = Base64.getUrlDecoder();

    public record RelayTokenClaims(String districtSlug, String callSid, Instant expiresAt) {}

    private final byte[] secretKey;
    private final Clock clock;
    private final ObjectMapper objectMapper;

    public RelayTokenService(String secret, Clock clock, ObjectMapper objectMapper) {
        if (secret == null || secret.isBlank()) {
            throw new IllegalArgumentException("Relay token secret is required");
        }
        this.secretKey = secret.getBytes(StandardCharsets.UTF_8);
        this.clock = Objects.requireNonNull(clock, "clock is required");
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper is required");
    }

    public String issue(String districtSlug, String callSid, Duration ttl) {
        if (districtSlug == null || districtSlug.isBlank()) {
            throw new IllegalArgumentException("districtSlug is required");
        }
        if (callSid == null || callSid.isBlank()) {
            throw new IllegalArgumentException("callSid is required");
        }
        Objects.requireNonNull(ttl, "ttl is required");
        if (ttl.isZero() || ttl.isNegative()) {
            throw new IllegalArgumentException("ttl must be positive");
        }
        return signPayload(districtSlug.trim(), callSid.trim(), clock.instant().plus(ttl));
    }

    String issueRawForTest(String districtSlug, String callSid, Instant expiresAt) {
        return signPayload(districtSlug, callSid, expiresAt);
    }

    public Optional<RelayTokenClaims> verify(String token) {
        if (token == null || token.isBlank()) {
            return Optional.empty();
        }
        int dot = token.indexOf('.');
        if (dot <= 0 || dot != token.lastIndexOf('.') || dot == token.length() - 1) {
            return Optional.empty();
        }
        String encodedPayload = token.substring(0, dot);
        String encodedSig = token.substring(dot + 1);

        byte[] expectedSig = hmacSha256(encodedPayload.getBytes(StandardCharsets.UTF_8));
        byte[] actualSig;
        try {
            actualSig = URL_DECODER.decode(encodedSig);
        } catch (IllegalArgumentException ex) {
            return Optional.empty();
        }
        if (!MessageDigest.isEqual(expectedSig, actualSig)) {
            return Optional.empty();
        }

        try {
            byte[] payloadBytes = URL_DECODER.decode(encodedPayload);
            JsonNode node = objectMapper.readTree(payloadBytes);
            if (node == null || !node.isObject()) {
                return Optional.empty();
            }
            String districtSlug = node.hasNonNull("districtSlug") ? node.get("districtSlug").asString().trim() : "";
            String callSid = node.hasNonNull("callSid") ? node.get("callSid").asString().trim() : "";
            if (districtSlug.isEmpty() || callSid.isEmpty() || !node.hasNonNull("exp")) {
                return Optional.empty();
            }
            Instant expiresAt = Instant.ofEpochSecond(node.get("exp").asLong());
            if (!expiresAt.isAfter(clock.instant())) {
                return Optional.empty();
            }
            return Optional.of(new RelayTokenClaims(districtSlug, callSid, expiresAt));
        } catch (RuntimeException ex) {
            return Optional.empty();
        }
    }

    private String signPayload(String districtSlug, String callSid, Instant expiresAt) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("districtSlug", districtSlug);
        payload.put("callSid", callSid);
        payload.put("exp", expiresAt.getEpochSecond());

        byte[] jsonBytes = objectMapper.writeValueAsBytes(payload);
        String encodedPayload = URL_ENCODER.encodeToString(jsonBytes);
        String encodedSig = URL_ENCODER.encodeToString(
                hmacSha256(encodedPayload.getBytes(StandardCharsets.UTF_8)));
        return encodedPayload + "." + encodedSig;
    }

    private byte[] hmacSha256(byte[] data) {
        try {
            Mac mac = Mac.getInstance(HMAC_SHA256);
            mac.init(new SecretKeySpec(secretKey, HMAC_SHA256));
            return mac.doFinal(data);
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("Unable to compute HMAC-SHA256 relay token", ex);
        }
    }
}
