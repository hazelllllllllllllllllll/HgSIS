package org.hydrogen.webhooks.delivery;

import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Base64;
import java.util.Objects;

/**
 * An endpoint's HMAC signing secret. {@code toString()} is redacted and there is no value-based
 * {@code equals}/{@code hashCode}, so the secret cannot reach a log line through string formatting or a map key.
 *
 * <p>The HMAC key is the UTF-8 bytes of the whole string, {@code whsec_} prefix included, as in Rails. Prefer
 * {@link #generate(SecureRandom)}; {@link #of(String)} refuses obviously weak secrets (shorter than
 * {@value #MIN_BYTES} bytes, or one character repeated, with or without the prefix).
 */
public final class SigningSecret {

    static final int MIN_BYTES = 32;
    private static final String PREFIX = "whsec_";

    private final byte[] key;

    private SigningSecret(byte[] key) {
        this.key = key;
    }

    /** Wraps an existing secret (for example one decrypted from storage). */
    public static SigningSecret of(String secret) {
        Objects.requireNonNull(secret, "secret");
        byte[] bytes = secret.getBytes(StandardCharsets.UTF_8);
        if (bytes.length < MIN_BYTES) {
            throw new IllegalArgumentException("signing secret must be at least " + MIN_BYTES + " bytes");
        }
        String body = secret.startsWith(PREFIX) ? secret.substring(PREFIX.length()) : secret;
        if (isOneRepeatedCharacter(secret) || isOneRepeatedCharacter(body)) {
            throw new IllegalArgumentException("signing secret must not be a single repeated character");
        }
        return new SigningSecret(bytes);
    }

    private static boolean isOneRepeatedCharacter(String s) {
        return s.isEmpty() || s.chars().allMatch(c -> c == s.charAt(0));
    }

    /** A new {@code whsec_...} secret with 256 bits of entropy. The caller shows it once and stores it encrypted. */
    public static String generate(SecureRandom random) {
        byte[] bytes = new byte[32];
        random.nextBytes(bytes);
        return PREFIX + Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    /** Defensive copy of the key bytes for the MAC; package-private so only the signer reads them. */
    byte[] keyBytes() {
        return Arrays.copyOf(key, key.length);
    }

    @Override
    public String toString() {
        return "SigningSecret[<redacted>]";
    }
}
