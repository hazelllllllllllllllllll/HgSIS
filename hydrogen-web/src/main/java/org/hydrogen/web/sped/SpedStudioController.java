package org.hydrogen.web.sped;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.Period;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import javax.sql.DataSource;
import org.hydrogen.core.role.ConditionalOnHydrogenRole;
import org.hydrogen.core.role.HydrogenRole;
import org.hydrogen.domain.enrollment.Student;
import org.hydrogen.domain.enrollment.StudentService;
import org.hydrogen.domain.sped.PlanServiceLog;
import org.hydrogen.domain.sped.SpecialProgramsModels.AddExtendedAccommodationCommand;
import org.hydrogen.domain.sped.SpecialProgramsModels.AddExtendedGoalCommand;
import org.hydrogen.domain.sped.SpecialProgramsModels.AddPlanGoalBenchmarkCommand;
import org.hydrogen.domain.sped.SpecialProgramsModels.ComplianceDashboardSummary;
import org.hydrogen.domain.sped.SpecialProgramsModels.ComplianceDeadlineItem;
import org.hydrogen.domain.sped.SpecialProgramsModels.ConsentSignature;
import org.hydrogen.domain.sped.SpecialProgramsModels.PlanGoalBenchmark;
import org.hydrogen.domain.sped.SpecialProgramsModels.PlanTransitionPlan;
import org.hydrogen.domain.sped.SpecialProgramsModels.PriorWrittenNotice;
import org.hydrogen.domain.sped.SpecialProgramsModels.ProceduralSafeguardsLog;
import org.hydrogen.domain.sped.SpecialProgramsModels.SpedBehaviorPlan;
import org.hydrogen.domain.sped.SpecialProgramsModels.SpedEvaluation;
import org.hydrogen.domain.sped.SpecialProgramsModels.SpedMeeting;
import org.hydrogen.domain.sped.SpecialProgramsModels.SupportPlanSections;
import org.hydrogen.domain.sped.SpecialProgramsModels.UpdatePlanSectionsCommand;
import org.hydrogen.domain.sped.SpecialProgramsModels.UpsertTransitionPlanCommand;
import org.hydrogen.domain.sped.SpecialProgramsMultiService;
import org.hydrogen.domain.sped.SpecialProgramsMultiService.ReadOnlyElSummary;
import org.hydrogen.domain.sped.SpecialProgramsPhase2Models.AccommodationReceiptAuditMatrix;
import org.hydrogen.domain.sped.SpecialProgramsPhase2Models.GoalProgressReport;
import org.hydrogen.domain.sped.SpecialProgramsPhase2Models.PlanReceiptAuditRow;
import org.hydrogen.domain.sped.SpecialProgramsPhase2Models.ServiceComplianceDashboard;
import org.hydrogen.domain.sped.SpecialProgramsPhase2Models.ServiceComplianceRow;
import org.hydrogen.domain.sped.SpedAccessDecision;
import org.hydrogen.domain.sped.SpedAccessDeniedException;
import org.hydrogen.domain.sped.SpedAccessService;
import org.hydrogen.domain.sped.SpedAccessTier;
import org.hydrogen.domain.sped.SpedAccommodationReceiptService;
import org.hydrogen.domain.sped.SpedBehaviorMdrService;
import org.hydrogen.domain.sped.SpedComplianceDocumentService;
import org.hydrogen.domain.sped.SpedDistrictSettingsService;
import org.hydrogen.domain.sped.SpedGoalProgressService;
import org.hydrogen.domain.sped.SpedNotFoundException;
import org.hydrogen.domain.sped.SpedReferralEvaluationService;
import org.hydrogen.domain.sped.SpedServiceDeliveryService;
import org.hydrogen.domain.sped.SpedValidationException;
import org.hydrogen.domain.sped.StudentSpedWorkspace;
import org.hydrogen.domain.sped.SupportPlan;
import org.hydrogen.domain.sped.SupportPlanService;
import org.hydrogen.domain.sped.SupportPlanService.AddPlanServiceLogCommand;
import org.hydrogen.domain.sped.SupportPlanService.AddPlanTeamMemberCommand;
import org.hydrogen.domain.sped.SupportPlanService.DetailedPlanAccommodation;
import org.hydrogen.domain.sped.SupportPlanService.DetailedPlanGoal;
import org.hydrogen.domain.sped.SupportPlanService.MarseFapeClocks;
import org.hydrogen.domain.sped.SupportPlanService.SpecialFactorsPayload;
import org.hydrogen.domain.sped.SupportPlanService.UpdatePlanAccommodationCommand;
import org.hydrogen.domain.sped.SupportPlanService.UpdatePlanGoalBenchmarkCommand;
import org.hydrogen.domain.sped.SupportPlanService.UpdatePlanGoalCommand;
import org.hydrogen.domain.sped.SupportPlanService.UpdatePlanMetadataCommand;
import org.hydrogen.domain.sped.SupportPlanService.UpdatePlanServiceLogCommand;
import org.hydrogen.domain.sped.SupportPlanService.UpdatePlanTeamMemberCommand;
import org.hydrogen.spi.sped.SpecialProgramsCompliancePack.DisabilityCategorySpec;
import org.hydrogen.spi.sped.SpecialProgramsCompliancePack.LreSettingSpec;
import org.hydrogen.web.audit.AuditsStudentAccess;
import org.hydrogen.web.ui.PrivacyBlurFilter;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.servlet.ModelAndView;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Web controller for the Split-Screen IEP / Section 504 Writing Studio
 * ({@code /students/{studentId}/sped/plans/{planId}/write}).
 *
 * <p>Enforces strict {@link SpedAccessTier#FULL_PLAN} AND {@code canManagePlanType(plan.planType())}
 * authorization on every GET and POST endpoint. Tier 1 teachers, read-only viewers, and out-of-scope
 * users always receive {@code 403 Forbidden}. Tier 3 clinical notes and sealed psychological reports are
 * NEVER queried, decrypted, or placed in the model.
 *
 * <p>When {@code ?mode=meeting} is active (Meeting / Screen-Share Mode), internal Staff-Only Compliance
 * Context cards (statutory clocks, service delivery shortfall / makeup minutes owed, and teacher read
 * receipts) are never loaded or rendered into the HTML DOM.
 */
@Controller
@ConditionalOnHydrogenRole(HydrogenRole.WEB)
@AuditsStudentAccess(action = "sped_iep_studio")
public class SpedStudioController {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    /** One step in the plan-type-aware Studio left-rail agenda. */
    public record AgendaSection(
            String key,
            int number,
            String label,
            boolean complete,
            Integer itemCount) {}

    /** Advisory-only compliance readiness item with direct section jump key. */
    public record ReadinessItem(
            String label,
            boolean complete,
            String detail,
            String sectionKey) {}

    /** Lightweight read-only scheduled course entry for Parent-Safe Student Context. */
    public record CourseSnapshot(
            String courseCode,
            String courseTitle,
            String sectionNumber,
            String teacherNames) {}

    /** Lightweight read-only attendance count summary for Parent-Safe Student Context. */
    public record AttendanceSnapshot(
            int totalDays,
            int presentDays,
            int absentDays,
            int tardyDays) {}

    /**
     * Non-Tier-3 Student Context cleanly partitioned into Parent-Safe Context (always available)
     * and Staff-Only Compliance Context (populated ONLY when {@code !meetingMode}).
     */
    public record StudentSpedContext(
            List<SpedEvaluation> evaluations,
            List<CourseSnapshot> courses,
            AttendanceSnapshot attendance,
            List<GoalProgressReport> goalProgressReports,
            List<SpedBehaviorPlan> behaviorPlans,
            ReadOnlyElSummary elSummary,
            List<ComplianceDeadlineItem> staffDeadlines,
            List<ServiceComplianceRow> staffServiceCompliance,
            PlanReceiptAuditRow staffReceiptAudit) {

        public int parentSafeCount() {
            int c = 0;
            if (!evaluations.isEmpty()) c++;
            if (!courses.isEmpty() || (attendance != null && attendance.totalDays() > 0)) c++;
            if (!goalProgressReports.isEmpty()) c++;
            if (!behaviorPlans.isEmpty()) c++;
            if (elSummary != null) c++;
            return c;
        }

        public int staffOnlyCount() {
            int c = 0;
            if (!staffDeadlines.isEmpty()) c++;
            if (!staffServiceCompliance.isEmpty()) c++;
            if (staffReceiptAudit != null) c++;
            return c;
        }

        public int totalBadgeCount(boolean meetingMode) {
            return meetingMode ? parentSafeCount() : parentSafeCount() + staffOnlyCount();
        }
    }

    private final SpedWeb web;
    private final StudentService students;
    private final SpedAccessService accessService;
    private final SupportPlanService planService;
    private final SpedReferralEvaluationService referralEvaluationService;
    private final SpedComplianceDocumentService complianceDocumentService;
    private final SpedBehaviorMdrService behaviorMdrService;
    private final SpedDistrictSettingsService settingsService;
    private final SpedGoalProgressService goalProgressService;
    private final SpedServiceDeliveryService serviceDeliveryService;
    private final SpedAccommodationReceiptService receiptService;
    private final SpecialProgramsMultiService multiService;

    @Autowired
    public SpedStudioController(
            SpedWeb web,
            StudentService students,
            SpedAccessService accessService,
            SupportPlanService planService,
            ObjectProvider<SpedReferralEvaluationService> referralEvaluationService,
            ObjectProvider<SpedComplianceDocumentService> complianceDocumentService,
            ObjectProvider<SpedBehaviorMdrService> behaviorMdrService,
            ObjectProvider<SpedDistrictSettingsService> settingsService,
            ObjectProvider<SpedGoalProgressService> goalProgressService,
            ObjectProvider<SpedServiceDeliveryService> serviceDeliveryService,
            ObjectProvider<SpedAccommodationReceiptService> receiptService,
            ObjectProvider<SpecialProgramsMultiService> multiService) {
        this.web = Objects.requireNonNull(web, "web");
        this.students = Objects.requireNonNull(students, "students");
        this.accessService = Objects.requireNonNull(accessService, "accessService");
        this.planService = Objects.requireNonNull(planService, "planService");
        this.referralEvaluationService =
                referralEvaluationService != null ? referralEvaluationService.getIfAvailable() : null;
        this.complianceDocumentService =
                complianceDocumentService != null ? complianceDocumentService.getIfAvailable() : null;
        this.behaviorMdrService = behaviorMdrService != null ? behaviorMdrService.getIfAvailable() : null;
        this.settingsService = settingsService != null ? settingsService.getIfAvailable() : null;
        this.goalProgressService = goalProgressService != null ? goalProgressService.getIfAvailable() : null;
        this.serviceDeliveryService = serviceDeliveryService != null ? serviceDeliveryService.getIfAvailable() : null;
        this.receiptService = receiptService != null ? receiptService.getIfAvailable() : null;
        this.multiService = multiService != null ? multiService.getIfAvailable() : null;
    }

    @ExceptionHandler(SpedAccessDeniedException.class)
    public ResponseEntity<?> handleDenied(
            SpedAccessDeniedException ex, HttpServletRequest request, HttpServletResponse response) {
        web.noStore(response);
        if (wantsJson(request)) {
            return jsonError(HttpStatus.FORBIDDEN, "You do not have permission to edit this support plan.");
        }
        return ResponseEntity.status(HttpStatus.FORBIDDEN).build();
    }

    @ExceptionHandler(SpedNotFoundException.class)
    public ResponseEntity<?> handleNotFound(
            SpedNotFoundException ex, HttpServletRequest request, HttpServletResponse response) {
        web.noStore(response);
        if (wantsJson(request)) {
            return jsonError(HttpStatus.NOT_FOUND, ex.getMessage() != null ? ex.getMessage() : "Record not found.");
        }
        return ResponseEntity.status(HttpStatus.NOT_FOUND).build();
    }

    @ExceptionHandler(SpedValidationException.class)
    public ResponseEntity<?> handleValidation(
            SpedValidationException ex, HttpServletRequest request, HttpServletResponse response) {
        web.noStore(response);
        if (wantsJson(request)) {
            return jsonError(
                    HttpStatus.UNPROCESSABLE_CONTENT,
                    ex.getMessage() != null ? ex.getMessage() : "Please check the entered values.");
        }
        return ResponseEntity.status(HttpStatus.UNPROCESSABLE_CONTENT).build();
    }

    // ---- GET Split-Screen IEP / Section 504 Writing Studio --------------------------------------------

    @GetMapping("/students/{studentId}/sped/plans/{planId}/write")
    @AuditsStudentAccess(action = "sped_iep_studio")
    public ModelAndView writeStudio(
            @PathVariable("studentId") long studentId,
            @PathVariable("planId") long planId,
            @RequestParam(name = "section", required = false) String section,
            @RequestParam(name = "mode", required = false) String mode,
            @RequestParam(name = "notice", required = false) String noticeParam,
            @RequestParam(name = "error", required = false) String errorParam,
            HttpServletRequest request,
            HttpServletResponse response) {
        web.noStore(response);
        long actor = SpedWeb.actor(request);
        DataSource ds = web.ds();

        // Strict authorization FIRST: FULL_PLAN AND canManagePlanType(plan.planType()).
        SupportPlan plan = requireStudioPlan(ds, actor, studentId, planId);
        boolean meetingMode = "meeting".equalsIgnoreCase(SpedWeb.clean(mode));

        StudentSpedWorkspace workspace = planService.loadStudentWorkspace(ds, actor, studentId, planId);
        Student student = students.find(ds, studentId)
                .orElseThrow(() -> new SpedNotFoundException("Student " + studentId + " not found"));
        SupportPlanSections planSections = planService.getPlanSections(ds, actor, studentId, planId);
        List<DetailedPlanGoal> allGoals = planService.listDetailedGoalsForPlan(ds, actor, studentId, planId);
        List<DetailedPlanGoal> activeGoals = allGoals.stream().filter(DetailedPlanGoal::active).toList();

        Map<Long, List<PlanGoalBenchmark>> goalBenchmarks = new LinkedHashMap<>();
        for (DetailedPlanGoal g : activeGoals) {
            goalBenchmarks.put(g.id(), planService.listGoalBenchmarks(ds, actor, studentId, planId, g.id()));
        }

        List<DetailedPlanAccommodation> allAccommodations =
                planService.listDetailedAccommodationsForPlan(ds, actor, studentId, planId);
        List<DetailedPlanAccommodation> activeAccommodations =
                allAccommodations.stream().filter(DetailedPlanAccommodation::active).toList();
        List<PlanServiceLog> activeServices =
                workspace.serviceLogs().stream().filter(PlanServiceLog::active).toList();

        PlanTransitionPlan transitionPlan = planService
                .getTransitionPlan(ds, actor, studentId, planId)
                .orElse(null);
        List<String> transitionAssessments = transitionPlan != null
                ? parseJsonStringList(transitionPlan.transitionAssessmentsJson())
                : List.of();
        List<String> agencyLinkages = transitionPlan != null
                ? parseJsonStringList(transitionPlan.agencyLinkagesJson())
                : List.of();
        MarseFapeClocks marseClocks = planService.getMarseFapeClocks(ds, actor, studentId, planId);
        List<String> majorLifeActivities = marseClocks.majorLifeActivities();
        SpecialFactorsPayload specialFactors = SpecialFactorsPayload.fromJson(planSections.specialFactorsJson());
        List<String> supplementaryAids = parseJsonStringList(planSections.supplementaryAidsJson());

        List<SpedBehaviorPlan> behaviorPlans = loadBehaviorPlans(ds, actor, studentId, planId);
        List<SpedMeeting> meetings = List.of();
        List<PriorWrittenNotice> pwns = List.of();
        List<ProceduralSafeguardsLog> safeguards = List.of();
        List<ConsentSignature> consents = List.of();
        if (complianceDocumentService != null) {
            try {
                meetings = complianceDocumentService.listMeetingsForStudent(ds, actor, studentId);
                pwns = complianceDocumentService.listPwnsForStudent(ds, actor, studentId);
                safeguards = complianceDocumentService.listProceduralSafeguardsForStudent(ds, actor, studentId);
                consents = complianceDocumentService.listConsentSignaturesForStudent(ds, actor, studentId);
            } catch (SpedAccessDeniedException ignored) {
                meetings = List.of();
                pwns = List.of();
                safeguards = List.of();
                consents = List.of();
            }
        }

        List<DisabilityCategorySpec> disabilityCategories = settingsService != null
                ? settingsService.compliancePack().disabilityCategories()
                : List.of();
        List<LreSettingSpec> lreSettings = settingsService != null
                ? settingsService.compliancePack().lreSettings()
                : List.of();
        Map<String, String> disabilityMap = SpedLabels.disabilityLabelMap(disabilityCategories);
        Map<String, String> lreMap = SpedLabels.lreLabelMap(lreSettings);

        int transitionMinAge = settingsService != null
                ? settingsService.getSettings(ds).transitionMinAge()
                : 16;
        Integer studentAge = student.birthDate() != null
                ? Period.between(student.birthDate(), LocalDate.now()).getYears()
                : null;
        boolean transitionRecommended = plan.isIep()
                && (planSections.transitionRequired() || (studentAge != null && studentAge >= transitionMinAge));

        // Build non-Tier-3 Student Context (Staff-Only cards omitted completely when meetingMode == true).
        StudentSpedContext studentContext = loadStudentContext(
                ds, actor, studentId, planId, behaviorPlans, meetingMode);

        // Plan-type-aware agenda (8 sections for IEP, 4 sections for Section 504).
        List<AgendaSection> agenda = buildAgenda(
                plan,
                planSections,
                majorLifeActivities,
                specialFactors,
                activeGoals,
                activeAccommodations,
                activeServices,
                transitionPlan,
                workspace.teamMembers().size(),
                pwns.size(),
                consents.size());
        String activeSection = resolveActiveSection(section, agenda);
        String prevSection = adjacentSection(agenda, activeSection, -1);
        String nextSection = adjacentSection(agenda, activeSection, 1);

        List<ReadinessItem> readiness = buildReadinessChecklist(
                plan,
                planSections,
                majorLifeActivities,
                activeGoals,
                activeAccommodations,
                pwns,
                consents);

        BigDecimal totalWeeklyMinutes = BigDecimal.ZERO;
        BigDecimal totalMonthlyMinutes = BigDecimal.ZERO;
        for (PlanServiceLog svc : activeServices) {
            if (svc.minutesPerPeriod() == null) {
                continue;
            }
            if ("week".equalsIgnoreCase(svc.frequencyUnit())) {
                totalWeeklyMinutes = totalWeeklyMinutes.add(svc.minutesPerPeriod());
            } else if ("month".equalsIgnoreCase(svc.frequencyUnit())) {
                totalMonthlyMinutes = totalMonthlyMinutes.add(svc.minutesPerPeriod());
            }
        }

        String flashedNotice = SpedWeb.takeNotice(request, SpedWeb.NoticePage.STUDENT);
        String effectiveNotice = SpedWeb.clean(noticeParam) != null ? SpedWeb.clean(noticeParam) : flashedNotice;
        String effectiveError = SpedWeb.clean(errorParam);

        String currentPath = "/students/" + studentId + "/sped/plans/" + planId + "/write?section=" + activeSection
                + (meetingMode ? "&mode=meeting" : "");

        Map<String, Object> model = SpedWeb.model();
        model.put("districtName", web.tenant().displayName());
        model.put("privacyBlurred", PrivacyBlurFilter.isBlurred(request));
        model.put("currentPath", currentPath);
        model.put("student", student);
        model.put("workspace", workspace);
        model.put("plan", plan);
        model.put("planSections", planSections);
        model.put("specialFactors", specialFactors);
        model.put("supplementaryAids", supplementaryAids);
        model.put("majorLifeActivities", majorLifeActivities);
        model.put("detailedGoals", activeGoals);
        model.put("goalBenchmarks", goalBenchmarks);
        model.put("detailedAccommodations", activeAccommodations);
        model.put("activeServices", activeServices);
        model.put("totalWeeklyMinutes", totalWeeklyMinutes);
        model.put("totalMonthlyMinutes", totalMonthlyMinutes);
        model.put("transitionPlan", transitionPlan);
        model.put("transitionAssessments", transitionAssessments);
        model.put("agencyLinkages", agencyLinkages);
        model.put("transitionMinAge", transitionMinAge);
        model.put("studentAge", studentAge);
        model.put("transitionRecommended", transitionRecommended);
        model.put("behaviorPlans", behaviorPlans);
        model.put("meetings", meetings);
        model.put("pwns", pwns);
        model.put("safeguards", safeguards);
        model.put("consents", consents);
        model.put("disabilityCategories", disabilityCategories);
        model.put("lreSettings", lreSettings);
        model.put("disabilityMap", disabilityMap);
        model.put("lreMap", lreMap);
        model.put("agenda", agenda);
        model.put("activeSection", activeSection);
        model.put("prevSection", prevSection);
        model.put("nextSection", nextSection);
        model.put("meetingMode", meetingMode);
        model.put("readiness", readiness);
        model.put("studentContext", studentContext);
        model.put("canManageNotices", accessService.canManageComplianceNotices(ds, actor));
        model.put("canManageMdr", accessService.canManageMdr(ds, actor));
        model.put("notice", effectiveNotice);
        model.put("error", effectiveError);
        return web.page("sped/iep_studio", model);
    }

    // ---- POST: Plan Metadata --------------------------------------------------------------------------

    @PostMapping("/students/{studentId}/sped/plans/{planId}/write/metadata")
    @AuditsStudentAccess(action = "sped_iep_studio")
    public Object updateMetadata(
            @PathVariable("studentId") long studentId,
            @PathVariable("planId") long planId,
            @RequestParam(name = "effectiveOn", required = false) String effectiveOn,
            @RequestParam(name = "annualReviewDueOn", required = false) String annualReviewDueOn,
            @RequestParam(name = "reevalDueOn", required = false) String reevalDueOn,
            @RequestParam(name = "caseManagerUserId", required = false) String caseManagerUserId,
            @RequestParam(name = "meetingHeldOn", required = false) String meetingHeldOn,
            @RequestParam(name = "initialIepOn", required = false) String initialIepOn,
            @RequestParam(name = "initialIepDate", required = false) String initialIepDate,
            @RequestParam(name = "section", required = false, defaultValue = "eligibility") String section,
            @RequestParam(name = "mode", required = false) String mode,
            HttpServletRequest request,
            HttpServletResponse response) {
        web.noStore(response);
        long actor = SpedWeb.actor(request);
        DataSource ds = web.ds();
        requireStudioPlan(ds, actor, studentId, planId);

        LocalDate resolvedInitialIep = SpedWeb.parseDateOrNull(
                SpedWeb.clean(initialIepOn) != null ? initialIepOn : initialIepDate);
        planService.updatePlanMetadata(
                ds,
                actor,
                studentId,
                planId,
                new UpdatePlanMetadataCommand(
                        SpedWeb.parseDateOrNull(effectiveOn),
                        SpedWeb.parseDateOrNull(annualReviewDueOn),
                        SpedWeb.parseDateOrNull(reevalDueOn),
                        SpedWeb.parseLongOrNull(caseManagerUserId),
                        SpedWeb.parseDateOrNull(meetingHeldOn),
                        resolvedInitialIep));

        return studioResponse(
                request, studentId, planId, section, mode, "Plan dates and case manager saved.", false);
    }

    // ---- POST: Structured Plan Sections (Eligibility, PLAAFP, Special Factors, Transition/ESY) --------

    @PostMapping("/students/{studentId}/sped/plans/{planId}/write/sections")
    @AuditsStudentAccess(action = "sped_iep_studio")
    public Object saveSections(
            @PathVariable("studentId") long studentId,
            @PathVariable("planId") long planId,
            @RequestParam(name = "section", required = false, defaultValue = "eligibility") String section,
            @RequestParam(name = "mode", required = false) String mode,
            // Optional metadata fields saved inline from Section 1 (Eligibility & Dates)
            @RequestParam(name = "metadataFormPresent", required = false) String metadataFormPresent,
            @RequestParam(name = "effectiveOn", required = false) String effectiveOn,
            @RequestParam(name = "annualReviewDueOn", required = false) String annualReviewDueOn,
            @RequestParam(name = "reevalDueOn", required = false) String reevalDueOn,
            @RequestParam(name = "caseManagerUserId", required = false) String caseManagerUserId,
            @RequestParam(name = "meetingHeldOn", required = false) String meetingHeldOn,
            @RequestParam(name = "initialIepDate", required = false) String initialIepDate,
            // Eligibility / LRE fields
            @RequestParam(name = "eligibilityFormPresent", required = false) String eligibilityFormPresent,
            @RequestParam(name = "primaryDisabilityCode", required = false) String primaryDisabilityCode,
            @RequestParam(name = "secondaryDisabilityCodes", required = false) List<String> secondaryDisabilityCodes,
            @RequestParam(name = "lreCode", required = false) String lreCode,
            @RequestParam(name = "lreGenEdPct", required = false) String lreGenEdPct,
            @RequestParam(name = "primaryProgramServiceCode", required = false) String primaryProgramServiceCode,
            @RequestParam(name = "parentConsentStatus", required = false) String parentConsentStatus,
            // PLAAFP fields
            @RequestParam(name = "plaafpFormPresent", required = false) String plaafpFormPresent,
            @RequestParam(name = "plaafpAcademic", required = false) String plaafpAcademic,
            @RequestParam(name = "plaafpFunctional", required = false) String plaafpFunctional,
            @RequestParam(name = "plaafpStudentStrengths", required = false) String plaafpStudentStrengths,
            @RequestParam(name = "plaafpParentInput", required = false) String plaafpParentInput,
            // IDEA Special Factors + Assessment + Supplementary Aids fields
            @RequestParam(name = "factorsFormPresent", required = false) String factorsFormPresent,
            @RequestParam(name = "sfBehavior", required = false) String sfBehavior,
            @RequestParam(name = "sfBehaviorNotes", required = false) String sfBehaviorNotes,
            @RequestParam(name = "sfLimitedEnglish", required = false) String sfLimitedEnglish,
            @RequestParam(name = "sfLimitedEnglishNotes", required = false) String sfLimitedEnglishNotes,
            @RequestParam(name = "sfBlindVisual", required = false) String sfBlindVisual,
            @RequestParam(name = "sfBlindVisualNotes", required = false) String sfBlindVisualNotes,
            @RequestParam(name = "sfCommunication", required = false) String sfCommunication,
            @RequestParam(name = "sfCommunicationNotes", required = false) String sfCommunicationNotes,
            @RequestParam(name = "sfDeafHardOfHearing", required = false) String sfDeafHardOfHearing,
            @RequestParam(name = "sfDeafHardOfHearingNotes", required = false) String sfDeafHardOfHearingNotes,
            @RequestParam(name = "sfAssistiveTech", required = false) String sfAssistiveTech,
            @RequestParam(name = "sfAssistiveTechNotes", required = false) String sfAssistiveTechNotes,
            @RequestParam(name = "specialFactorsJson", required = false) String specialFactorsJson,
            @RequestParam(name = "stateAssessmentPathway", required = false) String stateAssessmentPathway,
            @RequestParam(name = "supplementaryAidsText", required = false) String supplementaryAidsText,
            @RequestParam(name = "supplementaryAidsJson", required = false) String supplementaryAidsJson,
            // ESY, Transportation & Secondary Transition fields
            @RequestParam(name = "transitionFormPresent", required = false) String transitionFormPresent,
            @RequestParam(name = "esyRequired", required = false) String esyRequired,
            @RequestParam(name = "esyRequiredPresent", required = false) String esyRequiredPresent,
            @RequestParam(name = "esyRationale", required = false) String esyRationale,
            @RequestParam(name = "specializedTransportationRequired", required = false)
                    String specializedTransportationRequired,
            @RequestParam(name = "specializedTransportationPresent", required = false)
                    String specializedTransportationPresent,
            @RequestParam(name = "transitionRequired", required = false) String transitionRequired,
            @RequestParam(name = "transitionRequiredPresent", required = false) String transitionRequiredPresent,
            @RequestParam(name = "postsecondaryEducationGoal", required = false) String postsecondaryEducationGoal,
            @RequestParam(name = "postsecondaryEmploymentGoal", required = false) String postsecondaryEmploymentGoal,
            @RequestParam(name = "independentLivingGoal", required = false) String independentLivingGoal,
            @RequestParam(name = "courseOfStudySummary", required = false) String courseOfStudySummary,
            @RequestParam(name = "transitionAssessmentsText", required = false) String transitionAssessmentsText,
            @RequestParam(name = "agencyLinkagesText", required = false) String agencyLinkagesText,
            @RequestParam(name = "agencyInviteConsentObtained", required = false) String agencyInviteConsentObtained,
            @RequestParam(name = "transferOfRightsAge17Notified", required = false)
                    String transferOfRightsAge17Notified,
            @RequestParam(name = "transferOfRightsNotifiedOn", required = false) String transferOfRightsNotifiedOn,
            @RequestParam(name = "rightsTransferredAt18On", required = false) String rightsTransferredAt18On,
            @RequestParam(name = "courtGuardianshipOnFile", required = false) String courtGuardianshipOnFile,
            HttpServletRequest request,
            HttpServletResponse response) {
        web.noStore(response);
        long actor = SpedWeb.actor(request);
        DataSource ds = web.ds();
        requireStudioPlan(ds, actor, studentId, planId);

        SupportPlanSections current = planService.getPlanSections(ds, actor, studentId, planId);

        boolean hasMetadata = SpedWeb.clean(metadataFormPresent) != null
                || effectiveOn != null
                || annualReviewDueOn != null
                || reevalDueOn != null
                || caseManagerUserId != null;
        if (hasMetadata) {
            SupportPlan currentPlan = planService.getPlan(ds, actor, studentId, planId);
            planService.updatePlanMetadata(
                    ds,
                    actor,
                    studentId,
                    planId,
                    new UpdatePlanMetadataCommand(
                            effectiveOn != null ? SpedWeb.parseDateOrNull(effectiveOn) : currentPlan.effectiveOn(),
                            annualReviewDueOn != null
                                    ? SpedWeb.parseDateOrNull(annualReviewDueOn)
                                    : currentPlan.annualReviewDueOn(),
                            reevalDueOn != null ? SpedWeb.parseDateOrNull(reevalDueOn) : currentPlan.reevalDueOn(),
                            caseManagerUserId != null
                                    ? SpedWeb.parseLongOrNull(caseManagerUserId)
                                    : currentPlan.caseManagerUserId(),
                            meetingHeldOn != null
                                    ? SpedWeb.parseDateOrNull(meetingHeldOn)
                                    : current.meetingHeldOn(),
                            initialIepDate != null
                                    ? SpedWeb.parseDateOrNull(initialIepDate)
                                    : current.initialIepDate()));
        }

        boolean hasEligibilityCheckboxes = SpedWeb.clean(eligibilityFormPresent) != null;
        boolean hasFactorsCheckboxes = SpedWeb.clean(factorsFormPresent) != null;
        boolean hasTransitionForm = SpedWeb.clean(transitionFormPresent) != null;

        String resolvedPrimaryDis = primaryDisabilityCode != null
                ? SpedWeb.clean(primaryDisabilityCode)
                : current.primaryDisabilityCode();
        List<String> resolvedSecDis = (hasEligibilityCheckboxes || secondaryDisabilityCodes != null)
                ? normalizeSecondaryCodes(secondaryDisabilityCodes)
                : current.secondaryDisabilityCodes();
        String resolvedLreCode = lreCode != null
                ? SpedWeb.clean(lreCode)
                : current.lreCode();
        BigDecimal resolvedLrePct = lreGenEdPct != null
                ? SpedWeb.parseBigDecimalOrNull(lreGenEdPct)
                : current.lreGenEdPct();
        String resolvedProgramCode = primaryProgramServiceCode != null
                ? SpedWeb.clean(primaryProgramServiceCode)
                : current.primaryProgramServiceCode();
        String resolvedConsentStatus = parentConsentStatus != null
                ? SpedWeb.clean(parentConsentStatus)
                : current.parentConsentStatus();
        LocalDate resolvedMeetingHeld = meetingHeldOn != null
                ? SpedWeb.parseDateOrNull(meetingHeldOn)
                : current.meetingHeldOn();
        LocalDate resolvedInitialIep = initialIepDate != null
                ? SpedWeb.parseDateOrNull(initialIepDate)
                : current.initialIepDate();

        String resolvedPlaafpAcademic = plaafpAcademic != null
                ? SpedWeb.clean(plaafpAcademic)
                : current.plaafpAcademic();
        String resolvedPlaafpFunctional = plaafpFunctional != null
                ? SpedWeb.clean(plaafpFunctional)
                : current.plaafpFunctional();
        String resolvedPlaafpStrengths = plaafpStudentStrengths != null
                ? SpedWeb.clean(plaafpStudentStrengths)
                : current.plaafpStudentStrengths();
        String resolvedPlaafpParent = plaafpParentInput != null
                ? SpedWeb.clean(plaafpParentInput)
                : current.plaafpParentInput();

        String resolvedSpecialFactorsJson = current.specialFactorsJson();
        if (hasFactorsCheckboxes
                || sfBehavior != null
                || sfLimitedEnglish != null
                || sfBlindVisual != null
                || sfCommunication != null
                || sfDeafHardOfHearing != null
                || sfAssistiveTech != null) {
            SpecialFactorsPayload payload = new SpecialFactorsPayload(
                    SpedWeb.ticked(sfBehavior),
                    sfBehaviorNotes,
                    SpedWeb.ticked(sfLimitedEnglish),
                    sfLimitedEnglishNotes,
                    SpedWeb.ticked(sfBlindVisual),
                    sfBlindVisualNotes,
                    SpedWeb.ticked(sfCommunication),
                    sfCommunicationNotes,
                    SpedWeb.ticked(sfDeafHardOfHearing),
                    sfDeafHardOfHearingNotes,
                    SpedWeb.ticked(sfAssistiveTech),
                    sfAssistiveTechNotes);
            resolvedSpecialFactorsJson = payload
                    .mergePreservingLegacyFrom(current.specialFactorsJson())
                    .toJson();
        } else if (SpedWeb.clean(specialFactorsJson) != null) {
            resolvedSpecialFactorsJson = SpedWeb.clean(specialFactorsJson);
        }

        String resolvedAssessmentPathway = stateAssessmentPathway != null
                ? SpedWeb.clean(stateAssessmentPathway)
                : current.stateAssessmentPathway();

        String resolvedSuppAidsJson = current.supplementaryAidsJson();
        if (supplementaryAidsText != null) {
            resolvedSuppAidsJson = linesToJsonArray(supplementaryAidsText);
        } else if (SpedWeb.clean(supplementaryAidsJson) != null) {
            resolvedSuppAidsJson = SpedWeb.clean(supplementaryAidsJson);
        }

        Boolean parsedEsy = SpedWeb.parseOptionalBoolean(esyRequired, esyRequiredPresent);
        Boolean resolvedEsyReq = parsedEsy != null ? parsedEsy : current.esyRequired();
        String resolvedEsyRationale = esyRationale != null
                ? SpedWeb.clean(esyRationale)
                : current.esyRationale();
        Boolean parsedTransport = SpedWeb.parseOptionalBoolean(
                specializedTransportationRequired, specializedTransportationPresent);
        Boolean resolvedTransportReq = parsedTransport != null
                ? parsedTransport
                : current.specializedTransportationRequired();
        Boolean parsedTransition = SpedWeb.parseOptionalBoolean(transitionRequired, transitionRequiredPresent);
        Boolean resolvedTransitionReq = parsedTransition != null
                ? parsedTransition
                : current.transitionRequired();
        LocalDate resolvedTorDate = transferOfRightsNotifiedOn != null
                ? SpedWeb.parseDateOrNull(transferOfRightsNotifiedOn)
                : current.transferOfRightsNotifiedOn();

        planService.updatePlanSections(
                ds,
                actor,
                studentId,
                planId,
                new UpdatePlanSectionsCommand(
                        current.schoolYearId(),
                        current.programReferralId(),
                        current.eligibilityEvaluationId(),
                        current.supersedesPlanId(),
                        resolvedPrimaryDis,
                        resolvedSecDis,
                        resolvedLreCode,
                        resolvedLrePct,
                        resolvedEsyReq,
                        resolvedEsyRationale,
                        resolvedTransportReq,
                        resolvedPlaafpAcademic,
                        resolvedPlaafpFunctional,
                        resolvedPlaafpParent,
                        resolvedPlaafpStrengths,
                        resolvedSpecialFactorsJson,
                        resolvedSuppAidsJson,
                        resolvedAssessmentPathway,
                        resolvedTransitionReq,
                        resolvedTorDate,
                        resolvedMeetingHeld,
                        resolvedInitialIep,
                        resolvedProgramCode,
                        current.exitReasonCode(),
                        current.exitedOn(),
                        resolvedConsentStatus));

        boolean hasTransitionDetail = hasTransitionForm
                || SpedWeb.clean(postsecondaryEducationGoal) != null
                || SpedWeb.clean(postsecondaryEmploymentGoal) != null
                || SpedWeb.clean(independentLivingGoal) != null
                || SpedWeb.clean(courseOfStudySummary) != null
                || SpedWeb.clean(transitionAssessmentsText) != null
                || SpedWeb.clean(agencyLinkagesText) != null
                || SpedWeb.ticked(transferOfRightsAge17Notified)
                || SpedWeb.ticked(courtGuardianshipOnFile)
                || SpedWeb.parseDateOrNull(rightsTransferredAt18On) != null;
        if (hasTransitionDetail) {
            planService.upsertTransitionPlan(
                    ds,
                    actor,
                    studentId,
                    planId,
                    new UpsertTransitionPlanCommand(
                            SpedWeb.clean(postsecondaryEducationGoal),
                            SpedWeb.clean(postsecondaryEmploymentGoal),
                            SpedWeb.clean(independentLivingGoal),
                            transitionAssessmentsText != null ? linesToJsonArray(transitionAssessmentsText) : "[]",
                            SpedWeb.clean(courseOfStudySummary),
                            null,
                            agencyLinkagesText != null ? linesToJsonArray(agencyLinkagesText) : "[]",
                            SpedWeb.ticked(agencyInviteConsentObtained),
                            SpedWeb.ticked(transferOfRightsAge17Notified),
                            resolvedTorDate,
                            SpedWeb.parseDateOrNull(rightsTransferredAt18On),
                            SpedWeb.ticked(courtGuardianshipOnFile)));
        }

        return studioResponse(request, studentId, planId, section, mode, "Section saved.", false);
    }

    // ---- POST: Section 504 Major Life Activities ------------------------------------------------------

    @PostMapping("/students/{studentId}/sped/plans/{planId}/write/major-life-activities")
    @AuditsStudentAccess(action = "sped_iep_studio")
    public Object saveMajorLifeActivities(
            @PathVariable("studentId") long studentId,
            @PathVariable("planId") long planId,
            @RequestParam(name = "majorLifeActivities", required = false) List<String> majorLifeActivities,
            @RequestParam(name = "customMajorLifeActivity", required = false) String customMajorLifeActivity,
            @RequestParam(name = "section", required = false, defaultValue = "eligibility") String section,
            @RequestParam(name = "mode", required = false) String mode,
            HttpServletRequest request,
            HttpServletResponse response) {
        web.noStore(response);
        long actor = SpedWeb.actor(request);
        DataSource ds = web.ds();
        requireStudioPlan(ds, actor, studentId, planId);

        Set<String> merged = new LinkedHashSet<>();
        if (majorLifeActivities != null) {
            for (String item : majorLifeActivities) {
                if (item != null && !item.isBlank()) {
                    merged.add(item.trim());
                }
            }
        }
        String custom = SpedWeb.clean(customMajorLifeActivity);
        if (custom != null) {
            for (String part : custom.split(",")) {
                if (!part.isBlank()) {
                    merged.add(part.trim());
                }
            }
        }
        planService.updateMajorLifeActivities(ds, actor, studentId, planId, List.copyOf(merged));
        return studioResponse(
                request, studentId, planId, section, mode, "Section 504 major life activities saved.", false);
    }

    // ---- POST: Annual Goals (Add, Update, Deactivate) -------------------------------------------------

    @PostMapping("/students/{studentId}/sped/plans/{planId}/write/goals/add")
    @AuditsStudentAccess(action = "sped_iep_studio")
    public Object addGoal(
            @PathVariable("studentId") long studentId,
            @PathVariable("planId") long planId,
            @RequestParam(name = "domain") String domain,
            @RequestParam(name = "goalText") String goalText,
            @RequestParam(name = "baseline", required = false) String baseline,
            @RequestParam(name = "targetCriteria", required = false) String targetCriteria,
            @RequestParam(name = "progressStatus", required = false) String progressStatus,
            @RequestParam(name = "targetDate", required = false) String targetDate,
            @RequestParam(name = "evaluationMethod", required = false) String evaluationMethod,
            @RequestParam(name = "progressReportingSchedule", required = false) String progressReportingSchedule,
            @RequestParam(name = "standardCode", required = false) String standardCode,
            @RequestParam(name = "responsibleRole", required = false) String responsibleRole,
            @RequestParam(name = "mode", required = false) String mode,
            HttpServletRequest request,
            HttpServletResponse response) {
        web.noStore(response);
        long actor = SpedWeb.actor(request);
        DataSource ds = web.ds();
        requireStudioPlan(ds, actor, studentId, planId);

        planService.addGoalWithDetails(
                ds,
                actor,
                studentId,
                new AddExtendedGoalCommand(
                        planId,
                        null,
                        domain,
                        goalText,
                        SpedWeb.clean(baseline),
                        SpedWeb.clean(targetCriteria),
                        SpedWeb.clean(progressStatus),
                        SpedWeb.parseDateOrNull(targetDate),
                        null,
                        SpedWeb.clean(standardCode),
                        SpedWeb.clean(evaluationMethod),
                        SpedWeb.clean(progressReportingSchedule),
                        SpedWeb.clean(responsibleRole),
                        0));

        return studioResponse(request, studentId, planId, "goals", mode, "Annual goal added.", true);
    }

    @PostMapping("/students/{studentId}/sped/plans/{planId}/write/goals/{goalId}/update")
    @AuditsStudentAccess(action = "sped_iep_studio")
    public Object updateGoal(
            @PathVariable("studentId") long studentId,
            @PathVariable("planId") long planId,
            @PathVariable("goalId") long goalId,
            @RequestParam(name = "domain") String domain,
            @RequestParam(name = "goalText") String goalText,
            @RequestParam(name = "baseline", required = false) String baseline,
            @RequestParam(name = "targetCriteria", required = false) String targetCriteria,
            @RequestParam(name = "progressStatus", required = false) String progressStatus,
            @RequestParam(name = "targetDate", required = false) String targetDate,
            @RequestParam(name = "evaluationMethod", required = false) String evaluationMethod,
            @RequestParam(name = "progressReportingSchedule", required = false) String progressReportingSchedule,
            @RequestParam(name = "standardCode", required = false) String standardCode,
            @RequestParam(name = "responsibleRole", required = false) String responsibleRole,
            @RequestParam(name = "mode", required = false) String mode,
            HttpServletRequest request,
            HttpServletResponse response) {
        web.noStore(response);
        long actor = SpedWeb.actor(request);
        DataSource ds = web.ds();
        requireStudioPlan(ds, actor, studentId, planId);

        planService.updateGoal(
                ds,
                actor,
                studentId,
                planId,
                goalId,
                new UpdatePlanGoalCommand(
                        null,
                        domain,
                        goalText,
                        SpedWeb.clean(baseline),
                        SpedWeb.clean(targetCriteria),
                        SpedWeb.clean(progressStatus),
                        SpedWeb.parseDateOrNull(targetDate),
                        SpedWeb.clean(standardCode),
                        SpedWeb.clean(evaluationMethod),
                        SpedWeb.clean(progressReportingSchedule),
                        SpedWeb.clean(responsibleRole),
                        null));

        return studioResponse(request, studentId, planId, "goals", mode, "Annual goal updated.", true);
    }

    @PostMapping("/students/{studentId}/sped/plans/{planId}/write/goals/{goalId}/deactivate")
    @AuditsStudentAccess(action = "sped_iep_studio")
    public Object deactivateGoal(
            @PathVariable("studentId") long studentId,
            @PathVariable("planId") long planId,
            @PathVariable("goalId") long goalId,
            @RequestParam(name = "mode", required = false) String mode,
            HttpServletRequest request,
            HttpServletResponse response) {
        web.noStore(response);
        long actor = SpedWeb.actor(request);
        DataSource ds = web.ds();
        requireStudioPlan(ds, actor, studentId, planId);

        planService.deactivateGoal(ds, actor, studentId, planId, goalId);
        return studioResponse(request, studentId, planId, "goals", mode, "Annual goal removed from active plan.", true);
    }

    // ---- POST: Short-Term Goal Benchmarks (Per-Goal Add, Update, Delete) ------------------------------

    @PostMapping("/students/{studentId}/sped/plans/{planId}/write/goals/{goalId}/benchmarks/add")
    @AuditsStudentAccess(action = "sped_iep_studio")
    public Object addGoalBenchmark(
            @PathVariable("studentId") long studentId,
            @PathVariable("planId") long planId,
            @PathVariable("goalId") long goalId,
            @RequestParam(name = "sequenceNumber", required = false, defaultValue = "1") String sequenceNumber,
            @RequestParam(name = "benchmarkText") String benchmarkText,
            @RequestParam(name = "targetCriteria", required = false) String targetCriteria,
            @RequestParam(name = "targetDate", required = false) String targetDate,
            @RequestParam(name = "status", required = false) String status,
            @RequestParam(name = "mode", required = false) String mode,
            HttpServletRequest request,
            HttpServletResponse response) {
        web.noStore(response);
        long actor = SpedWeb.actor(request);
        DataSource ds = web.ds();
        requireStudioPlan(ds, actor, studentId, planId);

        planService.addGoalBenchmark(
                ds,
                actor,
                studentId,
                planId,
                goalId,
                new AddPlanGoalBenchmarkCommand(
                        SpedWeb.parseIntOrDefault(sequenceNumber, 1),
                        benchmarkText,
                        SpedWeb.clean(targetCriteria),
                        SpedWeb.parseDateOrNull(targetDate),
                        SpedWeb.clean(status)));

        return studioResponse(request, studentId, planId, "goals", mode, "Short-term benchmark added.", true);
    }

    @PostMapping("/students/{studentId}/sped/plans/{planId}/write/goals/{goalId}/benchmarks/{benchmarkId}/update")
    @AuditsStudentAccess(action = "sped_iep_studio")
    public Object updateGoalBenchmark(
            @PathVariable("studentId") long studentId,
            @PathVariable("planId") long planId,
            @PathVariable("goalId") long goalId,
            @PathVariable("benchmarkId") long benchmarkId,
            @RequestParam(name = "sequenceNumber", required = false, defaultValue = "1") String sequenceNumber,
            @RequestParam(name = "benchmarkText") String benchmarkText,
            @RequestParam(name = "targetCriteria", required = false) String targetCriteria,
            @RequestParam(name = "targetDate", required = false) String targetDate,
            @RequestParam(name = "status", required = false) String status,
            @RequestParam(name = "mode", required = false) String mode,
            HttpServletRequest request,
            HttpServletResponse response) {
        web.noStore(response);
        long actor = SpedWeb.actor(request);
        DataSource ds = web.ds();
        requireStudioPlan(ds, actor, studentId, planId);

        planService.updateGoalBenchmark(
                ds,
                actor,
                studentId,
                planId,
                goalId,
                benchmarkId,
                new UpdatePlanGoalBenchmarkCommand(
                        SpedWeb.parseIntOrDefault(sequenceNumber, 1),
                        benchmarkText,
                        SpedWeb.clean(targetCriteria),
                        SpedWeb.parseDateOrNull(targetDate),
                        SpedWeb.clean(status)));

        return studioResponse(request, studentId, planId, "goals", mode, "Benchmark updated.", true);
    }

    @PostMapping("/students/{studentId}/sped/plans/{planId}/write/goals/{goalId}/benchmarks/{benchmarkId}/delete")
    @AuditsStudentAccess(action = "sped_iep_studio")
    public Object deleteGoalBenchmark(
            @PathVariable("studentId") long studentId,
            @PathVariable("planId") long planId,
            @PathVariable("goalId") long goalId,
            @PathVariable("benchmarkId") long benchmarkId,
            @RequestParam(name = "mode", required = false) String mode,
            HttpServletRequest request,
            HttpServletResponse response) {
        web.noStore(response);
        long actor = SpedWeb.actor(request);
        DataSource ds = web.ds();
        requireStudioPlan(ds, actor, studentId, planId);

        planService.deleteGoalBenchmark(ds, actor, studentId, planId, goalId, benchmarkId);
        return studioResponse(request, studentId, planId, "goals", mode, "Benchmark removed.", true);
    }

    // ---- POST: Accommodations (Add, Update, Deactivate) -----------------------------------------------

    @PostMapping("/students/{studentId}/sped/plans/{planId}/write/accommodations/add")
    @AuditsStudentAccess(action = "sped_iep_studio")
    public Object addAccommodation(
            @PathVariable("studentId") long studentId,
            @PathVariable("planId") long planId,
            @RequestParam(name = "category") String category,
            @RequestParam(name = "description") String description,
            @RequestParam(name = "accommodationScope", required = false, defaultValue = "classroom")
                    String accommodationScope,
            @RequestParam(name = "appliesToHostSchools", required = false) String appliesToHostSchools,
            @RequestParam(name = "modification", required = false) String modification,
            @RequestParam(name = "frequencyOrCondition", required = false) String frequencyOrCondition,
            @RequestParam(name = "mode", required = false) String mode,
            HttpServletRequest request,
            HttpServletResponse response) {
        web.noStore(response);
        long actor = SpedWeb.actor(request);
        DataSource ds = web.ds();
        requireStudioPlan(ds, actor, studentId, planId);

        planService.addAccommodationWithDetails(
                ds,
                actor,
                studentId,
                new AddExtendedAccommodationCommand(
                        planId,
                        category,
                        description,
                        SpedWeb.ticked(appliesToHostSchools),
                        0,
                        SpedWeb.clean(accommodationScope),
                        null,
                        null,
                        SpedWeb.ticked(modification),
                        SpedWeb.clean(frequencyOrCondition)));

        return studioResponse(request, studentId, planId, "accommodations", mode, "Accommodation added.", true);
    }

    @PostMapping("/students/{studentId}/sped/plans/{planId}/write/accommodations/{accommodationId}/update")
    @AuditsStudentAccess(action = "sped_iep_studio")
    public Object updateAccommodation(
            @PathVariable("studentId") long studentId,
            @PathVariable("planId") long planId,
            @PathVariable("accommodationId") long accommodationId,
            @RequestParam(name = "category") String category,
            @RequestParam(name = "description") String description,
            @RequestParam(name = "accommodationScope", required = false) String accommodationScope,
            @RequestParam(name = "appliesToHostSchools", required = false) String appliesToHostSchools,
            @RequestParam(name = "modification", required = false) String modification,
            @RequestParam(name = "frequencyOrCondition", required = false) String frequencyOrCondition,
            @RequestParam(name = "sortOrder", required = false) String sortOrder,
            @RequestParam(name = "mode", required = false) String mode,
            HttpServletRequest request,
            HttpServletResponse response) {
        web.noStore(response);
        long actor = SpedWeb.actor(request);
        DataSource ds = web.ds();
        requireStudioPlan(ds, actor, studentId, planId);

        planService.updateAccommodation(
                ds,
                actor,
                studentId,
                planId,
                accommodationId,
                new UpdatePlanAccommodationCommand(
                        category,
                        description,
                        SpedWeb.ticked(appliesToHostSchools),
                        SpedWeb.parseIntegerOrNull(sortOrder),
                        SpedWeb.clean(accommodationScope),
                        null,
                        null,
                        SpedWeb.ticked(modification),
                        SpedWeb.clean(frequencyOrCondition)));

        return studioResponse(request, studentId, planId, "accommodations", mode, "Accommodation updated.", true);
    }

    @PostMapping("/students/{studentId}/sped/plans/{planId}/write/accommodations/{accommodationId}/deactivate")
    @AuditsStudentAccess(action = "sped_iep_studio")
    public Object deactivateAccommodation(
            @PathVariable("studentId") long studentId,
            @PathVariable("planId") long planId,
            @PathVariable("accommodationId") long accommodationId,
            @RequestParam(name = "mode", required = false) String mode,
            HttpServletRequest request,
            HttpServletResponse response) {
        web.noStore(response);
        long actor = SpedWeb.actor(request);
        DataSource ds = web.ds();
        requireStudioPlan(ds, actor, studentId, planId);

        planService.deactivateAccommodation(ds, actor, studentId, planId, accommodationId);
        return studioResponse(request, studentId, planId, "accommodations", mode, "Accommodation removed.", true);
    }

    // ---- POST: Related Services (Add, Update, Deactivate) ---------------------------------------------

    @PostMapping("/students/{studentId}/sped/plans/{planId}/write/services/add")
    @AuditsStudentAccess(action = "sped_iep_studio")
    public Object addService(
            @PathVariable("studentId") long studentId,
            @PathVariable("planId") long planId,
            @RequestParam(name = "serviceType") String serviceType,
            @RequestParam(name = "providerRole", required = false) String providerRole,
            @RequestParam(name = "minutesPerPeriod") String minutesPerPeriod,
            @RequestParam(name = "frequencyUnit") String frequencyUnit,
            @RequestParam(name = "setting", required = false) String setting,
            @RequestParam(name = "mode", required = false) String mode,
            HttpServletRequest request,
            HttpServletResponse response) {
        web.noStore(response);
        long actor = SpedWeb.actor(request);
        DataSource ds = web.ds();
        requireStudioPlan(ds, actor, studentId, planId);

        BigDecimal minutes = SpedWeb.parseBigDecimalOrNull(minutesPerPeriod);
        if (minutes == null) {
            throw new SpedValidationException("Minutes per period must be a valid decimal number.");
        }
        planService.addServiceLog(
                ds,
                actor,
                studentId,
                new AddPlanServiceLogCommand(
                        planId,
                        serviceType,
                        SpedWeb.clean(providerRole),
                        minutes,
                        frequencyUnit,
                        SpedWeb.clean(setting)));

        return studioResponse(request, studentId, planId, "services", mode, "Related service added.", true);
    }

    @PostMapping("/students/{studentId}/sped/plans/{planId}/write/services/{serviceLogId}/update")
    @AuditsStudentAccess(action = "sped_iep_studio")
    public Object updateService(
            @PathVariable("studentId") long studentId,
            @PathVariable("planId") long planId,
            @PathVariable("serviceLogId") long serviceLogId,
            @RequestParam(name = "serviceType") String serviceType,
            @RequestParam(name = "providerRole", required = false) String providerRole,
            @RequestParam(name = "minutesPerPeriod") String minutesPerPeriod,
            @RequestParam(name = "frequencyUnit") String frequencyUnit,
            @RequestParam(name = "setting", required = false) String setting,
            @RequestParam(name = "mode", required = false) String mode,
            HttpServletRequest request,
            HttpServletResponse response) {
        web.noStore(response);
        long actor = SpedWeb.actor(request);
        DataSource ds = web.ds();
        requireStudioPlan(ds, actor, studentId, planId);

        BigDecimal minutes = SpedWeb.parseBigDecimalOrNull(minutesPerPeriod);
        if (minutes == null) {
            throw new SpedValidationException("Minutes per period must be a valid decimal number.");
        }
        planService.updateServiceLog(
                ds,
                actor,
                studentId,
                planId,
                serviceLogId,
                new UpdatePlanServiceLogCommand(
                        serviceType,
                        SpedWeb.clean(providerRole),
                        minutes,
                        frequencyUnit,
                        SpedWeb.clean(setting)));

        return studioResponse(request, studentId, planId, "services", mode, "Related service updated.", true);
    }

    @PostMapping("/students/{studentId}/sped/plans/{planId}/write/services/{serviceLogId}/deactivate")
    @AuditsStudentAccess(action = "sped_iep_studio")
    public Object deactivateService(
            @PathVariable("studentId") long studentId,
            @PathVariable("planId") long planId,
            @PathVariable("serviceLogId") long serviceLogId,
            @RequestParam(name = "mode", required = false) String mode,
            HttpServletRequest request,
            HttpServletResponse response) {
        web.noStore(response);
        long actor = SpedWeb.actor(request);
        DataSource ds = web.ds();
        requireStudioPlan(ds, actor, studentId, planId);

        planService.deactivateServiceLog(ds, actor, studentId, planId, serviceLogId);
        return studioResponse(request, studentId, planId, "services", mode, "Related service removed.", true);
    }

    // ---- POST: IEP / 504 Team Members (Add, Update, Remove) -------------------------------------------

    @PostMapping("/students/{studentId}/sped/plans/{planId}/write/team/add")
    @AuditsStudentAccess(action = "sped_iep_studio")
    public Object addTeamMember(
            @PathVariable("studentId") long studentId,
            @PathVariable("planId") long planId,
            @RequestParam(name = "userId", required = false) String userId,
            @RequestParam(name = "externalName", required = false) String externalName,
            @RequestParam(name = "roleLabel") String roleLabel,
            @RequestParam(name = "attendedOn", required = false) String attendedOn,
            @RequestParam(name = "ideaRequiredRole", required = false) String ideaRequiredRole,
            @RequestParam(name = "attendanceStatus", required = false) String attendanceStatus,
            @RequestParam(name = "mode", required = false) String mode,
            HttpServletRequest request,
            HttpServletResponse response) {
        web.noStore(response);
        long actor = SpedWeb.actor(request);
        DataSource ds = web.ds();
        requireStudioPlan(ds, actor, studentId, planId);

        planService.addTeamMember(
                ds,
                actor,
                studentId,
                planId,
                new AddPlanTeamMemberCommand(
                        SpedWeb.parseLongOrNull(userId),
                        SpedWeb.clean(externalName),
                        roleLabel,
                        SpedWeb.parseDateOrNull(attendedOn),
                        SpedWeb.clean(ideaRequiredRole),
                        SpedWeb.clean(attendanceStatus)));

        return studioResponse(request, studentId, planId, "wrapup", mode, "Team member added.", true);
    }

    @PostMapping("/students/{studentId}/sped/plans/{planId}/write/team/{memberId}/update")
    @AuditsStudentAccess(action = "sped_iep_studio")
    public Object updateTeamMember(
            @PathVariable("studentId") long studentId,
            @PathVariable("planId") long planId,
            @PathVariable("memberId") long memberId,
            @RequestParam(name = "userId", required = false) String userId,
            @RequestParam(name = "externalName", required = false) String externalName,
            @RequestParam(name = "roleLabel") String roleLabel,
            @RequestParam(name = "attendedOn", required = false) String attendedOn,
            @RequestParam(name = "ideaRequiredRole", required = false) String ideaRequiredRole,
            @RequestParam(name = "attendanceStatus", required = false) String attendanceStatus,
            @RequestParam(name = "mode", required = false) String mode,
            HttpServletRequest request,
            HttpServletResponse response) {
        web.noStore(response);
        long actor = SpedWeb.actor(request);
        DataSource ds = web.ds();
        requireStudioPlan(ds, actor, studentId, planId);

        planService.updateTeamMember(
                ds,
                actor,
                studentId,
                planId,
                memberId,
                new UpdatePlanTeamMemberCommand(
                        SpedWeb.parseLongOrNull(userId),
                        SpedWeb.clean(externalName),
                        roleLabel,
                        SpedWeb.parseDateOrNull(attendedOn),
                        SpedWeb.clean(ideaRequiredRole),
                        SpedWeb.clean(attendanceStatus)));

        return studioResponse(request, studentId, planId, "wrapup", mode, "Team member updated.", true);
    }

    @PostMapping("/students/{studentId}/sped/plans/{planId}/write/team/{memberId}/remove")
    @AuditsStudentAccess(action = "sped_iep_studio")
    public Object removeTeamMember(
            @PathVariable("studentId") long studentId,
            @PathVariable("planId") long planId,
            @PathVariable("memberId") long memberId,
            @RequestParam(name = "mode", required = false) String mode,
            HttpServletRequest request,
            HttpServletResponse response) {
        web.noStore(response);
        long actor = SpedWeb.actor(request);
        DataSource ds = web.ds();
        requireStudioPlan(ds, actor, studentId, planId);

        planService.removeTeamMember(ds, actor, studentId, planId, memberId);
        return studioResponse(request, studentId, planId, "wrapup", mode, "Team member removed.", true);
    }

    // ---- Authorization & Response Helpers -------------------------------------------------------------

    private SupportPlan requireStudioPlan(DataSource ds, long actor, long studentId, long planId) {
        SpedAccessDecision decision =
                accessService.requirePlanTier(ds, actor, studentId, planId, SpedAccessTier.FULL_PLAN);
        SupportPlan plan = planService.getPlan(ds, actor, studentId, planId);
        if (!decision.canManagePlanType(plan.planType())) {
            throw new SpedAccessDeniedException(
                    "User " + actor + " lacks manage permission for " + plan.planType() + " plan " + planId);
        }
        return plan;
    }

    private Object studioResponse(
            HttpServletRequest request,
            long studentId,
            long planId,
            String section,
            String mode,
            String message,
            boolean reload) {
        String target = SpedWeb.planRedirectTarget(studentId, planId, "studio", section, mode);
        if (wantsJson(request)) {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("ok", true);
            body.put("message", message);
            body.put("reload", reload);
            body.put("redirectUrl", request.getContextPath() + target);
            return ResponseEntity.ok()
                    .contentType(MediaType.APPLICATION_JSON)
                    .header(HttpHeaders.CACHE_CONTROL, "private, no-store")
                    .header(HttpHeaders.VARY, "Cookie")
                    .header("X-Content-Type-Options", "nosniff")
                    .body(body);
        }
        SpedWeb.flashNotice(request, SpedWeb.NoticePage.STUDENT, message);
        return web.redirect(target);
    }

    private static ResponseEntity<Map<String, Object>> jsonError(HttpStatus status, String message) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("ok", false);
        body.put("error", message);
        return ResponseEntity.status(status)
                .contentType(MediaType.APPLICATION_JSON)
                .header(HttpHeaders.CACHE_CONTROL, "private, no-store")
                .header(HttpHeaders.VARY, "Cookie")
                .header("X-Content-Type-Options", "nosniff")
                .body(body);
    }

    private static boolean wantsJson(HttpServletRequest request) {
        String accept = request.getHeader(HttpHeaders.ACCEPT);
        return accept != null && accept.toLowerCase(Locale.ROOT).contains("application/json");
    }

    // ---- Non-Tier-3 Student Context Loader ------------------------------------------------------------

    private StudentSpedContext loadStudentContext(
            DataSource ds,
            long actor,
            long studentId,
            long planId,
            List<SpedBehaviorPlan> behaviorPlans,
            boolean meetingMode) {
        // 1. Parent-Safe Context (always available, NEVER queries Tier 3 notes or sealed psych reports)
        List<SpedEvaluation> evaluations = List.of();
        if (referralEvaluationService != null && accessService.canManageEvaluations(ds, actor)) {
            try {
                evaluations = referralEvaluationService.listEvaluations(ds, actor, "all", null).stream()
                        .filter(e -> e.studentId() == studentId)
                        .toList();
            } catch (SpedAccessDeniedException ignored) {
                evaluations = List.of();
            }
        }

        List<CourseSnapshot> courses = loadCourseSnapshot(ds, studentId);
        AttendanceSnapshot attendance = loadAttendanceSnapshot(ds, studentId);

        List<GoalProgressReport> goalProgressReports = List.of();
        if (goalProgressService != null) {
            try {
                goalProgressReports = goalProgressService.listProgressReportsForPlan(ds, actor, studentId, planId);
            } catch (SpedAccessDeniedException ignored) {
                goalProgressReports = List.of();
            }
        }

        ReadOnlyElSummary elSummary = null;
        if (multiService != null) {
            try {
                elSummary = multiService.getReadOnlyElSummaryForSped(ds, actor, studentId).orElse(null);
            } catch (SpedAccessDeniedException ignored) {
                elSummary = null;
            }
        }

        // 2. Staff-Only Compliance Context — STRICTLY omitted when meetingMode == true!
        if (meetingMode) {
            return new StudentSpedContext(
                    evaluations,
                    courses,
                    attendance,
                    goalProgressReports,
                    behaviorPlans,
                    elSummary,
                    List.of(),
                    List.of(),
                    null);
        }

        List<ComplianceDeadlineItem> staffDeadlines = List.of();
        if (referralEvaluationService != null) {
            try {
                ComplianceDashboardSummary dash =
                        referralEvaluationService.loadComplianceDashboard(ds, actor, null, null);
                staffDeadlines = dash.items().stream()
                        .filter(i -> i.studentId() == studentId)
                        .toList();
            } catch (SpedAccessDeniedException ignored) {
                staffDeadlines = List.of();
            }
        }

        List<ServiceComplianceRow> staffServiceCompliance = List.of();
        if (serviceDeliveryService != null) {
            try {
                ServiceComplianceDashboard svcDash =
                        serviceDeliveryService.loadComplianceDashboard(ds, actor, null, null, null, null);
                staffServiceCompliance = svcDash.rows().stream()
                        .filter(r -> r.supportPlanId() == planId)
                        .toList();
            } catch (SpedAccessDeniedException ignored) {
                staffServiceCompliance = List.of();
            }
        }

        PlanReceiptAuditRow staffReceiptAudit = null;
        if (receiptService != null) {
            try {
                AccommodationReceiptAuditMatrix matrix =
                        receiptService.loadComplianceAuditMatrix(ds, actor, null, null);
                staffReceiptAudit = matrix.plans().stream()
                        .filter(p -> p.supportPlanId() == planId)
                        .findFirst()
                        .orElse(null);
            } catch (SpedAccessDeniedException ignored) {
                staffReceiptAudit = null;
            }
        }

        return new StudentSpedContext(
                evaluations,
                courses,
                attendance,
                goalProgressReports,
                behaviorPlans,
                elSummary,
                staffDeadlines,
                staffServiceCompliance,
                staffReceiptAudit);
    }

    private List<SpedBehaviorPlan> loadBehaviorPlans(DataSource ds, long actor, long studentId, long planId) {
        if (behaviorMdrService == null) {
            return List.of();
        }
        try {
            return behaviorMdrService.listBehaviorPlansForPlan(ds, actor, studentId, planId);
        } catch (SpedAccessDeniedException ignored) {
            return List.of();
        }
    }

    private static List<CourseSnapshot> loadCourseSnapshot(DataSource ds, long studentId) {
        try {
            return JdbcClient.create(ds)
                    .sql("""
                            SELECT TOP 12
                                   c.course_code,
                                   c.title AS course_title,
                                   s.section_number,
                                   (SELECT STRING_AGG(u.display_name, N', ')
                                    FROM dbo.section_teachers st
                                    JOIN dbo.users u ON u.id = st.user_id
                                    WHERE st.section_id = s.id AND st.active = 1) AS teacher_names
                            FROM dbo.student_schedules ss
                            JOIN dbo.sections s ON s.id = ss.section_id AND s.active = 1
                            JOIN dbo.courses c ON c.id = s.course_id
                            WHERE ss.student_id = ?
                              AND ss.status = N'active'
                            ORDER BY c.course_code ASC, s.section_number ASC
                            """)
                    .param(studentId)
                    .query((rs, n) -> new CourseSnapshot(
                            rs.getString("course_code"),
                            rs.getString("course_title"),
                            rs.getString("section_number"),
                            rs.getString("teacher_names")))
                    .list();
        } catch (RuntimeException ignored) {
            return List.of();
        }
    }

    private static AttendanceSnapshot loadAttendanceSnapshot(DataSource ds, long studentId) {
        try {
            return JdbcClient.create(ds)
                    .sql("""
                            SELECT COUNT(*) AS total_days,
                                   SUM(CASE WHEN LOWER(da.daily_status) LIKE N'present%' THEN 1 ELSE 0 END) AS present_days,
                                   SUM(CASE WHEN LOWER(da.daily_status) LIKE N'%absent%' THEN 1 ELSE 0 END) AS absent_days,
                                   SUM(CASE WHEN LOWER(da.daily_status) LIKE N'%tardy%' THEN 1 ELSE 0 END) AS tardy_days
                            FROM dbo.daily_attendances da
                            WHERE da.student_id = ?
                            """)
                    .param(studentId)
                    .query((rs, n) -> new AttendanceSnapshot(
                            rs.getInt("total_days"),
                            rs.getInt("present_days"),
                            rs.getInt("absent_days"),
                            rs.getInt("tardy_days")))
                    .optional()
                    .orElse(null);
        } catch (RuntimeException ignored) {
            return null;
        }
    }

    // ---- Agenda & Advisory Readiness Builders ---------------------------------------------------------

    private static List<AgendaSection> buildAgenda(
            SupportPlan plan,
            SupportPlanSections sections,
            List<String> majorLifeActivities,
            SpecialFactorsPayload specialFactors,
            List<DetailedPlanGoal> activeGoals,
            List<DetailedPlanAccommodation> activeAccommodations,
            List<PlanServiceLog> activeServices,
            PlanTransitionPlan transitionPlan,
            int teamCount,
            int pwnCount,
            int consentCount) {
        if (!plan.isIep()) {
            return List.of(
                    new AgendaSection(
                            "eligibility",
                            1,
                            "Dates & Major Life Activities",
                            plan.effectiveOn() != null && !majorLifeActivities.isEmpty(),
                            majorLifeActivities.isEmpty() ? null : majorLifeActivities.size()),
                    new AgendaSection(
                            "plaafp",
                            2,
                            "Present Levels & Input",
                            hasText(sections.plaafpAcademic()) || hasText(sections.plaafpFunctional()),
                            null),
                    new AgendaSection(
                            "accommodations",
                            3,
                            "Accommodations & Testing",
                            !activeAccommodations.isEmpty(),
                            activeAccommodations.size()),
                    new AgendaSection(
                            "wrapup",
                            4,
                            "Meeting, Notice & Consent",
                            pwnCount > 0 && consentCount > 0,
                            teamCount > 0 ? teamCount : null));
        }

        return List.of(
                new AgendaSection(
                        "eligibility",
                        1,
                        "Profile, Dates & Eligibility",
                        hasText(sections.primaryDisabilityCode()) && hasText(sections.lreCode()),
                        null),
                new AgendaSection(
                        "plaafp",
                        2,
                        "Present Levels (PLAAFP)",
                        hasText(sections.plaafpAcademic()) || hasText(sections.plaafpFunctional()),
                        null),
                new AgendaSection(
                        "factors",
                        3,
                        "Special Factors & Assessment",
                        specialFactors.hasAnyContent() || hasText(sections.stateAssessmentPathway()),
                        null),
                new AgendaSection(
                        "goals",
                        4,
                        "Annual Goals & Benchmarks",
                        !activeGoals.isEmpty(),
                        activeGoals.size()),
                new AgendaSection(
                        "accommodations",
                        5,
                        "Accommodations & Testing",
                        !activeAccommodations.isEmpty(),
                        activeAccommodations.size()),
                new AgendaSection(
                        "services",
                        6,
                        "Related Services",
                        !activeServices.isEmpty(),
                        activeServices.size()),
                new AgendaSection(
                        "transition",
                        7,
                        "Transition & ESY",
                        sections.esyRequired()
                                || sections.transitionRequired()
                                || (transitionPlan != null && hasText(transitionPlan.postsecondaryEducationGoal())),
                        null),
                new AgendaSection(
                        "wrapup",
                        8,
                        "Meeting, PWN & Consent",
                        pwnCount > 0 && consentCount > 0,
                        teamCount > 0 ? teamCount : null));
    }

    private static List<ReadinessItem> buildReadinessChecklist(
            SupportPlan plan,
            SupportPlanSections sections,
            List<String> majorLifeActivities,
            List<DetailedPlanGoal> activeGoals,
            List<DetailedPlanAccommodation> activeAccommodations,
            List<PriorWrittenNotice> pwns,
            List<ConsentSignature> consents) {
        List<ReadinessItem> items = new ArrayList<>();
        if (plan.isIep()) {
            items.add(new ReadinessItem(
                    "Primary disability category",
                    hasText(sections.primaryDisabilityCode()),
                    hasText(sections.primaryDisabilityCode()) ? sections.primaryDisabilityCode() : "Not selected yet",
                    "eligibility"));
            items.add(new ReadinessItem(
                    "LRE placement & general education %",
                    hasText(sections.lreCode()) && sections.lreGenEdPct() != null,
                    hasText(sections.lreCode())
                            ? sections.lreCode()
                                    + (sections.lreGenEdPct() != null
                                            ? " (" + sections.lreGenEdPct().toPlainString() + "%)"
                                            : "")
                            : "Not selected yet",
                    "eligibility"));
            items.add(new ReadinessItem(
                    "Annual review due date",
                    plan.annualReviewDueOn() != null,
                    plan.annualReviewDueOn() != null ? plan.annualReviewDueOn().toString() : "Missing review date",
                    "eligibility"));
            items.add(new ReadinessItem(
                    "Present Levels (Academic PLAAFP)",
                    hasText(sections.plaafpAcademic()),
                    hasText(sections.plaafpAcademic()) ? "Documented" : "Add academic present levels",
                    "plaafp"));
            items.add(new ReadinessItem(
                    "Measurable annual goals",
                    !activeGoals.isEmpty(),
                    activeGoals.isEmpty()
                            ? "No active goals recorded"
                            : activeGoals.size() + (activeGoals.size() == 1 ? " active goal" : " active goals"),
                    "goals"));
            items.add(new ReadinessItem(
                    "Classroom & testing accommodations",
                    !activeAccommodations.isEmpty(),
                    activeAccommodations.isEmpty()
                            ? "No active accommodations"
                            : activeAccommodations.size()
                                    + (activeAccommodations.size() == 1 ? " accommodation" : " accommodations"),
                    "accommodations"));
            items.add(new ReadinessItem(
                    "Prior Written Notice (PWN)",
                    !pwns.isEmpty(),
                    pwns.isEmpty() ? "No PWN drafted yet" : pwns.size() + " on file",
                    "wrapup"));
            boolean consentRecorded = !consents.isEmpty()
                    || "consented".equalsIgnoreCase(sections.parentConsentStatus());
            items.add(new ReadinessItem(
                    "Parent / guardian consent",
                    consentRecorded,
                    consentRecorded
                            ? SpedLabels.consentDecision(sections.parentConsentStatus())
                            : "Pending signature or status update",
                    "wrapup"));
        } else {
            items.add(new ReadinessItem(
                    "Substantially limited major life activities",
                    !majorLifeActivities.isEmpty(),
                    majorLifeActivities.isEmpty()
                            ? "Select one or more major life activities"
                            : majorLifeActivities.size() + " selected",
                    "eligibility"));
            items.add(new ReadinessItem(
                    "Annual review due date",
                    plan.annualReviewDueOn() != null,
                    plan.annualReviewDueOn() != null ? plan.annualReviewDueOn().toString() : "Missing review date",
                    "eligibility"));
            items.add(new ReadinessItem(
                    "Present levels & functional impact",
                    hasText(sections.plaafpAcademic()) || hasText(sections.plaafpFunctional()),
                    (hasText(sections.plaafpAcademic()) || hasText(sections.plaafpFunctional()))
                            ? "Documented"
                            : "Add present levels",
                    "plaafp"));
            items.add(new ReadinessItem(
                    "Section 504 accommodations",
                    !activeAccommodations.isEmpty(),
                    activeAccommodations.isEmpty()
                            ? "No active accommodations"
                            : activeAccommodations.size()
                                    + (activeAccommodations.size() == 1 ? " accommodation" : " accommodations"),
                    "accommodations"));
            items.add(new ReadinessItem(
                    "Section 504 notice & consent",
                    !pwns.isEmpty() || !consents.isEmpty(),
                    (!pwns.isEmpty() || !consents.isEmpty()) ? "Recorded" : "Draft notice or record consent",
                    "wrapup"));
        }
        return List.copyOf(items);
    }

    private static String resolveActiveSection(String requested, List<AgendaSection> agenda) {
        String clean = SpedWeb.clean(requested);
        if (clean != null) {
            for (AgendaSection item : agenda) {
                if (item.key().equalsIgnoreCase(clean)) {
                    return item.key();
                }
            }
        }
        return agenda.isEmpty() ? "eligibility" : agenda.getFirst().key();
    }

    private static String adjacentSection(List<AgendaSection> agenda, String activeKey, int delta) {
        for (int i = 0; i < agenda.size(); i++) {
            if (agenda.get(i).key().equals(activeKey)) {
                int nextIdx = i + delta;
                if (nextIdx >= 0 && nextIdx < agenda.size()) {
                    return agenda.get(nextIdx).key();
                }
                return null;
            }
        }
        return null;
    }

    // ---- Formatting & Parsing Helpers -----------------------------------------------------------------

    private static boolean hasText(String s) {
        return s != null && !s.isBlank();
    }

    private static List<String> normalizeSecondaryCodes(List<String> raw) {
        if (raw == null || raw.isEmpty()) {
            return List.of();
        }
        Set<String> out = new LinkedHashSet<>();
        for (String item : raw) {
            if (item == null || item.isBlank()) {
                continue;
            }
            for (String part : item.split(",")) {
                if (!part.isBlank()) {
                    out.add(part.trim());
                }
            }
        }
        return List.copyOf(out);
    }

    private static String linesToJsonArray(String text) {
        if (text == null || text.isBlank()) {
            return "[]";
        }
        List<String> items = new ArrayList<>();
        for (String line : text.replace("\r\n", "\n").split("\n")) {
            String trimmed = line.trim();
            if (!trimmed.isEmpty()) {
                items.add(trimmed);
            }
        }
        return JSON.writeValueAsString(items);
    }

    private static List<String> parseJsonStringList(String rawJson) {
        if (rawJson == null || rawJson.isBlank()) {
            return List.of();
        }
        String trimmed = rawJson.trim();
        if ("[]".equals(trimmed) || "{}".equals(trimmed) || "null".equalsIgnoreCase(trimmed)) {
            return List.of();
        }
        try {
            JsonNode root = JSON.readTree(trimmed);
            if (root == null || root.isNull()) {
                return List.of();
            }
            if (root.isString()) {
                String text = root.asString().trim();
                return text.isEmpty() ? List.of() : List.of(text);
            }
            if (root.isArray()) {
                List<String> out = new ArrayList<>();
                for (JsonNode item : root) {
                    if (item == null || item.isNull()) {
                        continue;
                    }
                    String val = item.isString() ? item.asString().trim() : item.toString();
                    if (!val.isBlank()) {
                        out.add(val);
                    }
                }
                return List.copyOf(out);
            }
            return List.of(trimmed);
        } catch (RuntimeException e) {
            return List.of(trimmed);
        }
    }
}
