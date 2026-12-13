package org.hydrogen.webhooks.oauth;

import java.time.Clock;
import java.time.Instant;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * Pure state machine for rotating refresh tokens with reuse detection (RFC 9700 section 4.14.2).
 *
 * <p>Each refresh token may be exchanged exactly once. Presenting an already-rotated token means two parties hold
 * it, so the whole family is revoked ({@link RefreshDecision.Outcome#REVOKE_ENTIRE_FAMILY}). The evaluator works on
 * hashes and records only, never raw tokens, and does no I/O.
 *
 * <p>Check order (first failure wins): unknown token, tenant binding, client binding, family revocation (the
 * family-level {@code familyRevokedAt} or a REVOKED token), reuse, expiry, scope. A request whose district or client
 * does not match the stored grant is rejected <em>without</em> touching the family, so a caller in another tenant
 * can neither probe a family nor trigger its revocation. A revoked family can never yield {@code ROTATE}.
 *
 * <p><b>Host responsibility:</b> a {@code ROTATE} decision carries a {@link RefreshDecision.RotationCommand}. Apply it
 * as one compare-and-set (ACTIVE to ROTATED) in the transaction that inserts the successor. <b>A compare-and-set that
 * updates 0 rows must be handled as {@code REVOKE_ENTIRE_FAMILY}</b>
 * ({@link RefreshDecision.RotationCommand#lostCompareAndSet()}); otherwise two concurrent exchanges of the same token
 * could both succeed, or the loser could silently fail while the token is in two hands.
 *
 * <p>Reuse has zero grace: a rotated token presented again revokes the family immediately, even a moment later.
 */
public final class RefreshTokenFamilyEvaluator {

    private final Clock clock;
    private final RefreshPolicy policy;

    public RefreshTokenFamilyEvaluator(Clock clock, RefreshPolicy policy) {
        this.clock = Objects.requireNonNull(clock, "clock");
        this.policy = Objects.requireNonNull(policy, "policy");
    }

    /**
     * @param stored          the record found by hashing the presented token, or {@code null} if none
     * @param districtSlug    tenant of the request (from the authenticated request context, never the token)
     * @param clientId        the authenticated client making the request
     * @param scopeParameter  requested {@code scope}, or {@code null} to keep the original grant
     */
    public RefreshDecision evaluate(RefreshTokenRecord stored, String districtSlug, String clientId,
                                    String scopeParameter) {
        if (stored == null) {
            return RefreshDecision.reject(RefreshDecision.Reason.UNKNOWN_TOKEN, null);
        }
        if (!stored.districtSlug().equals(districtSlug)) {
            return RefreshDecision.reject(RefreshDecision.Reason.TENANT_MISMATCH, null);
        }
        if (!stored.clientId().equals(clientId)) {
            return RefreshDecision.reject(RefreshDecision.Reason.CLIENT_MISMATCH, null);
        }
        if (stored.familyRevokedAt() != null || stored.state() == RefreshTokenRecord.State.REVOKED) {
            return RefreshDecision.reject(RefreshDecision.Reason.FAMILY_REVOKED, stored.familyId());
        }
        if (stored.state() == RefreshTokenRecord.State.ROTATED) {
            return RefreshDecision.revokeFamily(stored.familyId());
        }

        Instant now = clock.instant();
        Instant familyDeadline = stored.familyIssuedAt().plus(policy.familyMaxLifetime());
        if (!now.isBefore(stored.expiresAt()) || !now.isBefore(familyDeadline)) {
            return RefreshDecision.reject(RefreshDecision.Reason.EXPIRED, stored.familyId());
        }

        Set<String> granted;
        if (scopeParameter == null) {
            granted = stored.scopes();
        } else {
            ScopeMatcher.ScopeDecision narrowed = ScopeMatcher.narrow(stored.scopes(), scopeParameter);
            if (!narrowed.granted()) {
                return RefreshDecision.reject(scopeReason(narrowed.reason()), stored.familyId());
            }
            granted = narrowed.scopes();
        }

        Instant refreshExpiry = min(now.plus(policy.refreshTokenTtl()), familyDeadline);
        Instant accessExpiry = min(now.plus(policy.accessTokenTtl()), refreshExpiry);
        return RefreshDecision.rotate(stored.tokenHash(), stored.familyId(), granted, refreshExpiry, accessExpiry);
    }

    private static RefreshDecision.Reason scopeReason(ScopeMatcher.Reason reason) {
        return switch (Optional.ofNullable(reason).orElse(ScopeMatcher.Reason.UNKNOWN_SCOPE)) {
            case EMPTY_SCOPE -> RefreshDecision.Reason.SCOPE_EMPTY;
            case MALFORMED_SCOPE -> RefreshDecision.Reason.SCOPE_MALFORMED;
            case WILDCARD_SCOPE -> RefreshDecision.Reason.SCOPE_WILDCARD;
            case UNKNOWN_SCOPE -> RefreshDecision.Reason.SCOPE_ESCALATION;
        };
    }

    private static Instant min(Instant a, Instant b) {
        return a.isBefore(b) ? a : b;
    }
}
