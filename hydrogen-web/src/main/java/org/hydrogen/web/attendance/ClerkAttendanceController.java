package org.hydrogen.web.attendance;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.hydrogen.core.role.ConditionalOnHydrogenRole;
import org.hydrogen.core.role.HydrogenRole;
import org.hydrogen.domain.attendance.AttendanceAccessService;
import org.hydrogen.domain.attendance.AttendanceCodeRepository;
import org.hydrogen.domain.attendance.AttendanceQueryService;
import org.hydrogen.domain.attendance.RecordClerkMarkService;
import org.hydrogen.domain.attendance.ReviewAbsenceExcuseService;
import org.hydrogen.web.audit.AuditsStudentAccess;
import org.hydrogen.web.ui.PrivacyBlurFilter;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.ModelAndView;

/**
 * Attendance Desk console ({@code /attendance/clerk}), clerk mark overrides ({@code /attendance/clerk/mark}),
 * barcode check-in/tardy scans ({@code POST /attendance/barcode}), and sibling absence excuse review
 * ({@code /attendance/excuses}).
 */
@Controller
@ConditionalOnHydrogenRole(HydrogenRole.WEB)
@RequestMapping("/attendance")
@AuditsStudentAccess(action = "attendance_desk")
public class ClerkAttendanceController {

    private final AttendanceWeb web;
    private final AttendanceAccessService access;
    private final AttendanceCodeRepository codes;
    private final AttendanceQueryService queries;
    private final RecordClerkMarkService clerkMarks;
    private final ReviewAbsenceExcuseService excuses;

    public ClerkAttendanceController(
            AttendanceWeb web,
            AttendanceAccessService access,
            AttendanceCodeRepository codes,
            AttendanceQueryService queries,
            RecordClerkMarkService clerkMarks,
            ReviewAbsenceExcuseService excuses) {
        this.web = web;
        this.access = access;
        this.codes = codes;
        this.queries = queries;
        this.clerkMarks = clerkMarks;
        this.excuses = excuses;
    }

    // ---- Clerk desk ---------------------------------------------------------------------------------

    @GetMapping("/clerk")
    @AuditsStudentAccess(action = "viewed_attendance_desk")
    public ModelAndView clerkDesk(
            @RequestParam(name = "date", required = false) String dateParam,
            @RequestParam(name = "schoolId", required = false) String schoolIdParam,
            HttpServletRequest request,
            HttpServletResponse response) {
        web.noStore(response);
        long actor = AttendanceWeb.actor(request);
        AttendanceAccessService.SchoolAccess deskAccess = access.deskViewAccess(web.ds(), actor);
        if (!deskAccess.hasAny()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        }
        Long schoolFilter = AttendanceWeb.parseLongOrNull(schoolIdParam);
        if (schoolFilter != null && !deskAccess.covers(schoolFilter)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        }
        LocalDate date = AttendanceWeb.parseDateOrDefault(dateParam, access.today());
        return web.page("attendance/clerk_desk", deskModel(
                request, actor, deskAccess, schoolFilter, date, AttendanceWeb.takeNotice(request, AttendanceWeb.NoticePage.DESK), null));
    }

    @PostMapping("/clerk/mark")
    @AuditsStudentAccess(action = "recorded_clerk_attendance")
    public ModelAndView recordClerkMark(
            @RequestParam Map<String, String> form,
            HttpServletRequest request,
            HttpServletResponse response) {
        web.noStore(response);
        long actor = AttendanceWeb.actor(request);
        AttendanceAccessService.SchoolAccess writeAccess = access.clerkWriteAccess(web.ds(), actor);
        if (!writeAccess.hasAny()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        }

        LocalDate date = AttendanceWeb.parseDateOrDefault(form.get("date"), access.today());
        Long schoolFilter = AttendanceWeb.parseLongOrNull(form.get("schoolId"));
        Long studentId = AttendanceWeb.parseLongOrNull(form.get("studentId"));
        Long sectionId = AttendanceWeb.parseLongOrNull(form.get("sectionId"));
        String action = AttendanceWeb.clean(form.get("action"));

        if (studentId == null) {
            return web.refused("attendance/clerk_desk", deskModel(
                    request, actor, access.deskViewAccess(web.ds(), actor), schoolFilter, date,
                    null, "Select a student before saving a clerk mark."));
        }

        if ("unlock".equalsIgnoreCase(action) && sectionId != null) {
            var unlock = clerkMarks.unlockMark(web.ds(), actor, studentId, sectionId, date);
            if (!unlock.ok()) {
                return web.refused("attendance/clerk_desk", deskModel(
                        request, actor, access.deskViewAccess(web.ds(), actor), schoolFilter, date,
                        null, unlock.error()));
            }
            AttendanceWeb.flashNotice(request, AttendanceWeb.NoticePage.DESK, "Unlocked clerk mark.");
            return web.redirect(deskRedirect(date, schoolFilter));
        }

        String code = AttendanceWeb.clean(form.get("attendanceCode"));
        boolean lock = lockRequested(request);
        Integer minutesPresent = AttendanceWeb.parseIntOrNull(form.get("minutesPresent"));
        String comment = AttendanceWeb.clean(form.get("comment"));
        List<Long> sectionIds = sectionId == null ? List.of() : List.of(sectionId);

        var result = clerkMarks.recordMark(
                web.ds(),
                actor,
                new RecordClerkMarkService.ClerkMarkRequest(
                        studentId, date, code, sectionIds, lock, minutesPresent, comment, "clerk"));
        if (!result.ok()) {
            return web.refused("attendance/clerk_desk", deskModel(
                    request, actor, access.deskViewAccess(web.ds(), actor), schoolFilter, date,
                    null, result.error()));
        }

        String msg = "Recorded " + code + " across " + result.updatedCount() + " period(s)"
                + (lock ? " (locked by Attendance Desk)." : ".");
        AttendanceWeb.flashNotice(request, AttendanceWeb.NoticePage.DESK, msg);
        return web.redirect(deskRedirect(date, schoolFilter));
    }

    /**
     * The desk form sends a hidden {@code lock=false} and, when the box is ticked, {@code lock=true} as well; so any
     * ticked value locks and an unticked box does not. A caller that sends no {@code lock} at all gets a lock.
     */
    static boolean lockRequested(HttpServletRequest request) {
        String[] values = request.getParameterValues("lock");
        if (values == null || values.length == 0) {
            return true;
        }
        for (String v : values) {
            if (AttendanceWeb.ticked(v)) {
                return true;
            }
        }
        return false;
    }

    // ---- Barcode Check-In / Tardy -------------------------------------------------------------------

    @PostMapping("/barcode")
    @AuditsStudentAccess(action = "recorded_barcode_checkin")
    public Object barcodeCheckIn(
            @RequestParam Map<String, String> form,
            HttpServletRequest request,
            HttpServletResponse response) {
        web.noStore(response);
        long actor = AttendanceWeb.actor(request);
        AttendanceAccessService.SchoolAccess writeAccess = access.clerkWriteAccess(web.ds(), actor);
        if (!writeAccess.hasAny()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        }

        Long schoolId = AttendanceWeb.parseLongOrNull(form.get("schoolId"));
        if (schoolId != null && !writeAccess.covers(schoolId)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        }
        String sisId = AttendanceWeb.clean(form.get("sisId"));
        LocalDate date = AttendanceWeb.parseDateOrDefault(form.get("date"), access.today());
        LocalTime scanTime = AttendanceWeb.parseTimeOrNull(form.get("scanTime"));
        String reasonCode = AttendanceWeb.clean(form.get("reasonCode"));
        String comment = AttendanceWeb.clean(form.get("comment"));

        var result = clerkMarks.recordBarcodeCheckIn(
                web.ds(), actor, schoolId, sisId, date, scanTime, reasonCode, comment);

        if (AttendanceWeb.wantsJson(request)) {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("ok", result.ok());
            if (result.ok()) {
                body.put("studentId", result.studentId());
                body.put("sisId", result.sisId());
                body.put("studentName", result.studentName());
                body.put("sectionId", result.sectionId());
                body.put("sectionLabel", result.sectionLabel());
                body.put("periodCode", result.periodCode());
                body.put("attendanceCode", result.attendanceCode());
                body.put("minutesPresent", result.minutesPresent());
                body.put("minutesPossible", result.minutesPossible());
                body.put("dailyStatus", result.dailyAttendance() == null ? null : result.dailyAttendance().dailyStatus());
                return ResponseEntity.ok().contentType(MediaType.APPLICATION_JSON).body(body);
            }
            body.put("error", result.error());
            return ResponseEntity.status(HttpStatus.UNPROCESSABLE_ENTITY)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(body);
        }

        if (!result.ok()) {
            return web.refused("attendance/clerk_desk", deskModel(
                    request, actor, access.deskViewAccess(web.ds(), actor), schoolId, date, null, result.error()));
        }

        // The notice names the student, so it travels in the session, never in the redirect URL.
        AttendanceWeb.flashNotice(request, AttendanceWeb.NoticePage.DESK, "Barcode check-in: " + result.studentName() + " (" + result.sisId()
                + ") marked " + result.attendanceCode() + " in " + result.sectionLabel()
                + " (" + result.minutesPresent() + "/" + result.minutesPossible() + " min).");
        return web.redirect(deskRedirect(date, schoolId));
    }

    /** Barcode check-out (early dismissal): desk staff only, scoped lookup, one generic answer for any miss. */
    @PostMapping("/barcode/checkout")
    @AuditsStudentAccess(action = "recorded_barcode_checkout")
    public Object barcodeCheckOut(
            @RequestParam Map<String, String> form,
            HttpServletRequest request,
            HttpServletResponse response) {
        web.noStore(response);
        long actor = AttendanceWeb.actor(request);
        AttendanceAccessService.SchoolAccess writeAccess = access.clerkWriteAccess(web.ds(), actor);
        if (!writeAccess.hasAny()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        }
        Long schoolId = AttendanceWeb.parseLongOrNull(form.get("schoolId"));
        if (schoolId != null && !writeAccess.covers(schoolId)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        }
        LocalDate date = AttendanceWeb.parseDateOrDefault(form.get("date"), access.today());
        var result = clerkMarks.recordBarcodeCheckOut(
                web.ds(),
                actor,
                schoolId,
                AttendanceWeb.clean(form.get("sisId")),
                date,
                AttendanceWeb.parseTimeOrNull(form.get("scanTime")),
                AttendanceWeb.clean(form.get("reasonCode")),
                AttendanceWeb.clean(form.get("comment")));

        if (AttendanceWeb.wantsJson(request)) {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("ok", result.ok());
            if (result.ok()) {
                body.put("studentId", result.studentId());
                body.put("sisId", result.sisId());
                body.put("studentName", result.studentName());
                body.put("periodsUpdated", result.periodsUpdated());
                body.put("attendanceCode", result.attendanceCode());
                body.put("dailyStatus", result.dailyAttendance() == null ? null : result.dailyAttendance().dailyStatus());
                return ResponseEntity.ok().contentType(MediaType.APPLICATION_JSON).body(body);
            }
            body.put("error", result.error());
            return ResponseEntity.status(HttpStatus.UNPROCESSABLE_ENTITY).contentType(MediaType.APPLICATION_JSON).body(body);
        }
        if (!result.ok()) {
            return web.refused("attendance/clerk_desk", deskModel(
                    request, actor, access.deskViewAccess(web.ds(), actor), schoolId, date, null, result.error()));
        }
        AttendanceWeb.flashNotice(request, AttendanceWeb.NoticePage.DESK, "Barcode check-out: " + result.studentName() + " (" + result.sisId()
                + ") checked out; " + result.periodsUpdated() + " period(s) updated.");
        return web.redirect(deskRedirect(date, schoolId));
    }

    // ---- Absence Excuses & Sibling Batching ---------------------------------------------------------

    @GetMapping("/excuses")
    @AuditsStudentAccess(action = "viewed_absence_excuses")
    public ModelAndView excusesIndex(
            @RequestParam(name = "schoolId", required = false) String schoolIdParam,
            @RequestParam(name = "studentId", required = false) String studentIdParam,
            @RequestParam(name = "status", required = false) String statusParam,
            HttpServletRequest request,
            HttpServletResponse response) {
        web.noStore(response);
        long actor = AttendanceWeb.actor(request);
        AttendanceAccessService.SchoolAccess deskAccess = access.deskViewAccess(web.ds(), actor);
        if (!deskAccess.hasAny()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        }
        Long schoolFilter = AttendanceWeb.parseLongOrNull(schoolIdParam);
        if (schoolFilter != null && !deskAccess.covers(schoolFilter)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        }
        Long selectedStudentId = AttendanceWeb.parseLongOrNull(studentIdParam);
        return web.page("attendance/excuses", excusesModel(
                request, actor, deskAccess, schoolFilter, selectedStudentId, statusParam,
                AttendanceWeb.takeNotice(request, AttendanceWeb.NoticePage.EXCUSES), null));
    }

    @PostMapping("/excuses")
    @AuditsStudentAccess(action = "submitted_absence_excuse")
    public ModelAndView submitExcuse(
            @RequestParam Map<String, String> form,
            @RequestParam(name = "siblingStudentIds", required = false) List<String> siblingParams,
            HttpServletRequest request,
            HttpServletResponse response) {
        web.noStore(response);
        long actor = AttendanceWeb.actor(request);
        AttendanceAccessService.SchoolAccess writeAccess = access.clerkWriteAccess(web.ds(), actor);
        if (!writeAccess.hasAny()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        }

        Long primaryStudentId = AttendanceWeb.parseLongOrNull(form.get("studentId"));
        Long schoolFilter = AttendanceWeb.parseLongOrNull(form.get("schoolId"));
        String statusFilter = normalizeExcuseStatus(AttendanceWeb.clean(form.get("status")));
        if ("loadSiblings".equals(AttendanceWeb.clean(form.get("action")))) {
            return web.redirect(excusesRedirect(schoolFilter, statusFilter, primaryStudentId));
        }
        LocalDate startDate = AttendanceWeb.parseDateOrNull(form.get("startDate"));
        LocalDate endDate = AttendanceWeb.parseDateOrNull(form.get("endDate"));
        if (endDate == null) {
            endDate = startDate;
        }
        String reasonCategory = AttendanceWeb.clean(form.get("reasonCategory"));
        String reasonNote = AttendanceWeb.clean(form.get("reasonNote"));
        String submittedByName = AttendanceWeb.clean(form.get("submittedByName"));

        List<Long> siblings = new ArrayList<>();
        if (siblingParams != null) {
            for (String raw : siblingParams) {
                Long sid = AttendanceWeb.parseLongOrNull(raw);
                if (sid != null) {
                    siblings.add(sid);
                }
            }
        }

        if (primaryStudentId == null || startDate == null) {
            return web.refused("attendance/excuses", excusesModel(
                    request, actor, access.deskViewAccess(web.ds(), actor), schoolFilter, primaryStudentId,
                    statusFilter, null, "Student and start date are required."));
        }

        var result = excuses.submitExcuse(
                web.ds(),
                actor,
                new ReviewAbsenceExcuseService.SubmitExcuseRequest(
                        primaryStudentId, siblings, startDate, endDate, reasonCategory, reasonNote, submittedByName));
        if (!result.ok()) {
            return web.refused("attendance/excuses", excusesModel(
                    request, actor, access.deskViewAccess(web.ds(), actor), schoolFilter, primaryStudentId,
                    statusFilter, null, result.error()));
        }

        String msg = result.excuseIds().size() > 1
                ? "Submitted sibling absence excuse batch for " + result.excuseIds().size() + " students."
                : "Submitted absence excuse for review.";
        AttendanceWeb.flashNotice(request, AttendanceWeb.NoticePage.EXCUSES, msg);
        return web.redirect(excusesRedirect(schoolFilter, statusFilter, null));
    }

    @PostMapping("/excuses/{id}/approve")
    @AuditsStudentAccess(action = "reviewed_absence_excuse")
    public ModelAndView approveExcuse(
            @PathVariable("id") long excuseId,
            @RequestParam Map<String, String> form,
            HttpServletRequest request,
            HttpServletResponse response) {
        web.noStore(response);
        long actor = AttendanceWeb.actor(request);
        if (!access.canRecordClerkMarksAnySchool(web.ds(), actor)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        }
        String code = AttendanceWeb.clean(form.get("attendanceCode"));
        String reviewNote = AttendanceWeb.clean(form.get("reviewNote"));
        boolean applyBatch = AttendanceWeb.ticked(form.get("applyBatch"));
        Long schoolFilter = AttendanceWeb.parseLongOrNull(form.get("schoolId"));
        String statusFilter = normalizeExcuseStatus(AttendanceWeb.clean(form.get("status")));
        LocalDate date = AttendanceWeb.parseDateOrNull(form.get("date"));

        var result = applyBatch
                ? excuses.approveExcuseBatch(web.ds(), actor, excuseId, code, reviewNote)
                : excuses.approveExcuse(web.ds(), actor, excuseId, code, reviewNote);
        if (!result.ok()) {
            return web.refused("attendance/excuses", excusesModel(
                    request, actor, access.deskViewAccess(web.ds(), actor), schoolFilter, null, statusFilter, null, result.error()));
        }

        boolean toDesk = "clerk".equals(AttendanceWeb.clean(form.get("returnTo")));
        AttendanceWeb.flashNotice(request, toDesk ? AttendanceWeb.NoticePage.DESK : AttendanceWeb.NoticePage.EXCUSES,
                "Approved " + result.reviewedCount() + " excuse(s) and recorded " + result.updatedPeriodRecordsCount()
                        + " period mark(s) up to today; later days are applied each morning.");
        if (toDesk) {
            return web.redirect(date != null || schoolFilter != null
                    ? deskRedirect(date != null ? date : access.today(), schoolFilter)
                    : "/attendance/clerk");
        }
        return web.redirect(excusesRedirect(schoolFilter, statusFilter, null));
    }

    @PostMapping("/excuses/{id}/deny")
    @AuditsStudentAccess(action = "reviewed_absence_excuse")
    public ModelAndView denyExcuse(
            @PathVariable("id") long excuseId,
            @RequestParam Map<String, String> form,
            HttpServletRequest request,
            HttpServletResponse response) {
        web.noStore(response);
        long actor = AttendanceWeb.actor(request);
        if (!access.canRecordClerkMarksAnySchool(web.ds(), actor)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        }
        String reviewNote = AttendanceWeb.clean(form.get("reviewNote"));
        Long schoolFilter = AttendanceWeb.parseLongOrNull(form.get("schoolId"));
        String statusFilter = normalizeExcuseStatus(AttendanceWeb.clean(form.get("status")));
        LocalDate date = AttendanceWeb.parseDateOrNull(form.get("date"));
        var result = excuses.denyExcuse(web.ds(), actor, excuseId, reviewNote);
        if (!result.ok()) {
            return web.refused("attendance/excuses", excusesModel(
                    request, actor, access.deskViewAccess(web.ds(), actor), schoolFilter, null, statusFilter, null, result.error()));
        }
        boolean toDesk = "clerk".equals(AttendanceWeb.clean(form.get("returnTo")));
        AttendanceWeb.flashNotice(request, toDesk ? AttendanceWeb.NoticePage.DESK : AttendanceWeb.NoticePage.EXCUSES,
                "Denied absence excuse.");
        if (toDesk) {
            return web.redirect(date != null || schoolFilter != null
                    ? deskRedirect(date != null ? date : access.today(), schoolFilter)
                    : "/attendance/clerk");
        }
        return web.redirect(excusesRedirect(schoolFilter, statusFilter, null));
    }

    // ---- models -------------------------------------------------------------------------------------

    private Map<String, Object> deskModel(
            HttpServletRequest request,
            long actor,
            AttendanceAccessService.SchoolAccess deskAccess,
            Long schoolFilter,
            LocalDate date,
            String notice,
            String error) {
        Map<String, Object> model = AttendanceWeb.model();
        List<AttendanceQueryService.SchoolSummary> schools = queries.accessibleSchools(web.ds(), deskAccess);
        String scopeLabel = schoolFilter != null
                ? schools.stream().filter(s -> s.id() == schoolFilter).map(AttendanceQueryService.SchoolSummary::name).findFirst().orElse("Attendance Desk")
                : (schools.size() == 1 ? schools.get(0).name() : "District Attendance Desk");

        model.put("districtName", web.tenant().displayName());
        model.put("schoolScopeName", scopeLabel);
        model.put("privacyBlurred", PrivacyBlurFilter.isBlurred(request));
        model.put("currentPath", deskRedirect(date, schoolFilter));
        model.put("date", date);
        model.put("schoolFilter", schoolFilter);
        model.put("schools", schools);
        model.put("canWrite", access.canRecordClerkMarksAnySchool(web.ds(), actor));
        model.put("allCodes", codes.listActive(web.ds()));
        model.put("unsubmitted", queries.unsubmittedSections(web.ds(), deskAccess, schoolFilter, date));
        model.put("dailyRows", queries.dailyRollupsForDesk(web.ds(), deskAccess, schoolFilter, date));
        model.put("pendingExcuses", queries.listExcuses(web.ds(), deskAccess, schoolFilter, "pending"));
        model.put("students", queries.studentsForDesk(web.ds(), deskAccess, schoolFilter));
        model.put("notice", notice);
        model.put("error", error);
        return model;
    }

    private Map<String, Object> excusesModel(
            HttpServletRequest request,
            long actor,
            AttendanceAccessService.SchoolAccess deskAccess,
            Long schoolFilter,
            Long selectedStudentId,
            String statusFilter,
            String notice,
            String error) {
        Map<String, Object> model = AttendanceWeb.model();
        List<AttendanceQueryService.SchoolSummary> schools = queries.accessibleSchools(web.ds(), deskAccess);
        model.put("districtName", web.tenant().displayName());
        model.put("schoolScopeName", schools.size() == 1 ? schools.get(0).name() : "Attendance Desk");
        model.put("privacyBlurred", PrivacyBlurFilter.isBlurred(request));
        String cleanStatus = normalizeExcuseStatus(AttendanceWeb.clean(statusFilter));
        model.put("currentPath", excusesRedirect(schoolFilter, cleanStatus, selectedStudentId));
        model.put("schools", schools);
        model.put("schoolFilter", schoolFilter);
        model.put("statusFilter", cleanStatus);
        model.put("canWrite", access.canRecordClerkMarksAnySchool(web.ds(), actor));
        model.put("allCodes", codes.listActive(web.ds()));
        model.put("excuses", queries.listExcuses(web.ds(), deskAccess, schoolFilter, statusFilter));
        model.put("students", queries.studentsForDesk(web.ds(), deskAccess, schoolFilter, selectedStudentId));
        model.put("selectedStudentId", selectedStudentId);
        model.put("siblings", siblingsInScope(actor, selectedStudentId));
        model.put("reasonCategories", ReviewAbsenceExcuseService.REASON_CATEGORY_LABELS);
        model.put("today", access.today().toString());
        model.put("notice", notice);
        model.put("error", error);
        return model;
    }

    /**
     * Household siblings the clerk may batch with {@code studentId}: none unless the student's home school is one
     * the clerk records marks at, and only siblings whose home school is too. Household membership is never shown
     * for a student outside the clerk's schools.
     */
    private List<ReviewAbsenceExcuseService.HouseholdSibling> siblingsInScope(long actor, Long studentId) {
        if (studentId == null) {
            return List.of();
        }
        AttendanceAccessService.SchoolAccess write = access.clerkWriteAccess(web.ds(), actor);
        Long home = excuses.homeSchoolOf(web.ds(), studentId).orElse(null);
        if (home == null || !write.covers(home)) {
            return List.of();
        }
        return excuses.findHouseholdSiblings(web.ds(), studentId).stream()
                .filter(sibling -> write.covers(sibling.schoolId()))
                .toList();
    }

    /** Back to the desk for {@code date} and school; the notice, if any, is in the session (see flashNotice). */
    private static String deskRedirect(LocalDate date, Long schoolId) {
        StringBuilder sb = new StringBuilder("/attendance/clerk?date=").append(date);
        if (schoolId != null) {
            sb.append("&schoolId=").append(schoolId);
        }
        return sb.toString();
    }

    private static String normalizeExcuseStatus(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        return switch (raw.trim().toLowerCase(java.util.Locale.ROOT)) {
            case "pending", "approved", "denied" -> raw.trim().toLowerCase(java.util.Locale.ROOT);
            default -> null;
        };
    }

    private static String excusesRedirect(Long schoolId, String status, Long studentId) {
        StringBuilder sb = new StringBuilder("/attendance/excuses");
        char sep = '?';
        String cleanStatus = normalizeExcuseStatus(status);
        if (cleanStatus != null) {
            sb.append(sep).append("status=").append(cleanStatus);
            sep = '&';
        }
        if (schoolId != null) {
            sb.append(sep).append("schoolId=").append(schoolId);
            sep = '&';
        }
        if (studentId != null) {
            sb.append(sep).append("studentId=").append(studentId);
        }
        return sb.toString();
    }
}
