package org.hydrogen.domain.auth;

import java.time.Instant;

/**
 * Immutable models for K-12 Identity Providers &amp; Portal SSO administration and OAuth2 portal sign-in
 * (RapidIdentity, ClassLink, Clever, Google Workspace, Microsoft Entra ID, and Generic OIDC).
 */
public final class K12SsoModels {

    /** Permission required to administer district identity providers (V077, sort_order 2810). */
    public static final String PERM_SSO_PROVIDERS_MANAGE = "security.sso_providers_manage";

    private K12SsoModels() {}

    /** Built-in K-12 and enterprise identity provider preset used to guide district setup. */
    public record ProviderPreset(
            String providerKey,
            String label,
            String protocolLabel,
            String defaultDisplayName,
            String defaultIssuerTemplate,
            String defaultAuthUri,
            String defaultTokenUri,
            String defaultUserinfoUri,
            String defaultScopes,
            String defaultSisIdClaim,
            String setupSummary) {}

    /** Safe admin view of a configured {@code dbo.district_oidc_configs} row (client secret is write-only). */
    public record ProviderAdminView(
            long id,
            String provider,
            String providerLabel,
            String protocolLabel,
            String displayName,
            String issuerUri,
            String clientId,
            boolean hasClientSecret,
            String scopes,
            boolean requireMfaAmr,
            String allowedEmailDomains,
            String externalDistrictId,
            String authorizationUri,
            String tokenUri,
            String userinfoUri,
            String sisIdClaim,
            boolean allowStudentPortalSso,
            boolean enabled,
            String callbackPath,
            String tileLaunchPath,
            Instant updatedAt) {}

    /** Create or update payload submitted by a district administrator. */
    public record SaveProviderRequest(
            Long id,
            String provider,
            String displayName,
            String issuerUri,
            String clientId,
            String clientSecret,
            boolean clearSecret,
            String scopes,
            boolean requireMfaAmr,
            String allowedEmailDomains,
            String externalDistrictId,
            String authorizationUri,
            String tokenUri,
            String userinfoUri,
            String sisIdClaim,
            boolean allowStudentPortalSso,
            boolean enabled) {}

    /** Outbound OAuth2 authorization launch parameters (state + PKCE verifier stored in HTTP session). */
    public record K12AuthStart(
            String authorizationUrl,
            String state,
            String codeVerifier) {}

    /** Verified user identity returned from a Clever or ClassLink OAuth2 callback exchange. */
    public record K12VerifiedIdentity(
            String providerKey,
            String issuer,
            String subject,
            String email,
            String sisId,
            String displayName,
            String externalTenantId) {}

    /** Outcome of testing an identity provider's OIDC discovery document or OAuth2 endpoint configuration. */
    public record ConnectionTestResult(
            boolean ok,
            String summary,
            String resolvedAuthEndpoint,
            String resolvedTokenEndpoint) {}
}
