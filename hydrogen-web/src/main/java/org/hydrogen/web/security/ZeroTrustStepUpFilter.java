package org.hydrogen.web.security;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import java.io.IOException;
import java.net.URI;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Locale;
import java.util.Optional;
import javax.sql.DataSource;
import org.hydrogen.core.tenant.TenantContext;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.domain.auth.AuthUser;
import org.hydrogen.domain.security.ZeroTrustModels.ZeroTrustPolicy;
import org.hydrogen.domain.security.ZeroTrustPolicyService;
import org.hydrogen.web.dataworkspace.ConditionalOnDataWorkspaceRole;
import org.hydrogen.web.ui.AssetManifest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpHeaders;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Enforces NIST SP 800-63B / sudo-mode step-up re-authentication ({@code V105}) before sensitive
 * district actions execute (bulk rostering exports, role &amp; SSO/SAML mutations, admin impersonation,
 * sealed McKinney-Vento records, and Zero-Trust policy updates).
 *
 * <p>Runs immediately after {@link ZeroTrustSessionFilter} ({@code @Order(10)}) at {@code @Order(20)}.
 */
@Component
@ConditionalOnDataWorkspaceRole
@Order(20)
public class ZeroTrustStepUpFilter extends OncePerRequestFilter {

    private static final Logger log = LoggerFactory.getLogger(ZeroTrustStepUpFilter.class);

    private final TenantPoolManager pools;
    private final ZeroTrustPolicyService policyService;
    private final Clock clock;

    @Autowired
    public ZeroTrustStepUpFilter(
            ObjectProvider<TenantPoolManager> poolsProvider,
            ObjectProvider<ZeroTrustPolicyService> policyServiceProvider,
            ObjectProvider<Clock> clockProvider) {
        this(
                poolsProvider == null ? null : poolsProvider.getIfAvailable(),
                policyServiceProvider == null ? null : policyServiceProvider.getIfAvailable(),
                clockProvider == null ? Clock.systemUTC() : clockProvider.getIfAvailable(Clock::systemUTC));
    }

    public ZeroTrustStepUpFilter(
            TenantPoolManager pools, ZeroTrustPolicyService policyService) {
        this(pools, policyService, Clock.systemUTC());
    }

    public ZeroTrustStepUpFilter(
            TenantPoolManager pools, ZeroTrustPolicyService policyService, Clock clock) {
        this.pools = pools;
        this.policyService = policyService;
        this.clock = clock != null ? clock : Clock.systemUTC();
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
                || matchesPrefix(path, "/security/step-up")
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
        if (pools == null || policyService == null) {
            chain.doFilter(request, response);
            return;
        }
        Authentication authentication =
                SecurityContextHolder.getContextHolderStrategy().getContext().getAuthentication();
        if (!(authentication instanceof HydrogenAuthentication hydrogen) || !hasRoleUser(authentication)) {
            chain.doFilter(request, response);
            return;
        }
        Optional<TenantDescriptor> tenantOpt = TenantContext.current();
        if (tenantOpt.isEmpty()) {
            chain.doFilter(request, response);
            return;
        }

        String method = request.getMethod() == null ? "" : request.getMethod().toUpperCase(Locale.ROOT);
        String rawPath = extractPath(request);
        String normalizedPath = normalizeForMatching(rawPath);

        if (!isPotentiallyProtected(method, normalizedPath)) {
            chain.doFilter(request, response);
            return;
        }

        DataSource ds = pools.primaryFor(tenantOpt.get());
        if (ds == null) {
            chain.doFilter(request, response);
            return;
        }

        ZeroTrustPolicy policy;
        try {
            policy = policyService.loadPolicy(ds);
        } catch (RuntimeException ex) {
            if (isMissingV105Schema(ex)) {
                log.debug("Zero-Trust policy table unavailable for tenant {}; passing through",
                        tenantOpt.get().slug());
                chain.doFilter(request, response);
                return;
            }
            throw ex;
        }

        if (!policy.stepUpEnabled() || !requiresStepUp(policy, method, normalizedPath)) {
            chain.doFilter(request, response);
            return;
        }

        Duration window = Duration.ofMinutes(Math.max(1, policy.stepUpWindowMinutes()));
        Instant now = clock.instant();
        HttpSession session = request.getSession(false);

        if (isWithinFreshnessWindow(session, hydrogen, request, now, window)) {
            chain.doFilter(request, response);
            return;
        }

        String nextPath = resolveSafeNextPath(request, method, rawPath);
        String encodedNext = URLEncoder.encode(nextPath, StandardCharsets.UTF_8);
        String contextPath = request.getContextPath() == null ? "" : request.getContextPath();

        response.setHeader(HttpHeaders.CACHE_CONTROL, "private, no-store");
        response.setHeader(HttpHeaders.VARY, "Cookie");
        response.setStatus(HttpServletResponse.SC_SEE_OTHER);
        response.setHeader(HttpHeaders.LOCATION, contextPath + "/security/step-up?next=" + encodedNext);
    }

    static boolean isPotentiallyProtected(String method, String lowerPath) {
        boolean isGet = "GET".equals(method);
        boolean isPost = "POST".equals(method);
        if (!isGet && !isPost) {
            return false;
        }
        if (matchesPrefix(lowerPath, "/integrations/rostering/export")) {
            return true;
        }
        if (matchesPrefix(lowerPath, "/sped/stability")) {
            return true;
        }
        if (isPost) {
            if (matchesPrefix(lowerPath, "/district/roles")
                    || matchesPrefix(lowerPath, "/district/security/sso")
                    || matchesPrefix(lowerPath, "/district/security/saml")
                    || matchesPrefix(lowerPath, "/district/security/zero-trust/policy")
                    || "/district/impersonate".equals(lowerPath)
                    || matchesPrefix(lowerPath, "/district/impersonate/start")) {
                return true;
            }
        }
        return false;
    }

    static boolean requiresStepUp(ZeroTrustPolicy policy, String method, String lowerPath) {
        boolean isGet = "GET".equals(method);
        boolean isPost = "POST".equals(method);
        if (!isGet && !isPost) {
            return false;
        }
        if (isPost && matchesPrefix(lowerPath, "/district/security/zero-trust/policy")) {
            return true;
        }
        if (policy.requireStepUpExports()
                && (isGet || isPost)
                && matchesPrefix(lowerPath, "/integrations/rostering/export")) {
            return true;
        }
        if (policy.requireStepUpRoles()
                && isPost
                && (matchesPrefix(lowerPath, "/district/roles")
                        || matchesPrefix(lowerPath, "/district/security/sso")
                        || matchesPrefix(lowerPath, "/district/security/saml"))) {
            return true;
        }
        if (policy.requireStepUpImpersonation()
                && isPost
                && ("/district/impersonate".equals(lowerPath)
                        || matchesPrefix(lowerPath, "/district/impersonate/start"))) {
            return true;
        }
        if (policy.requireStepUpSealed()
                && (isGet || isPost)
                && matchesPrefix(lowerPath, "/sped/stability")) {
            return true;
        }
        return false;
    }

    private static boolean isWithinFreshnessWindow(
            HttpSession session,
            HydrogenAuthentication hydrogen,
            HttpServletRequest request,
            Instant now,
            Duration window) {
        if (session != null) {
            long stepUpMillis = ZeroTrustSessionFilter.parseEpochMillis(
                    session.getAttribute(StepUpAuthController.STEP_UP_AT_ATTR));
            if (stepUpMillis > 0) {
                Instant verifiedAt = Instant.ofEpochMilli(stepUpMillis);
                if (!now.isAfter(verifiedAt.plus(window))) {
                    return true;
                }
            }
        }

        AuthUser realUser = hydrogen.impersonation().isPresent()
                ? AuthUserSecurityContextRepository.realUser(request).orElse(hydrogen.user())
                : hydrogen.user();
        Instant baseTime = realUser != null ? realUser.signedInAt() : null;
        if (baseTime == null && session != null && session.getCreationTime() > 0) {
            baseTime = Instant.ofEpochMilli(session.getCreationTime());
        }
        return baseTime != null && !now.isAfter(baseTime.plus(window));
    }

    private static String resolveSafeNextPath(
            HttpServletRequest request, String method, String rawPath) {
        if ("GET".equals(method)) {
            String query = request.getQueryString();
            String candidate = (query != null && !query.isBlank()) ? rawPath + "?" + query : rawPath;
            return StepUpAuthController.sanitizeNextPath(candidate);
        }
        String refererRelative = extractSafeSameOriginReferer(request);
        if (refererRelative != null) {
            return refererRelative;
        }
        return StepUpAuthController.sanitizeNextPath(rawPath);
    }

    private static String extractSafeSameOriginReferer(HttpServletRequest request) {
        String referer = request.getHeader(HttpHeaders.REFERER);
        if (referer == null || referer.isBlank()) {
            return null;
        }
        try {
            URI uri = URI.create(referer.trim());
            String host = uri.getHost();
            if (host != null && !host.equalsIgnoreCase(request.getServerName())) {
                return null;
            }
            String path = uri.getRawPath();
            if (path == null || path.isBlank()) {
                return null;
            }
            String contextPath = request.getContextPath();
            if (contextPath != null && !contextPath.isEmpty() && path.startsWith(contextPath)) {
                path = path.substring(contextPath.length());
            }
            String query = uri.getRawQuery();
            String candidate = (query != null && !query.isBlank()) ? path + "?" + query : path;
            String sanitized = StepUpAuthController.sanitizeNextPath(candidate);
            if ("/home".equals(sanitized) && !"/home".equals(candidate.trim())) {
                return null;
            }
            return sanitized;
        } catch (IllegalArgumentException ignored) {
            return null;
        }
    }

    private static boolean hasRoleUser(Authentication auth) {
        for (GrantedAuthority authority : auth.getAuthorities()) {
            if ("ROLE_USER".equals(authority.getAuthority())) {
                return true;
            }
        }
        return false;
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

    private static String normalizeForMatching(String rawPath) {
        String path = rawPath == null ? "" : rawPath;
        if (path.contains("%")) {
            try {
                path = URLDecoder.decode(path, StandardCharsets.UTF_8);
            } catch (IllegalArgumentException ignored) {
                // Keep raw path when percent-encoding is malformed
            }
        }
        while (path.length() > 1 && path.endsWith("/")) {
            path = path.substring(0, path.length() - 1);
        }
        return path.toLowerCase(Locale.ROOT);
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
