package org.hydrogen.domain.auth;

import java.util.List;

/**
 * One row of {@code dbo.district_oidc_configs}: an identity provider of the district (Entra ID, Google Workspace,
 * WorkOS, RapidIdentity, ClassLink, Clever, or any standard OIDC issuer).
 *
 * @param clientSecretCiphertext null for a public client, which then signs in with PKCE and no secret
 * @param allowedEmailDomains lowercased; empty allows any domain
 * @param externalDistrictId Clever {@code district_id}, ClassLink {@code TenantId}, or RapidIdentity tenant slug
 * @param authorizationUri explicit OAuth2 authorization endpoint (for Clever / ClassLink)
 * @param tokenUri explicit OAuth2 token endpoint (for Clever / ClassLink)
 * @param userinfoUri explicit userinfo / identity endpoint (for Clever / ClassLink)
 * @param sisIdClaim optional claim name (e.g. {@code sis_id} / {@code SourcedId}) for matching users without email
 * @param allowStudentPortalSso whether student portal accounts may authenticate via this provider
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
        List<String> allowedEmailDomains,
        String externalDistrictId,
        String authorizationUri,
        String tokenUri,
        String userinfoUri,
        String sisIdClaim,
        boolean allowStudentPortalSso) {

    /** Backward-compatible 9-argument constructor for pre-V077 callers and tests. */
    public DistrictOidcConfig(
            long id,
            String provider,
            String displayName,
            String issuerUri,
            String clientId,
            byte[] clientSecretCiphertext,
            List<String> scopes,
            boolean requireMfaAmr,
            List<String> allowedEmailDomains) {
        this(
                id,
                provider,
                displayName,
                issuerUri,
                clientId,
                clientSecretCiphertext,
                scopes,
                requireMfaAmr,
                allowedEmailDomains,
                null,
                null,
                null,
                null,
                null,
                true);
    }

    /** The Spring Security registration id: unique within the district, and only looked up within it. */
    public String registrationId() {
        return "oidc-" + id;
    }

    /** Whether this provider uses Hydrogen's K-12 OAuth2 portal flow (Clever / ClassLink) rather than OIDC discovery. */
    public boolean isOAuth2PortalFlow() {
        return "clever".equalsIgnoreCase(provider) || "classlink".equalsIgnoreCase(provider);
    }

    /** Same-origin sign-in launch path for the district sign-in page and IdP tiles. */
    public String signInPath() {
        return isOAuth2PortalFlow() ? "/auth/k12/" + id + "/start" : "/oauth2/authorization/" + registrationId();
    }
}
