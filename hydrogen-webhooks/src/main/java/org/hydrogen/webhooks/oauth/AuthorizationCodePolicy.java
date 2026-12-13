package org.hydrogen.webhooks.oauth;

import java.time.Duration;
import java.time.Instant;
import java.util.Objects;

/**
 * Lifetime of an authorization code. Configurable, but never longer than {@link #MAX_TTL} (two minutes, matching the
 * 5b {@code api_auth_codes} contract and RFC 6749 section 4.1.2's "short lifetime" advice).
 */
public record AuthorizationCodePolicy(Duration ttl) {

    public static final Duration MAX_TTL = Duration.ofMinutes(2);

    public AuthorizationCodePolicy {
        Objects.requireNonNull(ttl, "ttl");
        if (ttl.isZero() || ttl.isNegative()) {
            throw new IllegalArgumentException("ttl must be positive");
        }
        if (ttl.compareTo(MAX_TTL) > 0) {
            throw new IllegalArgumentException("ttl must be at most " + MAX_TTL);
        }
    }

    public static AuthorizationCodePolicy defaults() {
        return new AuthorizationCodePolicy(MAX_TTL);
    }

    /** The {@code expiresAt} to store for a code issued at {@code issuedAt}. */
    public Instant expiresAt(Instant issuedAt) {
        return issuedAt.plus(ttl);
    }
}
