package org.hydrogen.web.security;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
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
import org.hydrogen.domain.auth.DistrictOidcConfigRepository;
import org.hydrogen.domain.auth.K12SsoModels.K12AuthStart;
import org.hydrogen.domain.auth.K12SsoModels.K12VerifiedIdentity;
import org.hydrogen.domain.auth.K12SsoProviderService;
import org.hydrogen.domain.auth.PendingSignIn;
import org.hydrogen.domain.auth.TotpService;
import org.hydrogen.web.audit.NonStudentEndpoint;
import org.hydrogen.web.dataworkspace.ConditionalOnDataWorkspaceRole;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * K-12 OAuth 2.0 + PKCE portal SSO endpoints for ClassLink LaunchPad and Clever Instant Login:
 * <ul>
 *   <li>{@code GET /auth/k12/{id}/start}: generates state + PKCE S256 verifier, persists them as a compact
 *       JSON {@link String} in the HTTP session (strictly compatible with {@code JsonSessionAttributeCodec}),
 *       and redirects 302 to the provider's authorize endpoint.</li>
 *   <li>{@code GET /auth/k12/{id}/callback}: validates state in constant time (removing it immediately),
 *       exchanges the authorization code, resolves the active SIS user, enforces district MFA step-up when
 *       applicable, completes {@link SignInSessions}, and redirects to {@code /}.</li>
 * </ul>
 */
@Controller
@ConditionalOnDataWorkspaceRole
@NonStudentEndpoint("K-12 OAuth2 SSO portal authentication for RapidIdentity, ClassLink, and Clever")
public class K12PortalSsoController {

    static final String SESSION_STATE_ATTR = "hydrogen.k12.sso.state";
    static final String FAILURE_REDIRECT = "redirect:/sign-in?error=sso";

    private static final Duration STATE_TTL = Duration.ofMinutes(10);
    private static final Logger log = LoggerFactory.getLogger(K12PortalSsoController.class);
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final TenantPoolManager pools;
    private final DistrictOidcConfigRepository configs;
    private final K12SsoProviderService k12Sso;
    private final AuthIdentityRepository identities;
    private final TotpService totp;
    private final SignInSessions sessions;

    public K12PortalSsoController(
            TenantPoolManager pools,
            DistrictOidcConfigRepository configs,
            K12SsoProviderService k12Sso,
            AuthIdentityRepository identities,
            TotpService totp,
            SignInSessions sessions) {
        this.pools = Objects.requireNonNull(pools, "pools");
        this.configs = Objects.requireNonNull(configs, "configs");
        this.k12Sso = Objects.requireNonNull(k12Sso, "k12Sso");
        this.identities = Objects.requireNonNull(identities, "identities");
        this.totp = Objects.requireNonNull(totp, "totp");
        this.sessions = Objects.requireNonNull(sessions, "sessions");
    }

    @GetMapping("/auth/k12/{id}/start")
    public String start(
            @PathVariable("id") long id,
            HttpServletRequest request,
            HttpServletResponse response) {
        response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
        if (id <= 0) {
            return FAILURE_REDIRECT;
        }
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        Optional<DistrictOidcConfig> configOpt = configs.findEnabled(ds, id);
        if (configOpt.isEmpty() || !configOpt.get().isOAuth2PortalFlow()) {
            log.info("K-12 SSO start refused in district {}: provider {} unavailable or not OAuth2 portal flow",
                    tenant.slug(), id);
            return FAILURE_REDIRECT;
        }
        DistrictOidcConfig config = configOpt.get();
        String redirectUri = requestBaseUrl(request) + "/auth/k12/" + id + "/callback";
        K12AuthStart authStart = k12Sso.beginK12OAuth2(config, redirectUri);

        ObjectNode payload = JSON.createObjectNode();
        payload.put("state", authStart.state());
        payload.put("codeVerifier", authStart.codeVerifier());
        payload.put("providerId", id);
        payload.put("districtSlug", tenant.slug());
        payload.put("redirectUri", redirectUri);
        payload.put("issuedAt", sessions.clock().instant().getEpochSecond());

        request.getSession(true).setAttribute(SESSION_STATE_ATTR, JSON.writeValueAsString(payload));
        return "redirect:" + authStart.authorizationUrl();
    }

    @GetMapping("/auth/k12/{id}/callback")
    public String callback(
            @PathVariable("id") long id,
            @RequestParam(name = "code", required = false) String code,
            @RequestParam(name = "state", required = false) String state,
            @RequestParam(name = "error", required = false) String error,
            HttpServletRequest request,
            HttpServletResponse response) {
        response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
        TenantDescriptor tenant = TenantContext.requireCurrent();

        StoredState stored = takeStoredState(request);
        if (error != null && !error.isBlank()) {
            return refuse(request, response, tenant, "provider returned error");
        }
        if (stored == null || code == null || code.isBlank() || state == null || state.isBlank()) {
            return refuse(request, response, tenant, "missing state or authorization code");
        }
        if (stored.providerId() != id || !tenant.slug().equals(stored.districtSlug())) {
            return refuse(request, response, tenant, "state provider or district mismatch");
        }
        long nowEpoch = sessions.clock().instant().getEpochSecond();
        if (nowEpoch - stored.issuedAt() > STATE_TTL.toSeconds() || stored.issuedAt() - nowEpoch > 60) {
            return refuse(request, response, tenant, "expired OAuth2 state");
        }
        if (!MessageDigest.isEqual(
                stored.state().getBytes(StandardCharsets.UTF_8),
                state.getBytes(StandardCharsets.UTF_8))) {
            return refuse(request, response, tenant, "state verification failed");
        }

        DataSource ds = pools.primaryFor(tenant);
        Optional<DistrictOidcConfig> configOpt = configs.findEnabled(ds, id);
        if (configOpt.isEmpty() || !configOpt.get().isOAuth2PortalFlow()) {
            return refuse(request, response, tenant, "provider no longer enabled");
        }
        DistrictOidcConfig config = configOpt.get();

        try {
            K12VerifiedIdentity verified = k12Sso.completeK12OAuth2(
                    ds, tenant.slug(), config, code, stored.redirectUri(), stored.codeVerifier());
            Optional<DirectoryUser> userOpt = k12Sso.resolveUserFromIdentity(ds, config, verified);
            if (userOpt.isEmpty()) {
                return refuse(request, response, tenant, "no active user matched K-12 SSO identity");
            }
            DirectoryUser found = userOpt.get();
            String recordEmail = (verified.email() != null && !verified.email().isBlank())
                    ? verified.email()
                    : found.email();
            identities.recordSignIn(ds, found.id(), AuthMethod.OIDC, verified.issuer(), verified.subject(), recordEmail);

            boolean hasConfirmedTotp = totp.hasConfirmed(ds, found.id());
            boolean privilegedNeedsMfa =
                    identities.isRequireMfaForPrivileged(ds) && identities.isPrivilegedUser(ds, found.id());
            if (config.requireMfaAmr() && (hasConfirmedTotp || privilegedNeedsMfa)) {
                sessions.startPending(
                        request,
                        response,
                        new PendingSignIn(
                                found.id(),
                                tenant.slug(),
                                found.email(),
                                found.displayName(),
                                AuthMethod.OIDC,
                                !hasConfirmedTotp,
                                sessions.clock().instant()));
                return "redirect:/sign-in/verify-2fa";
            }

            sessions.complete(
                    request,
                    response,
                    new AuthUser(
                            found.id(),
                            tenant.slug(),
                            found.email(),
                            found.displayName(),
                            AuthMethod.OIDC,
                            false,
                            sessions.clock().instant()));
            return "redirect:/";
        } catch (RuntimeException ex) {
            log.warn("K-12 SSO callback failed in district {} for provider {}: {}",
                    tenant.slug(), id, ex.getMessage());
            return refuse(request, response, tenant, "callback exchange or validation failed");
        }
    }

    private String refuse(
            HttpServletRequest request, HttpServletResponse response, TenantDescriptor tenant, String reason) {
        log.info("K-12 SSO sign-in refused in district {}: {}", tenant.slug(), reason);
        sessions.clear(request, response);
        return FAILURE_REDIRECT;
    }

    private StoredState takeStoredState(HttpServletRequest request) {
        HttpSession session = request.getSession(false);
        if (session == null) {
            return null;
        }
        Object raw = session.getAttribute(SESSION_STATE_ATTR);
        session.removeAttribute(SESSION_STATE_ATTR);
        if (!(raw instanceof String json) || json.isBlank()) {
            return null;
        }
        try {
            JsonNode root = JSON.readTree(json);
            String state = root.path("state").isString() ? root.path("state").asString() : null;
            String codeVerifier = root.path("codeVerifier").isString() ? root.path("codeVerifier").asString() : null;
            String districtSlug = root.path("districtSlug").isString() ? root.path("districtSlug").asString() : null;
            String redirectUri = root.path("redirectUri").isString() ? root.path("redirectUri").asString() : null;
            long providerId = root.path("providerId").asLong(-1L);
            long issuedAt = root.path("issuedAt").asLong(0L);
            if (state == null || codeVerifier == null || districtSlug == null || redirectUri == null || providerId <= 0) {
                return null;
            }
            return new StoredState(state, codeVerifier, providerId, districtSlug, redirectUri, issuedAt);
        } catch (RuntimeException ex) {
            return null;
        }
    }

    static String requestBaseUrl(HttpServletRequest request) {
        String scheme = request.getScheme();
        String host = request.getServerName();
        int port = request.getServerPort();
        boolean isDefault = ("https".equalsIgnoreCase(scheme) && port == 443)
                || ("http".equalsIgnoreCase(scheme) && port == 80);
        StringBuilder sb = new StringBuilder(scheme).append("://").append(host);
        if (!isDefault && port > 0) {
            sb.append(':').append(port);
        }
        String ctx = request.getContextPath();
        if (ctx != null && !ctx.isEmpty() && !"/".equals(ctx)) {
            sb.append(ctx);
        }
        return sb.toString();
    }

    private record StoredState(
            String state,
            String codeVerifier,
            long providerId,
            String districtSlug,
            String redirectUri,
            long issuedAt) {}
}
