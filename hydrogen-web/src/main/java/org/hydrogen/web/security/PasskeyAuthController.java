package org.hydrogen.web.security;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.time.Duration;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import javax.sql.DataSource;
import org.hydrogen.core.role.HydrogenRole;
import org.hydrogen.core.role.HydrogenRoleProperties;
import org.hydrogen.core.tenant.TenantContext;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.domain.auth.AuthIdentityRepository;
import org.hydrogen.domain.auth.AuthMethod;
import org.hydrogen.domain.auth.AuthUser;
import org.hydrogen.domain.auth.PendingSignIn;
import org.hydrogen.domain.auth.webauthn.PasskeyService;
import org.hydrogen.domain.auth.webauthn.WebAuthnException;
import org.hydrogen.domain.auth.webauthn.WebAuthnVerifier;
import org.hydrogen.domain.federation.LmsFederationService;
import org.hydrogen.domain.home.HomeReach;
import org.hydrogen.domain.home.HomeReachService;
import org.hydrogen.domain.portals.PortalAccessService;
import org.hydrogen.web.audit.NonStudentEndpoint;
import org.hydrogen.web.dataworkspace.ConditionalOnDataWorkspaceRole;
import org.hydrogen.web.tenancy.TrustedProxyMatcher;
import org.hydrogen.web.ui.RootController;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.env.Environment;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

/**
 * JSON WebAuthn / FIDO2 sign-in and second-factor step-up ceremony endpoints:
 * <ul>
 *   <li>{@code POST /sign-in/passkey/options} — discoverable passkey challenge issuance.</li>
 *   <li>{@code POST /sign-in/passkey/verify} — assertion verification, clone detection, UV single-step MFA or step-up.</li>
 *   <li>{@code POST /sign-in/verify-2fa/passkey/options} — step-up challenge with user's active credentials.</li>
 *   <li>{@code POST /sign-in/verify-2fa/passkey/verify} — security key / passkey completion of {@link PendingSignIn}.</li>
 * </ul>
 *
 * <p>Every endpoint enforces CSRF ({@code X-CSRF-TOKEN}), {@link SignInRateLimiter}, strict origin/host binding via
 * {@link WebAuthnOriginResolver}, and {@code Cache-Control: private, no-store} + {@code Vary: Cookie}.
 */
@RestController
@ConditionalOnDataWorkspaceRole
@NonStudentEndpoint("Authentication")
public class PasskeyAuthController {

    private static final SignInRateLimiter.Limit CREDENTIAL_LIMIT =
            new SignInRateLimiter.Limit(10, Duration.ofMinutes(10));
    private static final SignInRateLimiter.Limit SECOND_FACTOR_LIMIT =
            new SignInRateLimiter.Limit(5, Duration.ofMinutes(10));

    private static final String GENERIC_VERIFY_ERROR =
            "That passkey could not be verified. Try again, or choose another way to sign in.";
    private static final String CLONE_VERIFY_ERROR =
            "That passkey could not be verified. Contact your IT helpdesk if this repeats.";
    private static final String RATE_LIMIT_ERROR =
            "Too many attempts. Wait a few minutes and try again.";

    private final TenantPoolManager pools;
    private final PasskeyService passkeys;
    private final AuthIdentityRepository identities;
    private final SignInSessions sessions;
    private final SignInRateLimiter limiter;
    private final SignInRateLimiter.Limit attemptLimit;
    private final TrustedProxyMatcher trustedProxies;
    private final WebAuthnOriginResolver originResolver;
    private final HomeReachService homeReaches;
    private final PortalAccessService portalAccess;
    private final LmsFederationService federationService;
    private final boolean webRoleEnabled;

    public PasskeyAuthController(
            TenantPoolManager pools,
            PasskeyService passkeys,
            AuthIdentityRepository identities,
            SignInSessions sessions,
            SignInRateLimiter limiter,
            SignInRateLimiter.Limit signInAttemptLimit,
            TrustedProxyMatcher trustedProxies,
            WebAuthnOriginResolver originResolver,
            ObjectProvider<HomeReachService> homeReaches,
            ObjectProvider<PortalAccessService> portalAccess,
            Environment environment) {
        this(pools, passkeys, identities, sessions, limiter, signInAttemptLimit, trustedProxies, originResolver,
                homeReaches, portalAccess, null, environment);
    }

    @Autowired
    public PasskeyAuthController(
            TenantPoolManager pools,
            PasskeyService passkeys,
            AuthIdentityRepository identities,
            SignInSessions sessions,
            SignInRateLimiter limiter,
            SignInRateLimiter.Limit signInAttemptLimit,
            TrustedProxyMatcher trustedProxies,
            WebAuthnOriginResolver originResolver,
            ObjectProvider<HomeReachService> homeReaches,
            ObjectProvider<PortalAccessService> portalAccess,
            ObjectProvider<LmsFederationService> federationServiceProvider,
            Environment environment) {
        this.pools = Objects.requireNonNull(pools, "pools");
        this.passkeys = Objects.requireNonNull(passkeys, "passkeys");
        this.identities = Objects.requireNonNull(identities, "identities");
        this.sessions = Objects.requireNonNull(sessions, "sessions");
        this.limiter = Objects.requireNonNull(limiter, "limiter");
        this.attemptLimit = Objects.requireNonNull(signInAttemptLimit, "signInAttemptLimit");
        this.trustedProxies = Objects.requireNonNull(trustedProxies, "trustedProxies");
        this.originResolver = Objects.requireNonNull(originResolver, "originResolver");
        this.homeReaches = homeReaches == null ? null : homeReaches.getIfAvailable();
        this.portalAccess = portalAccess == null ? null : portalAccess.getIfAvailable();
        this.federationService = federationServiceProvider == null ? null : federationServiceProvider.getIfAvailable();
        this.webRoleEnabled = HydrogenRoleProperties.from(environment).isEnabled(HydrogenRole.WEB);
    }

    public record AssertionResponsePayload(
            String clientDataJSON,
            String authenticatorData,
            String signature,
            String userHandle) {}

    public record AssertionVerifyRequest(
            String id,
            String rawId,
            String type,
            AssertionResponsePayload response) {}

    @PostMapping(value = "/sign-in/passkey/options", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Map<String, Object>> authenticationOptions(
            HttpServletRequest request, HttpServletResponse response) {
        noStore(response);
        String clientIp = client(request);
        if (!limiter.tryAcquire("sign-in", clientIp, attemptLimit)) {
            return errorResponse(HttpStatus.TOO_MANY_REQUESTS, RATE_LIMIT_ERROR);
        }
        TenantDescriptor tenant = TenantContext.requireCurrent();
        WebAuthnOriginResolver.ResolvedOrigin origin;
        try {
            origin = originResolver.resolve(request, tenant);
        } catch (ResponseStatusException e) {
            return errorResponse(HttpStatus.valueOf(e.getStatusCode().value()),
                    e.getReason() != null ? e.getReason() : "Invalid request origin.");
        }
        try {
            PasskeyService.AssertionOptions opts = passkeys.beginAuthentication(
                    pools.primaryFor(tenant), tenant.slug(), origin.rpId(), origin.expectedOrigin(), clientIp);
            return ResponseEntity.ok(toAssertionOptionsMap(opts));
        } catch (WebAuthnException e) {
            if (e.reason() == WebAuthnException.Reason.POLICY_VIOLATION) {
                return errorResponse(HttpStatus.FORBIDDEN, "Passkeys are disabled for this district.");
            }
            return errorResponse(HttpStatus.BAD_REQUEST, GENERIC_VERIFY_ERROR);
        }
    }

    @PostMapping(
            value = "/sign-in/passkey/verify",
            consumes = MediaType.APPLICATION_JSON_VALUE,
            produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Map<String, Object>> verifyAuthentication(
            @RequestBody(required = false) AssertionVerifyRequest body,
            HttpServletRequest request,
            HttpServletResponse response) {
        noStore(response);
        String clientIp = client(request);
        if (!limiter.tryAcquire("sign-in", clientIp, attemptLimit)) {
            return errorResponse(HttpStatus.TOO_MANY_REQUESTS, RATE_LIMIT_ERROR);
        }
        TenantDescriptor tenant = TenantContext.requireCurrent();
        WebAuthnOriginResolver.ResolvedOrigin origin;
        try {
            origin = originResolver.resolve(request, tenant);
        } catch (ResponseStatusException e) {
            return errorResponse(HttpStatus.valueOf(e.getStatusCode().value()),
                    e.getReason() != null ? e.getReason() : "Invalid request origin.");
        }
        if (body == null || body.response() == null) {
            return errorResponse(HttpStatus.UNAUTHORIZED, GENERIC_VERIFY_ERROR);
        }
        try {
            String rawCredId = body.rawId() != null && !body.rawId().isBlank() ? body.rawId() : body.id();
            byte[] credId = WebAuthnVerifier.decodeBase64Url(rawCredId, "id");
            String credHashHex = HexFormat.of().formatHex(WebAuthnVerifier.sha256(credId));
            if (!limiter.tryAcquire("passkey-cred", tenant.slug() + "|" + credHashHex, CREDENTIAL_LIMIT)) {
                return errorResponse(HttpStatus.TOO_MANY_REQUESTS, RATE_LIMIT_ERROR);
            }

            byte[] clientDataJson = WebAuthnVerifier.decodeBase64Url(body.response().clientDataJSON(), "clientDataJSON");
            byte[] authData = WebAuthnVerifier.decodeBase64Url(body.response().authenticatorData(), "authenticatorData");
            byte[] signature = WebAuthnVerifier.decodeBase64Url(body.response().signature(), "signature");
            byte[] userHandle = (body.response().userHandle() == null || body.response().userHandle().isBlank())
                    ? null
                    : WebAuthnVerifier.decodeBase64Url(body.response().userHandle(), "userHandle");

            DataSource ds = pools.primaryFor(tenant);
            PasskeyService.AuthenticationResult result = passkeys.completeAuthentication(
                    ds, tenant.slug(), credId, clientDataJson, authData, signature, userHandle,
                    origin.rpId(), origin.expectedOrigin(), clientIp);

            if (result.requiresStepUp()) {
                sessions.startPending(request, response, new PendingSignIn(
                        result.user().id(),
                        tenant.slug(),
                        result.user().email(),
                        result.user().displayName(),
                        AuthMethod.PASSKEY,
                        result.mayEnrolTotp(),
                        sessions.clock().instant()));
                return ResponseEntity.ok(Map.of("status", "step_up", "redirectUrl", "/sign-in/verify-2fa"));
            }

            sessions.complete(request, response, new AuthUser(
                    result.user().id(),
                    tenant.slug(),
                    result.user().email(),
                    result.user().displayName(),
                    AuthMethod.PASSKEY,
                    result.secondFactorVerified(),
                    sessions.clock().instant()));
            String landing = resolveLandingUrl(request, ds, result.user().id());
            return ResponseEntity.ok(Map.of("status", "authenticated", "redirectUrl", landing));
        } catch (WebAuthnException e) {
            if (e.reason() == WebAuthnException.Reason.CLONE_DETECTED) {
                return errorResponse(HttpStatus.UNAUTHORIZED, CLONE_VERIFY_ERROR);
            }
            return errorResponse(HttpStatus.UNAUTHORIZED, GENERIC_VERIFY_ERROR);
        }
    }

    @PostMapping(value = "/sign-in/verify-2fa/passkey/options", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Map<String, Object>> stepUpOptions(
            HttpServletRequest request, HttpServletResponse response) {
        noStore(response);
        Optional<PendingSignIn> pendingOpt = sessions.pending(request);
        if (pendingOpt.isEmpty()) {
            return errorResponse(HttpStatus.UNAUTHORIZED, "Your sign-in session expired. Start over.");
        }
        PendingSignIn pending = pendingOpt.get();
        String clientIp = client(request);
        if (!limiter.tryAcquire("second-factor", clientIp, attemptLimit)
                || !limiter.tryAcquire("second-factor-user", pending.districtSlug() + ":" + pending.userId(), SECOND_FACTOR_LIMIT)) {
            return errorResponse(HttpStatus.TOO_MANY_REQUESTS, RATE_LIMIT_ERROR);
        }
        TenantDescriptor tenant = TenantContext.requireCurrent();
        WebAuthnOriginResolver.ResolvedOrigin origin;
        try {
            origin = originResolver.resolve(request, tenant);
        } catch (ResponseStatusException e) {
            return errorResponse(HttpStatus.valueOf(e.getStatusCode().value()),
                    e.getReason() != null ? e.getReason() : "Invalid request origin.");
        }
        try {
            PasskeyService.AssertionOptions opts = passkeys.beginStepUp(
                    pools.primaryFor(tenant), tenant.slug(), pending.userId(),
                    origin.rpId(), origin.expectedOrigin(), clientIp);
            return ResponseEntity.ok(toAssertionOptionsMap(opts));
        } catch (WebAuthnException e) {
            HttpStatus status = e.reason() == WebAuthnException.Reason.POLICY_VIOLATION
                    ? HttpStatus.FORBIDDEN
                    : HttpStatus.BAD_REQUEST;
            return errorResponse(status, e.getMessage());
        }
    }

    @PostMapping(
            value = "/sign-in/verify-2fa/passkey/verify",
            consumes = MediaType.APPLICATION_JSON_VALUE,
            produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Map<String, Object>> verifyStepUp(
            @RequestBody(required = false) AssertionVerifyRequest body,
            HttpServletRequest request,
            HttpServletResponse response) {
        noStore(response);
        Optional<PendingSignIn> pendingOpt = sessions.pending(request);
        if (pendingOpt.isEmpty()) {
            return errorResponse(HttpStatus.UNAUTHORIZED, "Your sign-in session expired. Start over.");
        }
        PendingSignIn pending = pendingOpt.get();
        String clientIp = client(request);
        if (!limiter.tryAcquire("second-factor", clientIp, attemptLimit)
                || !limiter.tryAcquire("second-factor-user", pending.districtSlug() + ":" + pending.userId(), SECOND_FACTOR_LIMIT)) {
            return errorResponse(HttpStatus.TOO_MANY_REQUESTS, RATE_LIMIT_ERROR);
        }
        TenantDescriptor tenant = TenantContext.requireCurrent();
        WebAuthnOriginResolver.ResolvedOrigin origin;
        try {
            origin = originResolver.resolve(request, tenant);
        } catch (ResponseStatusException e) {
            return errorResponse(HttpStatus.valueOf(e.getStatusCode().value()),
                    e.getReason() != null ? e.getReason() : "Invalid request origin.");
        }
        if (body == null || body.response() == null) {
            return errorResponse(HttpStatus.UNAUTHORIZED, GENERIC_VERIFY_ERROR);
        }
        try {
            String rawCredId = body.rawId() != null && !body.rawId().isBlank() ? body.rawId() : body.id();
            byte[] credId = WebAuthnVerifier.decodeBase64Url(rawCredId, "id");
            byte[] clientDataJson = WebAuthnVerifier.decodeBase64Url(body.response().clientDataJSON(), "clientDataJSON");
            byte[] authData = WebAuthnVerifier.decodeBase64Url(body.response().authenticatorData(), "authenticatorData");
            byte[] signature = WebAuthnVerifier.decodeBase64Url(body.response().signature(), "signature");
            byte[] userHandle = (body.response().userHandle() == null || body.response().userHandle().isBlank())
                    ? null
                    : WebAuthnVerifier.decodeBase64Url(body.response().userHandle(), "userHandle");

            DataSource ds = pools.primaryFor(tenant);
            passkeys.completeStepUp(
                    ds, tenant.slug(), pending.userId(), credId, clientDataJson, authData, signature, userHandle,
                    origin.rpId(), origin.expectedOrigin(), clientIp);

            if (identities.findActiveUserById(ds, pending.userId()).isEmpty()) {
                sessions.clear(request, response);
                return errorResponse(HttpStatus.UNAUTHORIZED, GENERIC_VERIFY_ERROR);
            }
            if (pending.method() == AuthMethod.BREAK_GLASS
                    || pending.method() == AuthMethod.EMAIL_OTP
                    || pending.method() == AuthMethod.PASSKEY) {
                identities.recordSignIn(ds, pending.userId(), pending.method(), null, null, pending.email());
            }
            sessions.complete(request, response, pending.complete(sessions.clock().instant()));
            String landing = resolveLandingUrl(request, ds, pending.userId());
            return ResponseEntity.ok(Map.of("status", "authenticated", "redirectUrl", landing));
        } catch (WebAuthnException e) {
            if (e.reason() == WebAuthnException.Reason.CLONE_DETECTED) {
                return errorResponse(HttpStatus.UNAUTHORIZED, CLONE_VERIFY_ERROR);
            }
            return errorResponse(HttpStatus.UNAUTHORIZED, GENERIC_VERIFY_ERROR);
        }
    }

    private String resolveLandingUrl(HttpServletRequest request, DataSource ds, long userId) {
        if (!webRoleEnabled) {
            return "/data";
        }
        String unifiedLanding = TrackSelectionController.resolveUnifiedLanding(request, ds, federationService, null);
        if (unifiedLanding != null) {
            return unifiedLanding;
        }
        if (portalAccess != null && homeReaches != null) {
            HomeReach reach = homeReaches.reachOf(ds, userId);
            if (!reach.hasOffice()
                    && !reach.hasTeaching()
                    && reach.studentFilter().isNone()
                    && !reach.hasPermission("students.menu")
                    && portalAccess.resolvePortalHome(ds, userId).hasAccess()) {
                return "/portal";
            }
        } else if (portalAccess != null && passkeys.activeRoleKeys(ds, userId).isEmpty()
                && portalAccess.resolvePortalHome(ds, userId).hasAccess()) {
            return "/portal";
        }
        return "/home";
    }

    private static Map<String, Object> toAssertionOptionsMap(PasskeyService.AssertionOptions opts) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("challenge", opts.challenge());
        out.put("rpId", opts.rpId());
        out.put("timeout", opts.timeoutMs());
        out.put("userVerification", opts.userVerification());
        List<Map<String, Object>> allowed = opts.allowCredentials().stream()
                .map(PasskeyAuthController::toCredentialDescriptorMap)
                .toList();
        out.put("allowCredentials", allowed);
        return out;
    }

    static Map<String, Object> toCredentialDescriptorMap(PasskeyService.CredentialDescriptor cred) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("type", "public-key");
        map.put("id", cred.id());
        if (!cred.transports().isEmpty()) {
            map.put("transports", cred.transports());
        }
        return map;
    }

    private static ResponseEntity<Map<String, Object>> errorResponse(HttpStatus status, String message) {
        return ResponseEntity.status(status).body(Map.of("error", message));
    }

    private static void noStore(HttpServletResponse response) {
        response.setHeader(HttpHeaders.CACHE_CONTROL, "private, no-store");
        response.setHeader(HttpHeaders.VARY, "Cookie");
    }

    private String client(HttpServletRequest request) {
        return ClientAddress.of(request, trustedProxies);
    }
}
