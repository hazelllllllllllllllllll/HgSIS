package org.hydrogen.web.attendance;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import org.hydrogen.core.role.ConditionalOnHydrogenRole;
import org.hydrogen.core.role.HydrogenRole;
import org.hydrogen.domain.attendance.AttendanceAccessService.SchoolAccess;
import org.hydrogen.domain.attendance.AttendanceCodeRepository;
import org.hydrogen.domain.attendance.AttendanceProductivityAccessService;
import org.hydrogen.domain.attendance.AttendanceProductivityModels.AttendanceProductivityAccessDeniedException;
import org.hydrogen.domain.attendance.AttendanceProductivityModels.BulkEntryCommitResult;
import org.hydrogen.domain.attendance.AttendanceProductivityModels.BulkEntryPreview;
import org.hydrogen.domain.attendance.AttendanceProductivityModels.BulkEntryRequest;
import org.hydrogen.domain.attendance.AttendanceQueryService;
import org.hydrogen.domain.attendance.BulkAttendanceService;
import org.hydrogen.web.audit.AuditsStudentAccess;
import org.hydrogen.web.ui.PrivacyBlurFilter;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.ModelAndView;

/**
 * Attendance Clerk Bulk Entry workspace ({@code /attendance/clerk/bulk}, Track 2B / {@code V045}).
 *
 * <p>Uses a dedicated session attribute ({@value #BULK_NOTICE_ATTR}) for flash messages so shared
 * {@link AttendanceWeb} stays untouched.
 */
@Controller
@ConditionalOnHydrogenRole(HydrogenRole.WEB)
@RequestMapping("/attendance/clerk/bulk")
public class BulkAttendanceController {

    static final String BULK_NOTICE_ATTR = "hydrogen.attendance.bulk.notice";

    private final AttendanceWeb web;
    private final AttendanceProductivityAccessService access;
    private final AttendanceQueryService queries;
    private final AttendanceCodeRepository codes;
    private final BulkAttendanceService bulkService;

    public BulkAttendanceController(
            AttendanceWeb web,
            AttendanceProductivityAccessService access,
            AttendanceQueryService queries,
            AttendanceCodeRepository codes,
            BulkAttendanceService bulkService) {
        this.web = web;
        this.access = access;
        this.queries = queries;
        this.codes = codes;
        this.bulkService = bulkService;
    }

    @GetMapping
    @AuditsStudentAccess(action = "viewed_bulk_attendance")
    public ModelAndView index(
            @RequestParam(name = "schoolId", required = false) String schoolIdParam,
            @RequestParam(name = "date", required = false) String dateParam,
            HttpServletRequest request,
            HttpServletResponse response) {
        web.noStore(response);
        long actor = AttendanceWeb.actor(request);
        SchoolAccess scope = requireBulkScope(actor);
        List<AttendanceQueryService.SchoolSummary> schools = queries.accessibleSchools(web.ds(), scope);
        if (schools.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        }
        Long requestedSchool = AttendanceWeb.parseLongOrNull(schoolIdParam);
        if (requestedSchool != null && !scope.covers(requestedSchool)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        }
        long activeSchoolId = resolveActiveSchool(schools, requestedSchool);
        LocalDate defaultDate = AttendanceWeb.parseDateOrDefault(dateParam, bulkService.today());

        BulkEntryRequest defaultForm = new BulkEntryRequest(
                activeSchoolId, "bus_route", null, null, null, List.of(),
                defaultDate, defaultDate, "full_day", List.of(),
                "", true, false, null);

        return web.page("attendance/bulk_entry", buildModel(
                request, actor, scope, schools, activeSchoolId, defaultForm, "", null,
                takeFlash(request), null));
    }

    @PostMapping("/preview")
    @AuditsStudentAccess(action = "previewed_bulk_attendance")
    public ModelAndView preview(
            @RequestParam Map<String, String> form,
            @RequestParam(name = "periodCodes", required = false) List<String> periodCodes,
            HttpServletRequest request,
            HttpServletResponse response) {
        web.noStore(response);
        long actor = AttendanceWeb.actor(request);
        SchoolAccess scope = requireBulkScope(actor);
        List<AttendanceQueryService.SchoolSummary> schools = queries.accessibleSchools(web.ds(), scope);
        if (schools.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        }
        long activeSchoolId = resolveActiveSchool(schools, AttendanceWeb.parseLongOrNull(form.get("schoolId")));
        if (!scope.covers(activeSchoolId)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        }

        String rawManualIds = form.getOrDefault("manualSisIds", "");
        BulkEntryRequest req = parseFormRequest(activeSchoolId, form, periodCodes, request);

        try {
            BulkEntryPreview preview = bulkService.previewBulkEntry(web.ds(), actor, req);
            if (!preview.ok()) {
                return web.refused("attendance/bulk_entry", buildModel(
                        request, actor, scope, schools, activeSchoolId, req, rawManualIds, null, null, preview.error()));
            }
            return web.page("attendance/bulk_entry", buildModel(
                    request, actor, scope, schools, activeSchoolId, req, rawManualIds, preview, null, null));
        } catch (AttendanceProductivityAccessDeniedException denied) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, denied.getMessage());
        }
    }

    @PostMapping("/commit")
    @AuditsStudentAccess(action = "committed_bulk_attendance")
    public ModelAndView commit(
            @RequestParam Map<String, String> form,
            @RequestParam(name = "periodCodes", required = false) List<String> periodCodes,
            HttpServletRequest request,
            HttpServletResponse response) {
        web.noStore(response);
        long actor = AttendanceWeb.actor(request);
        SchoolAccess scope = requireBulkScope(actor);
        List<AttendanceQueryService.SchoolSummary> schools = queries.accessibleSchools(web.ds(), scope);
        if (schools.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        }
        long activeSchoolId = resolveActiveSchool(schools, AttendanceWeb.parseLongOrNull(form.get("schoolId")));
        if (!scope.covers(activeSchoolId)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        }

        String rawManualIds = form.getOrDefault("manualSisIds", "");
        BulkEntryRequest req = parseFormRequest(activeSchoolId, form, periodCodes, request);

        try {
            BulkEntryCommitResult result = bulkService.commitBulkEntry(web.ds(), actor, req);
            if (!result.ok()) {
                return web.refused("attendance/bulk_entry", buildModel(
                        request, actor, scope, schools, activeSchoolId, req, rawManualIds, null, null, result.error()));
            }
            String summary = "Applied " + result.appliedCount() + " bulk mark"
                    + (result.appliedCount() == 1 ? "" : "s")
                    + " across " + result.targetStudentCount() + " student"
                    + (result.targetStudentCount() == 1 ? "" : "s")
                    + (result.skippedLockedCount() > 0
                            ? " (" + result.skippedLockedCount() + " desk-locked skipped)." : ".");
            setFlash(request, summary);
            return web.redirect("/attendance/clerk/bulk?schoolId=" + activeSchoolId
                    + "&date=" + (req.startDate() != null ? req.startDate() : bulkService.today()));
        } catch (AttendanceProductivityAccessDeniedException denied) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, denied.getMessage());
        }
    }

    private SchoolAccess requireBulkScope(long actor) {
        SchoolAccess scope = access.bulkEntryScope(web.ds(), actor);
        if (!scope.hasAny()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        }
        return scope;
    }

    private static long resolveActiveSchool(List<AttendanceQueryService.SchoolSummary> schools, Long requested) {
        if (requested != null) {
            for (AttendanceQueryService.SchoolSummary s : schools) {
                if (s.id() == requested) {
                    return requested;
                }
            }
        }
        return schools.get(0).id();
    }

    private BulkEntryRequest parseFormRequest(
            long schoolId, Map<String, String> form, List<String> periodCodes, HttpServletRequest request) {
        String targetKind = AttendanceWeb.clean(form.get("targetKind"));
        if (targetKind == null) {
            targetKind = "bus_route";
        }
        Long routeId = AttendanceWeb.parseLongOrNull(form.get("routeId"));
        Long sectionId = AttendanceWeb.parseLongOrNull(form.get("sectionId"));
        String gradeLevel = AttendanceWeb.clean(form.get("gradeLevel"));
        List<String> manualIds = BulkAttendanceService.parseManualSisIds(form.get("manualSisIds"));
        LocalDate startDate = AttendanceWeb.parseDateOrNull(form.get("startDate"));
        LocalDate endDate = AttendanceWeb.parseDateOrNull(form.get("endDate"));
        if (endDate == null) {
            endDate = startDate;
        }
        String periodScope = AttendanceWeb.clean(form.get("periodScope"));
        if (periodScope == null) {
            periodScope = "full_day";
        }
        String code = AttendanceWeb.clean(form.get("attendanceCode"));
        boolean lockMarks = checkboxParam(request, "lockMarks", true);
        boolean overwriteLocked = checkboxParam(request, "overwriteLocked", false);
        String comment = AttendanceWeb.clean(form.get("comment"));

        return new BulkEntryRequest(
                schoolId,
                targetKind,
                routeId,
                sectionId,
                gradeLevel,
                manualIds,
                startDate,
                endDate,
                periodScope,
                periodCodes == null ? List.of() : periodCodes,
                code,
                lockMarks,
                overwriteLocked,
                comment);
    }

    private static boolean checkboxParam(HttpServletRequest request, String name, boolean defaultVal) {
        String[] values = request.getParameterValues(name);
        if (values == null || values.length == 0) {
            return defaultVal;
        }
        for (String v : values) {
            if (AttendanceWeb.ticked(v)) {
                return true;
            }
        }
        return false;
    }

    private Map<String, Object> buildModel(
            HttpServletRequest request,
            long actor,
            SchoolAccess scope,
            List<AttendanceQueryService.SchoolSummary> schools,
            long activeSchoolId,
            BulkEntryRequest formState,
            String rawManualSisIds,
            BulkEntryPreview preview,
            String notice,
            String error) {
        String schoolName = schools.stream()
                .filter(s -> s.id() == activeSchoolId)
                .map(AttendanceQueryService.SchoolSummary::name)
                .findFirst()
                .orElse("Attendance Desk");
        LocalDate pivotDate = formState.startDate() != null ? formState.startDate() : bulkService.today();

        Map<String, Object> model = AttendanceWeb.model();
        model.put("districtName", web.tenant().displayName());
        model.put("schoolScopeName", schoolName);
        model.put("privacyBlurred", PrivacyBlurFilter.isBlurred(request));
        model.put("currentPath", "/attendance/clerk/bulk?schoolId=" + activeSchoolId);
        model.put("pivotDate", pivotDate.toString());
        model.put("schools", schools);
        model.put("activeSchoolId", activeSchoolId);
        model.put("form", formState);
        model.put("rawManualSisIds", rawManualSisIds == null ? "" : rawManualSisIds);
        model.put("allCodes", codes.listActive(web.ds()));
        model.put("busRoutes", bulkService.listActiveBusRoutes(web.ds(), activeSchoolId));
        model.put("sections", bulkService.listActiveSections(web.ds(), activeSchoolId));
        model.put("gradeLevels", bulkService.listActiveGradeLevels(web.ds(), activeSchoolId));
        model.put("periodOptions", bulkService.listActivePeriodCodes(web.ds(), activeSchoolId));
        model.put("preview", preview);
        model.put("recentBatches", bulkService.listRecentBatches(web.ds(), actor, schools.size() > 1 ? activeSchoolId : null));
        model.put("canManageTruancy", access.truancyManageScope(web.ds(), actor).hasAny());
        model.put("notice", notice);
        model.put("error", error);
        return model;
    }

    private static void setFlash(HttpServletRequest request, String message) {
        if (message != null && !message.isBlank()) {
            request.getSession(true).setAttribute(BULK_NOTICE_ATTR, message);
        }
    }

    private static String takeFlash(HttpServletRequest request) {
        HttpSession session = request.getSession(false);
        if (session == null) {
            return null;
        }
        Object val = session.getAttribute(BULK_NOTICE_ATTR);
        if (val != null) {
            session.removeAttribute(BULK_NOTICE_ATTR);
        }
        return val instanceof String s ? s : null;
    }
}
