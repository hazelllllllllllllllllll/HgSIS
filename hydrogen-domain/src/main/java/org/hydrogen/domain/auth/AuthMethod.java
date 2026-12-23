package org.hydrogen.domain.auth;

/** How a user proved who they are. */
public enum AuthMethod {
    /** The district's own identity provider (OIDC). */
    OIDC,
    /** A six-digit code sent to the user's email address. */
    EMAIL_OTP,
    /** A locally held break-glass password, always followed by TOTP. */
    BREAK_GLASS,
    /** A FIDO2 / WebAuthn passkey or hardware security key. */
    PASSKEY,
    /** A SAML 2.0 identity provider configured for the district. */
    SAML
}
