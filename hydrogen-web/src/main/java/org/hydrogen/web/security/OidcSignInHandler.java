package org.hydrogen.web.security;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.List;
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
import org.hydrogen.domain.auth.DistrictOidcConfig;
import org.hydrogen.domain.auth.OidcSignInPolicy;
import org.hydrogen.domain.auth.PendingSignIn;
import org.hydrogen.domain.auth.TotpService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.AuthenticationException;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.client.authentication.OAuth2AuthenticationToken;
import org.springframework.security.oauth2.core.oidc.user.OidcUser;
import org.springframework.security.web.authentication.AuthenticationFailureHandler;
import org.springframework.security.web.authentication.AuthenticationSuccessHandler;

/**
 * Turns a verified OIDC ID token into a Hydrogen sign-in, or refuses it.
 *
 * <p>Spring Security has already checked the token's signature, issuer, audience, expiry and nonce. This handler
 * then finds the district's user ({@link OidcSignInPolicy}): by the linked {@code (iss, sub)} pair, or on first
 * sign-in by a vouched-for email, which links the pair. When the district requires a multi-factor {@code amr} and
 * the token has none, the user is sent to Hydrogen's own TOTP step (setting one up if they have none yet). A
 * refusal sends the browser back to the sign-in page with no detail, and nothing is kept in the session.
 */
public final class OidcSignInHandler implements AuthenticationSuccessHandler, AuthenticationFailureHandler {

    static final String FAILURE_URL = "/sign-in?error=oidc";
    private static final Logger log = LoggerFactory.getLogger(OidcSignInHandler.class);

    private final TenantPoolManager pools;
    private final TenantClientRegistrationRepository registrations;
    private final AuthIdentityRepository identities;
    private final TotpService totp;
    private final SignInSessions sessions;

    public OidcSignInHandler(TenantPoolManager pools, TenantClientRegistrationRepository registrations,
            AuthIdentityRepository identities, TotpService totp, SignInSessions sessions) {
        this.pools = Objects.requireNonNull(pools, "pools");
        this.registrations = Objects.requireNonNull(registrations, "registrations");
        this.identities = Objects.requireNonNull(identities, "identities");
        this.totp = Objects.requireNonNull(totp, "totp");
        this.sessions = Objects.requireNonNull(sessions, "sessions");
    }

    @Override
    public void onAuthenticationSuccess(HttpServletRequest request, HttpServletResponse response, Authentication authentication)
            throws IOException {
        SecurityContextHolder.getContextHolderStrategy().clearContext();
        TenantDescriptor tenant = TenantContext.requireCurrent();
        if (!(authentication instanceof OAuth2AuthenticationToken token) || !(token.getPrincipal() instanceof OidcUser oidc)) {
            refuse(request, response, tenant, "not an OIDC sign-in");
            return;
        }
        Optional<DistrictOidcConfig> config = registrations.currentDistrictConfig(token.getAuthorizedClientRegistrationId());
        if (config.isEmpty()) {
            refuse(request, response, tenant, "provider no longer enabled");
            return;
        }
        DataSource ds = pools.primaryFor(tenant);
        String issuer = oidc.getIssuer().toString();
        String subject = oidc.getSubject();
        String email = oidc.getEmail();
        boolean allowMissingEmailForSisId = (email == null || email.isBlank())
                && config.get().sisIdClaim() != null && !config.get().sisIdClaim().isBlank();
        if (!allowMissingEmailForSisId && !OidcSignInPolicy.emailDomainAllowed(config.get(), email)) {
            refuse(request, response, tenant, "email domain not allowed");
            return;
        }
        Optional<DirectoryUser> user = identities.findActiveUserByOidcSubject(ds, issuer, subject);
        if (user.isEmpty() && OidcSignInPolicy.mayLinkByEmail(config.get(), email, oidc.getEmailVerified())) {
            Optional<DirectoryUser> byEmail = identities.findActiveUserByEmail(ds, email);
            if (byEmail.isPresent()) {
                identities.linkOidcSubject(ds, byEmail.get().id(), issuer, subject, email);
                user = identities.findActiveUserByOidcSubject(ds, issuer, subject);
            }
        }
        if (user.isEmpty() && config.get().sisIdClaim() != null && !config.get().sisIdClaim().isBlank()) {
            String claimVal = claimAsString(oidc, config.get().sisIdClaim().trim());
            if (claimVal != null && !claimVal.isBlank()) {
                Optional<DirectoryUser> bySisId = identities.findActiveUserBySisId(ds, claimVal);
                if (bySisId.isPresent()) {
                    String linkEmail = (email != null && !email.isBlank()) ? email : bySisId.get().email();
                    identities.linkOidcSubject(ds, bySisId.get().id(), issuer, subject, linkEmail);
                    user = identities.findActiveUserByOidcSubject(ds, issuer, subject);
                }
            }
        }
        if (user.isEmpty()) {
            refuse(request, response, tenant, "no active user for this identity");
            return;
        }
        if (!config.get().allowStudentPortalSso() && identities.isStudentPortalOnlyUser(ds, user.get().id())) {
            refuse(request, response, tenant, "student portal SSO disabled for this provider");
            return;
        }
        DirectoryUser found = user.get();
        identities.recordSignIn(ds, found.id(), AuthMethod.OIDC, issuer, subject,
                (email != null && !email.isBlank()) ? email : found.email());
        List<String> amr = oidc.getClaimAsStringList("amr");
        boolean multiFactor = OidcSignInPolicy.amrShowsMultiFactor(amr);
        if (config.get().requireMfaAmr() && !multiFactor) {
            boolean enrolled = totp.hasConfirmed(ds, found.id());
            sessions.startPending(request, response, new PendingSignIn(found.id(), tenant.slug(), found.email(),
                    found.displayName(), AuthMethod.OIDC, !enrolled, sessions.clock().instant()));
            response.sendRedirect("/sign-in/verify-2fa");
            return;
        }
        sessions.complete(request, response, new AuthUser(found.id(), tenant.slug(), found.email(), found.displayName(),
                AuthMethod.OIDC, multiFactor, sessions.clock().instant()));
        response.sendRedirect("/");
    }

    @Override
    public void onAuthenticationFailure(HttpServletRequest request, HttpServletResponse response, AuthenticationException exception)
            throws IOException {
        log.info("OIDC sign-in failed in district {}: {}",
                TenantContext.current().map(TenantDescriptor::slug).orElse("?"), exception.getMessage());
        response.sendRedirect(FAILURE_URL);
    }

    private static String claimAsString(OidcUser oidc, String claimName) {
        Object raw = oidc.getClaims().get(claimName);
        if (raw == null) {
            return null;
        }
        String text = String.valueOf(raw).trim();
        return text.isEmpty() ? null : text;
    }

    private void refuse(HttpServletRequest request, HttpServletResponse response, TenantDescriptor tenant, String reason)
            throws IOException {
        log.info("OIDC sign-in refused in district {}: {}", tenant.slug(), reason);
        sessions.clear(request, response);
        response.sendRedirect(FAILURE_URL);
    }
}
