package org.hydrogen.web.ui.shell;

import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import javax.sql.DataSource;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.domain.auth.AuthUser;
import org.hydrogen.web.audit.AccessLogInterceptor;
import org.hydrogen.web.security.TemplateSecurity;
import org.springframework.web.context.request.RequestAttributes;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

/**
 * Request-scoped accessor used by {@code layout/b3c_shell.jte} and skin partials to read the resolved {@link UiShell},
 * district override policy, permission-filtered {@link ShellNavigation.NavigationView}, and user favorites without
 * requiring any of the 180+ module controllers to pass shell-specific model attributes.
 *
 * <p>When {@link UiShellFilter} is registered, the active shell and district policy are resolved on the first byte and
 * the signed-in user's permission-filtered navigation and favorites are computed lazily once per request (after Spring
 * Security has populated the authenticated user). In minimal test apps without {@link UiShellFilter}, every accessor
 * degrades gracefully to the default {@code orbit} shell (honouring the {@code hydrogen_ui_shell} cookie) and baseline
 * module list.
 */
public final class UiShellContext {

    static final String STATE_ATTRIBUTE = UiShellContext.class.getName() + ".STATE";

    private UiShellContext() {}

    /** Per-request state bound by {@link UiShellFilter}. */
    static final class RequestState {
        private final UiShell activeShell;
        private final UiShell districtDefaultShell;
        private final boolean allowUserOverride;
        private final UiShellRepository.DistrictBranding branding;
        private final List<UiShell> allShells;
        private final ShellNavigation shellNavigation;
        private final UiShellRepository repository;
        private final TenantPoolManager pools;
        private final TenantDescriptor tenant;
        private final HttpServletRequest request;

        private ShellNavigation.NavigationView cachedNavigation;
        private List<UiShellRepository.UserFavorite> cachedFavorites;

        RequestState(
                UiShell activeShell,
                UiShell districtDefaultShell,
                boolean allowUserOverride,
                UiShellRepository.DistrictBranding branding,
                List<UiShell> allShells,
                ShellNavigation shellNavigation,
                UiShellRepository repository,
                TenantPoolManager pools,
                TenantDescriptor tenant,
                HttpServletRequest request) {
            this.activeShell = activeShell;
            this.districtDefaultShell = districtDefaultShell;
            this.allowUserOverride = allowUserOverride;
            this.branding = branding != null ? branding : UiShellRepository.DistrictBranding.DEFAULT;
            this.allShells = List.copyOf(allShells);
            this.shellNavigation = shellNavigation;
            this.repository = repository;
            this.pools = pools;
            this.tenant = tenant;
            this.request = request;
        }

        UiShellRepository.DistrictBranding branding() {
            return branding;
        }

        UiShell activeShell() {
            return activeShell;
        }

        UiShell districtDefaultShell() {
            return districtDefaultShell;
        }

        boolean allowUserOverride() {
            return allowUserOverride;
        }

        List<UiShell> allShells() {
            return allShells;
        }

        ShellNavigation.NavigationView navigation() {
            if (cachedNavigation == null) {
                Long userId = resolveSignedInUserId(request);
                DataSource ds = dataSource();
                cachedNavigation = (shellNavigation != null && ds != null && userId != null)
                        ? shellNavigation.forUser(ds, userId)
                        : ShellNavigation.baseline();
            }
            return cachedNavigation;
        }

        List<UiShellRepository.UserFavorite> favorites() {
            if (cachedFavorites == null) {
                Long userId = resolveSignedInUserId(request);
                DataSource ds = dataSource();
                cachedFavorites = (repository != null && ds != null && userId != null)
                        ? repository.listFavorites(ds, userId)
                        : List.of();
            }
            return cachedFavorites;
        }

        private DataSource dataSource() {
            return (pools != null && tenant != null) ? pools.primaryFor(tenant) : null;
        }
    }

    public static UiShell activeShell() {
        RequestState state = currentState();
        if (state != null) {
            return state.activeShell();
        }
        HttpServletRequest req = currentRequest();
        if (req != null) {
            String cookieVal = readShellCookie(req);
            if (cookieVal != null) {
                return UiShellRegistry.findBuiltIn(cookieVal).orElse(UiShellRegistry.DEFAULT_SHELL);
            }
        }
        return UiShellRegistry.DEFAULT_SHELL;
    }

    public static UiShell districtDefaultShell() {
        RequestState state = currentState();
        return state != null ? state.districtDefaultShell() : UiShellRegistry.DEFAULT_SHELL;
    }

    public static boolean allowUserOverride() {
        RequestState state = currentState();
        return state == null || state.allowUserOverride();
    }

    /** Returns the active non-teal {@code school-color--<key>} body class from {@code dbo.districts.accent_color}. */
    public static String accentBodyClass() {
        RequestState state = currentState();
        String key = state != null ? state.branding().accentColor() : "blue";
        return "school-color--" + org.hydrogen.domain.district.DistrictSettingsModels.normalizeAccentColor(key);
    }

    /** Prefers the live editable {@code dbo.districts.name}/{@code short_name} over the cached tenant descriptor. */
    public static String resolveDistrictName(String fallback) {
        RequestState state = currentState();
        if (state != null) {
            String live = state.branding().displayName();
            if (live != null && !live.isBlank()) {
                return live;
            }
        }
        return fallback;
    }

    /** Returns the active district's K-12 terminology preferences ({@code V047}), falling back to school-friendly defaults. */
    public static org.hydrogen.domain.district.DistrictSettingsModels.DistrictTerminology terminology() {
        RequestState state = currentState();
        if (state != null && state.branding().terminology() != null) {
            return state.branding().terminology();
        }
        return org.hydrogen.domain.district.DistrictSettingsModels.DistrictTerminology.DEFAULT;
    }

    public static List<UiShell> allShells() {
        RequestState state = currentState();
        return state != null ? state.allShells() : UiShellRegistry.BUILTIN_SHELLS;
    }

    public static ShellNavigation.NavigationView navigation() {
        RequestState state = currentState();
        return state != null ? state.navigation() : ShellNavigation.baseline();
    }

    public static List<UiShellRepository.UserFavorite> favorites() {
        RequestState state = currentState();
        return state != null ? state.favorites() : List.of();
    }

    public static boolean isFavorite(String currentPath) {
        if (currentPath == null || currentPath.isBlank()) {
            return false;
        }
        String normalized = normalizePathForFavorite(currentPath);
        for (UiShellRepository.UserFavorite fav : favorites()) {
            if (normalized.equals(fav.href())) {
                return true;
            }
        }
        return false;
    }

    public static String normalizePathForFavorite(String path) {
        if (path == null || path.isBlank()) {
            return "/home";
        }
        String trimmed = path.trim();
        return trimmed.startsWith("/") && !trimmed.startsWith("//") ? trimmed : "/home";
    }

    /**
     * Parses a single stylesheet path or comma-separated list (e.g. {@code "/css/students.css,/css/gradebook.css"})
     * into validated same-origin {@code /css/...} hrefs for rendering inside {@code <head>} before the active skin.
     */
    public static List<String> extraStylesheets(String extraCss) {
        if (extraCss == null || extraCss.isBlank()) {
            return List.of();
        }
        List<String> out = new ArrayList<>();
        for (String raw : extraCss.split(",")) {
            String trimmed = raw.trim();
            if (isValidExtraStylesheet(trimmed) && !out.contains(trimmed)) {
                out.add(trimmed);
            }
        }
        return List.copyOf(out);
    }

    private static boolean isValidExtraStylesheet(String path) {
        if (!path.startsWith("/css/") || path.startsWith("//") || path.contains("..")) {
            return false;
        }
        for (int i = 0; i < path.length(); i++) {
            char c = path.charAt(i);
            if (c == '\\' || c < 0x20 || c == 0x7f || Character.isWhitespace(c)) {
                return false;
            }
        }
        return true;
    }

    public static String moduleHref(String activeModule) {
        if (activeModule == null) {
            return null;
        }
        return switch (activeModule) {
            case "Home" -> "/home";
            case "Students" -> "/students";
            case "Pre-Enrollment" -> "/pre-enrollment";
            case "Attendance" -> "/attendance/clerk";
            case "Gradebook" -> "/gradebook";
            case "Standards" -> "/district/standards";
            case "Report Cards" -> "/report-cards";
            case "Scheduling" -> "/scheduling";
            case "Transportation" -> "/transportation";
            case "Discipline" -> "/discipline";
            case "Special Ed" -> "/sped";
            case "Stability Liaison" -> "/special-programs/stability";
            case "Health" -> "/health";
            case "Counseling" -> "/counseling";
            case "Substitutes" -> "/substitutes";
            case "Outreach" -> "/outreach";
            case "Cafeteria" -> "/cafeteria";
            case "Fees" -> "/fees";
            case "Assets" -> "/assets";
            case "Visitors" -> "/visitors";
            case "Data" -> "/data";
            case "Integrations" -> "/integrations";
            case "Calendar" -> "/district/calendar";
            case "Staff" -> "/district/staff";
            case "Roles" -> "/district/roles";
            case "District Settings" -> "/district/settings";
            case "Appearance" -> "/ui/appearance";
            default -> null;
        };
    }

    public static String breadcrumbHeading(String activeModule, String heading, String pageTitle) {
        String mod = activeModule == null || activeModule.isBlank() ? "ADMINISTRATIVE PORTAL" : activeModule.trim();
        String leaf = heading != null && !heading.isBlank()
                ? heading.trim()
                : (pageTitle != null && !pageTitle.isBlank() ? pageTitle.trim() : "");
        if ("Home".equalsIgnoreCase(mod)) {
            return "ADMINISTRATIVE PORTAL";
        }
        if (leaf.isEmpty() || leaf.equalsIgnoreCase(mod)) {
            return mod.toUpperCase(Locale.ROOT);
        }
        return (mod + " : " + leaf).toUpperCase(Locale.ROOT);
    }

    static String readShellCookie(HttpServletRequest request) {
        Cookie[] cookies = request.getCookies();
        if (cookies == null) {
            return null;
        }
        for (Cookie cookie : cookies) {
            if (UiShellFilter.COOKIE_NAME.equals(cookie.getName()) && cookie.getValue() != null && !cookie.getValue().isBlank()) {
                return cookie.getValue().trim().toLowerCase(Locale.ROOT);
            }
        }
        return null;
    }

    static Long resolveSignedInUserId(HttpServletRequest request) {
        AuthUser user = TemplateSecurity.currentUser();
        if (user != null && user.userId() > 0) {
            return user.userId();
        }
        if (request != null && request.getAttribute(AccessLogInterceptor.USER_ID_ATTRIBUTE) instanceof Number id
                && id.longValue() > 0) {
            return id.longValue();
        }
        return null;
    }

    private static RequestState currentState() {
        HttpServletRequest req = currentRequest();
        if (req == null) {
            return null;
        }
        return req.getAttribute(STATE_ATTRIBUTE) instanceof RequestState state ? state : null;
    }

    private static HttpServletRequest currentRequest() {
        RequestAttributes attributes = RequestContextHolder.getRequestAttributes();
        return attributes instanceof ServletRequestAttributes servlet ? servlet.getRequest() : null;
    }
}
