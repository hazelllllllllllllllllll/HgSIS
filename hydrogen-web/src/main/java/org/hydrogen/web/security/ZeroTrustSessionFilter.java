package org.hydrogen.web.security;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import java.io.IOException;
import java.sql.SQLException;
import java.util.Locale;
import java.util.Optional;
import javax.sql.DataSource;
import org.hydrogen.core.tenant.TenantContext;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.domain.auth.AuthUser;
import org.hydrogen.domain.security.ZeroTrustAnomalyService;
import org.hydrogen.domain.security.ZeroTrustModels.SessionCheckResult;
import org.hydrogen.domain.security.ZeroTrustPolicyService;
import org.hydrogen.domain.security.ZeroTrustSessionService;
import org.hydrogen.web.dataworkspace.ConditionalOnDataWorkspaceRole;
import org.hydrogen.web.tenancy.TrustedProxyMatcher;
import org.hydrogen.web.ui.AssetManifest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpHeaders;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Enforces Zero-Trust session liveness, immediate revocation, account freezes, and mid-session
 * network + device drift detection ({@code V105}) on every authenticated {@code ROLE_USER} request.
 *
 * <p>Runs immediately after Spring Security ({@code -100}) and {@link AuthenticatedUserAttributeFilter}
 * so {@link SecurityContextHolder} already holds the {@link HydrogenAuthentication}, and right before
 * {@link ZeroTrustStepUpFilter} ({@code @Order(20)}).
 */
@Component
@ConditionalOnDataWorkspaceRole
@Order(10)
public class ZeroTrustSessionFilter extends OncePerRequestFilter {

    private static final Logger log = LoggerFactory.getLogger(ZeroTrustSessionFilter.class);

    private final TenantPoolManager pools;
    private final ZeroTrustSessionService sessionService;
    private final ZeroTrustAnomalyService anomalyService;
    private final TrustedProxyMatcher trustedProxies;

    @Autowired
    public ZeroTrustSessionFilter(
            ObjectProvider<TenantPoolManager> poolsProvider,
            ObjectProvider<ZeroTrustSessionService> sessionServiceProvider,
            ObjectProvider<ZeroTrustAnomalyService> anomalyServiceProvider,
            ObjectProvider<TrustedProxyMatcher> trustedProxiesProvider) {
        this(
                poolsProvider == null ? null : poolsProvider.getIfAvailable(),
                sessionServiceProvider == null ? null : sessionServiceProvider.getIfAvailable(),
                anomalyServiceProvider == null ? null : anomalyServiceProvider.getIfAvailable(),
                trustedProxiesProvider == null ? null : trustedProxiesProvider.getIfAvailable());
    }

    public ZeroTrustSessionFilter(
            TenantPoolManager pools,
            ZeroTrustSessionService sessionService,
            ZeroTrustAnomalyService anomalyService,
            TrustedProxyMatcher trustedProxies) {
        this.pools = pools;
        this.sessionService = sessionService;
        this.anomalyService = anomalyService;
        this.trustedProxies = trustedProxies;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String path = extractPath(request);
        if (path.isEmpty()) {
            return true;
        }
        return path.startsWith("/css/")
                || path.startsWith("/js/")
                || path.startsWith("/img/")
                || isFingerprintedStaticAsset(path)
                || path.startsWith("/branding/")
                || "/healthz".equals(path)
                || "/favicon.ico".equals(path)
                || "/error".equals(path)
                || matchesPrefix(path, "/sign-in")
                || matchesPrefix(path, "/sign-out")
                || matchesPrefix(path, "/api")
                || matchesPrefix(path, "/webhooks")
                || matchesPrefix(path, "/tv")
                || matchesPrefix(path, "/kiosk")
                || matchesPrefix(path, "/operator")
                || matchesPrefix(path, "/comms/respond");
    }

    @Override
    protected void doFilterInternal(
            HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        if (pools == null || sessionService == null) {
            chain.doFilter(request, response);
            return;
        }
        Authentication authentication =
                SecurityContextHolder.getContextHolderStrategy().getContext().getAuthentication();
        if (!(authentication instanceof HydrogenAuthentication hydrogen)) {
            chain.doFilter(request, response);
            return;
        }
        HttpSession session = request.getSession(false);
        Optional<TenantDescriptor> tenantOpt = TenantContext.current();
        if (session == null || tenantOpt.isEmpty()) {
            chain.doFilter(request, response);
            return;
        }

        // Always track the real signed-in account that owns this HTTP session even during admin impersonation.
        AuthUser authUser = hydrogen.impersonation().isPresent()
                ? AuthUserSecurityContextRepository.realUser(request).orElse(hydrogen.user())
                : hydrogen.user();
        if (authUser == null || authUser.userId() <= 0) {
            chain.doFilter(request, response);
            return;
        }

        DataSource ds = pools.primaryFor(tenantOpt.get());
        if (ds == null) {
            chain.doFilter(request, response);
            return;
        }

        String clientIp = trustedProxies != null
                ? ClientAddress.of(request, trustedProxies)
                : request.getRemoteAddr();
        String userAgent = request.getHeader("User-Agent");
        String authMethod = authUser.method() == null
                ? "session"
                : authUser.method().name().toLowerCase(Locale.ROOT);

        SessionCheckResult result;
        try {
            result = sessionService.registerOrCheckSession(
                    ds, session.getId(), authUser.userId(), clientIp, userAgent, authMethod);
        } catch (RuntimeException ex) {
            if (isMissingV105Schema(ex)) {
                log.debug("Zero-Trust session tables unavailable for tenant {}; passing through",
                        tenantOpt.get().slug());
                chain.doFilter(request, response);
                return;
            }
            throw ex;
        }

        if (!result.allowed()) {
            terminateSession(request, response, session, result.denyReason());
            return;
        }

        if (result.driftDetected() && anomalyService != null) {
            anomalyService.recordSessionDriftAlert(
                    ds,
                    authUser.userId(),
                    ZeroTrustPolicyService.maskIpPrefix(clientIp),
                    ZeroTrustPolicyService.parseDeviceLabel(userAgent));
        }

        if (result.stepUpVerifiedAt() != null) {
            long dbEpochMs = result.stepUpVerifiedAt().toEpochMilli();
            long existingEpochMs = parseEpochMillis(session.getAttribute(StepUpAuthController.STEP_UP_AT_ATTR));
            if (existingEpochMs < dbEpochMs) {
                session.setAttribute(StepUpAuthController.STEP_UP_AT_ATTR, Long.toString(dbEpochMs));
            }
        }

        chain.doFilter(request, response);
    }

    private static void terminateSession(
            HttpServletRequest request,
            HttpServletResponse response,
            HttpSession session,
            String denyReason) {
        try {
            session.invalidate();
        } catch (IllegalStateException ignored) {
            // Session already invalidated
        }
        SecurityContextHolder.clearContext();
        response.setHeader(HttpHeaders.CACHE_CONTROL, "private, no-store");
        response.setHeader(HttpHeaders.VARY, "Cookie");
        String notice = "account_frozen".equals(denyReason) ? "account_frozen" : "session_revoked";
        String contextPath = request.getContextPath() == null ? "" : request.getContextPath();
        response.setStatus(HttpServletResponse.SC_SEE_OTHER);
        response.setHeader(HttpHeaders.LOCATION, contextPath + "/sign-in?notice=" + notice);
    }

    static long parseEpochMillis(Object raw) {
        if (raw == null) {
            return -1L;
        }
        if (raw instanceof Number n) {
            return n.longValue();
        }
        if (raw instanceof String s && !s.isBlank()) {
            try {
                return Long.parseLong(s.trim());
            } catch (NumberFormatException ignored) {
                return -1L;
            }
        }
        return -1L;
    }

    private static boolean isFingerprintedStaticAsset(String path) {
        if (path == null || !path.startsWith(AssetManifest.ASSET_PREFIX)) {
            return false;
        }
        String stripped = AssetManifest.stripFingerprintPrefix(path);
        return !stripped.equals(path);
    }

    private static String extractPath(HttpServletRequest request) {
        String uri = request.getRequestURI();
        if (uri == null) {
            return "";
        }
        String cleaned = uri.replaceAll(";[^/]*", "");
        String contextPath = request.getContextPath();
        if (contextPath != null && !contextPath.isEmpty() && cleaned.startsWith(contextPath)) {
            cleaned = cleaned.substring(contextPath.length());
        }
        return cleaned;
    }

    private static boolean matchesPrefix(String path, String prefix) {
        return path.equals(prefix) || path.startsWith(prefix + "/");
    }

    private static boolean isMissingV105Schema(Throwable ex) {
        for (Throwable cur = ex; cur != null; cur = cur.getCause()) {
            if (cur instanceof SQLException sqlEx
                    && (sqlEx.getErrorCode() == 208 || sqlEx.getErrorCode() == 207)) {
                return true;
            }
        }
        return false;
    }
}
