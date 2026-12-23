package org.hydrogen.domain.auth.saml;

import java.time.Instant;
import java.util.List;

/**
 * Immutable domain models for multi-tenant SAML 2.0 Service Provider configuration
 * ({@code dbo.saml_identity_providers}, {@code V084}).
 */
public final class SamlIdpModels {

    /** Permission required to administer SAML 2.0 identity providers ({@code V084}, {@code sort_order = 2880}). */
    public static final String PERM_SAML_MANAGE = "security.saml_manage";

    /** Default SAML 2.0 NameID format when none is specified by the administrator or IdP metadata. */
    public static final String DEFAULT_NAME_ID_FORMAT =
            "urn:oasis:names:tc:SAML:1.1:nameid-format:emailAddress";

    /** Default attribute name used to extract the user's email address from SAML assertions. */
    public static final String DEFAULT_EMAIL_ATTRIBUTE = "email";

    private SamlIdpModels() {}

    /**
     * Safe administrative and runtime view of a configured {@code dbo.saml_identity_providers} row.
     * Never carries the SP private key.
     */
    public record SamlIdpView(
            long id,
            String registrationSlug,
            String displayName,
            String idpEntityId,
            String idpSsoUrl,
            String idpX509CertPem,
            String spEntityId,
            String spX509CertPem,
            String spKeyFingerprintSha256,
            String nameIdFormat,
            String emailAttributeName,
            String sisIdAttributeName,
            boolean wantAssertionsSigned,
            boolean requireSignedResponses,
            boolean allowStudentPortalSso,
            List<String> allowedEmailDomains,
            boolean enabled,
            Instant updatedAt) {

        public SamlIdpView {
            allowedEmailDomains = allowedEmailDomains == null ? List.of() : List.copyOf(allowedEmailDomains);
        }

        /** Canonical Spring Security SAML2 registration id ({@code saml-<id>}). */
        public String registrationId() {
            return "saml-" + id;
        }

        /** Path that initiates an SP-initiated SAML 2.0 AuthnRequest for this provider. */
        public String signInPath() {
            return "/saml2/authenticate/" + registrationId();
        }

        /** Path serving this provider's SP metadata XML document. */
        public String spMetadataPath() {
            return "/saml2/service-provider-metadata/" + registrationId();
        }

        /** Assertion Consumer Service (ACS) POST callback path for this provider. */
        public String acsPath() {
            return "/login/saml2/sso/" + registrationId();
        }

        /** Comma-separated display representation of {@link #allowedEmailDomains}. */
        public String allowedEmailDomainsCsv() {
            return String.join(", ", allowedEmailDomains);
        }
    }

    /**
     * Runtime SAML 2.0 provider configuration with the SP private key decrypted in memory for
     * {@code TenantRelyingPartyRegistrationRepository}. Never log or serialize {@code spPrivateKeyPem}.
     */
    public record SamlIdpRuntimeConfig(
            SamlIdpView view,
            String spPrivateKeyPem) {}

    /** Create or update payload submitted by a district administrator. */
    public record SaveSamlIdpRequest(
            Long id,
            String registrationSlug,
            String displayName,
            String idpEntityId,
            String idpSsoUrl,
            String idpMetadataXml,
            String idpX509CertPem,
            String nameIdFormat,
            String emailAttributeName,
            String sisIdAttributeName,
            boolean wantAssertionsSigned,
            boolean requireSignedResponses,
            boolean allowStudentPortalSso,
            String allowedEmailDomainsCsv,
            boolean enabled) {}

    /** Structured fields extracted from a SAML 2.0 IdP {@code EntityDescriptor} XML document. */
    public record ParsedIdpMetadata(
            String idpEntityId,
            String idpSsoUrl,
            String idpX509CertPem,
            String nameIdFormat) {}
}
