package org.hydrogen.domain.auth.webauthn;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.Signature;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Stateless pure-Java 25 W3C WebAuthn Level 2/3 cryptographic verifier for registration and authentication ceremonies.
 *
 * <p>Uses JDK 25 JCA ({@code SHA256withECDSA}, {@code SHA256withRSA}, {@code Ed25519}), Jackson 3 {@link JsonMapper},
 * and {@link MinimalCborDecoder}. Zero external WebAuthn dependencies and zero network egress.
 */
public final class WebAuthnVerifier {

    private static final Set<String> ALLOWED_TRANSPORTS = Set.of("usb", "nfc", "ble", "hybrid", "internal");
    private static final int MAX_CLIENT_DATA_BYTES = 4_096;
    private static final int MAX_SIGNATURE_BYTES = 1_024;

    private final JsonMapper json;

    public WebAuthnVerifier() {
        this(JsonMapper.builder().build());
    }

    public WebAuthnVerifier(JsonMapper json) {
        this.json = Objects.requireNonNull(json, "json");
    }

    /** Expected challenge parameters retrieved from the atomically consumed challenge row. */
    public record ExpectedChallenge(
            String challengeB64Url,
            String rpId,
            String origin,
            String userVerification) {
        public ExpectedChallenge {
            Objects.requireNonNull(challengeB64Url, "challengeB64Url");
            Objects.requireNonNull(rpId, "rpId");
            Objects.requireNonNull(origin, "origin");
            Objects.requireNonNull(userVerification, "userVerification");
        }
    }

    /** Raw client inputs for {@code navigator.credentials.create()} registration verification. */
    public record RegistrationInput(
            byte[] clientDataJson,
            byte[] attestationObject,
            byte[] claimedCredentialId,
            List<String> transports) {}

    /** Verified credential material ready for persistence in {@code dbo.user_passkeys}. */
    public record VerifiedRegistration(
            byte[] credentialId,
            String credentialIdB64Url,
            byte[] credentialIdHash,
            byte[] publicKeyCose,
            int coseAlgorithm,
            long signCount,
            String aaguid,
            boolean backupEligible,
            boolean backupState,
            boolean userVerified,
            List<String> transports) {}

    /** Raw client inputs for {@code navigator.credentials.get()} authentication verification. */
    public record AssertionInput(
            byte[] clientDataJson,
            byte[] authenticatorData,
            byte[] signature) {}

    /** Stored public credential parameters needed to verify an assertion. */
    public record StoredCredential(
            byte[] publicKeyCose,
            int coseAlgorithm,
            boolean backupEligible) {}

    /** Verified assertion metadata for sign-count, UV, and backup-state updates. */
    public record VerifiedAssertion(
            long signCount,
            boolean userVerified,
            boolean backupEligible,
            boolean backupState) {}

    /** Verifies a WebAuthn registration response per W3C WebAuthn §7.1. */
    public VerifiedRegistration verifyRegistration(RegistrationInput input, ExpectedChallenge expected) {
        Objects.requireNonNull(input, "input");
        Objects.requireNonNull(expected, "expected");

        verifyClientData(input.clientDataJson(), "webauthn.create", expected);

        if (input.attestationObject() == null || input.attestationObject().length == 0) {
            throw new WebAuthnException(WebAuthnException.Reason.INVALID_FORMAT, "Missing attestationObject");
        }
        Object decoded = MinimalCborDecoder.decodeExact(input.attestationObject());
        if (!(decoded instanceof Map<?, ?> attObj)) {
            throw new WebAuthnException(WebAuthnException.Reason.INVALID_FORMAT, "attestationObject must be a CBOR map");
        }
        if (!(attObj.get("fmt") instanceof String fmt) || fmt.isBlank()) {
            throw new WebAuthnException(WebAuthnException.Reason.INVALID_FORMAT, "attestationObject missing fmt");
        }
        if (!(attObj.get("attStmt") instanceof Map<?, ?>)) {
            throw new WebAuthnException(WebAuthnException.Reason.INVALID_FORMAT, "attestationObject missing attStmt map");
        }
        if (!(attObj.get("authData") instanceof byte[] authDataBytes)) {
            throw new WebAuthnException(WebAuthnException.Reason.INVALID_FORMAT, "attestationObject missing authData bytes");
        }

        AuthenticatorData authData = AuthenticatorData.parse(authDataBytes);
        verifyRpIdHash(expected.rpId(), authData.rpIdHash());
        verifyFlags(authData, expected.userVerification());

        if (!authData.attestedCredentialDataIncluded()
                || authData.credentialId() == null
                || authData.cosePublicKey() == null) {
            throw new WebAuthnException(WebAuthnException.Reason.INVALID_FORMAT,
                    "Registration authenticatorData missing attested credential data");
        }
        byte[] credId = authData.credentialId();
        if (input.claimedCredentialId() != null && !MessageDigest.isEqual(credId, input.claimedCredentialId())) {
            throw new WebAuthnException(WebAuthnException.Reason.INVALID_FORMAT,
                    "Submitted credential id does not match attested credential id");
        }

        CosePublicKey coseKey = authData.cosePublicKey();
        List<String> sanitizedTransports = sanitizeTransports(input.transports());
        String credIdB64Url = Base64.getUrlEncoder().withoutPadding().encodeToString(credId);

        return new VerifiedRegistration(
                credId,
                credIdB64Url,
                sha256(credId),
                coseKey.rawCoseBytes(),
                coseKey.algorithm(),
                authData.signCount(),
                authData.aaguid(),
                authData.backupEligible(),
                authData.backupState(),
                authData.userVerified(),
                sanitizedTransports);
    }

    /** Verifies a WebAuthn authentication or second-factor assertion per W3C WebAuthn §7.2. */
    public VerifiedAssertion verifyAssertion(
            AssertionInput input, ExpectedChallenge expected, StoredCredential stored) {
        Objects.requireNonNull(input, "input");
        Objects.requireNonNull(expected, "expected");
        Objects.requireNonNull(stored, "stored");

        verifyClientData(input.clientDataJson(), "webauthn.get", expected);

        if (input.authenticatorData() == null || input.authenticatorData().length < 37) {
            throw new WebAuthnException(WebAuthnException.Reason.INVALID_FORMAT, "Missing or truncated authenticatorData");
        }
        if (input.signature() == null || input.signature().length == 0 || input.signature().length > MAX_SIGNATURE_BYTES) {
            throw new WebAuthnException(WebAuthnException.Reason.SIGNATURE_INVALID, "Missing or oversized signature");
        }

        AuthenticatorData authData = AuthenticatorData.parse(input.authenticatorData());
        verifyRpIdHash(expected.rpId(), authData.rpIdHash());
        verifyFlags(authData, expected.userVerification());

        // W3C WebAuthn Level 3: backup eligibility (BE) is immutable after credential creation.
        if (authData.backupEligible() != stored.backupEligible()) {
            throw new WebAuthnException(WebAuthnException.Reason.BACKUP_FLAGS_INVALID,
                    "Authenticator backup eligibility flag changed after registration");
        }

        CosePublicKey coseKey = CosePublicKey.parse(stored.publicKeyCose());
        if (coseKey.algorithm() != stored.coseAlgorithm()) {
            throw new WebAuthnException(WebAuthnException.Reason.UNSUPPORTED_ALGORITHM,
                    "Stored COSE algorithm mismatch");
        }

        byte[] clientDataHash = sha256(input.clientDataJson());
        byte[] signedData = new byte[input.authenticatorData().length + clientDataHash.length];
        System.arraycopy(input.authenticatorData(), 0, signedData, 0, input.authenticatorData().length);
        System.arraycopy(clientDataHash, 0, signedData, input.authenticatorData().length, clientDataHash.length);

        verifySignature(coseKey, signedData, input.signature());

        return new VerifiedAssertion(
                authData.signCount(),
                authData.userVerified(),
                authData.backupEligible(),
                authData.backupState());
    }

    /** Extracts the raw {@code challenge} field from {@code clientDataJSON} prior to atomic challenge consumption. */
    public String extractChallenge(byte[] clientDataJson) {
        JsonNode root = parseClientDataObject(clientDataJson);
        JsonNode challengeNode = root.get("challenge");
        if (challengeNode == null || !challengeNode.isString() || challengeNode.asString().isBlank()) {
            throw new WebAuthnException(WebAuthnException.Reason.INVALID_CHALLENGE, "clientDataJSON missing challenge");
        }
        String challenge = challengeNode.asString();
        if (challenge.length() > 256) {
            throw new WebAuthnException(WebAuthnException.Reason.INVALID_CHALLENGE, "clientDataJSON challenge too long");
        }
        return challenge;
    }

    private void verifyClientData(byte[] clientDataJson, String expectedType, ExpectedChallenge expected) {
        JsonNode root = parseClientDataObject(clientDataJson);
        JsonNode typeNode = root.get("type");
        if (typeNode == null || !typeNode.isString() || !expectedType.equals(typeNode.asString())) {
            throw new WebAuthnException(WebAuthnException.Reason.INVALID_FORMAT, "Unexpected clientDataJSON type");
        }

        JsonNode challengeNode = root.get("challenge");
        if (challengeNode == null || !challengeNode.isString()) {
            throw new WebAuthnException(WebAuthnException.Reason.INVALID_CHALLENGE, "Missing clientDataJSON challenge");
        }
        byte[] actualChallenge = challengeNode.asString().getBytes(StandardCharsets.UTF_8);
        byte[] expectedChallenge = expected.challengeB64Url().getBytes(StandardCharsets.UTF_8);
        if (!MessageDigest.isEqual(actualChallenge, expectedChallenge)) {
            throw new WebAuthnException(WebAuthnException.Reason.INVALID_CHALLENGE, "Challenge mismatch");
        }

        JsonNode originNode = root.get("origin");
        if (originNode == null || !originNode.isString() || !expected.origin().equals(originNode.asString())) {
            throw new WebAuthnException(WebAuthnException.Reason.ORIGIN_MISMATCH, "Origin mismatch");
        }

        JsonNode crossOriginNode = root.get("crossOrigin");
        if (crossOriginNode != null && !crossOriginNode.isNull()) {
            if (!crossOriginNode.isBoolean() || crossOriginNode.asBoolean()) {
                throw new WebAuthnException(WebAuthnException.Reason.ORIGIN_MISMATCH, "Cross-origin ceremony rejected");
            }
        }
    }

    private JsonNode parseClientDataObject(byte[] clientDataJson) {
        if (clientDataJson == null || clientDataJson.length == 0 || clientDataJson.length > MAX_CLIENT_DATA_BYTES) {
            throw new WebAuthnException(WebAuthnException.Reason.INVALID_FORMAT, "clientDataJSON size out of bounds");
        }
        try {
            JsonNode root = json.readTree(clientDataJson);
            if (root == null || !root.isObject()) {
                throw new WebAuthnException(WebAuthnException.Reason.INVALID_FORMAT, "clientDataJSON must be a JSON object");
            }
            return root;
        } catch (WebAuthnException e) {
            throw e;
        } catch (RuntimeException e) {
            throw new WebAuthnException(WebAuthnException.Reason.INVALID_FORMAT, "Malformed clientDataJSON", e);
        }
    }

    private static void verifyRpIdHash(String rpId, byte[] actualRpIdHash) {
        byte[] expectedHash = sha256(rpId.toLowerCase(Locale.ROOT).getBytes(StandardCharsets.UTF_8));
        if (!MessageDigest.isEqual(expectedHash, actualRpIdHash)) {
            throw new WebAuthnException(WebAuthnException.Reason.RP_ID_MISMATCH, "rpIdHash mismatch");
        }
    }

    private static void verifyFlags(AuthenticatorData authData, String expectedUv) {
        if (!authData.userPresent()) {
            throw new WebAuthnException(WebAuthnException.Reason.USER_PRESENCE_REQUIRED, "User presence (UP) flag must be set");
        }
        if ("required".equals(expectedUv) && !authData.userVerified()) {
            throw new WebAuthnException(WebAuthnException.Reason.USER_VERIFICATION_REQUIRED,
                    "User verification (UV) is required for this ceremony");
        }
        if (authData.backupState() && !authData.backupEligible()) {
            throw new WebAuthnException(WebAuthnException.Reason.BACKUP_FLAGS_INVALID,
                    "Invalid backup flags: BS=1 with BE=0");
        }
    }

    private static void verifySignature(CosePublicKey coseKey, byte[] signedData, byte[] signatureBytes) {
        if (coseKey.algorithm() == CosePublicKey.ALG_ES256 && !isStrictDerEcdsaSignature(signatureBytes)) {
            throw new WebAuthnException(WebAuthnException.Reason.SIGNATURE_INVALID, "Malformed DER ECDSA signature");
        }
        if (coseKey.algorithm() == CosePublicKey.ALG_EDDSA && signatureBytes.length != 64) {
            throw new WebAuthnException(WebAuthnException.Reason.SIGNATURE_INVALID, "Invalid Ed25519 signature length");
        }
        try {
            Signature verifier = Signature.getInstance(coseKey.jcaSignatureAlgorithm());
            verifier.initVerify(coseKey.publicKey());
            verifier.update(signedData);
            if (!verifier.verify(signatureBytes)) {
                throw new WebAuthnException(WebAuthnException.Reason.SIGNATURE_INVALID, "Cryptographic signature verification failed");
            }
        } catch (WebAuthnException e) {
            throw e;
        } catch (GeneralSecurityException e) {
            throw new WebAuthnException(WebAuthnException.Reason.SIGNATURE_INVALID, "Signature verification error", e);
        }
    }

    /**
     * Strict ASN.1 DER structural check for ECDSA-Sig-Value {@code SEQUENCE { INTEGER r, INTEGER s }}:
     * rejects non-minimal lengths, trailing bytes, negative integers, and redundant leading zero padding.
     */
    static boolean isStrictDerEcdsaSignature(byte[] sig) {
        if (sig == null || sig.length < 8 || sig.length > 74 || sig[0] != 0x30) {
            return false;
        }
        int seqLen = sig[1] & 0xFF;
        // For P-256 (max 72 bytes total), sequence length always fits in single-byte DER short form (< 128).
        if (seqLen >= 0x80 || seqLen + 2 != sig.length) {
            return false;
        }
        int pos = 2;
        pos = validateDerPositiveInteger(sig, pos);
        if (pos < 0) {
            return false;
        }
        pos = validateDerPositiveInteger(sig, pos);
        return pos == sig.length;
    }

    private static int validateDerPositiveInteger(byte[] sig, int pos) {
        if (pos + 2 >= sig.length || sig[pos] != 0x02) {
            return -1;
        }
        int len = sig[pos + 1] & 0xFF;
        if (len == 0 || len >= 0x80 || len > 33 || pos + 2 + len > sig.length) {
            return -1;
        }
        int start = pos + 2;
        // Must be positive (MSB == 0).
        if ((sig[start] & 0x80) != 0) {
            return -1;
        }
        // Minimal DER integer encoding: leading 0x00 only permitted when next byte has MSB == 1.
        if (len > 1 && sig[start] == 0x00 && (sig[start + 1] & 0x80) == 0) {
            return -1;
        }
        return start + len;
    }

    private static List<String> sanitizeTransports(List<String> transports) {
        if (transports == null || transports.isEmpty()) {
            return List.of();
        }
        Set<String> clean = new TreeSet<>();
        for (String t : transports) {
            if (t == null) {
                continue;
            }
            String norm = t.trim().toLowerCase(Locale.ROOT);
            if (ALLOWED_TRANSPORTS.contains(norm)) {
                clean.add(norm);
            }
        }
        return List.copyOf(clean);
    }

    public static byte[] sha256(byte[] input) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(input);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is not available", e);
        }
    }

    public static byte[] decodeBase64Url(String value, String fieldName) {
        if (value == null || value.isBlank()) {
            throw new WebAuthnException(WebAuthnException.Reason.INVALID_FORMAT, "Missing " + fieldName);
        }
        try {
            return Base64.getUrlDecoder().decode(value.trim());
        } catch (IllegalArgumentException e) {
            throw new WebAuthnException(WebAuthnException.Reason.INVALID_FORMAT, "Invalid base64url in " + fieldName, e);
        }
    }
}
