package org.hydrogen.web.ui.shell;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.hydrogen.domain.district.ModuleCatalog;
import org.hydrogen.web.dataworkspace.ConditionalOnDataWorkspaceRole;
import org.hydrogen.web.ui.AssetManifest;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Fail-closed zero-leakage HTTP route enforcement filter for modular vendor licensing ({@code V103}).
 *
 * <p>Runs immediately after {@link UiShellFilter} ({@code HIGHEST_PRECEDENCE + 25}) so the active district's
 * cached {@link org.hydrogen.domain.district.ModuleEntitlementService.ModuleSnapshot} is already bound on the
 * request. Any request targeting a module that is not both vendor-licensed and district-enabled receives an
 * immediate {@code 404 Not Found} before controller invocation.
 */
@Component
@ConditionalOnDataWorkspaceRole
@Order(Ordered.HIGHEST_PRECEDENCE + 26)
public class ModuleEntitlementFilter extends OncePerRequestFilter {

    private static final Pattern STUDENT_SUBPATH =
            Pattern.compile("^/students/\\d+/([^/?#]+)(?:/([^/?#]+))?(?:/.*)?$");

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String path = extractPath(request);
        return path.isEmpty()
                || path.startsWith("/css/")
                || path.startsWith("/js/")
                || path.startsWith("/img/")
                || path.startsWith("/branding/")
                || isFingerprintedStaticAsset(path)
                || "/healthz".equals(path)
                || "/favicon.ico".equals(path);
    }

    private static boolean isFingerprintedStaticAsset(String path) {
        if (path == null || !path.startsWith(AssetManifest.ASSET_PREFIX)) {
            return false;
        }
        String stripped = AssetManifest.stripFingerprintPrefix(path);
        return !stripped.equals(path)
                && (stripped.startsWith("/css/")
                        || stripped.startsWith("/js/")
                        || stripped.startsWith("/img/")
                        || stripped.startsWith("/fonts/"));
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String rawPath = extractPath(request);
        if (hasSuspiciousPathSyntax(rawPath)) {
            response.sendError(HttpServletResponse.SC_NOT_FOUND);
            return;
        }
        String decodedPath = decodePathSafe(rawPath);
        if (decodedPath == null || hasSuspiciousPathSyntax(decodedPath)) {
            response.sendError(HttpServletResponse.SC_NOT_FOUND);
            return;
        }
        String lower = normalizePath(decodedPath);

        // Crossover Mode Host SIS roster sync: allow /district/mtss-sync and /mtss/sync whenever
        // any student-facing module (or mtss / integrations) is active.
        if ((matchesPrefix(lower, "/mtss/sync") || matchesPrefix(lower, "/district/mtss-sync"))
                && !UiShellContext.isCoreSisActive(request)) {
            if (isCrossoverSyncAllowed(request)) {
                chain.doFilter(request, response);
                return;
            }
            response.sendError(HttpServletResponse.SC_NOT_FOUND);
            return;
        }

        // Student 360 Assessments tab is accessible whenever Core SIS or MTSS is active.
        if (isStudentAssessmentsPath(lower)) {
            if (!UiShellContext.isModuleActive(request, ModuleCatalog.CORE_SIS)
                    && !UiShellContext.isModuleActive(request, ModuleCatalog.MTSS)) {
                response.sendError(HttpServletResponse.SC_NOT_FOUND);
                return;
            }
            chain.doFilter(request, response);
            return;
        }

        String requiredModule = requiredModuleForRequestPath(decodedPath);
        if (requiredModule != null && !UiShellContext.isModuleActive(request, requiredModule)) {
            response.sendError(HttpServletResponse.SC_NOT_FOUND);
            return;
        }

        chain.doFilter(request, response);
    }

    private static boolean hasSuspiciousPathSyntax(String path) {
        return path != null
                && (path.contains("..") || path.contains(";") || path.contains("//") || path.contains("\\"));
    }

    private static String decodePathSafe(String rawPath) {
        if (rawPath == null || !rawPath.contains("%")) {
            return rawPath;
        }
        try {
            return URLDecoder.decode(rawPath, StandardCharsets.UTF_8);
        } catch (IllegalArgumentException ex) {
            return null;
        }
    }

    static String requiredModuleForRequestPath(String rawPath) {
        String lower = normalizePath(rawPath);
        if (lower.isEmpty() || "/".equals(lower)) {
            return null;
        }

        // Dedicated kiosk station routes
        if (matchesPrefix(lower, "/kiosk/signage")) {
            return ModuleCatalog.TV_SIGNAGE;
        }
        if (matchesPrefix(lower, "/kiosk/hall-pass") || matchesPrefix(lower, "/kiosk/hallpass")) {
            return ModuleCatalog.HALL_PASS;
        }
        if (matchesPrefix(lower, "/kiosk/visitors")) {
            return ModuleCatalog.VISITORS;
        }
        if (matchesPrefix(lower, "/kiosk/assets") || matchesPrefix(lower, "/kiosk/assets-scan")) {
            return ModuleCatalog.ASSETS;
        }
        if (matchesPrefix(lower, "/kiosk/dismissal")) {
            return ModuleCatalog.TRANSPORTATION;
        }
        if (matchesPrefix(lower, "/kiosk/sub-pass")) {
            return ModuleCatalog.SUBSTITUTE;
        }
        if (matchesPrefix(lower, "/kiosk/pos")) {
            return ModuleCatalog.CAFETERIA;
        }

        // Additional top-level controller prefixes paired with ModuleCatalog
        if (matchesPrefix(lower, "/data")) {
            return ModuleCatalog.DATA_WORKSPACE;
        }
        if (matchesPrefix(lower, "/state-reporting")) {
            return ModuleCatalog.CORE_SIS;
        }
        if (matchesPrefix(lower, "/messages")) {
            return ModuleCatalog.OUTREACH;
        }
        if (matchesPrefix(lower, "/pre-enrollment") || matchesPrefix(lower, "/admissions/lottery")) {
            return ModuleCatalog.FORMS;
        }
        if (matchesPrefix(lower, "/portal/comms")) {
            return ModuleCatalog.OUTREACH;
        }

        // Student 360 module sub-routes (Demographics, Guardians, Documents, Portal Access, History stay ungated)
        String studentModule = requiredModuleForStudentSubpath(lower);
        if (studentModule != null) {
            return studentModule;
        }

        return ModuleCatalog.requiredModuleForPath(rawPath);
    }

    private static String requiredModuleForStudentSubpath(String lower) {
        if (!lower.startsWith("/students/")) {
            return null;
        }
        Matcher m = STUDENT_SUBPATH.matcher(lower);
        if (!m.matches()) {
            return null;
        }
        String tab = m.group(1);
        String sub = m.group(2);
        return switch (tab) {
            case "attendance", "schedule", "transcript", "report-card", "enrollments" -> ModuleCatalog.CORE_SIS;
            case "sped", "special-programs" -> ModuleCatalog.SPECIAL_ED;
            case "counseling" -> ("mtss".equals(sub) || "ews".equals(sub))
                    ? ModuleCatalog.MTSS
                    : ModuleCatalog.COUNSELING;
            case "discipline" -> ModuleCatalog.BEHAVIOR;
            case "health" -> ModuleCatalog.HEALTH;
            case "transportation" -> ModuleCatalog.TRANSPORTATION;
            case "cafeteria" -> ModuleCatalog.CAFETERIA;
            case "fees" -> ModuleCatalog.FEES;
            case "assets" -> ModuleCatalog.ASSETS;
            default -> null;
        };
    }

    private static boolean isStudentAssessmentsPath(String lower) {
        if (!lower.startsWith("/students/")) {
            return false;
        }
        Matcher m = STUDENT_SUBPATH.matcher(lower);
        return m.matches() && "assessments".equals(m.group(1));
    }

    private static boolean isCrossoverSyncAllowed(HttpServletRequest request) {
        if (UiShellContext.isModuleActive(request, ModuleCatalog.MTSS)
                || UiShellContext.isModuleActive(request, ModuleCatalog.INTEGRATIONS)) {
            return true;
        }
        for (ModuleCatalog.ModuleDefinition def : ModuleCatalog.MODULES) {
            if (def.studentFacing() && UiShellContext.isModuleActive(request, def.key())) {
                return true;
            }
        }
        return false;
    }

    private static String extractPath(HttpServletRequest request) {
        String path = request.getRequestURI();
        String contextPath = request.getContextPath();
        if (path != null && contextPath != null && !contextPath.isEmpty() && path.startsWith(contextPath)) {
            path = path.substring(contextPath.length());
        }
        return path == null ? "" : path;
    }

    private static String normalizePath(String rawPath) {
        if (rawPath == null || rawPath.isBlank()) {
            return "";
        }
        String path = rawPath.trim();
        int q = path.indexOf('?');
        if (q >= 0) {
            path = path.substring(0, q);
        }
        int hash = path.indexOf('#');
        if (hash >= 0) {
            path = path.substring(0, hash);
        }
        return path.toLowerCase(Locale.ROOT);
    }

    private static boolean matchesPrefix(String lowerPath, String prefix) {
        return lowerPath.equals(prefix) || lowerPath.startsWith(prefix + "/");
    }
}
