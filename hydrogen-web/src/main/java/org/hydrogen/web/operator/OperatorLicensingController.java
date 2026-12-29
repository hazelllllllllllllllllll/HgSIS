package org.hydrogen.web.operator;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import javax.sql.DataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.tenancy.MultiTenantRegistry;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.db.tenancy.TenantRegistry;
import org.hydrogen.domain.district.ModuleCatalog;
import org.hydrogen.domain.district.ModuleCatalog.LicenseBundle;
import org.hydrogen.domain.district.ModuleCatalog.ModuleDefinition;
import org.hydrogen.domain.district.ModuleEntitlementService;
import org.hydrogen.domain.district.ModuleEntitlementService.ControlDistrictRow;
import org.hydrogen.domain.district.ModuleEntitlementService.ControlMeta;
import org.hydrogen.domain.district.ModuleEntitlementService.ModuleSnapshot;
import org.hydrogen.web.audit.NonStudentEndpoint;
import org.hydrogen.web.dataworkspace.ConditionalOnDataWorkspaceRole;
import org.hydrogen.web.ui.shell.UiShellCache;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.env.Environment;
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
import org.springframework.web.servlet.view.RedirectView;

/**
 * Global Vendor Operator Module Licensing Console ({@code /operator}, {@code /operator/sign-in},
 * {@code /operator/sign-out}, {@code /operator/licenses}, {@code /operator/licenses/{slug}},
 * {@code /operator/licenses/{slug}/bundle}).
 *
 * <p>Operates globally across all active districts registered in {@link TenantRegistry} so the
 * platform vendor can provision 1-click starter bundles or granular module entitlements from either
 * a dedicated central admin host or a local/preview district host, with zero restart.
 */
@Controller
@ConditionalOnDataWorkspaceRole
@NonStudentEndpoint("Global vendor operator module licensing console")
public class OperatorLicensingController {

    private static final Logger log = LoggerFactory.getLogger(OperatorLicensingController.class);
    private static final long OPERATOR_SESSION_TTL_MS = 8L * 60L * 60L * 1000L;
    private static final long RATE_WINDOW_MS = 5L * 60L * 1000L;
    private static final int MAX_FAILED_ATTEMPTS = 10;

    private record RateBucket(int count, long windowStartMs) {}

    private final ConcurrentHashMap<String, RateBucket> failedSignInsByIp = new ConcurrentHashMap<>();

    private static final DateTimeFormatter TS_FMT =
            DateTimeFormatter.ofPattern("MMM d, yyyy h:mm a z", Locale.US);

    private static final List<ModuleCategoryGroup> MODULE_CATEGORY_GROUPS = buildCategoryGroups();

    private final TenantRegistry tenantRegistry;
    private final TenantPoolManager pools;
    private final ModuleEntitlementService entitlementService;
    private final UiShellCache shellCache;
    private final String effectiveOperatorKey;
    private final boolean conformanceDefaultActive;
    private final String trustedIdpHeader;
    private final Set<String> trustedIdpEmails;

    @Autowired
    public OperatorLicensingController(
            TenantRegistry tenantRegistry,
            TenantPoolManager pools,
            ModuleEntitlementService entitlementService,
            ObjectProvider<UiShellCache> shellCacheProvider,
            Environment environment,
            @Value("${hydrogen.operator.api-key:}") String configuredKey) {
        this.tenantRegistry = Objects.requireNonNull(tenantRegistry, "tenantRegistry");
        this.pools = Objects.requireNonNull(pools, "pools");
        this.entitlementService = Objects.requireNonNull(entitlementService, "entitlementService");
        this.shellCache = shellCacheProvider != null ? shellCacheProvider.getIfAvailable() : null;
        this.effectiveOperatorKey = OperatorSecurityConfig.resolveEffectiveOperatorKey(configuredKey, environment);
        this.conformanceDefaultActive =
                OperatorSecurityConfig.isConformanceDefaultKeyActive(configuredKey, environment);
        this.trustedIdpHeader = environment == null
                ? ""
                : environment.getProperty("hydrogen.operator.trusted-idp-header", "").trim();
        this.trustedIdpEmails = OperatorSecurityConfig.parseAllowlistedEmails(
                environment == null ? "" : environment.getProperty("hydrogen.operator.trusted-idp-emails", ""));
    }

    /** Per-district licensing summary rendered in the Global Vendor Licensing Console. */
    public record DistrictCardView(
            Long controlDistrictId,
            String slug,
            String displayName,
            String status,
            String bundleKey,
            String bundleLabel,
            boolean crossoverMode,
            Set<String> licensedModules,
            Set<String> activeModules,
            int licensedCount,
            int activeCount,
            int totalModules,
            String notes,
            String updatedAtDisplay) {

        public boolean isLicensed(String moduleKey) {
            return moduleKey != null && licensedModules.contains(moduleKey);
        }

        public boolean isActive(String moduleKey) {
            return moduleKey != null && activeModules.contains(moduleKey);
        }
    }

    /** One ordered category section in the granular module entitlement checklist. */
    public record ModuleCategoryGroup(String category, List<ModuleDefinition> modules) {}

    @GetMapping("/operator")
    public View entry(HttpServletRequest request, HttpServletResponse response) {
        requireConsoleEnabled(response);
        return seeOther(isAuthenticated(request) ? "/operator/licenses" : "/operator/sign-in");
    }

    @GetMapping("/operator/sign-in")
    public String signInPage(
            @RequestParam(name = "error", required = false) String errorCode,
            HttpServletResponse response,
            Model model) {
        requireConsoleEnabled(response);
        model.addAttribute("error", switch (errorCode == null ? "" : errorCode) {
            case "invalid" -> "The vendor operator key was not recognized. Check your key and try again.";
            case "rate_limited" -> "Too many failed sign-in attempts. Wait a few minutes and try again.";
            default -> null;
        });
        model.addAttribute("devHintActive", conformanceDefaultActive);
        model.addAttribute("devDefaultKey", conformanceDefaultActive ? OperatorSecurityConfig.CONFORMANCE_DEFAULT_KEY : null);
        return "operator/sign_in";
    }

    @PostMapping("/operator/sign-in")
    public View signIn(
            @RequestParam(name = "operatorKey", defaultValue = "") String operatorKey,
            HttpServletRequest request,
            HttpServletResponse response) {
        requireConsoleEnabled(response);
        String clientIp = request.getRemoteAddr() == null ? "unknown" : request.getRemoteAddr();
        if (isRateLimited(clientIp)) {
            log.warn("Vendor operator sign-in rate-limited for IP {}", clientIp);
            return seeOther("/operator/sign-in?error=rate_limited");
        }
        if (!OperatorSecurityConfig.matchesOperatorKey(effectiveOperatorKey, operatorKey)) {
            recordFailedAttempt(clientIp);
            log.warn("Failed vendor operator sign-in attempt from IP {}", clientIp);
            return seeOther("/operator/sign-in?error=invalid");
        }
        failedSignInsByIp.remove(clientIp);
        HttpSession existing = request.getSession(false);
        if (existing != null) {
            existing.invalidate();
        }
        HttpSession session = request.getSession(true);
        session.setAttribute(OperatorSecurityConfig.OPERATOR_AUTH_ATTR, OperatorSecurityConfig.OPERATOR_AUTH_VALUE);
        session.setAttribute(OperatorSecurityConfig.OPERATOR_AUTH_AT_ATTR, String.valueOf(System.currentTimeMillis()));
        log.info("Vendor operator signed in from IP {}", clientIp);
        return seeOther("/operator/licenses");
    }

    @PostMapping("/operator/sign-out")
    public View signOut(HttpServletRequest request, HttpServletResponse response) {
        requireConsoleEnabled(response);
        HttpSession session = request.getSession(false);
        if (session != null) {
            session.invalidate();
        }
        return seeOther("/operator/sign-in");
    }

    @GetMapping("/operator/licenses")
    public Object licensesPage(
            @RequestParam(name = "district", required = false) String selectedSlug,
            @RequestParam(name = "notice", required = false) String noticeCode,
            @RequestParam(name = "error", required = false) String errorCode,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        requireConsoleEnabled(response);
        if (!isAuthenticated(request)) {
            return seeOther("/operator/sign-in");
        }

        DataSource controlDs = resolveControlDataSource();
        Map<String, Long> controlIdBySlug = loadControlIdsBySlug(controlDs);
        List<TenantDescriptor> activeTenants = tenantRegistry.listActive();

        List<DistrictCardView> districts = new ArrayList<>(activeTenants.size());
        DistrictCardView selectedDistrict = null;
        String wantedSlug = (selectedSlug == null || selectedSlug.isBlank())
                ? null
                : selectedSlug.trim().toLowerCase(Locale.ROOT);

        for (TenantDescriptor tenant : activeTenants) {
            Long controlId = controlIdBySlug.get(tenant.slug().toLowerCase(Locale.ROOT));
            DataSource districtDs = pools.primaryFor(tenant);
            ModuleSnapshot snapshot = entitlementService.loadModuleSnapshot(districtDs);
            ControlMeta meta = entitlementService.loadControlMeta(controlDs, controlId);

            Set<String> licensed = ModuleCatalog.normalizeModuleKeys(snapshot.licensedModules());
            Set<String> active = ModuleCatalog.normalizeModuleKeys(snapshot.activeModules());
            String displayName = (tenant.displayName() != null && !tenant.displayName().isBlank())
                    ? tenant.displayName()
                    : tenant.slug();

            DistrictCardView card = new DistrictCardView(
                    controlId,
                    tenant.slug(),
                    displayName,
                    tenant.status(),
                    snapshot.bundleKey(),
                    snapshot.bundleLabel(),
                    snapshot.isCrossoverMode(),
                    licensed,
                    active,
                    licensed.size(),
                    active.size(),
                    ModuleCatalog.MODULES.size(),
                    meta.notes(),
                    formatTimestamp(meta.updatedAt()));
            districts.add(card);
            if (wantedSlug != null && wantedSlug.equals(tenant.slug().toLowerCase(Locale.ROOT))) {
                selectedDistrict = card;
            }
        }

        if (selectedDistrict == null && !districts.isEmpty()) {
            selectedDistrict = districts.getFirst();
        }

        model.addAttribute("districts", List.copyOf(districts));
        model.addAttribute("selectedDistrict", selectedDistrict);
        model.addAttribute("bundles", ModuleCatalog.BUNDLES);
        model.addAttribute("categoryGroups", MODULE_CATEGORY_GROUPS);
        model.addAttribute("totalModuleCount", ModuleCatalog.MODULES.size());
        model.addAttribute("multiTenant", controlDs != null);
        model.addAttribute("notice", noticeMessage(noticeCode));
        model.addAttribute("error", errorMessage(errorCode));
        return "operator/licenses";
    }

    @PostMapping("/operator/licenses/{slug}")
    public View saveEntitlements(
            @PathVariable("slug") String slug,
            @RequestParam(name = "modules", required = false) List<String> moduleKeys,
            @RequestParam(name = "notes", required = false) String notes,
            HttpServletRequest request,
            HttpServletResponse response) {
        requireConsoleEnabled(response);
        if (!isAuthenticated(request)) {
            return seeOther("/operator/sign-in");
        }
        TenantDescriptor tenant = requireTenant(slug);
        DataSource controlDs = resolveControlDataSource();
        Long controlDistrictId = loadControlIdsBySlug(controlDs).get(tenant.slug().toLowerCase(Locale.ROOT));

        Set<String> normalized = ModuleCatalog.normalizeModuleKeys(moduleKeys);
        String bundleKey = ModuleCatalog.inferBundleKey(normalized);
        entitlementService.applyVendorEntitlements(
                controlDs,
                controlDistrictId,
                pools.primaryFor(tenant),
                normalized,
                bundleKey,
                notes,
                OperatorSecurityConfig.OPERATOR_AUTH_VALUE);
        evictDistrictCache(tenant.slug());
        log.info(
                "Vendor operator updated entitlements for district={} bundle={} modulesCount={}",
                tenant.slug(),
                bundleKey,
                normalized.size());
        return seeOther("/operator/licenses?district=" + urlEncode(tenant.slug()) + "&notice=saved");
    }

    @PostMapping("/operator/licenses/{slug}/bundle")
    public View applyStarterBundle(
            @PathVariable("slug") String slug,
            @RequestParam(name = "bundleKey", defaultValue = "") String bundleKey,
            @RequestParam(name = "notes", required = false) String notes,
            HttpServletRequest request,
            HttpServletResponse response) {
        requireConsoleEnabled(response);
        if (!isAuthenticated(request)) {
            return seeOther("/operator/sign-in");
        }
        TenantDescriptor tenant = requireTenant(slug);
        LicenseBundle bundle = ModuleCatalog.findBundle(bundleKey);
        if (bundle == null) {
            return seeOther("/operator/licenses?district=" + urlEncode(tenant.slug()) + "&error=unknown_bundle");
        }
        DataSource controlDs = resolveControlDataSource();
        Long controlDistrictId = loadControlIdsBySlug(controlDs).get(tenant.slug().toLowerCase(Locale.ROOT));

        entitlementService.applyBundle(
                controlDs,
                controlDistrictId,
                pools.primaryFor(tenant),
                bundle.key(),
                notes,
                OperatorSecurityConfig.OPERATOR_AUTH_VALUE);
        evictDistrictCache(tenant.slug());
        log.info(
                "Vendor operator applied starter bundle={} to district={}",
                bundle.key(),
                tenant.slug());
        return seeOther("/operator/licenses?district=" + urlEncode(tenant.slug()) + "&notice=saved");
    }

    // ---- Helpers ---------------------------------------------------------------------------------------

    private void requireConsoleEnabled(HttpServletResponse response) {
        response.setHeader(HttpHeaders.CACHE_CONTROL, "private, no-store");
        boolean idpConfigured = !trustedIdpHeader.isBlank() && !trustedIdpEmails.isEmpty();
        if ((effectiveOperatorKey == null || effectiveOperatorKey.isBlank()) && !idpConfigured) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        }
    }

    private boolean isAuthenticated(HttpServletRequest request) {
        String idpEmail = OperatorSecurityConfig.resolveTrustedIdpOperatorEmail(
                request, trustedIdpHeader, trustedIdpEmails);
        if (idpEmail != null) {
            return true;
        }
        HttpSession session = request.getSession(false);
        if (session == null) {
            return false;
        }
        Object attr = session.getAttribute(OperatorSecurityConfig.OPERATOR_AUTH_ATTR);
        if (!(attr instanceof String s) || !OperatorSecurityConfig.OPERATOR_AUTH_VALUE.equals(s)) {
            return false;
        }
        Object authAtRaw = session.getAttribute(OperatorSecurityConfig.OPERATOR_AUTH_AT_ATTR);
        if (authAtRaw instanceof String authAtStr) {
            try {
                long authAt = Long.parseLong(authAtStr);
                if (System.currentTimeMillis() - authAt > OPERATOR_SESSION_TTL_MS) {
                    session.invalidate();
                    return false;
                }
            } catch (NumberFormatException ignored) {
                session.invalidate();
                return false;
            }
        }
        return true;
    }

    private boolean isRateLimited(String clientIp) {
        RateBucket bucket = failedSignInsByIp.get(clientIp);
        if (bucket == null) {
            return false;
        }
        long now = System.currentTimeMillis();
        if (now - bucket.windowStartMs() > RATE_WINDOW_MS) {
            failedSignInsByIp.remove(clientIp, bucket);
            return false;
        }
        return bucket.count() >= MAX_FAILED_ATTEMPTS;
    }

    private void recordFailedAttempt(String clientIp) {
        long now = System.currentTimeMillis();
        if (failedSignInsByIp.size() > 4096) {
            failedSignInsByIp.entrySet().removeIf(e -> now - e.getValue().windowStartMs() > RATE_WINDOW_MS);
        }
        failedSignInsByIp.compute(clientIp, (k, prev) -> {
            if (prev == null || now - prev.windowStartMs() > RATE_WINDOW_MS) {
                return new RateBucket(1, now);
            }
            return new RateBucket(prev.count() + 1, prev.windowStartMs());
        });
    }

    private TenantDescriptor requireTenant(String slug) {
        if (slug == null || slug.isBlank()) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "District not found.");
        }
        return tenantRegistry.findBySlug(slug.trim().toLowerCase(Locale.ROOT))
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "District not found."));
    }

    private DataSource resolveControlDataSource() {
        if (tenantRegistry instanceof MultiTenantRegistry multi) {
            return multi.controlDataSource();
        }
        return null;
    }

    private Map<String, Long> loadControlIdsBySlug(DataSource controlDs) {
        if (controlDs == null) {
            return Map.of();
        }
        Map<String, Long> map = new LinkedHashMap<>();
        for (ControlDistrictRow row : entitlementService.listControlDistricts(controlDs)) {
            if (row.slug() != null && !row.slug().isBlank()) {
                map.put(row.slug().trim().toLowerCase(Locale.ROOT), row.id());
            }
        }
        return map;
    }

    private void evictDistrictCache(String slug) {
        if (shellCache != null && slug != null && !slug.isBlank()) {
            shellCache.evictDistrict(slug);
        }
    }

    private static List<ModuleCategoryGroup> buildCategoryGroups() {
        Map<String, List<ModuleDefinition>> grouped = new LinkedHashMap<>();
        for (ModuleDefinition def : ModuleCatalog.MODULES) {
            grouped.computeIfAbsent(def.category(), k -> new ArrayList<>()).add(def);
        }
        List<ModuleCategoryGroup> out = new ArrayList<>(grouped.size());
        grouped.forEach((cat, mods) -> out.add(new ModuleCategoryGroup(cat, List.copyOf(mods))));
        return List.copyOf(out);
    }

    private static String formatTimestamp(Instant instant) {
        if (instant == null) {
            return "Not recorded yet";
        }
        return TS_FMT.format(instant.atZone(ZoneId.of("America/Detroit")));
    }

    private static String noticeMessage(String code) {
        if (code == null || code.isBlank()) {
            return null;
        }
        return switch (code.trim()) {
            case "saved" -> "District module entitlements saved. Navigation, home screen, and route guards updated immediately.";
            default -> null;
        };
    }

    private static String errorMessage(String code) {
        if (code == null || code.isBlank()) {
            return null;
        }
        return switch (code.trim()) {
            case "unknown_bundle" -> "The selected starter bundle could not be found.";
            default -> null;
        };
    }

    private static View seeOther(String target) {
        RedirectView view = new RedirectView(target, false);
        view.setStatusCode(HttpStatus.SEE_OTHER);
        return view;
    }

    private static String urlEncode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }
}
