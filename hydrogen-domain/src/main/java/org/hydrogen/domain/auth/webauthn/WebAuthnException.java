package org.hydrogen.domain.auth.webauthn;

import java.util.Objects;

/**
 * Domain exception for WebAuthn / FIDO2 verification, challenge, policy, and credential-lifecycle failures.
 *
 * <p>Every failure carries a structured {@link Reason} so web controllers can map it to an exact HTTP status
 * without leaking sensitive verification internals on unauthenticated endpoints.
 */
public final class WebAuthnException extends RuntimeException {

    public enum Reason {
        INVALID_FORMAT,
        INVALID_CHALLENGE,
        ORIGIN_MISMATCH,
        RP_ID_MISMATCH,
        USER_PRESENCE_REQUIRED,
        USER_VERIFICATION_REQUIRED,
        BACKUP_FLAGS_INVALID,
        UNSUPPORTED_ALGORITHM,
        SIGNATURE_INVALID,
        CREDENTIAL_NOT_FOUND,
        CLONE_DETECTED,
        POLICY_VIOLATION,
        DUPLICATE_CREDENTIAL,
        LIMIT_EXCEEDED,
        STALE_VERSION,
        FORBIDDEN,
        NOT_FOUND
    }

    private final Reason reason;

    public WebAuthnException(Reason reason, String message) {
        super(Objects.requireNonNull(message, "message"));
        this.reason = Objects.requireNonNull(reason, "reason");
    }

    public WebAuthnException(Reason reason, String message, Throwable cause) {
        super(Objects.requireNonNull(message, "message"), cause);
        this.reason = Objects.requireNonNull(reason, "reason");
    }

    public Reason reason() {
        return reason;
    }
}
