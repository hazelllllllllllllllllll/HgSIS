package org.hydrogen.web.security.saml;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import javax.sql.DataSource;
import org.hydrogen.core.tenant.TenantContext;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.domain.auth.AuthIdentityRepository;
import org.hydrogen.domain.auth.AuthMethod;
import org.hydrogen.domain.auth.AuthUser;
import org.hydrogen.domain.auth.DirectoryUser;
import org.hydrogen.domain.auth.saml.SamlIdpModels.SamlIdpView;
import org.hydrogen.web.security.SignInSessions;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.AuthenticationException;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.saml2.provider.service.authentication.Saml2AuthenticatedPrincipal;
import org.springframework.security.saml2.provider.service.authentication.Saml2Authentication;
import org.springframework.security.web.authentication.AuthenticationFailureHandler;
import org.springframework.security.web.authentication.AuthenticationSuccessHandler;

/**
 * Turns a verified SAML 2.0 assertion into a Hydrogen {@link org.hydrogen.web.security.HydrogenAuthentication},
 * or refuses it cleanly.
 *
 * <p>Spring Security's {@code OpenSaml5AuthenticationProvider} has already verified XML signatures, timestamps
 * ({@code NotBefore}/{@code NotOnOrAfter}), {@code AudienceRestriction}, {@code Destination}, {@code Issuer}, and
 * {@code InResponseTo}. This handler then resolves the active district user via:
 * <ol>
 *   <li>Linked {@code (idpEntityId, NameID)} pair in {@code dbo.auth_identities} ({@code provider = N'saml'});</li>
 *   <li>Verified email attribute (honoring {@code allowedEmailDomains}), linking the pair on first sign-in;</li>
 *   <li>Optional {@code sisIdAttributeName} via {@link AuthIdentityRepository#findActiveUserBySisId}.</li>
 * </ol>
 *
 * <p>Enforces {@code allowStudentPortalSso}, records the sign-in with {@link AuthMethod#SAML}, and completes the
 * session via {@link SignInSessions#complete} (preserving the NIST AAL3 15-minute privileged idle timeout).
 */
public final class SamlSignInHandler implements AuthenticationSuccessHandler, AuthenticationFailureHandler {

    public static final String FAILURE_URL = "/sign-in?error=saml";

    private static final List<String> FALLBACK_EMAIL_ATTRIBUTES = List.of(
            "email",
            "mail",
            "http://schemas.xmlsoap.org/ws/2005/05/identity/claims/emailaddress",
            "urn:oid:0.9.2342.19200300.100.1.3");

    private static final Logger log = LoggerFactory.getLogger(SamlSignInHandler.class);

    private final TenantPoolManager pools;
    private final TenantRelyingPartyRegistrationRepository registrations;
    private final AuthIdentityRepository identities;
    private final SignInSessions sessions;

    public SamlSignInHandler(
            TenantPoolManager pools,
            TenantRelyingPartyRegistrationRepository registrations,
            AuthIdentityRepository identities,
            SignInSessions sessions) {
        this.pools = Objects.requireNonNull(pools, "pools");
        this.registrations = Objects.requireNonNull(registrations, "registrations");
        this.identities = Objects.requireNonNull(identities, "identities");
        this.sessions = Objects.requireNonNull(sessions, "sessions");
    }

    @Override
    public void onAuthenticationSuccess(
            HttpServletRequest request,
            HttpServletResponse response,
            Authentication authentication) throws IOException {
        SecurityContextHolder.getContextHolderStrategy().clearContext();
        TenantDescriptor tenant = TenantContext.requireCurrent();

        if (!(authentication instanceof Saml2Authentication samlAuth)
                || !(samlAuth.getPrincipal() instanceof Saml2AuthenticatedPrincipal principal)) {
            refuse(request, response, tenant, "not a SAML 2.0 sign-in");
            return;
        }

        String registrationId = trimToNull(principal.getRelyingPartyRegistrationId());
        if (registrationId == null) {
            registrationId = registrationIdFromAcsPath(request.getRequestURI());
        }
        Optional<SamlIdpView> configOpt = registrations.currentDistrictProvider(registrationId);
        if (configOpt.isEmpty()) {
            refuse(request, response, tenant, "SAML provider no longer enabled");
            return;
        }
        SamlIdpView config = configOpt.get();
        String idpEntityId = config.idpEntityId();
        String nameId = trimToNull(principal.getName());
        if (nameId == null) {
            refuse(request, response, tenant, "SAML assertion missing NameID");
            return;
        }

        String email = extractEmail(principal, config.emailAttributeName(), nameId);
        String sisId = extractAttribute(principal, config.sisIdAttributeName());

        boolean hasSisIdFallback = sisId != null
                && config.sisIdAttributeName() != null
                && !config.sisIdAttributeName().isBlank();
        if (email != null && !emailDomainAllowed(config.allowedEmailDomains(), email)) {
            refuse(request, response, tenant, "email domain not allowed");
            return;
        }
        if (email == null && !hasSisIdFallback && !config.allowedEmailDomains().isEmpty()) {
            refuse(request, response, tenant, "email required for domain-restricted SAML provider");
            return;
        }

        DataSource ds = pools.primaryFor(tenant);
        Optional<DirectoryUser> user = identities.findActiveUserBySamlSubject(ds, idpEntityId, nameId);
        boolean needsLink = false;
        String linkEmail = email;

        if (user.isEmpty() && email != null && emailDomainAllowed(config.allowedEmailDomains(), email)) {
            Optional<DirectoryUser> byEmail = identities.findActiveUserByEmail(ds, email);
            if (byEmail.isPresent()) {
                user = byEmail;
                needsLink = true;
                linkEmail = email;
            }
        }

        if (user.isEmpty() && hasSisIdFallback) {
            Optional<DirectoryUser> bySisId = identities.findActiveUserBySisId(ds, sisId);
            if (bySisId.isPresent()) {
                user = bySisId;
                needsLink = true;
                linkEmail = email != null ? email : bySisId.get().email();
            }
        }

        if (user.isEmpty()) {
            refuse(request, response, tenant, "no active user for SAML identity");
            return;
        }

        DirectoryUser found = user.get();
        if (!config.allowStudentPortalSso() && identities.isStudentPortalOnlyUser(ds, found.id())) {
            refuse(request, response, tenant, "student portal SSO disabled for this SAML provider");
            return;
        }

        if (needsLink) {
            identities.linkSamlSubject(ds, found.id(), idpEntityId, nameId, linkEmail);
            Optional<DirectoryUser> linked = identities.findActiveUserBySamlSubject(ds, idpEntityId, nameId);
            if (linked.isEmpty()) {
                refuse(request, response, tenant, "SAML identity could not be linked");
                return;
            }
            found = linked.get();
        }

        String recordedEmail = email != null ? email : found.email();
        identities.recordSignIn(ds, found.id(), AuthMethod.SAML, idpEntityId, nameId, recordedEmail);
        sessions.complete(
                request,
                response,
                new AuthUser(
                        found.id(),
                        tenant.slug(),
                        found.email(),
                        found.displayName(),
                        AuthMethod.SAML,
                        false,
                        sessions.clock().instant()));
        response.sendRedirect("/");
    }

    @Override
    public void onAuthenticationFailure(
            HttpServletRequest request,
            HttpServletResponse response,
            AuthenticationException exception) throws IOException {
        log.info("SAML 2.0 sign-in failed in district {}: {}",
                TenantContext.current().map(TenantDescriptor::slug).orElse("?"),
                exception != null ? exception.getMessage() : "unknown error");
        sessions.clear(request, response);
        response.sendRedirect(FAILURE_URL);
    }

    private void refuse(
            HttpServletRequest request,
            HttpServletResponse response,
            TenantDescriptor tenant,
            String reason) throws IOException {
        log.info("SAML 2.0 sign-in refused in district {}: {}", tenant.slug(), reason);
        sessions.clear(request, response);
        response.sendRedirect(FAILURE_URL);
    }

    private static String extractEmail(
            Saml2AuthenticatedPrincipal principal, String configuredEmailAttribute, String nameId) {
        String configured = extractAttribute(principal, configuredEmailAttribute);
        if (configured != null && configured.contains("@")) {
            return configured;
        }
        for (String candidate : FALLBACK_EMAIL_ATTRIBUTES) {
            String value = extractAttribute(principal, candidate);
            if (value != null && value.contains("@")) {
                return value;
            }
        }
        if (nameId != null && nameId.contains("@")) {
            return nameId;
        }
        return null;
    }

    private static String extractAttribute(Saml2AuthenticatedPrincipal principal, String attributeName) {
        if (principal == null || attributeName == null || attributeName.isBlank()) {
            return null;
        }
        Object raw = principal.getFirstAttribute(attributeName.trim());
        if (raw == null) {
            return null;
        }
        return trimToNull(String.valueOf(raw));
    }

    static boolean emailDomainAllowed(List<String> allowedDomains, String email) {
        if (allowedDomains == null || allowedDomains.isEmpty()) {
            return true;
        }
        if (email == null || email.isBlank()) {
            return false;
        }
        int at = email.lastIndexOf('@');
        if (at <= 0 || at >= email.length() - 1) {
            return false;
        }
        String domain = email.substring(at + 1).trim().toLowerCase(Locale.ROOT);
        for (String allowed : allowedDomains) {
            if (allowed != null && domain.equals(allowed.trim().toLowerCase(Locale.ROOT))) {
                return true;
            }
        }
        return false;
    }

    private static String registrationIdFromAcsPath(String uri) {
        if (uri == null || uri.isBlank()) {
            return null;
        }
        String prefix = "/login/saml2/sso/";
        int idx = uri.indexOf(prefix);
        if (idx < 0) {
            return null;
        }
        String tail = uri.substring(idx + prefix.length());
        int slash = tail.indexOf('/');
        return trimToNull(slash >= 0 ? tail.substring(0, slash) : tail);
    }

    private static String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }
}
