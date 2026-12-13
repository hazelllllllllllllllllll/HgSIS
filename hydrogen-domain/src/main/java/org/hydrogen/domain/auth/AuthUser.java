package org.hydrogen.domain.auth;

import java.time.Instant;
import java.util.Objects;

/**
 * A signed-in user of one district. It is what the HTTP session keeps (as JSON) and what the security layer
 * hands to the rest of the application as the principal.
 *
 * @param userId the {@code dbo.users.id} in the district's own database
 * @param districtSlug the district the sign-in happened in; a session is only honoured on that district's hosts
 * @param secondFactor whether a second factor was proved: a multi-factor {@code amr} from the identity provider,
 *     or Hydrogen's own TOTP or recovery code
 */
public record AuthUser(
        long userId,
        String districtSlug,
        String email,
        String displayName,
        AuthMethod method,
        boolean secondFactor,
        Instant signedInAt) {

    public AuthUser {
        if (userId <= 0) {
            throw new IllegalArgumentException("userId must be positive");
        }
        Objects.requireNonNull(districtSlug, "districtSlug");
        Objects.requireNonNull(method, "method");
        Objects.requireNonNull(signedInAt, "signedInAt");
    }
}
