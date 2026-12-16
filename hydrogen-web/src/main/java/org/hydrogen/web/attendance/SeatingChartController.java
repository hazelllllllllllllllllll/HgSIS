package org.hydrogen.web.attendance;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.hydrogen.core.role.ConditionalOnHydrogenRole;
import org.hydrogen.core.role.HydrogenRole;
import org.hydrogen.domain.attendance.AttendanceAccessService;
import org.hydrogen.domain.attendance.SeatingChartModels;
import org.hydrogen.domain.attendance.SeatingChartModels.SeatingChartAccessDeniedException;
import org.hydrogen.domain.attendance.SeatingChartModels.SeatingChartView;
import org.hydrogen.domain.attendance.SeatingChartModels.SeatingMutationResult;
import org.hydrogen.domain.attendance.SeatingChartService;
import org.hydrogen.domain.attendance.TakeClassAttendanceService;
import org.hydrogen.domain.classes.ClassWorkspaceModels;
import org.hydrogen.domain.classes.ClassWorkspaceService;
import org.hydrogen.domain.grading.gradebook.GradebookModels.AccessibleSection;
import org.hydrogen.domain.grading.gradebook.GradebookService;
import org.hydrogen.web.audit.AuditsStudentAccess;
import org.hydrogen.web.ui.PrivacyBlurFilter;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.ModelAndView;

/**
 * Track 2C Visual Classroom Seating Chart &amp; Roll-Call web controller
 * ({@code /attendance/sections/{sectionId}/seating}).
 *
 * <p>Enforces the Smart-Board-Safe Privacy Invariant: default mode loads zero health/IEP/504/EL badges;
 * opt-in Private Desk Mode ({@code ?deskMode=1}) is server-side forced OFF whenever
 * {@link PrivacyBlurFilter#isBlurred(HttpServletRequest)} is {@code true}.
 */
@Controller
@ConditionalOnHydrogenRole(HydrogenRole.WEB)
@RequestMapping("/attendance/sections/{sectionId}/seating")
@AuditsStudentAccess(action = "seating_chart")
public class SeatingChartController {

    private static final String NOTICE_ATTR = "hydrogen.attendance.seating.notice";
    private static final String ERROR_ATTR = "hydrogen.attendance.seating.error";

    private final AttendanceWeb web;
    private final AttendanceAccessService access;
    private final SeatingChartService seatingService;
    private final GradebookService gradebook;
    private final ClassWorkspaceService classWorkspace;

    public SeatingChartController(
            AttendanceWeb web,
            AttendanceAccessService access,
            SeatingChartService seatingService) {
        this(web, access, seatingService, null, null);
    }

    public SeatingChartController(
            AttendanceWeb web,
            AttendanceAccessService access,
            SeatingChartService seatingService,
            ObjectProvider<GradebookService> gradebookProvider) {
        this(web, access, seatingService, gradebookProvider, null);
    }

    @Autowired
    public SeatingChartController(
            AttendanceWeb web,
            AttendanceAccessService access,
            SeatingChartService seatingService,
            ObjectProvider<GradebookService> gradebookProvider,
            ObjectProvider<ClassWorkspaceService> classWorkspaceProvider) {
        this.web = web;
        this.access = access;
        this.seatingService = seatingService;
        this.gradebook = gradebookProvider != null ? gradebookProvider.getIfAvailable() : null;
        this.classWorkspace = classWorkspaceProvider != null ? classWorkspaceProvider.getIfAvailable() : null;
    }

    @ExceptionHandler(SeatingChartAccessDeniedException.class)
    public void handleDenied(SeatingChartAccessDeniedException ex) {
        throw new ResponseStatusException(HttpStatus.FORBIDDEN, ex.getMessage());
    }

    @GetMapping("")
    @AuditsStudentAccess(action = "viewed_seating_chart")
    public ModelAndView show(
            @PathVariable("sectionId") long sectionId,
            @RequestParam(name = "date", required = false) String dateParam,
            @RequestParam(name = "deskMode", required = false) String deskModeParam,
            HttpServletRequest request,
            HttpServletResponse response) {
        web.noStore(response);
        long actor = AttendanceWeb.actor(request);
        LocalDate date = AttendanceWeb.parseDateOrDefault(dateParam, access.today());
        boolean requestedDeskMode = AttendanceWeb.ticked(deskModeParam);
        boolean privacyBlurred = PrivacyBlurFilter.isBlurred(request);

        SeatingChartView chart = seatingService
                .loadSeatingChart(web.ds(), actor, sectionId, date, requestedDeskMode, privacyBlurred)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));

        return web.page("attendance/seating_chart",
                chartModel(request, actor, chart, takeSessionAttr(request, NOTICE_ATTR), takeSessionAttr(request, ERROR_ATTR)));
    }

    @GetMapping("/switch")
    @AuditsStudentAccess(action = "switched_seating_chart_section")
    public ModelAndView switchSection(
            @PathVariable("sectionId") long sectionId,
            @RequestParam(name = "targetSectionId", required = false) String targetSectionParam,
            @RequestParam(name = "date", required = false) String dateParam,
            @RequestParam(name = "deskMode", required = false) String deskModeParam,
            HttpServletRequest request,
            HttpServletResponse response) {
        web.noStore(response);
        AttendanceWeb.actor(request);
        Long parsedTarget = AttendanceWeb.parseLongOrNull(targetSectionParam);
        long targetSectionId = parsedTarget != null ? parsedTarget : sectionId;
        LocalDate date = AttendanceWeb.parseDateOrDefault(dateParam, access.today());
        boolean deskMode = AttendanceWeb.ticked(deskModeParam) && !PrivacyBlurFilter.isBlurred(request);
        return web.redirect(seatingUrl(targetSectionId, date, deskMode));
    }

    @PostMapping({"/grid", "/dimensions"})
    @AuditsStudentAccess(action = "updated_seating_chart_grid")
    public ModelAndView updateGrid(
            @PathVariable("sectionId") long sectionId,
            @RequestParam Map<String, String> form,
            HttpServletRequest request,
            HttpServletResponse response) {
        web.noStore(response);
        long actor = AttendanceWeb.actor(request);
        LocalDate date = AttendanceWeb.parseDateOrDefault(form.get("date"), access.today());
        boolean deskMode = AttendanceWeb.ticked(form.get("deskMode"));

        Integer rows = AttendanceWeb.parseIntOrNull(form.get("rowsCount"));
        Integer cols = AttendanceWeb.parseIntOrNull(form.get("colsCount"));
        String label = AttendanceWeb.clean(form.get("layoutLabel"));

        if (rows == null || cols == null) {
            flashSessionAttr(request, ERROR_ATTR, "Select valid row and column counts.");
            return web.redirect(seatingUrl(sectionId, date, deskMode));
        }

        SeatingMutationResult result = seatingService.saveGridDimensions(
                web.ds(), actor, sectionId, rows, cols, label);
        if (!result.ok()) {
            flashSessionAttr(request, ERROR_ATTR, result.error());
        } else {
            flashSessionAttr(request, NOTICE_ATTR, result.message());
        }
        return web.redirect(seatingUrl(sectionId, date, deskMode));
    }

    @PostMapping("/assign")
    @AuditsStudentAccess(action = "assigned_seating_chart_seat")
    public Object assignSeat(
            @PathVariable("sectionId") long sectionId,
            @RequestParam Map<String, String> form,
            HttpServletRequest request,
            HttpServletResponse response) {
        web.noStore(response);
        long actor = AttendanceWeb.actor(request);
        LocalDate date = AttendanceWeb.parseDateOrDefault(form.get("date"), access.today());
        boolean deskMode = AttendanceWeb.ticked(form.get("deskMode"));

        Long studentId = AttendanceWeb.parseLongOrNull(form.get("studentId"));
        int[] coord = resolveCoordinate(form.get("coordinate"), form.get("seatRow"), form.get("seatCol"));
        if (coord == null) {
            if (AttendanceWeb.wantsJson(request)) {
                return ResponseEntity.status(HttpStatus.UNPROCESSABLE_ENTITY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .body(Map.of("ok", false, "error", "Select a valid seat coordinate."));
            }
            flashSessionAttr(request, ERROR_ATTR, "Select a valid seat coordinate.");
            return web.redirect(seatingUrl(sectionId, date, deskMode));
        }

        SeatingMutationResult result = seatingService.assignOrSwapSeat(
                web.ds(), actor, sectionId, studentId, coord[0], coord[1]);
        if (AttendanceWeb.wantsJson(request)) {
            HttpStatus status = result.ok() ? HttpStatus.OK : HttpStatus.UNPROCESSABLE_ENTITY;
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("ok", result.ok());
            if (result.ok()) {
                body.put("message", result.message());
            } else {
                body.put("error", result.error());
            }
            return ResponseEntity.status(status).contentType(MediaType.APPLICATION_JSON).body(body);
        }

        if (!result.ok()) {
            flashSessionAttr(request, ERROR_ATTR, result.error());
        } else {
            flashSessionAttr(request, NOTICE_ATTR, result.message());
        }
        return web.redirect(seatingUrl(sectionId, date, deskMode));
    }

    @PostMapping("/swap")
    @AuditsStudentAccess(action = "swapped_seating_chart_seats")
    public ModelAndView swapSeats(
            @PathVariable("sectionId") long sectionId,
            @RequestParam Map<String, String> form,
            HttpServletRequest request,
            HttpServletResponse response) {
        web.noStore(response);
        long actor = AttendanceWeb.actor(request);
        LocalDate date = AttendanceWeb.parseDateOrDefault(form.get("date"), access.today());
        boolean deskMode = AttendanceWeb.ticked(form.get("deskMode"));

        int[] coordA = resolveCoordinate(form.get("seatA"), form.get("rowA"), form.get("colA"));
        int[] coordB = resolveCoordinate(form.get("seatB"), form.get("rowB"), form.get("colB"));
        if (coordA == null || coordB == null) {
            flashSessionAttr(request, ERROR_ATTR, "Select two valid seats to swap.");
            return web.redirect(seatingUrl(sectionId, date, deskMode));
        }

        SeatingMutationResult result = seatingService.swapSeatCoordinates(
                web.ds(), actor, sectionId, coordA[0], coordA[1], coordB[0], coordB[1]);
        if (!result.ok()) {
            flashSessionAttr(request, ERROR_ATTR, result.error());
        } else {
            flashSessionAttr(request, NOTICE_ATTR, result.message());
        }
        return web.redirect(seatingUrl(sectionId, date, deskMode));
    }

    @PostMapping("/unassign")
    @AuditsStudentAccess(action = "unassigned_seating_chart_seat")
    public ModelAndView unassignSeat(
            @PathVariable("sectionId") long sectionId,
            @RequestParam Map<String, String> form,
            HttpServletRequest request,
            HttpServletResponse response) {
        web.noStore(response);
        long actor = AttendanceWeb.actor(request);
        LocalDate date = AttendanceWeb.parseDateOrDefault(form.get("date"), access.today());
        boolean deskMode = AttendanceWeb.ticked(form.get("deskMode"));

        int[] coord = resolveCoordinate(form.get("coordinate"), form.get("seatRow"), form.get("seatCol"));
        if (coord == null) {
            flashSessionAttr(request, ERROR_ATTR, "Select an occupied seat to clear.");
            return web.redirect(seatingUrl(sectionId, date, deskMode));
        }

        SeatingMutationResult result = seatingService.assignOrSwapSeat(
                web.ds(), actor, sectionId, null, coord[0], coord[1]);
        if (!result.ok()) {
            flashSessionAttr(request, ERROR_ATTR, result.error());
        } else {
            flashSessionAttr(request, NOTICE_ATTR, result.message());
        }
        return web.redirect(seatingUrl(sectionId, date, deskMode));
    }

    @PostMapping("/auto-fill")
    @AuditsStudentAccess(action = "autofilled_seating_chart")
    public ModelAndView autoFill(
            @PathVariable("sectionId") long sectionId,
            @RequestParam Map<String, String> form,
            HttpServletRequest request,
            HttpServletResponse response) {
        web.noStore(response);
        long actor = AttendanceWeb.actor(request);
        LocalDate date = AttendanceWeb.parseDateOrDefault(form.get("date"), access.today());
        boolean deskMode = AttendanceWeb.ticked(form.get("deskMode"));

        SeatingMutationResult result = seatingService.autoFillAlphabetically(web.ds(), actor, sectionId, date);
        if (!result.ok()) {
            flashSessionAttr(request, ERROR_ATTR, result.error());
        } else {
            flashSessionAttr(request, NOTICE_ATTR, result.message());
        }
        return web.redirect(seatingUrl(sectionId, date, deskMode));
    }

    @PostMapping("/clear")
    @AuditsStudentAccess(action = "cleared_seating_chart")
    public ModelAndView clearAll(
            @PathVariable("sectionId") long sectionId,
            @RequestParam Map<String, String> form,
            HttpServletRequest request,
            HttpServletResponse response) {
        web.noStore(response);
        long actor = AttendanceWeb.actor(request);
        LocalDate date = AttendanceWeb.parseDateOrDefault(form.get("date"), access.today());
        boolean deskMode = AttendanceWeb.ticked(form.get("deskMode"));

        SeatingMutationResult result = seatingService.clearAllSeats(web.ds(), actor, sectionId);
        if (!result.ok()) {
            flashSessionAttr(request, ERROR_ATTR, result.error());
        } else {
            flashSessionAttr(request, NOTICE_ATTR, result.message());
        }
        return web.redirect(seatingUrl(sectionId, date, deskMode));
    }

    @PostMapping({"/mark", "/attendance"})
    @AuditsStudentAccess(action = "recorded_seating_chart_attendance")
    public ModelAndView submitMarks(
            @PathVariable("sectionId") long sectionId,
            @RequestParam Map<String, String> form,
            HttpServletRequest request,
            HttpServletResponse response) {
        web.noStore(response);
        long actor = AttendanceWeb.actor(request);
        LocalDate today = access.today();
        LocalDate date = AttendanceWeb.parseDateOrDefault(form.get("date"), today);
        boolean deskMode = AttendanceWeb.ticked(form.get("deskMode"));
        boolean privacyBlurred = PrivacyBlurFilter.isBlurred(request);
        Map<Long, TakeClassAttendanceService.MarkInput> marks = TeacherAttendanceController.parseMarks(form);

        boolean teacher = access.isAssignedTeacher(web.ds(), actor, sectionId, date);
        boolean inWindow = !date.isAfter(today)
                && !date.isBefore(today.minusDays(TeacherAttendanceController.TEACHER_DAYS_BACK));
        if (!(teacher && inWindow) && !access.canRecordClerkMarksForSection(web.ds(), actor, sectionId)) {
            if (!teacher) {
                throw new ResponseStatusException(HttpStatus.FORBIDDEN);
            }
            String why = date.isAfter(today)
                    ? "Attendance cannot be taken for a future date (" + date + ")."
                    : "Attendance for " + date + " is more than "
                            + TeacherAttendanceController.TEACHER_DAYS_BACK
                            + " days ago; ask the Attendance Desk to change it.";
            SeatingChartView chart = seatingService
                    .loadSeatingChart(web.ds(), actor, sectionId, date, deskMode, privacyBlurred)
                    .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
            return web.refused("attendance/seating_chart", chartModel(request, actor, chart, null, why));
        }

        TakeClassAttendanceService.SubmitResult result =
                seatingService.submitSeatingRollCall(web.ds(), actor, sectionId, date, marks);
        if (!result.ok()) {
            SeatingChartView chart = seatingService
                    .loadSeatingChart(web.ds(), actor, sectionId, date, deskMode, privacyBlurred)
                    .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
            return web.refused("attendance/seating_chart", chartModel(request, actor, chart, null, result.error()));
        }

        flashSessionAttr(request, NOTICE_ATTR, result.skippedLockedCount() > 0
                ? "Attendance submitted for " + date + ": " + result.savedCount() + " marks saved. "
                        + result.skippedLockedCount() + " locked by Attendance Desk were preserved unchanged."
                : "Attendance submitted for " + date + ": " + result.savedCount() + " marks saved.");
        return web.redirect(seatingUrl(sectionId, date, deskMode && !privacyBlurred));
    }

    // ---- Helpers --------------------------------------------------------------------------------------------

    private Map<String, Object> chartModel(
            HttpServletRequest request, long actor, SeatingChartView chart, String notice, String error) {
        boolean blurred = PrivacyBlurFilter.isBlurred(request);
        Map<String, Object> model = AttendanceWeb.model();
        model.put("districtName", web.tenant().displayName());
        model.put("privacyBlurred", blurred);
        model.put("currentPath", seatingUrl(chart.sectionId(), chart.attendanceDate(), chart.deskModeActive()));
        model.put("chart", chart);
        model.put("codeOptions", TeacherAttendanceController.codeOptions(chart.teacherCodes()));
        model.put("accessibleSections", loadAccessibleSections(actor));
        model.put("classHeader", loadClassHeader(actor, chart.sectionId()));
        model.put("notice", notice);
        model.put("error", error);
        return model;
    }

    private List<AccessibleSection> loadAccessibleSections(long actor) {
        if (gradebook == null) {
            return List.of();
        }
        return gradebook.listAccessibleSections(web.ds(), actor);
    }

    private ClassWorkspaceModels.ClassHeaderContext loadClassHeader(long actor, long sectionId) {
        if (classWorkspace == null) {
            return null;
        }
        return classWorkspace.loadHeaderContext(web.ds(), actor, sectionId).orElse(null);
    }

    private static int[] resolveCoordinate(String coordParam, String rowParam, String colParam) {
        if (coordParam != null && !coordParam.isBlank()) {
            return SeatingChartModels.parseCoordinate(coordParam);
        }
        Integer r = AttendanceWeb.parseIntOrNull(rowParam);
        Integer c = AttendanceWeb.parseIntOrNull(colParam);
        if (r == null || c == null || r < 1 || r > 12 || c < 1 || c > 12) {
            return null;
        }
        return new int[] {r, c};
    }

    private static String seatingUrl(long sectionId, LocalDate date, boolean deskMode) {
        StringBuilder sb = new StringBuilder("/attendance/sections/").append(sectionId)
                .append("/seating?date=").append(date);
        if (deskMode) {
            sb.append("&deskMode=1");
        }
        return sb.toString();
    }

    private static void flashSessionAttr(HttpServletRequest request, String key, String value) {
        if (value != null && !value.isBlank()) {
            request.getSession(true).setAttribute(key, value);
        }
    }

    private static String takeSessionAttr(HttpServletRequest request, String key) {
        HttpSession session = request.getSession(false);
        if (session == null) {
            return null;
        }
        Object val = session.getAttribute(key);
        if (val != null) {
            session.removeAttribute(key);
        }
        return val instanceof String s ? s : null;
    }
}
