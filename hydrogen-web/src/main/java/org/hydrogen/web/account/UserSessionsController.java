package org.hydrogen.web.account;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Objects;
import javax.sql.DataSource;
import org.hydrogen.core.tenant.TenantContext;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.domain.auth.AuthUser;
import org.hydrogen.domain.security.ZeroTrustModels.UserSessionView;
import org.hydrogen.domain.security.ZeroTrustModels.ZeroTrustPolicy;
import org.hydrogen.domain.security.ZeroTrustPolicyService;
import org.hydrogen.domain.security.ZeroTrustSessionService;
import org.hydrogen.web.audit.AccessLogInterceptor;
import org.hydrogen.web.audit.NonStudentEndpoint;
import org.hydrogen.web.dataworkspace.ConditionalOnDataWorkspaceRole;
import org.hydrogen.web.security.AuthUserSecurityContextRepository;
import org.hydrogen.web.security.TemplateSecurity;
import org.hydrogen.web.ui.PrivacyBlurFilter;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.View;

/**
 * Self-service active sessions &amp; devices controller ({@code V105}) for signed-in {@code ROLE_USER}
 * accounts. Lets every user inspect active and recently revoked browser sessions and immediately revoke
 * individual sessions or all other devices.
 */
@Controller
@ConditionalOnDataWorkspaceRole
@NonStudentEndpoint("Self-service active sessions and devices")
public class UserSessionsController {

    private static final DateTimeFormatter UTC_FMT =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm 'UTC'").withZone(ZoneOffset.UTC);

    private final TenantPoolManager pools;
    private final ZeroTrustSessionService sessionService;
    private final ZeroTrustPolicyService policyService;

    public UserSessionsController(
            TenantPoolManager pools,
            ZeroTrustSessionService sessionService,
            ZeroTrustPolicyService policyService) {
        this.pools = Objects.requireNonNull(pools, "pools");
        this.sessionService = Objects.requireNonNull(sessionService, "sessionService");
        this.policyService = Objects.requireNonNull(policyService, "policyService");
    }

    /** Immutable view model for a single row in {@code account/sessions.jte}. */
    public record SessionRow(
            long id,
            String deviceLabel,
            String ipPrefix,
            String authMethodLabel,
            String createdAtDisplay,
            String lastSeenAtDisplay,
            boolean stepUpVerified,
            String stepUpVerifiedDisplay,
            boolean active,
            boolean currentSession,
            String revokedAtDisplay,
            String revokedReasonDisplay) {}

    /** Immutable page model rendered by {@code account/sessions.jte}. */
    public record UserSessionsPage(
            String districtName,
            boolean privacyBlurred,
            String userDisplayName,
            String userEmail,
            int activeCount,
            int otherActiveCount,
            int revokedRecentCount,
            boolean stepUpEnabled,
            int stepUpWindowMinutes,
            String noticeText,
            String noticeTone,
            List<SessionRow> sessions) {}

    @GetMapping("/account/sessions")
    public String index(
            @RequestParam(name = "notice", required = false) String noticeCode,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        noStore(response);
        long userId = requireUserId(request);
        AuthUser currentUser = AuthUserSecurityContextRepository.realUser(request)
                .orElseGet(TemplateSecurity::currentUser);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);

        HttpSession session = request.getSession(false);
        String currentSessionId = session != null ? session.getId() : "";

        List<UserSessionView> rawSessions = sessionService.listMySessions(ds, userId, currentSessionId);
        ZeroTrustPolicy policy = policyService.loadPolicy(ds);

        List<SessionRow> rows = rawSessions.stream()
                .map(UserSessionsController::toRow)
                .toList();
        int activeCount = (int) rows.stream().filter(SessionRow::active).count();
        int otherActiveCount = (int) rows.stream().filter(r -> r.active() && !r.currentSession()).count();
        int revokedRecentCount = rows.size() - activeCount;

        NoticeMessage notice = mapNotice(noticeCode);
        String displayName = (currentUser != null && currentUser.displayName() != null && !currentUser.displayName().isBlank())
                ? currentUser.displayName()
                : (currentUser != null && currentUser.email() != null ? currentUser.email() : "Account holder");
        String email = currentUser != null && currentUser.email() != null ? currentUser.email() : "";

        UserSessionsPage page = new UserSessionsPage(
                tenant.displayName(),
                PrivacyBlurFilter.isBlurred(request),
                displayName,
                email,
                activeCount,
                otherActiveCount,
                revokedRecentCount,
                policy.stepUpEnabled(),
                policy.stepUpWindowMinutes(),
                notice.text(),
                notice.tone(),
                rows);
        model.addAttribute("page", page);
        return "account/sessions";
    }

    @PostMapping("/account/sessions/{id}/revoke")
    public String revokeSession(
            @PathVariable("id") long id,
            HttpServletRequest request,
            HttpServletResponse response) {
        noStore(response);
        long userId = requireUserId(request);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        sessionService.revokeOwnSession(pools.primaryFor(tenant), userId, id);
        return redirectSeeOther(request, "/account/sessions?notice=revoked");
    }

    @PostMapping("/account/sessions/revoke-others")
    public String revokeOtherSessions(
            HttpServletRequest request,
            HttpServletResponse response) {
        noStore(response);
        long userId = requireUserId(request);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        HttpSession session = request.getSession(false);
        String currentSessionId = session != null ? session.getId() : "";
        sessionService.revokeAllOtherOwnSessions(pools.primaryFor(tenant), userId, currentSessionId);
        return redirectSeeOther(request, "/account/sessions?notice=revoked_others");
    }

    private static SessionRow toRow(UserSessionView s) {
        String device = (s.deviceLabel() == null || s.deviceLabel().isBlank()) ? "Web browser" : s.deviceLabel();
        String ip = (s.ipPrefix() == null || s.ipPrefix().isBlank()) ? "Unknown network" : s.ipPrefix();
        String revokedReason = (s.revokedReason() == null || s.revokedReason().isBlank())
                ? "Signed out"
                : s.revokedReason();
        return new SessionRow(
                s.id(),
                device,
                ip,
                s.authMethodLabel(),
                formatInstant(s.createdAt(), "Unknown"),
                formatInstant(s.lastSeenAt(), "Unknown"),
                s.stepUpVerifiedAt() != null,
                formatInstant(s.stepUpVerifiedAt(), "Not verified"),
                s.isActive(),
                s.currentSession(),
                formatInstant(s.revokedAt(), "—"),
                revokedReason);
    }

    private record NoticeMessage(String text, String tone) {}

    private static NoticeMessage mapNotice(String code) {
        if (code == null || code.isBlank()) {
            return new NoticeMessage(null, "info");
        }
        return switch (code) {
            case "revoked" -> new NoticeMessage("Session signed out. That device will need to sign in again.", "ok");
            case "revoked_others" -> new NoticeMessage("All other active sessions have been signed out.", "ok");
            default -> new NoticeMessage(null, "info");
        };
    }

    private static String formatInstant(Instant instant, String fallback) {
        return instant == null ? fallback : UTC_FMT.format(instant);
    }

    private static long requireUserId(HttpServletRequest request) {
        AuthUser real = AuthUserSecurityContextRepository.realUser(request).orElse(null);
        if (real != null && real.userId() > 0) {
            return real.userId();
        }
        AuthUser current = TemplateSecurity.currentUser();
        if (current != null && current.userId() > 0) {
            return current.userId();
        }
        if (request.getAttribute(AccessLogInterceptor.USER_ID_ATTRIBUTE) instanceof Number id && id.longValue() > 0) {
            return id.longValue();
        }
        throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Sign in to continue.");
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
