package org.hydrogen.web.onboarding;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.Locale;
import java.util.Objects;
import javax.sql.DataSource;
import org.hydrogen.core.role.ConditionalOnHydrogenRole;
import org.hydrogen.core.role.HydrogenRole;
import org.hydrogen.core.tenant.TenantContext;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.domain.onboarding.DistrictOnboardingModels.LaunchStatus;
import org.hydrogen.domain.onboarding.DistrictOnboardingModels.LaunchpadSnapshot;
import org.hydrogen.domain.onboarding.DistrictOnboardingModels.OnboardingAccessDeniedException;
import org.hydrogen.domain.onboarding.DistrictOnboardingModels.OnboardingValidationException;
import org.hydrogen.domain.onboarding.DistrictOnboardingModels.UpdatePlanCommand;
import org.hydrogen.domain.onboarding.DistrictOnboardingService;
import org.hydrogen.web.audit.AccessLogInterceptor;
import org.hydrogen.web.audit.NonStudentEndpoint;
import org.hydrogen.web.ui.PrivacyBlurFilter;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.View;
import org.springframework.web.servlet.view.RedirectView;

/**
 * Web controller for the District Onboarding Launchpad, 7-Stage Live Readiness Checklist,
 * Sandbox Mode lifecycle, Implementation Plan &amp; Go-Live Sign-Off, and Printable District Handoff Sheet
 * ({@code /district/onboarding/**}).
 */
@Controller
@ConditionalOnHydrogenRole(HydrogenRole.WEB)
@NonStudentEndpoint("District onboarding readiness launchpad, sandbox controls, and printable handoff sheet")
public class DistrictOnboardingController {

    private static final String EXTRA_CSS = "/css/onboarding.css";
    private static final ZoneId DISTRICT_ZONE = ZoneId.of("America/Detroit");
    private static final DateTimeFormatter TS_FMT =
            DateTimeFormatter.ofPattern("MMM d, yyyy h:mm a z", Locale.US);

    private final DistrictOnboardingService onboardingService;
    private final TenantPoolManager pools;

    public DistrictOnboardingController(
            DistrictOnboardingService onboardingService,
            TenantPoolManager pools) {
        this.onboardingService = Objects.requireNonNull(onboardingService, "onboardingService");
        this.pools = Objects.requireNonNull(pools, "pools");
    }

    @ExceptionHandler(OnboardingAccessDeniedException.class)
    public ResponseEntity<Void> handleDenied(OnboardingAccessDeniedException ex, HttpServletResponse response) {
        noStore(response);
        return ResponseEntity.status(HttpStatus.FORBIDDEN).build();
    }

    // ---- Launchpad Checklist ---------------------------------------------------------------------------

    @GetMapping("/district/onboarding")
    public String launchpad(
            @RequestParam(name = "notice", required = false) String noticeCode,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        Context ctx = authorize(request, response);
        LaunchpadSnapshot snapshot = onboardingService.loadLaunchpad(ctx.ds(), ctx.actor());
        return renderLaunchpad(ctx, request, model, snapshot, noticeMessage(noticeCode), null);
    }

    @PostMapping("/district/onboarding/plan")
    public Object updatePlan(
            @RequestParam(name = "targetGoLiveDate", required = false) String targetGoLiveDateRaw,
            @RequestParam(name = "implementationLead", defaultValue = "") String implementationLead,
            @RequestParam(name = "handoffNotes", defaultValue = "") String handoffNotes,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        Context ctx = authorize(request, response);
        try {
            LocalDate targetDate = parseOptionalDate(targetGoLiveDateRaw);
            onboardingService.updatePlan(
                    ctx.ds(),
                    ctx.actor(),
                    new UpdatePlanCommand(targetDate, implementationLead, handoffNotes));
            return seeOther("/district/onboarding?notice=plan_saved");
        } catch (OnboardingValidationException | IllegalArgumentException ex) {
            response.setStatus(HttpStatus.UNPROCESSABLE_ENTITY.value());
            LaunchpadSnapshot snapshot = onboardingService.loadLaunchpad(ctx.ds(), ctx.actor());
            return renderLaunchpad(ctx, request, model, snapshot, null, ex.getMessage());
        }
    }

    @PostMapping("/district/onboarding/checks/override")
    public Object overrideCheck(
            @RequestParam(name = "checkKey") String checkKey,
            @RequestParam(name = "skipped") boolean skipped,
            @RequestParam(name = "note", defaultValue = "") String note,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        Context ctx = authorize(request, response);
        try {
            onboardingService.setStageOverride(ctx.ds(), ctx.actor(), checkKey, skipped, note);
            return seeOther("/district/onboarding?notice=" + (skipped ? "check_skipped" : "check_restored"));
        } catch (OnboardingValidationException | IllegalArgumentException ex) {
            response.setStatus(HttpStatus.UNPROCESSABLE_ENTITY.value());
            LaunchpadSnapshot snapshot = onboardingService.loadLaunchpad(ctx.ds(), ctx.actor());
            return renderLaunchpad(ctx, request, model, snapshot, null, ex.getMessage());
        }
    }

    @PostMapping("/district/onboarding/sandbox/load")
    public Object loadSandbox(
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        Context ctx = authorize(request, response);
        try {
            onboardingService.loadSandboxData(ctx.ds(), ctx.actor());
            return seeOther("/district/onboarding?notice=sandbox_loaded");
        } catch (OnboardingValidationException | IllegalArgumentException ex) {
            response.setStatus(HttpStatus.UNPROCESSABLE_ENTITY.value());
            LaunchpadSnapshot snapshot = onboardingService.loadLaunchpad(ctx.ds(), ctx.actor());
            return renderLaunchpad(ctx, request, model, snapshot, null, ex.getMessage());
        }
    }

    @PostMapping("/district/onboarding/sandbox/clear")
    public Object clearSandbox(
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        Context ctx = authorize(request, response);
        try {
            onboardingService.clearSandboxData(ctx.ds(), ctx.actor());
            return seeOther("/district/onboarding?notice=sandbox_cleared");
        } catch (OnboardingValidationException | IllegalArgumentException ex) {
            response.setStatus(HttpStatus.UNPROCESSABLE_ENTITY.value());
            LaunchpadSnapshot snapshot = onboardingService.loadLaunchpad(ctx.ds(), ctx.actor());
            return renderLaunchpad(ctx, request, model, snapshot, null, ex.getMessage());
        }
    }

    @PostMapping("/district/onboarding/launch")
    public Object markDistrictLive(
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        Context ctx = authorize(request, response);
        try {
            onboardingService.markDistrictLive(ctx.ds(), ctx.actor());
            return seeOther("/district/onboarding?notice=district_live");
        } catch (OnboardingValidationException | IllegalArgumentException ex) {
            response.setStatus(HttpStatus.UNPROCESSABLE_ENTITY.value());
            LaunchpadSnapshot snapshot = onboardingService.loadLaunchpad(ctx.ds(), ctx.actor());
            return renderLaunchpad(ctx, request, model, snapshot, null, ex.getMessage());
        }
    }

    @PostMapping("/district/onboarding/reopen")
    public Object reopenSetup(
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        Context ctx = authorize(request, response);
        try {
            onboardingService.reopenSetup(ctx.ds(), ctx.actor());
            return seeOther("/district/onboarding?notice=setup_reopened");
        } catch (OnboardingValidationException | IllegalArgumentException ex) {
            response.setStatus(HttpStatus.UNPROCESSABLE_ENTITY.value());
            LaunchpadSnapshot snapshot = onboardingService.loadLaunchpad(ctx.ds(), ctx.actor());
            return renderLaunchpad(ctx, request, model, snapshot, null, ex.getMessage());
        }
    }

    // ---- Printable District Handoff Summary Sheet ------------------------------------------------------

    @GetMapping("/district/onboarding/handoff")
    public String handoffSheet(
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        Context ctx = authorize(request, response);
        LaunchpadSnapshot snapshot = onboardingService.loadLaunchpad(ctx.ds(), ctx.actor());
        model.addAttribute("districtName", ctx.tenant().displayName());
        model.addAttribute("privacyBlurred", PrivacyBlurFilter.isBlurred(request));
        model.addAttribute("snapshot", snapshot);
        model.addAttribute("generatedDate", LocalDate.now(DISTRICT_ZONE));
        return "onboarding/handoff_print";
    }

    // ---- Formatting & Helpers --------------------------------------------------------------------------

    public static String formatLaunchStatus(LaunchStatus status) {
        if (status == null) {
            return "In Setup";
        }
        return switch (status) {
            case IN_SETUP -> "In Setup";
            case READY_FOR_LAUNCH -> "Ready for Launch";
            case LIVE -> "Live";
        };
    }

    public static String formatTimestamp(Instant instant) {
        if (instant == null) {
            return "—";
        }
        return TS_FMT.format(instant.atZone(DISTRICT_ZONE));
    }

    private String renderLaunchpad(
            Context ctx,
            HttpServletRequest request,
            Model model,
            LaunchpadSnapshot snapshot,
            String notice,
            String error) {
        model.addAttribute("districtName", ctx.tenant().displayName());
        model.addAttribute("privacyBlurred", PrivacyBlurFilter.isBlurred(request));
        model.addAttribute("currentPath", "/district/onboarding");
        model.addAttribute("extraCss", EXTRA_CSS);
        model.addAttribute("snapshot", snapshot);
        model.addAttribute("notice", notice);
        model.addAttribute("error", error);
        return "onboarding/index";
    }

    private Context authorize(HttpServletRequest request, HttpServletResponse response) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.current()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "No active district."));
        Object attr = request.getAttribute(AccessLogInterceptor.USER_ID_ATTRIBUTE);
        if (!(attr instanceof Number id) || id.longValue() <= 0) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Sign in to access district onboarding.");
        }
        long actor = id.longValue();
        DataSource ds = pools.primaryFor(tenant);
        onboardingService.requireAccess(ds, actor);
        return new Context(tenant, ds, actor);
    }

    private static void noStore(HttpServletResponse response) {
        response.setHeader("Cache-Control", "private, no-store");
        response.setHeader("Vary", "Cookie");
        response.setHeader("X-Content-Type-Options", "nosniff");
    }

    private static View seeOther(String target) {
        RedirectView view = new RedirectView(target, false);
        view.setStatusCode(HttpStatus.SEE_OTHER);
        return view;
    }

    private static LocalDate parseOptionalDate(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return LocalDate.parse(raw.trim());
        } catch (DateTimeParseException ex) {
            throw new OnboardingValidationException("Target Go-Live Date must use YYYY-MM-DD format.");
        }
    }

    private static String noticeMessage(String code) {
        if (code == null || code.isBlank()) {
            return null;
        }
        return switch (code.trim()) {
            case "plan_saved" -> "Implementation plan and handoff notes saved.";
            case "check_skipped" -> "Optional checklist item marked N/A.";
            case "check_restored" -> "Checklist item restored to live evaluation.";
            case "sandbox_loaded" -> "Sandbox sample data loaded. Explore every module, then clear sample data before your real import.";
            case "sandbox_cleared" -> "Sandbox sample data cleared. Your district is ready for real legacy data import.";
            case "district_live" -> "District marked Live! Your printable handoff sheet is ready for launch day.";
            case "setup_reopened" -> "District setup reopened for checklist updates.";
            default -> null;
        };
    }

    private record Context(TenantDescriptor tenant, DataSource ds, long actor) {}
}
