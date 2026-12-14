package org.hydrogen.webhooks.oauth;

import java.time.Clock;
import java.time.Instant;
import java.util.Objects;

/**
 * Pure redemption check for an authorization code at the token endpoint (RFC 6749 section 4.1.3, RFC 7636, RFC 9700).
 * It does no I/O and never sees the raw code, only the record found by its hash.
 *
 * <p>Check order (first failure wins): unknown code, tenant, client, prior use, expiry, {@code redirect_uri}, PKCE.
 * A request from another tenant or client is rejected <em>before</em> the used check, so it can neither learn that a
 * code was used nor trigger revocation of someone else's tokens.
 *
 * <ul>
 *   <li><b>Expiry:</b> the code is dead at {@code min(expiresAt, issuedAt + ttl)}, with {@code ttl} capped at
 *       {@link AuthorizationCodePolicy#MAX_TTL}, so a stored expiry that is too generous cannot extend it.</li>
 *   <li><b>{@code redirect_uri}:</b> compared byte for byte with the stored string. No normalisation, no prefix
 *       matching and no case folding: a trailing slash, an added query or a different percent-encoding all fail.</li>
 *   <li><b>Single use:</b> a {@link CodeRedemption.Redeem} carries a {@link CodeRedemption.MarkCodeUsed}
 *       compare-and-set the host must win before it hands out tokens. A code that is already used yields
 *       {@link CodeRedemption.RevokeTokensIssuedFromCode}.</li>
 * </ul>
 *
 * <p>A wrong {@code redirect_uri} or PKCE verifier does not consume the code; it stays redeemable for the rightful
 * client until it expires (at most two minutes), and the verifier has well over 256 bits of entropy.
 */
public final class AuthorizationCodeEvaluator {

    private final Clock clock;
    private final AuthorizationCodePolicy policy;

    public AuthorizationCodeEvaluator(Clock clock, AuthorizationCodePolicy policy) {
        this.clock = Objects.requireNonNull(clock, "clock");
        this.policy = Objects.requireNonNull(policy, "policy");
    }

    /**
     * @param stored        the record found by hashing the presented code, or {@code null} if none
     * @param districtSlug  tenant of the request (from the authenticated request context)
     * @param clientId      the authenticated client making the request
     * @param redirectUri   the {@code redirect_uri} parameter exactly as received
     * @param codeVerifier  the PKCE {@code code_verifier}
     */
    public CodeRedemption redeem(AuthorizationCodeRecord stored, String districtSlug, String clientId,
                                 String redirectUri, String codeVerifier) {
        if (stored == null) {
            return new CodeRedemption.Reject(CodeRedemption.Reason.UNKNOWN_CODE);
        }
        if (!stored.districtSlug().equals(districtSlug)) {
            return new CodeRedemption.Reject(CodeRedemption.Reason.TENANT_MISMATCH);
        }
        if (!stored.clientId().equals(clientId)) {
            return new CodeRedemption.Reject(CodeRedemption.Reason.CLIENT_MISMATCH);
        }
        if (stored.usedAt() != null) {
            return new CodeRedemption.RevokeTokensIssuedFromCode(stored.codeHash());
        }
        Instant now = clock.instant();
        if (stored.issuedAt().isAfter(now)) {
            return new CodeRedemption.Reject(CodeRedemption.Reason.EXPIRED);
        }
        Instant deadline = stored.expiresAt();
        Instant capped = stored.issuedAt().plus(policy.ttl());
        if (capped.isBefore(deadline)) {
            deadline = capped;
        }
        if (!now.isBefore(deadline)) {
            return new CodeRedemption.Reject(CodeRedemption.Reason.EXPIRED);
        }
        if (!exactlyEqual(stored.redirectUri(), redirectUri)) {
            return new CodeRedemption.Reject(CodeRedemption.Reason.REDIRECT_URI_MISMATCH);
        }
        PkceVerifier.Result pkce = PkceVerifier.verify(stored.codeChallengeMethod(), stored.codeChallenge(),
                codeVerifier);
        if (pkce != PkceVerifier.Result.VALID) {
            return new CodeRedemption.Reject(switch (pkce) {
                case UNSUPPORTED_METHOD -> CodeRedemption.Reason.PKCE_UNSUPPORTED_METHOD;
                case MALFORMED_CHALLENGE -> CodeRedemption.Reason.PKCE_MALFORMED_CHALLENGE;
                case MALFORMED_VERIFIER -> CodeRedemption.Reason.PKCE_MALFORMED_VERIFIER;
                case MISMATCH, VALID -> CodeRedemption.Reason.PKCE_MISMATCH;
            });
        }
        return new CodeRedemption.Redeem(new CodeRedemption.MarkCodeUsed(stored.codeHash(), now),
                stored.districtSlug(), stored.clientId(), stored.scopes());
    }

    /**
     * Exact equality of the strings, UTF-16 unit for unit; {@code null} never matches. Deliberately not a comparison
     * of encoded bytes: {@code getBytes(UTF_8)} maps every unpaired surrogate to {@code ?}, which would make distinct
     * strings compare equal. The value is not secret, so a constant-time compare buys nothing.
     */
    private static boolean exactlyEqual(String stored, String presented) {
        return stored.equals(presented);
    }
}
