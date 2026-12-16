package org.hydrogen.domain.auth;

import java.io.Serializable;
import java.time.Instant;
import java.util.Objects;

/**
 * Active admin impersonation ("View As") session state stored as JSON in the HTTP session alongside the
 * real administrator's {@link AuthUser}.
 *
 * @param sessionRowId primary key of the {@code dbo.impersonation_sessions} audit row
 * @param districtSlug district slug this impersonation session belongs to
 * @param realUserId {@code dbo.users.id} of the real signed-in administrator
 * @param realDisplayName display name of the real administrator
 * @param realEmail email address of the real administrator
 * @param effectiveUser {@link AuthUser} representing the target user being viewed as
 * @param targetRoleSummary human-readable summary of the target user's roles
 * @param startedAt UTC instant when impersonation started
 * @param expiresAt UTC hard-TTL expiration instant (at most 60 minutes after {@code startedAt})
 * @param reason mandatory audit reason entered by the administrator
 */
public record ImpersonationState(
        long sessionRowId,
        String districtSlug,
        long realUserId,
        String realDisplayName,
        String realEmail,
        AuthUser effectiveUser,
        String targetRoleSummary,
        Instant startedAt,
        Instant expiresAt,
        String reason) implements Serializable {

    private static final long serialVersionUID = 1L;

    public ImpersonationState {
        if (sessionRowId <= 0) {
            throw new IllegalArgumentException("sessionRowId must be positive");
        }
        if (realUserId <= 0) {
            throw new IllegalArgumentException("realUserId must be positive");
        }
        Objects.requireNonNull(districtSlug, "districtSlug");
        Objects.requireNonNull(effectiveUser, "effectiveUser");
        Objects.requireNonNull(startedAt, "startedAt");
        Objects.requireNonNull(expiresAt, "expiresAt");
        Objects.requireNonNull(reason, "reason");
        realDisplayName = realDisplayName == null ? "" : realDisplayName;
        realEmail = realEmail == null ? "" : realEmail;
        targetRoleSummary = targetRoleSummary == null ? "" : targetRoleSummary;
    }

    public boolean isExpired(Instant now) {
        return Objects.requireNonNull(now, "now").isAfter(expiresAt);
    }
}
