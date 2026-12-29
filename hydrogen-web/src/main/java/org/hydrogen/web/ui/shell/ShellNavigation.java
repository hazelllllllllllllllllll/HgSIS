package org.hydrogen.web.ui.shell;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import javax.sql.DataSource;
import org.hydrogen.domain.district.ModuleCatalog;
import org.hydrogen.domain.federation.LmsFederationModels;
import org.hydrogen.domain.federation.LmsFederationService;
import org.hydrogen.domain.home.HomeReach;
import org.hydrogen.domain.home.HomeReachService;
import org.hydrogen.domain.portals.PortalAccessService;
import org.hydrogen.web.dataworkspace.ConditionalOnDataWorkspaceRole;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * Computes the signed-in user's permission-filtered areas, modules, mega-menu sub-links, and top-level workspaces once
 * per request using {@link HomeReachService}.
 *
 * <p>Both {@code hydrogen}'s left quick-launch rail and {@code orbit}'s 3-column mega-menu, docked rail, and mobile
 * drawer render exclusively from this permission-filtered model. In unauthenticated or minimal smoke-test contexts
 * where no role service or signed-in user is present, {@link #baseline()} returns the baseline module set so existing
 * shell hygiene and smoke tests continue to pass unchanged.
 */
@Component
@ConditionalOnDataWorkspaceRole
public class ShellNavigation {

    private static final Logger log = LoggerFactory.getLogger(ShellNavigation.class);
    private static final int MAX_FALLBACK_CONTEXTUAL_REPORTS = 6;

    private static final Set<String> KIOSK_MODULES = Set.of(
            ModuleCatalog.VISITORS,
            ModuleCatalog.HALL_PASS,
            ModuleCatalog.TRANSPORTATION,
            ModuleCatalog.SUBSTITUTE,
            ModuleCatalog.CAFETERIA,
            ModuleCatalog.ASSETS,
            ModuleCatalog.TV_SIGNAGE);

    private static final Set<String> CORE_SIS_ONLY_ADMIN_IDS = Set.of(
            "calendar",
            "years",
            "school-years",
            "school_years",
            "attendance_codes",
            "attendance-codes",
            "grading_setup",
            "grading",
            "standards",
            "rollover",
            "midatahub",
            "snackpack",
            "cepi",
            "crdc");

    private static final Set<String> ALWAYS_KEPT_ADMIN_IDS = Set.of(
            "profile",
            "schools",
            "modules",
            "appearance",
            "custom_fields",
            "custom-fields",
            "staff",
            "roles",
            "passkeys",
            "zero-trust",
            "zero_trust",
            "impersonate",
            "sso",
            "saml",
            "mtss_sync",
            "mtss-sync");

    public record NavLink(String label, String href, String section) {
        public NavLink(String label, String href) {
            this(label, href, null);
        }
    }

    public record NavSection(String heading, List<NavLink> links) {
        public NavSection {
            links = links == null ? List.of() : List.copyOf(links);
        }
    }

    private static NavLink link(String section, String label, String href) {
        return new NavLink(label, href, section);
    }

    public record NavModule(
            String id,
            String label,
            String area,
            String href,
            String icon,
            List<NavLink> features,
            List<NavLink> reports,
            List<NavLink> codes,
            List<NavLink> settings,
            List<NavLink> utilities,
            List<NavLink> kiosks) {

        public NavModule {
            features = features == null ? List.of() : List.copyOf(features);
            reports = reports == null ? List.of() : List.copyOf(reports);
            codes = codes == null ? List.of() : List.copyOf(codes);
            settings = settings == null ? List.of() : List.copyOf(settings);
            utilities = utilities == null ? List.of() : List.copyOf(utilities);
            kiosks = kiosks == null ? List.of() : List.copyOf(kiosks);
        }

        public NavModule(
                String id,
                String label,
                String area,
                String href,
                String icon,
                List<NavLink> features,
                List<NavLink> reports,
                List<NavLink> codes,
                List<NavLink> settings,
                List<NavLink> utilities) {
            this(id, label, area, href, icon, features, reports, codes, settings, utilities, List.of());
        }

        public boolean hasColumn3() {
            return !codes.isEmpty() || !settings.isEmpty() || !utilities.isEmpty();
        }
    }

    public record NavArea(String id, String label, String icon, List<NavModule> modules) {

        public List<NavLink> features() {
            return collect(NavModule::features);
        }

        /** Groups {@link #features()} by semantic section heading (e.g. Finance, Cafeteria, Campus) in order. */
        public List<NavSection> featureSections() {
            Map<String, List<NavLink>> grouped = new LinkedHashMap<>();
            java.util.Set<String> seenHrefs = new java.util.LinkedHashSet<>();
            for (NavModule m : modules) {
                for (NavLink navLink : m.features()) {
                    if (navLink == null || navLink.href() == null || navLink.href().isBlank()) {
                        continue;
                    }
                    if (!seenHrefs.add(navLink.href())) {
                        continue;
                    }
                    String heading = (navLink.section() != null && !navLink.section().isBlank())
                            ? navLink.section()
                            : (m.label() != null && !m.label().isBlank() ? m.label() : "Workspace");
                    grouped.computeIfAbsent(heading, k -> new ArrayList<>()).add(navLink);
                }
            }
            List<NavSection> out = new ArrayList<>(grouped.size());
            grouped.forEach((heading, links) -> out.add(new NavSection(heading, links)));
            return List.copyOf(out);
        }

        public List<NavLink> reports() {
            return collect(NavModule::reports);
        }

        public List<NavLink> codes() {
            return collect(NavModule::codes);
        }

        public List<NavLink> settings() {
            return collect(NavModule::settings);
        }

        public List<NavLink> utilities() {
            return collect(NavModule::utilities);
        }

        public List<NavLink> kiosks() {
            return collectKiosks();
        }

        public List<NavLink> collectKiosks() {
            return collect(NavModule::kiosks);
        }

        public boolean hasColumn3() {
            return !codes().isEmpty() || !settings().isEmpty() || !utilities().isEmpty();
        }

        private List<NavLink> collect(java.util.function.Function<NavModule, List<NavLink>> getter) {
            Map<String, NavLink> byHref = new LinkedHashMap<>();
            for (NavModule m : modules) {
                for (NavLink link : getter.apply(m)) {
                    if (link != null && link.href() != null && !link.href().isBlank()) {
                        byHref.putIfAbsent(link.href(), link);
                    }
                }
            }
            return List.copyOf(byHref.values());
        }
    }

    public record WorkspaceItem(String id, String label, String href, String icon) {}

    public record AdminNavItem(String id, String label, String href, String icon) {}

    public record AdminNavGroup(String id, String heading, List<AdminNavItem> items) {
        public AdminNavGroup {
            items = items == null ? List.of() : List.copyOf(items);
        }
    }

    public record NavigationView(
            List<NavArea> areas,
            List<NavModule> allModules,
            List<WorkspaceItem> workspaces,
            boolean canViewReports,
            boolean canViewOutreach,
            boolean canManageDistrictSettings,
            boolean canCreateAiReport,
            boolean hasLmsFederation,
            List<AdminNavGroup> districtAdminNav) {

        public NavigationView {
            districtAdminNav = districtAdminNav == null ? List.of() : List.copyOf(districtAdminNav);
        }

        public NavigationView(
                List<NavArea> areas,
                List<NavModule> allModules,
                List<WorkspaceItem> workspaces,
                boolean canViewReports,
                boolean canViewOutreach,
                boolean canManageDistrictSettings) {
            this(areas, allModules, workspaces, canViewReports, canViewOutreach, canManageDistrictSettings, false, false, List.of());
        }

        public NavigationView(
                List<NavArea> areas,
                List<NavModule> allModules,
                List<WorkspaceItem> workspaces,
                boolean canViewReports,
                boolean canViewOutreach,
                boolean canManageDistrictSettings,
                boolean canCreateAiReport) {
            this(areas, allModules, workspaces, canViewReports, canViewOutreach, canManageDistrictSettings, canCreateAiReport, false, List.of());
        }

        public NavigationView(
                List<NavArea> areas,
                List<NavModule> allModules,
                List<WorkspaceItem> workspaces,
                boolean canViewReports,
                boolean canViewOutreach,
                boolean canManageDistrictSettings,
                boolean canCreateAiReport,
                boolean hasLmsFederation) {
            this(areas, allModules, workspaces, canViewReports, canViewOutreach, canManageDistrictSettings,
                    canCreateAiReport, hasLmsFederation, List.of());
        }

        public int districtAdminItemCount() {
            int total = 0;
            for (AdminNavGroup group : districtAdminNav) {
                total += group.items().size();
            }
            return total;
        }

        public String activeAreaId(String activeModule) {
            if (activeModule != null && !activeModule.isBlank()) {
                String target = activeModule.trim();
                // 1. Exact area, module, or primary feature match.
                for (NavArea area : areas) {
                    if (area.id().equalsIgnoreCase(target) || area.label().equalsIgnoreCase(target)) {
                        return area.id();
                    }
                    for (NavModule mod : area.modules()) {
                        if (mod.label().equalsIgnoreCase(target) || mod.id().equalsIgnoreCase(target)) {
                            return area.id();
                        }
                        for (NavLink feat : mod.features()) {
                            if (feat.label().equalsIgnoreCase(target)) {
                                return area.id();
                            }
                        }
                    }
                }
                // 2. Secondary links (reports, codes, settings, utilities, kiosks).
                for (NavArea area : areas) {
                    for (NavModule mod : area.modules()) {
                        if (containsLabel(mod.reports(), target)
                                || containsLabel(mod.codes(), target)
                                || containsLabel(mod.settings(), target)
                                || containsLabel(mod.utilities(), target)
                                || containsLabel(mod.kiosks(), target)) {
                            return area.id();
                        }
                    }
                }
                // 3. Alias fallback via UiShellContext path mapping.
                String mappedArea = UiShellContext.areaForPath(UiShellContext.moduleHref(target));
                if (mappedArea != null) {
                    for (NavArea area : areas) {
                        if (area.id().equalsIgnoreCase(mappedArea)) {
                            return area.id();
                        }
                    }
                }
            }
            return areas.isEmpty() ? "daily" : areas.getFirst().id();
        }

        private static boolean containsLabel(List<NavLink> links, String target) {
            for (NavLink link : links) {
                if (link != null && link.label() != null && link.label().equalsIgnoreCase(target)) {
                    return true;
                }
            }
            return false;
        }

        public String activeWorkspaceId(String currentPath, String activeModule) {
            String path = currentPath == null ? "" : currentPath.trim();
            if (path.equals("/portal") || path.startsWith("/portal/")) {
                return "portal";
            }
            if (path.equals("/gradebook") || path.startsWith("/gradebook/")
                    || "Gradebook".equalsIgnoreCase(activeModule)) {
                return "gradebook";
            }
            if (path.equals("/data") || path.startsWith("/data/")
                    || path.equals("/reports") || path.startsWith("/reports/")
                    || path.equals("/ai") || path.startsWith("/ai/")
                    || "Data".equalsIgnoreCase(activeModule)) {
                return "data";
            }
            if (path.startsWith("/special-programs/stability")
                    || "Stability Liaison".equalsIgnoreCase(activeModule)) {
                return "stability";
            }
            return "admin";
        }

        public boolean hasModule(String label) {
            if (label == null) {
                return false;
            }
            for (NavModule mod : allModules) {
                if (mod.label().equalsIgnoreCase(label)) {
                    return true;
                }
            }
            return false;
        }

        /**
         * Returns permission-gated report links relevant to {@code activeModule} (or top-level permitted reports across
         * areas when on Home or a module with no dedicated report links).
         */
        public List<NavLink> contextualReports(String activeModule) {
            String target = activeModule == null ? "" : activeModule.trim();
            if (!target.isEmpty() && !"Home".equalsIgnoreCase(target)) {
                // 1. Exact module match (by label or id).
                for (NavModule mod : allModules) {
                    if (mod.label().equalsIgnoreCase(target) || mod.id().equalsIgnoreCase(target)) {
                        List<NavLink> moduleReports = dedupReports(mod.reports(), false);
                        if (!moduleReports.isEmpty()) {
                            return moduleReports;
                        }
                        break;
                    }
                }
                // 2. Fall back to reports in the matching functional area.
                for (NavArea area : areas) {
                    boolean matchesArea = area.id().equalsIgnoreCase(target) || area.label().equalsIgnoreCase(target);
                    if (!matchesArea) {
                        for (NavModule mod : area.modules()) {
                            if (mod.label().equalsIgnoreCase(target) || mod.id().equalsIgnoreCase(target)) {
                                matchesArea = true;
                                break;
                            }
                        }
                    }
                    if (matchesArea) {
                        List<NavLink> areaReports = dedupReports(area.reports(), true);
                        if (!areaReports.isEmpty()) {
                            return areaReports;
                        }
                    }
                }
            }

            // 3. Home / general fallback: round-robin top-level permitted reports across permitted areas
            // so every major domain (Daily, Enrollment, Support, Cafeteria, District) is represented.
            Map<String, NavLink> fallback = new LinkedHashMap<>();
            List<List<NavLink>> areaReports = new ArrayList<>();
            int maxPerArea = 0;
            for (NavArea area : areas) {
                List<NavLink> filtered = dedupReports(area.reports(), true);
                if (!filtered.isEmpty()) {
                    areaReports.add(filtered);
                    maxPerArea = Math.max(maxPerArea, filtered.size());
                }
            }
            for (int depth = 0; depth < maxPerArea && fallback.size() < MAX_FALLBACK_CONTEXTUAL_REPORTS; depth++) {
                for (List<NavLink> list : areaReports) {
                    if (fallback.size() >= MAX_FALLBACK_CONTEXTUAL_REPORTS) {
                        break;
                    }
                    if (depth < list.size()) {
                        NavLink link = list.get(depth);
                        fallback.putIfAbsent(link.href(), link);
                    }
                }
            }
            // Include Special Ed Compliance Deadlines when permitted and slots remain.
            if (fallback.size() < MAX_FALLBACK_CONTEXTUAL_REPORTS) {
                for (NavModule mod : allModules) {
                    if ("sped".equals(mod.id())) {
                        for (NavLink feat : mod.features()) {
                            if ("/sped/deadlines".equals(feat.href())) {
                                fallback.putIfAbsent(feat.href(), feat);
                                break;
                            }
                        }
                    }
                }
            }
            return List.copyOf(fallback.values());
        }

        private static List<NavLink> dedupReports(List<NavLink> links, boolean skipGenericHub) {
            Map<String, NavLink> out = new LinkedHashMap<>();
            for (NavLink link : links) {
                if (link == null || link.href() == null || link.href().isBlank()) {
                    continue;
                }
                if (skipGenericHub && "/reports".equals(link.href())) {
                    continue;
                }
                out.putIfAbsent(link.href(), link);
            }
            return List.copyOf(out.values());
        }
    }

    private static final NavigationView BASELINE = build(AccessCheck.ALL);
    private static final NavigationView MTSS_STANDALONE_BASELINE = buildMtssStandalone(AccessCheck.ALL);

    private final HomeReachService reachService;
    private final PortalAccessService portalAccess;
    private final UiShellCache cache;
    private final LmsFederationService federationService;

    public ShellNavigation() {
        this((HomeReachService) null, null, null, null);
    }

    @Autowired
    public ShellNavigation(
            ObjectProvider<HomeReachService> reachServiceProvider,
            ObjectProvider<PortalAccessService> portalAccessProvider,
            ObjectProvider<UiShellCache> cacheProvider,
            ObjectProvider<LmsFederationService> federationServiceProvider) {
        this(
                reachServiceProvider != null ? reachServiceProvider.getIfAvailable() : null,
                portalAccessProvider != null
                        ? portalAccessProvider.getIfAvailable(PortalAccessService::new)
                        : new PortalAccessService(),
                cacheProvider != null ? cacheProvider.getIfAvailable() : null,
                federationServiceProvider != null ? federationServiceProvider.getIfAvailable() : null);
    }

    public ShellNavigation(
            ObjectProvider<HomeReachService> reachServiceProvider,
            ObjectProvider<PortalAccessService> portalAccessProvider,
            ObjectProvider<UiShellCache> cacheProvider) {
        this(reachServiceProvider, portalAccessProvider, cacheProvider, null);
    }

    public ShellNavigation(
            ObjectProvider<HomeReachService> reachServiceProvider,
            ObjectProvider<PortalAccessService> portalAccessProvider) {
        this(reachServiceProvider, portalAccessProvider, null, null);
    }

    public ShellNavigation(ObjectProvider<HomeReachService> reachServiceProvider) {
        this(reachServiceProvider != null ? reachServiceProvider.getIfAvailable() : null, new PortalAccessService(), null, null);
    }

    public ShellNavigation(HomeReachService reachService) {
        this(reachService, new PortalAccessService(), null, null);
    }

    public ShellNavigation(HomeReachService reachService, PortalAccessService portalAccess) {
        this(reachService, portalAccess, null, null);
    }

    public ShellNavigation(HomeReachService reachService, PortalAccessService portalAccess, UiShellCache cache) {
        this(reachService, portalAccess, cache, null);
    }

    public ShellNavigation(
            HomeReachService reachService,
            PortalAccessService portalAccess,
            UiShellCache cache,
            LmsFederationService federationService) {
        this.reachService = reachService;
        this.portalAccess = portalAccess;
        this.cache = cache;
        this.federationService = federationService;
    }

    /** Full baseline navigation used only when unauthenticated or when no role service is wired in a minimal test. */
    public static NavigationView baseline() {
        return BASELINE;
    }

    /** Full baseline navigation for Hydrogen MTSS Standalone edition ({@code V097}). */
    public static NavigationView mtssStandaloneBaseline() {
        return MTSS_STANDALONE_BASELINE;
    }

    /** Computes the permission-filtered navigation for {@code userId}, falling back to {@link #baseline()} if unavailable. */
    public NavigationView forUser(DataSource ds, Long userId) {
        if (ds == null || userId == null || userId <= 0 || reachService == null) {
            return BASELINE;
        }
        try {
            String tenantSlug = UiShellCache.currentTenantKey();
            if (cache != null && tenantSlug != null) {
                return cache.getOrLoadNavigation(tenantSlug, userId, () -> computeForUser(ds, userId));
            }
            return computeForUser(ds, userId);
        } catch (RuntimeException e) {
            log.debug("Falling back to baseline shell navigation for user {}: {}", userId, e.getMessage());
            return BASELINE;
        }
    }

    /**
     * Computes the permission-filtered navigation for {@code userId} and further filters every area, module,
     * link, workspace, and District Admin sidebar item by {@code activeModules} (fail-closed zero-leakage).
     */
    public NavigationView forUser(DataSource ds, Long userId, Set<String> activeModules) {
        NavigationView raw = forUser(ds, userId);
        return filterByActiveModules(raw, activeModules);
    }

    /**
     * Filters a permission-resolved {@link NavigationView} to include only links, modules, areas, workspaces,
     * and District Admin items backed by {@code activeModules}. Empty modules, areas, and admin groups are dropped.
     */
    public static NavigationView filterByActiveModules(NavigationView raw, Set<String> activeModules) {
        if (raw == null || activeModules == null) {
            return raw;
        }
        Set<String> active = new LinkedHashSet<>();
        for (String key : activeModules) {
            if (key != null && !key.isBlank()) {
                active.add(key.trim().toLowerCase(Locale.ROOT));
            }
        }
        if (active.containsAll(ModuleCatalog.ALL_MODULE_KEYS)) {
            return raw;
        }

        boolean coreSisActive = active.contains(ModuleCatalog.CORE_SIS);
        boolean anyKioskActive = hasAnyKioskModule(active);

        List<NavArea> filteredAreas = new ArrayList<>();
        List<NavModule> filteredAllModules = new ArrayList<>();
        for (NavArea area : raw.areas()) {
            List<NavModule> survivingModules = new ArrayList<>();
            for (NavModule mod : area.modules()) {
                NavModule kept = filterNavModule(mod, active, coreSisActive, anyKioskActive);
                if (kept != null) {
                    survivingModules.add(kept);
                }
            }
            if (!survivingModules.isEmpty()) {
                filteredAreas.add(new NavArea(area.id(), area.label(), area.icon(), List.copyOf(survivingModules)));
                filteredAllModules.addAll(survivingModules);
            }
        }

        List<WorkspaceItem> filteredWorkspaces = new ArrayList<>();
        for (WorkspaceItem ws : raw.workspaces()) {
            if (ws != null && isHrefActive(ws.href(), active, coreSisActive, anyKioskActive)) {
                filteredWorkspaces.add(ws);
            }
        }

        List<AdminNavGroup> filteredAdminNav = new ArrayList<>();
        for (AdminNavGroup group : raw.districtAdminNav()) {
            List<AdminNavItem> survivingItems = new ArrayList<>();
            for (AdminNavItem item : group.items()) {
                if (item != null && isAdminItemActive(item, active, coreSisActive, anyKioskActive)) {
                    survivingItems.add(item);
                }
            }
            if (!survivingItems.isEmpty()) {
                filteredAdminNav.add(new AdminNavGroup(group.id(), group.heading(), List.copyOf(survivingItems)));
            }
        }

        boolean canViewReports = raw.canViewReports() && active.contains(ModuleCatalog.DATA_WORKSPACE);
        boolean canViewOutreach = raw.canViewOutreach() && active.contains(ModuleCatalog.OUTREACH);
        boolean canCreateAiReport = raw.canCreateAiReport() && active.contains(ModuleCatalog.AI_ASSISTANT);
        boolean hasLmsFederation = raw.hasLmsFederation() && active.contains(ModuleCatalog.INTEGRATIONS);

        return new NavigationView(
                List.copyOf(filteredAreas),
                List.copyOf(filteredAllModules),
                List.copyOf(filteredWorkspaces),
                canViewReports,
                canViewOutreach,
                raw.canManageDistrictSettings(),
                canCreateAiReport,
                hasLmsFederation,
                List.copyOf(filteredAdminNav));
    }

    private static NavModule filterNavModule(
            NavModule mod, Set<String> active, boolean coreSisActive, boolean anyKioskActive) {
        if (mod == null) {
            return null;
        }
        boolean ownHrefActive = isHrefActive(mod.href(), active, coreSisActive, anyKioskActive);
        List<NavLink> features = filterNavLinks(mod.features(), active, coreSisActive, anyKioskActive);
        List<NavLink> reports = filterNavLinks(mod.reports(), active, coreSisActive, anyKioskActive);
        List<NavLink> codes = filterNavLinks(mod.codes(), active, coreSisActive, anyKioskActive);
        List<NavLink> settings = filterNavLinks(mod.settings(), active, coreSisActive, anyKioskActive);
        List<NavLink> utilities = filterNavLinks(mod.utilities(), active, coreSisActive, anyKioskActive);
        List<NavLink> kiosks = filterNavLinks(mod.kiosks(), active, coreSisActive, anyKioskActive);

        boolean hasRemainingLinks = !features.isEmpty()
                || !reports.isEmpty()
                || !codes.isEmpty()
                || !settings.isEmpty()
                || !utilities.isEmpty()
                || !kiosks.isEmpty();

        if (!ownHrefActive && !hasRemainingLinks) {
            return null;
        }
        String effectiveHref = ownHrefActive ? mod.href() : firstSurvivingHref(features, settings, reports, codes, utilities, kiosks);
        if (effectiveHref == null) {
            return null;
        }
        return new NavModule(
                mod.id(),
                mod.label(),
                mod.area(),
                effectiveHref,
                mod.icon(),
                features,
                reports,
                codes,
                settings,
                utilities,
                kiosks);
    }

    @SafeVarargs
    private static String firstSurvivingHref(List<NavLink>... lists) {
        for (List<NavLink> list : lists) {
            for (NavLink link : list) {
                if (link != null && link.href() != null && !link.href().isBlank()) {
                    return link.href();
                }
            }
        }
        return null;
    }

    private static List<NavLink> filterNavLinks(
            List<NavLink> links, Set<String> active, boolean coreSisActive, boolean anyKioskActive) {
        if (links == null || links.isEmpty()) {
            return List.of();
        }
        List<NavLink> out = new ArrayList<>(links.size());
        for (NavLink link : links) {
            if (link != null && isHrefActive(link.href(), active, coreSisActive, anyKioskActive)) {
                out.add(link);
            }
        }
        return List.copyOf(out);
    }

    private static boolean isAdminItemActive(
            AdminNavItem item, Set<String> active, boolean coreSisActive, boolean anyKioskActive) {
        String id = item.id() == null ? "" : item.id().trim().toLowerCase(Locale.ROOT);
        if (ALWAYS_KEPT_ADMIN_IDS.contains(id)) {
            return true;
        }
        if ("kiosks".equals(id)) {
            return anyKioskActive;
        }
        if (!coreSisActive && CORE_SIS_ONLY_ADMIN_IDS.contains(id)) {
            return false;
        }
        return isHrefActive(item.href(), active, coreSisActive, anyKioskActive);
    }

    private static boolean isHrefActive(
            String rawHref, Set<String> active, boolean coreSisActive, boolean anyKioskActive) {
        if (rawHref == null || rawHref.isBlank()) {
            return true;
        }
        String trimmed = rawHref.trim();
        String query = "";
        int hashIdx = trimmed.indexOf('#');
        if (hashIdx >= 0) {
            trimmed = trimmed.substring(0, hashIdx);
        }
        int qIdx = trimmed.indexOf('?');
        if (qIdx >= 0) {
            query = trimmed.substring(qIdx + 1).toLowerCase(Locale.ROOT);
            trimmed = trimmed.substring(0, qIdx);
        }
        String lower = trimmed.toLowerCase(Locale.ROOT);

        // Always keep Host SIS Sync for crossover districts
        if (matchesNavPrefix(lower, "/district/mtss-sync")) {
            return true;
        }
        if (matchesNavPrefix(lower, "/mtss/sync")) {
            if (!coreSisActive) {
                return active.contains(ModuleCatalog.MTSS)
                        || active.contains(ModuleCatalog.INTEGRATIONS)
                        || hasAnyStudentFacingModule(active);
            }
            return active.contains(ModuleCatalog.MTSS);
        }

        // Kiosk management stays visible whenever any kiosk-capable module is active
        if (matchesNavPrefix(lower, "/district/kiosks")) {
            return anyKioskActive;
        }

        // Core-SIS-only district admin & state/academic setup paths
        if (matchesNavPrefix(lower, "/district/calendar")
                || matchesNavPrefix(lower, "/district/attendance-codes")
                || matchesNavPrefix(lower, "/district/grading-setup")
                || matchesNavPrefix(lower, "/admin/midatahub")
                || matchesNavPrefix(lower, "/midatahub")
                || matchesNavPrefix(lower, "/state-reporting")) {
            return coreSisActive;
        }
        if (matchesNavPrefix(lower, "/district/standards")) {
            return coreSisActive && active.contains(ModuleCatalog.STANDARDS);
        }

        // Module-owned /district/* and controller route aliases not listed in ModuleCatalog.ROUTE_RULES
        if (matchesNavPrefix(lower, "/district/communications") || matchesNavPrefix(lower, "/messages")) {
            return active.contains(ModuleCatalog.OUTREACH);
        }
        if (matchesNavPrefix(lower, "/district/ai-settings")) {
            return active.contains(ModuleCatalog.AI_ASSISTANT);
        }
        if (matchesNavPrefix(lower, "/district/settings/lms-federation")) {
            return active.contains(ModuleCatalog.INTEGRATIONS);
        }
        if (matchesNavPrefix(lower, "/data")) {
            return active.contains(ModuleCatalog.DATA_WORKSPACE);
        }
        if (matchesNavPrefix(lower, "/pre-enrollment") || matchesNavPrefix(lower, "/admissions/lottery")) {
            return active.contains(ModuleCatalog.FORMS);
        }
        if ("/reports".equals(lower) && query.contains("area=attendance")) {
            return coreSisActive && active.contains(ModuleCatalog.DATA_WORKSPACE);
        }

        String required = ModuleCatalog.requiredModuleForPath(rawHref);
        return required == null || active.contains(required);
    }

    private static boolean hasAnyKioskModule(Set<String> active) {
        for (String key : KIOSK_MODULES) {
            if (active.contains(key)) {
                return true;
            }
        }
        return false;
    }

    private static boolean hasAnyStudentFacingModule(Set<String> active) {
        for (ModuleCatalog.ModuleDefinition def : ModuleCatalog.MODULES) {
            if (def.studentFacing() && active.contains(def.key())) {
                return true;
            }
        }
        return false;
    }

    private static boolean matchesNavPrefix(String lowerPath, String prefix) {
        return lowerPath.equals(prefix) || lowerPath.startsWith(prefix + "/");
    }

    /**
     * Computes the permission-filtered 5-area MTSS Standalone navigation for {@code userId}, falling back to
     * {@link #mtssStandaloneBaseline()} if unavailable.
     */
    public NavigationView forUserMtssStandalone(DataSource ds, Long userId) {
        if (ds == null || userId == null || userId <= 0 || reachService == null) {
            return MTSS_STANDALONE_BASELINE;
        }
        try {
            String tenantSlug = UiShellCache.currentTenantKey();
            if (cache != null && tenantSlug != null) {
                return cache.getOrLoadNavigation(tenantSlug, userId, () -> computeForUserMtssStandalone(ds, userId));
            }
            return computeForUserMtssStandalone(ds, userId);
        } catch (RuntimeException e) {
            log.debug("Falling back to MTSS standalone baseline navigation for user {}: {}", userId, e.getMessage());
            return MTSS_STANDALONE_BASELINE;
        }
    }

    private NavigationView computeForUser(DataSource ds, long userId) {
        HomeReach reach = reachService.reachOf(ds, userId);
        boolean hasPortalAccess = checkPortalAccess(ds, userId);
        boolean hasLmsFederation = checkLmsFederation(ds);
        return forReach(reach, hasPortalAccess, hasLmsFederation);
    }

    private NavigationView computeForUserMtssStandalone(DataSource ds, long userId) {
        HomeReach reach = reachService.reachOf(ds, userId);
        boolean hasPortalAccess = checkPortalAccess(ds, userId);
        return forReachMtssStandalone(reach, hasPortalAccess);
    }

    /** Computes the permission-filtered navigation from an already-loaded {@link HomeReach}. */
    public NavigationView forReach(HomeReach reach) {
        return forReach(reach, false, false);
    }

    /** Computes the permission-filtered navigation from an already-loaded {@link HomeReach} and portal eligibility. */
    public NavigationView forReach(HomeReach reach, boolean hasPortalAccess) {
        return forReach(reach, hasPortalAccess, false);
    }

    /** Computes the permission-filtered navigation from an already-loaded {@link HomeReach}, portal eligibility, and LMS federation status. */
    public NavigationView forReach(HomeReach reach, boolean hasPortalAccess, boolean hasLmsFederation) {
        if (reach == null) {
            return BASELINE;
        }
        return build(AccessCheck.fromReach(reach, hasPortalAccess, hasLmsFederation));
    }

    /** Computes the permission-filtered 5-area MTSS Standalone navigation from an already-loaded {@link HomeReach}. */
    public NavigationView forReachMtssStandalone(HomeReach reach) {
        return forReachMtssStandalone(reach, false);
    }

    /** Computes the permission-filtered 5-area MTSS Standalone navigation from an already-loaded {@link HomeReach} and portal eligibility. */
    public NavigationView forReachMtssStandalone(HomeReach reach, boolean hasPortalAccess) {
        if (reach == null) {
            return MTSS_STANDALONE_BASELINE;
        }
        return buildMtssStandalone(AccessCheck.fromReach(reach, hasPortalAccess, false));
    }

    public boolean canManageDistrictSettings(DataSource ds, long userId) {
        if (ds == null || userId <= 0 || reachService == null) {
            return false;
        }
        HomeReach reach = reachService.reachOf(ds, userId);
        return reach.hasPermission("district.settings") || reach.hasPermission("roles.edit");
    }

    private boolean checkPortalAccess(DataSource ds, long userId) {
        if (ds == null || userId <= 0 || portalAccess == null) {
            return false;
        }
        try {
            return portalAccess.resolvePortalHome(ds, userId).hasAccess();
        } catch (RuntimeException e) {
            log.debug("Portal access check failed closed for user {}: {}", userId, e.getMessage());
            return false;
        }
    }

    private boolean checkLmsFederation(DataSource ds) {
        if (ds == null || federationService == null) {
            return false;
        }
        try {
            LmsFederationModels.FederationSettingsView settings = federationService.loadSettings(ds);
            return settings.enabled()
                    && settings.hasSharedSecret()
                    && settings.lmsBaseUrl() != null
                    && !settings.lmsBaseUrl().isBlank();
        } catch (RuntimeException e) {
            log.debug("LMS federation workspace check failed closed: {}", e.getMessage());
            return false;
        }
    }

    private static NavigationView build(AccessCheck a) {
        boolean hasStabilityLiaison = !a.isBaseline()
                && a.any("special_programs.mckinney_vento_liaison", "special_programs.foster_care_liaison");
        boolean hasNonLiaisonWork = a.isTeaching() || a.any(
                "students.edit_details", "students.action_center", "attendance.desk", "attendance.desk_school_wide",
                "gradebook.cover", "sections.view_any", "standards.grade_cover",
                "report_cards.desk", "report_cards.publish", "transcripts.desk",
                "substitutes.desk", "scheduling.view", "scheduling.edit_master",
                "transportation.desk", "transportation.dismissal_desk", "assets.desk", "assets.kiosk_scan",
                "sped.desk", "sped.view_plans", "sped.manage_iep", "sped.manage_504",
                "sped.referrals_manage", "sped.evaluations_manage", "sped.mdr_manage",
                "sped.service_delivery", "sped.service_cosign", "sped.progress_manage",
                "sped.progress_publish", "sped.medicaid_billing", "sped.settings_manage",
                "special_programs.el_manage", "special_programs.gifted_title_i",
                "health.desk", "counseling.desk", "outreach.use",
                "cafeteria.desk", "cafeteria.pos_operate", "cafeteria.accounts_view", "cafeteria.claims_and_gl",
                "cafeteria.eligibility_view_confidential", "cafeteria.eligibility_manage", "cafeteria.cep_audit",
                "cafeteria.settings_manage", "cafeteria.menus_manage", "cafeteria.pos_void_adjust",
                "fees.desk", "integrations.hub", "integrations.lms_federation_manage",
                "integrations.midatahub_manage", "integrations.midatahub_snackpack_view",
                "roles.edit", "district.settings", "staff.manage", "security.sso_providers_manage",
                "security.zero_trust_view", "security.zero_trust_manage",
                "calendar.view", "calendar.manage", "academics.grading_setup", "academics.attendance_codes",
                "staff.directory_view", "staff.credentials_manage", "portals.invitations_manage",
                "portals.student_accounts_manage", "attendance.bulk_entry", "attendance.truancy_manage",
                "gradebook.power_tools", "attendance.seating_charts",
                "comms.view", "comms.post", "comms.hub_manage", "comms.groups_manage", "comms.urgent_override",
                "district.onboarding_manage",
                "district.backups_manage", "printing.mail_merge",
                "consortium.manage",
                "state_reporting.cepi_view", "state_reporting.cepi_manage", "state_reporting.cepi_certify",
                "attendance.count_day_audit", "attendance.count_day_certify", "attendance.count_day_attest",
                "registrar.rollover", "registrar.records_transfer", "registrar.residency_review",
                "registrar.merge", "students.photos_manage",
                "assessments.view", "assessments.manage",
                "academics.honor_roll", "academics.graduation_audit", "academics.course_requests_portal",
                "hallpass.issue", "hallpass.monitor", "hallpass.manage_destinations",
                "hallpass.encounter_guards", "hallpass.freeze_campus",
                "home.briefing_view", "home.briefing_nudge", "attendance.elementary_rollcall",
                "conferences.view", "conferences.manage", "conferences.interpreter_queue",
                "lockers.view", "lockers.manage", "parking.view", "parking.manage",
                "messaging.use", "messaging.manage", "messaging.digest_manage",
                "forms.manage", "forms.track", "forms.remind",
                "pbis.award", "pbis.manage",
                "crdc.view", "crdc.manage",
                "athletics.manage", "athletics.coach_sheet", "athletics.clearances_verify",
                "rollover.financial", "scheduling.flex_win",
                "lottery.manage", "lottery.audit", "district.migration_cutover_manage",
                "campus.signage_manage", "district.kiosks_manage");
        boolean stabilityLiaisonOnly = hasStabilityLiaison && !hasNonLiaisonWork;
        if (stabilityLiaisonOnly) {
            NavModule stabilityMod = new NavModule(
                    "stability",
                    "Stability Liaison",
                    "Support",
                    "/special-programs/stability",
                    "lock",
                    List.of(new NavLink("Sealed Liaison Console", "/special-programs/stability")),
                    List.of(),
                    List.of(),
                    List.of(),
                    List.of());
            NavArea supportArea = new NavArea("support", "Support", "support", List.of(stabilityMod));
            List<WorkspaceItem> liaisonWorkspaces = List.of(
                    new WorkspaceItem("stability", "Stability Liaison", "/special-programs/stability", "lock"));
            return new NavigationView(
                    List.of(supportArea),
                    List.of(stabilityMod),
                    liaisonWorkspaces,
                    false,
                    false,
                    false,
                    false);
        }

        List<NavArea> areas = new ArrayList<>(11);
        List<NavModule> allModules = new ArrayList<>();

        // ---- 1. Daily ----
        var terms = UiShellContext.terminology();
        List<NavModule> daily = new ArrayList<>();
        daily.add(new NavModule(
                "home", "Home", "Daily", "/home", "apps",
                List.of(link("Workspace", "Home", "/home")),
                List.of(),
                List.of(),
                List.of(),
                List.of()));

        if (a.any("home.briefing_view", "home.briefing_nudge")) {
            daily.add(new NavModule(
                    "morning_briefing", "Morning Briefing", "Daily", "/home/briefing", "fact_check",
                    List.of(link("Workspace", "Morning Briefing", "/home/briefing")),
                    List.of(),
                    List.of(),
                    List.of(),
                    List.of()));
        }

        if (a.any("students.action_center")) {
            daily.add(new NavModule(
                    "student_action_center", "Student Action Center", "Daily", "/students/action-center", "bolt",
                    List.of(link("Workspace", "Student Action Center", "/students/action-center")),
                    List.of(),
                    List.of(),
                    List.of(),
                    List.of()));
        }

        if (a.isTeaching() || a.any("gradebook.cover", "sections.view_any", "attendance.desk")) {
            daily.add(new NavModule(
                    "classes", "My Classes", "Daily", "/classes", "school",
                    List.of(link("Workspace", "My Classes", "/classes")),
                    List.of(),
                    List.of(),
                    List.of(),
                    List.of()));
        }

        if (a.any("attendance.desk", "attendance.desk_school_wide",
                "attendance.bulk_entry", "attendance.truancy_manage")) {
            List<NavLink> feats = new ArrayList<>();
            if (a.any("attendance.desk", "attendance.desk_school_wide")) {
                feats.add(link("Attendance + Coverage", "Daily Attendance", "/attendance/clerk"));
            } else if (a.any("attendance.bulk_entry")) {
                feats.add(link("Attendance + Coverage", "Bulk Attendance Entry", "/attendance/clerk/bulk"));
            } else if (a.any("attendance.truancy_manage")) {
                feats.add(link("Attendance + Coverage", "Truancy + Chronic Absence", "/attendance/truancy"));
            }
            List<NavLink> codes = a.any("academics.attendance_codes", "district.settings")
                    ? List.of(new NavLink("Attendance Codes", "/district/attendance-codes"))
                    : List.of();
            String primaryHref = !feats.isEmpty() ? feats.getFirst().href() : "/attendance/clerk";
            daily.add(new NavModule(
                    "attendance", "Attendance", "Daily", primaryHref, "event_available",
                    List.copyOf(feats),
                    a.any("data.query", "attendance.count_day_year_round")
                            ? List.of(new NavLink("Attendance Reports", "/reports?area=attendance"))
                            : List.of(),
                    codes, List.of(), List.of()));
        }

        if (a.any("substitutes.desk", "substitutes.assign_coverage", "substitutes.issue_pass",
                "substitutes.import", "substitutes.settings")) {
            List<NavLink> feats = new ArrayList<>();
            feats.add(link("Attendance + Coverage", "Sub Coverage", "/substitutes"));
            List<NavLink> reports = new ArrayList<>();
            if (a.any("substitutes.desk", "substitutes.settings", "substitutes.import")) {
                reports.add(new NavLink("Substitute Payroll", "/substitutes/payroll"));
            }
            List<NavLink> utilities = new ArrayList<>();
            if (a.any("substitutes.import", "substitutes.desk")) {
                utilities.add(new NavLink("Import Absences", "/substitutes/import"));
            }
            daily.add(new NavModule(
                    "substitutes", "Substitutes", "Daily", "/substitutes", "supervisor_account",
                    List.copyOf(feats), List.copyOf(reports), List.of(), List.of(), List.copyOf(utilities)));
        }

        if (a.any("hallpass.issue", "hallpass.monitor", "hallpass.manage_destinations",
                "hallpass.encounter_guards", "hallpass.freeze_campus")) {
            List<NavLink> feats = new ArrayList<>();
            if (a.any("hallpass.issue", "hallpass.monitor", "hallpass.freeze_campus")) {
                feats.add(link("Attendance + Coverage", "Hall Pass", "/hall-pass"));
            }
            List<NavLink> settings = new ArrayList<>();
            if (a.any("hallpass.manage_destinations")) {
                settings.add(new NavLink("Hall Pass Destinations", "/hall-pass/destinations"));
            }
            if (a.any("hallpass.encounter_guards")) {
                settings.add(new NavLink("Encounter Guards", "/hall-pass/guards"));
            }
            List<NavLink> kiosks = a.any("hallpass.issue", "hallpass.monitor")
                    ? List.of(new NavLink("Hall Pass Kiosk", "/hall-pass/kiosk"))
                    : List.of();
            String primaryHref = !feats.isEmpty()
                    ? feats.getFirst().href()
                    : (!settings.isEmpty() ? settings.getFirst().href() : "/hall-pass");
            daily.add(new NavModule(
                    "hall_pass", "Hall Pass", "Daily", primaryHref, "badge",
                    List.copyOf(feats), List.of(), List.of(), List.copyOf(settings), List.of(), kiosks));
        }

        addArea(areas, allModules, "daily", "Daily", "apps", daily);

        // ---- 2. Learning (Unified LMS Federation) ----
        if (a.hasLmsFederation()) {
            List<NavModule> learning = new ArrayList<>();
            learning.add(new NavModule(
                    "lms", "Learning (LMS)", "Learning", "/federation/lms-launch?next=/lms/", "menu_book",
                    List.of(link("Courses + Classroom", "Learning Home", "/federation/lms-launch?next=/lms/")),
                    List.of(),
                    List.of(),
                    List.of(),
                    List.of()));
            learning.add(new NavModule(
                    "courses", "Courses", "Learning", "/federation/lms-launch?next=/lms/courses", "menu_book",
                    List.of(
                            link("Courses + Classroom", "Course Catalog", "/federation/lms-launch?next=/lms/courses"),
                            link("Courses + Classroom", "Adaptive Warm-Up", "/federation/lms-launch?next=/lms/warm-up")),
                    List.of(),
                    List.of(),
                    List.of(new NavLink("Reading Tools + Display", "/federation/lms-launch?next=/lms/settings/reading")),
                    List.of()));
            if (a.isTeaching() || a.any("gradebook.cover", "sections.view_any", "students.menu", "district.settings", "attendance.desk")) {
                learning.add(new NavModule(
                        "lms_action_center", "LMS Action Center", "Learning",
                        "/federation/lms-launch?next=/lms/students/action-center", "bolt",
                        List.of(
                                link("Courses + Classroom", "LMS Action Center", "/federation/lms-launch?next=/lms/students/action-center"),
                                link("Courses + Classroom", "Live Classroom Grid", "/federation/lms-launch?next=/lms/live"),
                                link("Courses + Classroom", "Focus Triage", "/federation/lms-launch?next=/lms/alerts/triage")),
                        List.of(),
                        List.of(),
                        List.of(),
                        List.of()));
                learning.add(new NavModule(
                        "lms_messages", "Messages + Announcements", "Learning",
                        "/federation/lms-launch?next=/lms/messages", "mail",
                        List.of(link("Grading + Comms", "Messages + Announcements", "/federation/lms-launch?next=/lms/messages")),
                        List.of(),
                        List.of(),
                        List.of(),
                        List.of()));
                learning.add(new NavModule(
                        "grading_studio", "Grading Studio", "Learning", "/federation/lms-launch?next=/lms/grading", "grading",
                        List.of(
                                link("Grading + Comms", "Grading Studio", "/federation/lms-launch?next=/lms/grading"),
                                link("Grading + Comms", "Course Authoring Studio", "/federation/lms-launch?next=/lms/authoring/courses")),
                        List.of(
                                new NavLink("Two-Way Interactions", "/federation/lms-launch?next=/lms/reports/two-way"),
                                new NavLink("Count Day Snapshot", "/federation/lms-launch?next=/lms/reports/count-day")),
                        List.of(),
                        List.of(new NavLink("Staff AI Chat", "/federation/lms-launch?next=/lms/ai")),
                        List.of()));
            }
            if (a.any("district.settings", "integrations.lms_federation_manage", "roles.edit")) {
                learning.add(new NavModule(
                        "lms_admin", "LMS Administration", "Learning", "/federation/lms-launch?next=/lms/admin/settings", "admin_panel_settings",
                        List.of(link("Grading + Comms", "Family Portal Manager", "/federation/lms-launch?next=/lms/family-manager")),
                        List.of(new NavLink("Learning Access Audit", "/federation/lms-launch?next=/lms/reports/access-log")),
                        List.of(),
                        List.of(new NavLink("LMS Settings + Admin", "/federation/lms-launch?next=/lms/admin/settings")),
                        List.of(new NavLink("App Studio (.xapp)", "/federation/lms-launch?next=/lms/apps/studio")),
                        List.of(
                                new NavLink("Classroom Stations", "/federation/lms-launch?next=/lms/kiosks"),
                                new NavLink("Station Sign-In", "/federation/lms-launch?next=/lms/quick-sign-in"))));
            }
            addArea(areas, allModules, "learning", "Learning", "menu_book", learning);
        }

        // ---- 3. Students + Enrollment ----
        List<NavModule> enrollment = new ArrayList<>();
        if (a.any("students.menu", "students.edit_details", "students.action_center", "printing.mail_merge") || a.hasOfficeAccess()) {
            List<NavLink> feats = new ArrayList<>();
            feats.add(link("Students", "Student Directory", "/students"));
            if (a.any("students.edit_details")) {
                feats.add(link("Students", "Enroll New Student", "/students/new"));
            }
            List<NavLink> codes = new ArrayList<>();
            if (a.any("district.settings")) {
                codes.add(new NavLink("Custom Fields", "/district/custom-fields"));
            }
            List<NavLink> reports = new ArrayList<>();
            if (a.any("data.query")) {
                reports.add(new NavLink("Enrollment Counts", "/reports?area=enrollment"));
            }
            reports.add(new NavLink("Print Center", "/printing"));
            enrollment.add(new NavModule(
                    "students", "Students", "Students + Enrollment", "/students", "groups",
                    List.copyOf(feats),
                    List.copyOf(reports),
                    List.copyOf(codes), List.of(), List.of()));
        }

        if (a.any("students.edit_details", "enrollment_codes.record", "district.settings")) {
            enrollment.add(new NavModule(
                    "pre-enrollment", "Pre-Enrollment", "Students + Enrollment", "/pre-enrollment", "person_add",
                    List.of(link("Admissions", "Online Registration", "/pre-enrollment")),
                    List.of(), List.of(), List.of(), List.of()));
        }

        if (a.any("lottery.manage", "lottery.audit")) {
            enrollment.add(new NavModule(
                    "lottery", "Admissions Lottery", "Students + Enrollment", "/admissions/lottery", "verified",
                    List.of(link("Admissions", "Admissions Lottery", "/admissions/lottery")),
                    List.of(), List.of(), List.of(), List.of()));
        }

        if (a.any("registrar.rollover", "registrar.records_transfer", "registrar.residency_review",
                "registrar.merge", "students.photos_manage")) {
            List<NavLink> feats = new ArrayList<>();
            if (a.any("registrar.rollover")) {
                feats.add(link("Registrar", "Year-End Rollover", "/registrar/rollover"));
            }
            if (a.any("registrar.records_transfer")) {
                feats.add(link("Registrar", "Records Transfers", "/registrar/records-requests"));
            }
            if (a.any("registrar.residency_review")) {
                feats.add(link("Registrar", "Address Requests", "/registrar/residency-requests"));
            }
            if (a.any("registrar.merge")) {
                feats.add(link("Registrar", "Merge Duplicates", "/registrar/merge"));
            }
            if (a.any("students.photos_manage", "registrar.merge")) {
                feats.add(link("Registrar", "Bulk Student Photos", "/registrar/photos"));
            }
            String primaryHref = !feats.isEmpty() ? feats.getFirst().href() : "/registrar/rollover";
            enrollment.add(new NavModule(
                    "registrar", "Registrar", "Students + Enrollment", primaryHref, "how_to_reg",
                    List.copyOf(feats), List.of(), List.of(), List.of(), List.of()));
        }

        addArea(areas, allModules, "enrollment", "Students + Enrollment", "groups", enrollment);

        // ---- 4. Academics + Scheduling ----
        List<NavModule> academics = new ArrayList<>();
        if (a.isTeaching() || a.any("gradebook.cover", "sections.view_any", "standards.grade_cover", "district.settings")) {
            List<NavLink> feats = List.of(link("Grading + Assessment", "Gradebook", "/gradebook"));
            List<NavLink> settings = new ArrayList<>();
            if (a.any("standards.manage")) {
                settings.add(new NavLink("Standards Catalog", "/district/standards"));
            }
            if (a.any("academics.grading_setup", "district.settings")) {
                settings.add(new NavLink(terms.markingPeriodPlural() + " + Scales", "/district/grading-setup"));
            }
            academics.add(new NavModule(
                    "gradebook", "Gradebook", "Academics + Scheduling", "/gradebook", "grading",
                    feats, List.of(), List.of(), List.copyOf(settings), List.of()));
        }

        if (a.any("report_cards.desk", "report_cards.publish", "report_cards.configure", "transcripts.desk")) {
            List<NavLink> feats = List.of(link("Grading + Assessment", "Report Cards", "/report-cards"));
            academics.add(new NavModule(
                    "report-cards", "Report Cards", "Academics + Scheduling", "/report-cards", "description",
                    feats,
                    a.any("report_cards.bulk_print", "report_cards.desk")
                            ? List.of(new NavLink("Report Card Packets", "/report-cards/bulk-print"))
                            : List.of(),
                    List.of(), List.of(), List.of()));
        }

        if (a.any("assessments.view", "assessments.manage")) {
            academics.add(new NavModule(
                    "assessments", "Assessments", "Academics + Scheduling", "/assessments", "insights",
                    List.of(link("Grading + Assessment", "Assessments", "/assessments")),
                    List.of(), List.of(), List.of(), List.of()));
        }

        if (a.any("scheduling.view", "scheduling.edit_master", "scheduling.manage_courses")) {
            List<NavLink> feats = new ArrayList<>();
            feats.add(link("Scheduling", "Master Schedule", "/scheduling"));
            if (a.any("scheduling.flex_win")) {
                feats.add(link("Scheduling", "Flex/WIN", "/scheduling/flex-win"));
            }
            List<NavLink> codes = new ArrayList<>();
            if (a.any("scheduling.manage_courses")) {
                codes.add(new NavLink("Course Catalog", "/scheduling/builder/requests"));
            }
            academics.add(new NavModule(
                    "scheduling", "Scheduling", "Academics + Scheduling", "/scheduling", "calendar_month",
                    List.copyOf(feats), List.of(), List.copyOf(codes), List.of(), List.of()));
        }

        if (a.any("academics.honor_roll", "academics.graduation_audit", "academics.course_requests_portal")) {
            List<NavLink> feats = new ArrayList<>();
            if (a.any("academics.course_requests_portal")) {
                feats.add(link("Scheduling", "Course Requests", "/academics/course-requests"));
            }
            if (a.any("academics.honor_roll")) {
                feats.add(link("Records + Pathways", "Honor Roll + Rank", "/academics/honor-roll"));
            }
            if (a.any("academics.graduation_audit")) {
                feats.add(link("Records + Pathways", "Graduation Audit", "/academics/graduation-audit"));
                feats.add(link("Records + Pathways", "CTE + Virtual", "/academics/cte-virtual"));
            }
            String primaryHref = !feats.isEmpty() ? feats.getFirst().href() : "/academics/honor-roll";
            academics.add(new NavModule(
                    "academics", "Academics", "Academics + Scheduling", primaryHref, "emoji_events",
                    List.copyOf(feats), List.of(), List.of(), List.of(), List.of()));
        }

        addArea(areas, allModules, "academics", "Academics + Scheduling", "grading", academics);

        // ---- 5. Behavior + Support ----
        List<NavModule> support = new ArrayList<>();
        if (a.any("students.edit_details", "staff.manage", "district.settings")) {
            support.add(new NavModule(
                    "discipline", "Discipline", "Behavior + Support", "/discipline", "policy",
                    List.of(link("Behavior", "Discipline Console", "/discipline")),
                    List.of(),
                    List.of(),
                    List.of(new NavLink("Behavior Chips + Forms", "/discipline/settings")),
                    List.of()));
        }

        if (a.any("pbis.award", "pbis.manage")) {
            List<NavLink> reports = a.any("pbis.manage")
                    ? List.of(new NavLink("PBIS Equity", "/pbis/equity"))
                    : List.of();
            List<NavLink> settings = a.any("pbis.manage")
                    ? List.of(new NavLink("PBIS Settings", "/pbis/settings"))
                    : List.of();
            support.add(new NavModule(
                    "pbis", "PBIS", "Behavior + Support", "/pbis", "stars",
                    List.of(link("Behavior", "PBIS", "/pbis")),
                    reports, List.of(), settings, List.of()));
        }

        if (a.any("counseling.desk", "counseling.mtss_view", "counseling.edp_view", "counseling.ews_view")) {
            support.add(new NavModule(
                    "counseling", "Counseling", "Behavior + Support", "/counseling", "psychology",
                    List.of(link("Student Support", "Counseling + MTSS", "/counseling")),
                    List.of(), List.of(), List.of(), List.of()));
        }

        if (a.any("health.desk", "health.clinic_log", "health.immunizations", "health.mar")) {
            support.add(new NavModule(
                    "health", "Health", "Behavior + Support", "/health", "assignment_ind",
                    List.of(link("Student Support", "Health Clinic", "/health")),
                    List.of(), List.of(), List.of(), List.of()));
        }

        if (hasStabilityLiaison) {
            support.add(new NavModule(
                    "stability", "Stability Liaison", "Behavior + Support", "/special-programs/stability", "lock",
                    List.of(link("Student Support", "Sealed Liaison Console", "/special-programs/stability")),
                    List.of(), List.of(), List.of(), List.of()));
        }

        addArea(areas, allModules, "support", "Behavior + Support", "support", support);

        // ---- 6. Special Ed + Programs ----
        List<NavModule> sped = new ArrayList<>();
        if (a.any("sped.desk", "sped.view_plans", "sped.manage_iep", "sped.manage_504",
                "sped.referrals_manage", "sped.evaluations_manage", "sped.mdr_manage", "sped.settings_manage",
                "sped.service_delivery", "sped.service_cosign", "sped.progress_manage", "sped.progress_publish",
                "sped.medicaid_billing", "special_programs.el_manage", "special_programs.gifted_title_i")) {
            List<NavLink> feats = new ArrayList<>();
            if (a.any("sped.desk", "sped.view_plans", "sped.manage_iep", "sped.manage_504")) {
                feats.add(link("IEP + 504", "IEP + 504 Caseload", "/sped"));
                feats.add(link("IEP + 504", "Compliance Deadlines", "/sped/deadlines"));
            }
            if (a.any("sped.referrals_manage", "sped.evaluations_manage")) {
                feats.add(link("IEP + 504", "Referrals + Evaluations", "/sped/referrals"));
            }
            if (a.any("sped.mdr_manage")) {
                feats.add(link("IEP + 504", "MDR + Behavior", "/sped/mdr"));
            }
            if (a.any("sped.service_delivery")) {
                feats.add(link("Services + Progress", "Service Logs", "/sped/services"));
            }
            if (a.any("sped.service_cosign")) {
                feats.add(link("Services + Progress", "Clinical Co-Sign", "/sped/services/cosign"));
            }
            if (a.any("sped.progress_manage", "sped.progress_publish")) {
                feats.add(link("Services + Progress", "Progress Reports", "/sped/progress"));
            }
            if (a.any("sped.medicaid_billing")) {
                feats.add(link("Services + Progress", "Medicaid / SBS", "/sped/medicaid"));
            }
            if (a.any("special_programs.el_manage")) {
                feats.add(link("Special Programs", "English Learners + WIDA", "/special-programs/el"));
            }
            if (a.any("special_programs.gifted_title_i")) {
                feats.add(link("Special Programs", "Gifted ALP + Title I", "/special-programs/programs"));
            }
            List<NavLink> reports = new ArrayList<>();
            if (a.any("sped.view_plans", "sped.manage_iep", "sped.manage_504")) {
                reports.add(new NavLink("Accommodation Receipts Audit", "/sped/accommodations/audit"));
            }
            if (a.any("sped.accommodations_ack")) {
                reports.add(new NavLink("Accommodation Receipts", "/sped/accommodations/my-receipts"));
            }
            List<NavLink> settings = new ArrayList<>();
            if (a.any("sped.settings_manage")) {
                settings.add(new NavLink("Special Ed Settings", "/sped/settings"));
            }
            String primaryHref = !feats.isEmpty()
                    ? feats.getFirst().href()
                    : (!settings.isEmpty() ? settings.getFirst().href() : "/sped");
            sped.add(new NavModule(
                    "sped", "Special Ed", "Special Ed + Programs", primaryHref, "assignment_ind",
                    List.copyOf(feats), List.copyOf(reports), List.of(), List.copyOf(settings), List.of()));
        }

        addArea(areas, allModules, "sped", "Special Ed + Programs", "assignment_ind", sped);

        // ---- 7. Families + Comms ----
        List<NavModule> families = new ArrayList<>();
        if (a.any("comms.post", "comms.hub_manage", "comms.groups_manage", "outreach.use", "outreach.manage")) {
            List<NavLink> commsFeats = new ArrayList<>();
            if (a.any("comms.post", "comms.hub_manage", "outreach.use")) {
                commsFeats.add(link("Messaging + Forms", "Communications Hub", "/comms"));
            }
            if (a.any("comms.post", "comms.groups_manage", "comms.hub_manage", "outreach.use")) {
                commsFeats.add(link("Messaging + Forms", "Groups & Clubs", "/comms/groups"));
            }
            if (a.any("comms.hub_manage", "outreach.manage", "outreach.use")) {
                commsFeats.add(link("Messaging + Forms", "Reachability Radar", "/comms/reachability"));
            }
            if (!commsFeats.isEmpty()) {
                families.add(new NavModule(
                        "comms_hub", "Communications Hub", "Families + Comms", commsFeats.getFirst().href(), "campaign",
                        List.copyOf(commsFeats), List.of(), List.of(), List.of(), List.of()));
            }
        }

        if (a.any("messaging.use", "messaging.manage", "messaging.digest_manage")) {
            List<NavLink> reports = a.any("messaging.digest_manage")
                    ? List.of(new NavLink("Weekly Digests", "/messages/digests"))
                    : List.of();
            families.add(new NavModule(
                    "messages", "Messages", "Families + Comms", "/messages", "forum",
                    List.of(link("Messaging + Forms", "Messages", "/messages")),
                    reports, List.of(), List.of(), List.of()));
        }

        if (a.any("outreach.use", "outreach.manage", "outreach.district", "comms.view", "comms.hub_manage")) {
            List<NavLink> feats = new ArrayList<>();
            if (a.any("outreach.use", "outreach.manage", "outreach.district")) {
                feats.add(link("Messaging + Forms", "Family Outreach", "/outreach"));
            }
            List<NavLink> settings = new ArrayList<>();
            if (a.any("comms.view", "comms.hub_manage")) {
                settings.add(new NavLink("Email + Text Delivery", "/district/communications"));
            }
            String primaryHref = !feats.isEmpty() ? feats.getFirst().href() : "/district/communications";
            families.add(new NavModule(
                    "outreach", "Outreach", "Families + Comms", primaryHref, "campaign",
                    List.copyOf(feats), List.of(), List.of(), List.copyOf(settings), List.of()));
        }

        if (a.any("forms.manage", "forms.track", "forms.remind")) {
            families.add(new NavModule(
                    "digital_forms", "Digital Forms", "Families + Comms", "/forms", "assignment",
                    List.of(link("Messaging + Forms", "Digital Forms", "/forms")),
                    List.of(), List.of(), List.of(), List.of()));
        }

        if (a.any("conferences.view", "conferences.manage", "conferences.interpreter_queue")) {
            List<NavLink> feats = new ArrayList<>();
            if (a.any("conferences.view", "conferences.manage")) {
                feats.add(link("Conferences + Portals", "Conferences", "/conferences"));
            }
            if (a.any("conferences.interpreter_queue")) {
                feats.add(link("Conferences + Portals", "Interpreter Queue", "/conferences/interpreters"));
            }
            String primaryHref = !feats.isEmpty() ? feats.getFirst().href() : "/conferences";
            families.add(new NavModule(
                    "conferences", "Conferences", "Families + Comms", primaryHref, "event",
                    List.copyOf(feats), List.of(), List.of(), List.of(), List.of()));
        }

        if (a.any("portals.invitations_manage", "portals.student_accounts_manage")) {
            List<NavLink> feats = new ArrayList<>();
            if (a.any("portals.invitations_manage")) {
                feats.add(link("Conferences + Portals", "Parent Portal Access", "/portals/invitations"));
            }
            if (a.any("portals.student_accounts_manage", "portals.invitations_manage")) {
                feats.add(link("Conferences + Portals", "Student Portal Access", "/portals/invitations/students"));
            }
            String primaryHref = !feats.isEmpty() ? feats.getFirst().href() : "/portals/invitations";
            families.add(new NavModule(
                    "portals_access", "Portal Access", "Families + Comms", primaryHref, "family_restroom",
                    List.copyOf(feats), List.of(), List.of(), List.of(), List.of()));
        }

        addArea(areas, allModules, "families", "Families + Comms", "forum", families);

        // ---- 8. Campus + Finance ----
        List<NavModule> operations = new ArrayList<>();
        if (a.any("fees.desk", "fees.collect_desk", "fees.view_accounts", "fees.catalog_manage",
                "rollover.financial")) {
            List<NavLink> feats = new ArrayList<>();
            if (a.any("fees.desk", "fees.collect_desk", "fees.view_accounts", "fees.catalog_manage")) {
                feats.add(link("Finance", "Fees + Accounts", "/fees"));
            }
            if (a.any("rollover.financial")) {
                feats.add(link("Finance", "Financial Rollover", "/fees/rollover"));
            }
            String primaryHref = !feats.isEmpty() ? feats.getFirst().href() : "/fees";
            operations.add(new NavModule(
                    "fees", "Fees", "Campus + Finance", primaryHref, "payments",
                    List.copyOf(feats), List.of(), List.of(), List.of(), List.of()));
        }

        if (a.any("cafeteria.desk", "cafeteria.pos_operate", "cafeteria.accounts_view", "cafeteria.claims_and_gl",
                "cafeteria.eligibility_view_confidential", "cafeteria.eligibility_manage", "cafeteria.cep_audit",
                "cafeteria.settings_manage", "cafeteria.menus_manage", "cafeteria.pos_void_adjust")) {
            List<NavLink> feats = new ArrayList<>();
            feats.add(link("Cafeteria", "Cafeteria Home", "/cafeteria"));
            if (a.any("cafeteria.pos_operate")) {
                feats.add(link("Cafeteria", "Point Of Sale System", "/cafeteria/pos"));
            }
            if (a.any("cafeteria.accounts_view", "cafeteria.pos_operate", "cafeteria.pos_void_adjust")) {
                feats.add(link("Cafeteria", "Meal Accounts", "/cafeteria/accounts"));
                feats.add(link("Cafeteria", "Shifts", "/cafeteria/shifts"));
            }
            if (a.any("cafeteria.desk", "cafeteria.menus_manage", "cafeteria.pos_operate", "cafeteria.accounts_view")) {
                feats.add(link("Cafeteria", "Classroom Counts", "/cafeteria/classroom-counts"));
            }
            if (a.any("cafeteria.eligibility_view_confidential", "cafeteria.eligibility_manage")) {
                feats.add(link("Cafeteria", "Eligibility + Applications", "/cafeteria/eligibility"));
            }
            List<NavLink> reports = new ArrayList<>();
            if (a.any("cafeteria.claims_and_gl")) {
                reports.add(new NavLink("USDA Claims", "/cafeteria/claims"));
            }
            if (a.any("cafeteria.eligibility_view_confidential", "cafeteria.eligibility_manage")) {
                reports.add(new NavLink("Verification", "/cafeteria/eligibility/verification"));
                reports.add(new NavLink("Carryover", "/cafeteria/eligibility/carryover"));
            }
            if (a.any("cafeteria.cep_audit", "cafeteria.eligibility_view_confidential", "cafeteria.eligibility_manage")) {
                reports.add(new NavLink("CEP", "/cafeteria/eligibility/cep"));
            }
            List<NavLink> settings = a.any("cafeteria.settings_manage")
                    ? List.of(new NavLink("Cafeteria Settings", "/cafeteria/settings"))
                    : List.of();
            operations.add(new NavModule(
                    "cafeteria", "Cafeteria", "Campus + Finance", "/cafeteria", "shopping_bag",
                    List.copyOf(feats), List.copyOf(reports), List.of(), List.copyOf(settings), List.of()));
        }

        if (a.any("transportation.desk", "transportation.manage_routes", "transportation.driver_roster",
                "transportation.compliance")) {
            List<NavLink> feats = new ArrayList<>();
            if (a.any("transportation.desk", "transportation.manage_routes", "transportation.driver_roster")) {
                feats.add(link("Campus", "Transportation Routes", "/transportation"));
            }
            List<NavLink> reports = a.any("transportation.compliance")
                    ? List.of(new NavLink("Ridership Compliance", "/transportation?tab=compliance"))
                    : List.of();
            operations.add(new NavModule(
                    "transportation", "Transportation", "Campus + Finance", "/transportation", "route",
                    List.copyOf(feats), reports, List.of(), List.of(), List.of()));
        }

        if (a.any("assets.desk", "assets.catalog_manage", "assets.repairs_manage")) {
            List<NavLink> feats = List.of(link("Campus", "Devices + Chromebooks", "/assets"));
            operations.add(new NavModule(
                    "assets", "Assets", "Campus + Finance", "/assets", "devices",
                    feats, List.of(), List.of(), List.of(), List.of()));
        }

        if (a.any("athletics.manage", "athletics.coach_sheet", "athletics.clearances_verify")) {
            List<NavLink> reports = a.any("athletics.coach_sheet", "athletics.manage")
                    ? List.of(new NavLink("Coach Eligibility Sheet", "/athletics/coach-sheet"))
                    : List.of();
            operations.add(new NavModule(
                    "athletics", "Athletics", "Campus + Finance", "/athletics", "emoji_events",
                    List.of(link("Campus", "Athletics", "/athletics")),
                    reports, List.of(), List.of(), List.of()));
        }

        if (a.any("lockers.view", "lockers.manage")) {
            List<NavLink> feats = List.of(link("Campus", "Lockers", "/lockers"));
            List<NavLink> utilities = a.any("lockers.manage")
                    ? List.of(
                            new NavLink("Mass Locker Assignment", "/lockers/mass-assign"),
                            new NavLink("Combination Rotation", "/lockers/rotate"))
                    : List.of();
            operations.add(new NavModule(
                    "lockers", "Lockers", "Campus + Finance", "/lockers", "lock",
                    feats, List.of(), List.of(), List.of(), utilities));
        }

        if (a.any("parking.view", "parking.manage")) {
            List<NavLink> feats = List.of(link("Campus", "Parking", "/parking"));
            List<NavLink> settings = a.any("parking.manage")
                    ? List.of(new NavLink("Parking Lots", "/parking/lots"))
                    : List.of();
            operations.add(new NavModule(
                    "parking", "Parking", "Campus + Finance", "/parking", "badge",
                    feats, List.of(), List.of(), settings, List.of()));
        }

        if (a.any("campus.signage_manage", "district.kiosks_manage", "district.settings")) {
            operations.add(new NavModule(
                    "tv_signage", "TV Signage Studio", "Campus + Finance", "/signage", "devices",
                    List.of(link("Campus", "TV Signage Studio", "/signage")),
                    List.of(), List.of(), List.of(), List.of()));
        }

        addArea(areas, allModules, "operations", "Campus + Finance", "shopping_bag", operations);

        // ---- 9. State + Data ----
        List<NavModule> stateData = new ArrayList<>();
        if (a.any("data.query", "data.raw_tables", "data.share_district")) {
            List<NavLink> feats = new ArrayList<>();
            feats.add(link("Analytics", "Custom Reports + Queries", "/data"));
            if (a.any("data.query")) {
                feats.add(link("Analytics", "Visual Report Builder", "/reports/builder"));
            }
            stateData.add(new NavModule(
                    "data", "Data", "State + Data", "/data", "analytics",
                    List.copyOf(feats),
                    List.of(),
                    List.of(), List.of(), List.of()));
        }

        if (a.any("state_reporting.cepi_view", "state_reporting.cepi_manage", "district.settings")) {
            List<NavLink> cepiLinks = List.of(link("State + Federal", "CEPI State Reporting", "/state-reporting/cepi"));
            stateData.add(new NavModule(
                    "state_reporting", "State Reporting", "State + Data", "/state-reporting/cepi", "fact_check",
                    cepiLinks,
                    List.of(),
                    List.of(), List.of(), List.of()));
        }

        if (a.any("crdc.view", "crdc.manage")) {
            stateData.add(new NavModule(
                    "crdc", "CRDC", "State + Data", "/crdc", "fact_check",
                    List.of(link("State + Federal", "CRDC Reporting", "/crdc")),
                    List.of(),
                    List.of(), List.of(), List.of()));
        }

        if (a.isTeaching() || a.any("attendance.count_day_audit", "attendance.count_day_attest")) {
            List<NavLink> feats = new ArrayList<>();
            if (a.any("attendance.count_day_audit")) {
                feats.add(link("State + Federal", "Count Day Audit", "/attendance/count-day"));
            }
            if (a.isTeaching() || a.any("attendance.count_day_attest")) {
                feats.add(link("State + Federal", "Certify Count Day", "/attendance/count-day/my-attestations"));
            }
            String primaryHref = !feats.isEmpty() ? feats.getFirst().href() : "/attendance/count-day";
            stateData.add(new NavModule(
                    "count_day", "Count Day", "State + Data", primaryHref, "verified",
                    List.copyOf(feats), List.of(), List.of(), List.of(), List.of()));
        }

        addArea(areas, allModules, "state_data", "State + Data", "analytics", stateData);

        // ---- 10. District ----
        List<NavModule> district = new ArrayList<>();
        if (a.any("district.settings")) {
            List<NavLink> feats = new ArrayList<>();
            feats.add(link("Administration", "District Settings", "/district/settings"));
            List<NavLink> settings = new ArrayList<>();
            if (a.any("district.backups_manage", "district.settings")) {
                settings.add(new NavLink("Backups + DR Ops", "/district/operations/backups"));
            }
            if (a.any("integrations.lms_federation_manage")) {
                settings.add(new NavLink("LMS Federation", "/district/settings/lms-federation"));
            }
            settings.add(new NavLink("Appearance + Display", "/ui/appearance"));
            settings.add(new NavLink("District Onboarding", "/district/onboarding"));
            settings.add(new NavLink("Consortium Console", "/consortium"));
            List<NavLink> utilities = List.of(
                    new NavLink("Legacy Data Import", "/district/onboarding/import"));
            district.add(new NavModule(
                    "district_settings", "District Settings", "District", "/district/settings", "settings",
                    List.copyOf(feats), List.of(), List.of(), List.copyOf(settings), utilities));
        } else if (a.any("district.onboarding_manage")) {
            List<NavLink> settings = new ArrayList<>();
            if (a.any("district.backups_manage")) {
                settings.add(new NavLink("Backups + DR Ops", "/district/operations/backups"));
            }
            if (a.any("integrations.lms_federation_manage")) {
                settings.add(new NavLink("LMS Federation", "/district/settings/lms-federation"));
            }
            settings.add(new NavLink("District Onboarding", "/district/onboarding"));
            if (a.any("consortium.manage")) {
                settings.add(new NavLink("Consortium Console", "/consortium"));
            }
            district.add(new NavModule(
                    "district_onboarding", "District Onboarding", "District", "/district/onboarding", "fact_check",
                    List.of(),
                    List.of(),
                    List.of(),
                    List.copyOf(settings),
                    List.of(new NavLink("Legacy Data Import", "/district/onboarding/import"))));
        } else if (a.any("consortium.manage")) {
            List<NavLink> settings = new ArrayList<>();
            if (a.any("district.backups_manage")) {
                settings.add(new NavLink("Backups + DR Ops", "/district/operations/backups"));
            }
            if (a.any("integrations.lms_federation_manage")) {
                settings.add(new NavLink("LMS Federation", "/district/settings/lms-federation"));
            }
            settings.add(new NavLink("Consortium Console", "/consortium"));
            district.add(new NavModule(
                    "consortium", "Consortium Console", "District", "/consortium", "account_balance",
                    List.of(),
                    List.of(),
                    List.of(),
                    List.copyOf(settings),
                    List.of()));
        } else if (a.any("district.backups_manage")) {
            List<NavLink> settings = new ArrayList<>();
            settings.add(new NavLink("Backups + DR Ops", "/district/operations/backups"));
            if (a.any("integrations.lms_federation_manage")) {
                settings.add(new NavLink("LMS Federation", "/district/settings/lms-federation"));
            }
            district.add(new NavModule(
                    "district_backups", "Backups + DR Ops", "District", "/district/operations/backups", "restore",
                    List.of(),
                    List.of(),
                    List.of(),
                    List.copyOf(settings),
                    List.of()));
        } else if (a.any("integrations.lms_federation_manage")) {
            district.add(new NavModule(
                    "lms_federation", "LMS Federation", "District", "/district/settings/lms-federation", "sync_alt",
                    List.of(),
                    List.of(),
                    List.of(),
                    List.of(new NavLink("LMS Federation", "/district/settings/lms-federation")),
                    List.of()));
        }

        if (a.any("calendar.view", "calendar.manage")) {
            district.add(new NavModule(
                    "calendar", "Calendar", "District", "/district/calendar", "calendar_month",
                    List.of(link("Administration", "Calendar + Instructional Days", "/district/calendar")),
                    List.of(), List.of(), List.of(), List.of()));
        }

        if (a.any("staff.directory_view", "staff.credentials_manage")) {
            district.add(new NavModule(
                    "staff", "Staff", "District", "/district/staff", "manage_accounts",
                    List.of(link("Administration", "Staff Directory", "/district/staff")),
                    List.of(), List.of(), List.of(), List.of()));
        }

        if (a.any("roles.edit", "district.settings", "staff.manage", "security.passkeys_manage",
                "security.sso_providers_manage", "security.zero_trust_view", "security.zero_trust_manage",
                "district.impersonate_users")) {
            List<NavLink> settings = new ArrayList<>();
            if (a.any("security.passkeys_manage") && !a.any("district.settings")) {
                settings.add(new NavLink("District Passkeys", "/district/security/passkeys"));
            }
            if (a.any("security.sso_providers_manage", "roles.edit") && !a.any("district.settings")) {
                settings.add(new NavLink("Identity Providers (SSO)", "/district/security/sso"));
            }
            if (a.any("security.zero_trust_view", "security.zero_trust_manage", "district.settings")) {
                settings.add(new NavLink("Zero-Trust Security", "/district/security/zero-trust"));
            }
            if (a.any("district.impersonate_users") && !a.any("district.settings")) {
                settings.add(new NavLink("View As (Impersonate)", "/district/impersonate"));
            }
            if (a.any("roles.edit") && !a.any("district.settings")) {
                settings.add(new NavLink("Appearance + Display", "/ui/appearance"));
            }
            List<NavLink> feats = a.any("roles.edit", "district.settings", "staff.manage")
                    ? List.of(link("Administration", "Roles + Permissions", "/district/roles"))
                    : List.of();
            String primaryHref = !feats.isEmpty()
                    ? feats.getFirst().href()
                    : (!settings.isEmpty() ? settings.getFirst().href() : "/district/roles");
            district.add(new NavModule(
                    "roles", "Roles", "District", primaryHref, "admin_panel_settings",
                    feats, List.of(), List.of(), List.copyOf(settings), List.of()));
        }

        if (a.any("integrations.hub", "integrations.manage", "integrations.oauth_apps", "integrations.webhooks",
                "integrations.midatahub_manage", "integrations.midatahub_snackpack_view")) {
            List<NavLink> feats = new ArrayList<>();
            if (a.any("integrations.hub", "integrations.manage", "integrations.oauth_apps", "integrations.webhooks")) {
                feats.add(link("Integrations + Devices", "Integration Hub", "/integrations"));
            }
            if (a.any("integrations.midatahub_manage")) {
                feats.add(link("Integrations + Devices", "MiDataHub Ed-Fi Sync", "/admin/midatahub"));
            }
            if (a.any("integrations.midatahub_snackpack_view")) {
                feats.add(link("Integrations + Devices", "MiDataHub Snack-Pack", "/midatahub/snackpack"));
            }
            String primaryHref = !feats.isEmpty() ? feats.getFirst().href() : "/integrations";
            district.add(new NavModule(
                    "integrations", "Integrations", "District", primaryHref, "sync_alt",
                    List.copyOf(feats), List.of(), List.of(), List.of(), List.of()));
        }

        if (a.any("district.kiosks_manage", "district.settings")) {
            district.add(new NavModule(
                    "kiosk_stations", "Kiosk Stations", "District", "/district/kiosks", "tablet",
                    List.of(link("Integrations + Devices", "Kiosk Stations", "/district/kiosks")),
                    List.of(), List.of(), List.of(), List.of()));
        }

        if (a.any("district.migration_cutover_manage")) {
            district.add(new NavModule(
                    "historical_migration", "Historical Migration", "District", "/district/migration", "sync_alt",
                    List.of(),
                    List.of(),
                    List.of(),
                    List.of(),
                    List.of(new NavLink("Historical Migration", "/district/migration"))));
        }

        addArea(areas, allModules, "district", "District", "admin_panel_settings", district);

        // ---- Workspaces popover items ----
        List<WorkspaceItem> workspaces = new ArrayList<>();
        workspaces.add(new WorkspaceItem("admin", "Administrative Portal", "/home", "school"));
        if (a.isTeaching() || a.any("gradebook.cover", "sections.view_any")) {
            workspaces.add(new WorkspaceItem("gradebook", "Gradebook", "/gradebook", "grading"));
        }
        if (a.any("data.query")) {
            workspaces.add(new WorkspaceItem("data", "Data & Reports", "/data", "analytics"));
        }
        if (a.hasPortalAccess()) {
            workspaces.add(new WorkspaceItem("portal", "Parent / Student Portal", "/portal", "family_restroom"));
        }
        if (a.hasLmsFederation()) {
            workspaces.add(new WorkspaceItem("lms", "Learning (LMS)", "/federation/lms-launch?next=/lms/", "menu_book"));
        }

        boolean canViewReports = a.any(
                "data.query",
                "report_cards.desk",
                "report_cards.bulk_print",
                "attendance.count_day_year_round",
                "attendance.count_day_audit",
                "state_reporting.cepi_view",
                "crdc.view",
                "crdc.manage",
                "cafeteria.claims_and_gl",
                "cafeteria.eligibility_view_confidential",
                "cafeteria.eligibility_manage",
                "cafeteria.cep_audit",
                "transportation.compliance",
                "printing.mail_merge");
        boolean canViewOutreach = a.any("outreach.use", "outreach.manage", "outreach.district");
        boolean canManageDistrict = a.any("district.settings", "roles.edit");
        boolean canCreateAiReport = a.any("data.query");
        List<AdminNavGroup> districtAdminNav = buildDistrictAdminNav(a, terms);

        return new NavigationView(
                List.copyOf(areas),
                List.copyOf(allModules),
                List.copyOf(workspaces),
                canViewReports,
                canViewOutreach,
                canManageDistrict,
                canCreateAiReport,
                a.hasLmsFederation(),
                districtAdminNav);
    }

    private static List<AdminNavGroup> buildDistrictAdminNav(
            AccessCheck a,
            org.hydrogen.domain.district.DistrictSettingsModels.DistrictTerminology terms) {
        List<AdminNavGroup> groups = new ArrayList<>();

        List<AdminNavItem> general = new ArrayList<>();
        if (a.any("district.settings")) {
            general.add(new AdminNavItem("profile", "Profile + branding", "/district/settings", "settings"));
            general.add(new AdminNavItem(
                    "schools",
                    "Buildings + " + terms.buildingPlural().toLowerCase(Locale.ROOT),
                    "/district/settings/schools",
                    "school"));
            general.add(new AdminNavItem("modules", "Enabled features", "/district/settings/modules", "extension"));
        }
        if (a.any("district.settings", "roles.edit")) {
            general.add(new AdminNavItem("appearance", "Appearance + display", "/ui/appearance", "tune"));
            general.add(new AdminNavItem("custom_fields", "Custom fields", "/district/custom-fields", "table_rows"));
        }
        addAdminGroup(groups, "admin-nav-general", "General", general);

        List<AdminNavItem> calendar = new ArrayList<>();
        if (a.any("calendar.view", "calendar.manage")) {
            calendar.add(new AdminNavItem("calendar", "Calendar + days", "/district/calendar", "calendar_month"));
            calendar.add(new AdminNavItem("years", "School years + terms", "/district/calendar/years", "date_range"));
        }
        if (a.any("academics.attendance_codes", "district.settings")) {
            calendar.add(new AdminNavItem("attendance_codes", "Attendance codes", "/district/attendance-codes", "event_available"));
        }
        if (a.any("academics.grading_setup", "district.settings")) {
            calendar.add(new AdminNavItem("grading_setup", "Grading scales + periods", "/district/grading-setup", "grading"));
        }
        if (a.any("standards.manage")) {
            calendar.add(new AdminNavItem("standards", "Standards catalog", "/district/standards", "fact_check"));
        }
        addAdminGroup(groups, "admin-nav-calendar", "Calendar + academics", calendar);

        List<AdminNavItem> people = new ArrayList<>();
        if (a.any("staff.directory_view", "staff.credentials_manage")) {
            people.add(new AdminNavItem("staff", "Staff directory", "/district/staff", "manage_accounts"));
        }
        if (a.any("roles.edit", "district.settings", "staff.manage")) {
            people.add(new AdminNavItem("roles", "Roles + permissions", "/district/roles", "admin_panel_settings"));
        }
        if (a.any("security.passkeys_manage")) {
            people.add(new AdminNavItem("passkeys", "District passkeys", "/district/security/passkeys", "lock"));
        }
        if (a.any("security.zero_trust_view", "security.zero_trust_manage", "district.settings")) {
            people.add(new AdminNavItem("zero-trust", "Zero-Trust Security", "/district/security/zero-trust", "policy"));
        }
        if (a.any("district.impersonate_users")) {
            people.add(new AdminNavItem("impersonate", "View as (impersonate)", "/district/impersonate", "visibility"));
        }
        addAdminGroup(groups, "admin-nav-people", "People + access", people);

        List<AdminNavItem> integrations = new ArrayList<>();
        if (a.any("security.sso_providers_manage", "district.settings", "roles.edit")) {
            integrations.add(new AdminNavItem("sso", "OIDC + portal SSO", "/district/security/sso", "login"));
            integrations.add(new AdminNavItem("saml", "SAML 2.0 providers", "/district/security/saml", "compare_arrows"));
        }
        if (a.any("integrations.lms_federation_manage")) {
            integrations.add(new AdminNavItem("federation", "LMS federation", "/district/settings/lms-federation", "link"));
        }
        if (a.any("mtss.sync_manage", "district.settings")) {
            integrations.add(new AdminNavItem("mtss_sync", "Data Sync Hub", "/district/mtss-sync", "sync"));
        }
        if (a.any("integrations.hub", "integrations.manage", "integrations.oauth_apps", "integrations.webhooks")) {
            integrations.add(new AdminNavItem("integrations_hub", "Integration hub", "/integrations", "sync"));
        }
        if (a.any("integrations.hub", "integrations.manage", "integrations.oauth_apps")) {
            integrations.add(new AdminNavItem("rostering", "OneRoster + Clever", "/integrations/rostering", "sync_alt"));
        }
        if (a.any("integrations.midatahub_manage")) {
            integrations.add(new AdminNavItem("midatahub", "MiDataHub (Ed-Fi)", "/admin/midatahub", "cloud"));
        }
        if (a.any("integrations.midatahub_snackpack_view")) {
            integrations.add(new AdminNavItem("snackpack", "Snack-Pack transfer", "/midatahub/snackpack", "assignment_ind"));
        }
        addAdminGroup(groups, "admin-nav-integrations", "Sign-in + integrations", integrations);

        List<AdminNavItem> comms = new ArrayList<>();
        if (a.any("comms.view", "comms.hub_manage")) {
            comms.add(new AdminNavItem("comms", "Email + text delivery", "/district/communications", "mail"));
        }
        if (a.any("district.settings", "roles.edit")) {
            comms.add(new AdminNavItem("ai_settings", "AI settings", "/district/ai-settings", "smart_toy"));
        }
        addAdminGroup(groups, "admin-nav-comms", "Communication + AI", comms);

        List<AdminNavItem> ops = new ArrayList<>();
        if (a.any("district.onboarding_manage", "district.settings")) {
            ops.add(new AdminNavItem("onboarding", "District onboarding", "/district/onboarding", "task_alt"));
            ops.add(new AdminNavItem("legacy_import", "Legacy data import", "/district/onboarding/import", "upload_file"));
        }
        if (a.any("district.migration_cutover_manage")) {
            ops.add(new AdminNavItem("migration", "Historical migration", "/district/migration", "swap_vert"));
        }
        if (a.any("district.backups_manage", "district.settings")) {
            ops.add(new AdminNavItem("backups", "Backups + DR ops", "/district/operations/backups", "restore"));
        }
        if (a.any("district.kiosks_manage", "district.settings")) {
            ops.add(new AdminNavItem("kiosks", "Kiosk stations", "/district/kiosks", "tablet"));
        }
        if (a.any("consortium.manage", "district.settings")) {
            ops.add(new AdminNavItem("consortium", "Consortium console", "/consortium", "account_balance"));
        }
        addAdminGroup(groups, "admin-nav-ops", "Operations + migration", ops);

        return List.copyOf(groups);
    }

    private static NavigationView buildMtssStandalone(AccessCheck a) {
        boolean hasStabilityLiaison = !a.isBaseline()
                && a.any("special_programs.mckinney_vento_liaison", "special_programs.foster_care_liaison");
        boolean hasMtssWork = a.isTeaching() || a.hasOfficeAccess() || a.any(
                "counseling.desk", "counseling.mtss_view", "counseling.mtss_manage",
                "counseling.ews_view", "counseling.ews_manage", "counseling.edp_view",
                "assessments.view", "assessments.manage",
                "pbis.award", "pbis.manage",
                "students.menu", "students.edit_details",
                "messaging.use", "messaging.manage", "outreach.use", "outreach.manage",
                "portals.invitations_manage", "mtss.sync_manage", "district.settings",
                "staff.directory_view", "staff.credentials_manage", "roles.edit",
                "security.sso_providers_manage", "security.passkeys_manage",
                "security.zero_trust_view", "security.zero_trust_manage", "integrations.hub");
        if (hasStabilityLiaison && !hasMtssWork) {
            NavModule stabilityMod = new NavModule(
                    "stability",
                    "Stability Liaison",
                    "MTSS + Interventions",
                    "/special-programs/stability",
                    "lock",
                    List.of(new NavLink("Sealed Liaison Console", "/special-programs/stability")),
                    List.of(), List.of(), List.of(), List.of());
            NavArea area = new NavArea("mtss", "MTSS + Interventions", "psychology", List.of(stabilityMod));
            List<WorkspaceItem> liaisonWorkspaces = List.of(
                    new WorkspaceItem("stability", "Stability Liaison", "/special-programs/stability", "lock"));
            return new NavigationView(
                    List.of(area),
                    List.of(stabilityMod),
                    liaisonWorkspaces,
                    false, false, false, false);
        }

        var terms = UiShellContext.terminology();
        List<NavArea> areas = new ArrayList<>(5);
        List<NavModule> allModules = new ArrayList<>();

        // ---- 1. MTSS + Interventions ----
        List<NavModule> mtss = new ArrayList<>();
        mtss.add(new NavModule(
                "mtss_home", "MTSS Home", "MTSS + Interventions", "/home", "apps",
                List.of(link("Interventions", "MTSS Home", "/home")),
                List.of(), List.of(), List.of(), List.of()));

        if (a.isTeaching() || a.any("counseling.desk", "counseling.mtss_view", "counseling.mtss_manage", "district.settings")) {
            mtss.add(new NavModule(
                    "mtss_plans", "Tier 2/3 Plans", "MTSS + Interventions", "/counseling/mtss", "assignment",
                    List.of(
                            link("Interventions", "Tier 2/3 Plans", "/counseling/mtss"),
                            link("Interventions", "Intervention Groups", "/counseling/mtss/groups")),
                    List.of(), List.of(), List.of(), List.of()));
        }

        if (a.isTeaching() || a.any("counseling.desk", "counseling.ews_view", "counseling.ews_manage",
                "counseling.mtss_view", "counseling.referrals_manage", "district.settings")) {
            List<NavLink> ewsFeats = new ArrayList<>();
            ewsFeats.add(link("Early Warning", "Early Warning System", "/counseling/ews"));
            ewsFeats.add(link("Early Warning", "Support Referrals", "/counseling/referrals"));
            if (a.any("counseling.desk", "counseling.ews_manage", "counseling.rules_manage", "district.settings")) {
                ewsFeats.add(link("Early Warning", "EWS + Tier Rules", "/counseling/rules"));
            }
            mtss.add(new NavModule(
                    "mtss_ews", "Early Warning System", "MTSS + Interventions", "/counseling/ews", "insights",
                    List.copyOf(ewsFeats), List.of(), List.of(), List.of(), List.of()));
        }
        addArea(areas, allModules, "mtss", "MTSS + Interventions", "psychology", mtss);

        // ---- 2. Assessments + IRIP ----
        List<NavModule> assessments = new ArrayList<>();
        if (a.isTeaching() || a.any("assessments.view", "assessments.manage", "counseling.mtss_view", "district.settings")) {
            assessments.add(new NavModule(
                    "assessments", "Assessment Hub", "Assessments + IRIP", "/assessments", "insights",
                    List.of(link("Screeners + IRIP", "Assessment Hub", "/assessments")),
                    List.of(), List.of(), List.of(), List.of()));
        }
        if (a.isTeaching() || a.any("counseling.desk", "counseling.mtss_view", "counseling.mtss_manage", "district.settings")) {
            assessments.add(new NavModule(
                    "irip_plans", "IRIP / RBG3 Plans", "Assessments + IRIP", "/counseling/mtss?iripOnly=true", "menu_book",
                    List.of(link("Screeners + IRIP", "IRIP / RBG3 Plans", "/counseling/mtss?iripOnly=true")),
                    List.of(), List.of(), List.of(), List.of()));
        }
        if (a.any("mtss.sync_manage", "assessments.manage", "district.settings")) {
            assessments.add(new NavModule(
                    "screener_import", "Import Screeners + Data", "Assessments + IRIP", "/district/mtss-sync", "upload_file",
                    List.of(link("Screeners + IRIP", "Import Screeners + Data", "/district/mtss-sync")),
                    List.of(), List.of(), List.of(), List.of()));
        }
        addArea(areas, allModules, "assessments", "Assessments + IRIP", "insights", assessments);

        // ---- 3. Behavior + PBIS ----
        List<NavModule> behavior = new ArrayList<>();
        if (a.isTeaching() || a.any("pbis.award", "pbis.manage", "counseling.desk", "district.settings")) {
            behavior.add(new NavModule(
                    "pbis", "PBIS + Recognition", "Behavior + PBIS", "/pbis", "emoji_events",
                    List.of(
                            link("PBIS", "PBIS + Recognition", "/pbis"),
                            link("PBIS", "Check-In / Check-Out", "/pbis/cico")),
                    List.of(), List.of(), List.of(), List.of()));
        }
        if (a.any("counseling.desk", "counseling.edp_view", "counseling.mtss_view", "district.settings")) {
            behavior.add(new NavModule(
                    "counseling", "Counseling Caseload", "Behavior + PBIS", "/counseling", "psychology",
                    List.of(
                            link("Counseling", "Counseling Caseload", "/counseling"),
                            link("Counseling", "EDP Tracker", "/counseling/edp")),
                    List.of(), List.of(), List.of(), List.of()));
        }
        addArea(areas, allModules, "behavior", "Behavior + PBIS", "emoji_events", behavior);

        // ---- 4. Students + Families ----
        List<NavModule> students = new ArrayList<>();
        if (a.isTeaching() || a.hasOfficeAccess() || a.any(
                "students.menu", "students.edit_details", "counseling.desk", "counseling.mtss_view", "district.settings")) {
            students.add(new NavModule(
                    "students", "Students Directory", "Students + Families", "/students", "groups",
                    List.of(link("Students", "Students Directory", "/students")),
                    List.of(), List.of(), List.of(), List.of()));
        }
        if (a.isTeaching() || a.any("messaging.use", "messaging.manage", "outreach.use", "district.settings")) {
            students.add(new NavModule(
                    "messages", "Messages", "Students + Families", "/messages", "forum",
                    List.of(link("Families + Comms", "Messages", "/messages")),
                    List.of(), List.of(), List.of(), List.of()));
        }
        if (a.any("outreach.use", "outreach.manage", "outreach.district", "district.settings")) {
            students.add(new NavModule(
                    "outreach", "Family Outreach", "Students + Families", "/outreach", "campaign",
                    List.of(link("Families + Comms", "Family Outreach", "/outreach")),
                    List.of(), List.of(), List.of(), List.of()));
        }
        if (a.any("portals.invitations_manage", "district.settings")) {
            students.add(new NavModule(
                    "portal_invitations", "Family Portal Invitations", "Students + Families", "/portals/invitations", "family_restroom",
                    List.of(link("Families + Comms", "Family Portal Invitations", "/portals/invitations")),
                    List.of(), List.of(), List.of(), List.of()));
        }
        addArea(areas, allModules, "students", "Students + Families", "groups", students);

        // ---- 5. District + Sync ----
        List<NavModule> district = new ArrayList<>();
        if (a.any("mtss.sync_manage", "district.settings")) {
            district.add(new NavModule(
                    "mtss_sync", "Host SIS + Screener Sync", "District + Sync", "/district/mtss-sync", "sync",
                    List.of(link("Data Sync", "Host SIS + Screener Sync", "/district/mtss-sync")),
                    List.of(), List.of(), List.of(), List.of()));
        }
        if (a.any("integrations.hub", "integrations.manage", "integrations.oauth_apps", "integrations.webhooks", "district.settings")) {
            district.add(new NavModule(
                    "integrations", "Integration Hub", "District + Sync", "/integrations", "sync_alt",
                    List.of(link("Data Sync", "Integration Hub", "/integrations")),
                    List.of(), List.of(), List.of(), List.of()));
        }
        if (a.any("district.settings")) {
            district.add(new NavModule(
                    "district_settings", "Profile + Branding", "District + Sync", "/district/settings", "settings",
                    List.of(link("Administration", "Profile + Branding", "/district/settings")),
                    List.of(), List.of(),
                    List.of(new NavLink("Appearance + Display", "/ui/appearance")),
                    List.of()));
        }
        if (a.any("staff.directory_view", "staff.credentials_manage", "district.settings")) {
            district.add(new NavModule(
                    "staff", "Staff Directory", "District + Sync", "/district/staff", "manage_accounts",
                    List.of(link("Administration", "Staff Directory", "/district/staff")),
                    List.of(), List.of(), List.of(), List.of()));
        }
        if (a.any("roles.edit", "district.settings", "staff.manage")) {
            district.add(new NavModule(
                    "roles", "Roles + Permissions", "District + Sync", "/district/roles", "admin_panel_settings",
                    List.of(link("Administration", "Roles + Permissions", "/district/roles")),
                    List.of(), List.of(), List.of(), List.of()));
        }
        if (a.any("security.sso_providers_manage", "security.passkeys_manage", "district.settings", "roles.edit")) {
            district.add(new NavModule(
                    "sso", "SSO + Passkeys", "District + Sync", "/district/security/sso", "login",
                    List.of(link("Administration", "SSO + Passkeys", "/district/security/sso")),
                    List.of(), List.of(), List.of(), List.of()));
        }
        addArea(areas, allModules, "district", "District + Sync", "admin_panel_settings", district);

        List<WorkspaceItem> workspaces = new ArrayList<>();
        workspaces.add(new WorkspaceItem("admin", "MTSS", "/home", "psychology"));
        if (a.any("data.query")) {
            workspaces.add(new WorkspaceItem("data", "Data & Reports", "/data", "analytics"));
        }
        if (a.hasPortalAccess()) {
            workspaces.add(new WorkspaceItem("portal", "Family Portal", "/portal", "family_restroom"));
        }

        boolean canViewReports = a.any("data.query");
        boolean canViewOutreach = a.any("outreach.use", "outreach.manage", "outreach.district");
        boolean canManageDistrict = a.any("district.settings", "roles.edit", "mtss.sync_manage");
        boolean canCreateAiReport = a.any("data.query");
        List<AdminNavGroup> districtAdminNav = buildMtssDistrictAdminNav(a, terms);

        return new NavigationView(
                List.copyOf(areas),
                List.copyOf(allModules),
                List.copyOf(workspaces),
                canViewReports,
                canViewOutreach,
                canManageDistrict,
                canCreateAiReport,
                false,
                districtAdminNav);
    }

    private static List<AdminNavGroup> buildMtssDistrictAdminNav(
            AccessCheck a,
            org.hydrogen.domain.district.DistrictSettingsModels.DistrictTerminology terms) {
        List<AdminNavGroup> groups = new ArrayList<>();

        List<AdminNavItem> general = new ArrayList<>();
        if (a.any("district.settings")) {
            general.add(new AdminNavItem("profile", "Profile + branding", "/district/settings", "settings"));
            general.add(new AdminNavItem(
                    "schools",
                    "Buildings + " + terms.buildingPlural().toLowerCase(Locale.ROOT),
                    "/district/settings/schools",
                    "school"));
            general.add(new AdminNavItem("modules", "Enabled features", "/district/settings/modules", "extension"));
        }
        if (a.any("district.settings", "roles.edit")) {
            general.add(new AdminNavItem("appearance", "Appearance + display", "/ui/appearance", "tune"));
        }
        addAdminGroup(groups, "admin-nav-general", "General", general);

        List<AdminNavItem> people = new ArrayList<>();
        if (a.any("staff.directory_view", "staff.credentials_manage")) {
            people.add(new AdminNavItem("staff", "Staff directory", "/district/staff", "manage_accounts"));
        }
        if (a.any("roles.edit", "district.settings", "staff.manage")) {
            people.add(new AdminNavItem("roles", "Roles + permissions", "/district/roles", "admin_panel_settings"));
        }
        if (a.any("security.passkeys_manage")) {
            people.add(new AdminNavItem("passkeys", "District passkeys", "/district/security/passkeys", "lock"));
        }
        if (a.any("security.zero_trust_view", "security.zero_trust_manage", "district.settings")) {
            people.add(new AdminNavItem("zero-trust", "Zero-Trust Security", "/district/security/zero-trust", "policy"));
        }
        if (a.any("district.impersonate_users")) {
            people.add(new AdminNavItem("impersonate", "View as (impersonate)", "/district/impersonate", "visibility"));
        }
        addAdminGroup(groups, "admin-nav-people", "People + access", people);

        List<AdminNavItem> syncAndSignIn = new ArrayList<>();
        if (a.any("mtss.sync_manage", "district.settings")) {
            syncAndSignIn.add(new AdminNavItem("mtss_sync", "Data Sync Hub", "/district/mtss-sync", "sync"));
        }
        if (a.any("security.sso_providers_manage", "district.settings", "roles.edit")) {
            syncAndSignIn.add(new AdminNavItem("sso", "OIDC + portal SSO", "/district/security/sso", "login"));
            syncAndSignIn.add(new AdminNavItem("saml", "SAML 2.0 providers", "/district/security/saml", "compare_arrows"));
        }
        if (a.any("integrations.hub", "integrations.manage", "integrations.oauth_apps")) {
            syncAndSignIn.add(new AdminNavItem("rostering", "OneRoster + Clever", "/integrations/rostering", "sync_alt"));
        }
        if (a.any("integrations.midatahub_manage")) {
            syncAndSignIn.add(new AdminNavItem("midatahub", "MiDataHub (Ed-Fi)", "/admin/midatahub", "cloud"));
        }
        if (a.any("integrations.hub", "integrations.manage", "integrations.oauth_apps", "integrations.webhooks")) {
            syncAndSignIn.add(new AdminNavItem("integrations_hub", "Integration hub", "/integrations", "sync"));
        }
        addAdminGroup(groups, "admin-nav-sync", "Data sync + sign-in", syncAndSignIn);

        List<AdminNavItem> comms = new ArrayList<>();
        if (a.any("comms.view", "comms.hub_manage")) {
            comms.add(new AdminNavItem("comms", "Email + text delivery", "/district/communications", "mail"));
        }
        if (a.any("portals.invitations_manage", "district.settings")) {
            comms.add(new AdminNavItem("portal_invites", "Family portal invites", "/portals/invitations", "family_restroom"));
        }
        addAdminGroup(groups, "admin-nav-comms", "Families + communication", comms);

        return List.copyOf(groups);
    }

    private static void addAdminGroup(
            List<AdminNavGroup> groups,
            String id,
            String heading,
            List<AdminNavItem> items) {
        if (!items.isEmpty()) {
            groups.add(new AdminNavGroup(id, heading, List.copyOf(items)));
        }
    }

    private static void addArea(
            List<NavArea> areas,
            List<NavModule> allModules,
            String id,
            String label,
            String icon,
            List<NavModule> modules) {
        if (!modules.isEmpty()) {
            areas.add(new NavArea(id, label, icon, List.copyOf(modules)));
            allModules.addAll(modules);
        }
    }

    private interface AccessCheck {
        boolean any(String... permissionKeys);

        boolean isTeaching();

        boolean hasOfficeAccess();

        boolean hasPortalAccess();

        boolean hasLmsFederation();

        boolean isBaseline();

        AccessCheck ALL = new AccessCheck() {
            @Override
            public boolean any(String... permissionKeys) {
                return true;
            }

            @Override
            public boolean isTeaching() {
                return true;
            }

            @Override
            public boolean hasOfficeAccess() {
                return true;
            }

            @Override
            public boolean hasPortalAccess() {
                return false;
            }

            @Override
            public boolean hasLmsFederation() {
                return false;
            }

            @Override
            public boolean isBaseline() {
                return true;
            }
        };

        static AccessCheck fromReach(HomeReach reach, boolean portalAccess, boolean lmsFederation) {
            return new AccessCheck() {
                @Override
                public boolean any(String... permissionKeys) {
                    for (String key : permissionKeys) {
                        if (reach.hasPermission(key)) {
                            return true;
                        }
                    }
                    return false;
                }

                @Override
                public boolean isTeaching() {
                    return reach.hasTeaching();
                }

                @Override
                public boolean hasOfficeAccess() {
                    return reach.hasOffice();
                }

                @Override
                public boolean hasPortalAccess() {
                    return portalAccess;
                }

                @Override
                public boolean hasLmsFederation() {
                    return lmsFederation;
                }

                @Override
                public boolean isBaseline() {
                    return false;
                }
            };
        }
    }
}
