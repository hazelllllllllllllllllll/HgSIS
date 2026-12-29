package org.hydrogen.web.security;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import javax.sql.DataSource;
import org.hydrogen.core.tenant.TenantContext;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.domain.security.ZeroTrustAnomalyService;
import org.hydrogen.domain.security.ZeroTrustModels.AnomalyScanResult;
import org.hydrogen.domain.security.ZeroTrustModels.FrozenAccountView;
import org.hydrogen.domain.security.ZeroTrustModels.KillSwitchResult;
import org.hydrogen.domain.security.ZeroTrustModels.SaveZeroTrustPolicyCommand;
import org.hydrogen.domain.security.ZeroTrustModels.SecurityAnomalyView;
import org.hydrogen.domain.security.ZeroTrustModels.UserSessionView;
import org.hydrogen.domain.security.ZeroTrustModels.ZeroTrustPolicy;
import org.hydrogen.domain.security.ZeroTrustPolicyService;
import org.hydrogen.domain.security.ZeroTrustSessionService;
import org.hydrogen.web.audit.AccessLogInterceptor;
import org.hydrogen.web.audit.NonStudentEndpoint;
import org.hydrogen.web.dataworkspace.ConditionalOnDataWorkspaceRole;
import org.hydrogen.web.ui.PrivacyBlurFilter;
import org.springframework.core.env.Environment;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.View;
import org.springframework.web.servlet.view.RedirectView;

/**
 * District Zero-Trust Security Command Center ({@code /district/security/zero-trust}).
 *
 * <p>Surfaces real-time FERPA anomaly alerts, active district staff sessions with a 1-click
 * Compromise Kill-Switch (revoking web sessions + mobile OAuth tokens + freezing compromised accounts),
 * Step-Up re-authentication policy controls, and cloud/infrastructure Zero-Trust posture indicators.
 */
@Controller
@RequestMapping("/district/security/zero-trust")
@ConditionalOnDataWorkspaceRole
@NonStudentEndpoint("District Zero-Trust security command center")
public class ZeroTrustAdminController {

    private static final DateTimeFormatter TS_FMT =
            DateTimeFormatter.ofPattern("MMM d, yyyy h:mm a z", Locale.US);
    private static final ZoneId DEFAULT_ZONE = ZoneId.of("America/Detroit");

    private final TenantPoolManager pools;
    private final ZeroTrustPolicyService policyService;
    private final ZeroTrustSessionService sessionService;
    private final ZeroTrustAnomalyService anomalyService;
    private final Environment environment;

    public ZeroTrustAdminController(
            TenantPoolManager pools,
            ZeroTrustPolicyService policyService,
            ZeroTrustSessionService sessionService,
            ZeroTrustAnomalyService anomalyService,
            Environment environment) {
        this.pools = Objects.requireNonNull(pools, "pools");
        this.policyService = Objects.requireNonNull(policyService, "policyService");
        this.sessionService = Objects.requireNonNull(sessionService, "sessionService");
        this.anomalyService = Objects.requireNonNull(anomalyService, "anomalyService");
        this.environment = environment;
    }

    /** Infrastructure &amp; deployment Zero-Trust posture summary rendered on the command center. */
    public record InfrastructurePosture(
            boolean sessionCookieSecure,
            boolean commsKekConfigured,
            boolean operatorIdpProxyConfigured,
            int egressDomainCount) {}

    @GetMapping
    public String dashboard(
            @RequestParam(name = "showResolved", defaultValue = "false") boolean showResolved,
            @RequestParam(name = "notice", required = false) String noticeCode,
            @RequestParam(name = "error", required = false) String errorCode,
            @RequestParam(name = "raised", required = false) Integer raised,
            @RequestParam(name = "frozen", required = false) Integer frozen,
            @RequestParam(name = "sessions", required = false) Integer sessionsCount,
            @RequestParam(name = "tokens", required = false) Integer tokensCount,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        noStore(response);
        TenantDescriptor tenant = requireTenant();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);
        requireView(ds, actor);

        HttpSession httpSession = request.getSession(false);
        String currentSessionId = httpSession == null ? "" : httpSession.getId();

        ZeroTrustPolicy policy = policyService.loadPolicy(ds);
        List<SecurityAnomalyView> alerts = anomalyService.listAlerts(ds, actor, showResolved);
        int openAlertCount = anomalyService.countOpenAlerts(ds);
        List<UserSessionView> activeSessions = sessionService.listDistrictActiveSessions(ds, actor, currentSessionId, 80);
        List<FrozenAccountView> frozenAccounts = sessionService.listFrozenAccounts(ds, actor);
        boolean canManage = policyService.canManageZeroTrust(ds, actor);

        InfrastructurePosture posture = new InfrastructurePosture(
                environment == null || environment.getProperty("hydrogen.auth.session.secure-cookie", Boolean.class, true),
                environment != null && hasNonBlank(environment, "hydrogen.comms.provider-secrets.kek"),
                environment != null
                        && hasNonBlank(environment, "hydrogen.operator.trusted-idp-header")
                        && hasNonBlank(environment, "hydrogen.operator.trusted-idp-emails"),
                policy.egressAllowlist().size());

        model.addAttribute("districtName", tenant.displayName());
        model.addAttribute("privacyBlurred", PrivacyBlurFilter.isBlurred(request));
        model.addAttribute("policy", policy);
        model.addAttribute("egressAllowlistText", String.join("\n", policy.egressAllowlist()));
        model.addAttribute("alerts", alerts);
        model.addAttribute("openAlertCount", openAlertCount);
        model.addAttribute("activeSessions", activeSessions);
        model.addAttribute("frozenAccounts", frozenAccounts);
        model.addAttribute("showResolved", showResolved);
        model.addAttribute("canManage", canManage);
        model.addAttribute("posture", posture);
        model.addAttribute("notice", resolveNotice(noticeCode, raised, frozen, sessionsCount, tokensCount));
        model.addAttribute("error", resolveError(errorCode));
        return "security/zero_trust";
    }

    @PostMapping("/policy")
    public View savePolicy(
            @RequestParam(name = "stepUpEnabled", defaultValue = "false") boolean stepUpEnabled,
            @RequestParam(name = "stepUpWindowMinutes", defaultValue = "10") int stepUpWindowMinutes,
            @RequestParam(name = "requireStepUpExports", defaultValue = "false") boolean requireStepUpExports,
            @RequestParam(name = "requireStepUpRoles", defaultValue = "false") boolean requireStepUpRoles,
            @RequestParam(name = "requireStepUpImpersonation", defaultValue = "false") boolean requireStepUpImpersonation,
            @RequestParam(name = "requireStepUpSealed", defaultValue = "false") boolean requireStepUpSealed,
            @RequestParam(name = "autoFreezeCriticalAnomaly", defaultValue = "false") boolean autoFreezeCriticalAnomaly,
            @RequestParam(name = "studentSweepThreshold", defaultValue = "50") int studentSweepThreshold,
            @RequestParam(name = "operatingStartHour", defaultValue = "6") int operatingStartHour,
            @RequestParam(name = "operatingEndHour", defaultValue = "20") int operatingEndHour,
            @RequestParam(name = "egressAllowlistText", defaultValue = "") String egressAllowlistText,
            HttpServletRequest request,
            HttpServletResponse response) {
        noStore(response);
        DataSource ds = pools.primaryFor(requireTenant());
        long actor = requireActor(request);
        requireManage(ds, actor);

        List<String> rawDomains = egressAllowlistText.isBlank()
                ? List.of()
                : Arrays.asList(egressAllowlistText.split("[\\r\\n,]+"));
        try {
            policyService.savePolicy(ds, actor, new SaveZeroTrustPolicyCommand(
                    stepUpEnabled,
                    stepUpWindowMinutes,
                    requireStepUpExports,
                    requireStepUpRoles,
                    requireStepUpImpersonation,
                    requireStepUpSealed,
                    autoFreezeCriticalAnomaly,
                    studentSweepThreshold,
                    operatingStartHour,
                    operatingEndHour,
                    rawDomains));
            return seeOther("/district/security/zero-trust?notice=policy_saved");
        } catch (IllegalArgumentException invalid) {
            return seeOther("/district/security/zero-trust?error=invalid_egress");
        }
    }

    @PostMapping("/scan")
    public View runScan(HttpServletRequest request, HttpServletResponse response) {
        noStore(response);
        DataSource ds = pools.primaryFor(requireTenant());
        long actor = requireActor(request);
        requireManage(ds, actor);

        AnomalyScanResult result = anomalyService.runAnomalyScan(ds, actor, DEFAULT_ZONE);
        return seeOther("/district/security/zero-trust?notice=scan_done&raised="
                + result.newAlertsRaised() + "&frozen=" + result.accountsAutoFrozen());
    }

    @PostMapping("/alerts/{alertId:\\d+}/resolve")
    public View resolveAlert(
            @PathVariable("alertId") long alertId,
            @RequestParam(name = "status", defaultValue = "acknowledged") String status,
            @RequestParam(name = "note", required = false) String note,
            HttpServletRequest request,
            HttpServletResponse response) {
        noStore(response);
        DataSource ds = pools.primaryFor(requireTenant());
        long actor = requireActor(request);
        requireManage(ds, actor);

        try {
            anomalyService.resolveAlert(ds, actor, alertId, status, note);
            return seeOther("/district/security/zero-trust?notice=alert_resolved");
        } catch (IllegalArgumentException invalid) {
            return seeOther("/district/security/zero-trust?error=invalid_status");
        }
    }

    @PostMapping("/alerts/{alertId:\\d+}/freeze")
    public View freezeFromAlert(
            @PathVariable("alertId") long alertId,
            @RequestParam(name = "note", required = false) String note,
            HttpServletRequest request,
            HttpServletResponse response) {
        noStore(response);
        DataSource ds = pools.primaryFor(requireTenant());
        long actor = requireActor(request);
        requireManage(ds, actor);

        anomalyService.freezeUserFromAlert(ds, actor, alertId, note);
        return seeOther("/district/security/zero-trust?notice=account_frozen");
    }

    @PostMapping("/users/{userId:\\d+}/kill-switch")
    public View killSwitch(
            @PathVariable("userId") long targetUserId,
            @RequestParam(name = "freezeAccount", defaultValue = "true") boolean freezeAccount,
            @RequestParam(name = "reason", required = false) String reason,
            HttpServletRequest request,
            HttpServletResponse response) {
        noStore(response);
        DataSource ds = pools.primaryFor(requireTenant());
        long actor = requireActor(request);
        requireManage(ds, actor);

        if (targetUserId == actor && freezeAccount) {
            return seeOther("/district/security/zero-trust?error=cannot_freeze_self");
        }
        KillSwitchResult result = sessionService.executeKillSwitch(ds, actor, targetUserId, freezeAccount, reason);
        return seeOther("/district/security/zero-trust?notice=kill_switch&sessions="
                + result.webSessionsRevoked() + "&tokens=" + result.oauthTokensRevoked());
    }

    @PostMapping("/users/{userId:\\d+}/unfreeze")
    public View unfreezeUser(
            @PathVariable("userId") long targetUserId,
            HttpServletRequest request,
            HttpServletResponse response) {
        noStore(response);
        DataSource ds = pools.primaryFor(requireTenant());
        long actor = requireActor(request);
        requireManage(ds, actor);

        sessionService.unfreezeAccount(ds, actor, targetUserId);
        return seeOther("/district/security/zero-trust?notice=account_unfrozen");
    }

    @PostMapping("/sessions/{sessionId:\\d+}/revoke")
    public View revokeSession(
            @PathVariable("sessionId") long sessionId,
            @RequestParam(name = "reason", required = false) String reason,
            HttpServletRequest request,
            HttpServletResponse response) {
        noStore(response);
        DataSource ds = pools.primaryFor(requireTenant());
        long actor = requireActor(request);
        requireManage(ds, actor);

        sessionService.adminRevokeSession(ds, actor, sessionId, reason);
        return seeOther("/district/security/zero-trust?notice=session_revoked");
    }

    // ---- Formatting & Helpers --------------------------------------------------------------------------

    public static String formatTimestamp(Instant instant) {
        if (instant == null) {
            return "—";
        }
        return TS_FMT.format(instant.atZone(DEFAULT_ZONE));
    }

    private void requireView(DataSource ds, long actor) {
        try {
            policyService.requireZeroTrustView(ds, actor);
        } catch (SecurityException ex) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Not authorized to view Zero-Trust security.");
        }
    }

    private void requireManage(DataSource ds, long actor) {
        try {
            policyService.requireZeroTrustManage(ds, actor);
        } catch (SecurityException ex) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Not authorized to manage Zero-Trust security.");
        }
    }

    private static TenantDescriptor requireTenant() {
        return TenantContext.current()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "No active district."));
    }

    private static long requireActor(HttpServletRequest request) {
        Object attr = request.getAttribute(AccessLogInterceptor.USER_ID_ATTRIBUTE);
        if (attr instanceof Long userId && userId > 0) {
            return userId;
        }
        throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Sign in required.");
    }

    private static void noStore(HttpServletResponse response) {
        response.setHeader(HttpHeaders.CACHE_CONTROL, "private, no-store");
    }

    private static boolean hasNonBlank(Environment env, String prop) {
        String val = env.getProperty(prop, "");
        return val != null && !val.isBlank();
    }

    private static String resolveNotice(
            String code, Integer raised, Integer frozen, Integer sessions, Integer tokens) {
        if (code == null || code.isBlank()) {
            return null;
        }
        return switch (code.trim()) {
            case "policy_saved" -> "Zero-Trust security policy saved and enforced immediately.";
            case "scan_done" -> {
                int r = raised == null ? 0 : raised;
                int f = frozen == null ? 0 : frozen;
                yield r == 0
                        ? "Anomaly scan complete — no new suspicious activity detected."
                        : "Anomaly scan raised " + r + " new alert" + (r == 1 ? "" : "s")
                                + (f > 0 ? " and auto-froze " + f + " account" + (f == 1 ? "" : "s") + "." : ".");
            }
            case "alert_resolved" -> "Anomaly alert updated.";
            case "account_frozen" -> "Account frozen and all active web sessions and mobile OAuth tokens revoked.";
            case "account_unfrozen" -> "Account unfrozen. The user may sign in again with fresh authentication.";
            case "session_revoked" -> "Session revoked immediately.";
            case "kill_switch" -> {
                int s = sessions == null ? 0 : sessions;
                int t = tokens == null ? 0 : tokens;
                yield "Compromise kill-switch executed: revoked " + s + " web session" + (s == 1 ? "" : "s")
                        + " and " + t + " mobile OAuth token" + (t == 1 ? "" : "s") + ".";
            }
            default -> null;
        };
    }

    private static String resolveError(String code) {
        if (code == null || code.isBlank()) {
            return null;
        }
        return switch (code.trim()) {
            case "invalid_egress" -> "One or more egress allowlist domains aren't valid hostnames (for example api.twilio.com).";
            case "invalid_status" -> "Choose a valid alert resolution action.";
            case "cannot_freeze_self" -> "You can't freeze your own active administrator account.";
            default -> null;
        };
    }

    private static View seeOther(String target) {
        RedirectView view = new RedirectView(target, false);
        view.setStatusCode(HttpStatus.SEE_OTHER);
        return view;
    }
}
