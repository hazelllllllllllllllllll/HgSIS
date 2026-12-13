package org.hydrogen.domain.auth;

import java.util.List;

/**
 * One row of {@code dbo.district_oidc_configs}: a staff identity provider of the district (Entra ID, Google
 * Workspace, WorkOS, or any standard OIDC issuer).
 *
 * @param clientSecretCiphertext null for a public client, which then signs in with PKCE and no secret
 * @param allowedEmailDomains lowercased; empty allows any domain
 */
public record DistrictOidcConfig(
        long id,
        String provider,
        String displayName,
        String issuerUri,
        String clientId,
        byte[] clientSecretCiphertext,
        List<String> scopes,
        boolean requireMfaAmr,
        List<String> allowedEmailDomains) {

    /** The Spring Security registration id: unique within the district, and only looked up within it. */
    public String registrationId() {
        return "oidc-" + id;
    }
}
