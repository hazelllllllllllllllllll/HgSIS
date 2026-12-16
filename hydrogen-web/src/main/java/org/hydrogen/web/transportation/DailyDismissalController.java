package org.hydrogen.web.transportation;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import javax.sql.DataSource;
import org.hydrogen.core.role.ConditionalOnHydrogenRole;
import org.hydrogen.core.role.HydrogenRole;
import org.hydrogen.core.tenant.TenantContext;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.domain.enrollment.SchoolDirectory;
import org.hydrogen.domain.enrollment.SchoolOption;
import org.hydrogen.domain.transportation.DailyDismissalModels.*;
import org.hydrogen.domain.transportation.DailyDismissalService;
import org.hydrogen.domain.transportation.TransportationAccessService;
import org.hydrogen.domain.transportation.TransportationAccessService.DeskAccess;
import org.hydrogen.web.audit.AccessLogInterceptor;
import org.hydrogen.web.audit.AuditsStudentAccess;
import org.hydrogen.web.audit.NonStudentEndpoint;
import org.hydrogen.web.portals.PortalChromeLoader;
import org.hydrogen.web.portals.PortalChromeModel;
import org.hydrogen.web.security.TemplateSecurity;
import org.hydrogen.web.ui.PrivacyBlurFilter;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;

/**
 * Web controller for Transportation &amp; Daily Dismissal Phase 2:
 * <ul>
 *   <li>{@code GET /dismissal} (live tablet board in {@code .frame--focus}),
 *       {@code POST /dismissal/release}, {@code POST /dismissal/board}, {@code POST /dismissal/undo};</li>
 *   <li>{@code GET /dismissal/override}, {@code POST /dismissal/override}, exception review, Single-Day Bus Pass PDF;</li>
 *   <li>{@code GET /dismissal/homeroom} (teacher homeroom release list);</li>
 *   <li>{@code GET /portal/students/{studentId}/dismissal}, {@code POST /portal/students/{studentId}/dismissal};</li>
 *   <li>{@code GET /transportation/driver} (pre-trip 390px depot view).</li>
 * </ul>
 */
@Controller
@ConditionalOnHydrogenRole(HydrogenRole.WEB)
public class DailyDismissalController {

    private final TenantPoolManager pools;
    private final TransportationAccessService access;
    private final DailyDismissalService dismissal;
    private final SchoolDirectory schools;
    private final PortalChromeLoader portalChromeLoader;

    @Autowired
    public DailyDismissalController(
            TenantPoolManager pools,
            TransportationAccessService access,
            DailyDismissalService dismissal,
            SchoolDirectory schools,
            ObjectProvider<PortalChromeLoader> portalChromeLoaderProvider) {
        this.pools = Objects.requireNonNull(pools, "pools");
        this.access = Objects.requireNonNull(access, "access");
        this.dismissal = Objects.requireNonNull(dismissal, "dismissal");
        this.schools = Objects.requireNonNull(schools, "schools");
        this.portalChromeLoader = portalChromeLoaderProvider != null ? portalChromeLoaderProvider.getIfAvailable() : null;
    }

    public DailyDismissalController(
            TenantPoolManager pools,
            TransportationAccessService access,
            DailyDismissalService dismissal,
            SchoolDirectory schools) {
        this(pools, access, dismissal, schools, null);
    }

    // ---- 1. Live Daily Dismissal Tablet Board (/dismissal) ---------------------------------------------

    @GetMapping("/dismissal")
    @AuditsStudentAccess(action = "viewed_daily_dismissal")
    public String board(
            @RequestParam(name = "schoolId", required = false) Long schoolId,
            @RequestParam(name = "view", required = false, defaultValue = "board") String view,
            @RequestParam(name = "mode", required = false) String mode,
            @RequestParam(name = "homeroomId", required = false) Long homeroomId,
            @RequestParam(name = "changedOnly", defaultValue = "false") boolean changedOnly,
            @RequestParam(name = "routeId", required = false) Long routeId,
            @RequestParam(name = "q", required = false) String query,
            @RequestParam(name = "waitingOnly", defaultValue = "false") boolean waitingOnly,
            @RequestParam(name = "date", required = false) String dateRaw,
            @RequestParam(name = "notice", required = false) String notice,
            @RequestParam(name = "error", required = false) String error,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);
        DeskAccess desk = access.deskAccessFor(ds, actor);
        if (!desk.moduleEnabled() || !desk.canDismissalDesk()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Not authorized to open the Daily Dismissal board.");
        }
        List<SchoolOption> visibleSchools = visibleSchools(ds, desk);
        if (visibleSchools.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "No active buildings available for Daily Dismissal.");
        }
        SchoolOption selectedSchool = resolveSchool(visibleSchools, schoolId);
        LocalDate targetDate = parseOptionalDate(dateRaw);

        LiveDismissalBoardView boardView;
        try {
            boardView = dismissal.loadLiveBoard(
                    ds, actor, selectedSchool.id(), targetDate,
                    mode, homeroomId, changedOnly, routeId, query, waitingOnly);
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        }

        model.addAttribute("districtName", tenant.displayName());
        model.addAttribute("schoolName", selectedSchool.name());
        model.addAttribute("privacyBlurred", PrivacyBlurFilter.isBlurred(request));
        model.addAttribute("currentPath", requestPath(request));
        model.addAttribute("schools", visibleSchools);
        model.addAttribute("board", boardView);
        model.addAttribute("activeView", normalizeView(view));
        model.addAttribute("modeFilter", mode == null ? "" : mode);
        model.addAttribute("homeroomId", homeroomId);
        model.addAttribute("changedOnly", changedOnly);
        model.addAttribute("searchQuery", query == null ? "" : query);
        model.addAttribute("waitingOnly", waitingOnly);
        model.addAttribute("notice", notice);
        model.addAttribute("error", error);
        return "transportation/dismissal";
    }

    @PostMapping("/dismissal/release")
    @AuditsStudentAccess(action = "released_dismissal_student")
    public String releaseCarRider(
            @RequestParam("schoolId") long schoolId,
            @RequestParam("studentId") long studentId,
            @RequestParam(name = "pickupGuardianId", required = false) Long pickupGuardianId,
            @RequestParam(name = "pickupPersonName", required = false) String pickupPersonName,
            @RequestParam(name = "date", required = false) String dateRaw,
            @RequestParam(name = "view", defaultValue = "carline") String view,
            @RequestParam(name = "q", required = false) String query,
            @RequestParam(name = "waitingOnly", defaultValue = "false") boolean waitingOnly,
            @RequestParam(name = "mode", required = false) String mode,
            @RequestParam(name = "homeroomId", required = false) Long homeroomId,
            @RequestParam(name = "changedOnly", defaultValue = "false") boolean changedOnly,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        DataSource ds = pools.primaryFor(TenantContext.requireCurrent());
        long actor = requireActor(request);
        try {
            TransitionResult res = dismissal.releaseCarRider(
                    ds, actor, schoolId, studentId, parseOptionalDate(dateRaw), pickupGuardianId, pickupPersonName);
            redirect.addAttribute("notice", "Student released at " + res.timeLabel() + ".");
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            redirect.addAttribute("error", e.getMessage());
        }
        redirect.addAttribute("schoolId", schoolId);
        redirect.addAttribute("view", normalizeView(view));
        addPreservedFilters(redirect, query, waitingOnly, mode, homeroomId, changedOnly);
        return "redirect:/dismissal";
    }

    @PostMapping("/dismissal/board")
    @AuditsStudentAccess(action = "boarded_dismissal_student")
    public String boardBus(
            @RequestParam("schoolId") long schoolId,
            @RequestParam("studentId") long studentId,
            @RequestParam(name = "routeId", required = false) Long routeId,
            @RequestParam(name = "date", required = false) String dateRaw,
            @RequestParam(name = "view", defaultValue = "bus") String view,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        DataSource ds = pools.primaryFor(TenantContext.requireCurrent());
        long actor = requireActor(request);
        try {
            TransitionResult res = dismissal.markBusBoarded(
                    ds, actor, schoolId, studentId, routeId, parseOptionalDate(dateRaw));
            redirect.addAttribute("notice", "Student marked boarded at " + res.timeLabel() + ".");
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            redirect.addAttribute("error", e.getMessage());
        }
        redirect.addAttribute("schoolId", schoolId);
        redirect.addAttribute("view", normalizeView(view));
        if (routeId != null && routeId > 0) {
            redirect.addAttribute("routeId", routeId);
        }
        return "redirect:/dismissal";
    }

    @PostMapping("/dismissal/undo")
    @AuditsStudentAccess(action = "undid_dismissal_transition")
    public String undoTransition(
            @RequestParam("schoolId") long schoolId,
            @RequestParam("studentId") long studentId,
            @RequestParam(name = "routeId", required = false) Long routeId,
            @RequestParam(name = "date", required = false) String dateRaw,
            @RequestParam(name = "view", defaultValue = "board") String view,
            @RequestParam(name = "q", required = false) String query,
            @RequestParam(name = "waitingOnly", defaultValue = "false") boolean waitingOnly,
            @RequestParam(name = "mode", required = false) String mode,
            @RequestParam(name = "homeroomId", required = false) Long homeroomId,
            @RequestParam(name = "changedOnly", defaultValue = "false") boolean changedOnly,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        DataSource ds = pools.primaryFor(TenantContext.requireCurrent());
        long actor = requireActor(request);
        try {
            dismissal.undoTransition(ds, actor, schoolId, studentId, parseOptionalDate(dateRaw));
            redirect.addAttribute("notice", "Dismissal status reset to waiting.");
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            redirect.addAttribute("error", e.getMessage());
        }
        redirect.addAttribute("schoolId", schoolId);
        redirect.addAttribute("view", normalizeView(view));
        if (routeId != null && routeId > 0) {
            redirect.addAttribute("routeId", routeId);
        }
        addPreservedFilters(redirect, query, waitingOnly, mode, homeroomId, changedOnly);
        return "redirect:/dismissal";
    }

    @PostMapping("/dismissal/exceptions/{id}/approve")
    @AuditsStudentAccess(action = "approved_dismissal_exception")
    public String approveException(
            @PathVariable("id") long exceptionId,
            @RequestParam("schoolId") long schoolId,
            @RequestParam(name = "reviewNote", required = false) String reviewNote,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        DataSource ds = pools.primaryFor(TenantContext.requireCurrent());
        long actor = requireActor(request);
        try {
            DismissalExceptionSummary ex = dismissal.reviewException(ds, actor, exceptionId, true, reviewNote);
            String msg = ex.busPassCode() != null
                    ? "Approved and issued bus pass " + ex.busPassCode() + "."
                    : "Dismissal request approved.";
            redirect.addAttribute("notice", msg);
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException | IllegalStateException e) {
            redirect.addAttribute("error", e.getMessage());
        }
        redirect.addAttribute("schoolId", schoolId);
        redirect.addAttribute("view", "pending");
        return "redirect:/dismissal";
    }

    @PostMapping("/dismissal/exceptions/{id}/deny")
    @AuditsStudentAccess(action = "denied_dismissal_exception")
    public String denyException(
            @PathVariable("id") long exceptionId,
            @RequestParam("schoolId") long schoolId,
            @RequestParam(name = "reviewNote", required = false) String reviewNote,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        DataSource ds = pools.primaryFor(TenantContext.requireCurrent());
        long actor = requireActor(request);
        try {
            dismissal.reviewException(ds, actor, exceptionId, false, reviewNote);
            redirect.addAttribute("notice", "Dismissal request denied.");
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException | IllegalStateException e) {
            redirect.addAttribute("error", e.getMessage());
        }
        redirect.addAttribute("schoolId", schoolId);
        redirect.addAttribute("view", "pending");
        return "redirect:/dismissal";
    }

    @PostMapping("/dismissal/exceptions/{id}/cancel")
    @AuditsStudentAccess(action = "reverted_dismissal_exception")
    public String cancelException(
            @PathVariable("id") long exceptionId,
            @RequestParam("schoolId") long schoolId,
            @RequestParam(name = "view", defaultValue = "board") String view,
            @RequestParam(name = "q", required = false) String query,
            @RequestParam(name = "waitingOnly", defaultValue = "false") boolean waitingOnly,
            @RequestParam(name = "mode", required = false) String mode,
            @RequestParam(name = "homeroomId", required = false) Long homeroomId,
            @RequestParam(name = "changedOnly", defaultValue = "false") boolean changedOnly,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        DataSource ds = pools.primaryFor(TenantContext.requireCurrent());
        long actor = requireActor(request);
        try {
            dismissal.cancelException(ds, actor, exceptionId);
            redirect.addAttribute("notice", "Same-day dismissal change reverted.");
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            redirect.addAttribute("error", e.getMessage());
        }
        redirect.addAttribute("schoolId", schoolId);
        redirect.addAttribute("view", normalizeView(view));
        addPreservedFilters(redirect, query, waitingOnly, mode, homeroomId, changedOnly);
        return "redirect:/dismissal";
    }

    @GetMapping("/dismissal/passes/{id}/pdf")
    @AuditsStudentAccess(action = "printed_bus_pass_pdf")
    public ResponseEntity<byte[]> busPassPdf(
            @PathVariable("id") long exceptionId,
            HttpServletRequest request,
            HttpServletResponse response) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);
        byte[] pdf;
        try {
            pdf = dismissal.renderBusPassPdf(ds, actor, tenant.displayName(), exceptionId);
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException | IllegalStateException e) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, e.getMessage(), e);
        }
        return ResponseEntity.ok()
                .header(HttpHeaders.CACHE_CONTROL, "private, no-store")
                .header(HttpHeaders.VARY, "Cookie")
                .header(HttpHeaders.CONTENT_DISPOSITION,
                        ContentDisposition.inline()
                                .filename("bus-pass-" + exceptionId + ".pdf", StandardCharsets.UTF_8)
                                .build().toString())
                .contentType(MediaType.APPLICATION_PDF)
                .body(pdf);
    }

    @PostMapping("/dismissal/settings")
    @NonStudentEndpoint(reason = "Updates per-school daily dismissal cutoff and policy settings; no student data")
    public String saveSettings(
            @RequestParam("schoolId") long schoolId,
            @RequestParam(name = "cutoffTime", required = false) String cutoffTimeRaw,
            @RequestParam(name = "allowPortalChanges", defaultValue = "false") boolean allowPortalChanges,
            @RequestParam(name = "autoApproveNonBusPortalChanges", defaultValue = "false") boolean autoApproveNonBus,
            @RequestParam(name = "releaseBellTime", required = false) String releaseBellRaw,
            @RequestParam(name = "carlineTagsEnabled", defaultValue = "false") boolean carlineTagsEnabled,
            @RequestParam(name = "aftercareLabel", required = false) String aftercareLabel,
            @RequestParam(name = "deskPhone", required = false) String deskPhone,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        DataSource ds = pools.primaryFor(TenantContext.requireCurrent());
        long actor = requireActor(request);
        try {
            dismissal.saveSchoolSettings(ds, actor, new UpdateSchoolDismissalSettingsRequest(
                    schoolId, parseOptionalTime(cutoffTimeRaw), allowPortalChanges, autoApproveNonBus,
                    parseOptionalTime(releaseBellRaw), carlineTagsEnabled, aftercareLabel, deskPhone));
            redirect.addAttribute("notice", "School dismissal settings saved.");
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            redirect.addAttribute("error", e.getMessage());
        }
        redirect.addAttribute("schoolId", schoolId);
        redirect.addAttribute("view", "settings");
        return "redirect:/dismissal";
    }

    // ---- 2. Front Desk After-Cutoff Override & Single-Day Bus Pass (/dismissal/override) ---------------

    @GetMapping("/dismissal/override")
    @AuditsStudentAccess(action = "viewed_dismissal_override")
    public String overrideForm(
            @RequestParam(name = "schoolId", required = false) Long schoolId,
            @RequestParam(name = "date", required = false) String dateRaw,
            @RequestParam(name = "issuedPassId", required = false) Long issuedPassId,
            @RequestParam(name = "issuedPassCode", required = false) String issuedPassCode,
            @RequestParam(name = "notice", required = false) String notice,
            @RequestParam(name = "error", required = false) String error,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);
        DeskAccess desk = access.deskAccessFor(ds, actor);
        if (!desk.moduleEnabled() || !desk.canDismissalDesk()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Not authorized to log Front Desk dismissal changes.");
        }
        List<SchoolOption> visibleSchools = visibleSchools(ds, desk);
        if (visibleSchools.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "No active buildings available.");
        }
        SchoolOption selectedSchool = resolveSchool(visibleSchools, schoolId);
        OverrideFormView form;
        try {
            form = dismissal.loadOverrideForm(ds, actor, selectedSchool.id(), parseOptionalDate(dateRaw));
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        }

        model.addAttribute("districtName", tenant.displayName());
        model.addAttribute("schoolName", selectedSchool.name());
        model.addAttribute("privacyBlurred", PrivacyBlurFilter.isBlurred(request));
        model.addAttribute("currentPath", requestPath(request));
        model.addAttribute("schools", visibleSchools);
        model.addAttribute("form", form);
        model.addAttribute("canTransportDesk", desk.canViewDesk());
        model.addAttribute("canSync", desk.canSync());
        model.addAttribute("canCompliance", desk.canViewCompliance() || desk.canAccessConfidential());
        model.addAttribute("issuedPassId", issuedPassId);
        model.addAttribute("issuedPassCode", issuedPassCode);
        model.addAttribute("notice", notice);
        model.addAttribute("error", error);
        return "transportation/dismissal_override";
    }

    @PostMapping("/dismissal/override")
    @AuditsStudentAccess(action = "created_dismissal_override")
    public String submitOverride(
            @RequestParam("schoolId") long schoolId,
            @RequestParam("studentId") long studentId,
            @RequestParam(name = "exceptionDate", required = false) String dateRaw,
            @RequestParam("targetMode") String targetMode,
            @RequestParam(name = "routeId", required = false) Long routeId,
            @RequestParam(name = "stopId", required = false) Long stopId,
            @RequestParam(name = "pickupGuardianId", required = false) Long pickupGuardianId,
            @RequestParam(name = "pickupPersonName", required = false) String pickupPersonName,
            @RequestParam(name = "reasonNote", required = false) String reasonNote,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        DataSource ds = pools.primaryFor(TenantContext.requireCurrent());
        long actor = requireActor(request);
        try {
            DismissalExceptionSummary created = dismissal.createFrontDeskOverride(ds, actor,
                    new FrontDeskOverrideRequest(
                            schoolId, studentId, parseOptionalDate(dateRaw), targetMode,
                            routeId, stopId, pickupGuardianId, pickupPersonName, reasonNote));
            if (created.busPassCode() != null) {
                redirect.addAttribute("schoolId", schoolId);
                redirect.addAttribute("issuedPassId", created.id());
                redirect.addAttribute("issuedPassCode", created.busPassCode());
                redirect.addAttribute("notice", "Bus pass " + created.busPassCode() + " issued.");
                return "redirect:/dismissal/override";
            }
            redirect.addAttribute("schoolId", schoolId);
            redirect.addAttribute("view", "board");
            redirect.addAttribute("notice", "Front Desk dismissal change applied.");
            return "redirect:/dismissal";
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            redirect.addAttribute("schoolId", schoolId);
            redirect.addAttribute("error", e.getMessage());
            return "redirect:/dismissal/override";
        }
    }

    // ---- 3. Homeroom Teacher Dismissal Sheet (/dismissal/homeroom) -------------------------------------

    @GetMapping("/dismissal/homeroom")
    @AuditsStudentAccess(action = "viewed_homeroom_dismissal")
    public String homeroom(
            @RequestParam(name = "sectionId", required = false) Long sectionId,
            @RequestParam(name = "date", required = false) String dateRaw,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);
        HomeroomDismissalView view;
        try {
            view = dismissal.loadHomeroomDismissal(ds, actor, sectionId, parseOptionalDate(dateRaw));
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        }
        model.addAttribute("districtName", tenant.displayName());
        model.addAttribute("schoolName", view.selectedSection() != null ? view.selectedSection().label() : "Homeroom");
        model.addAttribute("privacyBlurred", PrivacyBlurFilter.isBlurred(request));
        model.addAttribute("currentPath", requestPath(request));
        model.addAttribute("view", view);
        return "transportation/dismissal_homeroom";
    }

    // ---- 4. Parent Portal Cutoff-Enforced Dismissal (/portal/students/{studentId}/dismissal) -----------

    @GetMapping("/portal/students/{studentId}/dismissal")
    @AuditsStudentAccess(action = "viewed_portal_dismissal")
    public String portalDismissal(
            @PathVariable("studentId") long studentId,
            @RequestParam(name = "notice", required = false) String notice,
            @RequestParam(name = "error", required = false) String error,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);
        PortalDismissalView view;
        try {
            view = dismissal.loadPortalDismissal(ds, actor, studentId);
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, e.getMessage(), e);
        }
        model.addAttribute("districtName", tenant.displayName());
        model.addAttribute("privacyBlurred", PrivacyBlurFilter.isBlurred(request));
        model.addAttribute("currentPath", requestPath(request));
        model.addAttribute("view", view);
        model.addAttribute("notice", notice);
        model.addAttribute("error", error);
        if (portalChromeLoader != null) {
            model.addAttribute("portalChrome", portalChromeLoader.load(ds, actor, studentId, PortalChromeModel.TAB_ATTENDANCE));
        }
        return "transportation/portal_dismissal";
    }

    @PostMapping("/portal/students/{studentId}/dismissal")
    @AuditsStudentAccess(action = "submitted_portal_dismissal")
    public String submitPortalDismissal(
            @PathVariable("studentId") long studentId,
            @RequestParam("targetMode") String targetMode,
            @RequestParam(name = "routeId", required = false) Long routeId,
            @RequestParam(name = "stopId", required = false) Long stopId,
            @RequestParam(name = "pickupGuardianId", required = false) Long pickupGuardianId,
            @RequestParam(name = "pickupPersonName", required = false) String pickupPersonName,
            @RequestParam(name = "reasonNote", required = false) String reasonNote,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        DataSource ds = pools.primaryFor(TenantContext.requireCurrent());
        long actor = requireActor(request);
        try {
            DismissalExceptionSummary res = dismissal.submitPortalDismissalChange(ds, actor,
                    new PortalDismissalRequest(
                            studentId, targetMode, routeId, stopId,
                            pickupGuardianId, pickupPersonName, reasonNote));
            String msg = "approved".equalsIgnoreCase(res.status())
                    ? "Dismissal change approved for today."
                    : "Dismissal change submitted for Front Desk review.";
            redirect.addAttribute("notice", msg);
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException | IllegalStateException e) {
            redirect.addAttribute("error", e.getMessage());
        }
        return "redirect:/portal/students/" + studentId + "/dismissal";
    }

    // ---- 5. Pre-Trip / Depot bus_driver View (/transportation/driver) ----------------------------------

    @GetMapping("/transportation/driver")
    @AuditsStudentAccess(action = "viewed_driver_route_roster")
    public String driverDepot(
            @RequestParam(name = "routeId", required = false) Long routeId,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);
        DriverDepotView depot;
        try {
            depot = dismissal.loadDriverDepotView(ds, actor, routeId);
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        }
        model.addAttribute("districtName", tenant.displayName());
        model.addAttribute("privacyBlurred", PrivacyBlurFilter.isBlurred(request));
        model.addAttribute("currentPath", requestPath(request));
        model.addAttribute("portal", depot);
        return "transportation/driver";
    }

    // ---- Helpers ---------------------------------------------------------------------------------------

    private List<SchoolOption> visibleSchools(DataSource ds, DeskAccess desk) {
        return schools.active(ds).stream()
                .filter(sc -> desk.allowsSchool(sc.id()))
                .toList();
    }

    private static SchoolOption resolveSchool(List<SchoolOption> visible, Long requestedId) {
        if (requestedId != null && requestedId > 0) {
            return visible.stream()
                    .filter(s -> s.id() == requestedId)
                    .findFirst()
                    .orElseThrow(() -> new ResponseStatusException(HttpStatus.FORBIDDEN, "Building not in scope."));
        }
        return visible.getFirst();
    }

    private static void addPreservedFilters(
            RedirectAttributes redirect,
            String query,
            boolean waitingOnly,
            String mode,
            Long homeroomId,
            boolean changedOnly) {
        if (query != null && !query.isBlank()) {
            redirect.addAttribute("q", query);
        }
        if (waitingOnly) {
            redirect.addAttribute("waitingOnly", "true");
        }
        if (mode != null && !mode.isBlank()) {
            redirect.addAttribute("mode", mode);
        }
        if (homeroomId != null && homeroomId > 0) {
            redirect.addAttribute("homeroomId", homeroomId);
        }
        if (changedOnly) {
            redirect.addAttribute("changedOnly", "true");
        }
    }

    private static String normalizeView(String raw) {
        if (raw == null || raw.isBlank()) return "board";
        return switch (raw.trim().toLowerCase(Locale.ROOT)) {
            case "carline", "bus", "pending", "passes", "settings" -> raw.trim().toLowerCase(Locale.ROOT);
            default -> "board";
        };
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
        throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Sign in required");
    }

    private static String requestPath(HttpServletRequest request) {
        String uri = request.getRequestURI();
        String qs = request.getQueryString();
        return (qs == null || qs.isBlank()) ? uri : uri + "?" + qs;
    }

    private static LocalDate parseOptionalDate(String raw) {
        if (raw == null || raw.isBlank()) return null;
        try {
            return LocalDate.parse(raw.trim());
        } catch (DateTimeParseException e) {
            throw new IllegalArgumentException("Date must be YYYY-MM-DD.");
        }
    }

    private static LocalTime parseOptionalTime(String raw) {
        if (raw == null || raw.isBlank()) return null;
        try {
            return LocalTime.parse(raw.trim());
        } catch (DateTimeParseException e) {
            throw new IllegalArgumentException("Time must be HH:MM.");
        }
    }
}
