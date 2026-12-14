package org.hydrogen.web.sped;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.time.LocalDate;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import javax.sql.DataSource;
import org.hydrogen.core.role.ConditionalOnHydrogenRole;
import org.hydrogen.core.role.HydrogenRole;
import org.hydrogen.domain.sped.SpecialProgramsModels.SpedDistrictSettings;
import org.hydrogen.domain.sped.SpecialProgramsMultiService;
import org.hydrogen.domain.sped.SpecialProgramsPhase3Models.CreateProgramEnrollmentCommand;
import org.hydrogen.domain.sped.SpecialProgramsPhase3Models.ProgramEnrollmentDashboard;
import org.hydrogen.domain.sped.SpecialProgramsPhase3Models.StudentProgramEnrollment;
import org.hydrogen.domain.sped.SpecialProgramsPhase3Models.UpdateProgramEnrollmentCommand;
import org.hydrogen.domain.sped.SpedAccessDeniedException;
import org.hydrogen.domain.sped.SpedAccessService;
import org.hydrogen.domain.sped.SpedDistrictSettingsService;
import org.hydrogen.domain.sped.SpedNotFoundException;
import org.hydrogen.domain.sped.SpedValidationException;
import org.hydrogen.web.audit.AuditsStudentAccess;
import org.hydrogen.web.ui.PrivacyBlurFilter;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.servlet.ModelAndView;

/**
 * Web controller for Phase 3 Gifted &amp; Talented ALP, Title I Targeted/Schoolwide, Section 31a At-Risk,
 * and Migrant Education program enrollments ({@code dbo.student_program_enrollments}).
 */
@Controller
@ConditionalOnHydrogenRole(HydrogenRole.WEB)
@AuditsStudentAccess(action = "managed_special_program")
public class SpecialProgramsMultiController {

    private final SpedWeb web;
    private final SpedAccessService accessService;
    private final SpedDistrictSettingsService settingsService;
    private final SpecialProgramsMultiService multiService;

    public SpecialProgramsMultiController(
            SpedWeb web,
            SpedAccessService accessService,
            SpedDistrictSettingsService settingsService,
            SpecialProgramsMultiService multiService) {
        this.web = Objects.requireNonNull(web, "web");
        this.accessService = Objects.requireNonNull(accessService, "accessService");
        this.settingsService = Objects.requireNonNull(settingsService, "settingsService");
        this.multiService = Objects.requireNonNull(multiService, "multiService");
    }

    @ExceptionHandler(SpedAccessDeniedException.class)
    public ResponseEntity<Void> handleDenied(SpedAccessDeniedException ex, HttpServletResponse response) {
        web.noStore(response);
        return ResponseEntity.status(HttpStatus.FORBIDDEN).build();
    }

    @ExceptionHandler(SpedNotFoundException.class)
    public ResponseEntity<Void> handleNotFound(SpedNotFoundException ex, HttpServletResponse response) {
        web.noStore(response);
        return ResponseEntity.status(HttpStatus.NOT_FOUND).build();
    }

    @ExceptionHandler(SpedValidationException.class)
    public ResponseEntity<Void> handleValidation(SpedValidationException ex, HttpServletResponse response) {
        web.noStore(response);
        return ResponseEntity.status(HttpStatus.UNPROCESSABLE_CONTENT).build();
    }

    @GetMapping("/special-programs/programs")
    @AuditsStudentAccess(action = "managed_special_program")
    public ModelAndView programsIndex(
            @RequestParam(name = "schoolYearId", required = false) Long schoolYearId,
            @RequestParam(name = "schoolId", required = false) Long schoolId,
            @RequestParam(name = "programCode", required = false, defaultValue = "all") String programCode,
            @RequestParam(name = "status", required = false, defaultValue = "all") String status,
            @RequestParam(name = "editEnrollmentId", required = false) Long editEnrollmentId,
            HttpServletRequest request,
            HttpServletResponse response) {
        web.noStore(response);
        long actor = SpedWeb.actor(request);
        DataSource ds = web.ds();

        if (!accessService.isModuleEnabled(ds)) {
            throw new SpedAccessDeniedException("Special Programs module is disabled for this district");
        }
        SpedWeb.PermissionSchoolScope scope = SpedWeb.resolvePermissionSchoolScope(
                ds,
                actor,
                List.of(SpecialProgramsMultiService.PERM_GIFTED_TITLE_I, SpecialProgramsMultiService.PERM_EL_MANAGE));
        if (!scope.hasAccess()) {
            throw new SpedAccessDeniedException(
                    "User " + actor + " lacks " + SpecialProgramsMultiService.PERM_GIFTED_TITLE_I + " permission");
        }

        SpedDistrictSettings settings = settingsService.getSettings(ds);
        boolean giftedTitleIEnabled = settings.giftedTitleIEnabled();
        String cleanProgram = (programCode == null || programCode.isBlank())
                ? "all"
                : programCode.trim().toLowerCase(Locale.ROOT);
        String cleanStatus = (status == null || status.isBlank())
                ? "all"
                : status.trim().toLowerCase(Locale.ROOT);

        ProgramEnrollmentDashboard dashboard;
        StudentProgramEnrollment editingEnrollment = null;
        if (giftedTitleIEnabled) {
            dashboard = multiService.getProgramDashboard(
                    ds, actor, schoolYearId, schoolId, cleanProgram, cleanStatus);
            if (editEnrollmentId != null && editEnrollmentId > 0) {
                editingEnrollment = multiService.getProgramEnrollment(ds, actor, editEnrollmentId);
            }
        } else {
            dashboard = new ProgramEnrollmentDashboard(0, 0, 0, 0, 0, 0, 0, 0, List.of());
        }

        List<SpedWeb.SchoolYearOption> schoolYears = SpedWeb.listSchoolYears(ds);
        long currentSchoolYearId = schoolYears.stream()
                .filter(SpedWeb.SchoolYearOption::current)
                .map(SpedWeb.SchoolYearOption::id)
                .findFirst()
                .orElseGet(() -> schoolYears.isEmpty() ? 0L : schoolYears.getFirst().id());
        List<SpedWeb.SchoolOption> schools = SpedWeb.listSchools(ds, scope);
        List<SpedWeb.StudentOption> students = giftedTitleIEnabled ? SpedWeb.listActiveStudents(ds, scope) : List.of();
        List<SpedWeb.StaffOption> staffOptions = giftedTitleIEnabled ? SpedWeb.listActiveStaff(ds) : List.of();

        Map<String, Object> model = SpedWeb.model();
        model.put("districtName", web.tenant().displayName());
        model.put("privacyBlurred", PrivacyBlurFilter.isBlurred(request));
        model.put("currentPath", "/special-programs/programs");
        model.put("giftedTitleIEnabled", giftedTitleIEnabled);
        model.put("dashboard", dashboard);
        model.put("editingEnrollment", editingEnrollment);
        model.put("schoolYears", schoolYears);
        model.put("currentSchoolYearId", currentSchoolYearId);
        model.put("schools", schools);
        model.put("showSchoolFilter", scope.districtWide() || schools.size() > 1);
        model.put("schoolYearIdFilter", schoolYearId);
        model.put("schoolIdFilter", schoolId);
        model.put("programCodeFilter", cleanProgram);
        model.put("statusFilter", cleanStatus);
        model.put("students", students);
        model.put("staffOptions", staffOptions);
        model.put("actorUserId", actor);
        model.put("today", LocalDate.now().toString());
        SpedWeb.putPivotFlags(model, web.pivotFlags(accessService, actor));
        model.put("notice", SpedWeb.takeNotice(request, SpedWeb.NoticePage.PROGRAMS));
        return web.page("sped/programs_index", model);
    }

    @PostMapping("/special-programs/programs/intake")
    @AuditsStudentAccess(action = "managed_special_program")
    public ModelAndView intakeProgramEnrollment(
            @RequestParam(name = "studentId") long studentId,
            @RequestParam(name = "schoolId", required = false) String schoolId,
            @RequestParam(name = "schoolYearId", required = false) String schoolYearId,
            @RequestParam(name = "programCode") String programCode,
            @RequestParam(name = "status", required = false, defaultValue = "active") String status,
            @RequestParam(name = "identifiedOn", required = false) String identifiedOn,
            @RequestParam(name = "areaOrFocus", required = false) String areaOrFocus,
            @RequestParam(name = "linkedSupportPlanId", required = false) String linkedSupportPlanId,
            @RequestParam(name = "coordinatorUserId", required = false) String coordinatorUserId,
            @RequestParam(name = "summaryJson", required = false) String summaryJson,
            HttpServletRequest request,
            HttpServletResponse response) {
        return createProgramEnrollment(
                studentId,
                schoolId,
                schoolYearId,
                programCode,
                status,
                identifiedOn,
                areaOrFocus,
                linkedSupportPlanId,
                coordinatorUserId,
                summaryJson,
                request,
                response);
    }

    @PostMapping("/students/{studentId}/special-programs/enrollments")
    @AuditsStudentAccess(action = "managed_special_program")
    public ModelAndView createProgramEnrollment(
            @PathVariable("studentId") long studentId,
            @RequestParam(name = "schoolId", required = false) String schoolId,
            @RequestParam(name = "schoolYearId", required = false) String schoolYearId,
            @RequestParam(name = "programCode") String programCode,
            @RequestParam(name = "status", required = false, defaultValue = "active") String status,
            @RequestParam(name = "identifiedOn", required = false) String identifiedOn,
            @RequestParam(name = "areaOrFocus", required = false) String areaOrFocus,
            @RequestParam(name = "linkedSupportPlanId", required = false) String linkedSupportPlanId,
            @RequestParam(name = "coordinatorUserId", required = false) String coordinatorUserId,
            @RequestParam(name = "summaryJson", required = false) String summaryJson,
            HttpServletRequest request,
            HttpServletResponse response) {
        web.noStore(response);
        long actor = SpedWeb.actor(request);

        multiService.enrollStudentInProgram(
                web.ds(),
                actor,
                new CreateProgramEnrollmentCommand(
                        studentId,
                        SpedWeb.parseLongOrNull(schoolId),
                        SpedWeb.parseLongOrNull(schoolYearId),
                        programCode,
                        status,
                        SpedWeb.parseDateOrNull(identifiedOn),
                        SpedWeb.clean(areaOrFocus),
                        SpedWeb.parseLongOrNull(linkedSupportPlanId),
                        SpedWeb.parseLongOrNull(coordinatorUserId),
                        SpedWeb.clean(summaryJson)));

        SpedWeb.flashNotice(request, SpedWeb.NoticePage.PROGRAMS, "Student enrolled in special program.");
        return web.redirect("/special-programs/programs");
    }

    @PostMapping("/students/{studentId}/special-programs/enrollments/{enrollmentId}")
    @AuditsStudentAccess(action = "managed_special_program")
    public ModelAndView updateProgramEnrollment(
            @PathVariable("studentId") long studentId,
            @PathVariable("enrollmentId") long enrollmentId,
            @RequestParam(name = "status", required = false) String status,
            @RequestParam(name = "exitedOn", required = false) String exitedOn,
            @RequestParam(name = "areaOrFocus", required = false) String areaOrFocus,
            @RequestParam(name = "linkedSupportPlanId", required = false) String linkedSupportPlanId,
            @RequestParam(name = "coordinatorUserId", required = false) String coordinatorUserId,
            @RequestParam(name = "summaryJson", required = false) String summaryJson,
            HttpServletRequest request,
            HttpServletResponse response) {
        web.noStore(response);
        long actor = SpedWeb.actor(request);
        DataSource ds = web.ds();

        StudentProgramEnrollment existing = multiService.getProgramEnrollment(ds, actor, enrollmentId);
        if (existing.studentId() != studentId) {
            throw new SpedNotFoundException("Program enrollment " + enrollmentId + " not found for student " + studentId);
        }

        multiService.updateProgramEnrollment(
                ds,
                actor,
                enrollmentId,
                new UpdateProgramEnrollmentCommand(
                        status,
                        SpedWeb.parseDateOrNull(exitedOn),
                        areaOrFocus,
                        SpedWeb.parseLongOrNull(linkedSupportPlanId),
                        SpedWeb.parseLongOrNull(coordinatorUserId),
                        summaryJson));

        SpedWeb.flashNotice(request, SpedWeb.NoticePage.PROGRAMS, "Program enrollment updated.");
        return web.redirect("/special-programs/programs");
    }

    @PostMapping("/students/{studentId}/special-programs/enrollments/{enrollmentId}/exit")
    @AuditsStudentAccess(action = "managed_special_program")
    public ModelAndView exitProgramEnrollment(
            @PathVariable("studentId") long studentId,
            @PathVariable("enrollmentId") long enrollmentId,
            @RequestParam(name = "exitedOn", required = false) String exitedOn,
            @RequestParam(name = "summaryJson", required = false) String summaryJson,
            HttpServletRequest request,
            HttpServletResponse response) {
        web.noStore(response);
        long actor = SpedWeb.actor(request);
        DataSource ds = web.ds();

        StudentProgramEnrollment existing = multiService.getProgramEnrollment(ds, actor, enrollmentId);
        if (existing.studentId() != studentId) {
            throw new SpedNotFoundException("Program enrollment " + enrollmentId + " not found for student " + studentId);
        }

        multiService.exitProgramEnrollment(
                ds, actor, enrollmentId, SpedWeb.parseDateOrNull(exitedOn), SpedWeb.clean(summaryJson));

        SpedWeb.flashNotice(request, SpedWeb.NoticePage.PROGRAMS, "Student exited from special program.");
        return web.redirect("/special-programs/programs");
    }
}
