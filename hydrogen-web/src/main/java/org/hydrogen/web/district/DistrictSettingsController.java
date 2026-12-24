package org.hydrogen.web.district;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Locale;
import javax.sql.DataSource;
import org.hydrogen.core.role.ConditionalOnHydrogenRole;
import org.hydrogen.core.role.HydrogenRole;
import org.hydrogen.core.tenant.TenantContext;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.domain.district.DistrictSettingsModels;
import org.hydrogen.domain.district.DistrictSettingsModels.CampusSummary;
import org.hydrogen.domain.district.DistrictSettingsModels.DistrictProfile;
import org.hydrogen.domain.district.DistrictSettingsModels.ModuleSwitchRow;
import org.hydrogen.domain.district.DistrictSettingsModels.SaveCampusCommand;
import org.hydrogen.domain.district.DistrictSettingsModels.SaveSchoolCommand;
import org.hydrogen.domain.district.DistrictSettingsModels.SchoolSummary;
import org.hydrogen.domain.district.DistrictSettingsModels.SettingsOverviewMetrics;
import org.hydrogen.domain.district.DistrictSettingsModels.UpdateDistrictProfileCommand;
import org.hydrogen.domain.district.DistrictSettingsService;
import org.hydrogen.domain.enrollment.Problem;
import org.hydrogen.domain.enrollment.ServiceResult;
import org.hydrogen.web.audit.AccessLogInterceptor;
import org.hydrogen.web.audit.NonStudentEndpoint;
import org.hydrogen.web.ui.PrivacyBlurFilter;
import org.hydrogen.web.ui.shell.UiShellCache;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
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
 * District Settings Administration Center ({@code V043}):
 *
 * <ul>
 *   <li>{@code GET /district/settings}, {@code POST /district/settings/profile}: district display name,
 *       state district code, time zone, address/contact info, and non-teal school brand color preset.
 *   <li>{@code GET /district/settings/schools}, {@code POST /district/settings/schools},
 *       {@code POST /district/settings/schools/{id}}, {@code POST /district/settings/schools/{id}/toggle},
 *       {@code POST /district/settings/campuses}, {@code POST /district/settings/campuses/{id}}:
 *       buildings and shared campuses.
 *   <li>{@code GET /district/settings/modules}, {@code POST /district/settings/modules/{moduleKey}/toggle}:
 *       per-district optional module switches.
 * </ul>
 */
@Controller
@ConditionalOnHydrogenRole(HydrogenRole.WEB)
@NonStudentEndpoint("District profile, branding, schools, campuses and module switches")
public class DistrictSettingsController {

    private static final String EXTRA_CSS = "/css/district_settings.css";
    private static final DateTimeFormatter TS_FMT =
            DateTimeFormatter.ofPattern("MMM d, yyyy h:mm a z", Locale.US);

    private final DistrictSettingsService settingsService;
    private final TenantPoolManager pools;
    private final UiShellCache shellCache;

    public DistrictSettingsController(DistrictSettingsService settingsService, TenantPoolManager pools) {
        this(settingsService, pools, null);
    }

    @Autowired
    public DistrictSettingsController(
            DistrictSettingsService settingsService,
            TenantPoolManager pools,
            ObjectProvider<UiShellCache> shellCacheProvider) {
        this.settingsService = settingsService;
        this.pools = pools;
        this.shellCache = shellCacheProvider != null ? shellCacheProvider.getIfAvailable() : null;
    }

    // ---- Profile & Branding -----------------------------------------------------------------------------

    @GetMapping("/district/settings")
    public String profilePage(
            @RequestParam(name = "notice", required = false) String noticeCode,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        Context ctx = authorize(request, response);
        DistrictProfile profile = settingsService.loadProfile(ctx.ds(), ctx.userId());
        return renderProfile(ctx, model, request, profile, List.of(), noticeMessage(noticeCode));
    }

    @PostMapping("/district/settings/profile")
    public Object saveProfile(
            @RequestParam(name = "name", defaultValue = "") String name,
            @RequestParam(name = "shortName", defaultValue = "") String shortName,
            @RequestParam(name = "stateDistrictCode", defaultValue = "") String stateDistrictCode,
            @RequestParam(name = "accentColor", defaultValue = "blue") String accentColor,
            @RequestParam(name = "timeZone", defaultValue = "America/Detroit") String timeZone,
            @RequestParam(name = "streetLine1", defaultValue = "") String streetLine1,
            @RequestParam(name = "city", defaultValue = "") String city,
            @RequestParam(name = "stateCode", defaultValue = "") String stateCode,
            @RequestParam(name = "postalCode", defaultValue = "") String postalCode,
            @RequestParam(name = "phone", defaultValue = "") String phone,
            @RequestParam(name = "websiteUrl", defaultValue = "") String websiteUrl,
            @RequestParam(name = "productEdition", defaultValue = "full_sis") String productEdition,
            @RequestParam(name = "hostSisLabel", required = false) String hostSisLabel,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        Context ctx = authorize(request, response);
        UpdateDistrictProfileCommand cmd = new UpdateDistrictProfileCommand(
                name, shortName, stateDistrictCode, accentColor, timeZone,
                streetLine1, city, stateCode, postalCode, phone, websiteUrl,
                productEdition, hostSisLabel);
        ServiceResult<DistrictProfile> result = settingsService.updateProfile(ctx.ds(), ctx.userId(), cmd);
        if (!result.ok()) {
            response.setStatus(HttpStatus.UNPROCESSABLE_ENTITY.value());
            DistrictProfile existing = settingsService.loadProfile(ctx.ds(), ctx.userId());
            DistrictProfile draft = new DistrictProfile(
                    existing.id(), existing.slug(), name, shortName, stateDistrictCode,
                    accentColor, timeZone, streetLine1, city, stateCode, postalCode,
                    phone, websiteUrl, existing.updatedAt(), productEdition, hostSisLabel);
            return renderProfile(ctx, model, request, draft, result.problems(), null);
        }
        evictDistrictShellCache(ctx);
        return seeOther("/district/settings?notice=profile_saved");
    }

    @PostMapping("/district/settings/terminology")
    public Object saveTerminology(
            @RequestParam(name = "buildingSingular", defaultValue = "Track") String buildingSingular,
            @RequestParam(name = "markingPeriodSingular", defaultValue = "Marking Period") String markingPeriodSingular,
            @RequestParam(name = "localIdLabel", defaultValue = "Local ID") String localIdLabel,
            @RequestParam(name = "stateIdLabel", defaultValue = "State ID") String stateIdLabel,
            @RequestParam(name = "guardianLabel", defaultValue = "Parent / Guardian") String guardianLabel,
            @RequestParam(name = "homeroomLabel", defaultValue = "Homeroom") String homeroomLabel,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        Context ctx = authorize(request, response);
        var result = settingsService.updateTerminology(
                ctx.ds(), ctx.userId(),
                buildingSingular, markingPeriodSingular, localIdLabel, stateIdLabel, guardianLabel, homeroomLabel);
        if (!result.ok()) {
            response.setStatus(HttpStatus.UNPROCESSABLE_ENTITY.value());
            DistrictProfile profile = settingsService.loadProfile(ctx.ds(), ctx.userId());
            return renderProfile(ctx, model, request, profile, result.problems(), null);
        }
        evictDistrictShellCache(ctx);
        return seeOther("/district/settings?notice=terminology_saved");
    }

    // ---- Schools & Campuses -----------------------------------------------------------------------------

    @GetMapping("/district/settings/schools")
    public String schoolsPage(
            @RequestParam(name = "notice", required = false) String noticeCode,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        Context ctx = authorize(request, response);
        return renderSchools(ctx, model, request, List.of(), noticeMessage(noticeCode));
    }

    @PostMapping("/district/settings/schools")
    public Object createSchool(
            @RequestParam(name = "name", defaultValue = "") String name,
            @RequestParam(name = "entityType", defaultValue = "lea_school") String entityType,
            @RequestParam(name = "stateSchoolCode", defaultValue = "") String stateSchoolCode,
            @RequestParam(name = "campusId", required = false) String campusIdRaw,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        Context ctx = authorize(request, response);
        Long campusId = parseOptionalLong(campusIdRaw);
        ServiceResult<Long> res = settingsService.createSchool(
                ctx.ds(), ctx.userId(), new SaveSchoolCommand(name, entityType, stateSchoolCode, campusId));
        if (!res.ok()) {
            response.setStatus(HttpStatus.UNPROCESSABLE_ENTITY.value());
            return renderSchools(ctx, model, request, res.problems(), null);
        }
        evictDistrictShellCache(ctx);
        return seeOther("/district/settings/schools?notice=school_created");
    }

    @PostMapping("/district/settings/schools/{schoolId}")
    public Object updateSchool(
            @PathVariable("schoolId") long schoolId,
            @RequestParam(name = "name", defaultValue = "") String name,
            @RequestParam(name = "entityType", defaultValue = "lea_school") String entityType,
            @RequestParam(name = "stateSchoolCode", defaultValue = "") String stateSchoolCode,
            @RequestParam(name = "campusId", required = false) String campusIdRaw,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        Context ctx = authorize(request, response);
        Long campusId = parseOptionalLong(campusIdRaw);
        ServiceResult<Void> res = settingsService.updateSchool(
                ctx.ds(), ctx.userId(), schoolId, new SaveSchoolCommand(name, entityType, stateSchoolCode, campusId));
        if (!res.ok()) {
            response.setStatus(HttpStatus.UNPROCESSABLE_ENTITY.value());
            return renderSchools(ctx, model, request, res.problems(), null);
        }
        evictDistrictShellCache(ctx);
        return seeOther("/district/settings/schools?notice=school_updated");
    }

    @PostMapping("/district/settings/schools/{schoolId}/toggle")
    public Object toggleSchool(
            @PathVariable("schoolId") long schoolId,
            @RequestParam(name = "active") boolean active,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        Context ctx = authorize(request, response);
        ServiceResult<Void> res = settingsService.setSchoolActive(ctx.ds(), ctx.userId(), schoolId, active);
        if (!res.ok()) {
            response.setStatus(HttpStatus.UNPROCESSABLE_ENTITY.value());
            return renderSchools(ctx, model, request, res.problems(), null);
        }
        evictDistrictShellCache(ctx);
        return seeOther("/district/settings/schools?notice=" + (active ? "school_reactivated" : "school_archived"));
    }

    @PostMapping("/district/settings/campuses")
    public Object createCampus(
            @RequestParam(name = "name", defaultValue = "") String name,
            @RequestParam(name = "passingMinutes", required = false) String passingMinutesRaw,
            @RequestParam(name = "tsdlReportingMode", defaultValue = "") String tsdlReportingMode,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        Context ctx = authorize(request, response);
        Integer passing = parseOptionalInt(passingMinutesRaw);
        if (passingMinutesRaw != null && !passingMinutesRaw.isBlank() && passing == null) {
            response.setStatus(HttpStatus.UNPROCESSABLE_ENTITY.value());
            return renderSchools(ctx, model, request,
                    List.of(Problem.of("passingMinutes", "Passing time must be a whole number of minutes (0-120).")), null);
        }
        ServiceResult<Long> res = settingsService.createCampus(
                ctx.ds(), ctx.userId(), new SaveCampusCommand(name, passing, tsdlReportingMode));
        if (!res.ok()) {
            response.setStatus(HttpStatus.UNPROCESSABLE_ENTITY.value());
            return renderSchools(ctx, model, request, res.problems(), null);
        }
        evictDistrictShellCache(ctx);
        return seeOther("/district/settings/schools?notice=campus_created");
    }

    @PostMapping("/district/settings/campuses/{campusId}")
    public Object updateCampus(
            @PathVariable("campusId") long campusId,
            @RequestParam(name = "name", defaultValue = "") String name,
            @RequestParam(name = "passingMinutes", required = false) String passingMinutesRaw,
            @RequestParam(name = "tsdlReportingMode", defaultValue = "") String tsdlReportingMode,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        Context ctx = authorize(request, response);
        Integer passing = parseOptionalInt(passingMinutesRaw);
        if (passingMinutesRaw != null && !passingMinutesRaw.isBlank() && passing == null) {
            response.setStatus(HttpStatus.UNPROCESSABLE_ENTITY.value());
            return renderSchools(ctx, model, request,
                    List.of(Problem.of("passingMinutes", "Passing time must be a whole number of minutes (0-120).")), null);
        }
        ServiceResult<Void> res = settingsService.updateCampus(
                ctx.ds(), ctx.userId(), campusId, new SaveCampusCommand(name, passing, tsdlReportingMode));
        if (!res.ok()) {
            response.setStatus(HttpStatus.UNPROCESSABLE_ENTITY.value());
            return renderSchools(ctx, model, request, res.problems(), null);
        }
        evictDistrictShellCache(ctx);
        return seeOther("/district/settings/schools?notice=campus_updated");
    }

    // ---- Module Switches --------------------------------------------------------------------------------

    @GetMapping("/district/settings/modules")
    public String modulesPage(
            @RequestParam(name = "notice", required = false) String noticeCode,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        Context ctx = authorize(request, response);
        return renderModules(ctx, model, request, List.of(), noticeMessage(noticeCode));
    }

    @PostMapping("/district/settings/modules/{moduleKey}/toggle")
    public Object toggleModule(
            @PathVariable("moduleKey") String moduleKey,
            @RequestParam(name = "enabled") boolean enabled,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        Context ctx = authorize(request, response);
        ServiceResult<Boolean> res = settingsService.setModuleEnabled(ctx.ds(), ctx.userId(), moduleKey, enabled);
        if (!res.ok()) {
            response.setStatus(HttpStatus.UNPROCESSABLE_ENTITY.value());
            return renderModules(ctx, model, request, res.problems(), null);
        }
        evictDistrictShellCache(ctx);
        return seeOther("/district/settings/modules?notice=" + (enabled ? "module_enabled" : "module_disabled"));
    }

    // ---- Rendering Helpers ------------------------------------------------------------------------------

    private String renderProfile(
            Context ctx,
            Model model,
            HttpServletRequest request,
            DistrictProfile profile,
            List<Problem> problems,
            String notice) {
        SettingsOverviewMetrics metrics = settingsService.loadOverviewMetrics(ctx.ds(), ctx.userId());
        populateCommonModel(ctx, model, request, "/district/settings", metrics, problems, notice);
        model.addAttribute("profile", profile);
        model.addAttribute("terminology", settingsService.loadTerminology(ctx.ds(), ctx.userId()));
        model.addAttribute("buildingLabelPresets", DistrictSettingsModels.BUILDING_LABEL_PRESETS);
        model.addAttribute("markingPeriodPresets", DistrictSettingsModels.MARKING_PERIOD_PRESETS);
        model.addAttribute("localIdPresets", DistrictSettingsModels.LOCAL_ID_PRESETS);
        model.addAttribute("stateIdPresets", DistrictSettingsModels.STATE_ID_PRESETS);
        model.addAttribute("guardianPresets", DistrictSettingsModels.GUARDIAN_PRESETS);
        model.addAttribute("homeroomPresets", DistrictSettingsModels.HOMEROOM_PRESETS);
        model.addAttribute("accentPresets", DistrictSettingsModels.ACCENT_PRESETS);
        model.addAttribute("timeZones", DistrictSettingsModels.COMMON_TIME_ZONES);
        return "district/settings_profile";
    }

    private String renderSchools(
            Context ctx,
            Model model,
            HttpServletRequest request,
            List<Problem> problems,
            String notice) {
        SettingsOverviewMetrics metrics = settingsService.loadOverviewMetrics(ctx.ds(), ctx.userId());
        List<SchoolSummary> schools = settingsService.listSchools(ctx.ds(), ctx.userId());
        List<CampusSummary> campuses = settingsService.listCampuses(ctx.ds(), ctx.userId());
        populateCommonModel(ctx, model, request, "/district/settings/schools", metrics, problems, notice);
        model.addAttribute("schools", schools);
        model.addAttribute("campuses", campuses);
        return "district/settings_schools";
    }

    private String renderModules(
            Context ctx,
            Model model,
            HttpServletRequest request,
            List<Problem> problems,
            String notice) {
        SettingsOverviewMetrics metrics = settingsService.loadOverviewMetrics(ctx.ds(), ctx.userId());
        List<ModuleSwitchRow> modules = settingsService.listModules(ctx.ds(), ctx.userId());
        populateCommonModel(ctx, model, request, "/district/settings/modules", metrics, problems, notice);
        model.addAttribute("modules", modules);
        return "district/settings_modules";
    }

    private void populateCommonModel(
            Context ctx,
            Model model,
            HttpServletRequest request,
            String currentPath,
            SettingsOverviewMetrics metrics,
            List<Problem> problems,
            String notice) {
        model.addAttribute("districtName", ctx.tenant().displayName());
        model.addAttribute("privacyBlurred", PrivacyBlurFilter.isBlurred(request));
        model.addAttribute("currentPath", currentPath);
        model.addAttribute("extraCss", EXTRA_CSS);
        model.addAttribute("metrics", metrics);
        model.addAttribute("problems", problems);
        model.addAttribute("notice", notice);
    }

    /** Formats a UTC timestamp in district time for audit captions. */
    public static String formatTimestamp(Instant instant) {
        if (instant == null) {
            return "—";
        }
        return TS_FMT.format(instant.atZone(ZoneId.of("America/Detroit")));
    }

    private void evictDistrictShellCache(Context ctx) {
        if (shellCache != null && ctx != null && ctx.tenant() != null) {
            shellCache.evictDistrict(ctx.tenant().slug());
        }
    }

    private Context authorize(HttpServletRequest request, HttpServletResponse response) {
        response.setHeader("Cache-Control", "no-store");
        TenantDescriptor tenant = TenantContext.current()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "No active district."));
        Object attr = request.getAttribute(AccessLogInterceptor.USER_ID_ATTRIBUTE);
        if (!(attr instanceof Long userId) || userId <= 0) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Sign in to manage district settings.");
        }
        DataSource ds = pools.primaryFor(tenant);
        if (!settingsService.hasSettingsAccess(ds, userId)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN,
                    "Missing permission: " + DistrictSettingsModels.PERM_DISTRICT_SETTINGS);
        }
        return new Context(tenant, ds, userId);
    }

    private static View seeOther(String target) {
        RedirectView view = new RedirectView(target, false);
        view.setStatusCode(HttpStatus.SEE_OTHER);
        return view;
    }

    private static String noticeMessage(String code) {
        if (code == null || code.isBlank()) {
            return null;
        }
        return switch (code.trim()) {
            case "profile_saved" -> "District profile and branding saved. Changes apply immediately across the app and sign-in screen.";
            case "terminology_saved" -> "District terminology saved. Updated labels apply immediately across navigation and screens.";
            case "school_created" -> "Building / track added to the district directory.";
            case "school_updated" -> "School details updated.";
            case "school_archived" -> "School archived. Historical records remain intact.";
            case "school_reactivated" -> "School reactivated.";
            case "campus_created" -> "Campus created.";
            case "campus_updated" -> "Campus details updated.";
            case "module_enabled" -> "Module enabled and added to district navigation.";
            case "module_disabled" -> "Module disabled and hidden from district navigation.";
            default -> null;
        };
    }

    private static Long parseOptionalLong(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            long val = Long.parseLong(raw.trim());
            return val > 0 ? val : null;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static Integer parseOptionalInt(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return Integer.parseInt(raw.trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private record Context(TenantDescriptor tenant, DataSource ds, long userId) {}
}
