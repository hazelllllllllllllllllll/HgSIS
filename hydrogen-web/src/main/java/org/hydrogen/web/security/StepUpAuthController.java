package org.hydrogen.web.security;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.Objects;
import java.util.Optional;
import javax.sql.DataSource;
import org.hydrogen.core.tenant.TenantContext;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.domain.auth.AuthMethod;
import org.hydrogen.domain.auth.AuthUser;
import org.hydrogen.domain.auth.DirectoryUser;
import org.hydrogen.domain.auth.EmailOtpService;
import org.hydrogen.domain.auth.TotpService;
import org.hydrogen.domain.security.ZeroTrustModels.ZeroTrustPolicy;
import org.hydrogen.domain.security.ZeroTrustPolicyService;
import org.hydrogen.domain.security.ZeroTrustSessionService;
import org.hydrogen.web.audit.NonStudentEndpoint;
import org.hydrogen.web.dataworkspace.ConditionalOnDataWorkspaceRole;
import org.hydrogen.web.tenancy.TrustedProxyMatcher;
import org.hydrogen.web.ui.PrivacyBlurFilter;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.View;

/**
 * Zero-Trust Step-Up Re-Authentication controller ({@code V105}).
 *
 * <p>Prompts signed-in {@code ROLE_USER} accounts to confirm their identity via authenticator app
 * (TOTP) or a one-time email verification code before sensitive actions proceed. Records the verified
 * timestamp in {@link #STEP_UP_AT_ATTR} as a plain epoch-millisecond {@link String} (strictly compatible
 * with {@link org.hydrogen.web.session.JsonSessionAttributeCodec}) and in {@code dbo.user_session_registry}.
 */
@Controller
@ConditionalOnDataWorkspaceRole
@NonStudentEndpoint("Zero-Trust step-up re-authentication")
public class StepUpAuthController {

    /**
     * HTTP session attribute storing the last step-up verification time as a plain epoch-millisecond
     * {@link String} (strictly allowlisted by {@code JsonSessionAttributeCodec}).
     */
    public static final String STEP_UP_AT_ATTR = "hydrogen.step_up_at";

    private static final int MAX_NEXT_LENGTH = 1024;
    private static final SignInRateLimiter.Limit STEP_UP_VERIFY_LIMIT =
            new SignInRateLimiter.Limit(5, Duration.ofMinutes(10));
    private static final DateTimeFormatter UTC_FMT =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm 'UTC'").withZone(ZoneOffset.UTC);

    private final TenantPoolManager pools;
    private final ZeroTrustPolicyService policyService;
    private final ZeroTrustSessionService sessionService;
    private final TotpService totp;
    private final EmailOtpService emailOtp;
    private final TrustedProxyMatcher trustedProxies;
    private final SignInRateLimiter limiter;
    private final Clock clock;

    @Autowired
    public StepUpAuthController(
            TenantPoolManager pools,
            ZeroTrustPolicyService policyService,
            ZeroTrustSessionService sessionService,
            TotpService totp,
            EmailOtpService emailOtp,
            TrustedProxyMatcher trustedProxies,
            ObjectProvider<SignInRateLimiter> limiterProvider,
            ObjectProvider<Clock> clockProvider) {
        this(
                pools,
                policyService,
                sessionService,
                totp,
                emailOtp,
                trustedProxies,
                limiterProvider == null ? null : limiterProvider.getIfAvailable(),
                clockProvider == null ? Clock.systemUTC() : clockProvider.getIfAvailable(Clock::systemUTC));
    }

    public StepUpAuthController(
            TenantPoolManager pools,
            ZeroTrustPolicyService policyService,
            ZeroTrustSessionService sessionService,
            TotpService totp,
            EmailOtpService emailOtp,
            TrustedProxyMatcher trustedProxies,
            SignInRateLimiter limiter,
            Clock clock) {
        this.pools = Objects.requireNonNull(pools, "pools");
        this.policyService = Objects.requireNonNull(policyService, "policyService");
        this.sessionService = Objects.requireNonNull(sessionService, "sessionService");
        this.totp = Objects.requireNonNull(totp, "totp");
        this.emailOtp = Objects.requireNonNull(emailOtp, "emailOtp");
        this.trustedProxies = Objects.requireNonNull(trustedProxies, "trustedProxies");
        this.limiter = limiter;
        this.clock = clock != null ? clock : Clock.systemUTC();
    }

    /** Immutable view model rendered by {@code security/step_up.jte}. */
    public record StepUpPage(
            String districtName,
            boolean privacyBlurred,
            String nextPath,
            String userDisplayName,
            String userEmail,
            String authMethodLabel,
            String deviceLabel,
            String ipPrefix,
            boolean hasTotp,
            boolean emailSent,
            int stepUpWindowMinutes,
            boolean stepUpFresh,
            String lastStepUpDisplay,
            String noticeMessage,
            String noticeTone,
            String errorMessage) {}

    /**
     * Validates a post-verification redirect target, accepting only same-origin relative paths
     * starting with a single {@code /} and free of control characters or self-redirects.
     */
    public static String sanitizeNextPath(String raw) {
        if (raw == null || raw.isBlank()) {
            return "/home";
        }
        String trimmed = raw.trim();
        if (trimmed.length() > MAX_NEXT_LENGTH
                || !trimmed.startsWith("/")
                || trimmed.startsWith("//")) {
            return "/home";
        }
        for (int i = 0; i < trimmed.length(); i++) {
            char c = trimmed.charAt(i);
            if (c == '\\' || c < 0x20 || c == 0x7f) {
                return "/home";
            }
        }
        if ("/security/step-up".equals(trimmed) || trimmed.startsWith("/security/step-up/")
                || trimmed.startsWith("/security/step-up?")) {
            return "/home";
        }
        return trimmed;
    }

    @GetMapping("/security/step-up")
    public String stepUpForm(
            @RequestParam(name = "next", required = false) String next,
            @RequestParam(name = "sent", required = false) String sent,
            @RequestParam(name = "error", required = false) String error,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        noStore(response);
        AuthUser current = requireSignedInUser(request);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);

        String safeNext = sanitizeNextPath(next);
        ZeroTrustPolicy policy = policyService.loadPolicy(ds);
        boolean hasTotp = totp.hasConfirmed(ds, current.userId());
        boolean emailSent = "1".equals(sent);

        HttpSession session = request.getSession(false);
        long stepUpMillis = session == null
                ? -1L
                : ZeroTrustSessionFilter.parseEpochMillis(session.getAttribute(STEP_UP_AT_ATTR));
        Instant lastStepUp = stepUpMillis > 0 ? Instant.ofEpochMilli(stepUpMillis) : null;
        Duration window = Duration.ofMinutes(Math.max(1, policy.stepUpWindowMinutes()));
        boolean stepUpFresh = lastStepUp != null && !clock.instant().isAfter(lastStepUp.plus(window));

        String clientIp = ClientAddress.of(request, trustedProxies);
        String deviceLabel = ZeroTrustPolicyService.parseDeviceLabel(request.getHeader("User-Agent"));
        String ipPrefix = ZeroTrustPolicyService.maskIpPrefix(clientIp);

        String noticeMessage = emailSent
                ? "We sent a six-digit verification code to your district email address. Enter it below to continue."
                : null;
        String errorMessage = mapError(error);

        StepUpPage page = new StepUpPage(
                tenant.displayName(),
                PrivacyBlurFilter.isBlurred(request),
                safeNext,
                current.displayName() != null && !current.displayName().isBlank()
                        ? current.displayName()
                        : current.email(),
                current.email() == null ? "" : current.email(),
                authMethodLabel(current.method()),
                deviceLabel,
                ipPrefix,
                hasTotp,
                emailSent,
                policy.stepUpWindowMinutes(),
                stepUpFresh,
                lastStepUp == null ? "Not yet verified in this session" : UTC_FMT.format(lastStepUp),
                noticeMessage,
                emailSent ? "ok" : "info",
                errorMessage);
        model.addAttribute("page", page);
        return "security/step_up";
    }

    @PostMapping("/security/step-up/totp")
    public String verifyTotp(
            @RequestParam(name = "code", defaultValue = "") String code,
            @RequestParam(name = "next", required = false) String next,
            HttpServletRequest request,
            HttpServletResponse response) {
        noStore(response);
        AuthUser current = requireSignedInUser(request);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        String safeNext = sanitizeNextPath(next);

        if (!withinVerifyLimit(tenant.slug(), current.userId())) {
            return redirectSeeOther(request, stepUpUrl(safeNext, false, "rate_limited"));
        }

        DataSource ds = pools.primaryFor(tenant);
        boolean ok = totp.verify(ds, tenant.slug(), current.userId(), code);
        if (!ok) {
            return redirectSeeOther(request, stepUpUrl(safeNext, false, "totp_invalid"));
        }

        markVerified(request, ds, current.userId());
        return redirectSeeOther(request, safeNext);
    }

    @PostMapping("/security/step-up/email-send")
    public String sendEmailCode(
            @RequestParam(name = "next", required = false) String next,
            HttpServletRequest request,
            HttpServletResponse response) {
        noStore(response);
        AuthUser current = requireSignedInUser(request);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        String safeNext = sanitizeNextPath(next);

        DataSource ds = pools.primaryFor(tenant);
        String clientIp = ClientAddress.of(request, trustedProxies);
        EmailOtpService.IssueOutcome outcome = emailOtp.issue(ds, tenant.slug(), current.email(), clientIp);
        return switch (outcome) {
            case SENT -> redirectSeeOther(request, stepUpUrl(safeNext, true, null));
            case RATE_LIMITED -> redirectSeeOther(request, stepUpUrl(safeNext, false, "rate_limited"));
            case INVALID -> redirectSeeOther(request, stepUpUrl(safeNext, false, "email_unavailable"));
        };
    }

    @PostMapping("/security/step-up/email-verify")
    public String verifyEmailCode(
            @RequestParam(name = "code", defaultValue = "") String code,
            @RequestParam(name = "next", required = false) String next,
            HttpServletRequest request,
            HttpServletResponse response) {
        noStore(response);
        AuthUser current = requireSignedInUser(request);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        String safeNext = sanitizeNextPath(next);

        if (!withinVerifyLimit(tenant.slug(), current.userId())) {
            return redirectSeeOther(request, stepUpUrl(safeNext, true, "rate_limited"));
        }

        DataSource ds = pools.primaryFor(tenant);
        Optional<DirectoryUser> verified = emailOtp.verify(ds, tenant.slug(), current.email(), code);
        if (verified.isEmpty() || verified.get().id() != current.userId()) {
            return redirectSeeOther(request, stepUpUrl(safeNext, true, "email_invalid"));
        }

        markVerified(request, ds, current.userId());
        return redirectSeeOther(request, safeNext);
    }

    private void markVerified(HttpServletRequest request, DataSource ds, long userId) {
        Instant now = clock.instant();
        HttpSession session = request.getSession(true);
        session.setAttribute(STEP_UP_AT_ATTR, Long.toString(now.toEpochMilli()));
        sessionService.markStepUpVerified(ds, session.getId(), userId, now);
    }

    private boolean withinVerifyLimit(String districtSlug, long userId) {
        if (limiter == null) {
            return true;
        }
        return limiter.tryAcquire("zero-trust-step-up", districtSlug + ":" + userId, STEP_UP_VERIFY_LIMIT);
    }

    private static AuthUser requireSignedInUser(HttpServletRequest request) {
        AuthUser real = AuthUserSecurityContextRepository.realUser(request).orElse(null);
        if (real != null && real.userId() > 0) {
            return real;
        }
        AuthUser current = TemplateSecurity.currentUser();
        if (current != null && current.userId() > 0) {
            return current;
        }
        throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Sign in to continue.");
    }

    private static String stepUpUrl(String safeNext, boolean sent, String errorCode) {
        StringBuilder sb = new StringBuilder("/security/step-up?next=");
        sb.append(URLEncoder.encode(safeNext, StandardCharsets.UTF_8));
        if (sent) {
            sb.append("&sent=1");
        }
        if (errorCode != null && !errorCode.isBlank()) {
            sb.append("&error=").append(URLEncoder.encode(errorCode, StandardCharsets.UTF_8));
        }
        return sb.toString();
    }

    private static String mapError(String code) {
        if (code == null || code.isBlank()) {
            return null;
        }
        return switch (code) {
            case "totp_invalid" -> "We could not match that six-digit authenticator code. Check the latest code and try again.";
            case "email_invalid" -> "We could not verify that six-digit email code. Check the digits or request a new code.";
            case "email_unavailable" -> "Unable to send a verification code to your account email address.";
            case "rate_limited" -> "Too many verification attempts. Wait a few minutes before trying again.";
            default -> null;
        };
    }

    private static String authMethodLabel(AuthMethod method) {
        if (method == null) {
            return "Active session";
        }
        return switch (method) {
            case PASSKEY -> "Passkey or security key";
            case OIDC -> "District single sign-on (OIDC)";
            case SAML -> "District single sign-on (SAML 2.0)";
            case EMAIL_OTP -> "Email verification code";
            case BREAK_GLASS -> "Emergency administrator password";
        };
    }

    private static void noStore(HttpServletResponse response) {
        response.setHeader(HttpHeaders.CACHE_CONTROL, "private, no-store");
        response.setHeader(HttpHeaders.VARY, "Cookie");
    }

    private static String redirectSeeOther(HttpServletRequest request, String path) {
        request.setAttribute(View.RESPONSE_STATUS_ATTRIBUTE, HttpStatus.SEE_OTHER);
        return "redirect:" + path;
    }
}
