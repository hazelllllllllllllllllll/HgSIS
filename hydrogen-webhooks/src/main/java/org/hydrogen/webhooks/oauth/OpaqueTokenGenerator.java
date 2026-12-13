package org.hydrogen.webhooks.oauth;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Objects;
import java.util.Optional;

/**
 * Issues opaque, typed bearer secrets: a fixed prefix plus 256 bits from a {@link SecureRandom}, base64url without
 * padding (43 characters). Only the SHA-256 {@linkplain #hash(String) hash} is ever meant to be stored; the raw value
 * is shown to the client once. Every holder of a raw secret redacts it in {@code toString()}.
 */
public final class OpaqueTokenGenerator {

    /** Token kinds and their typed prefixes (so a leaked string is identifiable and secret scanners can match it). */
    public enum TokenType {
        AUTHORIZATION_CODE("hyd_code_"),
        ACCESS_TOKEN("hyd_at_"),
        REFRESH_TOKEN("hyd_rt_");

        private final String prefix;

        TokenType(String prefix) {
            this.prefix = prefix;
        }

        public String prefix() {
            return prefix;
        }
    }

    /** A freshly issued token: the raw secret (hand to the client once) and its hash (store this). */
    public record IssuedToken(TokenType type, String rawToken, String tokenHash) {
        public IssuedToken {
            Objects.requireNonNull(type, "type");
            Objects.requireNonNull(rawToken, "rawToken");
            Objects.requireNonNull(tokenHash, "tokenHash");
        }

        @Override
        public String toString() {
            return "IssuedToken[type=" + type + ", rawToken=<redacted>, tokenHash=" + tokenHash + "]";
        }
    }

    private static final int SECRET_BYTES = 32;
    private static final int ENCODED_LENGTH = 43;

    private final SecureRandom random;

    public OpaqueTokenGenerator() {
        this(new SecureRandom());
    }

    /** Injectable for tests; production callers use the no-arg constructor. */
    public OpaqueTokenGenerator(SecureRandom random) {
        this.random = Objects.requireNonNull(random, "random");
    }

    public IssuedToken issue(TokenType type) {
        Objects.requireNonNull(type, "type");
        byte[] secret = new byte[SECRET_BYTES];
        random.nextBytes(secret);
        String raw = type.prefix() + Base64.getUrlEncoder().withoutPadding().encodeToString(secret);
        return new IssuedToken(type, raw, hash(raw));
    }

    /** Lowercase hex SHA-256 of the full raw token string (prefix included). */
    public static String hash(String rawToken) {
        Objects.requireNonNull(rawToken, "rawToken");
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(rawToken.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is required of every JVM", e);
        }
    }

    /** The type implied by the prefix, only if the whole string has the exact issued shape. */
    public static Optional<TokenType> typeOf(String rawToken) {
        if (rawToken == null) {
            return Optional.empty();
        }
        for (TokenType type : TokenType.values()) {
            String prefix = type.prefix();
            if (rawToken.startsWith(prefix) && rawToken.length() == prefix.length() + ENCODED_LENGTH
                    && isBase64Url(rawToken, prefix.length())) {
                return Optional.of(type);
            }
        }
        return Optional.empty();
    }

    /** Hash for a well-formed token of the expected type, else empty (so garbage never reaches the store lookup). */
    public static Optional<String> hashIfWellFormed(String rawToken, TokenType expected) {
        return typeOf(rawToken).filter(expected::equals).map(t -> hash(rawToken));
    }

    /** Constant-time comparison of two stored hashes. */
    public static boolean hashesEqual(String a, String b) {
        if (a == null || b == null) {
            return false;
        }
        return MessageDigest.isEqual(a.getBytes(StandardCharsets.UTF_8), b.getBytes(StandardCharsets.UTF_8));
    }

    private static boolean isBase64Url(String s, int from) {
        for (int i = from; i < s.length(); i++) {
            char c = s.charAt(i);
            boolean ok = (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9')
                    || c == '-' || c == '_';
            if (!ok) {
                return false;
            }
        }
        return true;
    }
}
