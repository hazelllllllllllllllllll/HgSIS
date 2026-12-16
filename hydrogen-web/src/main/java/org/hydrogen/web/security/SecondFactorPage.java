package org.hydrogen.web.security;

import java.util.List;

/**
 * What {@code auth/verify_2fa.jte} shows.
 *
 * @param mode {@code code} (enter an authenticator or recovery code), {@code enrol} (set up an authenticator), or
 *     {@code recovery} (the new recovery codes, shown once)
 */
public record SecondFactorPage(
        String districtName,
        String displayName,
        String mode,
        String secret,
        String otpauthUri,
        List<String> recoveryCodes,
        String error,
        TemplateSecurity.Csrf csrf,
        String nonce,
        boolean hasPasskeySecondFactor) {

    public SecondFactorPage(
            String districtName,
            String displayName,
            String mode,
            String secret,
            String otpauthUri,
            List<String> recoveryCodes,
            String error,
            TemplateSecurity.Csrf csrf,
            String nonce) {
        this(districtName, displayName, mode, secret, otpauthUri, recoveryCodes, error, csrf, nonce, false);
    }

    public boolean enrolMode() {
        return "enrol".equals(mode);
    }

    public boolean recoveryMode() {
        return "recovery".equals(mode);
    }

    /** Same-origin {@code data:image/svg+xml;base64,...} QR code for TOTP enrollment, or {@code null} outside enrol mode. */
    public String qrCodeDataUri() {
        if (!enrolMode() || otpauthUri == null || otpauthUri.isBlank()) {
            return null;
        }
        return TotpQrCode.toSvgDataUri(otpauthUri);
    }
}
