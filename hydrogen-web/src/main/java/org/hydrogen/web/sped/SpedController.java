package org.hydrogen.web.sped;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.hydrogen.core.role.ConditionalOnHydrogenRole;
import org.hydrogen.core.role.HydrogenRole;
import org.hydrogen.domain.enrollment.Student;
import org.hydrogen.domain.enrollment.StudentService;
import org.hydrogen.domain.sped.ClinicalNote;
import org.hydrogen.domain.sped.ClinicalNoteService;
import org.hydrogen.domain.sped.SpedAccessDecision;
import org.hydrogen.domain.sped.SpedAccessDeniedException;
import org.hydrogen.domain.sped.SpedAccessService;
import org.hydrogen.domain.sped.SpedAccessTier;
import org.hydrogen.domain.sped.SpedNotFoundException;
import org.hydrogen.domain.sped.SpedValidationException;
import org.hydrogen.domain.sped.StudentSpedWorkspace;
import org.hydrogen.domain.sped.SupportPlan;
import org.hydrogen.domain.sped.SupportPlanPdfService;
import org.hydrogen.domain.sped.SupportPlanService;
import org.hydrogen.domain.sped.SupportPlanSummary;
import org.hydrogen.web.audit.AuditsStudentAccess;
import org.hydrogen.web.ui.PrivacyBlurFilter;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.ModelAndView;

/**
 * Web controller for Special Education (IEP and Section 504) caseloads, tiered student support plans,
 * classroom &amp; host-school accommodations, explicit plan access grants, AES-256-GCM encrypted Tier 3
 * clinical notes, and IEP/504 PDF packet downloads.
 *
 * <p>Every route enforces FERPA access logging ({@link AuditsStudentAccess}), {@code Cache-Control: private, no-store},
 * {@code Vary: Cookie}, and server-rendered Privacy Blur.
 */
@Controller
@ConditionalOnHydrogenRole(HydrogenRole.WEB)
@AuditsStudentAccess(action = "sped")
public class SpedController {

    private final SpedWeb web;
    private final StudentService students;
    private final SpedAccessService accessService;
    private final SupportPlanService planService;
    private final ClinicalNoteService clinicalNoteService;
    private final SupportPlanPdfService pdfService;

    public SpedController(
            SpedWeb web,
            StudentService students,
            SpedAccessService accessService,
            SupportPlanService planService,
            ClinicalNoteService clinicalNoteService,
            SupportPlanPdfService pdfService) {
        this.web = Objects.requireNonNull(web, "web");
        this.students = Objects.requireNonNull(students, "students");
        this.accessService = Objects.requireNonNull(accessService, "accessService");
        this.planService = Objects.requireNonNull(planService, "planService");
        this.clinicalNoteService = Objects.requireNonNull(clinicalNoteService, "clinicalNoteService");
        this.pdfService = Objects.requireNonNull(pdfService, "pdfService");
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

    // ---- Caseload / Plans Index ----------------------------------------------------------------------

    @GetMapping("/sped")
    @AuditsStudentAccess(action = "viewed_sped_caseload")
    public ModelAndView index(
            @RequestParam(name = "status", required = false, defaultValue = "active") String status,
            @RequestParam(name = "planType", required = false, defaultValue = "all") String planType,
            HttpServletRequest request,
            HttpServletResponse response) {
        web.noStore(response);
        long actor = SpedWeb.actor(request);
        List<SupportPlanSummary> plans = planService.listVisiblePlans(web.ds(), actor, status, planType);

        Map<String, Object> model = SpedWeb.model();
        model.put("districtName", web.tenant().displayName());
        model.put("privacyBlurred", PrivacyBlurFilter.isBlurred(request));
        model.put("currentPath", "/sped");
        model.put("plans", plans);
        model.put("statusFilter", status == null ? "active" : status);
        model.put("planTypeFilter", planType == null ? "all" : planType);
        model.put("notice", SpedWeb.takeNotice(request, SpedWeb.NoticePage.INDEX));
        return web.page("sped/index", model);
    }

    // ---- Student SpEd Workspace (Tiered Rendering) ---------------------------------------------------

    @GetMapping("/students/{studentId}/sped")
    @AuditsStudentAccess(action = "viewed_student_sped")
    public ModelAndView studentWorkspace(
            @PathVariable("studentId") long studentId,
            @RequestParam(name = "planId", required = false) Long planId,
            HttpServletRequest request,
            HttpServletResponse response) {
        web.noStore(response);
        long actor = SpedWeb.actor(request);

        // Enforce authorization BEFORE loading student row so out-of-scope students always get 403.
        StudentSpedWorkspace workspace = planService.loadStudentWorkspace(web.ds(), actor, studentId, planId);
        Student student = students.find(web.ds(), studentId)
                .orElseThrow(() -> new SpedNotFoundException("Student " + studentId + " not found"));

        Map<String, Object> model = SpedWeb.model();
        model.put("districtName", web.tenant().displayName());
        model.put("privacyBlurred", PrivacyBlurFilter.isBlurred(request));
        model.put("currentPath", planId == null
                ? "/students/" + studentId + "/sped"
                : "/students/" + studentId + "/sped?planId=" + planId);
        model.put("student", student);
        model.put("workspace", workspace);
        model.put("notice", SpedWeb.takeNotice(request, SpedWeb.NoticePage.STUDENT));
        return web.page("sped/student_sped", model);
    }

    // ---- Plan & Component Writes ---------------------------------------------------------------------

    @PostMapping("/students/{studentId}/sped/plans")
    @AuditsStudentAccess(action = "created_support_plan")
    public ModelAndView createPlan(
            @PathVariable("studentId") long studentId,
            @RequestParam(name = "planType", defaultValue = "iep") String planType,
            @RequestParam(name = "status", defaultValue = "active") String status,
            @RequestParam(name = "effectiveOn", required = false) String effectiveOn,
            @RequestParam(name = "annualReviewDueOn", required = false) String annualReviewDueOn,
            @RequestParam(name = "reevalDueOn", required = false) String reevalDueOn,
            @RequestParam(name = "caseManagerUserId", required = false) String caseManagerUserId,
            @RequestParam(name = "primaryDisabilityCode", required = false) String primaryDisabilityCode,
            @RequestParam(name = "lreCode", required = false) String lreCode,
            @RequestParam(name = "summaryJson", required = false) String summaryJson,
            HttpServletRequest request,
            HttpServletResponse response) {
        web.noStore(response);
        long actor = SpedWeb.actor(request);
        long planId = planService.createPlan(
                web.ds(),
                actor,
                new SupportPlanService.CreateSupportPlanCommand(
                        studentId,
                        null,
                        planType,
                        status,
                        SpedWeb.parseDateOrNull(effectiveOn),
                        SpedWeb.parseDateOrNull(annualReviewDueOn),
                        SpedWeb.parseDateOrNull(reevalDueOn),
                        SpedWeb.parseLongOrNull(caseManagerUserId),
                        SpedWeb.clean(primaryDisabilityCode),
                        SpedWeb.clean(lreCode),
                        SpedWeb.clean(summaryJson)));
        SpedWeb.flashNotice(request, SpedWeb.NoticePage.STUDENT, "Support plan created.");
        return web.redirect("/students/" + studentId + "/sped?planId=" + planId);
    }

    @PostMapping("/students/{studentId}/sped/plans/{planId}/status")
    @AuditsStudentAccess(action = "updated_support_plan_status")
    public ModelAndView updatePlanStatus(
            @PathVariable("studentId") long studentId,
            @PathVariable("planId") long planId,
            @RequestParam(name = "status") String status,
            HttpServletRequest request,
            HttpServletResponse response) {
        web.noStore(response);
        long actor = SpedWeb.actor(request);
        planService.updatePlanStatus(web.ds(), actor, studentId, planId, status);
        SpedWeb.flashNotice(request, SpedWeb.NoticePage.STUDENT, "Plan status updated.");
        return web.redirect("/students/" + studentId + "/sped?planId=" + planId);
    }

    @PostMapping("/students/{studentId}/sped/goals")
    @AuditsStudentAccess(action = "added_plan_goal")
    public ModelAndView addGoal(
            @PathVariable("studentId") long studentId,
            @RequestParam(name = "supportPlanId") long supportPlanId,
            @RequestParam(name = "domain") String domain,
            @RequestParam(name = "goalText") String goalText,
            @RequestParam(name = "baseline", required = false) String baseline,
            @RequestParam(name = "targetCriteria", required = false) String targetCriteria,
            @RequestParam(name = "progressStatus", required = false) String progressStatus,
            @RequestParam(name = "targetDate", required = false) String targetDate,
            HttpServletRequest request,
            HttpServletResponse response) {
        web.noStore(response);
        long actor = SpedWeb.actor(request);
        LocalDate parsedTarget = SpedWeb.parseDateOrNull(targetDate);
        planService.addGoal(
                web.ds(),
                actor,
                studentId,
                new SupportPlanService.AddPlanGoalCommand(
                        supportPlanId,
                        domain,
                        goalText,
                        SpedWeb.clean(baseline),
                        SpedWeb.clean(targetCriteria),
                        SpedWeb.clean(progressStatus),
                        parsedTarget));
        SpedWeb.flashNotice(request, SpedWeb.NoticePage.STUDENT, "Annual goal added.");
        return web.redirect("/students/" + studentId + "/sped?planId=" + supportPlanId);
    }

    @PostMapping("/students/{studentId}/sped/accommodations")
    @AuditsStudentAccess(action = "added_plan_accommodation")
    public ModelAndView addAccommodation(
            @PathVariable("studentId") long studentId,
            @RequestParam(name = "supportPlanId") long supportPlanId,
            @RequestParam(name = "category") String category,
            @RequestParam(name = "description") String description,
            @RequestParam(name = "appliesToHostSchools", required = false) String appliesToHostSchools,
            @RequestParam(name = "sortOrder", required = false) String sortOrder,
            HttpServletRequest request,
            HttpServletResponse response) {
        web.noStore(response);
        long actor = SpedWeb.actor(request);
        planService.addAccommodation(
                web.ds(),
                actor,
                studentId,
                new SupportPlanService.AddPlanAccommodationCommand(
                        supportPlanId,
                        category,
                        description,
                        SpedWeb.ticked(appliesToHostSchools),
                        SpedWeb.parseIntOrDefault(sortOrder, 0)));
        SpedWeb.flashNotice(request, SpedWeb.NoticePage.STUDENT, "Accommodation saved.");
        return web.redirect("/students/" + studentId + "/sped?planId=" + supportPlanId);
    }

    @PostMapping("/students/{studentId}/sped/accommodations/{accommodationId}/host-visibility")
    @AuditsStudentAccess(action = "updated_accommodation_host_visibility")
    public ModelAndView toggleAccommodationHostVisibility(
            @PathVariable("studentId") long studentId,
            @PathVariable("accommodationId") long accommodationId,
            @RequestParam(name = "supportPlanId") long supportPlanId,
            @RequestParam(name = "appliesToHostSchools") String appliesToHostSchools,
            HttpServletRequest request,
            HttpServletResponse response) {
        web.noStore(response);
        long actor = SpedWeb.actor(request);
        planService.setAccommodationHostVisibility(
                web.ds(), actor, studentId, supportPlanId, accommodationId, SpedWeb.ticked(appliesToHostSchools));
        SpedWeb.flashNotice(request, SpedWeb.NoticePage.STUDENT, "Host-school accommodation visibility updated.");
        return web.redirect("/students/" + studentId + "/sped?planId=" + supportPlanId);
    }

    @PostMapping("/students/{studentId}/sped/service-logs")
    @AuditsStudentAccess(action = "added_plan_service_log")
    public ModelAndView addServiceLog(
            @PathVariable("studentId") long studentId,
            @RequestParam(name = "supportPlanId") long supportPlanId,
            @RequestParam(name = "serviceType") String serviceType,
            @RequestParam(name = "providerRole", required = false) String providerRole,
            @RequestParam(name = "minutesPerPeriod") String minutesPerPeriod,
            @RequestParam(name = "frequencyUnit") String frequencyUnit,
            @RequestParam(name = "setting", required = false) String setting,
            HttpServletRequest request,
            HttpServletResponse response) {
        web.noStore(response);
        long actor = SpedWeb.actor(request);
        BigDecimal minutes = SpedWeb.parseBigDecimalOrNull(minutesPerPeriod);
        if (minutes == null) {
            throw new SpedValidationException("Minutes per period must be a valid decimal number");
        }
        planService.addServiceLog(
                web.ds(),
                actor,
                studentId,
                new SupportPlanService.AddPlanServiceLogCommand(
                        supportPlanId,
                        serviceType,
                        SpedWeb.clean(providerRole),
                        minutes,
                        frequencyUnit,
                        SpedWeb.clean(setting)));
        SpedWeb.flashNotice(request, SpedWeb.NoticePage.STUDENT, "Service minutes added.");
        return web.redirect("/students/" + studentId + "/sped?planId=" + supportPlanId);
    }

    @PostMapping("/students/{studentId}/sped/grants")
    @AuditsStudentAccess(action = "granted_plan_access")
    public ModelAndView grantAccess(
            @PathVariable("studentId") long studentId,
            @RequestParam(name = "supportPlanId") long supportPlanId,
            @RequestParam(name = "userId") long targetUserId,
            @RequestParam(name = "grantLevel") String grantLevel,
            HttpServletRequest request,
            HttpServletResponse response) {
        web.noStore(response);
        long actor = SpedWeb.actor(request);
        planService.grantAccess(web.ds(), actor, studentId, supportPlanId, targetUserId, grantLevel);
        SpedWeb.flashNotice(request, SpedWeb.NoticePage.STUDENT, "Explicit plan access granted.");
        return web.redirect("/students/" + studentId + "/sped?planId=" + supportPlanId);
    }

    @PostMapping("/students/{studentId}/sped/grants/{grantId}/revoke")
    @AuditsStudentAccess(action = "revoked_plan_access")
    public ModelAndView revokeAccess(
            @PathVariable("studentId") long studentId,
            @PathVariable("grantId") long grantId,
            @RequestParam(name = "supportPlanId") long supportPlanId,
            HttpServletRequest request,
            HttpServletResponse response) {
        web.noStore(response);
        long actor = SpedWeb.actor(request);
        planService.revokeAccessGrant(web.ds(), actor, studentId, supportPlanId, grantId);
        SpedWeb.flashNotice(request, SpedWeb.NoticePage.STUDENT, "Explicit plan access revoked.");
        return web.redirect("/students/" + studentId + "/sped?planId=" + supportPlanId);
    }

    // ---- Tier 3 Encrypted Clinical Notes -------------------------------------------------------------

    @GetMapping("/students/{studentId}/sped/plans/{planId}/clinical-notes")
    @AuditsStudentAccess(action = "viewed_clinical_notes")
    public ModelAndView clinicalNotes(
            @PathVariable("studentId") long studentId,
            @PathVariable("planId") long planId,
            HttpServletRequest request,
            HttpServletResponse response) {
        web.noStore(response);
        long actor = SpedWeb.actor(request);
        String slug = web.tenant().slug();

        // Strictly enforces Tier 3 (CLINICAL_NOTES) before loading plan or decrypting notes.
        SpedAccessDecision decision =
                accessService.requirePlanTier(web.ds(), actor, studentId, planId, SpedAccessTier.CLINICAL_NOTES);
        SupportPlan plan = planService.getPlan(web.ds(), actor, studentId, planId);
        Student student = students.find(web.ds(), studentId)
                .orElseThrow(() -> new SpedNotFoundException("Student " + studentId + " not found"));
        List<ClinicalNote> notes = clinicalNoteService.listDecryptedNotes(web.ds(), slug, actor, studentId, planId);

        Map<String, Object> model = SpedWeb.model();
        model.put("districtName", web.tenant().displayName());
        model.put("privacyBlurred", PrivacyBlurFilter.isBlurred(request));
        model.put("currentPath", "/students/" + studentId + "/sped/plans/" + planId + "/clinical-notes");
        model.put("student", student);
        model.put("plan", plan);
        model.put("notes", notes);
        model.put("canCreateNotes", decision.canCreateClinicalNotes());
        model.put("notice", SpedWeb.takeNotice(request, SpedWeb.NoticePage.CLINICAL));
        return web.page("sped/clinical_notes", model);
    }

    @PostMapping("/students/{studentId}/sped/plans/{planId}/clinical-notes")
    @AuditsStudentAccess(action = "created_clinical_note")
    public ModelAndView createClinicalNote(
            @PathVariable("studentId") long studentId,
            @PathVariable("planId") long planId,
            @RequestParam(name = "noteType") String noteType,
            @RequestParam(name = "title") String title,
            @RequestParam(name = "bodyPlaintext") String bodyPlaintext,
            HttpServletRequest request,
            HttpServletResponse response) {
        web.noStore(response);
        long actor = SpedWeb.actor(request);
        clinicalNoteService.createNote(
                web.ds(), web.tenant().slug(), actor, studentId, planId, noteType, title, bodyPlaintext);
        SpedWeb.flashNotice(request, SpedWeb.NoticePage.CLINICAL, "Encrypted clinical note saved.");
        return web.redirect("/students/" + studentId + "/sped/plans/" + planId + "/clinical-notes");
    }

    // ---- IEP / 504 PDF Packet Download ---------------------------------------------------------------

    /**
     * Standard educational IEP/504 packet. NEVER loads or decrypts Tier 3 clinical notes: the former
     * {@code includeClinicalNotes} switch is gone so this FERPA access-log action unambiguously means "no clinical
     * decryption happened". Clinical addenda have their own route and audit action below.
     */
    @GetMapping(path = "/students/{studentId}/sped/plans/{planId}/pdf", produces = MediaType.APPLICATION_PDF_VALUE)
    @AuditsStudentAccess(action = "downloaded_plan_pdf")
    public ResponseEntity<byte[]> downloadPdf(
            @PathVariable("studentId") long studentId,
            @PathVariable("planId") long planId,
            HttpServletRequest request) {
        long actor = SpedWeb.actor(request);
        byte[] pdfBytes = pdfService.renderPlanPdf(
                web.ds(),
                web.tenant().slug(),
                web.tenant().displayName(),
                actor,
                studentId,
                planId,
                false);
        return pdfResponse("support-plan-" + planId + ".pdf", pdfBytes);
    }

    /**
     * IEP/504 packet WITH the restricted clinical notes addendum (Tier 3 decrypted). Logged as its own
     * {@code downloaded_clinical_notes_pdf} action so the FERPA access log can tell a Tier 3 decryption apart from a
     * standard packet download.
     */
    @GetMapping(
            path = "/students/{studentId}/sped/plans/{planId}/clinical-notes/pdf",
            produces = MediaType.APPLICATION_PDF_VALUE)
    @AuditsStudentAccess(action = "downloaded_clinical_notes_pdf")
    public ResponseEntity<byte[]> downloadClinicalNotesPdf(
            @PathVariable("studentId") long studentId,
            @PathVariable("planId") long planId,
            HttpServletRequest request) {
        long actor = SpedWeb.actor(request);
        byte[] pdfBytes = pdfService.renderPlanPdf(
                web.ds(),
                web.tenant().slug(),
                web.tenant().displayName(),
                actor,
                studentId,
                planId,
                true);
        return pdfResponse("support-plan-" + planId + "-clinical.pdf", pdfBytes);
    }

    private static ResponseEntity<byte[]> pdfResponse(String filename, byte[] pdfBytes) {
        ContentDisposition disposition = ContentDisposition.inline().filename(filename).build();
        return ResponseEntity.ok()
                .contentType(MediaType.APPLICATION_PDF)
                .header(HttpHeaders.CACHE_CONTROL, "private, no-store")
                .header(HttpHeaders.VARY, "Cookie")
                .header("X-Content-Type-Options", "nosniff")
                .header(HttpHeaders.CONTENT_DISPOSITION, disposition.toString())
                .body(pdfBytes);
    }
}
