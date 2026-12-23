package org.hydrogen.web.sped;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import javax.sql.DataSource;
import org.hydrogen.core.role.ConditionalOnHydrogenRole;
import org.hydrogen.core.role.HydrogenRole;
import org.hydrogen.documents.DistrictHeader;
import org.hydrogen.documents.PdfDocumentRenderer;
import org.hydrogen.documents.PwnDocument;
import org.hydrogen.documents.StudentHeader;
import org.hydrogen.domain.enrollment.Student;
import org.hydrogen.domain.enrollment.StudentService;
import org.hydrogen.domain.sped.SpecialProgramsModels.AddEvaluationAssessmentCommand;
import org.hydrogen.domain.sped.SpecialProgramsModels.ComplianceDashboardSummary;
import org.hydrogen.domain.sped.SpecialProgramsModels.ComplianceDeadlineItem;
import org.hydrogen.domain.sped.SpecialProgramsModels.CreateEvaluationCommand;
import org.hydrogen.domain.sped.SpecialProgramsModels.CreateSpedReferralCommand;
import org.hydrogen.domain.sped.SpecialProgramsModels.DecryptedEvaluationAssessment;
import org.hydrogen.domain.sped.SpecialProgramsModels.DraftPwnCommand;
import org.hydrogen.domain.sped.SpecialProgramsModels.EvaluationAssessment;
import org.hydrogen.domain.sped.SpecialProgramsModels.FinalizeEligibilityCommand;
import org.hydrogen.domain.sped.SpecialProgramsModels.LogProceduralSafeguardsCommand;
import org.hydrogen.domain.sped.SpecialProgramsModels.PriorWrittenNotice;
import org.hydrogen.domain.sped.SpecialProgramsModels.PwnPrintView;
import org.hydrogen.domain.sped.SpecialProgramsModels.RecordEvaluationConsentCommand;
import org.hydrogen.domain.sped.SpecialProgramsModels.RecordMeetingAttendanceCommand;
import org.hydrogen.domain.sped.SpecialProgramsModels.RecordWetInkConsentCommand;
import org.hydrogen.domain.sped.SpecialProgramsModels.ScheduleMeetingCommand;
import org.hydrogen.domain.sped.SpecialProgramsModels.SpedDistrictSettings;
import org.hydrogen.domain.sped.SpecialProgramsModels.SpedEvaluation;
import org.hydrogen.domain.sped.SpecialProgramsModels.SpedReferral;
import org.hydrogen.domain.sped.SpedAccessDeniedException;
import org.hydrogen.domain.sped.SpedAccessService;
import org.hydrogen.domain.sped.SpedComplianceDocumentService;
import org.hydrogen.domain.sped.SpedDistrictSettingsService;
import org.hydrogen.domain.sped.SpedNotFoundException;
import org.hydrogen.domain.sped.SpedReferralEvaluationService;
import org.hydrogen.domain.sped.SpedValidationException;
import org.hydrogen.web.audit.AuditsStudentAccess;
import org.hydrogen.web.ui.PrivacyBlurFilter;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.HttpHeaders;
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
 * Web controller for Phase 1 Special Programs compliance deadlines, Child Find referrals &amp; Counseling MTSS
 * handoff, REED/MET evaluations (including Tier-3A AES-256-GCM sealed psychological assessments), meetings,
 * immutable 7-element Prior Written Notices (PDF for {@code en}/{@code es} and UTF-8 RTL print view for
 * {@code ar}/{@code bn}), Procedural Safeguards logs, and staff-logged wet-ink consent signatures.
 */
@Controller
@ConditionalOnHydrogenRole(HydrogenRole.WEB)
@AuditsStudentAccess(action = "sped_compliance")
public class SpedComplianceController {

    private final SpedWeb web;
    private final StudentService students;
    private final SpedAccessService accessService;
    private final SpedReferralEvaluationService referralEvaluationService;
    private final SpedComplianceDocumentService complianceDocumentService;
    private final SpedDistrictSettingsService settingsService;
    private final PdfDocumentRenderer pdfRenderer;

    public SpedComplianceController(
            SpedWeb web,
            StudentService students,
            SpedAccessService accessService,
            SpedReferralEvaluationService referralEvaluationService,
            SpedComplianceDocumentService complianceDocumentService,
            SpedDistrictSettingsService settingsService,
            ObjectProvider<PdfDocumentRenderer> pdfRendererProvider) {
        this.web = Objects.requireNonNull(web, "web");
        this.students = Objects.requireNonNull(students, "students");
        this.accessService = Objects.requireNonNull(accessService, "accessService");
        this.referralEvaluationService = Objects.requireNonNull(referralEvaluationService, "referralEvaluationService");
        this.complianceDocumentService = Objects.requireNonNull(complianceDocumentService, "complianceDocumentService");
        this.settingsService = Objects.requireNonNull(settingsService, "settingsService");
        this.pdfRenderer = pdfRendererProvider != null
                ? pdfRendererProvider.getIfAvailable(PdfDocumentRenderer::new)
                : new PdfDocumentRenderer();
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

    // ---- Compliance Deadlines Dashboard --------------------------------------------------------------

    @GetMapping({"/sped/deadlines", "/sped/compliance"})
    @AuditsStudentAccess(action = "viewed_sped_deadlines")
    public ModelAndView deadlines(
            @RequestParam(name = "urgency", required = false, defaultValue = "all") String urgency,
            @RequestParam(name = "type", required = false, defaultValue = "all") String type,
            @RequestParam(name = "schoolId", required = false) Long schoolId,
            HttpServletRequest request,
            HttpServletResponse response) {
        web.noStore(response);
        long actor = SpedWeb.actor(request);
        ComplianceDashboardSummary dashboard =
                referralEvaluationService.loadComplianceDashboard(web.ds(), actor, schoolId, null);

        String cleanUrgency = urgency == null || urgency.isBlank() ? "all" : urgency.trim().toLowerCase(Locale.ROOT);
        String cleanType = type == null || type.isBlank() ? "all" : type.trim().toLowerCase(Locale.ROOT);
        List<ComplianceDeadlineItem> filteredItems = dashboard.items().stream()
                .filter(i -> "all".equals(cleanUrgency) || cleanUrgency.equalsIgnoreCase(i.urgencyBand()))
                .filter(i -> "all".equals(cleanType) || cleanType.equalsIgnoreCase(i.deadlineType()))
                .toList();

        Map<String, Object> model = SpedWeb.model();
        model.put("districtName", web.tenant().displayName());
        model.put("privacyBlurred", PrivacyBlurFilter.isBlurred(request));
        model.put("currentPath", request.getRequestURI());
        model.put("dashboard", dashboard);
        model.put("items", filteredItems);
        model.put("urgencyFilter", cleanUrgency);
        model.put("typeFilter", cleanType);
        SpedWeb.putPivotFlags(model, web.pivotFlags(accessService, actor));
        model.put("notice", SpedWeb.takeNotice(request, SpedWeb.NoticePage.DEADLINES));
        return web.page("sped/deadlines", model);
    }

    // ---- Child Find Referrals & Counseling MTSS Ingest -----------------------------------------------

    @GetMapping("/sped/referrals")
    @AuditsStudentAccess(action = "viewed_sped_referrals")
    public ModelAndView referrals(
            @RequestParam(name = "status", required = false, defaultValue = "all") String status,
            @RequestParam(name = "schoolId", required = false) Long schoolId,
            HttpServletRequest request,
            HttpServletResponse response) {
        web.noStore(response);
        long actor = SpedWeb.actor(request);
        DataSource ds = web.ds();

        List<SpedReferral> referrals = referralEvaluationService.listReferrals(ds, actor, status, schoolId);
        List<SpedEvaluation> evaluations = List.of();
        boolean canManageEvaluations = accessService.canManageEvaluations(ds, actor);
        if (canManageEvaluations) {
            try {
                evaluations = referralEvaluationService.listEvaluations(ds, actor, "all", schoolId);
            } catch (SpedAccessDeniedException ignored) {
                evaluations = List.of();
            }
        }

        int awaitingConsentCount = (int) referrals.stream()
                .filter(r -> "received".equalsIgnoreCase(r.status())
                        || "reed_in_progress".equalsIgnoreCase(r.status())
                        || "consent_requested".equalsIgnoreCase(r.status()))
                .count();
        int activeMetCount = (int) evaluations.stream()
                .filter(e -> "assessing".equalsIgnoreCase(e.status()) || "met_complete".equalsIgnoreCase(e.status()))
                .count();
        LocalDate today = LocalDate.now();
        int overdueEvalCount = (int) evaluations.stream()
                .filter(e -> !"eligibility_finalized".equalsIgnoreCase(e.status())
                        && !"closed".equalsIgnoreCase(e.status())
                        && e.effectiveDueOn() != null
                        && e.effectiveDueOn().isBefore(today))
                .count();

        SpedWeb.PermissionSchoolScope studentScope = SpedWeb.resolvePermissionSchoolScope(
                ds,
                actor,
                List.of(SpedAccessService.PERM_REFERRALS_MANAGE, SpedAccessService.PERM_EVALUATIONS_MANAGE));
        List<SpedWeb.StudentOption> studentOptions = SpedWeb.listActiveStudents(ds, studentScope);

        Map<String, Object> model = SpedWeb.model();
        model.put("districtName", web.tenant().displayName());
        model.put("privacyBlurred", PrivacyBlurFilter.isBlurred(request));
        model.put("currentPath", "/sped/referrals");
        model.put("referrals", referrals);
        model.put("evaluations", evaluations);
        model.put("studentOptions", studentOptions);
        model.put("statusFilter", status == null || status.isBlank() ? "all" : status.trim());
        model.put("canManageEvaluations", canManageEvaluations);
        model.put("awaitingConsentCount", awaitingConsentCount);
        model.put("activeMetCount", activeMetCount);
        model.put("overdueEvalCount", overdueEvalCount);
        SpedWeb.putPivotFlags(model, web.pivotFlags(accessService, actor));
        model.put("notice", SpedWeb.takeNotice(request, SpedWeb.NoticePage.REFERRALS));
        return web.page("sped/referrals", model);
    }

    @PostMapping("/sped/referrals")
    @AuditsStudentAccess(action = "created_sped_referral")
    public ModelAndView createReferral(
            @RequestParam(name = "studentId") long studentId,
            @RequestParam(name = "schoolId", required = false) String schoolId,
            @RequestParam(name = "schoolYearId", required = false) String schoolYearId,
            @RequestParam(name = "referralTrack", defaultValue = "idea_initial") String referralTrack,
            @RequestParam(name = "referralSource", defaultValue = "teacher_staff") String referralSource,
            @RequestParam(name = "receivedOn", required = false) String receivedOn,
            @RequestParam(name = "reasonSummary") String reasonSummary,
            @RequestParam(name = "mtssEvidenceJson", required = false) String mtssEvidenceJson,
            @RequestParam(name = "assignedUserId", required = false) String assignedUserId,
            HttpServletRequest request,
            HttpServletResponse response) {
        web.noStore(response);
        long actor = SpedWeb.actor(request);
        referralEvaluationService.createReferral(
                web.ds(),
                actor,
                new CreateSpedReferralCommand(
                        studentId,
                        SpedWeb.parseLongOrNull(schoolId),
                        SpedWeb.parseLongOrNull(schoolYearId),
                        referralTrack,
                        referralSource,
                        SpedWeb.parseDateOrNull(receivedOn),
                        reasonSummary,
                        SpedWeb.clean(mtssEvidenceJson),
                        SpedWeb.parseLongOrNull(assignedUserId)));
        SpedWeb.flashNotice(request, SpedWeb.NoticePage.REFERRALS, "Child Find referral recorded.");
        return web.redirect("/sped/referrals");
    }

    @PostMapping("/sped/referrals/ingest-counseling/{counselingReferralId}")
    @AuditsStudentAccess(action = "ingested_counseling_referral")
    public ModelAndView ingestCounselingReferral(
            @PathVariable("counselingReferralId") long counselingReferralId,
            @RequestParam(name = "assignedUserId", required = false) String assignedUserId,
            @RequestParam(name = "receivedOn", required = false) String receivedOn,
            HttpServletRequest request,
            HttpServletResponse response) {
        web.noStore(response);
        long actor = SpedWeb.actor(request);
        referralEvaluationService.ingestCounselingReferral(
                web.ds(),
                actor,
                counselingReferralId,
                SpedWeb.parseLongOrNull(assignedUserId),
                SpedWeb.parseDateOrNull(receivedOn));
        SpedWeb.flashNotice(
                request, SpedWeb.NoticePage.REFERRALS, "Counseling MTSS referral ingested into Special Education.");
        return web.redirect("/sped/referrals");
    }

    // ---- REED, MARSE 30-Day Evaluation Workspace, MET Assessments & Eligibility ----------------------

    @PostMapping("/students/{studentId}/sped/evaluations")
    @AuditsStudentAccess(action = "created_sped_evaluation")
    public ModelAndView createEvaluation(
            @PathVariable("studentId") long studentId,
            @RequestParam(name = "schoolId", required = false) String schoolId,
            @RequestParam(name = "schoolYearId", required = false) String schoolYearId,
            @RequestParam(name = "referralId", required = false) String referralId,
            @RequestParam(name = "priorSupportPlanId", required = false) String priorSupportPlanId,
            @RequestParam(name = "evaluationType", defaultValue = "initial_iep") String evaluationType,
            @RequestParam(name = "additionalDataNeeded", required = false) String additionalDataNeeded,
            @RequestParam(name = "additionalDataNeededPresent", required = false) String additionalDataNeededPresent,
            @RequestParam(name = "reedSummaryJson", required = false) String reedSummaryJson,
            @RequestParam(name = "reedCompletedOn", required = false) String reedCompletedOn,
            @RequestParam(name = "clockBasis", required = false) String clockBasis,
            @RequestParam(name = "leadEvaluatorUserId", required = false) String leadEvaluatorUserId,
            HttpServletRequest request,
            HttpServletResponse response) {
        web.noStore(response);
        long actor = SpedWeb.actor(request);
        boolean needsAdditionalData = additionalDataNeeded != null
                ? SpedWeb.ticked(additionalDataNeeded)
                : (additionalDataNeededPresent == null);
        SpedEvaluation created = referralEvaluationService.createEvaluation(
                web.ds(),
                actor,
                new CreateEvaluationCommand(
                        studentId,
                        SpedWeb.parseLongOrNull(schoolId),
                        SpedWeb.parseLongOrNull(schoolYearId),
                        SpedWeb.parseLongOrNull(referralId),
                        SpedWeb.parseLongOrNull(priorSupportPlanId),
                        evaluationType,
                        needsAdditionalData,
                        SpedWeb.clean(reedSummaryJson),
                        SpedWeb.parseDateOrNull(reedCompletedOn),
                        SpedWeb.clean(clockBasis),
                        SpedWeb.parseLongOrNull(leadEvaluatorUserId)));
        SpedWeb.flashNotice(request, SpedWeb.NoticePage.EVALUATION, "Evaluation workspace created.");
        return web.redirect("/students/" + studentId + "/sped/evaluations/" + created.id());
    }

    @GetMapping("/students/{studentId}/sped/evaluations/{evalId}")
    @AuditsStudentAccess(action = "viewed_sped_evaluation")
    public ModelAndView evaluationWorkspace(
            @PathVariable("studentId") long studentId,
            @PathVariable("evalId") long evalId,
            HttpServletRequest request,
            HttpServletResponse response) {
        web.noStore(response);
        long actor = SpedWeb.actor(request);
        return renderEvaluationView(studentId, evalId, actor, request, null);
    }

    @PostMapping("/students/{studentId}/sped/evaluations/{evalId}/consent")
    @AuditsStudentAccess(action = "recorded_eval_consent")
    public ModelAndView recordEvaluationConsent(
            @PathVariable("studentId") long studentId,
            @PathVariable("evalId") long evalId,
            @RequestParam(name = "parentConsentReceivedOn") String parentConsentReceivedOn,
            @RequestParam(name = "clockBasis", required = false) String clockBasis,
            @RequestParam(name = "consentRequestedOn", required = false) String consentRequestedOn,
            @RequestParam(name = "mutuallyExtendedDueOn", required = false) String mutuallyExtendedDueOn,
            @RequestParam(name = "extensionReason", required = false) String extensionReason,
            HttpServletRequest request,
            HttpServletResponse response) {
        web.noStore(response);
        long actor = SpedWeb.actor(request);
        SpedEvaluation eval = referralEvaluationService.getEvaluation(web.ds(), actor, evalId);
        if (eval.studentId() != studentId) {
            throw new SpedNotFoundException("Evaluation " + evalId + " not found for student " + studentId);
        }
        referralEvaluationService.recordEvaluationConsent(
                web.ds(),
                actor,
                evalId,
                new RecordEvaluationConsentCommand(
                        SpedWeb.parseDateOrNull(parentConsentReceivedOn),
                        SpedWeb.clean(clockBasis),
                        SpedWeb.parseDateOrNull(consentRequestedOn),
                        SpedWeb.parseDateOrNull(mutuallyExtendedDueOn),
                        SpedWeb.clean(extensionReason)));
        SpedWeb.flashNotice(
                request, SpedWeb.NoticePage.EVALUATION, "Evaluation consent recorded and statutory clock started.");
        return web.redirect("/students/" + studentId + "/sped/evaluations/" + evalId);
    }

    @PostMapping("/students/{studentId}/sped/evaluations/{evalId}/assessments")
    @AuditsStudentAccess(action = "added_eval_assessment")
    public ModelAndView addEvaluationAssessment(
            @PathVariable("studentId") long studentId,
            @PathVariable("evalId") long evalId,
            @RequestParam(name = "domain") String domain,
            @RequestParam(name = "instrumentName") String instrumentName,
            @RequestParam(name = "evaluatorUserId", required = false) String evaluatorUserId,
            @RequestParam(name = "evaluatorName", required = false) String evaluatorName,
            @RequestParam(name = "administeredOn", required = false) String administeredOn,
            @RequestParam(name = "status", required = false) String status,
            @RequestParam(name = "tier3Sealed", required = false) String tier3Sealed,
            @RequestParam(name = "educationalSummary", required = false) String educationalSummary,
            @RequestParam(name = "sealedReportPlaintext", required = false) String sealedReportPlaintext,
            HttpServletRequest request,
            HttpServletResponse response) {
        web.noStore(response);
        long actor = SpedWeb.actor(request);
        SpedEvaluation eval = referralEvaluationService.getEvaluation(web.ds(), actor, evalId);
        if (eval.studentId() != studentId) {
            throw new SpedNotFoundException("Evaluation " + evalId + " not found for student " + studentId);
        }
        referralEvaluationService.addEvaluationAssessment(
                web.ds(),
                web.tenant().slug(),
                actor,
                evalId,
                new AddEvaluationAssessmentCommand(
                        domain,
                        instrumentName,
                        SpedWeb.parseLongOrNull(evaluatorUserId),
                        SpedWeb.clean(evaluatorName),
                        SpedWeb.parseDateOrNull(administeredOn),
                        SpedWeb.clean(status),
                        SpedWeb.ticked(tier3Sealed),
                        SpedWeb.clean(educationalSummary),
                        SpedWeb.clean(sealedReportPlaintext)));
        SpedWeb.flashNotice(request, SpedWeb.NoticePage.EVALUATION, "MET assessment saved.");
        return web.redirect("/students/" + studentId + "/sped/evaluations/" + evalId);
    }

    /**
     * Strictly Tier-3A-only route for decrypting a sealed psychological/clinical MET assessment report.
     * Non-Tier-3A users receive {@code 403 Forbidden} before any ciphertext is read or decrypted.
     */
    @GetMapping("/students/{studentId}/sped/evaluations/{evalId}/assessments/{assessmentId}/sealed")
    @AuditsStudentAccess(action = "decrypted_eval_assessment")
    public ModelAndView viewSealedAssessment(
            @PathVariable("studentId") long studentId,
            @PathVariable("evalId") long evalId,
            @PathVariable("assessmentId") long assessmentId,
            HttpServletRequest request,
            HttpServletResponse response) {
        web.noStore(response);
        long actor = SpedWeb.actor(request);
        DecryptedEvaluationAssessment decrypted = referralEvaluationService.decryptEvaluationAssessment(
                web.ds(), web.tenant().slug(), actor, evalId, assessmentId);
        if (decrypted.metadata().studentId() != studentId) {
            throw new SpedNotFoundException("Assessment " + assessmentId + " not found for student " + studentId);
        }
        return renderEvaluationView(studentId, evalId, actor, request, decrypted);
    }

    @PostMapping("/students/{studentId}/sped/evaluations/{evalId}/eligibility")
    @AuditsStudentAccess(action = "finalized_sped_eligibility")
    public ModelAndView finalizeEligibility(
            @PathVariable("studentId") long studentId,
            @PathVariable("evalId") long evalId,
            @RequestParam(name = "metCompletedOn", required = false) String metCompletedOn,
            @RequestParam(name = "eligibilityOutcome") String eligibilityOutcome,
            @RequestParam(name = "determinedPrimaryDisability", required = false) String determinedPrimaryDisability,
            @RequestParam(name = "determinedSecondaryDisabilities", required = false)
                    String determinedSecondaryDisabilities,
            @RequestParam(name = "section504ImpairmentSummary", required = false) String section504ImpairmentSummary,
            @RequestParam(name = "nextTriennialDueOn", required = false) String nextTriennialDueOn,
            HttpServletRequest request,
            HttpServletResponse response) {
        web.noStore(response);
        long actor = SpedWeb.actor(request);
        SpedEvaluation eval = referralEvaluationService.getEvaluation(web.ds(), actor, evalId);
        if (eval.studentId() != studentId) {
            throw new SpedNotFoundException("Evaluation " + evalId + " not found for student " + studentId);
        }
        referralEvaluationService.finalizeEligibility(
                web.ds(),
                actor,
                evalId,
                new FinalizeEligibilityCommand(
                        SpedWeb.parseDateOrNull(metCompletedOn),
                        eligibilityOutcome,
                        SpedWeb.clean(determinedPrimaryDisability),
                        SpedWeb.parseCsvList(determinedSecondaryDisabilities),
                        SpedWeb.clean(section504ImpairmentSummary),
                        SpedWeb.parseDateOrNull(nextTriennialDueOn)));
        SpedWeb.flashNotice(request, SpedWeb.NoticePage.EVALUATION, "Eligibility determination finalized.");
        return web.redirect("/students/" + studentId + "/sped/evaluations/" + evalId);
    }

    // ---- Compliance Meetings & Attendance ------------------------------------------------------------

    @PostMapping("/students/{studentId}/sped/meetings")
    @AuditsStudentAccess(action = "scheduled_sped_meeting")
    public ModelAndView scheduleMeeting(
            @PathVariable("studentId") long studentId,
            @RequestParam(name = "schoolId", required = false) String schoolId,
            @RequestParam(name = "supportPlanId", required = false) String supportPlanId,
            @RequestParam(name = "evaluationId", required = false) String evaluationId,
            @RequestParam(name = "mdrReviewId", required = false) String mdrReviewId,
            @RequestParam(name = "meetingType") String meetingType,
            @RequestParam(name = "scheduledStartUtc") String scheduledStartUtc,
            @RequestParam(name = "scheduledEndUtc", required = false) String scheduledEndUtc,
            @RequestParam(name = "locationOrMode") String locationOrMode,
            @RequestParam(name = "interpreterLanguageCode", required = false) String interpreterLanguageCode,
            @RequestParam(name = "facilitatorUserId", required = false) String facilitatorUserId,
            @RequestParam(name = "minutesSummary", required = false) String minutesSummary,
            @RequestParam(name = "returnTo", required = false) String returnTo,
            @RequestParam(name = "section", required = false) String section,
            @RequestParam(name = "mode", required = false) String mode,
            HttpServletRequest request,
            HttpServletResponse response) {
        web.noStore(response);
        long actor = SpedWeb.actor(request);
        Instant start = SpedWeb.parseInstantOrNull(scheduledStartUtc);
        if (start == null) {
            throw new SpedValidationException("scheduledStartUtc must be a valid timestamp");
        }
        Long planId = SpedWeb.parseLongOrNull(supportPlanId);
        complianceDocumentService.scheduleMeeting(
                web.ds(),
                actor,
                new ScheduleMeetingCommand(
                        studentId,
                        SpedWeb.parseLongOrNull(schoolId),
                        planId,
                        SpedWeb.parseLongOrNull(evaluationId),
                        SpedWeb.parseLongOrNull(mdrReviewId),
                        meetingType,
                        start,
                        SpedWeb.parseInstantOrNull(scheduledEndUtc),
                        locationOrMode,
                        SpedWeb.clean(interpreterLanguageCode),
                        SpedWeb.parseLongOrNull(facilitatorUserId),
                        SpedWeb.clean(minutesSummary)));
        SpedWeb.flashNotice(request, SpedWeb.NoticePage.STUDENT, "Compliance meeting scheduled.");
        return web.redirect(SpedWeb.planRedirectTarget(studentId, planId, returnTo, section, mode));
    }

    @PostMapping("/students/{studentId}/sped/meetings/{meetingId}/attendance")
    @AuditsStudentAccess(action = "recorded_meeting_attendance")
    public ModelAndView recordMeetingAttendance(
            @PathVariable("studentId") long studentId,
            @PathVariable("meetingId") long meetingId,
            @RequestParam(name = "supportPlanId") long supportPlanId,
            @RequestParam(name = "userId", required = false) String userId,
            @RequestParam(name = "externalName", required = false) String externalName,
            @RequestParam(name = "roleLabel") String roleLabel,
            @RequestParam(name = "ideaRequiredRole", required = false) String ideaRequiredRole,
            @RequestParam(name = "attendanceStatus", required = false) String attendanceStatus,
            @RequestParam(name = "attendedOn", required = false) String attendedOn,
            @RequestParam(name = "excusalWrittenConsent", required = false) String excusalWrittenConsent,
            @RequestParam(name = "excusalInputSubmitted", required = false) String excusalInputSubmitted,
            @RequestParam(name = "excusalReason", required = false) String excusalReason,
            @RequestParam(name = "returnTo", required = false) String returnTo,
            @RequestParam(name = "section", required = false) String section,
            @RequestParam(name = "mode", required = false) String mode,
            HttpServletRequest request,
            HttpServletResponse response) {
        web.noStore(response);
        long actor = SpedWeb.actor(request);
        complianceDocumentService.recordMeetingAttendance(
                web.ds(),
                actor,
                meetingId,
                new RecordMeetingAttendanceCommand(
                        supportPlanId,
                        SpedWeb.parseLongOrNull(userId),
                        SpedWeb.clean(externalName),
                        roleLabel,
                        SpedWeb.clean(ideaRequiredRole),
                        SpedWeb.clean(attendanceStatus),
                        SpedWeb.parseDateOrNull(attendedOn),
                        SpedWeb.ticked(excusalWrittenConsent),
                        SpedWeb.ticked(excusalInputSubmitted),
                        SpedWeb.clean(excusalReason)));
        SpedWeb.flashNotice(request, SpedWeb.NoticePage.STUDENT, "Meeting attendance recorded.");
        return web.redirect(SpedWeb.planRedirectTarget(studentId, supportPlanId, returnTo, section, mode));
    }

    // ---- 7-Element Prior Written Notices (Draft, Finalize, PDF & Multilingual RTL Print) -------------

    @PostMapping("/students/{studentId}/sped/pwn")
    @AuditsStudentAccess(action = "drafted_sped_pwn")
    public ModelAndView draftPwn(
            @PathVariable("studentId") long studentId,
            @RequestParam(name = "schoolId", required = false) String schoolId,
            @RequestParam(name = "supportPlanId", required = false) String supportPlanId,
            @RequestParam(name = "referralId", required = false) String referralId,
            @RequestParam(name = "evaluationId", required = false) String evaluationId,
            @RequestParam(name = "mdrReviewId", required = false) String mdrReviewId,
            @RequestParam(name = "noticeActionCategory") String noticeActionCategory,
            @RequestParam(name = "languageCode", required = false, defaultValue = "en") String languageCode,
            @RequestParam(name = "actionProposedOrRefused") String actionProposedOrRefused,
            @RequestParam(name = "explanationWhy") String explanationWhy,
            @RequestParam(name = "evaluationBasis") String evaluationBasis,
            @RequestParam(name = "otherOptionsConsidered") String otherOptionsConsidered,
            @RequestParam(name = "otherRelevantFactors", required = false) String otherRelevantFactors,
            @RequestParam(name = "safeguardsStatement") String safeguardsStatement,
            @RequestParam(name = "parentAssistanceContacts") String parentAssistanceContacts,
            @RequestParam(name = "returnTo", required = false) String returnTo,
            @RequestParam(name = "section", required = false) String section,
            @RequestParam(name = "mode", required = false) String mode,
            HttpServletRequest request,
            HttpServletResponse response) {
        web.noStore(response);
        long actor = SpedWeb.actor(request);
        Long planId = SpedWeb.parseLongOrNull(supportPlanId);
        complianceDocumentService.draftPwn(
                web.ds(),
                actor,
                new DraftPwnCommand(
                        studentId,
                        SpedWeb.parseLongOrNull(schoolId),
                        planId,
                        SpedWeb.parseLongOrNull(referralId),
                        SpedWeb.parseLongOrNull(evaluationId),
                        SpedWeb.parseLongOrNull(mdrReviewId),
                        noticeActionCategory,
                        languageCode,
                        actionProposedOrRefused,
                        explanationWhy,
                        evaluationBasis,
                        otherOptionsConsidered,
                        SpedWeb.clean(otherRelevantFactors),
                        safeguardsStatement,
                        parentAssistanceContacts));
        SpedWeb.flashNotice(request, SpedWeb.NoticePage.STUDENT, "Prior Written Notice draft saved.");
        return web.redirect(SpedWeb.planRedirectTarget(studentId, planId, returnTo, section, mode));
    }

    @PostMapping("/students/{studentId}/sped/pwn/{pwnId}/finalize")
    @AuditsStudentAccess(action = "finalized_sped_pwn")
    public ModelAndView finalizePwn(
            @PathVariable("studentId") long studentId,
            @PathVariable("pwnId") long pwnId,
            @RequestParam(name = "deliveryMethod", required = false, defaultValue = "portal") String deliveryMethod,
            @RequestParam(name = "deliverToPortal", required = false) String deliverToPortal,
            @RequestParam(name = "deliverToPortalPresent", required = false) String deliverToPortalPresent,
            @RequestParam(name = "supportPlanId", required = false) String supportPlanId,
            @RequestParam(name = "returnTo", required = false) String returnTo,
            @RequestParam(name = "section", required = false) String section,
            @RequestParam(name = "mode", required = false) String mode,
            HttpServletRequest request,
            HttpServletResponse response) {
        web.noStore(response);
        long actor = SpedWeb.actor(request);
        PriorWrittenNotice existing = complianceDocumentService.getPwn(web.ds(), actor, pwnId);
        if (existing.studentId() != studentId) {
            throw new SpedNotFoundException("Prior Written Notice " + pwnId + " not found for student " + studentId);
        }
        boolean toPortal = deliverToPortal != null
                ? SpedWeb.ticked(deliverToPortal)
                : (deliverToPortalPresent == null);
        complianceDocumentService.finalizePwn(web.ds(), actor, pwnId, deliveryMethod, toPortal);
        Long planId = SpedWeb.parseLongOrNull(supportPlanId);
        if (planId == null) {
            planId = existing.supportPlanId();
        }
        SpedWeb.flashNotice(request, SpedWeb.NoticePage.STUDENT, "Prior Written Notice finalized and locked.");
        return web.redirect(SpedWeb.planRedirectTarget(studentId, planId, returnTo, section, mode));
    }

    @GetMapping("/students/{studentId}/sped/pwn/{pwnId}/pdf")
    @AuditsStudentAccess(action = "downloaded_pwn_pdf")
    public ResponseEntity<?> downloadPwnPdf(
            @PathVariable("studentId") long studentId,
            @PathVariable("pwnId") long pwnId,
            HttpServletRequest request,
            HttpServletResponse response) {
        web.noStore(response);
        long actor = SpedWeb.actor(request);
        DataSource ds = web.ds();
        PwnPrintView view = complianceDocumentService.buildPwnPrintView(ds, web.tenant().displayName(), actor, pwnId);
        if (view.studentId() != studentId) {
            throw new SpedNotFoundException("Prior Written Notice " + pwnId + " not found for student " + studentId);
        }
        String lang = view.languageCode() == null ? "en" : view.languageCode().trim().toLowerCase(Locale.ROOT);
        if ("ar".equals(lang) || "bn".equals(lang)) {
            return ResponseEntity.status(HttpStatus.SEE_OTHER)
                    .header(HttpHeaders.CACHE_CONTROL, "private, no-store")
                    .header(HttpHeaders.VARY, "Cookie")
                    .header("X-Content-Type-Options", "nosniff")
                    .header(
                            HttpHeaders.LOCATION,
                            request.getContextPath() + "/students/" + studentId + "/sped/pwn/" + pwnId + "/print")
                    .build();
        }

        Student student = students.find(ds, studentId)
                .orElseThrow(() -> new SpedNotFoundException("Student " + studentId + " not found"));
        PwnDocument doc = toPwnDocument(view, student, lang);
        byte[] pdfBytes = pdfRenderer.renderPwn(doc);
        return SpedWeb.pdfResponse("pwn-" + pwnId + "-" + lang + ".pdf", pdfBytes);
    }

    @GetMapping("/students/{studentId}/sped/pwn/{pwnId}/print")
    @AuditsStudentAccess(action = "viewed_pwn_print")
    public ModelAndView printPwn(
            @PathVariable("studentId") long studentId,
            @PathVariable("pwnId") long pwnId,
            HttpServletRequest request,
            HttpServletResponse response) {
        web.noStore(response);
        long actor = SpedWeb.actor(request);
        PwnPrintView view = complianceDocumentService.buildPwnPrintView(
                web.ds(), web.tenant().displayName(), actor, pwnId);
        if (view.studentId() != studentId) {
            throw new SpedNotFoundException("Prior Written Notice " + pwnId + " not found for student " + studentId);
        }
        String lang = view.languageCode() == null ? "en" : view.languageCode().trim().toLowerCase(Locale.ROOT);
        boolean pdfSupported = "en".equals(lang) || "es".equals(lang);

        Map<String, Object> model = SpedWeb.model();
        model.put("view", view);
        model.put("privacyBlurred", PrivacyBlurFilter.isBlurred(request));
        model.put("backHref", "/students/" + studentId + "/sped");
        model.put("pdfHref", pdfSupported ? "/students/" + studentId + "/sped/pwn/" + pwnId + "/pdf" : null);
        return web.page("sped/pwn_print", model);
    }

    // ---- Procedural Safeguards & Wet-Ink Consent Signatures ------------------------------------------

    @PostMapping("/students/{studentId}/sped/safeguards")
    @AuditsStudentAccess(action = "logged_procedural_safeguards")
    public ModelAndView logSafeguards(
            @PathVariable("studentId") long studentId,
            @RequestParam(name = "schoolId", required = false) String schoolId,
            @RequestParam(name = "triggerEvent") String triggerEvent,
            @RequestParam(name = "deliveryMethod") String deliveryMethod,
            @RequestParam(name = "languageCode", required = false, defaultValue = "en") String languageCode,
            @RequestParam(name = "deliveredOn", required = false) String deliveredOn,
            @RequestParam(name = "guardianId", required = false) String guardianId,
            @RequestParam(name = "linkedPwnId", required = false) String linkedPwnId,
            @RequestParam(name = "supportPlanId", required = false) String supportPlanId,
            @RequestParam(name = "returnTo", required = false) String returnTo,
            @RequestParam(name = "section", required = false) String section,
            @RequestParam(name = "mode", required = false) String mode,
            HttpServletRequest request,
            HttpServletResponse response) {
        web.noStore(response);
        long actor = SpedWeb.actor(request);
        Long planId = SpedWeb.parseLongOrNull(supportPlanId);
        complianceDocumentService.logProceduralSafeguards(
                web.ds(),
                actor,
                new LogProceduralSafeguardsCommand(
                        studentId,
                        SpedWeb.parseLongOrNull(schoolId),
                        triggerEvent,
                        deliveryMethod,
                        languageCode,
                        SpedWeb.parseDateOrNull(deliveredOn),
                        SpedWeb.parseLongOrNull(guardianId),
                        SpedWeb.parseLongOrNull(linkedPwnId)));
        SpedWeb.flashNotice(request, SpedWeb.NoticePage.STUDENT, "Procedural safeguards delivery logged.");
        return web.redirect(SpedWeb.planRedirectTarget(studentId, planId, returnTo, section, mode));
    }

    @PostMapping("/students/{studentId}/sped/consents/wet-ink")
    @AuditsStudentAccess(action = "logged_wet_ink_consent")
    public ModelAndView recordWetInkConsent(
            @PathVariable("studentId") long studentId,
            @RequestParam(name = "schoolId", required = false) String schoolId,
            @RequestParam(name = "consentPurpose") String consentPurpose,
            @RequestParam(name = "supportPlanId", required = false) String supportPlanId,
            @RequestParam(name = "evaluationId", required = false) String evaluationId,
            @RequestParam(name = "pwnId", required = false) String pwnId,
            @RequestParam(name = "meetingId", required = false) String meetingId,
            @RequestParam(name = "decision") String decision,
            @RequestParam(name = "captureChannel", required = false, defaultValue = "in_person_wet_ink_logged")
                    String captureChannel,
            @RequestParam(name = "signerRole", defaultValue = "guardian") String signerRole,
            @RequestParam(name = "signerGuardianId", required = false) String signerGuardianId,
            @RequestParam(name = "typedSignatureName") String typedSignatureName,
            @RequestParam(name = "languageCode", required = false, defaultValue = "en") String languageCode,
            @RequestParam(name = "documentText") String documentText,
            @RequestParam(name = "returnTo", required = false) String returnTo,
            @RequestParam(name = "section", required = false) String section,
            @RequestParam(name = "mode", required = false) String mode,
            HttpServletRequest request,
            HttpServletResponse response) {
        web.noStore(response);
        long actor = SpedWeb.actor(request);
        Long planId = SpedWeb.parseLongOrNull(supportPlanId);
        complianceDocumentService.recordWetInkConsent(
                web.ds(),
                actor,
                new RecordWetInkConsentCommand(
                        studentId,
                        SpedWeb.parseLongOrNull(schoolId),
                        consentPurpose,
                        planId,
                        SpedWeb.parseLongOrNull(evaluationId),
                        SpedWeb.parseLongOrNull(pwnId),
                        SpedWeb.parseLongOrNull(meetingId),
                        decision,
                        captureChannel,
                        signerRole,
                        SpedWeb.parseLongOrNull(signerGuardianId),
                        typedSignatureName,
                        languageCode,
                        documentText));
        SpedWeb.flashNotice(request, SpedWeb.NoticePage.STUDENT, "Wet-ink consent signature recorded.");
        return web.redirect(SpedWeb.planRedirectTarget(studentId, planId, returnTo, section, mode));
    }

    // ---- Helpers -------------------------------------------------------------------------------------

    private ModelAndView renderEvaluationView(
            long studentId,
            long evalId,
            long actor,
            HttpServletRequest request,
            DecryptedEvaluationAssessment decryptedAssessment) {
        DataSource ds = web.ds();
        SpedEvaluation evaluation = referralEvaluationService.getEvaluation(ds, actor, evalId);
        if (evaluation.studentId() != studentId) {
            throw new SpedNotFoundException("Evaluation " + evalId + " not found for student " + studentId);
        }
        Student student = students.find(ds, studentId)
                .orElseThrow(() -> new SpedNotFoundException("Student " + studentId + " not found"));
        List<EvaluationAssessment> allAssessments =
                referralEvaluationService.listEvaluationAssessments(ds, actor, evalId);

        boolean canViewTier3 = accessService.hasTier3ClinicalAccessForStudent(ds, actor, studentId, evaluation.schoolId());
        List<EvaluationAssessment> standardAssessments =
                allAssessments.stream().filter(a -> !a.tier3Sealed()).toList();
        List<EvaluationAssessment> sealedAssessments =
                canViewTier3 ? allAssessments.stream().filter(EvaluationAssessment::tier3Sealed).toList() : List.of();

        SpedDistrictSettings settings = settingsService.getSettings(ds);
        int clockMaxDays = "federal_60_calendar_days".equalsIgnoreCase(evaluation.clockBasis())
                ? settings.evalFederalCalendarDays()
                : settings.evalConsentSchoolDays();
        int clockElapsedDays = 0;
        long daysRemaining = 0;
        boolean clockOverdue = false;
        if (evaluation.parentConsentReceivedOn() != null && evaluation.effectiveDueOn() != null) {
            LocalDate today = LocalDate.now();
            long totalSpan = Math.max(1L, ChronoUnit.DAYS.between(evaluation.parentConsentReceivedOn(), evaluation.effectiveDueOn()));
            long elapsedSpan = Math.max(0L, ChronoUnit.DAYS.between(evaluation.parentConsentReceivedOn(), today));
            daysRemaining = ChronoUnit.DAYS.between(today, evaluation.effectiveDueOn());
            clockOverdue = daysRemaining < 0
                    && !"eligibility_finalized".equalsIgnoreCase(evaluation.status())
                    && !"closed".equalsIgnoreCase(evaluation.status());
            clockElapsedDays = (int) Math.min(clockMaxDays, Math.round((elapsedSpan * (double) clockMaxDays) / totalSpan));
        }

        Map<String, Object> model = SpedWeb.model();
        model.put("districtName", web.tenant().displayName());
        model.put("privacyBlurred", PrivacyBlurFilter.isBlurred(request));
        model.put("currentPath", "/students/" + studentId + "/sped/evaluations/" + evalId);
        model.put("student", student);
        model.put("evaluation", evaluation);
        model.put("standardAssessments", standardAssessments);
        model.put("sealedAssessments", sealedAssessments);
        model.put("canViewTier3", canViewTier3);
        model.put("decryptedAssessment", canViewTier3 ? decryptedAssessment : null);
        model.put("clockMaxDays", clockMaxDays);
        model.put("clockElapsedDays", clockElapsedDays);
        model.put("daysRemaining", daysRemaining);
        model.put("clockOverdue", clockOverdue);
        model.put("disabilityCategories", settingsService.compliancePack().disabilityCategories());
        model.put("notice", SpedWeb.takeNotice(request, SpedWeb.NoticePage.EVALUATION));
        return web.page("sped/evaluation", model);
    }

    private static PwnDocument toPwnDocument(PwnPrintView view, Student student, String lang) {
        DistrictHeader district = new DistrictHeader(view.districtName(), "", view.schoolName(), "");
        StudentHeader studentHeader = new StudentHeader(
                student.firstName(),
                student.lastName(),
                student.birthDate(),
                student.sisId(),
                student.stateStudentId(),
                student.gradeLevel(),
                student.graduationCohortYear(),
                null);
        LocalDate noticeDate;
        if (view.finalizedAt() != null) {
            noticeDate = view.finalizedAt().atZone(ZoneOffset.UTC).toLocalDate();
        } else if (view.createdAt() != null) {
            noticeDate = view.createdAt().atZone(ZoneOffset.UTC).toLocalDate();
        } else {
            noticeDate = LocalDate.now(ZoneOffset.UTC);
        }
        String otherFactors = (view.otherRelevantFactors() == null || view.otherRelevantFactors().isBlank())
                ? ("es".equals(lang) ? "Ninguno señalado" : "None noted")
                : view.otherRelevantFactors();
        return new PwnDocument(
                district,
                studentHeader,
                "PWN-" + view.pwnId(),
                lang,
                noticeDate,
                view.finalizedAt(),
                view.snapshotSha256Hex(),
                view.finalizedByName() != null ? view.finalizedByName() : "",
                view.actionProposedOrRefused(),
                view.explanationWhy(),
                view.evaluationBasis(),
                view.otherOptionsConsidered(),
                otherFactors,
                view.safeguardsStatement(),
                view.parentAssistanceContacts());
    }
}
