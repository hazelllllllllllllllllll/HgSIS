package org.hydrogen.web.federation;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import javax.sql.DataSource;
import org.hydrogen.core.role.ConditionalOnHydrogenRole;
import org.hydrogen.core.role.HydrogenRole;
import org.hydrogen.core.tenant.TenantContext;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.domain.auth.AuthUser;
import org.hydrogen.domain.federation.LmsFederationModels;
import org.hydrogen.domain.federation.LmsFederationModels.ActorContext;
import org.hydrogen.domain.federation.LmsFederationModels.FederationSettingsView;
import org.hydrogen.domain.federation.LmsFederationModels.RecentPassbackRow;
import org.hydrogen.domain.federation.LmsFederationModels.SaveFederationSettingsRequest;
import org.hydrogen.domain.federation.LmsFederationModels.SchoolLmsTrackView;
import org.hydrogen.domain.federation.LmsFederationService;
import org.hydrogen.web.audit.AccessLogInterceptor;
import org.hydrogen.web.audit.NonStudentEndpoint;
import org.hydrogen.web.security.TemplateSecurity;
import org.hydrogen.web.ui.PrivacyBlurFilter;
import org.hydrogen.web.ui.shell.UiShellCache;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.View;
import org.springframework.web.servlet.view.RedirectView;

/**
 * District Administration screen for Hydrogen LMS Federation &amp; Unified Suite Mode ({@code V074}):
 * {@code GET /district/settings/lms-federation} and {@code POST /district/settings/lms-federation}.
 *
 * <p>Strictly guarded by {@code integrations.lms_federation_manage} (HTTP 403 otherwise).
 */
@Controller
@ConditionalOnHydrogenRole(HydrogenRole.WEB)
@NonStudentEndpoint("District LMS federation configuration and gradebook passback history")
public class LmsFederationSettingsController {

    private static final String EXTRA_CSS = "/css/district_settings.css";
    private static final int RECENT_PASSBACK_LIMIT = 50;
    private static final DateTimeFormatter TS_FMT =
            DateTimeFormatter.ofPattern("MMM d, yyyy h:mm a z", Locale.US);

    private final TenantPoolManager pools;
    private final LmsFederationService federationService;
    private final UiShellCache shellCache;

    @Autowired
    public LmsFederationSettingsController(
            TenantPoolManager pools,
            LmsFederationService federationService,
            ObjectProvider<UiShellCache> shellCacheProvider) {
        this.pools = Objects.requireNonNull(pools, "pools");
        this.federationService = Objects.requireNonNull(federationService, "federationService");
        this.shellCache = shellCacheProvider != null ? shellCacheProvider.getIfAvailable() : null;
    }

    public LmsFederationSettingsController(TenantPoolManager pools, LmsFederationService federationService) {
        this(pools, federationService, null);
    }

    @GetMapping("/district/settings/lms-federation")
    public String settingsPage(
            @RequestParam(name = "notice", required = false) String noticeCode,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        Context ctx = authorize(request, response);
        FederationSettingsView settings = federationService.loadSettings(ctx.ds());
        List<RecentPassbackRow> passbacks = federationService.listRecentPassbacks(ctx.ds(), RECENT_PASSBACK_LIMIT);
        return render(ctx, model, request, settings, passbacks, null, noticeMessage(noticeCode));
    }

    @PostMapping("/district/settings/lms-federation")
    public Object saveSettings(
            @RequestParam(name = "enabled", defaultValue = "false") boolean enabled,
            @RequestParam(name = "lmsBaseUrl", defaultValue = "") String lmsBaseUrl,
            @RequestParam(name = "sharedSecret", defaultValue = "") String sharedSecret,
            @RequestParam(name = "clearSecret", defaultValue = "false") boolean clearSecret,
            @RequestParam(name = "courseworkTabEnabled", defaultValue = "false") boolean courseworkTabEnabled,
            @RequestParam(name = "gradePassbackEnabled", defaultValue = "false") boolean gradePassbackEnabled,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        Context ctx = authorize(request, response);
        SaveFederationSettingsRequest saveReq = new SaveFederationSettingsRequest(
                enabled,
                lmsBaseUrl,
                sharedSecret,
                clearSecret,
                courseworkTabEnabled,
                gradePassbackEnabled);
        try {
            federationService.saveSettings(ctx.ds(), new ActorContext(ctx.userId(), ctx.email()), saveReq);
        } catch (IllegalArgumentException ex) {
            response.setStatus(HttpStatus.UNPROCESSABLE_ENTITY.value());
            FederationSettingsView existing = federationService.loadSettings(ctx.ds());
            FederationSettingsView draft = new FederationSettingsView(
                    enabled,
                    lmsBaseUrl,
                    !clearSecret && existing.hasSharedSecret(),
                    courseworkTabEnabled,
                    gradePassbackEnabled,
                    existing.updatedAt());
            List<RecentPassbackRow> passbacks = federationService.listRecentPassbacks(ctx.ds(), RECENT_PASSBACK_LIMIT);
            return render(ctx, model, request, draft, passbacks, ex.getMessage(), null);
        }
        if (shellCache != null && ctx.tenant() != null) {
            shellCache.evictDistrict(ctx.tenant().slug());
        }
        return seeOther("/district/settings/lms-federation?notice=saved");
    }

    @PostMapping("/district/settings/lms-federation/schools")
    public View saveSchoolTracks(
            @RequestParam(name = "enabledSchoolIds", required = false) List<Long> enabledSchoolIds,
            HttpServletRequest request,
            HttpServletResponse response) {
        Context ctx = authorize(request, response);
        List<SchoolLmsTrackView> currentSchools = federationService.listSchoolLmsTracks(ctx.ds());
        Set<Long> enabledSet = new HashSet<>();
        if (enabledSchoolIds != null) {
            for (Long id : enabledSchoolIds) {
                if (id != null && id > 0) {
                    enabledSet.add(id);
                }
            }
        }
        Map<String, String[]> paramMap = request.getParameterMap();
        Map<Long, Boolean> enabledBySchoolId = new LinkedHashMap<>();
        Map<Long, String> trackLabelsBySchoolId = new LinkedHashMap<>();
        for (SchoolLmsTrackView school : currentSchools) {
            long schoolId = school.schoolId();
            enabledBySchoolId.put(schoolId, enabledSet.contains(schoolId));
            String labelParam = "trackLabel_" + schoolId;
            if (paramMap.containsKey(labelParam)) {
                String[] vals = paramMap.get(labelParam);
                trackLabelsBySchoolId.put(schoolId, (vals != null && vals.length > 0) ? vals[0] : "");
            }
        }
        federationService.saveSchoolLmsTracks(
                ctx.ds(),
                new ActorContext(ctx.userId(), ctx.email()),
                enabledBySchoolId,
                trackLabelsBySchoolId);
        if (shellCache != null && ctx.tenant() != null) {
            shellCache.evictDistrict(ctx.tenant().slug());
        }
        return seeOther("/district/settings/lms-federation?notice=schools_saved");
    }

    /** Formats a UTC timestamp in district time for the settings summary and passback audit table. */
    public static String formatTimestamp(Instant instant) {
        if (instant == null) {
            return "\u2014";
        }
        return TS_FMT.format(instant.atZone(ZoneId.of("America/Detroit")));
    }

    private String render(
            Context ctx,
            Model model,
            HttpServletRequest request,
            FederationSettingsView settings,
            List<RecentPassbackRow> passbacks,
            String errorMessage,
            String notice) {
        model.addAttribute("districtName", ctx.tenant().displayName());
        model.addAttribute("privacyBlurred", PrivacyBlurFilter.isBlurred(request));
        model.addAttribute("currentPath", "/district/settings/lms-federation");
        model.addAttribute("extraCss", EXTRA_CSS);
        model.addAttribute("settings", settings);
        model.addAttribute("schoolTracks", federationService.listSchoolLmsTracks(ctx.ds()));
        model.addAttribute("passbacks", passbacks);
        model.addAttribute("errorMessage", errorMessage);
        model.addAttribute("notice", notice);
        return "federation/settings";
    }

    private Context authorize(HttpServletRequest request, HttpServletResponse response) {
        response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
        response.setHeader("X-Content-Type-Options", "nosniff");
        TenantDescriptor tenant = TenantContext.current()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "No active district."));
        Object attr = request.getAttribute(AccessLogInterceptor.USER_ID_ATTRIBUTE);
        if (!(attr instanceof Long userId) || userId <= 0) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Sign in to manage LMS federation settings.");
        }
        DataSource ds = pools.primaryFor(tenant);
        if (!federationService.hasManagePermission(ds, userId)) {
            throw new ResponseStatusException(
                    HttpStatus.FORBIDDEN, "Missing permission: " + LmsFederationModels.PERM_MANAGE);
        }
        AuthUser currentUser = TemplateSecurity.currentUser();
        String email = currentUser != null ? currentUser.email() : null;
        return new Context(tenant, ds, userId, email);
    }

    private static View seeOther(String target) {
        RedirectView view = new RedirectView(target, false);
        view.setStatusCode(HttpStatus.SEE_OTHER);
        return view;
    }

    private static String noticeMessage(String code) {
        if ("saved".equals(code)) {
            return "LMS federation settings saved. Unified Suite Mode changes take effect immediately.";
        }
        if ("schools_saved".equals(code)) {
            return "Per-school LMS tracks saved. Track availability changes take effect immediately.";
        }
        return null;
    }

    private record Context(TenantDescriptor tenant, DataSource ds, long userId, String email) {}
}
