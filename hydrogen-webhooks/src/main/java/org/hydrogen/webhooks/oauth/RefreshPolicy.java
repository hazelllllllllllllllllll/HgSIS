package org.hydrogen.webhooks.oauth;

import java.time.Duration;
import java.util.Objects;

/** Lifetimes applied when a refresh token is rotated. */
public record RefreshPolicy(Duration accessTokenTtl, Duration refreshTokenTtl, Duration familyMaxLifetime) {

    public RefreshPolicy {
        requirePositive(accessTokenTtl, "accessTokenTtl");
        requirePositive(refreshTokenTtl, "refreshTokenTtl");
        requirePositive(familyMaxLifetime, "familyMaxLifetime");
    }

    /** 15-minute access tokens, 30-day sliding refresh tokens, 90-day absolute family lifetime. */
    public static RefreshPolicy defaults() {
        return new RefreshPolicy(Duration.ofMinutes(15), Duration.ofDays(30), Duration.ofDays(90));
    }

    private static void requirePositive(Duration d, String name) {
        Objects.requireNonNull(d, name);
        if (d.isZero() || d.isNegative()) {
            throw new IllegalArgumentException(name + " must be positive");
        }
    }
}
