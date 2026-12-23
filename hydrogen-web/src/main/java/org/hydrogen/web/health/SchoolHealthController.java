package org.hydrogen.web.health;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import javax.sql.DataSource;
import org.hydrogen.core.role.ConditionalOnHydrogenRole;
import org.hydrogen.core.role.HydrogenRole;
import org.hydrogen.core.tenant.TenantContext;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.domain.documents.StudentDocumentLinkService;
import org.hydrogen.domain.documents.StudentDocumentModels.DocumentSummary;
import org.hydrogen.domain.enrollment.SchoolDirectory;
import org.hydrogen.domain.enrollment.SchoolOption;
import org.hydrogen.domain.enrollment.Student;
import org.hydrogen.domain.enrollment.StudentService;
import org.hydrogen.domain.health.HealthAccessService;
import org.hydrogen.domain.health.HealthClinicalNoteService;
import org.hydrogen.domain.health.HealthModels.*;
import org.hydrogen.domain.health.HealthPhase1Service;
import org.hydrogen.spi.health.ImmunizationCompliancePack.ExportedFeed;
import org.hydrogen.web.audit.AccessLogInterceptor;
import org.hydrogen.web.audit.AuditsStudentAccess;
import org.hydrogen.web.security.TemplateSecurity;
import org.hydrogen.web.students.StudentFrame;
import org.hydrogen.web.ui.PrivacyBlurFilter;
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
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;

/**
 * Web controller for School Health &amp; Clinic Phase 1 ({@code /health/**} and {@code /students/{studentId}/health}).
 *
 * <p>Every route enforces FERPA access logging ({@link AuditsStudentAccess}), {@code Cache-Control: private, no-store},
 * {@code Vary: Cookie}, zero student names in {@code <title>}, server-rendered Privacy Blur, and the 3-tier
 * health privacy boundary enforced by {@link HealthAccessService}, {@link HealthPhase1Service}, and
 * {@link HealthClinicalNoteService}.
 */
@Controller
@ConditionalOnHydrogenRole(HydrogenRole.WEB)
@AuditsStudentAccess(action = "health")
public class SchoolHealthController {

    private static final long MAX_IMPORT_BYTES = 2 * 1024 * 1024;

    private final TenantPoolManager pools;
    private final HealthAccessService access;
    private final HealthPhase1Service health;
    private final HealthClinicalNoteService clinicalNotes;
    private final StudentService students;
    private final SchoolDirectory schools;
    private volatile StudentDocumentLinkService documentLinkService;

    public SchoolHealthController(
            TenantPoolManager pools,
            HealthAccessService access,
            HealthPhase1Service health,
            HealthClinicalNoteService clinicalNotes,
            StudentService students,
            SchoolDirectory schools) {
        this.pools = Objects.requireNonNull(pools, "pools");
        this.access = Objects.requireNonNull(access, "access");
        this.health = Objects.requireNonNull(health, "health");
        this.clinicalNotes = Objects.requireNonNull(clinicalNotes, "clinicalNotes");
        this.students = Objects.requireNonNull(students, "students");
        this.schools = Objects.requireNonNull(schools, "schools");
    }

    @Autowired(required = false)
    public void setDocumentLinkService(StudentDocumentLinkService documentLinkService) {
        this.documentLinkService = documentLinkService;
    }

    @GetMapping("/health")
    @AuditsStudentAccess(action = "viewed_health_home")
    public String home(HttpServletRequest request, HttpServletResponse response) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);
        HealthAccessService.DeskAccess desk = access.deskAccessFor(ds, actor);
        if (!desk.moduleEnabled() || !desk.canViewDesk()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Not authorized to access School Health");
        }
        return "redirect:/health/mcir";
    }

    // ---- MCIR Immunization Compliance Dashboard, Export, Import & Reconciliation ------------------------

    @GetMapping("/health/mcir")
    @AuditsStudentAccess(action = "viewed_health_mcir")
    public String mcirDashboard(
            @RequestParam(name = "schoolId", required = false) Long schoolId,
            @RequestParam(name = "cohort", required = false, defaultValue = "reportable") String cohort,
            @RequestParam(name = "notice", required = false) String notice,
            @RequestParam(name = "error", required = false) String error,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);
        HealthAccessService.DeskAccess desk = access.deskAccessFor(ds, actor);
        McirDashboardView dashboard;
        try {
            dashboard = health.loadMcirDashboard(ds, actor, schoolId, cohort);
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        }

        List<SchoolOption> visibleSchools = visibleSchools(ds, desk);
        model.addAttribute("districtName", tenant.displayName());
        model.addAttribute("schoolName", schoolHeaderName(visibleSchools, schoolId, desk.districtWide()));
        model.addAttribute("privacyBlurred", PrivacyBlurFilter.isBlurred(request));
        model.addAttribute("currentPath", requestPath(request));
        model.addAttribute("dashboard", dashboard);
        model.addAttribute("schools", visibleSchools);
        model.addAttribute("selectedSchoolId", schoolId);
        model.addAttribute("selectedCohort", cohort == null ? "reportable" : cohort);
        model.addAttribute("canManageScreenings", desk.canManageScreenings());
        model.addAttribute("canViewClinicOps", desk.canViewClinicOps());
        model.addAttribute("notice", notice);
        model.addAttribute("error", error);
        return "health/mcir";
    }

    @GetMapping("/health/mcir/export")
    @AuditsStudentAccess(action = "exported_health_mcir")
    public ResponseEntity<byte[]> exportMcir(
            @RequestParam(name = "format", defaultValue = "mi_mcir_csv") String format,
            @RequestParam(name = "idField", defaultValue = "sis_id") String idField,
            @RequestParam(name = "schoolId", required = false) Long schoolId,
            HttpServletRequest request,
            HttpServletResponse response) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);
        ExportedFeed feed;
        try {
            feed = health.exportMcirRoster(ds, actor, schoolId, format, idField);
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        }
        if (!feed.ok()) {
            String msg = "Export blocked (" + feed.errors().size() + " issue(s)): "
                    + feed.errors().stream()
                            .map(e -> e.sisId() + " [" + e.field() + "]: " + e.message())
                            .collect(java.util.stream.Collectors.joining("; "));
            return ResponseEntity.status(HttpStatus.UNPROCESSABLE_CONTENT)
                    .header(HttpHeaders.CACHE_CONTROL, "private, no-store")
                    .header(HttpHeaders.VARY, "Cookie")
                    .contentType(MediaType.TEXT_PLAIN)
                    .body(msg.getBytes(StandardCharsets.UTF_8));
        }
        MediaType mt = MediaType.parseMediaType(feed.mediaType());
        return ResponseEntity.ok()
                .header(HttpHeaders.CACHE_CONTROL, "private, no-store")
                .header(HttpHeaders.VARY, "Cookie")
                .header(HttpHeaders.CONTENT_DISPOSITION,
                        ContentDisposition.attachment().filename(feed.fileName(), StandardCharsets.UTF_8).build().toString())
                .contentType(mt)
                .body(feed.content());
    }

    @PostMapping("/health/mcir/import")
    @AuditsStudentAccess(action = "imported_health_mcir")
    public String importMcir(
            @RequestParam("file") MultipartFile file,
            @RequestParam(name = "schoolId", required = false) Long schoolId,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);
        if (file == null || file.isEmpty()) {
            redirect.addAttribute("error", "Choose a MCIR status CSV file to upload.");
            return "redirect:/health/mcir";
        }
        if (file.getSize() > MAX_IMPORT_BYTES) {
            redirect.addAttribute("error", "MCIR import file exceeds the 2 MB limit.");
            return "redirect:/health/mcir";
        }
        try {
            ImportBatchSummary summary = health.importMcirStatusFile(
                    ds, actor, schoolId, file.getOriginalFilename(), file.getBytes());
            StringBuilder note = new StringBuilder("MCIR import batch #")
                    .append(summary.batchId()).append(": ")
                    .append(summary.autoMatchedCount()).append(" auto-matched, ")
                    .append(summary.exceptionCount()).append(" exception(s).");
            if (!summary.parseErrors().isEmpty()) {
                note.append(" Parse warnings: ").append(summary.parseErrors().size()).append('.');
            }
            redirect.addAttribute("notice", note.toString());
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException | IOException e) {
            redirect.addAttribute("error", e.getMessage());
        }
        if (schoolId != null && schoolId > 0) {
            redirect.addAttribute("schoolId", schoolId);
        }
        return "redirect:/health/mcir";
    }

    @PostMapping("/health/mcir/reconcile/{rowId}")
    @AuditsStudentAccess(action = "reconciled_health_mcir")
    public String reconcileRow(
            @PathVariable("rowId") long rowId,
            @RequestParam("action") String action,
            @RequestParam(name = "studentId", required = false) Long studentId,
            @RequestParam(name = "schoolId", required = false) Long schoolId,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);
        try {
            health.resolveReconciliationRow(ds, actor, rowId, action, studentId);
            redirect.addAttribute("notice", "ignore".equalsIgnoreCase(action)
                    ? "MCIR reconciliation row ignored."
                    : "MCIR status linked to student.");
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            redirect.addAttribute("error", e.getMessage());
        }
        if (schoolId != null && schoolId > 0) {
            redirect.addAttribute("schoolId", schoolId);
        }
        return "redirect:/health/mcir";
    }

    // ---- Kindergarten Vision, Hearing & Dental (KOHA) Screenings Console --------------------------------

    @GetMapping("/health/screenings")
    @AuditsStudentAccess(action = "viewed_health_screenings")
    public String screeningsConsole(
            @RequestParam(name = "schoolId", required = false) Long schoolId,
            @RequestParam(name = "type", required = false, defaultValue = "") String type,
            @RequestParam(name = "notice", required = false) String notice,
            @RequestParam(name = "error", required = false) String error,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);
        HealthAccessService.DeskAccess desk = access.deskAccessFor(ds, actor);
        List<ScreeningEntry> entries;
        try {
            entries = health.listScreenings(ds, actor, schoolId, type);
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        }

        List<SchoolOption> visibleSchools = visibleSchools(ds, desk);
        model.addAttribute("districtName", tenant.displayName());
        model.addAttribute("schoolName", schoolHeaderName(visibleSchools, schoolId, desk.districtWide()));
        model.addAttribute("privacyBlurred", PrivacyBlurFilter.isBlurred(request));
        model.addAttribute("currentPath", requestPath(request));
        model.addAttribute("screenings", entries);
        model.addAttribute("schools", visibleSchools);
        model.addAttribute("selectedSchoolId", schoolId);
        model.addAttribute("selectedType", type == null ? "" : type);
        model.addAttribute("canViewClinicOps", desk.canViewClinicOps());
        model.addAttribute("canManageScreenings", desk.canManageScreenings());
        model.addAttribute("notice", notice);
        model.addAttribute("error", error);
        return "health/screenings";
    }

    @PostMapping("/health/screenings")
    @AuditsStudentAccess(action = "recorded_health_screening")
    public String createScreeningFromConsole(
            @RequestParam("studentId") long studentId,
            @RequestParam("screeningType") String screeningType,
            @RequestParam(name = "screenedOn", required = false) String screenedOnRaw,
            @RequestParam("result") String result,
            @RequestParam(name = "kohaTreatmentClass", required = false) String kohaTreatmentClass,
            @RequestParam(name = "providerType", required = false) String providerType,
            @RequestParam(name = "providerName", required = false) String providerName,
            @RequestParam(name = "notes", required = false) String notes,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);
        try {
            LocalDate screenedOn = parseOptionalDate(screenedOnRaw, "Screening date");
            health.recordScreening(ds, actor, new AddScreeningRequest(
                    studentId, screeningType, screenedOn, result,
                    kohaTreatmentClass, providerType, providerName, notes));
            redirect.addAttribute("notice", "Screening recorded.");
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            redirect.addAttribute("error", e.getMessage());
        }
        return "redirect:/health/screenings";
    }

    // ---- Student Health Chart (3-Tier Privacy Boundary) ------------------------------------------------

    @GetMapping("/students/{studentId}/health")
    @AuditsStudentAccess(action = "viewed_student_health")
    public String studentChart(
            @PathVariable("studentId") long studentId,
            @RequestParam(name = "q", defaultValue = "") String q,
            @RequestParam(name = "notice", required = false) String notice,
            @RequestParam(name = "error", required = false) String error,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);
        StudentHealthChart chart;
        try {
            chart = health.getStudentChart(ds, actor, tenant.slug(), studentId)
                    .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Student not found"));
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        }
        Student student = students.find(ds, studentId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Student not found"));

        List<DocumentSummary> linkedDocuments = List.of();
        StudentDocumentLinkService docLinks = this.documentLinkService;
        if (docLinks != null && chart.access().canViewTier2A()) {
            try {
                linkedDocuments = docLinks.listByCategories(
                        ds, actor, studentId, List.of("immunization_record", "sports_physical"));
            } catch (SecurityException ignored) {
                linkedDocuments = List.of();
            }
        }

        String qSuffix = StudentFrame.encodeQSuffix(q);
        model.addAttribute("districtName", tenant.displayName());
        model.addAttribute("privacyBlurred", PrivacyBlurFilter.isBlurred(request));
        model.addAttribute("currentPath", requestPath(request));
        model.addAttribute("student", student);
        model.addAttribute("chart", chart);
        model.addAttribute("linkedDocuments", linkedDocuments);
        model.addAttribute("q", q == null ? "" : q.trim());
        model.addAttribute("qSuffix", qSuffix);
        model.addAttribute("neighbors", StudentFrame.resolveNeighbors(studentId, q));
        model.addAttribute("notice", notice);
        model.addAttribute("error", error);
        return "health/student_tab";
    }

    @PostMapping("/students/{studentId}/health/alerts")
    @AuditsStudentAccess(action = "created_health_alert")
    public String addAlert(
            @PathVariable("studentId") long studentId,
            @RequestParam("alertCategory") String alertCategory,
            @RequestParam("severity") String severity,
            @RequestParam("chipLabel") String chipLabel,
            @RequestParam(name = "compactChipLabel", required = false) String compactChipLabel,
            @RequestParam("actionSummary") String actionSummary,
            @RequestParam(name = "rescueMedLocation", required = false) String rescueMedLocation,
            @RequestParam(name = "appliesToHostSchools", defaultValue = "false") boolean appliesToHostSchools,
            @RequestParam(name = "reviewDueOn", required = false) String reviewDueOnRaw,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);
        try {
            health.createAlert(ds, actor, new CreateAlertRequest(
                    studentId, alertCategory, severity, chipLabel, compactChipLabel, actionSummary,
                    rescueMedLocation, appliesToHostSchools, parseOptionalDate(reviewDueOnRaw, "Review date")));
            redirect.addAttribute("notice", "Life-safety alert saved.");
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            redirect.addAttribute("error", e.getMessage());
        }
        return "redirect:/students/" + studentId + "/health";
    }

    @PostMapping("/students/{studentId}/health/alerts/{alertId}/deactivate")
    @AuditsStudentAccess(action = "deactivated_health_alert")
    public String deactivateAlert(
            @PathVariable("studentId") long studentId,
            @PathVariable("alertId") long alertId,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);
        try {
            health.deactivateAlert(ds, actor, studentId, alertId);
            redirect.addAttribute("notice", "Alert deactivated.");
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        }
        return "redirect:/students/" + studentId + "/health";
    }

    @PostMapping("/students/{studentId}/health/doses")
    @AuditsStudentAccess(action = "recorded_immunization_dose")
    public String addDose(
            @PathVariable("studentId") long studentId,
            @RequestParam("cvxCode") String cvxCode,
            @RequestParam("vaccineGroup") String vaccineGroup,
            @RequestParam("administeredOn") String administeredOnRaw,
            @RequestParam(name = "doseNumber", required = false) Integer doseNumber,
            @RequestParam(name = "diseaseHistoryVerified", defaultValue = "false") boolean diseaseHistoryVerified,
            @RequestParam(name = "source", defaultValue = "provider_record") String source,
            @RequestParam(name = "providerName", required = false) String providerName,
            @RequestParam(name = "notes", required = false) String notes,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);
        try {
            health.addDose(ds, actor, new AddDoseRequest(
                    studentId, cvxCode, vaccineGroup, parseRequiredDate(administeredOnRaw, "Date administered"),
                    doseNumber, diseaseHistoryVerified, source, providerName, notes));
            redirect.addAttribute("notice", "Immunization dose recorded and MCIR status refreshed.");
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            redirect.addAttribute("error", e.getMessage());
        }
        return "redirect:/students/" + studentId + "/health";
    }

    @PostMapping("/students/{studentId}/health/waivers")
    @AuditsStudentAccess(action = "recorded_immunization_waiver")
    public String addWaiver(
            @PathVariable("studentId") long studentId,
            @RequestParam("waiverType") String waiverType,
            @RequestParam(name = "exemptedGroups", defaultValue = "ALL") String exemptedGroupsRaw,
            @RequestParam(name = "lhdCertified", defaultValue = "false") boolean lhdCertified,
            @RequestParam(name = "lhdJurisdictionCode", required = false) String lhdJurisdictionCode,
            @RequestParam(name = "lhdCertifiedOn", required = false) String lhdCertifiedOnRaw,
            @RequestParam(name = "lhdCertificateNumber", required = false) String lhdCertificateNumber,
            @RequestParam(name = "physicianName", required = false) String physicianName,
            @RequestParam(name = "physicianLicense", required = false) String physicianLicense,
            @RequestParam(name = "permanent", defaultValue = "false") boolean permanent,
            @RequestParam("effectiveOn") String effectiveOnRaw,
            @RequestParam(name = "expiresOn", required = false) String expiresOnRaw,
            @RequestParam(name = "cohortMilestone", defaultValue = "kindergarten") String cohortMilestone,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);
        try {
            List<String> groups = Arrays.stream(exemptedGroupsRaw.split("[,\\s]+"))
                    .map(String::trim)
                    .filter(s -> !s.isEmpty())
                    .toList();
            health.addWaiver(ds, actor, new AddWaiverRequest(
                    studentId, waiverType, groups, lhdCertified, lhdJurisdictionCode,
                    parseOptionalDate(lhdCertifiedOnRaw, "LHD certification date"),
                    physicianName, permanent,
                    parseRequiredDate(effectiveOnRaw, "Effective date"),
                    parseOptionalDate(expiresOnRaw, "Expiration date"),
                    cohortMilestone, physicianLicense, lhdCertificateNumber));
            redirect.addAttribute("notice", "Immunization waiver recorded and MCIR status refreshed.");
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            redirect.addAttribute("error", e.getMessage());
        }
        return "redirect:/students/" + studentId + "/health";
    }

    @PostMapping("/students/{studentId}/health/screenings")
    @AuditsStudentAccess(action = "recorded_student_health_screening")
    public String addStudentScreening(
            @PathVariable("studentId") long studentId,
            @RequestParam("screeningType") String screeningType,
            @RequestParam(name = "screenedOn", required = false) String screenedOnRaw,
            @RequestParam("result") String result,
            @RequestParam(name = "kohaTreatmentClass", required = false) String kohaTreatmentClass,
            @RequestParam(name = "providerType", required = false) String providerType,
            @RequestParam(name = "providerName", required = false) String providerName,
            @RequestParam(name = "notes", required = false) String notes,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);
        try {
            health.recordScreening(ds, actor, new AddScreeningRequest(
                    studentId, screeningType, parseOptionalDate(screenedOnRaw, "Screening date"),
                    result, kohaTreatmentClass, providerType, providerName, notes));
            redirect.addAttribute("notice", "Screening recorded.");
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            redirect.addAttribute("error", e.getMessage());
        }
        return "redirect:/students/" + studentId + "/health";
    }

    @PostMapping("/students/{studentId}/health/clinical-notes")
    @AuditsStudentAccess(action = "created_health_clinical_note")
    public String addClinicalNote(
            @PathVariable("studentId") long studentId,
            @RequestParam("noteType") String noteType,
            @RequestParam("title") String title,
            @RequestParam("body") String body,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);
        try {
            clinicalNotes.createNote(ds, tenant.slug(), actor, studentId, noteType, title, body);
            redirect.addAttribute("notice", "Encrypted nurse clinical note saved.");
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            redirect.addAttribute("error", e.getMessage());
        }
        return "redirect:/students/" + studentId + "/health";
    }

    // ---- Helpers ---------------------------------------------------------------------------------------

    private List<SchoolOption> visibleSchools(DataSource ds, HealthAccessService.DeskAccess desk) {
        return schools.active(ds).stream()
                .filter(sc -> desk.allowsSchool(sc.id()))
                .toList();
    }

    private static String schoolHeaderName(List<SchoolOption> visible, Long selectedSchoolId, boolean districtWide) {
        if (selectedSchoolId != null && selectedSchoolId > 0) {
            return visible.stream()
                    .filter(s -> s.id() == selectedSchoolId)
                    .map(SchoolOption::name)
                    .findFirst()
                    .orElse("Selected school");
        }
        return districtWide ? "All schools" : (visible.size() == 1 ? visible.getFirst().name() : "Assigned schools");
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

    private static LocalDate parseRequiredDate(String raw, String label) {
        LocalDate d = parseOptionalDate(raw, label);
        if (d == null) {
            throw new IllegalArgumentException(label + " is required.");
        }
        return d;
    }

    private static LocalDate parseOptionalDate(String raw, String label) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return LocalDate.parse(raw.trim());
        } catch (DateTimeParseException e) {
            throw new IllegalArgumentException(label + " must be YYYY-MM-DD.");
        }
    }
}
