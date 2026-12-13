package org.hydrogen.webhooks.oauth;

import java.time.Instant;
import java.util.Objects;
import java.util.Set;

/**
 * What the host's store knows about one authorization code, looked up by the SHA-256 hash of the presented value.
 * The record never contains the raw code.
 *
 * @param codeHash             hash of the raw code ({@link OpaqueTokenGenerator#hash})
 * @param districtSlug         tenant the code was issued in
 * @param clientId             OAuth client the code was issued to
 * @param redirectUri          the exact {@code redirect_uri} string from the authorization request, byte for byte
 * @param codeChallenge        the PKCE {@code code_challenge}
 * @param codeChallengeMethod  the PKCE method; only {@code S256} is accepted at redemption
 * @param scopes               scopes granted with the code
 * @param issuedAt             when the code was issued (the TTL cap is measured from here)
 * @param expiresAt            stored expiry; redemption also enforces {@code issuedAt + ttl}
 * @param usedAt               when the code was redeemed, or {@code null} while unused
 */
public record AuthorizationCodeRecord(
        String codeHash,
        String districtSlug,
        String clientId,
        String redirectUri,
        String codeChallenge,
        String codeChallengeMethod,
        Set<String> scopes,
        Instant issuedAt,
        Instant expiresAt,
        Instant usedAt) {

    public AuthorizationCodeRecord {
        Objects.requireNonNull(codeHash, "codeHash");
        Objects.requireNonNull(districtSlug, "districtSlug");
        Objects.requireNonNull(clientId, "clientId");
        Objects.requireNonNull(redirectUri, "redirectUri");
        Objects.requireNonNull(codeChallenge, "codeChallenge");
        scopes = Set.copyOf(Objects.requireNonNull(scopes, "scopes"));
        Objects.requireNonNull(issuedAt, "issuedAt");
        Objects.requireNonNull(expiresAt, "expiresAt");
    }

    @Override
    public String toString() {
        return "AuthorizationCodeRecord[districtSlug=" + districtSlug + ", clientId=" + clientId
                + ", issuedAt=" + issuedAt + ", expiresAt=" + expiresAt + ", used=" + (usedAt != null)
                + ", codeHash=<redacted>, codeChallenge=<redacted>]";
    }
}
