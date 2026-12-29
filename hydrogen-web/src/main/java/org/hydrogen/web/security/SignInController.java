package org.hydrogen.web.security;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import javax.sql.DataSource;
import org.hydrogen.web.dataworkspace.ConditionalOnDataWorkspaceRole;
import org.hydrogen.core.tenant.TenantContext;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.domain.auth.AuthMethod;
import org.hydrogen.domain.auth.AuthUser;
import org.hydrogen.domain.auth.BreakGlassAuthService;
import org.hydrogen.domain.auth.DirectoryUser;
import org.hydrogen.domain.auth.EmailOtpService;
import org.hydrogen.domain.auth.PendingSignIn;
import org.hydrogen.domain.auth.TotpService;
import org.hydrogen.domain.auth.saml.SamlIdpConfigService;
import org.hydrogen.domain.auth.webauthn.PasskeyService;
import org.hydrogen.domain.security.ZeroTrustSessionService;
import org.hydrogen.web.audit.NonStudentEndpoint;
import org.hydrogen.web.tenancy.TrustedProxyMatcher;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;

/**
 * The sign-in pages: the district's identity providers, a passwordless email code, the break-glass password, and
 * the second-factor step.
 *
 * <ul>
 *   <li>{@code GET /sign-in}: the choices. OIDC links go to Spring Security's {@code /oauth2/authorization/{id}}.
 *   <li>{@code POST /sign-in/email}, then {@code POST /sign-in/email/verify}: the email code. The answer to a code
 *       request is the same whether or not the address is a user. A user with an authenticator still owes TOTP.
 *   <li>{@code POST /sign-in/break-glass}: password, then always TOTP.
 *   <li>{@code GET/POST /sign-in/verify-2fa}: the second factor, a TOTP or recovery code. A user sent here by an OIDC
 *       provider without a multi-factor {@code amr} and with no authenticator yet sets one up on this page
 *       ({@code POST /sign-in/verify-2fa/enrol}) and is shown recovery codes once.
 * </ul>
 *
 * <p>Every post is CSRF-protected and rate limited per client address ({@link SignInRateLimiter}); refusals never say
 * which part was wrong.
 */
@Controller
@ConditionalOnDataWorkspaceRole
@NonStudentEndpoint("Authentication")
public class SignInController {

    /** Session attribute of a pending second factor (see {@link SignInSessions}). */
    public static final String PENDING_ATTRIBUTE = SignInSessions.PENDING_ATTRIBUTE;

    static final int TOO_MANY_REQUESTS = 429;
    private static final String VERIFY_PATH = "/sign-in/verify-2fa";
    private static final SignInRateLimiter.Limit SECOND_FACTOR_LIMIT =
            new SignInRateLimiter.Limit(5, java.time.Duration.ofMinutes(10));

    private final TenantPoolManager pools;
    private final TenantClientRegistrationRepository registrations;
    private final EmailOtpService emailCodes;
    private final BreakGlassAuthService breakGlass;
    private final TotpService totp;
    private final org.hydrogen.domain.auth.AuthIdentityRepository identities;
    private final SignInSessions sessions;
    private final SignInRateLimiter limiter;
    private final SignInRateLimiter.Limit attemptLimit;
    private final TrustedProxyMatcher trustedProxies;
    private final DevSignInOptionsProvider devSignInOptions;
    private final PasskeyService passkeys;
    private final SamlIdpConfigService samlConfigs;
    private final ZeroTrustSessionService zeroTrustSessions;

    public SignInController(TenantPoolManager pools, TenantClientRegistrationRepository registrations,
            EmailOtpService emailCodes, BreakGlassAuthService breakGlass, TotpService totp,
            org.hydrogen.domain.auth.AuthIdentityRepository identities, SignInSessions sessions, SignInRateLimiter limiter,
            SignInRateLimiter.Limit signInAttemptLimit, TrustedProxyMatcher trustedProxies,
            ObjectProvider<DevSignInOptionsProvider> devSignInOptions) {
        this(pools, registrations, emailCodes, breakGlass, totp, identities, sessions, limiter, signInAttemptLimit,
                trustedProxies, devSignInOptions, null, null, null);
    }

    public SignInController(TenantPoolManager pools, TenantClientRegistrationRepository registrations,
            EmailOtpService emailCodes, BreakGlassAuthService breakGlass, TotpService totp,
            org.hydrogen.domain.auth.AuthIdentityRepository identities, SignInSessions sessions, SignInRateLimiter limiter,
            SignInRateLimiter.Limit signInAttemptLimit, TrustedProxyMatcher trustedProxies,
            ObjectProvider<DevSignInOptionsProvider> devSignInOptions,
            ObjectProvider<PasskeyService> passkeys) {
        this(pools, registrations, emailCodes, breakGlass, totp, identities, sessions, limiter, signInAttemptLimit,
                trustedProxies, devSignInOptions, passkeys, null, null);
    }

    public SignInController(TenantPoolManager pools, TenantClientRegistrationRepository registrations,
            EmailOtpService emailCodes, BreakGlassAuthService breakGlass, TotpService totp,
            org.hydrogen.domain.auth.AuthIdentityRepository identities, SignInSessions sessions, SignInRateLimiter limiter,
            SignInRateLimiter.Limit signInAttemptLimit, TrustedProxyMatcher trustedProxies,
            ObjectProvider<DevSignInOptionsProvider> devSignInOptions,
            ObjectProvider<PasskeyService> passkeys,
            ObjectProvider<SamlIdpConfigService> samlConfigs) {
        this(pools, registrations, emailCodes, breakGlass, totp, identities, sessions, limiter, signInAttemptLimit,
                trustedProxies, devSignInOptions, passkeys, samlConfigs, null);
    }

    @Autowired
    public SignInController(TenantPoolManager pools, TenantClientRegistrationRepository registrations,
            EmailOtpService emailCodes, BreakGlassAuthService breakGlass, TotpService totp,
            org.hydrogen.domain.auth.AuthIdentityRepository identities, SignInSessions sessions, SignInRateLimiter limiter,
            SignInRateLimiter.Limit signInAttemptLimit, TrustedProxyMatcher trustedProxies,
            ObjectProvider<DevSignInOptionsProvider> devSignInOptions,
            ObjectProvider<PasskeyService> passkeys,
            ObjectProvider<SamlIdpConfigService> samlConfigs,
            ObjectProvider<ZeroTrustSessionService> zeroTrustSessions) {
        this.pools = Objects.requireNonNull(pools, "pools");
        this.registrations = Objects.requireNonNull(registrations, "registrations");
        this.emailCodes = Objects.requireNonNull(emailCodes, "emailCodes");
        this.breakGlass = Objects.requireNonNull(breakGlass, "breakGlass");
        this.totp = Objects.requireNonNull(totp, "totp");
        this.identities = Objects.requireNonNull(identities, "identities");
        this.sessions = Objects.requireNonNull(sessions, "sessions");
        this.limiter = Objects.requireNonNull(limiter, "limiter");
        this.attemptLimit = Objects.requireNonNull(signInAttemptLimit, "signInAttemptLimit");
        this.trustedProxies = Objects.requireNonNull(trustedProxies, "trustedProxies");
        this.devSignInOptions = devSignInOptions == null ? null : devSignInOptions.getIfAvailable();
        this.passkeys = passkeys == null ? null : passkeys.getIfAvailable();
        this.samlConfigs = samlConfigs == null ? null : samlConfigs.getIfAvailable();
        this.zeroTrustSessions = zeroTrustSessions == null ? null : zeroTrustSessions.getIfAvailable();
    }

    public static final String SIGN_IN_NEXT_ATTR = "SIGN_IN_NEXT_PATH";

    /** Accepts only safe local {@code /portal} paths for post-sign-in handoff (e.g. {@code /portal/enroll}). */
    public static String sanitizeNextPath(String raw) {
        if (raw == null) {
            return null;
        }
        String trimmed = raw.trim();
        if (trimmed.isEmpty() || trimmed.length() > 160) {
            return null;
        }
        if (trimmed.contains("\r") || trimmed.contains("\n") || trimmed.contains("\\") || trimmed.contains("//")) {
            return null;
        }
        if ("/portal".equals(trimmed) || trimmed.startsWith("/portal/")) {
            return trimmed;
        }
        return null;
    }

    @GetMapping("/sign-in")
    public String signIn(
            @RequestParam(name = "error", required = false) String error,
            @RequestParam(name = "notice", required = false) String notice,
            @RequestParam(name = "next", required = false) String next,
            HttpServletRequest request,
            Model model) {
        String safeNext = sanitizeNextPath(next);
        if (AuthUserSecurityContextRepository.currentUser(request).isPresent()) {
            return safeNext != null ? "redirect:" + safeNext : "redirect:/";
        }
        if (safeNext != null) {
            request.getSession(true).setAttribute(SIGN_IN_NEXT_ATTR, safeNext);
        }
        String message = noticeMessage(notice);
        if (message == null && error != null) {
            message = "We couldn't finish signing you in. Try again, or pick another way to sign in.";
        }
        return signInPage(model, "start", null, message);
    }

    @PostMapping("/sign-in/email")
    public String requestCode(@RequestParam(name = "email", defaultValue = "") String email, HttpServletRequest request,
            HttpServletResponse response, Model model) {
        if (!withinLimit(request, "sign-in")) {
            return tooMany(response, model, "start", null);
        }
        TenantDescriptor tenant = TenantContext.requireCurrent();
        String address = EmailOtpService.normalize(email);
        return switch (emailCodes.issue(district(tenant), tenant.slug(), address, client(request))) {
            case SENT -> signInPage(model, "code", address, null);
            case INVALID -> signInPage(model, "start", null, "Enter your email address.");
            case RATE_LIMITED -> tooMany(response, model, "start", null);
        };
    }

    @PostMapping("/sign-in/email/verify")
    public String verifyCode(@RequestParam(name = "email", defaultValue = "") String email,
            @RequestParam(name = "code", defaultValue = "") String code, HttpServletRequest request,
            HttpServletResponse response, Model model) {
        String address = EmailOtpService.normalize(email);
        if (!withinLimit(request, "sign-in")) {
            return tooMany(response, model, "code", address);
        }
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = district(tenant);
        Optional<DirectoryUser> user = emailCodes.verify(ds, tenant.slug(), address, code);
        if (user.isEmpty()) {
            return signInPage(model, "code", address, "We couldn't verify that code. Check the 6 digits or ask for a new one.");
        }
        DirectoryUser found = user.get();
        if (isAccountFrozen(ds, found.id())) {
            return "redirect:/sign-in?notice=account_frozen";
        }
        if (totp.hasConfirmed(ds, found.id())) {
            sessions.startPending(request, response, pending(found, tenant, AuthMethod.EMAIL_OTP, false));
            return "redirect:" + VERIFY_PATH;
        }
        boolean hasActivePasskey = passkeys != null
                ? passkeys.hasActivePasskey(ds, found.id())
                : identities.hasActivePasskey(ds, found.id());
        boolean passkeyStepUpAvailable = hasActivePasskey
                && passkeys != null
                && passkeys.isEnabledForDistrict(ds);
        if (identities.isRequireMfaForPrivileged(ds) && identities.isPrivilegedUser(ds, found.id())) {
            // P0-31: Privileged / Tier-3 roles must never complete single-factor Email OTP sign-in.
            // Lacking both confirmed TOTP and an active passkey, force MFA enrollment (mayEnrol = true);
            // when an active passkey is enrolled, require second-factor step-up without allowing TOTP override.
            boolean mayEnrol = !passkeyStepUpAvailable;
            sessions.startPending(request, response, pending(found, tenant, AuthMethod.EMAIL_OTP, mayEnrol));
            return "redirect:" + VERIFY_PATH;
        }
        identities.recordSignIn(ds, found.id(), AuthMethod.EMAIL_OTP, null, null, address);
        sessions.complete(request, response, new AuthUser(found.id(), tenant.slug(), found.email(), found.displayName(),
                AuthMethod.EMAIL_OTP, false, sessions.clock().instant()));
        return "redirect:/";
    }

    @PostMapping("/sign-in/break-glass")
    public String breakGlass(@RequestParam(name = "email", defaultValue = "") String email,
            @RequestParam(name = "password", defaultValue = "") String password, HttpServletRequest request,
            HttpServletResponse response, Model model) {
        String address = EmailOtpService.normalize(email);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        if (!withinLimit(request, "sign-in")
                || !limiter.tryAcquire("break-glass-account", tenant.slug() + "|" + client(request) + "|" + address, attemptLimit)) {
            return tooMany(response, model, "start", null);
        }
        DataSource ds = district(tenant);
        Optional<DirectoryUser> user = breakGlass.checkPassword(ds, tenant.slug(), address, password);
        if (user.isEmpty()) {
            return signInPage(model, "start", null, "We couldn't match those sign-in details. Check your email and password and try again.");
        }
        DirectoryUser found = user.get();
        if (isAccountFrozen(ds, found.id())) {
            return "redirect:/sign-in?notice=account_frozen";
        }
        sessions.startPending(request, response, pending(found, tenant, AuthMethod.BREAK_GLASS, false));
        return "redirect:" + VERIFY_PATH;
    }

    @GetMapping(VERIFY_PATH)
    public String secondFactor(HttpServletRequest request, Model model) {
        Optional<PendingSignIn> pending = sessions.pending(request);
        if (pending.isEmpty()) {
            return "redirect:/sign-in";
        }
        return secondFactorPage(model, pending.get(), null);
    }

    @PostMapping(VERIFY_PATH)
    public String checkSecondFactor(@RequestParam(name = "code", defaultValue = "") String code, HttpServletRequest request,
            HttpServletResponse response, Model model) {
        Optional<PendingSignIn> pending = sessions.pending(request);
        if (pending.isEmpty()) {
            return "redirect:/sign-in";
        }
        PendingSignIn p = pending.get();
        if (!withinLimit(request, "second-factor")
                || !limiter.tryAcquire("second-factor-user", p.districtSlug() + ":" + p.userId(), SECOND_FACTOR_LIMIT)) {
            response.setStatus(TOO_MANY_REQUESTS);
            return secondFactorPage(model, p, "Too many attempts. Wait a few minutes and try again.");
        }
        DataSource ds = district(TenantContext.requireCurrent());
        boolean ok = totp.verify(ds, p.districtSlug(), p.userId(), code) || totp.useRecoveryCode(ds, p.userId(), code);
        if (!ok) {
            return secondFactorPage(model, p, "We couldn't match that code. Check your authenticator app or use a recovery code.");
        }
        if (identities.findActiveUserById(ds, p.userId()).isEmpty()) {
            clearPending(request);
            return "redirect:/sign-in?error";
        }
        if (isAccountFrozen(ds, p.userId())) {
            clearPending(request);
            return "redirect:/sign-in?notice=account_frozen";
        }
        if (p.method() == AuthMethod.BREAK_GLASS || p.method() == AuthMethod.EMAIL_OTP || p.method() == AuthMethod.PASSKEY) {
            identities.recordSignIn(ds, p.userId(), p.method(), null, null, p.email());
        }
        sessions.complete(request, response, p.complete(sessions.clock().instant()));
        return "redirect:/";
    }

    @PostMapping(VERIFY_PATH + "/enrol")
    public String confirmEnrolment(@RequestParam(name = "code", defaultValue = "") String code, HttpServletRequest request,
            HttpServletResponse response, Model model) {
        Optional<PendingSignIn> pending = sessions.pending(request);
        if (pending.isEmpty() || !pending.get().mayEnrol()) {
            return "redirect:/sign-in";
        }
        PendingSignIn p = pending.get();
        if (!withinLimit(request, "second-factor")
                || !limiter.tryAcquire("second-factor-user", p.districtSlug() + ":" + p.userId(), SECOND_FACTOR_LIMIT)) {
            response.setStatus(TOO_MANY_REQUESTS);
            return secondFactorPage(model, p, "Too many attempts. Wait a few minutes and try again.");
        }
        DataSource ds = district(TenantContext.requireCurrent());
        if (!totp.confirm(ds, p.districtSlug(), p.userId(), code)) {
            return secondFactorPage(model, p, "We couldn't match that code. Check the time on your phone and try the newest code.");
        }
        if (identities.findActiveUserById(ds, p.userId()).isEmpty()) {
            clearPending(request);
            return "redirect:/sign-in?error";
        }
        if (isAccountFrozen(ds, p.userId())) {
            clearPending(request);
            return "redirect:/sign-in?notice=account_frozen";
        }
        List<String> recoveryCodes = totp.regenerateRecoveryCodes(ds, p.userId());
        if (p.method() == AuthMethod.BREAK_GLASS || p.method() == AuthMethod.EMAIL_OTP || p.method() == AuthMethod.PASSKEY) {
            identities.recordSignIn(ds, p.userId(), p.method(), null, null, p.email());
        }
        sessions.complete(request, response, p.complete(sessions.clock().instant()));
        model.addAttribute("page", new SecondFactorPage(TenantContext.requireCurrent().displayName(), p.displayName(),
                "recovery", null, null, recoveryCodes, null, TemplateSecurity.csrf(), TemplateSecurity.cspNonce()));
        return "auth/verify_2fa";
    }

    private String secondFactorPage(Model model, PendingSignIn p, String error) {
        TenantDescriptor tenant = TenantContext.requireCurrent();
        String mode = "code";
        String secret = null;
        String uri = null;
        DataSource ds = district(tenant);
        if (p.mayEnrol() && !totp.hasConfirmed(ds, p.userId())) {
            TotpService.Enrolment enrolment = totp.pendingEnrolment(ds, tenant.slug(), p.userId(), p.email())
                    .orElseGet(() -> totp.enrol(ds, tenant.slug(), p.userId(), p.email()));
            mode = "enrol";
            secret = enrolment.secretBase32();
            uri = enrolment.otpauthUri();
        }
        boolean hasPasskeySecondFactor = passkeys != null
                && passkeys.isEnabledForDistrict(ds)
                && passkeys.hasActivePasskey(ds, p.userId());
        model.addAttribute("page", new SecondFactorPage(tenant.displayName(), p.displayName(), mode, secret, uri, List.of(),
                error, TemplateSecurity.csrf(), TemplateSecurity.cspNonce(), hasPasskeySecondFactor));
        return "auth/verify_2fa";
    }

    private String signInPage(Model model, String step, String email, String error) {
        TenantDescriptor tenant = TenantContext.requireCurrent();
        List<SignInPage.Provider> providers = new ArrayList<>();
        registrations.currentDistrictProviders().stream()
                .map(c -> new SignInPage.Provider(c.displayName(), c.signInPath()))
                .forEach(providers::add);
        if (samlConfigs != null) {
            samlConfigs.listEnabledProviders(district(tenant)).stream()
                    .map(p -> new SignInPage.Provider(p.displayName(), p.signInPath()))
                    .forEach(providers::add);
        }
        String devPath = devSignInOptions == null ? null : devSignInOptions.postPath();
        List<SignInPage.DevOption> devOptions = devSignInOptions == null
                ? List.of()
                : devSignInOptions.optionsFor(tenant);
        boolean passkeysEnabled = passkeys != null && passkeys.isEnabledForDistrict(district(tenant));
        model.addAttribute("page", new SignInPage(tenant.displayName(), providers, step, email, error,
                TemplateSecurity.csrf(), TemplateSecurity.cspNonce(), devPath, devOptions, passkeysEnabled));
        return "auth/sign_in";
    }

    private String tooMany(HttpServletResponse response, Model model, String step, String email) {
        response.setStatus(TOO_MANY_REQUESTS);
        return signInPage(model, step, email, "Too many attempts. Wait a few minutes and try again.");
    }

    private boolean withinLimit(HttpServletRequest request, String bucket) {
        return limiter.tryAcquire(bucket, client(request), attemptLimit);
    }

    private String client(HttpServletRequest request) {
        return ClientAddress.of(request, trustedProxies);
    }

    private DataSource district(TenantDescriptor tenant) {
        return pools.primaryFor(tenant);
    }

    private PendingSignIn pending(DirectoryUser user, TenantDescriptor tenant, AuthMethod method, boolean mayEnrol) {
        return new PendingSignIn(user.id(), tenant.slug(), user.email(), user.displayName(), method, mayEnrol,
                sessions.clock().instant());
    }

    private boolean isAccountFrozen(DataSource ds, long userId) {
        return zeroTrustSessions != null && zeroTrustSessions.isAccountFrozen(ds, userId);
    }

    private static void clearPending(HttpServletRequest request) {
        var existing = request.getSession(false);
        if (existing != null) {
            existing.removeAttribute(PENDING_ATTRIBUTE);
        }
    }

    private static String noticeMessage(String notice) {
        if (notice == null || notice.isBlank()) {
            return null;
        }
        return switch (notice.trim()) {
            case "session_revoked" ->
                "Your session was ended by your district's security controls. Sign in again to continue.";
            case "account_frozen" ->
                "This account has been temporarily frozen by your district IT security team. Contact your district administrator for assistance.";
            default -> null;
        };
    }
}
