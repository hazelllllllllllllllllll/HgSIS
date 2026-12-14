package org.hydrogen.domain.cafeteria;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Locale;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import org.hydrogen.dr.crypto.DistrictEnvelopeCipher;
import org.hydrogen.dr.crypto.EnvelopeCryptoException;
import org.hydrogen.dr.crypto.WrappedDek;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * Tier-3 AES-256-GCM envelope encryption service for USDA 7 CFR 245.6 meal eligibility secrets
 * ({@code cafeteria_applications.sensitive_payload_ciphertext} and
 * {@code cafeteria_direct_cert_rows.case_number_ciphertext}).
 *
 * <p>Owns a private {@link DistrictEnvelopeCipher} (never exposed as a Spring bean) with purpose
 * {@value #CRYPTO_PURPOSE}. Every ciphertext binds GCM AAD to
 * {@code districtSlug|schoolYearId|recordKind|recordKey} (lowercased), so transplanting ciphertext
 * across districts, school years, record kinds, or records fails authentication with
 * {@link EnvelopeCryptoException}.
 */
public class CafeteriaEligibilityCipherService {

    public static final String CRYPTO_PURPOSE = "cafeteria-eligibility-pii";
    public static final String KIND_APPLICATION = "application";
    public static final String KIND_DIRECT_CERT_CASE = "direct_cert_case";

    private static final int ENVELOPE_SCHEMA_VERSION = 2;
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final DistrictEnvelopeCipher cipher;
    private final ConcurrentHashMap<String, WrappedDek> districtDeks = new ConcurrentHashMap<>();

    public CafeteriaEligibilityCipherService(DistrictEnvelopeCipher cipher) {
        this.cipher = Objects.requireNonNull(cipher, "cipher");
    }

    public record EncryptedEnvelope(String ciphertextJson, String kekVersion) {}

    public static String aadContext(String districtSlug, long schoolYearId, String recordKind, String recordKey) {
        return normalizeSlug(districtSlug)
                + "|" + schoolYearId
                + "|" + normalizeToken(recordKind, "recordKind")
                + "|" + normalizeToken(recordKey, "recordKey");
    }

    public EncryptedEnvelope encrypt(
            String districtSlug,
            long schoolYearId,
            String recordKind,
            String recordKey,
            String plaintext) {
        if (plaintext == null) {
            throw new IllegalArgumentException("Plaintext payload is required.");
        }
        String slug = normalizeSlug(districtSlug);
        WrappedDek dek = currentDekForDistrict(slug);
        String aad = aadContext(slug, schoolYearId, recordKind, recordKey);
        byte[] encrypted = cipher.encrypt(dek, plaintext.getBytes(StandardCharsets.UTF_8), aad);
        return new EncryptedEnvelope(encodeEnvelope(dek, encrypted), dek.kekVersion());
    }

    public String decrypt(
            String districtSlug,
            long schoolYearId,
            String recordKind,
            String recordKey,
            String envelopeJson) {
        if (envelopeJson == null || envelopeJson.isBlank()) {
            throw new EnvelopeCryptoException("Encrypted meal eligibility envelope is empty.");
        }
        String aad = aadContext(districtSlug, schoolYearId, recordKind, recordKey);
        try {
            JsonNode node = JSON.readTree(envelopeJson);
            if (node == null || node.path("v").asInt(-1) != ENVELOPE_SCHEMA_VERSION) {
                throw new EnvelopeCryptoException("Unsupported cafeteria eligibility envelope version.");
            }
            WrappedDek dek = WrappedDek.decode(node.path("dek").asString(""));
            byte[] ct = Base64.getUrlDecoder().decode(node.path("ct").asString(""));
            byte[] plain = cipher.decrypt(dek, ct, aad);
            return new String(plain, StandardCharsets.UTF_8);
        } catch (EnvelopeCryptoException e) {
            throw e;
        } catch (RuntimeException e) {
            throw new EnvelopeCryptoException("Failed to decrypt cafeteria eligibility envelope.", e);
        }
    }

    private WrappedDek currentDekForDistrict(String districtSlug) {
        return districtDeks.computeIfAbsent(districtSlug, s -> cipher.generateDek(s, CRYPTO_PURPOSE));
    }

    private static String encodeEnvelope(WrappedDek dek, byte[] ciphertext) {
        ObjectNode node = JSON.createObjectNode();
        node.put("v", ENVELOPE_SCHEMA_VERSION);
        node.put("dek", dek.encode());
        node.put("ct", Base64.getUrlEncoder().withoutPadding().encodeToString(ciphertext));
        return JSON.writeValueAsString(node);
    }

    private static String normalizeSlug(String slug) {
        if (slug == null || slug.isBlank()) {
            throw new IllegalArgumentException("District slug is required.");
        }
        return slug.trim().toLowerCase(Locale.ROOT);
    }

    private static String normalizeToken(String token, String field) {
        if (token == null || token.isBlank()) {
            throw new IllegalArgumentException(field + " is required.");
        }
        return token.trim().toLowerCase(Locale.ROOT);
    }
}
