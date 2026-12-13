package org.hydrogen.webhooks.oauth;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Base64;

/**
 * RFC 7636 PKCE verification, {@code S256} only.
 *
 * <p>Fail-closed rules: a {@code null}/missing method is rejected (RFC 7636 would default it to {@code plain});
 * {@code plain} and every other method (including {@code s256} in another case) is rejected; the verifier must be
 * 43-128 characters of the RFC 3986 unreserved alphabet; the challenge must be exactly 43 unpadded base64url
 * characters (the length of a SHA-256 digest). The final comparison is constant-time.
 */
public final class PkceVerifier {

    public static final String METHOD_S256 = "S256";
    public static final int MIN_VERIFIER_LENGTH = 43;
    public static final int MAX_VERIFIER_LENGTH = 128;
    public static final int CHALLENGE_LENGTH = 43;

    /** Outcome of a verification; only {@link #VALID} means the code exchange may proceed. */
    public enum Result {
        VALID,
        UNSUPPORTED_METHOD,
        MALFORMED_CHALLENGE,
        MALFORMED_VERIFIER,
        MISMATCH
    }

    private PkceVerifier() {}

    /** Verifies the {@code code_verifier} presented at the token endpoint against the stored challenge. */
    public static Result verify(String codeChallengeMethod, String codeChallenge, String codeVerifier) {
        if (!METHOD_S256.equals(codeChallengeMethod)) {
            return Result.UNSUPPORTED_METHOD;
        }
        if (!isValidChallenge(codeChallenge)) {
            return Result.MALFORMED_CHALLENGE;
        }
        if (!isValidVerifier(codeVerifier)) {
            return Result.MALFORMED_VERIFIER;
        }
        byte[] expected = challengeFor(codeVerifier).getBytes(StandardCharsets.US_ASCII);
        byte[] presented = codeChallenge.getBytes(StandardCharsets.US_ASCII);
        return MessageDigest.isEqual(expected, presented) ? Result.VALID : Result.MISMATCH;
    }

    /** Convenience: {@code true} only for {@link Result#VALID}. */
    public static boolean matches(String codeChallengeMethod, String codeChallenge, String codeVerifier) {
        return verify(codeChallengeMethod, codeChallenge, codeVerifier) == Result.VALID;
    }

    /** {@code base64url(SHA-256(ASCII(verifier)))} without padding. */
    public static String challengeFor(String codeVerifier) {
        if (!isValidVerifier(codeVerifier)) {
            throw new IllegalArgumentException("code_verifier violates RFC 7636 section 4.1");
        }
        byte[] digest = sha256(codeVerifier.getBytes(StandardCharsets.US_ASCII));
        return Base64.getUrlEncoder().withoutPadding().encodeToString(digest);
    }

    public static boolean isValidVerifier(String verifier) {
        if (verifier == null) {
            return false;
        }
        int length = verifier.length();
        if (length < MIN_VERIFIER_LENGTH || length > MAX_VERIFIER_LENGTH) {
            return false;
        }
        for (int i = 0; i < length; i++) {
            char c = verifier.charAt(i);
            boolean unreserved = (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9')
                    || c == '-' || c == '.' || c == '_' || c == '~';
            if (!unreserved) {
                return false;
            }
        }
        return true;
    }

    public static boolean isValidChallenge(String challenge) {
        if (challenge == null || challenge.length() != CHALLENGE_LENGTH) {
            return false;
        }
        for (int i = 0; i < CHALLENGE_LENGTH; i++) {
            char c = challenge.charAt(i);
            boolean base64Url = (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9')
                    || c == '-' || c == '_';
            if (!base64Url) {
                return false;
            }
        }
        return true;
    }

    private static byte[] sha256(byte[] input) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(input);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is required of every JVM", e);
        }
    }
}
