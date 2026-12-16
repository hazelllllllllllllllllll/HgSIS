package org.hydrogen.web.assessments;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.math.BigDecimal;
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
import org.hydrogen.domain.assessments.AssessmentAccessDeniedException;
import org.hydrogen.domain.assessments.AssessmentModels.AssessmentDashboard;
import org.hydrogen.domain.assessments.AssessmentModels.AssessmentFamily;
import org.hydrogen.domain.assessments.AssessmentModels.AssessmentImportResult;
import org.hydrogen.domain.assessments.AssessmentModels.ProficiencyLevel;
import org.hydrogen.domain.assessments.AssessmentModels.RecordAssessmentCommand;
import org.hydrogen.domain.assessments.AssessmentModels.StudentAssessmentProfile;
import org.hydrogen.domain.assessments.AssessmentRepositoryService;
import org.hydrogen.domain.enrollment.Neighbors;
import org.hydrogen.domain.enrollment.Student;
import org.hydrogen.domain.enrollment.StudentService;
import org.hydrogen.domain.roles.StudentScopeService;
import org.hydrogen.domain.roles.StudentScopeService.ScopeFilter;
import org.hydrogen.web.audit.AccessLogInterceptor;
import org.hydrogen.web.audit.AuditsStudentAccess;
import org.hydrogen.web.students.StudentFrame;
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
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.View;
import org.springframework.web.servlet.view.RedirectView;

/**
 * Web controller for the Longitudinal Assessment Repository, Michigan Read by Grade Three (RBG3)
 * IRIP Action Queue, multi-family CSV importer, and Student 360 Assessments tab.
 */
@Controller
@ConditionalOnHydrogenRole(HydrogenRole.WEB)
@AuditsStudentAccess(action = "assessments_repository")
public class AssessmentsController {

    private static final String EXTRA_CSS = "/css/academics.css";
    private static final ZoneId DISTRICT_ZONE = ZoneId.of("America/Detroit");
    private static final DateTimeFormatter TS_FMT =
            DateTimeFormatter.ofPattern("MMM d, yyyy h:mm a z", Locale.US);
    private static final String IRIP_CREATED_TOAST = "Read by Grade Three IRIP created in MTSS.";

    /** Scoped student option rendered inside {@code [data-student-picker]} dropdowns. */
    public record StudentPickerOption(
            long studentId,
            long schoolId,
            String displayName,
            String localId,
            String gradeLevel) {}

    private final AssessmentRepositoryService assessmentService;
    private final TenantPoolManager pools;
    private final StudentScopeService studentScopes;
    private final StudentService studentService;

    @Autowired
    public AssessmentsController(
            AssessmentRepositoryService assessmentService,
            TenantPoolManager pools,
            StudentScopeService studentScopes,
            StudentService studentService) {
        this.assessmentService = Objects.requireNonNull(assessmentService, "assessmentService");
        this.pools = Objects.requireNonNull(pools, "pools");
        this.studentScopes = Objects.requireNonNull(studentScopes, "studentScopes");
        this.studentService = Objects.requireNonNull(studentService, "studentService");
    }

    @ExceptionHandler(AssessmentAccessDeniedException.class)
    public ResponseEntity<Void> handleDenied(AssessmentAccessDeniedException ex, HttpServletResponse response) {
        noStore(response);
        return ResponseEntity.status(HttpStatus.FORBIDDEN)
                .header(HttpHeaders.CACHE_CONTROL, "private, no-store")
                .header(HttpHeaders.VARY, "Cookie")
                .header("X-Content-Type-Options", "nosniff")
                .build();
    }

    // ---- 1. District / School Longitudinal Assessments Dashboard ----------------------------------------

    @GetMapping("/assessments")
    public String index(
            @RequestParam(name = "schoolId", required = false) String schoolIdRaw,
            @RequestParam(name = "family", required = false) String familyRaw,
            @RequestParam(name = "subject", required = false) String subjectRaw,
            @RequestParam(name = "proficiency", required = false) String proficiencyRaw,
            @RequestParam(name = "notice", required = false) String notice,
            @RequestParam(name = "error", required = false) String error,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        Context ctx = resolveContext(request, response);
        Long schoolId = parsePositiveLongOrNull(schoolIdRaw);
        String family = clean(familyRaw);
        String subject = clean(subjectRaw);
        String proficiency = clean(proficiencyRaw);

        AssessmentDashboard dashboard = assessmentService.loadDashboard(
                ctx.ds(), ctx.actor(), schoolId, family, subject, proficiency);
        List<StudentPickerOption> studentOptions = loadActiveStudentsForPicker(ctx.ds(), ctx.actor());

        populateDashboardModel(
                ctx,
                request,
                model,
                dashboard,
                studentOptions,
                schoolId,
                family,
                subject,
                proficiency,
                null,
                sanitizeMessage(notice),
                sanitizeMessage(error));
        return "assessments/index";
    }

    // ---- 2. Manual Assessment Score Entry ---------------------------------------------------------------

    @PostMapping("/assessments/entry")
    public View recordScore(
            @RequestParam(name = "studentId", defaultValue = "") String studentIdRaw,
            @RequestParam(name = "assessmentFamily", defaultValue = "") String assessmentFamily,
            @RequestParam(name = "subjectArea", defaultValue = "") String subjectArea,
            @RequestParam(name = "administrationWindow", required = false) String administrationWindow,
            @RequestParam(name = "administeredOn", defaultValue = "") String administeredOnRaw,
            @RequestParam(name = "gradeTested", required = false) String gradeTested,
            @RequestParam(name = "scaleScore", required = false) String scaleScoreRaw,
            @RequestParam(name = "percentile", required = false) String percentileRaw,
            @RequestParam(name = "proficiencyLevel", defaultValue = "") String proficiencyLevel,
            @RequestParam(name = "growthPercentile", required = false) String growthPercentileRaw,
            @RequestParam(name = "lexileScore", required = false) String lexileScoreRaw,
            @RequestParam(name = "notes", required = false) String notes,
            @RequestParam(name = "returnTo", required = false) String returnTo,
            HttpServletRequest request,
            HttpServletResponse response) {
        Context ctx = resolveContext(request, response);
        Long parsedStudentId = parsePositiveLongOrNull(studentIdRaw);
        String baseRedirect = resolveEntryRedirect(returnTo, parsedStudentId);

        // Enforce manage permission before field validation so unauthorized actors always receive 403.
        if (!assessmentService.canManage(ctx.ds(), ctx.actor())) {
            throw new AssessmentAccessDeniedException("You do not have permission to record assessment scores.");
        }

        try {
            if (parsedStudentId == null) {
                throw new IllegalArgumentException("Select a student before saving an assessment score.");
            }
            LocalDate administeredOn = parseRequiredDate(administeredOnRaw, "Administration date");
            BigDecimal scaleScore = parseOptionalDecimal(scaleScoreRaw, "Scale score");
            Integer percentile = parseOptionalInt(percentileRaw, "Percentile");
            Integer growthPercentile = parseOptionalInt(growthPercentileRaw, "Growth percentile");
            Integer lexileScore = parseOptionalInt(lexileScoreRaw, "Lexile score");

            RecordAssessmentCommand command = new RecordAssessmentCommand(
                    parsedStudentId,
                    clean(assessmentFamily),
                    clean(subjectArea),
                    clean(administrationWindow),
                    administeredOn,
                    clean(gradeTested),
                    scaleScore,
                    percentile,
                    clean(proficiencyLevel),
                    growthPercentile,
                    lexileScore,
                    clean(notes));

            var saved = assessmentService.recordScore(ctx.ds(), ctx.actor(), command);
            String toast = "Saved " + saved.familyLabel() + " " + saved.subjectArea()
                    + " score for " + saved.studentName() + ".";
            return seeOther(baseRedirect + "?notice=" + urlEncode(toast));
        } catch (AssessmentAccessDeniedException denied) {
            throw denied;
        } catch (IllegalArgumentException | IllegalStateException ex) {
            return seeOther(baseRedirect + "?error=" + urlEncode(ex.getMessage()));
        }
    }

    // ---- 3. Multi-Family CSV Bulk Importer (Dry-Run + Live Commit) --------------------------------------

    @PostMapping("/assessments/import")
    public String importCsv(
            @RequestParam(name = "assessmentFamily", defaultValue = "") String assessmentFamily,
            @RequestParam(name = "file", required = false) MultipartFile file,
            @RequestParam(name = "dryRun", defaultValue = "false") boolean dryRun,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        Context ctx = resolveContext(request, response);

        // Enforce manage permission before reading upload payload so unauthorized actors always get 403.
        if (!assessmentService.canManage(ctx.ds(), ctx.actor())) {
            throw new AssessmentAccessDeniedException("You do not have permission to import assessment scores.");
        }

        List<StudentPickerOption> studentOptions = loadActiveStudentsForPicker(ctx.ds(), ctx.actor());
        if (file == null || file.isEmpty()) {
            AssessmentDashboard dashboard = assessmentService.loadDashboard(ctx.ds(), ctx.actor(), null, null, null, null);
            populateDashboardModel(
                    ctx, request, model, dashboard, studentOptions, null, null, null, null, null,
                    null, "Select a CSV file before uploading assessment scores.");
            return "assessments/index";
        }

        String originalName = clean(file.getOriginalFilename());
        String fileName = originalName != null ? originalName : "assessments.csv";
        try {
            byte[] csvBytes = file.getBytes();
            AssessmentImportResult result = assessmentService.importCsv(
                    ctx.ds(), ctx.actor(), assessmentFamily, fileName, csvBytes, dryRun);
            AssessmentDashboard dashboard = assessmentService.loadDashboard(ctx.ds(), ctx.actor(), null, null, null, null);
            String toast = dryRun
                    ? "Dry-run preview complete for " + result.fileName() + " (" + result.familyLabel() + "): "
                            + result.matchedRows() + " of " + result.totalRows() + " rows matched, "
                            + result.skippedRows() + " skipped."
                    : "Imported " + result.importedRows() + " " + result.familyLabel() + " scores from "
                            + result.fileName() + " (" + result.skippedRows() + " skipped, "
                            + result.rbg3AlertsTriggered() + " Read by Grade Three alerts flagged).";
            populateDashboardModel(
                    ctx, request, model, dashboard, studentOptions, null, null, null, null, result,
                    toast, null);
            return "assessments/index";
        } catch (AssessmentAccessDeniedException denied) {
            throw denied;
        } catch (IOException ioEx) {
            AssessmentDashboard dashboard = assessmentService.loadDashboard(ctx.ds(), ctx.actor(), null, null, null, null);
            populateDashboardModel(
                    ctx, request, model, dashboard, studentOptions, null, null, null, null, null,
                    null, "Unable to read the uploaded CSV file.");
            return "assessments/index";
        } catch (IllegalArgumentException | IllegalStateException ex) {
            AssessmentDashboard dashboard = assessmentService.loadDashboard(ctx.ds(), ctx.actor(), null, null, null, null);
            populateDashboardModel(
                    ctx, request, model, dashboard, studentOptions, null, null, null, null, null,
                    null, sanitizeMessage(ex.getMessage()));
            return "assessments/index";
        }
    }

    // ---- 4. One-Click Read by Grade Three IRIP Creation -------------------------------------------------

    @PostMapping("/assessments/{assessmentId}/create-irip")
    public View createRbg3Irip(
            @PathVariable("assessmentId") long assessmentId,
            @RequestParam(name = "returnStudentId", required = false) String returnStudentIdRaw,
            HttpServletRequest request,
            HttpServletResponse response) {
        Context ctx = resolveContext(request, response);
        Long returnStudentId = parsePositiveLongOrNull(returnStudentIdRaw);
        String baseRedirect = returnStudentId != null
                ? "/students/" + returnStudentId + "/assessments"
                : "/assessments";
        try {
            assessmentService.createRbg3IripFromAssessment(ctx.ds(), ctx.actor(), assessmentId);
            return seeOther(baseRedirect + "?notice=" + urlEncode(IRIP_CREATED_TOAST));
        } catch (AssessmentAccessDeniedException denied) {
            throw denied;
        } catch (IllegalArgumentException | IllegalStateException ex) {
            return seeOther(baseRedirect + "?error=" + urlEncode(ex.getMessage()));
        }
    }

    // ---- 5. Student 360 Longitudinal Assessments Tab ----------------------------------------------------

    @GetMapping("/students/{studentId}/assessments")
    public String studentAssessmentsTab(
            @PathVariable("studentId") long studentId,
            @RequestParam(name = "q", defaultValue = "") String q,
            @RequestParam(name = "notice", required = false) String notice,
            @RequestParam(name = "error", required = false) String error,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        Context ctx = resolveContext(request, response);
        StudentAssessmentProfile profile;
        try {
            profile = assessmentService.loadStudentProfile(ctx.ds(), ctx.actor(), studentId);
        } catch (IllegalArgumentException notFound) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, notFound.getMessage(), notFound);
        }

        Student student = studentService.find(ctx.ds(), studentId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Student not found."));

        String cleanQ = q == null ? "" : q.trim();
        Neighbors neighbors = StudentFrame.resolveNeighbors(studentId, cleanQ);
        boolean canEdit = studentScopes.canEdit(ctx.ds(), ctx.actor(), studentId);
        StudentFrame frame = new StudentFrame(
                ctx.tenant().displayName(),
                PrivacyBlurFilter.isBlurred(request),
                student,
                "assessments",
                cleanQ,
                neighbors,
                sanitizeMessage(notice),
                canEdit);

        model.addAttribute("frame", frame);
        model.addAttribute("profile", profile);
        model.addAttribute("families", AssessmentFamily.values());
        model.addAttribute("proficiencyLevels", ProficiencyLevel.values());
        model.addAttribute("error", sanitizeMessage(error));
        model.addAttribute("todayDate", LocalDate.now(DISTRICT_ZONE).toString());
        return "assessments/student_tab";
    }

    // ---- Template Formatting Helpers --------------------------------------------------------------------

    public static String proficiencyChipClass(String level) {
        if (level == null || level.isBlank()) {
            return "";
        }
        return switch (level.trim().toLowerCase(Locale.ROOT)) {
            case "advanced" -> "b3c-chip--ok";
            case "proficient" -> "b3c-chip--info";
            case "partially_proficient" -> "b3c-chip--warn";
            case "not_proficient" -> "b3c-chip--alert";
            default -> "";
        };
    }

    public static String windowLabel(String administrationWindow) {
        if (administrationWindow == null || administrationWindow.isBlank()) {
            return "—";
        }
        return switch (administrationWindow.trim().toLowerCase(Locale.ROOT)) {
            case "fall" -> "Fall";
            case "winter" -> "Winter";
            case "spring" -> "Spring";
            case "summative" -> "Summative";
            default -> administrationWindow.trim();
        };
    }

    public static String formatScore(BigDecimal score) {
        if (score == null) {
            return "—";
        }
        BigDecimal stripped = score.stripTrailingZeros();
        if (stripped.scale() < 0) {
            stripped = stripped.setScale(0);
        }
        return stripped.toPlainString();
    }

    public static String formatPct(BigDecimal pct) {
        if (pct == null) {
            return "0.0%";
        }
        return pct.toPlainString() + "%";
    }

    public static String formatTimestamp(Instant instant) {
        if (instant == null) {
            return "—";
        }
        return TS_FMT.format(instant.atZone(DISTRICT_ZONE));
    }

    public static String batchStatusChipClass(String status) {
        if (status == null || status.isBlank()) {
            return "";
        }
        return switch (status.trim().toLowerCase(Locale.ROOT)) {
            case "committed" -> "b3c-chip--ok";
            case "dry_run" -> "b3c-chip--warn";
            case "failed" -> "b3c-chip--alert";
            default -> "b3c-chip--info";
        };
    }

    public static String batchStatusLabel(String status) {
        if (status == null || status.isBlank()) {
            return "Unknown";
        }
        return switch (status.trim().toLowerCase(Locale.ROOT)) {
            case "committed" -> "Committed";
            case "dry_run" -> "Dry Run";
            case "failed" -> "Failed";
            default -> status.trim();
        };
    }

    // ---- Internal Helpers -------------------------------------------------------------------------------

    private void populateDashboardModel(
            Context ctx,
            HttpServletRequest request,
            Model model,
            AssessmentDashboard dashboard,
            List<StudentPickerOption> studentOptions,
            Long filterSchoolId,
            String filterFamily,
            String filterSubject,
            String filterProficiency,
            AssessmentImportResult lastImportResult,
            String notice,
            String error) {
        model.addAttribute("districtName", ctx.tenant().displayName());
        model.addAttribute("schoolName", "Assessments");
        model.addAttribute("privacyBlurred", PrivacyBlurFilter.isBlurred(request));
        model.addAttribute("currentPath", "/assessments");
        model.addAttribute("extraCss", EXTRA_CSS);
        model.addAttribute("dashboard", dashboard);
        model.addAttribute("studentOptions", studentOptions);
        model.addAttribute("families", AssessmentFamily.values());
        model.addAttribute("proficiencyLevels", ProficiencyLevel.values());
        model.addAttribute("filterSchoolId", filterSchoolId);
        model.addAttribute("filterFamily", filterFamily == null ? "" : filterFamily);
        model.addAttribute("filterSubject", filterSubject == null ? "" : filterSubject);
        model.addAttribute("filterProficiency", filterProficiency == null ? "" : filterProficiency);
        model.addAttribute("lastImportResult", lastImportResult);
        model.addAttribute("notice", notice);
        model.addAttribute("error", error);
        model.addAttribute("todayDate", LocalDate.now(DISTRICT_ZONE).toString());
    }

    private Context resolveContext(HttpServletRequest request, HttpServletResponse response) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.current()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "No active district."));
        Object attr = request.getAttribute(AccessLogInterceptor.USER_ID_ATTRIBUTE);
        if (!(attr instanceof Number id) || id.longValue() <= 0) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Sign in to access Assessments.");
        }
        DataSource ds = pools.primaryFor(tenant);
        return new Context(tenant, ds, id.longValue());
    }

    private List<StudentPickerOption> loadActiveStudentsForPicker(DataSource ds, long actor) {
        ScopeFilter filter = studentScopes.viewFilter(ds, actor);
        if (filter.isNone()) {
            return List.of();
        }
        String sql = "SELECT TOP (500) s.id, s.school_id, s.sis_id, s.first_name, s.last_name, "
                + "s.preferred_first_name, s.grade_level "
                + "FROM dbo.students s "
                + "WHERE s.status = N'active' AND " + filter.sql() + " "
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
                            rs.getString("grade_level"));
                })
                .list();
    }

    private static String resolveEntryRedirect(String returnTo, Long studentId) {
        if ("student".equalsIgnoreCase(clean(returnTo)) && studentId != null && studentId > 0) {
            return "/students/" + studentId + "/assessments";
        }
        return "/assessments";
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

    private static LocalDate parseRequiredDate(String raw, String label) {
        String s = clean(raw);
        if (s == null) {
            throw new IllegalArgumentException(label + " is required.");
        }
        try {
            return LocalDate.parse(s);
        } catch (DateTimeParseException ex) {
            throw new IllegalArgumentException("Enter " + label + " in YYYY-MM-DD format.");
        }
    }

    private static BigDecimal parseOptionalDecimal(String raw, String label) {
        String s = clean(raw);
        if (s == null) {
            return null;
        }
        try {
            return new BigDecimal(s);
        } catch (NumberFormatException ex) {
            throw new IllegalArgumentException(label + " must be a valid decimal number.");
        }
    }

    private static Integer parseOptionalInt(String raw, String label) {
        String s = clean(raw);
        if (s == null) {
            return null;
        }
        try {
            return Integer.valueOf(s);
        } catch (NumberFormatException ex) {
            throw new IllegalArgumentException(label + " must be a whole number.");
        }
    }

    private static Long parsePositiveLongOrNull(String raw) {
        String s = clean(raw);
        if (s == null) {
            return null;
        }
        try {
            long val = Long.parseLong(s);
            return val > 0 ? val : null;
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    private static String clean(String raw) {
        if (raw == null) {
            return null;
        }
        String trimmed = raw.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private static String sanitizeMessage(String raw) {
        String s = clean(raw);
        if (s == null) {
            return null;
        }
        return s.length() > 300 ? s.substring(0, 300) : s;
    }

    private static String urlEncode(String value) {
        String safe = sanitizeMessage(value);
        if (safe == null) {
            safe = "Action could not be completed.";
        }
        return URLEncoder.encode(safe, StandardCharsets.UTF_8);
    }

    private record Context(TenantDescriptor tenant, DataSource ds, long actor) {}
}
