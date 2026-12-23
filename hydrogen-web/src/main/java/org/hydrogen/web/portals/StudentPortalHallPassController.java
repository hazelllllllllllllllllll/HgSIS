package org.hydrogen.web.portals;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import javax.sql.DataSource;
import org.hydrogen.core.role.ConditionalOnHydrogenRole;
import org.hydrogen.core.role.HydrogenRole;
import org.hydrogen.core.tenant.TenantContext;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.domain.hallpass.HallPassAccessService;
import org.hydrogen.domain.hallpass.HallPassModels;
import org.hydrogen.domain.hallpass.HallPassModels.ActivePassView;
import org.hydrogen.domain.hallpass.HallPassModels.CampusFreezeState;
import org.hydrogen.domain.hallpass.HallPassModels.DestinationOccupancyRow;
import org.hydrogen.domain.hallpass.HallPassModels.IssuePassResult;
import org.hydrogen.domain.hallpass.HallPassModels.PassOutcome;
import org.hydrogen.domain.hallpass.HallPassService;
import org.hydrogen.domain.portals.PortalAccessService;
import org.hydrogen.domain.portals.PortalAccessService.AccessDecision;
import org.hydrogen.domain.portals.PortalAccessService.StudentPortalView;
import org.hydrogen.domain.portals.PortalAccessService.ViewerRole;
import org.hydrogen.web.audit.AccessLogInterceptor;
import org.hydrogen.web.audit.AuditsStudentAccess;
import org.hydrogen.web.security.TemplateSecurity;
import org.hydrogen.web.ui.PrivacyBlurFilter;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.ModelAndView;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;

/**
 * Student Portal Digital Hall Pass controller ({@code /portal/students/{studentId}/hall-pass}).
 *
 * <p>Strictly restricted to authenticated students viewing their own account: guardians and other students are
 * refused with {@code 403 Forbidden}. Never exposes clinical fields or encounter-guard details — only neutral
 * Health Room arrival status ({@code En route to Health Room}, {@code Checked in at Health Room}, {@code Returned})
 * and neutral unavailability copy when a silent encounter guard blocks a self-request.
 */
@Controller
@ConditionalOnHydrogenRole(HydrogenRole.WEB)
@AuditsStudentAccess(action = "portal_student_hall_pass")
public class StudentPortalHallPassController {

    private final TenantPoolManager pools;
    private final PortalAccessService portalService;
    private final HallPassService hallPassService;
    private final HallPassAccessService hallPassAccessService;
    private final PortalChromeLoader portalChromeLoader;

    @Autowired
    public StudentPortalHallPassController(
            TenantPoolManager pools,
            PortalAccessService portalService,
            HallPassService hallPassService,
            ObjectProvider<HallPassAccessService> hallPassAccessServiceProvider,
            ObjectProvider<PortalChromeLoader> portalChromeLoaderProvider) {
        this.pools = Objects.requireNonNull(pools, "pools");
        this.portalService = Objects.requireNonNull(portalService, "portalService");
        this.hallPassService = Objects.requireNonNull(hallPassService, "hallPassService");
        this.hallPassAccessService =
                hallPassAccessServiceProvider != null ? hallPassAccessServiceProvider.getIfAvailable() : null;
        PortalChromeLoader resolvedChrome =
                portalChromeLoaderProvider != null ? portalChromeLoaderProvider.getIfAvailable() : null;
        this.portalChromeLoader = resolvedChrome != null ? resolvedChrome : new PortalChromeLoader(portalService);
    }

    public StudentPortalHallPassController(
            TenantPoolManager pools,
            PortalAccessService portalService,
            HallPassService hallPassService) {
        this(pools, portalService, hallPassService, null, null);
    }

    @GetMapping("/portal/students/{studentId}/hall-pass")
    @AuditsStudentAccess(action = "viewed_portal_student_hall_pass")
    public ModelAndView showHallPass(
            @PathVariable("studentId") long studentId,
            @RequestParam(name = "notice", required = false) String notice,
            @RequestParam(name = "error", required = false) String error,
            HttpServletRequest request,
            HttpServletResponse response) {
        noStore(response);
        long actor = requireActor(request);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource dataSource = pools.primaryFor(tenant);

        requireSelfStudent(dataSource, actor, studentId);

        StudentPortalView view = portalService
                .loadStudentPortalView(dataSource, actor, studentId, null, Map.of())
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.FORBIDDEN));

        boolean moduleEnabled = hallPassAccessService == null || hallPassAccessService.isModuleEnabled(dataSource);
        ActivePassView activePass = moduleEnabled
                ? hallPassService.findActivePassForStudent(dataSource, studentId).orElse(null)
                : null;
        CampusFreezeState freezeState = moduleEnabled
                ? hallPassService.getFreezeState(dataSource, view.schoolId())
                : CampusFreezeState.inactive(view.schoolId());
        List<DestinationOccupancyRow> selfDestinations = moduleEnabled
                ? hallPassService.listDestinationsWithOccupancy(dataSource, view.schoolId()).stream()
                        .filter(d -> d.active() && d.allowStudentSelfRequest())
                        .toList()
                : List.of();

        PortalChromeModel portalChrome = portalChromeLoader.load(dataSource, actor, studentId, "hall_pass");

        Map<String, Object> model = new LinkedHashMap<>();
        model.put("districtName", tenant.displayName());
        model.put("privacyBlurred", PrivacyBlurFilter.isBlurred(request));
        model.put("currentPath", "/portal/students/" + studentId + "/hall-pass");
        model.put("view", view);
        model.put("portalChrome", portalChrome);
        model.put("moduleEnabled", moduleEnabled);
        model.put("activePass", activePass);
        model.put("freezeState", freezeState);
        model.put("selfDestinations", selfDestinations);
        model.put("notice", sanitizeMessage(notice));
        model.put("error", sanitizeMessage(error));
        return new ModelAndView("portals/hall_pass", model);
    }

    @PostMapping({
        "/portal/students/{studentId}/hall-pass",
        "/portal/students/{studentId}/hall-pass/request"
    })
    @AuditsStudentAccess(action = "requested_portal_student_hall_pass")
    public String requestSelfPass(
            @PathVariable("studentId") long studentId,
            @RequestParam("destinationId") long destinationId,
            @RequestParam(name = "originRoom", required = false) String originRoom,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        long actor = requireActor(request);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource dataSource = pools.primaryFor(tenant);

        requireSelfStudent(dataSource, actor, studentId);

        try {
            IssuePassResult result =
                    hallPassService.issueStudentSelfPass(dataSource, actor, studentId, destinationId, originRoom);
            if (result.issued()) {
                redirect.addAttribute(
                        "notice", "Hall pass issued. Watch your return timer and return before it expires.");
            } else if (result.outcome() == PassOutcome.TEMPORARILY_UNAVAILABLE) {
                // Strictly neutral copy — never disclose encounter-guard existence, peer identity, or destination.
                redirect.addAttribute("error", HallPassModels.NEUTRAL_UNAVAILABLE_MESSAGE);
            } else {
                String msg = result.message();
                redirect.addAttribute(
                        "error",
                        (msg == null || msg.isBlank())
                                ? HallPassModels.NEUTRAL_UNAVAILABLE_MESSAGE
                                : msg);
            }
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            redirect.addAttribute("error", sanitizeMessage(e.getMessage()));
        }
        return "redirect:/portal/students/" + studentId + "/hall-pass";
    }

    // ---- Template Display Helpers --------------------------------------------------------------------------

    /** Maps destination occupancy ratio to a discrete 5% CSS width bucket class ({@code 0..100}). */
    public static int occupancyBucket(int activeCount, int maxOccupancy) {
        if (maxOccupancy <= 0 || activeCount <= 0) {
            return 0;
        }
        int pct = (int) Math.round(Math.min(100.0, (activeCount * 100.0) / maxOccupancy));
        int bucket = ((pct + 2) / 5) * 5;
        return Math.max(0, Math.min(100, bucket));
    }

    /** Formats initial countdown or overdue label to match {@code /js/hallpass-timer.js}. */
    public static String formatTimerBadge(long remainingSeconds) {
        long abs = Math.abs(remainingSeconds);
        long hours = abs / 3600;
        long mins = (abs % 3600) / 60;
        long secs = abs % 60;
        String duration = hours > 0
                ? String.format("%d:%02d:%02d", hours, mins, secs)
                : String.format("%02d:%02d", mins, secs);
        return remainingSeconds < 0 ? ("Overdue +" + duration) : (duration + " left");
    }

    // ---- Authorization & HTTP Helpers ----------------------------------------------------------------------

    private void requireSelfStudent(DataSource dataSource, long actorUserId, long studentId) {
        AccessDecision decision = portalService.authorizeStudentAccess(dataSource, actorUserId, studentId);
        if (!decision.allowed() || decision.viewerRole() != ViewerRole.STUDENT) {
            throw new ResponseStatusException(
                    HttpStatus.FORBIDDEN,
                    "Digital Hall Pass is only available to authenticated students viewing their own account.");
        }
    }

    private static void noStore(HttpServletResponse response) {
        response.setHeader(HttpHeaders.CACHE_CONTROL, "private, no-store");
        response.setHeader(HttpHeaders.VARY, "Cookie");
    }

    private static long requireActor(HttpServletRequest request) {
        var user = TemplateSecurity.currentUser();
        if (user != null) {
            return user.userId();
        }
        Object attr = request.getAttribute(AccessLogInterceptor.USER_ID_ATTRIBUTE);
        if (attr instanceof Number id && id.longValue() > 0) {
            return id.longValue();
        }
        throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Sign in to continue.");
    }

    private static String sanitizeMessage(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String trimmed = raw.trim();
        return trimmed.length() > 240 ? trimmed.substring(0, 240) : trimmed;
    }
}
