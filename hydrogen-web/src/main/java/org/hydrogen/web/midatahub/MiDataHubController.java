package org.hydrogen.web.midatahub;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import javax.sql.DataSource;
import org.hydrogen.core.role.ConditionalOnHydrogenRole;
import org.hydrogen.core.role.HydrogenRole;
import org.hydrogen.core.tenant.TenantContext;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.domain.midatahub.MiDataHubSisModels;
import org.hydrogen.domain.midatahub.MiDataHubSisModels.ConnectionTestResult;
import org.hydrogen.domain.midatahub.MiDataHubSisModels.MiDataHubSisException;
import org.hydrogen.domain.midatahub.MiDataHubSisModels.PublishRunResult;
import org.hydrogen.domain.midatahub.MiDataHubSisModels.PublishRunView;
import org.hydrogen.domain.midatahub.MiDataHubSisModels.SaveSettingsRequest;
import org.hydrogen.domain.midatahub.MiDataHubSisModels.SettingsView;
import org.hydrogen.domain.midatahub.MiDataHubSisModels.SnackPackImportView;
import org.hydrogen.domain.midatahub.MiDataHubSisModels.SnackPackProfile;
import org.hydrogen.domain.midatahub.MiDataHubSisService;
import org.hydrogen.web.audit.AccessLogInterceptor;
import org.hydrogen.web.audit.AuditsStudentAccess;
import org.hydrogen.web.audit.NonStudentEndpoint;
import org.hydrogen.web.ui.PrivacyBlurFilter;
import org.hydrogen.web.ui.shell.UiShellCache;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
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
import tools.jackson.databind.json.JsonMapper;

/**
 * Orbit UI controller for Michigan Data Hub (MiDataHub) Ed-Fi ODS/API v7.x publishing cockpit
 * ({@code /admin/midatahub*}, gated by {@code integrations.midatahub_manage}) and FERPA-audited
 * Michigan Snack-Pack transfer intake ({@code /midatahub/snackpack*}, gated by
 * {@code integrations.midatahub_snackpack_view}).
 *
 * <p>One-time flash payloads across {@code 303 See Other} redirects are persisted as compact JSON
 * {@link String} session attributes (immediately removed on the redirected GET) so they remain
 * strictly compatible with {@code JsonSessionAttributeCodec}.
 */
@Controller
@ConditionalOnHydrogenRole(HydrogenRole.WEB)
public class MiDataHubController {

    private static final Logger log = LoggerFactory.getLogger(MiDataHubController.class);
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private static final String EXTRA_CSS = "/css/district_settings.css";
    private static final int RECENT_RUNS_LIMIT = 15;
    private static final int RECENT_SNACKPACK_LIMIT = 20;

    private static final String COCKPIT_PATH = "/admin/midatahub";
    private static final String SNACKPACK_PATH = "/midatahub/snackpack";

    private static final String FLASH_COCKPIT_NOTICE = "midatahub.cockpit.notice";
    private static final String FLASH_COCKPIT_ERROR = "midatahub.cockpit.error";
    private static final String FLASH_COCKPIT_TEST_RESULT = "midatahub.cockpit.testResult";
    private static final String FLASH_COCKPIT_PUBLISH_RESULT = "midatahub.cockpit.publishResult";

    private static final String FLASH_SNACKPACK_NOTICE = "midatahub.snackpack.notice";
    private static final String FLASH_SNACKPACK_ERROR = "midatahub.snackpack.error";
    private static final String FLASH_SNACKPACK_PROFILE = "midatahub.snackpack.profile";

    private static final ZoneId MICHIGAN_ZONE = ZoneId.of("America/Detroit");
    private static final DateTimeFormatter TS_FMT =
            DateTimeFormatter.ofPattern("MMM d, yyyy h:mm a z", Locale.US);
    private static final DateTimeFormatter DATE_FMT =
            DateTimeFormatter.ofPattern("MMM d, yyyy", Locale.US);

    private final TenantPoolManager pools;
    private final MiDataHubSisService miDataHubService;
    private final UiShellCache shellCache;

    @Autowired
    public MiDataHubController(
            TenantPoolManager pools,
            MiDataHubSisService miDataHubService,
            ObjectProvider<UiShellCache> shellCacheProvider) {
        this.pools = Objects.requireNonNull(pools, "pools");
        this.miDataHubService = Objects.requireNonNull(miDataHubService, "miDataHubService");
        this.shellCache = shellCacheProvider != null ? shellCacheProvider.getIfAvailable() : null;
    }

    public MiDataHubController(TenantPoolManager pools, MiDataHubSisService miDataHubService) {
        this(pools, miDataHubService, null);
    }

    // ---- 1. District MiDataHub Ed-Fi ODS/API v7.x Cockpit ----------------------------------------------

    @GetMapping("/admin/midatahub")
    @NonStudentEndpoint("District Michigan Data Hub Ed-Fi ODS/API v7.x configuration and aggregate publish run telemetry")
    public String cockpit(HttpServletRequest request, HttpServletResponse response, Model model) {
        Context ctx = authorizeManage(request, response);
        SettingsView settings = miDataHubService.loadSettings(ctx.ds());
        List<PublishRunView> recentRuns = miDataHubService.listRecentRuns(ctx.ds(), RECENT_RUNS_LIMIT);

        ConnectionTestResult testResult = resolveFlashedObject(
                model, request, "testResult", FLASH_COCKPIT_TEST_RESULT, ConnectionTestResult.class);
        PublishRunResult publishResult = resolveFlashedObject(
                model, request, "publishResult", FLASH_COCKPIT_PUBLISH_RESULT, PublishRunResult.class);
        String notice = resolveFlashedString(model, request, "notice", FLASH_COCKPIT_NOTICE);
        String errorMessage = resolveFlashedString(model, request, "errorMessage", FLASH_COCKPIT_ERROR);

        model.addAttribute("districtName", ctx.tenant().displayName());
        model.addAttribute("privacyBlurred", PrivacyBlurFilter.isBlurred(request));
        model.addAttribute("currentPath", COCKPIT_PATH);
        model.addAttribute("extraCss", EXTRA_CSS);
        model.addAttribute("settings", settings);
        model.addAttribute("recentRuns", recentRuns);
        model.addAttribute("testResult", testResult);
        model.addAttribute("publishResult", publishResult);
        model.addAttribute("notice", notice);
        model.addAttribute("errorMessage", errorMessage);
        model.addAttribute("canViewSnackPack", miDataHubService.hasSnackPackPermission(ctx.ds(), ctx.userId()));
        return "midatahub/cockpit";
    }

    @PostMapping("/admin/midatahub/settings")
    @NonStudentEndpoint("Saves district Michigan Data Hub Ed-Fi ODS/API v7.x configuration; write-only client secret never echoed")
    public View saveSettings(
            @RequestParam(name = "enabled", defaultValue = "false") boolean enabled,
            @RequestParam(name = "apiMode", defaultValue = MiDataHubSisModels.API_MODE_EDFI_V7) String apiMode,
            @RequestParam(name = "apiBaseUrl", defaultValue = "") String apiBaseUrl,
            @RequestParam(name = "oauthTokenUrl", defaultValue = "") String oauthTokenUrl,
            @RequestParam(name = "schoolYear", defaultValue = "2026") String rawSchoolYear,
            @RequestParam(name = "leaCode", defaultValue = "") String leaCode,
            @RequestParam(name = "clientId", defaultValue = "") String clientId,
            @RequestParam(name = "clientSecret", defaultValue = "") String clientSecret,
            @RequestParam(name = "publishDemographics", defaultValue = "false") boolean publishDemographics,
            @RequestParam(name = "publishRosters", defaultValue = "false") boolean publishRosters,
            @RequestParam(name = "publishAttendance", defaultValue = "false") boolean publishAttendance,
            @RequestParam(name = "publishGrades", defaultValue = "false") boolean publishGrades,
            @RequestParam(name = "snackpackEnabled", defaultValue = "false") boolean snackpackEnabled,
            HttpServletRequest request,
            HttpServletResponse response) {
        Context ctx = authorizeManage(request, response);
        int schoolYear;
        try {
            schoolYear = Integer.parseInt(rawSchoolYear == null ? "" : rawSchoolYear.trim());
        } catch (NumberFormatException ex) {
            flashString(request, FLASH_COCKPIT_ERROR, "School year must be a valid 4-digit year between 2020 and 2100.");
            return seeOther(COCKPIT_PATH);
        }

        String secretOrNullToKeep = (clientSecret != null && !clientSecret.isBlank()) ? clientSecret : null;
        SaveSettingsRequest saveReq = new SaveSettingsRequest(
                enabled,
                apiMode,
                apiBaseUrl,
                oauthTokenUrl,
                schoolYear,
                leaCode,
                clientId,
                secretOrNullToKeep,
                publishDemographics,
                publishRosters,
                publishAttendance,
                publishGrades,
                snackpackEnabled);
        try {
            SettingsView saved = miDataHubService.saveSettings(
                    ctx.ds(), ctx.tenant().slug(), ctx.userId(), saveReq);
            if (shellCache != null) {
                shellCache.evictDistrict(ctx.tenant().slug());
            }
            flashString(
                    request,
                    FLASH_COCKPIT_NOTICE,
                    "MiDataHub settings saved (" + formatApiMode(saved.apiMode())
                            + ", " + (saved.enabled() ? "enabled" : "disabled") + ").");
        } catch (SecurityException ex) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, ex.getMessage(), ex);
        } catch (IllegalArgumentException | IllegalStateException | MiDataHubSisException ex) {
            flashString(request, FLASH_COCKPIT_ERROR, cleanMessage(ex, "Unable to save MiDataHub settings."));
        }
        return seeOther(COCKPIT_PATH);
    }

    @PostMapping("/admin/midatahub/test")
    @NonStudentEndpoint("Runs Michigan Data Hub Ed-Fi ODS/API v7.x discovery and OAuth2 connection test; returns no student data")
    public View testConnection(HttpServletRequest request, HttpServletResponse response) {
        Context ctx = authorizeManage(request, response);
        try {
            ConnectionTestResult result = miDataHubService.testConnection(
                    ctx.ds(), ctx.tenant().slug(), ctx.userId());
            flashJson(request, FLASH_COCKPIT_TEST_RESULT, result);
            if (result.ok()) {
                flashString(
                        request,
                        FLASH_COCKPIT_NOTICE,
                        "Connection test succeeded (" + formatApiMode(result.apiMode())
                                + ", " + result.durationMs() + " ms).");
            } else {
                flashString(
                        request,
                        FLASH_COCKPIT_ERROR,
                        result.message() != null && !result.message().isBlank()
                                ? result.message()
                                : "MiDataHub connection test failed.");
            }
        } catch (SecurityException ex) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, ex.getMessage(), ex);
        } catch (IllegalArgumentException | IllegalStateException | MiDataHubSisException ex) {
            flashString(request, FLASH_COCKPIT_ERROR, cleanMessage(ex, "MiDataHub connection test failed."));
        }
        return seeOther(COCKPIT_PATH);
    }

    @PostMapping("/admin/midatahub/publish")
    @NonStudentEndpoint("Executes Michigan Data Hub Ed-Fi ODS/API v7.x dry-run pre-flight check or publish run; aggregate counts only")
    public View publish(
            @RequestParam(name = "dryRun", defaultValue = "true") boolean dryRun,
            HttpServletRequest request,
            HttpServletResponse response) {
        Context ctx = authorizeManage(request, response);
        try {
            PublishRunResult result = miDataHubService.publishToMiDataHub(
                    ctx.ds(), ctx.tenant().slug(), ctx.userId(), dryRun);
            flashJson(request, FLASH_COCKPIT_PUBLISH_RESULT, result);
            String kindLabel = dryRun ? "Dry-run pre-flight check" : "MiDataHub Ed-Fi publish run";
            if ("failed".equals(result.status())) {
                flashString(
                        request,
                        FLASH_COCKPIT_ERROR,
                        kindLabel + " completed with " + result.errors().size()
                                + " error(s) and " + result.warnings().size() + " warning(s).");
            } else if ("warning".equals(result.status())) {
                flashString(
                        request,
                        FLASH_COCKPIT_NOTICE,
                        kindLabel + " completed with " + result.warnings().size()
                                + " pre-flight warning(s) (" + result.durationMs() + " ms).");
            } else {
                flashString(
                        request,
                        FLASH_COCKPIT_NOTICE,
                        kindLabel + " succeeded (" + result.studentsPushed() + " students, "
                                + result.enrollmentsPushed() + " enrollments, " + result.durationMs() + " ms).");
            }
        } catch (SecurityException ex) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, ex.getMessage(), ex);
        } catch (IllegalArgumentException | IllegalStateException | MiDataHubSisException ex) {
            flashString(request, FLASH_COCKPIT_ERROR, cleanMessage(ex, "MiDataHub publish run failed."));
        }
        return seeOther(COCKPIT_PATH);
    }

    // ---- 2. Michigan Snack-Pack Transfer Intake (FERPA-Audited) ----------------------------------------

    @GetMapping("/midatahub/snackpack")
    @AuditsStudentAccess(action = "midatahub.snackpack.view")
    public String snackPackPage(HttpServletRequest request, HttpServletResponse response, Model model) {
        Context ctx = authorizeSnackPack(request, response);
        SettingsView settings = miDataHubService.loadSettings(ctx.ds());
        List<SnackPackImportView> recentImports =
                miDataHubService.listRecentSnackPackImports(ctx.ds(), RECENT_SNACKPACK_LIMIT);

        SnackPackProfile profile = resolveFlashedObject(
                model, request, "snackPackProfile", FLASH_SNACKPACK_PROFILE, SnackPackProfile.class);
        String notice = resolveFlashedString(model, request, "notice", FLASH_SNACKPACK_NOTICE);
        String errorMessage = resolveFlashedString(model, request, "errorMessage", FLASH_SNACKPACK_ERROR);

        model.addAttribute("districtName", ctx.tenant().displayName());
        model.addAttribute("privacyBlurred", PrivacyBlurFilter.isBlurred(request));
        model.addAttribute("currentPath", SNACKPACK_PATH);
        model.addAttribute("extraCss", EXTRA_CSS);
        model.addAttribute("settings", settings);
        model.addAttribute("recentImports", recentImports);
        model.addAttribute("snackPackProfile", profile);
        model.addAttribute("notice", notice);
        model.addAttribute("errorMessage", errorMessage);
        model.addAttribute("canManageMiDataHub", miDataHubService.hasManagePermission(ctx.ds(), ctx.userId()));
        return "midatahub/snackpack";
    }

    @PostMapping("/midatahub/snackpack/lookup")
    @AuditsStudentAccess(action = "midatahub.snackpack.lookup")
    public View lookupSnackPack(
            @RequestParam(name = "uic", defaultValue = "") String uic,
            HttpServletRequest request,
            HttpServletResponse response) {
        Context ctx = authorizeSnackPack(request, response);
        try {
            SnackPackProfile profile = miDataHubService.lookupSnackPackByUic(
                    ctx.ds(), ctx.tenant().slug(), ctx.userId(), uic);
            flashJson(request, FLASH_SNACKPACK_PROFILE, profile);
            flashString(
                    request,
                    FLASH_SNACKPACK_NOTICE,
                    "Michigan Snack-Pack transfer summary retrieved for UIC " + profile.uic()
                            + " (" + formatApiMode(profile.apiMode()) + ").");
        } catch (SecurityException ex) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, ex.getMessage(), ex);
        } catch (IllegalArgumentException | IllegalStateException | MiDataHubSisException ex) {
            flashString(request, FLASH_SNACKPACK_ERROR, cleanMessage(ex, "Unable to look up Snack-Pack summary."));
        }
        return seeOther(SNACKPACK_PATH);
    }

    // ---- Formatting Helpers for JTE Templates ----------------------------------------------------------

    /** Formats a UTC timestamp in Michigan time ({@code America/Detroit}) for cockpit and audit tables. */
    public static String formatTimestamp(Instant instant) {
        if (instant == null) {
            return "\u2014";
        }
        return TS_FMT.format(instant.atZone(MICHIGAN_ZONE));
    }

    /** Formats a student birth date or other calendar date cleanly without exposing null. */
    public static String formatDate(LocalDate date) {
        if (date == null) {
            return "Not on file";
        }
        return DATE_FMT.format(date);
    }

    /** Human-readable display label for the configured MiDataHub API mode. */
    public static String formatApiMode(String apiMode) {
        if (MiDataHubSisModels.API_MODE_SANDBOX.equals(apiMode)) {
            return "Built-in Sandbox Simulator";
        }
        return "Ed-Fi ODS/API v7.x";
    }

    /** Human-readable label for a {@code dbo.midatahub_publish_runs.run_kind} value. */
    public static String formatRunKind(String runKind) {
        if (runKind == null || runKind.isBlank()) {
            return "\u2014";
        }
        return switch (runKind) {
            case "test" -> "Connection Test";
            case "dry_run" -> "Dry-Run Pre-Flight";
            case "publish" -> "Ed-Fi Publish";
            case "snackpack_lookup" -> "Snack-Pack Lookup";
            default -> runKind;
        };
    }

    /** Formats an attendance percentage without trailing zeros. */
    public static String formatPercent(BigDecimal pct) {
        if (pct == null) {
            return "Not on file";
        }
        return pct.stripTrailingZeros().toPlainString() + "%";
    }

    /** Formats course credits earned cleanly. */
    public static String formatCredits(BigDecimal credits) {
        if (credits == null) {
            return "\u2014";
        }
        return credits.stripTrailingZeros().toPlainString();
    }

    // ---- Authorization & Session-Safe Flash Helpers ----------------------------------------------------

    private Context authorizeManage(HttpServletRequest request, HttpServletResponse response) {
        Context base = resolveContext(request, response);
        if (!miDataHubService.hasManagePermission(base.ds(), base.userId())) {
            throw new ResponseStatusException(
                    HttpStatus.FORBIDDEN, "Missing permission: " + MiDataHubSisModels.PERM_MANAGE);
        }
        return base;
    }

    private Context authorizeSnackPack(HttpServletRequest request, HttpServletResponse response) {
        Context base = resolveContext(request, response);
        if (!miDataHubService.hasSnackPackPermission(base.ds(), base.userId())) {
            throw new ResponseStatusException(
                    HttpStatus.FORBIDDEN, "Missing permission: " + MiDataHubSisModels.PERM_SNACKPACK_VIEW);
        }
        return base;
    }

    private Context resolveContext(HttpServletRequest request, HttpServletResponse response) {
        response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
        response.setHeader("X-Content-Type-Options", "nosniff");
        TenantDescriptor tenant = TenantContext.current()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "No active district."));
        Object attr = request.getAttribute(AccessLogInterceptor.USER_ID_ATTRIBUTE);
        if (!(attr instanceof Number num) || num.longValue() <= 0) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Sign in to access Michigan Data Hub.");
        }
        DataSource ds = pools.primaryFor(tenant);
        return new Context(tenant, ds, num.longValue());
    }

    private static View seeOther(String target) {
        RedirectView view = new RedirectView(target, false);
        view.setStatusCode(HttpStatus.SEE_OTHER);
        return view;
    }

    private static String cleanMessage(Exception ex, String fallback) {
        String msg = ex != null ? ex.getMessage() : null;
        return (msg != null && !msg.isBlank()) ? msg : fallback;
    }

    private static void flashString(HttpServletRequest request, String sessionKey, String value) {
        if (value != null && !value.isBlank()) {
            request.getSession(true).setAttribute(sessionKey, value);
        }
    }

    private static void flashJson(HttpServletRequest request, String sessionKey, Object value) {
        if (value == null) {
            return;
        }
        try {
            request.getSession(true).setAttribute(sessionKey, JSON.writeValueAsString(value));
        } catch (RuntimeException ex) {
            log.warn("Unable to serialize MiDataHub flash attribute {}: {}", sessionKey, ex.getMessage());
        }
    }

    private static String resolveFlashedString(
            Model model, HttpServletRequest request, String modelKey, String sessionKey) {
        Object existing = model.getAttribute(modelKey);
        if (existing instanceof String s && !s.isBlank()) {
            return s;
        }
        return takeSessionString(request, sessionKey);
    }

    private static <T> T resolveFlashedObject(
            Model model, HttpServletRequest request, String modelKey, String sessionKey, Class<T> type) {
        Object existing = model.getAttribute(modelKey);
        if (type.isInstance(existing)) {
            return type.cast(existing);
        }
        String raw = takeSessionString(request, sessionKey);
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return JSON.readValue(raw, type);
        } catch (RuntimeException ex) {
            log.warn("Unable to deserialize MiDataHub flash attribute {}: {}", sessionKey, ex.getMessage());
            return null;
        }
    }

    private static String takeSessionString(HttpServletRequest request, String sessionKey) {
        HttpSession session = request.getSession(false);
        if (session == null) {
            return null;
        }
        Object value = session.getAttribute(sessionKey);
        if (value != null) {
            session.removeAttribute(sessionKey);
        }
        return value instanceof String s ? s : null;
    }

    private record Context(TenantDescriptor tenant, DataSource ds, long userId) {}
}
