package org.hydrogen.webhooks.oauth;

import java.time.Instant;
import java.util.Collections;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;

/**
 * The verdict of {@link AuthorizationCodeEvaluator#redeem}. Exactly one of:
 * <ul>
 *   <li>{@link Redeem}: issue tokens, but only if {@link MarkCodeUsed} wins its compare-and-set;</li>
 *   <li>{@link Reject}: refuse, change nothing;</li>
 *   <li>{@link RevokeTokensIssuedFromCode}: the code was already used; refuse and revoke every token it minted.</li>
 * </ul>
 */
public sealed interface CodeRedemption
        permits CodeRedemption.Redeem, CodeRedemption.Reject, CodeRedemption.RevokeTokensIssuedFromCode {

    enum Reason {
        UNKNOWN_CODE,
        TENANT_MISMATCH,
        CLIENT_MISMATCH,
        EXPIRED,
        REDIRECT_URI_MISMATCH,
        PKCE_UNSUPPORTED_METHOD,
        PKCE_MALFORMED_CHALLENGE,
        PKCE_MALFORMED_VERIFIER,
        PKCE_MISMATCH
    }

    /**
     * Single-use enforcement, as a command the host must apply atomically in the transaction that issues the tokens:
     *
     * <pre>UPDATE auth_codes SET used_at = :usedAt WHERE code_hash = :codeHash AND used_at IS NULL</pre>
     *
     * <p>{@code expectedUsedAt} is always {@code null}: the update must only succeed from "unused". <b>If it changes
     * zero rows, another exchange of the same code won the race.</b> That is a second use: roll back this exchange's
     * tokens and apply {@link #lostCompareAndSet()}, which revokes every token issued from the code (RFC 6749 section
     * 4.1.2), including the winner's. Store the code hash on every token issued from it so the host can find them.
     *
     * <p>Ordering: in a transactional store the losing {@code UPDATE} blocks on the winner's row lock and only reports
     * zero rows once the winner has committed, so the revocation that follows sees the winner's tokens. A store
     * without that guarantee must insert tokens before its compare-and-set, as the in-memory test store does.
     */
    record MarkCodeUsed(String codeHash, Instant usedAt) {
        public MarkCodeUsed {
            Objects.requireNonNull(codeHash, "codeHash");
            Objects.requireNonNull(usedAt, "usedAt");
        }

        /** The value {@code used_at} must still hold for the update to apply: always {@code null}. */
        public Instant expectedUsedAt() {
            return null;
        }

        /** What to do when the compare-and-set changed zero rows. */
        public RevokeTokensIssuedFromCode lostCompareAndSet() {
            return new RevokeTokensIssuedFromCode(codeHash);
        }

        @Override
        public String toString() {
            return "MarkCodeUsed[usedAt=" + usedAt + ", codeHash=<redacted>]";
        }
    }

    /** Issue tokens for {@code scopes}, conditional on {@link #markUsed()} winning its compare-and-set. */
    record Redeem(MarkCodeUsed markUsed, String districtSlug, String clientId, Set<String> scopes)
            implements CodeRedemption {
        public Redeem {
            Objects.requireNonNull(markUsed, "markUsed");
            scopes = Collections.unmodifiableSet(new TreeSet<>(scopes));
        }
    }

    /** Refuse the exchange; the stored code is left exactly as it was. */
    record Reject(Reason reason) implements CodeRedemption {
        public Reject {
            Objects.requireNonNull(reason, "reason");
        }
    }

    /** The code was used before (or lost the race to be used): refuse, and revoke every token issued from it. */
    record RevokeTokensIssuedFromCode(String codeHash) implements CodeRedemption {
        public RevokeTokensIssuedFromCode {
            Objects.requireNonNull(codeHash, "codeHash");
        }

        @Override
        public String toString() {
            return "RevokeTokensIssuedFromCode[codeHash=<redacted>]";
        }
    }
}
