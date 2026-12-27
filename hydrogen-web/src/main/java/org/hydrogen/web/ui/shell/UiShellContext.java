package org.hydrogen.web.ui.shell;

import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpSession;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import javax.sql.DataSource;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.domain.auth.AuthUser;
import org.hydrogen.domain.district.DistrictSettingsModels;
import org.hydrogen.domain.district.ModuleCatalog;
import org.hydrogen.domain.district.ModuleEntitlementService;
import org.hydrogen.web.audit.AccessLogInterceptor;
import org.hydrogen.web.security.TemplateSecurity;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.context.request.RequestAttributes;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

/**
 * Request-scoped accessor used by {@code layout/b3c_shell.jte} and skin partials to read the resolved {@link UiShell},
 * district override policy, permission-filtered {@link ShellNavigation.NavigationView}, user favorites, and accessible
 * school scope without requiring any of the 180+ module controllers to pass shell-specific model attributes.
 *
 * <p>When {@link UiShellFilter} is registered, the active shell and district policy are resolved on the first byte and
 * the signed-in user's permission-filtered navigation, favorites, and accessible schools are computed lazily once per
 * request (after Spring Security has populated the authenticated user). In minimal test apps without
 * {@link UiShellFilter}, every accessor degrades gracefully to the default {@code orbit} shell (honouring the
 * {@code hydrogen_ui_shell} cookie) and baseline module list.
 */
public final class UiShellContext {

    private static final Logger log = LoggerFactory.getLogger(UiShellContext.class);

    static final String STATE_ATTRIBUTE = UiShellContext.class.getName() + ".STATE";

    /** Session attribute storing the user's sticky selected school ID (null means "All schools"). */
    public static final String ACTIVE_SCHOOL_SESSION_ATTR = "HYDROGEN_ACTIVE_SCHOOL_ID";

    /** Ephemeral query parameters stripped when normalizing a path for pinning as a favorite. */
    private static final Set<String> EPHEMERAL_FAVORITE_PARAMS = Set.of("date", "notice", "error", "q");

    private static final int MAX_LOCAL_PATH_LENGTH = 2000;

    /** One school selectable in the Deck 1 Building/Track Scope Switcher. */
    public record ScopeSchool(long id, String name) {}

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
        private final UiShellCache cache;

        private ShellNavigation.NavigationView cachedNavigation;
        private List<UiShellRepository.UserFavorite> cachedFavorites;
        private List<ScopeSchool> cachedAccessibleSchools;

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
            this(activeShell, districtDefaultShell, allowUserOverride, branding, allShells,
                    shellNavigation, repository, pools, tenant, request, null);
        }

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
                HttpServletRequest request,
                UiShellCache cache) {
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
            this.cache = cache;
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
                boolean mtssStandalone = branding.isMtssStandalone();
                Long userId = resolveSignedInUserId(request);
                DataSource ds = dataSource();
                Set<String> activeModules = branding.modules() != null
                        ? branding.modules().activeModules()
                        : ModuleCatalog.ALL_MODULE_KEYS;
                if (mtssStandalone) {
                    ShellNavigation.NavigationView raw = (shellNavigation != null && ds != null && userId != null)
                            ? shellNavigation.forUserMtssStandalone(ds, userId)
                            : ShellNavigation.mtssStandaloneBaseline();
                    cachedNavigation = ShellNavigation.filterByActiveModules(raw, activeModules);
                } else {
                    cachedNavigation = (shellNavigation != null && ds != null && userId != null)
                            ? shellNavigation.forUser(ds, userId, activeModules)
                            : ShellNavigation.filterByActiveModules(ShellNavigation.baseline(), activeModules);
                }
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

        List<ScopeSchool> accessibleSchools() {
            if (cachedAccessibleSchools == null) {
                Long userId = resolveSignedInUserId(request);
                DataSource ds = dataSource();
                if (ds == null || userId == null || userId <= 0) {
                    cachedAccessibleSchools = List.of();
                } else {
                    ShellNavigation.NavigationView nav = navigation();
                    boolean liaisonOnly = nav.allModules().size() == 1
                            && "stability".equals(nav.allModules().getFirst().id());
                    if (liaisonOnly) {
                        cachedAccessibleSchools = List.of();
                    } else if (cache != null && tenant != null && tenant.slug() != null && !tenant.slug().isBlank()) {
                        cachedAccessibleSchools = cache.getOrLoadAccessibleSchools(
                                tenant.slug(), userId, () -> loadAccessibleSchools(ds, userId));
                    } else {
                        cachedAccessibleSchools = loadAccessibleSchools(ds, userId);
                    }
                }
            }
            return cachedAccessibleSchools;
        }

        HttpServletRequest request() {
            return request;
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

    /**
     * Returns the district-level {@code school-color--*} body class ({@code school-color--custom-district} when a
     * district custom hex is configured, otherwise {@code school-color--<preset>}).
     */
    public static String districtAccentBodyClass() {
        return districtAccentBodyClass(currentState());
    }

    private static String districtAccentBodyClass(RequestState state) {
        if (state != null) {
            String customHex = state.branding().customAccentHex();
            if (customHex != null && !customHex.isBlank()) {
                return "school-color--custom-district";
            }
            return "school-color--" + DistrictSettingsModels.normalizeAccentColor(state.branding().accentColor());
        }
        return "school-color--blue";
    }

    /**
     * Returns the {@code school-color--*} class for {@code schoolId}, falling back to
     * {@link #districtAccentBodyClass()} when the school inherits district branding.
     */
    public static String schoolAccentBodyClass(long schoolId) {
        return schoolAccentBodyClass(currentState(), schoolId);
    }

    private static String schoolAccentBodyClass(RequestState state, long schoolId) {
        if (state != null && schoolId > 0) {
            UiShellRepository.SchoolBranding school = state.branding().schools().get(schoolId);
            if (school != null) {
                String cls = school.colorClassOrNull();
                if (cls != null) {
                    return cls;
                }
            }
        }
        return districtAccentBodyClass(state);
    }

    /**
     * Returns the effective cascading {@code school-color--*} body class: active school (including a user's sole
     * accessible school) first, falling back to district branding.
     */
    public static String accentBodyClass() {
        Long activeId = effectiveBrandingSchoolId();
        if (activeId != null) {
            return schoolAccentBodyClass(activeId);
        }
        return districtAccentBodyClass();
    }

    /**
     * Returns the resolved {@code school-color--*} body class from {@code request}'s already-bound
     * {@link RequestState} (checking {@link #ACTIVE_SCHOOL_SESSION_ATTR} from an existing session without querying
     * the database), or {@code null} when {@link UiShellFilter} did not run.
     */
    public static String accentBodyClassIfPresent(HttpServletRequest request) {
        RequestState state = (request != null && request.getAttribute(STATE_ATTRIBUTE) instanceof RequestState s)
                ? s
                : currentState();
        if (state == null) {
            return null;
        }
        HttpServletRequest req = request != null ? request : state.request();
        if (req != null) {
            HttpSession session = req.getSession(false);
            if (session != null && session.getAttribute(ACTIVE_SCHOOL_SESSION_ATTR) instanceof Number n) {
                long schoolId = n.longValue();
                if (schoolId > 0) {
                    return schoolAccentBodyClass(state, schoolId);
                }
            }
        }
        return districtAccentBodyClass(state);
    }

    /** Returns the cache-busted district logo URL, or {@code null} when no district logo is uploaded. */
    public static String districtLogoUrl() {
        RequestState state = currentState();
        if (state == null) {
            return null;
        }
        String etag = state.branding().logoEtag();
        return (etag != null && !etag.isBlank()) ? "/branding/district/logo?v=" + etag : null;
    }

    /** Returns the cache-busted logo URL for {@code schoolId}, or {@code null} when none is uploaded (no fallback). */
    public static String schoolLogoUrl(long schoolId) {
        UiShellRepository.SchoolBranding school = schoolBranding(schoolId);
        return school != null ? school.logoUrl() : null;
    }

    /**
     * Returns the effective cascading logo URL for the current request: active school logo (including a user's sole
     * accessible school) when uploaded, otherwise the district logo, or {@code null}.
     */
    public static String effectiveLogoUrl() {
        Long activeId = effectiveBrandingSchoolId();
        if (activeId != null) {
            String schoolLogo = schoolLogoUrl(activeId);
            if (schoolLogo != null) {
                return schoolLogo;
            }
        }
        return districtLogoUrl();
    }

    /** Returns {@code /branding/theme.css?v=<version>} when custom brand hex colors exist, otherwise {@code null}. */
    public static String brandThemeCssHref() {
        RequestState state = currentState();
        if (state == null) {
            return null;
        }
        String tv = state.branding().themeVersion();
        return (tv != null && !tv.isBlank()) ? "/branding/theme.css?v=" + tv : null;
    }

    /** Returns cached {@link UiShellRepository.SchoolBranding} metadata for {@code schoolId}, or {@code null}. */
    public static UiShellRepository.SchoolBranding schoolBranding(long schoolId) {
        RequestState state = currentState();
        if (state == null || schoolId <= 0) {
            return null;
        }
        return state.branding().schools().get(schoolId);
    }

    private static Long effectiveBrandingSchoolId() {
        Long activeId = activeSchoolId();
        if (activeId == null) {
            List<ScopeSchool> sc = accessibleSchools();
            if (sc.size() == 1) {
                activeId = sc.getFirst().id();
            }
        }
        return activeId;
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

    /** Returns {@code true} when the active district runs in Hydrogen MTSS Standalone edition ({@code V097}). */
    public static boolean isMtssStandalone() {
        RequestState state = currentState();
        return state != null && state.branding().isMtssStandalone();
    }

    /** Returns the cached district module licensing &amp; active-feature snapshot ({@code V103}). */
    public static ModuleEntitlementService.ModuleSnapshot moduleSnapshot() {
        return moduleSnapshot(currentState());
    }

    static ModuleEntitlementService.ModuleSnapshot moduleSnapshot(HttpServletRequest request) {
        return moduleSnapshot(stateForRequest(request));
    }

    private static ModuleEntitlementService.ModuleSnapshot moduleSnapshot(RequestState state) {
        return (state != null && state.branding().modules() != null)
                ? state.branding().modules()
                : ModuleEntitlementService.ModuleSnapshot.ALL_ACTIVE;
    }

    /** Returns {@code true} when {@code moduleKey} is both vendor-licensed and district-enabled. */
    public static boolean isModuleActive(String moduleKey) {
        return moduleSnapshot().isActive(moduleKey);
    }

    static boolean isModuleActive(HttpServletRequest request, String moduleKey) {
        return moduleSnapshot(request).isActive(moduleKey);
    }

    /** Returns {@code true} when {@code moduleKey} is licensed for the active district by the vendor. */
    public static boolean isModuleLicensed(String moduleKey) {
        return moduleSnapshot().isLicensed(moduleKey);
    }

    /** Returns {@code true} when Core SIS is active (licensed &amp; enabled, and not in legacy MTSS standalone mode). */
    public static boolean isCoreSisActive() {
        return moduleSnapshot().isCoreSisActive() && !isMtssStandalone();
    }

    static boolean isCoreSisActive(HttpServletRequest request) {
        RequestState state = stateForRequest(request);
        boolean mtssStandalone = state != null && state.branding().isMtssStandalone();
        return moduleSnapshot(state).isCoreSisActive() && !mtssStandalone;
    }

    /** Returns {@code true} when the district runs in Crossover Mode alongside an external Host SIS. */
    public static boolean isCrossoverMode() {
        return !isCoreSisActive();
    }

    /** Returns the immutable set of active (vendor-licensed &amp; district-enabled) module keys. */
    public static Set<String> activeModules() {
        return moduleSnapshot().activeModules();
    }

    /** Returns the immutable set of vendor-licensed module keys for the active district. */
    public static Set<String> licensedModules() {
        return moduleSnapshot().licensedModules();
    }

    /** Returns the active district's assigned starter bundle key (e.g. {@code "full_sis"}, {@code "mtss_starter"}, {@code "custom"}). */
    public static String activeBundleKey() {
        return moduleSnapshot().bundleKey();
    }

    /** Returns the human-readable label for the active district's assigned starter bundle. */
    public static String activeBundleLabel() {
        return moduleSnapshot().bundleLabel();
    }

    private static RequestState stateForRequest(HttpServletRequest request) {
        if (request != null && request.getAttribute(STATE_ATTRIBUTE) instanceof RequestState s) {
            return s;
        }
        return currentState();
    }

    /** Returns {@code "MTSS"} in standalone MTSS edition, or {@code "SIS"} in full SIS edition. */
    public static String productName() {
        return isMtssStandalone() ? "MTSS" : "SIS";
    }

    /** Returns the district's configured host SIS label, or {@code "Host SIS"} when blank. */
    public static String hostSisLabel() {
        RequestState state = currentState();
        if (state != null) {
            String raw = state.branding().hostSisLabel();
            if (raw != null && !raw.isBlank()) {
                return raw.trim();
            }
        }
        return "Host SIS";
    }

    /** Returns the current HTTP request URI path, or empty string when unbound. */
    public static String currentRequestPath() {
        HttpServletRequest req = currentRequest();
        if (req == null) {
            return "";
        }
        String uri = req.getRequestURI();
        return uri == null ? "" : uri;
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

    /** Permission-filtered groups for the centralized District Settings + Admin sidebar. */
    public static List<ShellNavigation.AdminNavGroup> districtAdminNav() {
        return navigation().districtAdminNav();
    }

    /** Total visible items in the centralized District Settings + Admin sidebar for the signed-in user. */
    public static int districtAdminItemCount() {
        return navigation().districtAdminItemCount();
    }

    /** Permission-gated contextual reports for {@code activeModule} (falling back to top-level permitted reports). */
    public static List<ShellNavigation.NavLink> contextualReports(String activeModule) {
        return navigation().contextualReports(activeModule);
    }

    /** Whether the current user may launch the AI report builder ({@code /ai?newReport=1}). */
    public static boolean canCreateAiReport() {
        return navigation().canCreateAiReport();
    }

    /** Builds the same-origin {@code /ai?newReport=1} link carrying the active module context when applicable. */
    public static String newReportHref(String activeModule) {
        if (activeModule == null || activeModule.isBlank() || "Home".equalsIgnoreCase(activeModule.trim())) {
            return "/ai?newReport=1";
        }
        return "/ai?newReport=1&area=" + URLEncoder.encode(activeModule.trim(), StandardCharsets.UTF_8);
    }

    /** Contextual header text for the Deck 2 Reports dropdown (e.g. {@code REPORTS · ATTENDANCE} or {@code REPORTS}). */
    public static String reportsContextHeading(String activeModule) {
        if (activeModule == null || activeModule.isBlank() || "Home".equalsIgnoreCase(activeModule.trim())) {
            return "REPORTS";
        }
        return "REPORTS · " + activeModule.trim().toUpperCase(Locale.ROOT);
    }

    public static List<UiShellRepository.UserFavorite> favorites() {
        RequestState state = currentState();
        return state != null ? state.favorites() : List.of();
    }

    /** Returns the active schools the signed-in user may switch between (empty when unauthenticated or in slice tests). */
    public static List<ScopeSchool> accessibleSchools() {
        RequestState state = currentState();
        return state != null ? state.accessibleSchools() : List.of();
    }

    /**
     * Resolves the active school scope ID from the current request's {@code schoolId} parameter or the
     * {@link #ACTIVE_SCHOOL_SESSION_ATTR} session attribute, verified against {@link #accessibleSchools()}.
     * Returns {@code null} for "All schools".
     */
    public static Long activeSchoolId() {
        List<ScopeSchool> schools = accessibleSchools();
        if (schools.size() <= 1) {
            return null;
        }
        HttpServletRequest req = currentRequest();
        if (req == null) {
            return null;
        }
        String param = req.getParameter("schoolId");
        if (param != null && !param.isBlank()) {
            Long parsed = parsePositiveLong(param);
            if (parsed != null && containsSchool(schools, parsed)) {
                return parsed;
            }
        }
        HttpSession session = req.getSession(false);
        if (session != null && session.getAttribute(ACTIVE_SCHOOL_SESSION_ATTR) instanceof Number n) {
            long id = n.longValue();
            if (id > 0 && containsSchool(schools, id)) {
                return id;
            }
        }
        return null;
    }

    /** Label shown on the Deck 1 scope switcher button (selected school name, or {@code "All schools"}). */
    public static String activeSchoolLabel() {
        Long selectedId = activeSchoolId();
        if (selectedId != null) {
            for (ScopeSchool sc : accessibleSchools()) {
                if (sc.id() == selectedId.longValue()) {
                    return sc.name();
                }
            }
        }
        return "All schools";
    }

    static List<ScopeSchool> loadAccessibleSchools(DataSource ds, long userId) {
        if (ds == null || userId <= 0) {
            return List.of();
        }
        String sql = """
                SELECT s.id, s.name
                FROM dbo.schools s
                WHERE s.active = 1
                  AND (
                      EXISTS (
                          SELECT 1
                          FROM dbo.user_role_assignments ura
                          JOIN dbo.users u ON u.id = ura.user_id
                          WHERE ura.user_id = ?
                            AND ura.active = 1
                            AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
                            AND u.status = N'active'
                            AND ura.school_id IS NULL
                      )
                      OR s.id IN (
                          SELECT ura.school_id
                          FROM dbo.user_role_assignments ura
                          JOIN dbo.users u ON u.id = ura.user_id
                          WHERE ura.user_id = ?
                            AND ura.active = 1
                            AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
                            AND u.status = N'active'
                            AND ura.school_id IS NOT NULL
                      )
                  )
                ORDER BY s.name ASC, s.id ASC
                """;
        try (var conn = ds.getConnection();
                PreparedStatement stmt = conn.prepareStatement(sql)) {
            stmt.setLong(1, userId);
            stmt.setLong(2, userId);
            List<ScopeSchool> out = new ArrayList<>();
            try (ResultSet rs = stmt.executeQuery()) {
                while (rs.next()) {
                    String name = rs.getString("name");
                    if (name != null && !name.isBlank()) {
                        out.add(new ScopeSchool(rs.getLong("id"), name.trim()));
                    }
                }
            }
            return List.copyOf(out);
        } catch (SQLException e) {
            log.debug("Unable to load accessible schools for user {}: {}", userId, e.getMessage());
            return List.of();
        }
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

    /**
     * Validates a local path (preserving query parameters) for safe post-action redirects such as school scope changes.
     */
    public static String safeLocalPath(String path) {
        if (path == null || path.isBlank()) {
            return "/home";
        }
        String trimmed = path.trim();
        if (trimmed.length() > MAX_LOCAL_PATH_LENGTH || !trimmed.startsWith("/") || trimmed.startsWith("//")) {
            return "/home";
        }
        for (int i = 0; i < trimmed.length(); i++) {
            char c = trimmed.charAt(i);
            if (c == '\\' || c < 0x20 || c == 0x7f) {
                return "/home";
            }
        }
        return trimmed;
    }

    /**
     * Normalizes a local path for pinning as a favorite by validating same-origin safety, stripping any URL fragment,
     * and removing ephemeral query parameters ({@code date}, {@code notice}, {@code error}, {@code q}) so pinning a
     * dated screen does not freeze an old date or flash message.
     */
    public static String normalizePathForFavorite(String path) {
        String safe = safeLocalPath(path);
        int hashIdx = safe.indexOf('#');
        if (hashIdx >= 0) {
            safe = safe.substring(0, hashIdx);
        }
        int qIdx = safe.indexOf('?');
        if (qIdx < 0) {
            return safe.isEmpty() ? "/home" : safe;
        }
        String basePath = safe.substring(0, qIdx);
        if (basePath.isEmpty() || !basePath.startsWith("/") || basePath.startsWith("//")) {
            return "/home";
        }
        String rawQuery = safe.substring(qIdx + 1);
        if (rawQuery.isEmpty()) {
            return basePath;
        }
        List<String> kept = new ArrayList<>();
        for (String pair : rawQuery.split("&")) {
            if (pair.isEmpty()) {
                continue;
            }
            int eq = pair.indexOf('=');
            String key = (eq >= 0 ? pair.substring(0, eq) : pair).trim().toLowerCase(Locale.ROOT);
            if (!key.isEmpty() && !EPHEMERAL_FAVORITE_PARAMS.contains(key)) {
                kept.add(pair);
            }
        }
        return kept.isEmpty() ? basePath : basePath + "?" + String.join("&", kept);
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
            case "Morning Briefing" -> "/home/briefing";
            case "Hall Pass" -> "/hall-pass";
            case "My Classes", "Classes" -> "/classes";
            case "Students" -> "/students";
            case "Print Center", "Bulk Print Center" -> "/printing";
            case "First Day Sheets" -> "/printing?tab=first-day";
            case "Photo ID Badges" -> "/printing/badges";
            case "Mailing Labels" -> "/printing/labels";
            case "Mail-Merge Letters" -> "/printing/letters";
            case "Pre-Enrollment" -> "/pre-enrollment";
            case "Admissions Lottery", "Lottery", "School-of-Choice Lottery" -> "/admissions/lottery";
            case "Registrar", "Registrar Lifecycle", "Registrar Operations", "Year-End Rollover" -> "/registrar/rollover";
            case "Records Transfers" -> "/registrar/records-requests";
            case "Address Requests", "Residency Requests", "Residency Change Queue" -> "/registrar/residency-requests";
            case "Merge Duplicates", "Student Merge" -> "/registrar/merge";
            case "Bulk Student Photos", "PSPA Bulk Photos" -> "/registrar/photos";
            case "Attendance" -> "/attendance/clerk";
            case "Count Day", "Count Day Audit" -> "/attendance/count-day";
            case "Certify Count Day" -> "/attendance/count-day/my-attestations";
            case "State Reporting", "CEPI State Reporting" -> "/state-reporting/cepi";
            case "Gradebook" -> "/gradebook";
            case "Standards", "Standards Catalog" -> "/district/standards";
            case "Report Cards" -> "/report-cards";
            case "Assessments", "Longitudinal Assessments" -> "/assessments";
            case "Academics", "Honor Roll & Rank" -> "/academics/honor-roll";
            case "Graduation Audit" -> "/academics/graduation-audit";
            case "CTE & Virtual" -> "/academics/cte-virtual";
            case "Course Requests" -> "/academics/course-requests";
            case "Scheduling" -> "/scheduling";
            case "Flex/WIN", "Flex / WIN" -> "/scheduling/flex-win";
            case "Athletics", "Athletics & Eligibility", "Athletic Clearances", "MHSAA Eligibility Audit" -> "/athletics";
            case "Coach Eligibility Sheet" -> "/athletics/coach-sheet";
            case "Transportation" -> "/transportation";
            case "Discipline" -> "/discipline";
            case "Behavior Chips + Forms", "Behavior Quick-Chips & Forms" -> "/discipline/settings";
            case "PBIS", "PBIS & CICO", "PBIS Points" -> "/pbis";
            case "PBIS Tap", "Quick Award" -> "/pbis/tap";
            case "PBIS Store", "School Store" -> "/pbis/store";
            case "CICO", "Check-In Check-Out" -> "/pbis/cico";
            case "PBIS Equity", "Equity Dashboard" -> "/pbis/equity";
            case "PBIS Settings" -> "/pbis/settings";
            case "CRDC", "CRDC Reporting", "Civil Rights Data Collection" -> "/crdc";
            case "Communications Hub" -> "/comms";
            case "Groups & Clubs" -> "/comms/groups";
            case "Reachability Radar" -> "/comms/reachability";
            case "Messages", "Family Messages", "Two-Way Messaging" -> "/messages";
            case "Weekly Digests", "Digest Health" -> "/messages/digests";
            case "Digital Forms", "Forms", "Field-Trip Slips" -> "/forms";
            case "Special Ed" -> "/sped";
            case "Transfer IEP Intake" -> "/sped/transfer-intake";
            case "English Learners & WIDA" -> "/special-programs/el";
            case "Gifted ALP & Title I" -> "/special-programs/programs";
            case "Stability Liaison" -> "/special-programs/stability";
            case "Health" -> "/health";
            case "Counseling" -> "/counseling";
            case "MTSS", "MTSS + Interventions", "Tier 2/3 Plans" -> "/counseling/mtss";
            case "Intervention Groups" -> "/counseling/mtss/groups";
            case "Early Warning System", "Early Warning (EWS)" -> "/counseling/ews";
            case "Support Referrals" -> "/counseling/referrals";
            case "EWS & Tier Rules" -> "/counseling/rules";
            case "Substitutes" -> "/substitutes";
            case "Outreach" -> "/outreach";
            case "Conferences" -> "/conferences";
            case "Interpreter Queue" -> "/conferences/interpreters";
            case "Cafeteria" -> "/cafeteria";
            case "Kiosks", "Point Of Sale System" -> "/cafeteria/pos";
            case "Visitor Check-In", "Visitors" -> "/visitors";
            case "Device Barcode Scan Kiosk" -> "/assets/scan";
            case "Daily Dismissal Board" -> "/dismissal";
            case "Substitute Day-Pass Sign-In" -> "/sub/pass";
            case "Fees" -> "/fees";
            case "Financial Rollover", "Fee & Lunch Rollover" -> "/fees/rollover";
            case "Assets" -> "/assets";
            case "Lockers" -> "/lockers";
            case "Mass Locker Assignment" -> "/lockers/mass-assign";
            case "Combination Rotation" -> "/lockers/rotate";
            case "Parking", "Parking Permits" -> "/parking";
            case "Parking Lots" -> "/parking/lots";
            case "TV Signage Studio", "TV Signage", "Hallway TV Signage", "Signage" -> "/signage";
            case "Data" -> "/data";
            case "Visual Report Builder", "Report Builder" -> "/reports/builder";
            case "Integrations" -> "/integrations";
            case "Calendar" -> "/district/calendar";
            case "Staff" -> "/district/staff";
            case "Roles", "Roles & Permissions", "Roles & Security" -> "/district/roles";
            case "District Settings" -> "/district/settings";
            case "Data Sync Hub", "Host SIS & Screener Sync", "MTSS Sync" -> "/district/mtss-sync";
            case "Kiosk Stations", "Kiosk stations" -> "/district/kiosks";
            case "Backups & DR Ops", "Backups & DR", "District Backups" -> "/district/operations/backups";
            case "District Onboarding" -> "/district/onboarding";
            case "Legacy Data Import" -> "/district/onboarding/import";
            case "Historical Migration", "Migration Cutover" -> "/district/migration";
            case "Consortium Console" -> "/consortium";
            case "Appearance", "Appearance & Display" -> "/ui/appearance";
            case "Account Settings" -> "/account/settings";
            default -> null;
        };
    }

    /** Maps a request path prefix to its functional navigation area id when known (e.g. {@code /registrar} -> {@code enrollment}). */
    public static String areaForPath(String currentPath) {
        if (currentPath == null || currentPath.isBlank()) {
            return null;
        }
        String path = currentPath.trim();
        int qIdx = path.indexOf('?');
        if (qIdx >= 0) {
            path = path.substring(0, qIdx);
        }
        int hashIdx = path.indexOf('#');
        if (hashIdx >= 0) {
            path = path.substring(0, hashIdx);
        }
        if (isMtssStandalone()) {
            if (matchesPrefix(path, "/home")
                    || matchesPrefix(path, "/counseling/mtss")
                    || matchesPrefix(path, "/counseling/ews")
                    || matchesPrefix(path, "/counseling/referrals")
                    || matchesPrefix(path, "/counseling/rules")) {
                return "mtss";
            }
            if (matchesPrefix(path, "/assessments")) {
                return "assessments";
            }
            if (matchesPrefix(path, "/pbis")
                    || matchesPrefix(path, "/discipline")
                    || matchesPrefix(path, "/counseling")) {
                return "behavior";
            }
            if (matchesPrefix(path, "/students")
                    || matchesPrefix(path, "/comms")
                    || matchesPrefix(path, "/messages")
                    || matchesPrefix(path, "/outreach")
                    || matchesPrefix(path, "/portals")) {
                return "students";
            }
            if (matchesPrefix(path, "/district")
                    || matchesPrefix(path, "/integrations")
                    || matchesPrefix(path, "/ui/appearance")) {
                return "district";
            }
            return "mtss";
        }
        // 1. State + Data (check /attendance/count-day before /attendance)
        if (matchesPrefix(path, "/attendance/count-day")
                || matchesPrefix(path, "/state-reporting")
                || matchesPrefix(path, "/crdc")
                || matchesPrefix(path, "/data")
                || matchesPrefix(path, "/reports")
                || matchesPrefix(path, "/ai")) {
            return "state_data";
        }
        // 2. Daily
        if (matchesPrefix(path, "/home")
                || matchesPrefix(path, "/classes")
                || matchesPrefix(path, "/attendance")
                || matchesPrefix(path, "/substitutes")
                || matchesPrefix(path, "/hall-pass")
                || matchesPrefix(path, "/account")) {
            return "daily";
        }
        // 3. Academics + Scheduling (check /district/standards before /district)
        if (matchesPrefix(path, "/gradebook")
                || matchesPrefix(path, "/report-cards")
                || matchesPrefix(path, "/transcripts")
                || matchesPrefix(path, "/assessments")
                || matchesPrefix(path, "/academics")
                || matchesPrefix(path, "/scheduling")
                || matchesPrefix(path, "/district/standards")) {
            return "academics";
        }
        // 4. Students + Enrollment
        if (matchesPrefix(path, "/students")
                || matchesPrefix(path, "/pre-enrollment")
                || matchesPrefix(path, "/admissions/lottery")
                || matchesPrefix(path, "/registrar")
                || matchesPrefix(path, "/printing")) {
            return "enrollment";
        }
        // 5. Families + Comms (check /district/communications before /district)
        if (matchesPrefix(path, "/comms")
                || matchesPrefix(path, "/messages")
                || matchesPrefix(path, "/outreach")
                || matchesPrefix(path, "/forms")
                || matchesPrefix(path, "/conferences")
                || matchesPrefix(path, "/portals")
                || matchesPrefix(path, "/district/communications")) {
            return "families";
        }
        // 6. Campus + Finance (Cafeteria, POS, Fees, Transportation, Assets, Athletics, Lockers, Parking, TV Signage)
        if (matchesPrefix(path, "/cafeteria")
                || matchesPrefix(path, "/fees")
                || matchesPrefix(path, "/transportation")
                || matchesPrefix(path, "/assets")
                || matchesPrefix(path, "/athletics")
                || matchesPrefix(path, "/lockers")
                || matchesPrefix(path, "/parking")
                || matchesPrefix(path, "/visitors")
                || matchesPrefix(path, "/dismissal")
                || matchesPrefix(path, "/sub/pass")
                || matchesPrefix(path, "/signage")) {
            return "operations";
        }
        // 7. Behavior + Support (check /special-programs/stability before /special-programs)
        if (matchesPrefix(path, "/special-programs/stability")
                || matchesPrefix(path, "/discipline")
                || matchesPrefix(path, "/pbis")
                || matchesPrefix(path, "/health")
                || matchesPrefix(path, "/counseling")) {
            return "support";
        }
        // 8. Special Ed + Programs
        if (matchesPrefix(path, "/sped")
                || matchesPrefix(path, "/special-programs")) {
            return "sped";
        }
        // 9. District
        if (matchesPrefix(path, "/district/operations/backups")
                || matchesPrefix(path, "/district/kiosks")
                || matchesPrefix(path, "/district/migration")
                || matchesPrefix(path, "/district")
                || matchesPrefix(path, "/integrations")
                || matchesPrefix(path, "/admin/midatahub")
                || matchesPrefix(path, "/midatahub")
                || matchesPrefix(path, "/ui/appearance")
                || matchesPrefix(path, "/consortium")) {
            return "district";
        }
        return null;
    }

    private static boolean matchesPrefix(String path, String prefix) {
        return path.equals(prefix) || path.startsWith(prefix + "/");
    }

    /** Maps an {@code /academics/**} or {@code /assessments/**} route path to its module display title. */
    public static String academicsTitleForPath(String currentPath) {
        if (currentPath == null || currentPath.isBlank()) {
            return "Academics";
        }
        String path = currentPath.trim();
        if (path.equals("/assessments") || path.startsWith("/assessments/")) {
            return "Assessments";
        }
        if (path.startsWith("/academics/honor-roll")) {
            return "Honor Roll & Rank";
        }
        if (path.startsWith("/academics/graduation-audit")) {
            return "Graduation Audit";
        }
        if (path.startsWith("/academics/cte-virtual")) {
            return "CTE & Virtual";
        }
        if (path.startsWith("/academics/course-requests")) {
            return "Course Requests";
        }
        return "Academics";
    }

    /** Maps a {@code /registrar/**} route path to its module display title. */
    public static String registrarTitleForPath(String currentPath) {
        if (currentPath == null || currentPath.isBlank()) {
            return "Registrar";
        }
        String path = currentPath.trim();
        if (path.startsWith("/registrar/rollover")) {
            return "Year-End Rollover";
        }
        if (path.startsWith("/registrar/records-requests")) {
            return "Records Transfers";
        }
        if (path.startsWith("/registrar/residency-requests")) {
            return "Address Requests";
        }
        if (path.startsWith("/registrar/merge")) {
            return "Merge Duplicates";
        }
        if (path.startsWith("/registrar/photos")) {
            return "Bulk Student Photos";
        }
        return "Registrar";
    }

    /**
     * Resolves the best specific label for Deck 2 favorites and breadcrumbs. When {@code heading} simply repeats
     * {@code activeModule} (e.g. {@code "District Settings"} or {@code "Report Cards"}), falls back to {@code pageTitle}
     * so sub-pages do not collapse into duplicate favorite labels.
     */
    public static String effectiveTabLabel(String activeModule, String heading, String pageTitle) {
        String mod = activeModule == null ? "" : activeModule.trim();
        String h = heading == null ? "" : heading.trim();
        String p = pageTitle == null ? "" : pageTitle.trim();
        if (!h.isEmpty() && (mod.isEmpty() || !h.equalsIgnoreCase(mod))) {
            return h;
        }
        if (!p.isEmpty() && (mod.isEmpty() || !p.equalsIgnoreCase(mod))) {
            return p;
        }
        if (!h.isEmpty()) {
            return h;
        }
        if (!p.isEmpty()) {
            return p;
        }
        return !mod.isEmpty() ? mod : "Home";
    }

    public static String breadcrumbHeading(String activeModule, String heading, String pageTitle) {
        String mod = activeModule == null || activeModule.isBlank()
                ? (isMtssStandalone() ? "MTSS" : "ADMINISTRATIVE PORTAL")
                : activeModule.trim();
        if ("Home".equalsIgnoreCase(mod)) {
            return isMtssStandalone() ? "MTSS COMMAND HOME" : "ADMINISTRATIVE PORTAL";
        }
        String leaf = stripModulePrefix(effectiveTabLabel(activeModule, heading, pageTitle), mod);
        if (leaf.isEmpty() || leaf.equalsIgnoreCase(mod)) {
            return mod.toUpperCase(Locale.ROOT);
        }
        return (mod + " : " + leaf).toUpperCase(Locale.ROOT);
    }

    private static String stripModulePrefix(String leaf, String mod) {
        if (leaf == null || leaf.isBlank() || mod == null || mod.isBlank()) {
            return leaf == null ? "" : leaf.trim();
        }
        String trimmedLeaf = leaf.trim();
        String trimmedMod = mod.trim();
        if (trimmedLeaf.length() <= trimmedMod.length()
                || !trimmedLeaf.regionMatches(true, 0, trimmedMod, 0, trimmedMod.length())) {
            return trimmedLeaf;
        }
        String rest = trimmedLeaf.substring(trimmedMod.length()).trim();
        if (rest.isEmpty()) {
            return "";
        }
        char first = rest.charAt(0);
        if (first == '·' || first == ':' || first == '-' || first == '–' || first == '—' || first == '/' || first == '|') {
            return rest.substring(1).trim();
        }
        return trimmedLeaf;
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

    private static boolean containsSchool(List<ScopeSchool> schools, long schoolId) {
        for (ScopeSchool sc : schools) {
            if (sc.id() == schoolId) {
                return true;
            }
        }
        return false;
    }

    private static Long parsePositiveLong(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            long val = Long.parseLong(raw.trim());
            return val > 0 ? val : null;
        } catch (NumberFormatException ignored) {
            return null;
        }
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
