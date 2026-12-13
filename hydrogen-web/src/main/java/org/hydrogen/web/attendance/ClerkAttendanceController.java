package org.hydrogen.web.attendance;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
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
            @RequestParam(name = "notice", required = false) String notice,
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
        LocalDate date = AttendanceWeb.parseDateOrDefault(dateParam, LocalDate.now());
        return web.page("attendance/clerk_desk", deskModel(request, actor, deskAccess, schoolFilter, date, notice, null));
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

        LocalDate date = AttendanceWeb.parseDateOrDefault(form.get("date"), LocalDate.now());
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
            return web.redirect(deskRedirect(date, schoolFilter, "Unlocked clerk mark."));
        }

        String code = AttendanceWeb.clean(form.get("attendanceCode"));
        boolean lock = !form.containsKey("lock") || AttendanceWeb.ticked(form.get("lock"));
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
        return web.redirect(deskRedirect(date, schoolFilter, msg));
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
        LocalDate date = AttendanceWeb.parseDateOrDefault(form.get("date"), LocalDate.now());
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

        String msg = "Barcode check-in: " + result.studentName() + " (" + result.sisId() + ") marked "
                + result.attendanceCode() + " in " + result.sectionLabel()
                + " (" + result.minutesPresent() + "/" + result.minutesPossible() + " min).";
        return web.redirect(deskRedirect(date, schoolId, msg));
    }

    // ---- Absence Excuses & Sibling Batching ---------------------------------------------------------

    @GetMapping("/excuses")
    @AuditsStudentAccess(action = "viewed_absence_excuses")
    public ModelAndView excusesIndex(
            @RequestParam(name = "schoolId", required = false) String schoolIdParam,
            @RequestParam(name = "studentId", required = false) String studentIdParam,
            @RequestParam(name = "status", required = false) String statusParam,
            @RequestParam(name = "notice", required = false) String notice,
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
                request, actor, deskAccess, schoolFilter, selectedStudentId, statusParam, notice, null));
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
                    null, null, "Student and start date are required."));
        }

        var result = excuses.submitExcuse(
                web.ds(),
                actor,
                new ReviewAbsenceExcuseService.SubmitExcuseRequest(
                        primaryStudentId, siblings, startDate, endDate, reasonCategory, reasonNote, submittedByName));
        if (!result.ok()) {
            return web.refused("attendance/excuses", excusesModel(
                    request, actor, access.deskViewAccess(web.ds(), actor), schoolFilter, primaryStudentId,
                    null, null, result.error()));
        }

        String msg = result.excuseIds().size() > 1
                ? "Submitted sibling absence excuse batch for " + result.excuseIds().size() + " students."
                : "Submitted absence excuse for review.";
        return web.redirect("/attendance/excuses?notice=" + encode(msg));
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

        var result = applyBatch
                ? excuses.approveExcuseBatch(web.ds(), actor, excuseId, code, reviewNote)
                : excuses.approveExcuse(web.ds(), actor, excuseId, code, reviewNote);
        if (!result.ok()) {
            return web.refused("attendance/excuses", excusesModel(
                    request, actor, access.deskViewAccess(web.ds(), actor), null, null, null, null, result.error()));
        }

        String msg = "Approved " + result.reviewedCount() + " excuse(s) and locked "
                + result.updatedPeriodRecordsCount() + " period mark(s).";
        String returnTo = AttendanceWeb.clean(form.get("returnTo"));
        if ("clerk".equals(returnTo)) {
            return web.redirect("/attendance/clerk?notice=" + encode(msg));
        }
        return web.redirect("/attendance/excuses?notice=" + encode(msg));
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
        var result = excuses.denyExcuse(web.ds(), actor, excuseId, reviewNote);
        if (!result.ok()) {
            return web.refused("attendance/excuses", excusesModel(
                    request, actor, access.deskViewAccess(web.ds(), actor), null, null, null, null, result.error()));
        }
        String returnTo = AttendanceWeb.clean(form.get("returnTo"));
        if ("clerk".equals(returnTo)) {
            return web.redirect("/attendance/clerk?notice=" + encode("Denied absence excuse."));
        }
        return web.redirect("/attendance/excuses?notice=" + encode("Denied absence excuse."));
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
        model.put("currentPath", "/attendance/clerk?date=" + date);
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
        model.put("currentPath", "/attendance/excuses");
        model.put("schools", schools);
        model.put("schoolFilter", schoolFilter);
        model.put("statusFilter", AttendanceWeb.clean(statusFilter));
        model.put("canWrite", access.canRecordClerkMarksAnySchool(web.ds(), actor));
        model.put("allCodes", codes.listActive(web.ds()));
        model.put("excuses", queries.listExcuses(web.ds(), deskAccess, schoolFilter, statusFilter));
        model.put("students", queries.studentsForDesk(web.ds(), deskAccess, schoolFilter));
        model.put("selectedStudentId", selectedStudentId);
        model.put("siblings", siblingsInScope(actor, selectedStudentId));
        model.put("reasonCategories", ReviewAbsenceExcuseService.REASON_CATEGORY_LABELS);
        model.put("today", LocalDate.now().toString());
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

    private static String deskRedirect(LocalDate date, Long schoolId, String notice) {
        StringBuilder sb = new StringBuilder("/attendance/clerk?date=").append(date);
        if (schoolId != null) {
            sb.append("&schoolId=").append(schoolId);
        }
        if (notice != null && !notice.isBlank()) {
            sb.append("&notice=").append(encode(notice));
        }
        return sb.toString();
    }

    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }
}
