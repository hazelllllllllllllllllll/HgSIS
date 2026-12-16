package org.hydrogen.web.academics;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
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
import org.hydrogen.domain.academics.AcademicsAccessDeniedException;
import org.hydrogen.domain.academics.AcademicsModels.ClassRankDashboard;
import org.hydrogen.domain.academics.AcademicsModels.CourseRequestWindowView;
import org.hydrogen.domain.academics.AcademicsModels.CourseRequestsDashboard;
import org.hydrogen.domain.academics.AcademicsModels.CreateCteDualCommand;
import org.hydrogen.domain.academics.AcademicsModels.CteVirtualDashboard;
import org.hydrogen.domain.academics.AcademicsModels.GraduationAuditDashboard;
import org.hydrogen.domain.academics.AcademicsModels.HonorRollDashboard;
import org.hydrogen.domain.academics.AcademicsModels.HonorRollRuleView;
import org.hydrogen.domain.academics.AcademicsModels.SaveCourseRequestWindowCommand;
import org.hydrogen.domain.academics.AcademicsModels.SaveHonorRollRuleCommand;
import org.hydrogen.domain.academics.AcademicsService;
import org.hydrogen.domain.roles.StudentScopeService;
import org.hydrogen.domain.roles.StudentScopeService.ScopeFilter;
import org.hydrogen.web.audit.AccessLogInterceptor;
import org.hydrogen.web.audit.AuditsStudentAccess;
import org.hydrogen.web.ui.PrivacyBlurFilter;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.View;
import org.springframework.web.servlet.view.RedirectView;

/**
 * Web controller for the Academics workbench: Honor Roll, Class Rank, Batch Michigan Merit Curriculum
 * (MMC) Graduation Audit, CTE / Dual Enrollment / Section 21f Virtual courses, and Online Course Requests.
 */
@Controller
@ConditionalOnHydrogenRole(HydrogenRole.WEB)
@RequestMapping("/academics")
@AuditsStudentAccess(action = "academics_workbench")
public class AcademicsController {

    private static final String EXTRA_CSS = "/css/academics.css";
    private static final ZoneId DISTRICT_ZONE = ZoneId.of("America/Detroit");
    private static final DateTimeFormatter TS_FMT =
            DateTimeFormatter.ofPattern("MMM d, yyyy h:mm a z", Locale.US);
    private static final List<String> GRADE_OPTIONS = List.of(
            "06", "07", "08", "09", "10", "11", "12");
    private static final List<String> HIGH_SCHOOL_GRADE_OPTIONS = List.of(
            "09", "10", "11", "12");

    /** Scoped student entry rendered inside {@code [data-student-picker]} dropdowns. */
    public record StudentPickerOption(
            long studentId,
            long schoolId,
            String displayName,
            String localId,
            String gradeLevel,
            String status) {}

    private final AcademicsService academicsService;
    private final TenantPoolManager pools;
    private final StudentScopeService studentScopes;

    @Autowired
    public AcademicsController(
            AcademicsService academicsService,
            TenantPoolManager pools,
            StudentScopeService studentScopes) {
        this.academicsService = Objects.requireNonNull(academicsService, "academicsService");
        this.pools = Objects.requireNonNull(pools, "pools");
        this.studentScopes = Objects.requireNonNull(studentScopes, "studentScopes");
    }

    @ExceptionHandler(AcademicsAccessDeniedException.class)
    public ResponseEntity<Void> handleDenied(AcademicsAccessDeniedException ex, HttpServletResponse response) {
        noStore(response);
        return ResponseEntity.status(HttpStatus.FORBIDDEN)
                .header(HttpHeaders.CACHE_CONTROL, "private, no-store")
                .header(HttpHeaders.VARY, "Cookie")
                .header("X-Content-Type-Options", "nosniff")
                .build();
    }

    @GetMapping({"", "/"})
    public View index(HttpServletResponse response) {
        noStore(response);
        RedirectView view = new RedirectView("/academics/honor-roll", false);
        view.setStatusCode(HttpStatus.FOUND);
        return view;
    }

    // ---- 1. Honor Roll ---------------------------------------------------------------------------------

    @GetMapping("/honor-roll")
    public String honorRoll(
            @RequestParam(name = "schoolId", required = false) String schoolIdRaw,
            @RequestParam(name = "gradeLevel", required = false) String gradeLevelRaw,
            @RequestParam(name = "notice", required = false) String noticeCode,
            @RequestParam(name = "error", required = false) String errorParam,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        Context ctx = resolveContext(request, response);
        Long schoolId = parsePositiveLongOrNull(schoolIdRaw);
        String gradeLevel = clean(gradeLevelRaw);

        HonorRollDashboard dashboard = academicsService.loadHonorRollDashboard(
                ctx.ds(), ctx.actor(), schoolId, gradeLevel);

        int activeRuleCount = dashboard.rules() == null
                ? 0
                : (int) dashboard.rules().stream().filter(HonorRollRuleView::active).count();
        int populatedTierCount = dashboard.countsByTier() == null
                ? 0
                : (int) dashboard.countsByTier().values().stream().filter(c -> c != null && c > 0).count();

        addCommonModel(model, ctx, request, "/academics/honor-roll", noticeCode, errorParam);
        model.addAttribute("dashboard", dashboard);
        model.addAttribute("filterSchoolId", schoolId);
        model.addAttribute("filterGradeLevel", gradeLevel == null ? "" : gradeLevel);
        model.addAttribute("gradeOptions", GRADE_OPTIONS);
        model.addAttribute("activeRuleCount", activeRuleCount);
        model.addAttribute("populatedTierCount", populatedTierCount);
        return "academics/honor_roll";
    }

    @PostMapping("/honor-roll/rules")
    public View saveHonorRollRule(
            @RequestParam(name = "id", required = false) String idRaw,
            @RequestParam(name = "schoolId", required = false) String schoolIdRaw,
            @RequestParam(name = "tierName", defaultValue = "") String tierNameRaw,
            @RequestParam(name = "rankPriority", defaultValue = "1") String rankPriorityRaw,
            @RequestParam(name = "gpaBasis", defaultValue = "unweighted") String gpaBasisRaw,
            @RequestParam(name = "minGpa", defaultValue = "") String minGpaRaw,
            @RequestParam(name = "minCreditsAttempted", defaultValue = "0.00") String minCreditsRaw,
            @RequestParam(name = "disqualifyingGradesCsv", required = false) String disqualifyingGradesCsv,
            @RequestParam(name = "active", required = false) String activeRaw,
            @RequestParam(name = "activeSubmitted", defaultValue = "false") boolean activeSubmitted,
            HttpServletRequest request,
            HttpServletResponse response) {
        Context ctx = resolveContext(request, response);
        try {
            Long id = parseOptionalId(idRaw, "Rule");
            Long schoolId = parseOptionalId(schoolIdRaw, "School");
            String tierName = requireText(tierNameRaw, "Tier name");
            int rankPriority = parseRequiredInt(rankPriorityRaw, "Rank priority", 1, 100);
            String gpaBasis = normalizeGpaBasis(gpaBasisRaw);
            BigDecimal minGpa = parseRequiredDecimal(minGpaRaw, "Minimum GPA", BigDecimal.ZERO, new BigDecimal("10.000"));
            BigDecimal minCredits = clean(minCreditsRaw) == null
                    ? BigDecimal.ZERO
                    : parseRequiredDecimal(minCreditsRaw, "Minimum credits attempted", BigDecimal.ZERO, new BigDecimal("100.00"));
            boolean active = resolveCheckbox(activeRaw, activeSubmitted, true);

            SaveHonorRollRuleCommand command = new SaveHonorRollRuleCommand(
                    id,
                    schoolId,
                    tierName,
                    rankPriority,
                    gpaBasis,
                    minGpa,
                    minCredits,
                    clean(disqualifyingGradesCsv) == null ? "" : clean(disqualifyingGradesCsv),
                    active);
            academicsService.saveHonorRollRule(ctx.ds(), ctx.actor(), command);
            return seeOther("/academics/honor-roll?notice=rule_saved");
        } catch (AcademicsAccessDeniedException denied) {
            throw denied;
        } catch (IllegalArgumentException | IllegalStateException ex) {
            return seeOther("/academics/honor-roll?error=" + urlEncode(ex.getMessage()));
        }
    }

    @PostMapping("/honor-roll/rules/{ruleId}/delete")
    public View deleteHonorRollRule(
            @PathVariable("ruleId") long ruleId,
            HttpServletRequest request,
            HttpServletResponse response) {
        Context ctx = resolveContext(request, response);
        try {
            academicsService.deleteHonorRollRule(ctx.ds(), ctx.actor(), ruleId);
            return seeOther("/academics/honor-roll?notice=rule_deleted");
        } catch (AcademicsAccessDeniedException denied) {
            throw denied;
        } catch (IllegalArgumentException | IllegalStateException ex) {
            return seeOther("/academics/honor-roll?error=" + urlEncode(ex.getMessage()));
        }
    }

    // ---- 2. Class Rank ---------------------------------------------------------------------------------

    @GetMapping("/class-rank")
    public String classRank(
            @RequestParam(name = "schoolId", required = false) String schoolIdRaw,
            @RequestParam(name = "gradeLevel", required = false) String gradeLevelRaw,
            @RequestParam(name = "gpaBasis", required = false) String gpaBasisRaw,
            @RequestParam(name = "notice", required = false) String noticeCode,
            @RequestParam(name = "error", required = false) String errorParam,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        Context ctx = resolveContext(request, response);
        Long schoolId = parsePositiveLongOrNull(schoolIdRaw);
        String gradeLevel = clean(gradeLevelRaw);
        String gpaBasis = normalizeGpaBasis(gpaBasisRaw == null || gpaBasisRaw.isBlank() ? "weighted" : gpaBasisRaw);

        ClassRankDashboard dashboard = academicsService.loadClassRankDashboard(
                ctx.ds(), ctx.actor(), schoolId, gradeLevel, gpaBasis);

        addCommonModel(model, ctx, request, "/academics/class-rank", noticeCode, errorParam);
        model.addAttribute("dashboard", dashboard);
        model.addAttribute("filterSchoolId", dashboard.selectedSchoolId() != null ? dashboard.selectedSchoolId() : schoolId);
        model.addAttribute("filterGradeLevel",
                dashboard.selectedGradeLevel() != null ? dashboard.selectedGradeLevel() : (gradeLevel == null ? "" : gradeLevel));
        model.addAttribute("filterGpaBasis", dashboard.gpaBasis() != null ? dashboard.gpaBasis() : gpaBasis);
        model.addAttribute("gradeOptions", HIGH_SCHOOL_GRADE_OPTIONS);
        return "academics/class_rank";
    }

    // ---- 3. Batch Senior MMC Graduation Audit ----------------------------------------------------------

    @GetMapping("/graduation-audit")
    public String graduationAudit(
            @RequestParam(name = "schoolId", required = false) String schoolIdRaw,
            @RequestParam(name = "gradeLevel", required = false) String gradeLevelRaw,
            @RequestParam(name = "status", required = false) String statusRaw,
            @RequestParam(name = "notice", required = false) String noticeCode,
            @RequestParam(name = "error", required = false) String errorParam,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        Context ctx = resolveContext(request, response);
        Long schoolId = parsePositiveLongOrNull(schoolIdRaw);
        String gradeLevel = clean(gradeLevelRaw);
        String statusFilter = clean(statusRaw);

        GraduationAuditDashboard dashboard = academicsService.loadGraduationAuditDashboard(
                ctx.ds(), ctx.actor(), schoolId, gradeLevel, statusFilter);

        addCommonModel(model, ctx, request, "/academics/graduation-audit", noticeCode, errorParam);
        model.addAttribute("dashboard", dashboard);
        model.addAttribute("filterSchoolId", dashboard.selectedSchoolId() != null ? dashboard.selectedSchoolId() : schoolId);
        model.addAttribute("filterGradeLevel",
                dashboard.selectedGradeLevel() != null ? dashboard.selectedGradeLevel() : (gradeLevel == null ? "" : gradeLevel));
        model.addAttribute("filterStatus",
                dashboard.selectedStatusFilter() != null ? dashboard.selectedStatusFilter() : (statusFilter == null ? "" : statusFilter));
        model.addAttribute("gradeOptions", HIGH_SCHOOL_GRADE_OPTIONS);
        return "academics/graduation_audit";
    }

    @PostMapping("/graduation-audit/{studentId}/override")
    public View saveGraduationOverride(
            @PathVariable("studentId") long studentId,
            @RequestParam(name = "cohortYear", defaultValue = "") String cohortYearRaw,
            @RequestParam(name = "counselorStatus", required = false) String counselorStatusRaw,
            @RequestParam(name = "counselorNote", required = false) String counselorNoteRaw,
            @RequestParam(name = "filterSchoolId", required = false) String filterSchoolIdRaw,
            @RequestParam(name = "filterGradeLevel", required = false) String filterGradeLevelRaw,
            @RequestParam(name = "filterStatus", required = false) String filterStatusRaw,
            HttpServletRequest request,
            HttpServletResponse response) {
        Context ctx = resolveContext(request, response);
        String filterSuffix = buildGradAuditFilterSuffix(
                parsePositiveLongOrNull(filterSchoolIdRaw),
                clean(filterGradeLevelRaw),
                clean(filterStatusRaw));
        try {
            int cohortYear = parseRequiredInt(cohortYearRaw, "Cohort year", 2000, 2100);
            String counselorStatus = clean(counselorStatusRaw);
            String counselorNote = clean(counselorNoteRaw);
            academicsService.saveGraduationOverride(
                    ctx.ds(), ctx.actor(), studentId, cohortYear, counselorStatus, counselorNote);
            return seeOther("/academics/graduation-audit?notice=override_saved" + filterSuffix);
        } catch (AcademicsAccessDeniedException denied) {
            throw denied;
        } catch (IllegalArgumentException | IllegalStateException ex) {
            return seeOther("/academics/graduation-audit?error=" + urlEncode(ex.getMessage()) + filterSuffix);
        }
    }

    // ---- 4. CTE / Dual Enrollment / Section 21f Virtual ------------------------------------------------

    @GetMapping("/cte-virtual")
    public String cteVirtual(
            @RequestParam(name = "schoolId", required = false) String schoolIdRaw,
            @RequestParam(name = "schoolYearId", required = false) String schoolYearIdRaw,
            @RequestParam(name = "programType", required = false) String programTypeRaw,
            @RequestParam(name = "notice", required = false) String noticeCode,
            @RequestParam(name = "error", required = false) String errorParam,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        Context ctx = resolveContext(request, response);
        Long schoolId = parsePositiveLongOrNull(schoolIdRaw);
        Long schoolYearId = parsePositiveLongOrNull(schoolYearIdRaw);
        String programType = clean(programTypeRaw);

        CteVirtualDashboard dashboard = academicsService.loadCteVirtualDashboard(
                ctx.ds(), ctx.actor(), schoolId, schoolYearId, programType);
        List<StudentPickerOption> studentOptions = loadStudentsForPicker(ctx.ds(), ctx.actor());

        addCommonModel(model, ctx, request, "/academics/cte-virtual", noticeCode, errorParam);
        model.addAttribute("dashboard", dashboard);
        model.addAttribute("studentOptions", studentOptions);
        model.addAttribute("filterSchoolId", schoolId);
        model.addAttribute("filterSchoolYearId", schoolYearId);
        model.addAttribute("filterProgramType", programType == null ? "" : programType);
        return "academics/cte_virtual";
    }

    @PostMapping("/cte-virtual/courses/{courseId}")
    public View updateCourseProgramMetadata(
            @PathVariable("courseId") long courseId,
            @RequestParam(name = "cteCipCode", required = false) String cteCipCode,
            @RequestParam(name = "ctePsn", required = false) String ctePsn,
            @RequestParam(name = "deliveryMode", defaultValue = "in_person") String deliveryMode,
            @RequestParam(name = "providerName", required = false) String providerName,
            HttpServletRequest request,
            HttpServletResponse response) {
        Context ctx = resolveContext(request, response);
        try {
            academicsService.updateCourseProgramMetadata(
                    ctx.ds(),
                    ctx.actor(),
                    courseId,
                    clean(cteCipCode),
                    clean(ctePsn),
                    requireText(deliveryMode, "Delivery mode"),
                    clean(providerName));
            return seeOther("/academics/cte-virtual?notice=course_updated");
        } catch (AcademicsAccessDeniedException denied) {
            throw denied;
        } catch (IllegalArgumentException | IllegalStateException ex) {
            return seeOther("/academics/cte-virtual?error=" + urlEncode(ex.getMessage()));
        }
    }

    @PostMapping("/cte-virtual/enrollments")
    public View addStudentCteDualEnrollment(
            @RequestParam(name = "studentId", defaultValue = "") String studentIdRaw,
            @RequestParam(name = "schoolId", required = false) String schoolIdRaw,
            @RequestParam(name = "schoolYearId", defaultValue = "") String schoolYearIdRaw,
            @RequestParam(name = "courseId", required = false) String courseIdRaw,
            @RequestParam(name = "programType", defaultValue = "") String programTypeRaw,
            @RequestParam(name = "cteCipCode", required = false) String cteCipCode,
            @RequestParam(name = "ctePsn", required = false) String ctePsn,
            @RequestParam(name = "cteStatus", required = false) String cteStatus,
            @RequestParam(name = "providerOrCollegeName", required = false) String providerOrCollegeName,
            @RequestParam(name = "collegeCredits", required = false) String collegeCreditsRaw,
            @RequestParam(name = "mentorName", required = false) String mentorName,
            @RequestParam(name = "notes", required = false) String notes,
            HttpServletRequest request,
            HttpServletResponse response) {
        Context ctx = resolveContext(request, response);
        try {
            long studentId = parseRequiredId(studentIdRaw, "Student");
            Long schoolId = parseOptionalId(schoolIdRaw, "School");
            if (schoolId == null) {
                schoolId = lookupStudentSchoolId(ctx.ds(), studentId);
            }
            if (schoolId == null) {
                throw new IllegalArgumentException("School is required.");
            }
            long schoolYearId = parseRequiredId(schoolYearIdRaw, "School year");
            Long courseId = parseOptionalId(courseIdRaw, "Course");
            String programType = requireText(programTypeRaw, "Program type");
            BigDecimal collegeCredits = clean(collegeCreditsRaw) == null
                    ? null
                    : parseRequiredDecimal(collegeCreditsRaw, "College credits", BigDecimal.ZERO, new BigDecimal("120.00"));

            CreateCteDualCommand command = new CreateCteDualCommand(
                    studentId,
                    schoolId,
                    schoolYearId,
                    courseId,
                    programType,
                    clean(cteCipCode),
                    clean(ctePsn),
                    clean(cteStatus),
                    clean(providerOrCollegeName),
                    collegeCredits,
                    clean(mentorName),
                    clean(notes));
            academicsService.addStudentCteDualEnrollment(ctx.ds(), ctx.actor(), command);
            return seeOther("/academics/cte-virtual?notice=enrollment_added");
        } catch (AcademicsAccessDeniedException denied) {
            throw denied;
        } catch (IllegalArgumentException | IllegalStateException ex) {
            return seeOther("/academics/cte-virtual?error=" + urlEncode(ex.getMessage()));
        }
    }

    // ---- 5. Online Course Requests ---------------------------------------------------------------------

    @GetMapping("/course-requests")
    public String courseRequests(
            @RequestParam(name = "schoolId", required = false) String schoolIdRaw,
            @RequestParam(name = "targetYearId", required = false) String targetYearIdRaw,
            @RequestParam(name = "notice", required = false) String noticeCode,
            @RequestParam(name = "error", required = false) String errorParam,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        Context ctx = resolveContext(request, response);
        Long schoolId = parsePositiveLongOrNull(schoolIdRaw);
        Long targetYearId = parsePositiveLongOrNull(targetYearIdRaw);

        CourseRequestsDashboard dashboard = academicsService.loadCourseRequestsDashboard(
                ctx.ds(), ctx.actor(), schoolId, targetYearId);

        List<CourseRequestWindowView> requestPeriods = dashboard.windows() == null
                ? List.of()
                : dashboard.windows();
        int openPeriodCount = (int) requestPeriods.stream()
                .filter(CourseRequestWindowView::currentlyOpen)
                .count();

        LocalDate today = LocalDate.now(DISTRICT_ZONE);
        addCommonModel(model, ctx, request, "/academics/course-requests", noticeCode, errorParam);
        model.addAttribute("dashboard", dashboard);
        model.addAttribute("requestPeriods", requestPeriods);
        model.addAttribute("openPeriodCount", openPeriodCount);
        model.addAttribute("filterSchoolId", schoolId);
        model.addAttribute("filterTargetYearId", targetYearId);
        model.addAttribute("defaultOpensOn", today.toString());
        model.addAttribute("defaultClosesOn", today.plusDays(30).toString());
        return "academics/course_requests";
    }

    @PostMapping({"/course-requests/windows", "/course-requests/window"})
    public View saveCourseRequestWindow(
            @RequestParam(name = "schoolId", defaultValue = "") String schoolIdRaw,
            @RequestParam(name = "targetSchoolYearId", defaultValue = "") String targetSchoolYearIdRaw,
            @RequestParam(name = "opensOn", defaultValue = "") String opensOnRaw,
            @RequestParam(name = "closesOn", defaultValue = "") String closesOnRaw,
            @RequestParam(name = "minRequests", defaultValue = "6") String minRequestsRaw,
            @RequestParam(name = "maxRequests", defaultValue = "8") String maxRequestsRaw,
            @RequestParam(name = "portalEnabled", required = false) String portalEnabledRaw,
            @RequestParam(name = "portalEnabledSubmitted", defaultValue = "false") boolean portalEnabledSubmitted,
            @RequestParam(name = "instructions", required = false) String instructions,
            HttpServletRequest request,
            HttpServletResponse response) {
        Context ctx = resolveContext(request, response);
        try {
            long schoolId = parseRequiredId(schoolIdRaw, "School");
            long targetSchoolYearId = parseRequiredId(targetSchoolYearIdRaw, "Target school year");
            LocalDate opensOn = parseRequiredDate(opensOnRaw, "Opens on");
            LocalDate closesOn = parseRequiredDate(closesOnRaw, "Closes on");
            int minRequests = parseRequiredInt(minRequestsRaw, "Minimum requests", 0, 20);
            int maxRequests = parseRequiredInt(maxRequestsRaw, "Maximum requests", 0, 20);
            boolean portalEnabled = resolveCheckbox(portalEnabledRaw, portalEnabledSubmitted, true);

            SaveCourseRequestWindowCommand command = new SaveCourseRequestWindowCommand(
                    schoolId,
                    targetSchoolYearId,
                    opensOn,
                    closesOn,
                    minRequests,
                    maxRequests,
                    portalEnabled,
                    clean(instructions));
            academicsService.saveCourseRequestWindow(ctx.ds(), ctx.actor(), command);
            return seeOther("/academics/course-requests?notice=window_saved");
        } catch (AcademicsAccessDeniedException denied) {
            throw denied;
        } catch (IllegalArgumentException | IllegalStateException ex) {
            return seeOther("/academics/course-requests?error=" + urlEncode(ex.getMessage()));
        }
    }

    // ---- Template Formatting Helpers -------------------------------------------------------------------

    public static String formatGpa(BigDecimal gpa) {
        if (gpa == null) {
            return "—";
        }
        return gpa.setScale(3, RoundingMode.HALF_UP).toPlainString();
    }

    public static String formatCredits(BigDecimal credits) {
        if (credits == null) {
            return "0.00";
        }
        return credits.setScale(2, RoundingMode.HALF_UP).toPlainString();
    }

    public static String formatPercentile(BigDecimal percentile) {
        if (percentile == null) {
            return "—";
        }
        return percentile.setScale(1, RoundingMode.HALF_UP).toPlainString() + "%";
    }

    public static String formatTimestamp(Instant instant) {
        if (instant == null) {
            return "—";
        }
        return TS_FMT.format(instant.atZone(DISTRICT_ZONE));
    }

    public static String gpaBasisLabel(String basis) {
        if (basis == null || basis.isBlank()) {
            return "Unweighted";
        }
        return "weighted".equalsIgnoreCase(basis.trim()) ? "Weighted" : "Unweighted";
    }

    public static String joinDisqualifyingGrades(List<String> grades) {
        if (grades == null || grades.isEmpty()) {
            return "None";
        }
        return String.join(", ", grades);
    }

    public static String auditStatusLabel(String status) {
        if (status == null || status.isBlank()) {
            return "Unknown";
        }
        return switch (status.trim().toLowerCase(Locale.ROOT)) {
            case "on_track" -> "On Track";
            case "at_risk" -> "At Risk";
            case "off_track" -> "Off Track";
            case "graduated" -> "Graduated";
            default -> status.trim().replace('_', ' ');
        };
    }

    public static String auditStatusChipClass(String status) {
        if (status == null || status.isBlank()) {
            return "";
        }
        return switch (status.trim().toLowerCase(Locale.ROOT)) {
            case "on_track" -> "b3c-chip--ok";
            case "at_risk" -> "b3c-chip--warn";
            case "off_track" -> "b3c-chip--alert";
            case "graduated" -> "b3c-chip--info";
            default -> "";
        };
    }

    public static String programTypeLabel(String programType) {
        if (programType == null || programType.isBlank()) {
            return "Unknown";
        }
        return switch (programType.trim().toLowerCase(Locale.ROOT)) {
            case "cte" -> "CTE";
            case "dual_enrollment" -> "Dual Enrollment";
            case "early_middle_college" -> "Early Middle College";
            case "section_21f_virtual" -> "Section 21f Virtual";
            default -> programType.trim().replace('_', ' ');
        };
    }

    public static String programTypeChipClass(String programType) {
        if (programType == null || programType.isBlank()) {
            return "";
        }
        return switch (programType.trim().toLowerCase(Locale.ROOT)) {
            case "cte" -> "b3c-chip--info";
            case "dual_enrollment" -> "b3c-chip--plan";
            case "early_middle_college" -> "b3c-chip--ok";
            case "section_21f_virtual" -> "b3c-chip--warn";
            default -> "";
        };
    }

    public static String deliveryModeLabel(String mode) {
        if (mode == null || mode.isBlank()) {
            return "In Person";
        }
        return switch (mode.trim().toLowerCase(Locale.ROOT)) {
            case "in_person" -> "In Person";
            case "section_21f_virtual" -> "Section 21f Virtual";
            case "dual_enrollment" -> "Dual Enrollment";
            case "early_middle_college" -> "Early Middle College";
            case "blended" -> "Blended";
            default -> mode.trim().replace('_', ' ');
        };
    }

    public static String deliveryModeChipClass(String mode) {
        if (mode == null || mode.isBlank()) {
            return "";
        }
        return switch (mode.trim().toLowerCase(Locale.ROOT)) {
            case "section_21f_virtual" -> "b3c-chip--warn";
            case "dual_enrollment" -> "b3c-chip--plan";
            case "early_middle_college" -> "b3c-chip--ok";
            case "blended" -> "b3c-chip--info";
            default -> "";
        };
    }

    public static String cteStatusLabel(String status) {
        if (status == null || status.isBlank()) {
            return "—";
        }
        return switch (status.trim().toLowerCase(Locale.ROOT)) {
            case "participant" -> "Participant";
            case "concentrator" -> "Concentrator";
            case "completer" -> "Completer";
            default -> status.trim();
        };
    }

    public static String priorityLabel(String priority) {
        if (priority == null || priority.isBlank()) {
            return "Primary";
        }
        return "alternate".equalsIgnoreCase(priority.trim()) ? "Alternate" : "Primary";
    }

    public static String priorityChipClass(String priority) {
        if (priority != null && "alternate".equalsIgnoreCase(priority.trim())) {
            return "b3c-chip--plan";
        }
        return "b3c-chip--info";
    }

    // ---- Internal Helpers ------------------------------------------------------------------------------

    private void addCommonModel(
            Model model,
            Context ctx,
            HttpServletRequest request,
            String currentPath,
            String noticeCode,
            String errorParam) {
        model.addAttribute("districtName", ctx.tenant().displayName());
        model.addAttribute("schoolName", "Academics");
        model.addAttribute("privacyBlurred", PrivacyBlurFilter.isBlurred(request));
        model.addAttribute("currentPath", currentPath);
        model.addAttribute("extraCss", EXTRA_CSS);
        model.addAttribute("notice", noticeMessage(noticeCode));
        model.addAttribute("error", sanitizeError(errorParam));
    }

    private Context resolveContext(HttpServletRequest request, HttpServletResponse response) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.current()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "No active district."));
        Object attr = request.getAttribute(AccessLogInterceptor.USER_ID_ATTRIBUTE);
        if (!(attr instanceof Number id) || id.longValue() <= 0) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Sign in to access Academics.");
        }
        DataSource ds = pools.primaryFor(tenant);
        return new Context(tenant, ds, id.longValue());
    }

    private List<StudentPickerOption> loadStudentsForPicker(DataSource ds, long actor) {
        ScopeFilter filter = studentScopes.viewFilter(ds, actor);
        if (filter.isNone()) {
            return List.of();
        }
        String sql = "SELECT TOP (500) s.id, s.school_id, s.sis_id, s.first_name, s.last_name, "
                + "s.preferred_first_name, s.grade_level, s.status "
                + "FROM dbo.students s "
                + "WHERE " + filter.sql() + " "
                + "ORDER BY s.last_name ASC, s.first_name ASC, s.id ASC";
        return JdbcClient.create(ds)
                .sql(sql)
                .params(filter.params())
                .query((rs, rowNum) -> {
                    String preferred = rs.getString("preferred_first_name");
                    String first = rs.getString("first_name");
                    String last = rs.getString("last_name");
                    String effectiveFirst = (preferred != null && !preferred.isBlank())
                            ? preferred.trim()
                            : (first != null ? first.trim() : "");
                    String display = (last != null ? last.trim() : "") + ", " + effectiveFirst;
                    return new StudentPickerOption(
                            rs.getLong("id"),
                            rs.getLong("school_id"),
                            display,
                            rs.getString("sis_id"),
                            rs.getString("grade_level"),
                            rs.getString("status"));
                })
                .list();
    }

    private static Long lookupStudentSchoolId(DataSource ds, long studentId) {
        return JdbcClient.create(ds)
                .sql("SELECT TOP (1) school_id FROM dbo.students WHERE id = ?")
                .param(studentId)
                .query(Long.class)
                .optional()
                .orElse(null);
    }

    private static String buildGradAuditFilterSuffix(Long schoolId, String gradeLevel, String status) {
        StringBuilder sb = new StringBuilder();
        if (schoolId != null && schoolId > 0) {
            sb.append("&schoolId=").append(schoolId);
        }
        if (gradeLevel != null) {
            sb.append("&gradeLevel=").append(urlEncode(gradeLevel));
        }
        if (status != null) {
            sb.append("&status=").append(urlEncode(status));
        }
        return sb.toString();
    }

    private static String normalizeGpaBasis(String raw) {
        if (raw == null || raw.isBlank()) {
            return "unweighted";
        }
        String norm = raw.trim().toLowerCase(Locale.ROOT);
        if ("weighted".equals(norm) || "unweighted".equals(norm)) {
            return norm;
        }
        throw new IllegalArgumentException("GPA basis must be weighted or unweighted.");
    }

    private static boolean resolveCheckbox(String raw, boolean submittedMarker, boolean defaultWhenOmitted) {
        if (raw != null && !raw.isBlank()) {
            String trimmed = raw.trim().toLowerCase(Locale.ROOT);
            return "true".equals(trimmed) || "1".equals(trimmed) || "on".equals(trimmed) || "yes".equals(trimmed);
        }
        return submittedMarker ? false : defaultWhenOmitted;
    }

    private static long parseRequiredId(String raw, String label) {
        Long value = parseOptionalId(raw, label);
        if (value == null) {
            throw new IllegalArgumentException(label + " is required.");
        }
        return value;
    }

    private static Long parseOptionalId(String raw, String label) {
        String trimmed = clean(raw);
        if (trimmed == null) {
            return null;
        }
        try {
            long value = Long.parseLong(trimmed);
            if (value <= 0) {
                throw new IllegalArgumentException(label + " must be a positive identifier.");
            }
            return value;
        } catch (NumberFormatException ex) {
            throw new IllegalArgumentException(label + " is invalid.");
        }
    }

    private static Long parsePositiveLongOrNull(String raw) {
        String trimmed = clean(raw);
        if (trimmed == null) {
            return null;
        }
        try {
            long val = Long.parseLong(trimmed);
            return val > 0 ? val : null;
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    private static int parseRequiredInt(String raw, String label, int min, int max) {
        String trimmed = clean(raw);
        if (trimmed == null) {
            throw new IllegalArgumentException(label + " is required.");
        }
        try {
            int val = Integer.parseInt(trimmed);
            if (val < min || val > max) {
                throw new IllegalArgumentException(label + " must be between " + min + " and " + max + ".");
            }
            return val;
        } catch (NumberFormatException ex) {
            throw new IllegalArgumentException(label + " must be a whole number.");
        }
    }

    private static BigDecimal parseRequiredDecimal(String raw, String label, BigDecimal min, BigDecimal max) {
        String trimmed = clean(raw);
        if (trimmed == null) {
            throw new IllegalArgumentException(label + " is required.");
        }
        try {
            BigDecimal val = new BigDecimal(trimmed);
            if (val.compareTo(min) < 0 || val.compareTo(max) > 0) {
                throw new IllegalArgumentException(label + " must be between " + min + " and " + max + ".");
            }
            return val;
        } catch (NumberFormatException ex) {
            throw new IllegalArgumentException(label + " must be a valid decimal number.");
        }
    }

    private static LocalDate parseRequiredDate(String raw, String label) {
        String trimmed = clean(raw);
        if (trimmed == null) {
            throw new IllegalArgumentException(label + " is required.");
        }
        try {
            return LocalDate.parse(trimmed);
        } catch (DateTimeParseException ex) {
            throw new IllegalArgumentException(label + " must use YYYY-MM-DD format.");
        }
    }

    private static String requireText(String raw, String label) {
        String trimmed = clean(raw);
        if (trimmed == null) {
            throw new IllegalArgumentException(label + " is required.");
        }
        return trimmed;
    }

    private static String clean(String raw) {
        if (raw == null) {
            return null;
        }
        String trimmed = raw.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private static String sanitizeError(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String trimmed = raw.trim();
        return trimmed.length() > 320 ? trimmed.substring(0, 320) : trimmed;
    }

    private static String urlEncode(String raw) {
        String safe = (raw == null || raw.isBlank()) ? "Action could not be completed." : raw.trim();
        if (safe.length() > 280) {
            safe = safe.substring(0, 280);
        }
        return URLEncoder.encode(safe, StandardCharsets.UTF_8);
    }

    private static void noStore(HttpServletResponse response) {
        response.setHeader(HttpHeaders.CACHE_CONTROL, "private, no-store");
        response.setHeader(HttpHeaders.VARY, "Cookie");
        response.setHeader("X-Content-Type-Options", "nosniff");
    }

    private static View seeOther(String target) {
        RedirectView view = new RedirectView(target, false);
        view.setStatusCode(HttpStatus.SEE_OTHER);
        return view;
    }

    private static String noticeMessage(String code) {
        if (code == null || code.isBlank()) {
            return null;
        }
        return switch (code.trim()) {
            case "rule_saved" -> "Honor roll tier rule saved.";
            case "rule_deleted" -> "Honor roll tier rule removed.";
            case "override_saved" -> "Counselor graduation audit review saved.";
            case "course_updated" -> "Course CTE and virtual delivery metadata updated.";
            case "enrollment_added" -> "Student CTE, dual enrollment, or Section 21f record added.";
            case "window_saved" -> "Course request submission period saved.";
            default -> null;
        };
    }

    private record Context(TenantDescriptor tenant, DataSource ds, long actor) {}
}
