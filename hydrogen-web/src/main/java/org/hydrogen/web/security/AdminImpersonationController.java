package org.hydrogen.web.security;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import javax.sql.DataSource;
import org.hydrogen.core.role.ConditionalOnHydrogenRole;
import org.hydrogen.core.role.HydrogenRole;
import org.hydrogen.core.tenant.TenantContext;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.domain.auth.AuthUser;
import org.hydrogen.domain.auth.ImpersonationDeniedException;
import org.hydrogen.domain.auth.ImpersonationService;
import org.hydrogen.domain.auth.ImpersonationState;
import org.hydrogen.web.audit.AuditsStudentAccess;
import org.hydrogen.web.audit.NonStudentEndpoint;
import org.hydrogen.web.tenancy.TrustedProxyMatcher;
import org.hydrogen.web.ui.PrivacyBlurFilter;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.View;

/**
 * Admin Impersonation ("View As") controller.
 *
 * <ul>
 *   <li>{@code GET /district/impersonate}: user picker and recent impersonation audit log (requires
 *       {@code district.impersonate_users} on the real administrator).</li>
 *   <li>{@code POST /district/impersonate/start}: starts a 60-minute impersonation session with a mandatory
 *       audit reason, audited under {@code @AuditsStudentAccess(action = "admin_impersonation_start")}.</li>
 *   <li>{@code POST /district/impersonate/stop}: ends the active impersonation session directly from the HTTP
 *       session attribute, so it always works regardless of the impersonated target's restricted permissions.</li>
 * </ul>
 */
@Controller
@ConditionalOnHydrogenRole(HydrogenRole.WEB)
public class AdminImpersonationController {

    private static final DateTimeFormatter UTC_FORMATTER =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm 'UTC'").withZone(ZoneOffset.UTC);

    /** Formatted audit row for {@code security/impersonate.jte}. */
    public record AuditRowView(
            long id,
            String startedAtText,
            String actorName,
            String actorEmail,
            String targetName,
            String targetEmail,
            String reason,
            String statusLabel,
            String statusTone,
            String endedAtText,
            String ipAddress) {}

    /** Page model rendered by {@code security/impersonate.jte}. */
    public record ImpersonationPage(
            String districtName,
            boolean privacyBlurred,
            String query,
            String reasonInput,
            Long selectedTargetUserId,
            String notice,
            String error,
            ImpersonationState activeImpersonation,
            String activeExpiresAtText,
            List<ImpersonationService.ImpersonatableUser> eligibleUsers,
            List<AuditRowView> recentSessions) {

        public ImpersonationPage {
            eligibleUsers = List.copyOf(Objects.requireNonNull(eligibleUsers, "eligibleUsers"));
            recentSessions = List.copyOf(Objects.requireNonNull(recentSessions, "recentSessions"));
        }
    }

    private final TenantPoolManager pools;
    private final ImpersonationService impersonationService;
    private final TrustedProxyMatcher trustedProxies;

    @Autowired
    public AdminImpersonationController(
            TenantPoolManager pools,
            ImpersonationService impersonationService,
            ObjectProvider<TrustedProxyMatcher> trustedProxiesProvider) {
        this.pools = Objects.requireNonNull(pools, "pools");
        this.impersonationService = Objects.requireNonNull(impersonationService, "impersonationService");
        this.trustedProxies = trustedProxiesProvider != null
                ? trustedProxiesProvider.getIfAvailable(() -> new TrustedProxyMatcher(List.of()))
                : new TrustedProxyMatcher(List.of());
    }

    public AdminImpersonationController(
            TenantPoolManager pools,
            ImpersonationService impersonationService,
            TrustedProxyMatcher trustedProxies) {
        this.pools = Objects.requireNonNull(pools, "pools");
        this.impersonationService = Objects.requireNonNull(impersonationService, "impersonationService");
        this.trustedProxies = Objects.requireNonNull(trustedProxies, "trustedProxies");
    }

    @GetMapping("/district/impersonate")
    @NonStudentEndpoint("Admin impersonation user picker and audit view")
    public String index(
            @RequestParam(name = "q", defaultValue = "") String query,
            @RequestParam(name = "notice", required = false) String noticeCode,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        noStore(response);
        AdminContext ctx = requireRealAdmin(request);
        String cleanQuery = query == null ? "" : query.trim();
        return renderPage(ctx, request, model, cleanQuery, "", null, mapNotice(noticeCode), null);
    }

    @PostMapping("/district/impersonate/start")
    @AuditsStudentAccess(action = "admin_impersonation_start")
    public String start(
            @RequestParam(name = "targetUserId", required = false) String rawTargetUserId,
            @RequestParam(name = "reason", defaultValue = "") String reason,
            @RequestParam(name = "q", defaultValue = "") String query,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        noStore(response);
        AdminContext ctx = requireRealAdmin(request);

        if (AuthUserSecurityContextRepository.peekImpersonation(request).isPresent()) {
            throw new ResponseStatusException(
                    HttpStatus.FORBIDDEN, "Stop the current impersonation session before starting another.");
        }

        Long targetUserId = parsePositiveLong(rawTargetUserId);
        if (targetUserId == null) {
            response.setStatus(HttpStatus.BAD_REQUEST.value());
            return renderPage(
                    ctx,
                    request,
                    model,
                    query == null ? "" : query.trim(),
                    reason == null ? "" : reason,
                    null,
                    null,
                    "Select an eligible user to view as.");
        }

        try {
            String clientIp = ClientAddress.of(request, trustedProxies);
            ImpersonationState state = impersonationService.startImpersonation(
                    ctx.ds(), ctx.realUser(), targetUserId, reason, clientIp);
            HttpSession session = request.getSession(true);
            AuthUserSecurityContextRepository.startImpersonation(session, state);

            SecurityContext securityContext = SecurityContextHolder.getContextHolderStrategy().createEmptyContext();
            securityContext.setAuthentication(new HydrogenAuthentication(state.effectiveUser(), state));
            SecurityContextHolder.getContextHolderStrategy().setContext(securityContext);

            String destination = impersonationService.isPortalTarget(ctx.ds(), targetUserId) ? "/portal" : "/";
            return redirectSeeOther(request, destination);
        } catch (ImpersonationDeniedException denied) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, denied.getMessage());
        } catch (IllegalArgumentException invalid) {
            response.setStatus(HttpStatus.BAD_REQUEST.value());
            return renderPage(
                    ctx,
                    request,
                    model,
                    query == null ? "" : query.trim(),
                    reason == null ? "" : reason,
                    targetUserId,
                    null,
                    invalid.getMessage());
        }
    }

    @PostMapping("/district/impersonate/stop")
    @NonStudentEndpoint("End active admin impersonation session")
    public String stop(HttpServletRequest request, HttpServletResponse response) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        HttpSession session = request.getSession(false);

        Optional<ImpersonationState> previous = AuthUserSecurityContextRepository.clearImpersonation(session);
        if (previous.isPresent() && previous.get().districtSlug().equals(tenant.slug())) {
            ImpersonationState state = previous.get();
            impersonationService.endImpersonation(ds, state.sessionRowId(), "stopped", state.realUserId());
            AuthUserSecurityContextRepository.realUser(request).ifPresent(realAdmin -> {
                SecurityContext restored = SecurityContextHolder.getContextHolderStrategy().createEmptyContext();
                restored.setAuthentication(new HydrogenAuthentication(realAdmin));
                SecurityContextHolder.getContextHolderStrategy().setContext(restored);
            });
            return redirectSeeOther(request, "/district/impersonate?notice=stopped");
        }

        Optional<AuthUser> real = AuthUserSecurityContextRepository.realUser(request);
        if (real.isPresent() && impersonationService.canImpersonate(ds, real.get().userId())) {
            return redirectSeeOther(request, "/district/impersonate");
        }
        return redirectSeeOther(request, "/");
    }

    // ---- helpers ---------------------------------------------------------------------------------------

    private record AdminContext(AuthUser realUser, TenantDescriptor tenant, DataSource ds) {}

    private AdminContext requireRealAdmin(HttpServletRequest request) {
        AuthUser realUser = AuthUserSecurityContextRepository.realUser(request)
                .orElseGet(TemplateSecurity::currentUser);
        if (realUser == null) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);
        }
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        if (!impersonationService.canImpersonate(ds, realUser.userId())) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Impersonation permission required.");
        }
        return new AdminContext(realUser, tenant, ds);
    }

    private String renderPage(
            AdminContext ctx,
            HttpServletRequest request,
            Model model,
            String query,
            String reasonInput,
            Long selectedTargetUserId,
            String notice,
            String error) {
        ImpersonationState active = AuthUserSecurityContextRepository.peekImpersonation(request).orElse(null);
        List<ImpersonationService.ImpersonatableUser> eligible = impersonationService.searchImpersonatableUsers(
                ctx.ds(), ctx.realUser().userId(), query, 50);
        Instant now = impersonationService.clock().instant();
        List<AuditRowView> recent = impersonationService.listRecentSessions(ctx.ds(), 30).stream()
                .map(row -> toAuditRowView(row, now))
                .toList();
        String activeExpires = active == null ? "" : formatUtc(active.expiresAt());

        ImpersonationPage page = new ImpersonationPage(
                ctx.tenant().displayName(),
                PrivacyBlurFilter.isBlurred(request),
                query,
                reasonInput,
                selectedTargetUserId,
                notice,
                error,
                active,
                activeExpires,
                eligible,
                recent);
        model.addAttribute("page", page);
        return "security/impersonate";
    }

    private static AuditRowView toAuditRowView(ImpersonationService.ImpersonationAuditRow row, Instant now) {
        String statusLabel = row.statusLabel(now);
        String tone = switch (statusLabel) {
            case "Active" -> "warn";
            case "Stopped" -> "ok";
            default -> "muted";
        };
        String endedAt = row.endedAt() != null
                ? formatUtc(row.endedAt())
                : (row.expiresAt() != null && now.isAfter(row.expiresAt())
                        ? formatUtc(row.expiresAt())
                        : "In progress");
        String ip = row.ipAddress() == null || row.ipAddress().isBlank() ? "Not recorded" : row.ipAddress();
        return new AuditRowView(
                row.id(),
                formatUtc(row.startedAt()),
                row.actorName(),
                row.actorEmail(),
                row.targetName(),
                row.targetEmail(),
                row.reason(),
                statusLabel,
                tone,
                endedAt,
                ip);
    }

    private static String formatUtc(Instant instant) {
        return instant == null ? "Not recorded" : UTC_FORMATTER.format(instant);
    }

    private static String mapNotice(String code) {
        if ("stopped".equals(code)) {
            return "Impersonation ended. You are signed in as yourself again.";
        }
        return null;
    }

    private static Long parsePositiveLong(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            long value = Long.parseLong(raw.trim());
            return value > 0 ? value : null;
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    private static void noStore(HttpServletResponse response) {
        response.setHeader("Cache-Control", "private, no-store");
        response.setHeader("Vary", "Cookie");
    }

    private static String redirectSeeOther(HttpServletRequest request, String path) {
        request.setAttribute(View.RESPONSE_STATUS_ATTRIBUTE, HttpStatus.SEE_OTHER);
        return "redirect:" + path;
    }
}
