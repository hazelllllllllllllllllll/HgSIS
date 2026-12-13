package org.hydrogen.domain.auth;

import java.time.Duration;
import java.time.Instant;
import java.util.Objects;

/**
 * A first factor that has been proved but still needs a second one. It is kept in the session while the user
 * is on the second-factor page and opens nothing else.
 *
 * @param mayEnrol whether the user may set up an authenticator on the spot because they have none yet; never
 *     true for break-glass, which needs an authenticator set up in advance
 */
public record PendingSignIn(
        long userId,
        String districtSlug,
        String email,
        String displayName,
        AuthMethod method,
        boolean mayEnrol,
        Instant startedAt) {

    /** How long a user has to finish the second step. */
    public static final Duration TIME_TO_FINISH = Duration.ofMinutes(10);

    public PendingSignIn {
        if (userId <= 0) {
            throw new IllegalArgumentException("userId must be positive");
        }
        Objects.requireNonNull(districtSlug, "districtSlug");
        Objects.requireNonNull(method, "method");
        Objects.requireNonNull(startedAt, "startedAt");
    }

    public boolean isExpired(Instant now) {
        return now.isAfter(startedAt.plus(TIME_TO_FINISH));
    }

    /** The finished sign-in, once the second factor is proved. */
    public AuthUser complete(Instant now) {
        return new AuthUser(userId, districtSlug, email, displayName, method, true, now);
    }
}
