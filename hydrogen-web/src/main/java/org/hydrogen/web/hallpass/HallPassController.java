package org.hydrogen.web.hallpass;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.time.Instant;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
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
import org.hydrogen.domain.hallpass.HallPassModels.EncounterGuardRow;
import org.hydrogen.domain.hallpass.HallPassModels.HallPassAccess;
import org.hydrogen.domain.hallpass.HallPassModels.IssuePassResult;
import org.hydrogen.domain.hallpass.HallPassModels.PassOutcome;
import org.hydrogen.domain.hallpass.HallPassService;
import org.hydrogen.domain.scheduling.SchedulingClock;
import org.hydrogen.web.audit.AccessLogInterceptor;
import org.hydrogen.web.audit.AuditsStudentAccess;
import org.hydrogen.web.security.TemplateSecurity;
import org.hydrogen.web.ui.PrivacyBlurFilter;
import org.hydrogen.web.ui.shell.UiShellContext;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;

/**
 * Web controller for the Digital Hall Pass teacher, monitor, and admin console ({@code /hall-pass},
 * {@code /hall-pass/destinations}, {@code /hall-pass/guards}).
 *
 * <p>Privacy &amp; security invariants:
 * <ul>
 *   <li>Every route carries FERPA {@code @AuditsStudentAccess}, enforces {@code Cache-Control: private, no-store}
 *       with {@code Vary: Cookie}, omits student names from {@code <title>}, and marks student PII with
 *       {@code data-pii-blur}.</li>
 *   <li>Silent encounter-guard rejections surface strictly neutral copy
 *       ({@link HallPassModels#NEUTRAL_UNAVAILABLE_MESSAGE}) and never expose guard existence or peers.</li>
 *   <li>Clinic E-Pass rows render neutral Health Room movement states only, never clinical data.</li>
 * </ul>
 */
@Controller
@ConditionalOnHydrogenRole(HydrogenRole.WEB)
@AuditsStudentAccess(action = "hall_pass")
public class HallPassController {

    private static final DateTimeFormatter CLOCK_FMT = DateTimeFormatter.ofPattern("HH:mm");

    /** Selectable active student option scoped to a building. */
    public record StudentChoice(long id, String sisId, String displayName, String gradeLevel) {}

    /** Selectable classroom section option scoped to a building. */
    public record SectionChoice(long id, String label, String room) {}

    private final TenantPoolManager pools;
    private final HallPassAccessService accessService;
    private final HallPassService hallPassService;
    private final SchoolDirectory schoolDirectory;

    public HallPassController(
            TenantPoolManager pools,
            HallPassAccessService accessService,
            HallPassService hallPassService,
            SchoolDirectory schoolDirectory) {
        this.pools = Objects.requireNonNull(pools, "pools");
        this.accessService = Objects.requireNonNull(accessService, "accessService");
        this.hallPassService = Objects.requireNonNull(hallPassService, "hallPassService");
        this.schoolDirectory = Objects.requireNonNull(schoolDirectory, "schoolDirectory");
    }

    // ---- Live Teacher & Monitor Console ---------------------------------------------------------------------

    @GetMapping("/hall-pass")
    @AuditsStudentAccess(action = "viewed_hall_pass_console")
    public String console(
            @RequestParam(name = "schoolId", required = false) Long schoolId,
            @RequestParam(name = "notice", required = false) String notice,
            @RequestParam(name = "error", required = false) String error,
            @RequestParam(name = "unavailable", required = false) String unavailable,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);

        List<Long> accessibleIds = requireAccessibleSchools(ds, actor);
        long resolvedSchoolId = resolveSchoolId(accessibleIds, schoolId);
        HallPassAccess access = accessService.accessForSchool(ds, actor, resolvedSchoolId);

        if (!access.canIssue() && !access.canMonitor() && !access.canFreezeCampus()) {
            if (access.canManageDestinations()) {
                return "redirect:/hall-pass/destinations?schoolId=" + resolvedSchoolId;
            }
            if (access.canManageEncounterGuards()) {
                return "redirect:/hall-pass/guards?schoolId=" + resolvedSchoolId;
            }
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Not authorized to access Hall Pass.");
        }

        List<SchoolOption> visibleSchools = visibleSchools(ds, accessibleIds);
        List<ActivePassView> activePasses;
        try {
            activePasses = hallPassService.listActivePassesForSchool(ds, actor, resolvedSchoolId);
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        }
        List<DestinationOccupancyRow> destinations =
                hallPassService.listDestinationsWithOccupancy(ds, resolvedSchoolId);
        CampusFreezeState freezeState = hallPassService.getFreezeState(ds, resolvedSchoolId);
        List<StudentChoice> students = access.canIssue()
                ? loadActiveStudentsForSchool(ds, resolvedSchoolId)
                : List.of();
        List<SectionChoice> sections = access.canIssue()
                ? loadSectionsForSchool(ds, actor, resolvedSchoolId)
                : List.of();

        long overdueCount = activePasses.stream().filter(ActivePassView::isOverdue).count();
        long clinicCount = activePasses.stream()
                .filter(p -> "pending_clinic".equals(p.clinicArrivalStatus())
                        || "arrived_clinic".equals(p.clinicArrivalStatus()))
                .count();
        long atCapCount = destinations.stream()
                .filter(d -> d.active() && d.atCapacity())
                .count();

        populateShellAttributes(model, tenant, visibleSchools, resolvedSchoolId, access, request);
        model.addAttribute("activePasses", activePasses);
        model.addAttribute("destinations", destinations);
        model.addAttribute("freezeState", freezeState);
        model.addAttribute("students", students);
        model.addAttribute("sections", sections);
        model.addAttribute("overdueCount", overdueCount);
        model.addAttribute("clinicCount", clinicCount);
        model.addAttribute("atCapCount", atCapCount);
        model.addAttribute("notice", notice);
        model.addAttribute("error", error);
        model.addAttribute("unavailable", unavailable);
        return "hallpass/console";
    }

    @PostMapping("/hall-pass/issue")
    @AuditsStudentAccess(action = "issued_hall_pass")
    public String issuePass(
            @RequestParam(name = "schoolId", required = false) Long schoolId,
            @RequestParam(name = "studentId", required = false) Long studentId,
            @RequestParam(name = "sisId", required = false) String sisId,
            @RequestParam("destinationId") long destinationId,
            @RequestParam(name = "originSectionId", required = false) Long originSectionId,
            @RequestParam(name = "originRoom", required = false) String originRoom,
            @RequestParam(name = "initiatedByRole", defaultValue = "teacher") String initiatedByRole,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);

        List<Long> accessibleIds = requireAccessibleSchools(ds, actor);
        long resolvedSchoolId = resolveSchoolId(accessibleIds, schoolId);
        redirect.addAttribute("schoolId", resolvedSchoolId);

        try {
            long resolvedStudentId = resolveStudentId(ds, resolvedSchoolId, studentId, sisId);
            IssuePassResult result = hallPassService.issuePass(
                    ds, actor, resolvedSchoolId, resolvedStudentId, originSectionId, originRoom,
                    destinationId, initiatedByRole);
            applyIssueOutcome(result, redirect);
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            redirect.addAttribute("error", e.getMessage());
        }
        return "redirect:/hall-pass";
    }

    @PostMapping("/hall-pass/{passId}/return")
    @AuditsStudentAccess(action = "returned_hall_pass")
    public String returnPass(
            @PathVariable("passId") long passId,
            @RequestParam(name = "schoolId", required = false) Long schoolId,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);
        if (schoolId != null && schoolId > 0) {
            redirect.addAttribute("schoolId", schoolId);
        }
        try {
            hallPassService.markReturned(ds, actor, passId);
            redirect.addAttribute("notice", "Student marked returned to class.");
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            redirect.addAttribute("error", e.getMessage());
        }
        return "redirect:/hall-pass";
    }

    @PostMapping("/hall-pass/{passId}/cancel")
    @AuditsStudentAccess(action = "cancelled_hall_pass")
    public String cancelPass(
            @PathVariable("passId") long passId,
            @RequestParam(name = "reason", required = false) String reason,
            @RequestParam(name = "schoolId", required = false) Long schoolId,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);
        if (schoolId != null && schoolId > 0) {
            redirect.addAttribute("schoolId", schoolId);
        }
        try {
            hallPassService.cancelPass(ds, actor, passId, reason);
            redirect.addAttribute("notice", "Hall pass cancelled.");
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            redirect.addAttribute("error", e.getMessage());
        }
        return "redirect:/hall-pass";
    }

    // ---- Campus Freeze Controls -----------------------------------------------------------------------------

    @PostMapping("/hall-pass/freeze")
    @AuditsStudentAccess(action = "activated_campus_pass_freeze")
    public String activateFreeze(
            @RequestParam(name = "schoolId", required = false) Long schoolId,
            @RequestParam(name = "freezeKind", defaultValue = "hold") String freezeKind,
            @RequestParam(name = "reason", required = false) String reason,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);

        List<Long> accessibleIds = requireAccessibleSchools(ds, actor);
        long resolvedSchoolId = resolveSchoolId(accessibleIds, schoolId);
        redirect.addAttribute("schoolId", resolvedSchoolId);

        try {
            hallPassService.activateFreeze(ds, actor, resolvedSchoolId, freezeKind, reason);
            redirect.addAttribute("notice", "Campus pass freeze activated. All new hall passes are paused.");
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            redirect.addAttribute("error", e.getMessage());
        }
        return "redirect:/hall-pass";
    }

    @PostMapping("/hall-pass/freeze/lift")
    @AuditsStudentAccess(action = "lifted_campus_pass_freeze")
    public String liftFreeze(
            @RequestParam(name = "schoolId", required = false) Long schoolId,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);

        List<Long> accessibleIds = requireAccessibleSchools(ds, actor);
        long resolvedSchoolId = resolveSchoolId(accessibleIds, schoolId);
        redirect.addAttribute("schoolId", resolvedSchoolId);

        try {
            hallPassService.liftFreeze(ds, actor, resolvedSchoolId);
            redirect.addAttribute("notice", "Campus pass freeze lifted. Normal hall pass movement resumed.");
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            redirect.addAttribute("error", e.getMessage());
        }
        return "redirect:/hall-pass";
    }

    // ---- Admin Destinations & Occupancy Caps ----------------------------------------------------------------

    @GetMapping("/hall-pass/destinations")
    @AuditsStudentAccess(action = "viewed_hall_pass_destinations")
    public String destinations(
            @RequestParam(name = "schoolId", required = false) Long schoolId,
            @RequestParam(name = "notice", required = false) String notice,
            @RequestParam(name = "error", required = false) String error,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);

        List<Long> accessibleIds = requireAccessibleSchools(ds, actor);
        long resolvedSchoolId = resolveSchoolId(accessibleIds, schoolId);
        HallPassAccess access = accessService.accessForSchool(ds, actor, resolvedSchoolId);
        if (!access.canManageDestinations()) {
            throw new ResponseStatusException(
                    HttpStatus.FORBIDDEN, "Not authorized to manage hall pass destinations.");
        }

        List<SchoolOption> visibleSchools = visibleSchools(ds, accessibleIds);
        List<DestinationOccupancyRow> destinations =
                hallPassService.listDestinationsWithOccupancy(ds, resolvedSchoolId);
        CampusFreezeState freezeState = hallPassService.getFreezeState(ds, resolvedSchoolId);

        populateShellAttributes(model, tenant, visibleSchools, resolvedSchoolId, access, request);
        model.addAttribute("destinations", destinations);
        model.addAttribute("freezeState", freezeState);
        model.addAttribute("notice", notice);
        model.addAttribute("error", error);
        return "hallpass/destinations";
    }

    @PostMapping("/hall-pass/destinations")
    @AuditsStudentAccess(action = "saved_hall_pass_destination")
    public String saveDestination(
            @RequestParam(name = "schoolId", required = false) Long schoolId,
            @RequestParam(name = "id", required = false) Long id,
            @RequestParam("code") String code,
            @RequestParam("name") String name,
            @RequestParam("category") String category,
            @RequestParam("maxConcurrentOccupancy") int maxConcurrentOccupancy,
            @RequestParam("maxDurationMinutes") int maxDurationMinutes,
            @RequestParam(name = "allowStudentSelfRequest", defaultValue = "false") boolean allowStudentSelfRequest,
            @RequestParam(name = "isClinicHandoff", defaultValue = "false") boolean isClinicHandoff,
            @RequestParam(name = "active", defaultValue = "false") boolean active,
            @RequestParam(name = "sortOrder", defaultValue = "100") int sortOrder,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);

        List<Long> accessibleIds = requireAccessibleSchools(ds, actor);
        long resolvedSchoolId = resolveSchoolId(accessibleIds, schoolId);
        redirect.addAttribute("schoolId", resolvedSchoolId);

        try {
            hallPassService.saveDestination(
                    ds, actor, resolvedSchoolId, id, code, name, category,
                    maxConcurrentOccupancy, maxDurationMinutes, allowStudentSelfRequest,
                    isClinicHandoff, active, sortOrder);
            redirect.addAttribute("notice", id == null ? "Destination created." : "Destination updated.");
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            redirect.addAttribute("error", e.getMessage());
        }
        return "redirect:/hall-pass/destinations";
    }

    // ---- Confidential Encounter Guards ----------------------------------------------------------------------

    @GetMapping("/hall-pass/guards")
    @AuditsStudentAccess(action = "viewed_hall_pass_encounter_guards")
    public String guards(
            @RequestParam(name = "schoolId", required = false) Long schoolId,
            @RequestParam(name = "notice", required = false) String notice,
            @RequestParam(name = "error", required = false) String error,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);

        List<Long> accessibleIds = requireAccessibleSchools(ds, actor);
        long resolvedSchoolId = resolveSchoolId(accessibleIds, schoolId);
        HallPassAccess access = accessService.accessForSchool(ds, actor, resolvedSchoolId);
        if (!access.canManageEncounterGuards()) {
            throw new ResponseStatusException(
                    HttpStatus.FORBIDDEN, "Not authorized to manage hall pass encounter guards.");
        }

        List<SchoolOption> visibleSchools = visibleSchools(ds, accessibleIds);
        List<EncounterGuardRow> guards;
        try {
            guards = hallPassService.listEncounterGuards(ds, actor, resolvedSchoolId);
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        }
        CampusFreezeState freezeState = hallPassService.getFreezeState(ds, resolvedSchoolId);
        List<StudentChoice> students = loadActiveStudentsForSchool(ds, resolvedSchoolId);

        populateShellAttributes(model, tenant, visibleSchools, resolvedSchoolId, access, request);
        model.addAttribute("guards", guards);
        model.addAttribute("students", students);
        model.addAttribute("freezeState", freezeState);
        model.addAttribute("todayIso", SchedulingClock.today().toString());
        model.addAttribute("notice", notice);
        model.addAttribute("error", error);
        return "hallpass/guards";
    }

    @PostMapping("/hall-pass/guards")
    @AuditsStudentAccess(action = "saved_hall_pass_encounter_guard")
    public String saveGuard(
            @RequestParam(name = "schoolId", required = false) Long schoolId,
            @RequestParam("studentAId") long studentAId,
            @RequestParam("studentBId") long studentBId,
            @RequestParam(name = "reasonCode", defaultValue = "safety_separation") String reasonCode,
            @RequestParam(name = "adminNotes", required = false) String adminNotes,
            @RequestParam(name = "startsOn", required = false) String startsOnRaw,
            @RequestParam(name = "endsOn", required = false) String endsOnRaw,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);

        List<Long> accessibleIds = requireAccessibleSchools(ds, actor);
        long resolvedSchoolId = resolveSchoolId(accessibleIds, schoolId);
        redirect.addAttribute("schoolId", resolvedSchoolId);

        try {
            LocalDate startsOn = parseOptionalDate(startsOnRaw, "Start date");
            LocalDate endsOn = parseOptionalDate(endsOnRaw, "End date");
            hallPassService.saveEncounterGuard(
                    ds, actor, resolvedSchoolId, studentAId, studentBId, reasonCode, adminNotes, startsOn, endsOn);
            redirect.addAttribute("notice", "Encounter guard saved.");
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            redirect.addAttribute("error", e.getMessage());
        }
        return "redirect:/hall-pass/guards";
    }

    @PostMapping("/hall-pass/guards/{guardId}/deactivate")
    @AuditsStudentAccess(action = "deactivated_hall_pass_encounter_guard")
    public String deactivateGuard(
            @PathVariable("guardId") long guardId,
            @RequestParam(name = "schoolId", required = false) Long schoolId,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);
        if (schoolId != null && schoolId > 0) {
            redirect.addAttribute("schoolId", schoolId);
        }
        try {
            hallPassService.deactivateEncounterGuard(ds, actor, guardId);
            redirect.addAttribute("notice", "Encounter guard deactivated.");
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            redirect.addAttribute("error", e.getMessage());
        }
        return "redirect:/hall-pass/guards";
    }

    // ---- Shared Helpers & Static Formatting Utilities for JTE -----------------------------------------------

    static void applyIssueOutcome(IssuePassResult result, RedirectAttributes redirect) {
        if (result == null) {
            redirect.addAttribute("error", "Unable to issue hall pass.");
            return;
        }
        if (result.outcome() == PassOutcome.ISSUED) {
            String destName = result.pass() != null ? result.pass().destinationName() : "destination";
            redirect.addAttribute("notice", "Hall pass issued to " + destName + ".");
        } else if (result.outcome() == PassOutcome.TEMPORARILY_UNAVAILABLE) {
            redirect.addAttribute("unavailable", HallPassModels.NEUTRAL_UNAVAILABLE_MESSAGE);
        } else {
            redirect.addAttribute("error", result.message());
        }
    }

    List<Long> requireAccessibleSchools(DataSource ds, long actor) {
        if (!accessService.isModuleEnabled(ds)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Digital Hall Pass is not enabled.");
        }
        List<Long> ids = accessService.accessibleSchoolIds(ds, actor);
        if (ids.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Not authorized to access Hall Pass.");
        }
        return ids;
    }

    static long resolveSchoolId(List<Long> accessibleIds, Long requestedSchoolId) {
        if (requestedSchoolId != null) {
            if (!accessibleIds.contains(requestedSchoolId)) {
                throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Not authorized for the requested building.");
            }
            return requestedSchoolId;
        }
        Long shellSchoolId = UiShellContext.activeSchoolId();
        if (shellSchoolId != null && accessibleIds.contains(shellSchoolId)) {
            return shellSchoolId;
        }
        return accessibleIds.getFirst();
    }

    List<SchoolOption> visibleSchools(DataSource ds, List<Long> accessibleIds) {
        return schoolDirectory.active(ds).stream()
                .filter(sc -> accessibleIds.contains(sc.id()))
                .toList();
    }

    static String schoolNameFor(List<SchoolOption> schools, long selectedSchoolId) {
        for (SchoolOption sc : schools) {
            if (sc.id() == selectedSchoolId) {
                return sc.name();
            }
        }
        return "Assigned building";
    }

    public static List<StudentChoice> loadActiveStudentsForSchool(DataSource ds, long schoolId) {
        return JdbcClient.create(ds)
                .sql("""
                        SELECT DISTINCT st.id, st.sis_id, st.first_name, st.last_name,
                               COALESCE(st.grade_level, N'') AS grade_level
                        FROM dbo.students AS st
                        WHERE st.status = N'active'
                          AND (
                              st.school_id = ?
                              OR EXISTS (
                                  SELECT 1
                                  FROM dbo.student_schedules AS ss
                                  JOIN dbo.sections AS sec ON sec.id = ss.section_id
                                  WHERE ss.student_id = st.id
                                    AND ss.status = N'active'
                                    AND sec.active = 1
                                    AND (sec.school_id = ? OR sec.host_school_id = ?)
                              )
                          )
                        ORDER BY st.last_name ASC, st.first_name ASC, st.id ASC
                        """)
                .params(schoolId, schoolId, schoolId)
                .query((rs, n) -> new StudentChoice(
                        rs.getLong("id"),
                        rs.getString("sis_id"),
                        rs.getString("last_name") + ", " + rs.getString("first_name"),
                        rs.getString("grade_level")))
                .list();
    }

    static List<SectionChoice> loadSectionsForSchool(DataSource ds, long actorUserId, long schoolId) {
        return JdbcClient.create(ds)
                .sql("""
                        SELECT sec.id,
                               COALESCE(c.course_code, N'SEC') AS course_code,
                               COALESCE(sec.section_number, N'') AS section_number,
                               COALESCE(sec.room, N'') AS room,
                               CASE WHEN EXISTS (
                                   SELECT 1 FROM dbo.section_teachers AS st
                                   WHERE st.section_id = sec.id
                                     AND st.user_id = ?
                                     AND st.active = 1
                               ) THEN 0 ELSE 1 END AS teacher_priority
                        FROM dbo.sections AS sec
                        JOIN dbo.courses AS c ON c.id = sec.course_id
                        WHERE sec.active = 1
                          AND (sec.school_id = ? OR sec.host_school_id = ?)
                        ORDER BY teacher_priority ASC, c.course_code ASC, sec.section_number ASC, sec.id ASC
                        """)
                .params(actorUserId, schoolId, schoolId)
                .query((rs, n) -> {
                    String code = rs.getString("course_code");
                    String num = rs.getString("section_number");
                    String room = rs.getString("room");
                    StringBuilder label = new StringBuilder(code);
                    if (num != null && !num.isBlank()) {
                        label.append(" §").append(num);
                    }
                    if (room != null && !room.isBlank()) {
                        label.append(" · Room ").append(room);
                    }
                    return new SectionChoice(rs.getLong("id"), label.toString(), room == null ? "" : room);
                })
                .list();
    }

    static long resolveStudentId(DataSource ds, long schoolId, Long studentId, String sisId) {
        if (studentId != null && studentId > 0) {
            return studentId;
        }
        if (sisId != null && !sisId.isBlank()) {
            return JdbcClient.create(ds)
                    .sql("""
                            SELECT TOP (1) st.id
                            FROM dbo.students AS st
                            WHERE st.sis_id = ?
                              AND st.status = N'active'
                              AND (
                                  st.school_id = ?
                                  OR EXISTS (
                                      SELECT 1
                                      FROM dbo.student_schedules AS ss
                                      JOIN dbo.sections AS sec ON sec.id = ss.section_id
                                      WHERE ss.student_id = st.id
                                        AND ss.status = N'active'
                                        AND sec.active = 1
                                        AND (sec.school_id = ? OR sec.host_school_id = ?)
                                  )
                              )
                            ORDER BY st.id ASC
                            """)
                    .params(sisId.trim(), schoolId, schoolId, schoolId)
                    .query(Long.class)
                    .optional()
                    .orElseThrow(() -> new IllegalArgumentException("No active student matched that ID in this building."));
        }
        throw new IllegalArgumentException("Select a student or enter a student ID.");
    }

    private void populateShellAttributes(
            Model model,
            TenantDescriptor tenant,
            List<SchoolOption> visibleSchools,
            long resolvedSchoolId,
            HallPassAccess access,
            HttpServletRequest request) {
        model.addAttribute("districtName", tenant.displayName());
        model.addAttribute("schoolName", schoolNameFor(visibleSchools, resolvedSchoolId));
        model.addAttribute("privacyBlurred", PrivacyBlurFilter.isBlurred(request));
        model.addAttribute("currentPath", requestPath(request));
        model.addAttribute("schools", visibleSchools);
        model.addAttribute("selectedSchoolId", resolvedSchoolId);
        model.addAttribute("access", access);
    }

    static long requireActor(HttpServletRequest request) {
        var auth = TemplateSecurity.currentUser();
        if (auth != null && auth.userId() > 0) {
            return auth.userId();
        }
        if (request.getAttribute(AccessLogInterceptor.USER_ID_ATTRIBUTE) instanceof Number id && id.longValue() > 0) {
            return id.longValue();
        }
        throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Sign in to continue.");
    }

    static void noStore(HttpServletResponse response) {
        response.setHeader(HttpHeaders.CACHE_CONTROL, "private, no-store");
        response.setHeader(HttpHeaders.VARY, "Cookie");
    }

    static String requestPath(HttpServletRequest request) {
        String q = request.getQueryString();
        return q == null || q.isEmpty() ? request.getRequestURI() : request.getRequestURI() + "?" + q;
    }

    private static LocalDate parseOptionalDate(String raw, String label) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return LocalDate.parse(raw.trim());
        } catch (DateTimeParseException e) {
            throw new IllegalArgumentException(label + " must be a valid YYYY-MM-DD date.");
        }
    }

    /** Rounds occupancy percentage to nearest 5% bucket (0..100) for CSP-safe CSS classes (zero inline style). */
    public static int occupancyBucket(int activeCount, int maxConcurrentOccupancy) {
        if (maxConcurrentOccupancy <= 0 || activeCount <= 0) {
            return 0;
        }
        int pct = (int) Math.round((activeCount * 100.0) / maxConcurrentOccupancy);
        int clamped = Math.max(0, Math.min(100, pct));
        return ((clamped + 2) / 5) * 5;
    }

    public static String categoryLabel(String category) {
        if (category == null) {
            return "Other";
        }
        return switch (category) {
            case "restroom" -> "Restroom";
            case "clinic" -> "Health Room";
            case "counseling" -> "Counseling";
            case "library" -> "Library";
            case "main_desk" -> "Main Desk";
            case "water" -> "Water";
            default -> "Other";
        };
    }

    public static String freezeKindLabel(String kind) {
        if (kind == null) {
            return "Campus Hold";
        }
        return switch (kind) {
            case "lockdown" -> "Lockdown";
            case "hold" -> "Hold in Place";
            case "shelter" -> "Shelter";
            case "testing" -> "Testing Quiet Hold";
            default -> kind;
        };
    }

    public static String guardReasonLabel(String reasonCode) {
        if (reasonCode == null) {
            return "Safety separation";
        }
        return switch (reasonCode) {
            case "safety_separation" -> "Safety separation";
            case "no_contact_plan" -> "No-contact plan";
            case "admin_directive" -> "Administrative directive";
            case "counseling_plan" -> "Counseling plan";
            case "other" -> "Other";
            default -> reasonCode;
        };
    }

    public static String formatClock(Instant instant) {
        if (instant == null) {
            return "—";
        }
        return CLOCK_FMT.format(instant.atZone(SchedulingClock.districtZone()));
    }

    public static String formatRemaining(long remainingSeconds) {
        boolean overdue = remainingSeconds < 0;
        long abs = Math.abs(remainingSeconds);
        long hours = abs / 3600;
        long mins = (abs % 3600) / 60;
        long secs = abs % 60;
        String dur = hours > 0
                ? String.format("%d:%02d:%02d", hours, mins, secs)
                : String.format("%02d:%02d", mins, secs);
        return overdue ? "Overdue +" + dur : dur + " left";
    }
}
