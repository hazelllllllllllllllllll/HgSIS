package org.hydrogen.webhooks.oauth;

import java.time.Instant;
import java.util.Collections;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;

/**
 * The evaluator's verdict. The host applies it:
 * <ul>
 *   <li>{@link Outcome#ROTATE}: apply {@link #rotation()} as one compare-and-set, and only if it changes exactly one
 *       row, insert the successor in the same transaction. <b>If the compare-and-set updates 0 rows, treat it as
 *       {@link Outcome#REVOKE_ENTIRE_FAMILY}</b> ({@link RotationCommand#lostCompareAndSet()}): another presenter
 *       rotated the same token first, so two parties hold it.</li>
 *   <li>{@link Outcome#REVOKE_ENTIRE_FAMILY}: stamp the family as revoked and revoke every refresh and access token of
 *       {@code familyId}.</li>
 *   <li>{@link Outcome#REJECT}: change nothing.</li>
 * </ul>
 *
 * @param rotation the compare-and-set to apply; non-null only for {@link Outcome#ROTATE}
 */
public record RefreshDecision(
        Outcome outcome,
        Reason reason,
        String familyId,
        Set<String> grantedScopes,
        Instant newRefreshExpiresAt,
        Instant newAccessExpiresAt,
        RotationCommand rotation) {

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

    /**
     * The rotation compare-and-set:
     *
     * <pre>UPDATE refresh_tokens SET state = :newState WHERE token_hash = :presentedHash AND state = :expectedState</pre>
     *
     * <p>{@code expectedState} is always {@link RefreshTokenRecord.State#ACTIVE} and {@code newState} always
     * {@link RefreshTokenRecord.State#ROTATED}. Zero rows changed means a concurrent presenter won: apply
     * {@link #lostCompareAndSet()}, never retry.
     */
    public record RotationCommand(String presentedHash, String familyId) {
        public RotationCommand {
            Objects.requireNonNull(presentedHash, "presentedHash");
            Objects.requireNonNull(familyId, "familyId");
        }

        public RefreshTokenRecord.State expectedState() {
            return RefreshTokenRecord.State.ACTIVE;
        }

        public RefreshTokenRecord.State newState() {
            return RefreshTokenRecord.State.ROTATED;
        }

        /** The decision to apply when the compare-and-set changed zero rows: revoke the entire family. */
        public RefreshDecision lostCompareAndSet() {
            return revokeFamily(familyId);
        }

        @Override
        public String toString() {
            return "RotationCommand[familyId=" + familyId + ", presentedHash=<redacted>]";
        }
    }

    public RefreshDecision {
        grantedScopes = Collections.unmodifiableSet(new TreeSet<>(grantedScopes));
        if ((outcome == Outcome.ROTATE) != (rotation != null)) {
            throw new IllegalArgumentException("a rotation command accompanies ROTATE and nothing else");
        }
    }

    static RefreshDecision rotate(String presentedHash, String familyId, Set<String> scopes, Instant refreshExpiry,
                                  Instant accessExpiry) {
        return new RefreshDecision(Outcome.ROTATE, Reason.NONE, familyId, scopes, refreshExpiry, accessExpiry,
                new RotationCommand(presentedHash, familyId));
    }

    static RefreshDecision reject(Reason reason, String familyId) {
        return new RefreshDecision(Outcome.REJECT, reason, familyId, Set.of(), null, null, null);
    }

    static RefreshDecision revokeFamily(String familyId) {
        return new RefreshDecision(Outcome.REVOKE_ENTIRE_FAMILY, Reason.REUSE_DETECTED, familyId, Set.of(), null, null,
                null);
    }

    public boolean isRotation() {
        return outcome == Outcome.ROTATE;
    }
}
