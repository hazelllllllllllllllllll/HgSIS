package org.hydrogen.webhooks.oauth;

import java.time.Instant;
import java.util.Objects;
import java.util.Set;

/**
 * What the host's store knows about one refresh token, looked up by the SHA-256 hash of the presented value.
 * The record never contains the raw token.
 *
 * @param familyId        shared by every token descended from one authorization-code grant
 * @param districtSlug    tenant the grant belongs to
 * @param clientId        OAuth client the grant was issued to
 * @param scopes          scopes originally granted (refresh may only narrow these)
 * @param familyIssuedAt  when the family's first token was issued (anchors the absolute lifetime)
 * @param expiresAt       this token's own expiry
 * @param state           ACTIVE (current), ROTATED (already exchanged once) or REVOKED
 * @param familyRevokedAt when the whole family was revoked, or {@code null}. Family-level state: the host keeps it on
 *                        the family row and joins it into every lookup, so a successor inserted after the family was
 *                        revoked (a lost rotation race) is still dead even though its own row says ACTIVE
 */
public record RefreshTokenRecord(
        String tokenHash,
        String familyId,
        String districtSlug,
        String clientId,
        Set<String> scopes,
        Instant familyIssuedAt,
        Instant expiresAt,
        State state,
        Instant familyRevokedAt) {

    public enum State { ACTIVE, ROTATED, REVOKED }

    public RefreshTokenRecord {
        Objects.requireNonNull(tokenHash, "tokenHash");
        Objects.requireNonNull(familyId, "familyId");
        Objects.requireNonNull(districtSlug, "districtSlug");
        Objects.requireNonNull(clientId, "clientId");
        scopes = Set.copyOf(Objects.requireNonNull(scopes, "scopes"));
        Objects.requireNonNull(familyIssuedAt, "familyIssuedAt");
        Objects.requireNonNull(expiresAt, "expiresAt");
        Objects.requireNonNull(state, "state");
    }

    @Override
    public String toString() {
        return "RefreshTokenRecord[familyId=" + familyId + ", districtSlug=" + districtSlug
                + ", clientId=" + clientId + ", state=" + state + ", familyRevokedAt=" + familyRevokedAt
                + ", tokenHash=<redacted>]";
    }
}
