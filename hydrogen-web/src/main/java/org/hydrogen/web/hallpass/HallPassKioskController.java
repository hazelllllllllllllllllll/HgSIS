package org.hydrogen.web.hallpass;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.util.List;
import java.util.Objects;
import javax.sql.DataSource;
import org.hydrogen.core.role.ConditionalOnHydrogenRole;
import org.hydrogen.core.role.HydrogenRole;
import org.hydrogen.core.tenant.TenantContext;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.domain.enrollment.SchoolDirectory;
import org.hydrogen.domain.enrollment.SchoolOption;
import org.hydrogen.domain.hallpass.HallPassAccessService;
import org.hydrogen.domain.hallpass.HallPassModels;
import org.hydrogen.domain.hallpass.HallPassModels.ActivePassView;
import org.hydrogen.domain.hallpass.HallPassModels.CampusFreezeState;
import org.hydrogen.domain.hallpass.HallPassModels.DestinationOccupancyRow;
import org.hydrogen.domain.hallpass.HallPassModels.HallPassAccess;
import org.hydrogen.domain.hallpass.HallPassModels.IssuePassResult;
import org.hydrogen.domain.hallpass.HallPassModels.PassOutcome;
import org.hydrogen.domain.hallpass.HallPassService;
import org.hydrogen.web.audit.AuditsStudentAccess;
import org.hydrogen.web.ui.PrivacyBlurFilter;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;

/**
 * Classroom Kiosk web controller for Digital Hall Pass ({@code /hall-pass/kiosk}).
 *
 * <p>Provides a focused, touch-friendly 1-tap sign-out and sign-back-in station for a classroom tablet or
 * Chromebook. Enforces silent encounter-guard neutrality ({@link HallPassModels#NEUTRAL_UNAVAILABLE_MESSAGE}),
 * campus freeze lockout, Tier-3 clinic privacy boundaries, CSRF protection, Privacy Blur hooks, and
 * {@code Cache-Control: private, no-store}.
 */
@Controller
@ConditionalOnHydrogenRole(HydrogenRole.WEB)
@AuditsStudentAccess(action = "hall_pass_kiosk")
public class HallPassKioskController {

    private final TenantPoolManager pools;
    private final HallPassAccessService accessService;
    private final HallPassService hallPassService;
    private final SchoolDirectory schoolDirectory;

    public HallPassKioskController(
            TenantPoolManager pools,
            HallPassAccessService accessService,
            HallPassService hallPassService,
            SchoolDirectory schoolDirectory) {
        this.pools = Objects.requireNonNull(pools, "pools");
        this.accessService = Objects.requireNonNull(accessService, "accessService");
        this.hallPassService = Objects.requireNonNull(hallPassService, "hallPassService");
        this.schoolDirectory = Objects.requireNonNull(schoolDirectory, "schoolDirectory");
    }

    @GetMapping("/hall-pass/kiosk")
    @AuditsStudentAccess(action = "viewed_hall_pass_kiosk")
    public String kiosk(
            @RequestParam(name = "schoolId", required = false) Long schoolId,
            @RequestParam(name = "room", required = false) String room,
            @RequestParam(name = "sectionId", required = false) Long sectionId,
            @RequestParam(name = "notice", required = false) String notice,
            @RequestParam(name = "error", required = false) String error,
            @RequestParam(name = "unavailable", required = false) String unavailable,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        HallPassController.noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = HallPassController.requireActor(request);

        if (!accessService.isModuleEnabled(ds)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Digital Hall Pass is not enabled.");
        }
        List<Long> accessibleIds = accessService.accessibleSchoolIds(ds, actor);
        if (accessibleIds.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Not authorized to use Hall Pass Kiosk.");
        }
        long resolvedSchoolId = HallPassController.resolveSchoolId(accessibleIds, schoolId);
        HallPassAccess access = accessService.accessForSchool(ds, actor, resolvedSchoolId);
        if (!access.canIssue() && !access.canMonitor()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Not authorized to use Hall Pass Kiosk.");
        }

        List<SchoolOption> visibleSchools = schoolDirectory.active(ds).stream()
                .filter(sc -> accessibleIds.contains(sc.id()))
                .toList();
        List<ActivePassView> activePasses;
        try {
            activePasses = hallPassService.listActivePassesForSchool(ds, actor, resolvedSchoolId);
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        }
        List<DestinationOccupancyRow> activeDestinations = hallPassService
                .listDestinationsWithOccupancy(ds, resolvedSchoolId)
                .stream()
                .filter(DestinationOccupancyRow::active)
                .toList();
        CampusFreezeState freezeState = hallPassService.getFreezeState(ds, resolvedSchoolId);
        List<HallPassController.StudentChoice> students = access.canIssue()
                ? HallPassController.loadActiveStudentsForSchool(ds, resolvedSchoolId)
                : List.of();
        List<HallPassController.SectionChoice> sections = access.canIssue()
                ? HallPassController.loadSectionsForSchool(ds, actor, resolvedSchoolId)
                : List.of();

        String cleanRoom = cleanRoom(room);
        List<ActivePassView> displayedPasses = cleanRoom == null
                ? activePasses
                : activePasses.stream()
                        .filter(p -> p.originRoom() != null && p.originRoom().equalsIgnoreCase(cleanRoom))
                        .toList();
        if (cleanRoom != null && displayedPasses.isEmpty() && !activePasses.isEmpty()) {
            displayedPasses = activePasses;
        }

        model.addAttribute("districtName", tenant.displayName());
        model.addAttribute("schoolName", HallPassController.schoolNameFor(visibleSchools, resolvedSchoolId));
        model.addAttribute("privacyBlurred", PrivacyBlurFilter.isBlurred(request));
        model.addAttribute("currentPath", HallPassController.requestPath(request));
        model.addAttribute("schools", visibleSchools);
        model.addAttribute("selectedSchoolId", resolvedSchoolId);
        model.addAttribute("access", access);
        model.addAttribute("room", cleanRoom);
        model.addAttribute("sectionId", sectionId);
        model.addAttribute("sections", sections);
        model.addAttribute("students", students);
        model.addAttribute("destinations", activeDestinations);
        model.addAttribute("activePasses", displayedPasses);
        model.addAttribute("totalActiveCount", activePasses.size());
        model.addAttribute("freezeState", freezeState);
        model.addAttribute("notice", notice);
        model.addAttribute("error", error);
        model.addAttribute("unavailable", unavailable);
        return "hallpass/kiosk";
    }

    @PostMapping("/hall-pass/kiosk/issue")
    @AuditsStudentAccess(action = "kiosk_issued_hall_pass")
    public String kioskIssue(
            @RequestParam(name = "schoolId", required = false) Long schoolId,
            @RequestParam(name = "studentId", required = false) Long studentId,
            @RequestParam(name = "sisId", required = false) String sisId,
            @RequestParam("destinationId") long destinationId,
            @RequestParam(name = "room", required = false) String room,
            @RequestParam(name = "sectionId", required = false) Long sectionId,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        HallPassController.noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = HallPassController.requireActor(request);

        if (!accessService.isModuleEnabled(ds)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Digital Hall Pass is not enabled.");
        }
        List<Long> accessibleIds = accessService.accessibleSchoolIds(ds, actor);
        if (accessibleIds.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Not authorized to use Hall Pass Kiosk.");
        }
        long resolvedSchoolId = HallPassController.resolveSchoolId(accessibleIds, schoolId);
        String cleanRoom = cleanRoom(room);
        redirect.addAttribute("schoolId", resolvedSchoolId);
        if (cleanRoom != null) {
            redirect.addAttribute("room", cleanRoom);
        }
        if (sectionId != null && sectionId > 0) {
            redirect.addAttribute("sectionId", sectionId);
        }

        try {
            long resolvedStudentId = HallPassController.resolveStudentId(ds, resolvedSchoolId, studentId, sisId);
            IssuePassResult result = hallPassService.issuePass(
                    ds, actor, resolvedSchoolId, resolvedStudentId, sectionId, cleanRoom, destinationId, "student");
            if (result.outcome() == PassOutcome.ISSUED) {
                String destName = result.pass() != null ? result.pass().destinationName() : "destination";
                redirect.addAttribute("notice", "Pass started for " + destName + ". Tap Sign Back In when you return.");
            } else if (result.outcome() == PassOutcome.TEMPORARILY_UNAVAILABLE) {
                redirect.addAttribute("unavailable", HallPassModels.NEUTRAL_UNAVAILABLE_MESSAGE);
            } else {
                redirect.addAttribute("error", result.message());
            }
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            redirect.addAttribute("error", e.getMessage());
        }
        return "redirect:/hall-pass/kiosk";
    }

    @PostMapping("/hall-pass/kiosk/{passId}/return")
    @AuditsStudentAccess(action = "kiosk_returned_hall_pass")
    public String kioskReturn(
            @PathVariable("passId") long passId,
            @RequestParam(name = "schoolId", required = false) Long schoolId,
            @RequestParam(name = "room", required = false) String room,
            @RequestParam(name = "sectionId", required = false) Long sectionId,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        HallPassController.noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = HallPassController.requireActor(request);

        if (schoolId != null && schoolId > 0) {
            redirect.addAttribute("schoolId", schoolId);
        }
        String cleanRoom = cleanRoom(room);
        if (cleanRoom != null) {
            redirect.addAttribute("room", cleanRoom);
        }
        if (sectionId != null && sectionId > 0) {
            redirect.addAttribute("sectionId", sectionId);
        }

        try {
            hallPassService.markReturned(ds, actor, passId);
            redirect.addAttribute("notice", "Welcome back — hall pass closed.");
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            redirect.addAttribute("error", e.getMessage());
        }
        return "redirect:/hall-pass/kiosk";
    }

    private static String cleanRoom(String room) {
        if (room == null) {
            return null;
        }
        String trimmed = room.trim();
        if (trimmed.isEmpty()) {
            return null;
        }
        return trimmed.length() > 40 ? trimmed.substring(0, 40) : trimmed;
    }
}
