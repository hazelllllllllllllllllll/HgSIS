package org.hydrogen.webhooks.oauth;

import java.time.Instant;
import java.util.Collections;
import java.util.Set;
import java.util.TreeSet;

/**
 * The evaluator's verdict. The host applies it: on {@link Outcome#ROTATE} it atomically marks the presented token
 * ROTATED and inserts the successor in the same family; on {@link Outcome#REVOKE_ENTIRE_FAMILY} it revokes every
 * token (and access token) of {@code familyId}; on {@link Outcome#REJECT} it changes nothing.
 */
public record RefreshDecision(
        Outcome outcome,
        Reason reason,
        String familyId,
        Set<String> grantedScopes,
        Instant newRefreshExpiresAt,
        Instant newAccessExpiresAt) {

    public enum Outcome { ROTATE, REJECT, REVOKE_ENTIRE_FAMILY }

    public enum Reason {
        NONE,
        UNKNOWN_TOKEN,
        TENANT_MISMATCH,
        CLIENT_MISMATCH,
        REUSE_DETECTED,
        FAMILY_REVOKED,
        EXPIRED,
        SCOPE_EMPTY,
        SCOPE_MALFORMED,
        SCOPE_WILDCARD,
        SCOPE_ESCALATION
    }

    public RefreshDecision {
        grantedScopes = Collections.unmodifiableSet(new TreeSet<>(grantedScopes));
    }

    static RefreshDecision rotate(String familyId, Set<String> scopes, Instant refreshExpiry, Instant accessExpiry) {
        return new RefreshDecision(Outcome.ROTATE, Reason.NONE, familyId, scopes, refreshExpiry, accessExpiry);
    }

    static RefreshDecision reject(Reason reason, String familyId) {
        return new RefreshDecision(Outcome.REJECT, reason, familyId, Set.of(), null, null);
    }

    static RefreshDecision revokeFamily(String familyId) {
        return new RefreshDecision(Outcome.REVOKE_ENTIRE_FAMILY, Reason.REUSE_DETECTED, familyId, Set.of(), null, null);
    }

    public boolean isRotation() {
        return outcome == Outcome.ROTATE;
    }
}
