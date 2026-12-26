package org.hydrogen.web.sped;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.math.BigDecimal;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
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
import org.hydrogen.domain.documents.StudentDocumentLinkService;
import org.hydrogen.domain.documents.StudentDocumentModels.DocumentSummary;
import org.hydrogen.domain.enrollment.Student;
import org.hydrogen.domain.enrollment.StudentService;
import org.hydrogen.domain.roles.StudentScopeService;
import org.hydrogen.domain.sped.ClinicalNote;
import org.hydrogen.domain.sped.ClinicalNoteService;
import org.hydrogen.domain.sped.PlanGoal;
import org.hydrogen.domain.sped.SpecialProgramsModels.AddPlanGoalBenchmarkCommand;
import org.hydrogen.domain.sped.SpecialProgramsModels.ComplianceDashboardSummary;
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
import org.hydrogen.domain.sped.SpedAccessDecision;
import org.hydrogen.domain.sped.SpedAccessDeniedException;
import org.hydrogen.domain.sped.SpedAccessService;
import org.hydrogen.domain.sped.SpedAccessTier;
import org.hydrogen.domain.sped.SpedBehaviorMdrService;
import org.hydrogen.domain.sped.SpedComplianceDocumentService;
import org.hydrogen.domain.sped.SpedCustomFormService;
import org.hydrogen.domain.sped.SpedCustomFormService.SpedAttachableFormOption;
import org.hydrogen.domain.sped.SpedCustomFormService.SpedPlanFormView;
import org.hydrogen.domain.sped.SpedDistrictSettingsService;
import org.hydrogen.domain.sped.SpedNotFoundException;
import org.hydrogen.domain.sped.SpedReferralEvaluationService;
import org.hydrogen.domain.sped.SpedValidationException;
import org.hydrogen.domain.sped.StudentSpedWorkspace;
import org.hydrogen.domain.sped.SupportPlan;
import org.hydrogen.domain.sped.SupportPlanPdfService;
import org.hydrogen.domain.sped.SupportPlanService;
import org.hydrogen.domain.sped.SupportPlanSummary;
import org.hydrogen.spi.sped.SpecialProgramsCompliancePack;
import org.hydrogen.web.audit.AuditsStudentAccess;
import org.hydrogen.web.ui.PrivacyBlurFilter;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.servlet.ModelAndView;

/**
 * Web controller for Special Education (IEP and Section 504) caseloads, tiered student support plans,
 * Phase 1 structured IEP/504 sections and goal benchmarks, classroom &amp; host-school accommodations,
 * explicit plan access grants, AES-256-GCM encrypted Tier 3 clinical notes, and IEP/504 PDF packet downloads.
 *
 * <p>Every route enforces FERPA access logging ({@link AuditsStudentAccess}), {@code Cache-Control: private, no-store},
 * {@code Vary: Cookie}, {@code X-Content-Type-Options: nosniff}, and server-rendered Privacy Blur.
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
    private final SpedReferralEvaluationService referralEvaluationService;
    private final SpedComplianceDocumentService complianceDocumentService;
    private final SpedBehaviorMdrService behaviorMdrService;
    private final SpedDistrictSettingsService settingsService;
    private final StudentScopeService studentScopeService;
    private volatile StudentDocumentLinkService documentLinkService;
    private volatile SpedCustomFormService customFormService;

    @Autowired
    public SpedController(
            SpedWeb web,
            StudentService students,
            SpedAccessService accessService,
            SupportPlanService planService,
            ClinicalNoteService clinicalNoteService,
            SupportPlanPdfService pdfService,
            ObjectProvider<SpedReferralEvaluationService> referralEvaluationService,
            ObjectProvider<SpedComplianceDocumentService> complianceDocumentService,
            ObjectProvider<SpedBehaviorMdrService> behaviorMdrService,
            ObjectProvider<SpedDistrictSettingsService> settingsService,
            ObjectProvider<StudentScopeService> studentScopeService) {
        this.web = Objects.requireNonNull(web, "web");
        this.students = Objects.requireNonNull(students, "students");
        this.accessService = Objects.requireNonNull(accessService, "accessService");
        this.planService = Objects.requireNonNull(planService, "planService");
        this.clinicalNoteService = Objects.requireNonNull(clinicalNoteService, "clinicalNoteService");
        this.pdfService = Objects.requireNonNull(pdfService, "pdfService");
        this.referralEvaluationService =
                referralEvaluationService != null ? referralEvaluationService.getIfAvailable() : null;
        this.complianceDocumentService =
                complianceDocumentService != null ? complianceDocumentService.getIfAvailable() : null;
        this.behaviorMdrService = behaviorMdrService != null ? behaviorMdrService.getIfAvailable() : null;
        this.settingsService = settingsService != null ? settingsService.getIfAvailable() : null;
        this.studentScopeService = studentScopeService != null ? studentScopeService.getIfAvailable() : null;
    }

    public SpedController(
            SpedWeb web,
            StudentService students,
            SpedAccessService accessService,
            SupportPlanService planService,
            ClinicalNoteService clinicalNoteService,
            SupportPlanPdfService pdfService,
            ObjectProvider<SpedReferralEvaluationService> referralEvaluationService,
            ObjectProvider<SpedComplianceDocumentService> complianceDocumentService,
            ObjectProvider<SpedBehaviorMdrService> behaviorMdrService,
            ObjectProvider<SpedDistrictSettingsService> settingsService) {
        this(
                web,
                students,
                accessService,
                planService,
                clinicalNoteService,
                pdfService,
                referralEvaluationService,
                complianceDocumentService,
                behaviorMdrService,
                settingsService,
                null);
    }

    public SpedController(
            SpedWeb web,
            StudentService students,
            SpedAccessService accessService,
            SupportPlanService planService,
            ClinicalNoteService clinicalNoteService,
            SupportPlanPdfService pdfService) {
        this(web, students, accessService, planService, clinicalNoteService, pdfService, null, null, null, null, null);
    }

    @Autowired(required = false)
    public void setDocumentLinkService(StudentDocumentLinkService documentLinkService) {
        this.documentLinkService = documentLinkService;
    }

    @Autowired(required = false)
    public void setCustomFormService(SpedCustomFormService customFormService) {
        this.customFormService = customFormService;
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
            @RequestParam(name = "q", required = false, defaultValue = "") String q,
            @RequestParam(name = "mine", required = false, defaultValue = "false") boolean mine,
            HttpServletRequest request,
            HttpServletResponse response) {
        web.noStore(response);
        long actor = SpedWeb.actor(request);
        DataSource ds = web.ds();
        List<SupportPlanSummary> plans = planService.listVisiblePlans(ds, actor, status, planType);

        String cleanQ = q == null ? "" : q.trim();
        if (mine) {
            plans = plans.stream()
                    .filter(p -> p.caseManagerUserId() != null && p.caseManagerUserId().longValue() == actor)
                    .toList();
        }
        if (!cleanQ.isEmpty()) {
            String needle = cleanQ.toLowerCase(Locale.ROOT);
            plans = plans.stream()
                    .filter(p -> matchesPlanQuery(p, needle))
                    .toList();
        }

        ComplianceDashboardSummary complianceSummary = null;
        if (referralEvaluationService != null) {
            try {
                complianceSummary = referralEvaluationService.loadComplianceDashboard(ds, actor, null, null);
            } catch (SpedAccessDeniedException ignored) {
                complianceSummary = null;
            }
        }

        Set<Long> writablePlanIds = new LinkedHashSet<>();
        for (SupportPlanSummary plan : plans) {
            SpedAccessDecision planDecision =
                    accessService.evaluatePlanAccess(ds, actor, plan.studentId(), plan.id());
            if (planDecision.tier().canViewFullPlan() && planDecision.canManagePlanType(plan.planType())) {
                writablePlanIds.add(plan.id());
            }
        }

        Map<String, Object> model = SpedWeb.model();
        model.put("districtName", web.tenant().displayName());
        model.put("privacyBlurred", PrivacyBlurFilter.isBlurred(request));
        model.put("currentPath", "/sped");
        model.put("plans", plans);
        model.put("writablePlanIds", Set.copyOf(writablePlanIds));
        model.put("statusFilter", status == null ? "active" : status);
        model.put("planTypeFilter", planType == null ? "all" : planType);
        model.put("q", cleanQ);
        model.put("mine", mine);
        model.put("complianceSummary", complianceSummary);
        SpedWeb.putPivotFlags(model, web.pivotFlags(accessService, actor));
        model.put("notice", SpedWeb.takeNotice(request, SpedWeb.NoticePage.INDEX));
        return web.page("sped/index", model);
    }

    private static boolean matchesPlanQuery(SupportPlanSummary plan, String needle) {
        if (plan.studentDisplayName() != null
                && plan.studentDisplayName().toLowerCase(Locale.ROOT).contains(needle)) {
            return true;
        }
        String firstLast = ((plan.studentFirstName() == null ? "" : plan.studentFirstName())
                + " "
                + (plan.studentLastName() == null ? "" : plan.studentLastName())).trim();
        if (!firstLast.isEmpty() && firstLast.toLowerCase(Locale.ROOT).contains(needle)) {
            return true;
        }
        if (plan.studentSisId() != null
                && plan.studentSisId().toLowerCase(Locale.ROOT).contains(needle)) {
            return true;
        }
        return plan.caseManagerName() != null
                && plan.caseManagerName().toLowerCase(Locale.ROOT).contains(needle);
    }

    // ---- Student SpEd Workspace (Tiered Rendering) ---------------------------------------------------

    @GetMapping("/students/{studentId}/sped")
    @AuditsStudentAccess(action = "viewed_student_sped")
    public ModelAndView studentWorkspace(
            @PathVariable("studentId") long studentId,
            @RequestParam(name = "planId", required = false) Long planId,
            @RequestParam(name = "q", required = false, defaultValue = "") String q,
            HttpServletRequest request,
            HttpServletResponse response) {
        web.noStore(response);
        long actor = SpedWeb.actor(request);
        DataSource ds = web.ds();

        // Enforce authorization BEFORE loading student row so out-of-scope students always get 403.
        StudentSpedWorkspace workspace = planService.loadStudentWorkspace(ds, actor, studentId, planId);
        Student student = students.find(ds, studentId)
                .orElseThrow(() -> new SpedNotFoundException("Student " + studentId + " not found"));

        String cleanQ = q == null ? "" : q.trim();
        String qSuffix = cleanQ.isEmpty() ? "" : "?q=" + URLEncoder.encode(cleanQ, StandardCharsets.UTF_8);
        boolean canViewStudentRecord = workspace.access().tier().canViewFullPlan()
                || (studentScopeService != null && studentScopeService.canView(ds, actor, studentId));

        Map<String, Object> model = SpedWeb.model();
        model.put("districtName", web.tenant().displayName());
        model.put("privacyBlurred", PrivacyBlurFilter.isBlurred(request));
        model.put("currentPath", planId == null
                ? "/students/" + studentId + "/sped" + qSuffix
                : "/students/" + studentId + "/sped?planId=" + planId
                        + (cleanQ.isEmpty() ? "" : "&q=" + URLEncoder.encode(cleanQ, StandardCharsets.UTF_8)));
        model.put("student", student);
        model.put("workspace", workspace);
        model.put("canViewStudentRecord", canViewStudentRecord);
        model.put("qSuffix", qSuffix);
        model.put("notice", SpedWeb.takeNotice(request, SpedWeb.NoticePage.STUDENT));

        // Strict 3-tier boundary: Tier 1 (ACCOMMODATIONS_ONLY) receives ZERO Tier 2/3 Phase 1 records.
        if (workspace.access().tier().canViewFullPlan()) {
            SupportPlan selectedPlan = workspace.selectedPlan();
            SupportPlanSections planSections = null;
            Map<Long, List<PlanGoalBenchmark>> goalBenchmarks = new LinkedHashMap<>();
            PlanTransitionPlan transitionPlan = null;
            List<SpedBehaviorPlan> behaviorPlans = List.of();
            if (selectedPlan != null) {
                planSections = planService.getPlanSections(ds, actor, studentId, selectedPlan.id());
                for (PlanGoal g : workspace.goals()) {
                    goalBenchmarks.put(
                            g.id(),
                            planService.listGoalBenchmarks(ds, actor, studentId, selectedPlan.id(), g.id()));
                }
                transitionPlan = planService
                        .getTransitionPlan(ds, actor, studentId, selectedPlan.id())
                        .orElse(null);
                if (behaviorMdrService != null) {
                    try {
                        behaviorPlans = behaviorMdrService.listBehaviorPlansForPlan(
                                ds, actor, studentId, selectedPlan.id());
                    } catch (SpedAccessDeniedException ignored) {
                        behaviorPlans = List.of();
                    }
                }
            }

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

            List<SpedEvaluation> evaluations = List.of();
            boolean canManageEvaluations = accessService.canManageEvaluations(ds, actor);
            if (referralEvaluationService != null && canManageEvaluations) {
                try {
                    evaluations = referralEvaluationService.listEvaluations(ds, actor, "all", null).stream()
                            .filter(e -> e.studentId() == studentId)
                            .toList();
                } catch (SpedAccessDeniedException ignored) {
                    evaluations = List.of();
                }
            }

            List<SpecialProgramsCompliancePack.DisabilityCategorySpec> disabilityCategories = settingsService != null
                    ? settingsService.compliancePack().disabilityCategories()
                    : List.of();
            List<SpecialProgramsCompliancePack.LreSettingSpec> lreSettings = settingsService != null
                    ? settingsService.compliancePack().lreSettings()
                    : List.of();

            List<DocumentSummary> linkedDocuments = List.of();
            StudentDocumentLinkService docLinks = this.documentLinkService;
            if (docLinks != null) {
                try {
                    linkedDocuments = docLinks.listByCategories(
                            ds, actor, studentId, List.of("iep_consent", "section_504_doc"));
                } catch (SecurityException ignored) {
                    linkedDocuments = List.of();
                }
            }

            List<SpedPlanFormView> customForms = List.of();
            List<SpedAttachableFormOption> attachableFormTemplates = List.of();
            SpedCustomFormService customFormsSvc = this.customFormService;
            if (customFormsSvc != null) {
                try {
                    customForms = customFormsSvc.listFormsForStudent(
                            ds, actor, studentId, selectedPlan != null ? selectedPlan.id() : null);
                    attachableFormTemplates = customFormsSvc.listAttachableTemplates(ds);
                } catch (SpedAccessDeniedException ignored) {
                    customForms = List.of();
                    attachableFormTemplates = List.of();
                }
            }

            model.put("planSections", planSections);
            model.put("goalBenchmarks", goalBenchmarks);
            model.put("transitionPlan", transitionPlan);
            model.put("meetings", meetings);
            model.put("pwns", pwns);
            model.put("safeguards", safeguards);
            model.put("consents", consents);
            model.put("behaviorPlans", behaviorPlans);
            model.put("evaluations", evaluations);
            model.put("linkedDocuments", linkedDocuments);
            model.put("customForms", customForms);
            model.put("attachableFormTemplates", attachableFormTemplates);
            model.put("canManageNotices", accessService.canManageComplianceNotices(ds, actor));
            model.put("canManageMdr", accessService.canManageMdr(ds, actor));
            model.put("canManageEvaluations", canManageEvaluations);
            model.put("disabilityCategories", disabilityCategories);
            model.put("lreSettings", lreSettings);
        } else {
            model.put("planSections", null);
            model.put("goalBenchmarks", Map.of());
            model.put("transitionPlan", null);
            model.put("meetings", List.of());
            model.put("pwns", List.of());
            model.put("safeguards", List.of());
            model.put("consents", List.of());
            model.put("behaviorPlans", List.of());
            model.put("evaluations", List.of());
            model.put("linkedDocuments", List.of());
            model.put("customForms", List.of());
            model.put("attachableFormTemplates", List.of());
            model.put("canManageNotices", false);
            model.put("canManageMdr", false);
            model.put("canManageEvaluations", false);
            model.put("disabilityCategories", List.of());
            model.put("lreSettings", List.of());
        }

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
            @RequestParam(name = "returnTo", required = false) String returnTo,
            @RequestParam(name = "section", required = false) String section,
            @RequestParam(name = "mode", required = false) String mode,
            HttpServletRequest request,
            HttpServletResponse response) {
        web.noStore(response);
        long actor = SpedWeb.actor(request);
        planService.updatePlanStatus(web.ds(), actor, studentId, planId, status);
        SpedWeb.flashNotice(request, SpedWeb.NoticePage.STUDENT, "Plan status updated.");
        return web.redirect(SpedWeb.planRedirectTarget(studentId, planId, returnTo, section, mode));
    }

    @PostMapping("/students/{studentId}/sped/plans/{planId}/sections")
    @AuditsStudentAccess(action = "updated_plan_sections")
    public ModelAndView updatePlanSections(
            @PathVariable("studentId") long studentId,
            @PathVariable("planId") long planId,
            @RequestParam(name = "schoolYearId", required = false) String schoolYearId,
            @RequestParam(name = "programReferralId", required = false) String programReferralId,
            @RequestParam(name = "eligibilityEvaluationId", required = false) String eligibilityEvaluationId,
            @RequestParam(name = "supersedesPlanId", required = false) String supersedesPlanId,
            @RequestParam(name = "primaryDisabilityCode", required = false) String primaryDisabilityCode,
            @RequestParam(name = "secondaryDisabilityCodes", required = false) String secondaryDisabilityCodes,
            @RequestParam(name = "lreCode", required = false) String lreCode,
            @RequestParam(name = "lreGenEdPct", required = false) String lreGenEdPct,
            @RequestParam(name = "esyRequired", required = false) String esyRequired,
            @RequestParam(name = "esyRequiredPresent", required = false) String esyRequiredPresent,
            @RequestParam(name = "esyRationale", required = false) String esyRationale,
            @RequestParam(name = "specializedTransportationRequired", required = false)
                    String specializedTransportationRequired,
            @RequestParam(name = "specializedTransportationPresent", required = false)
                    String specializedTransportationPresent,
            @RequestParam(name = "plaafpAcademic", required = false) String plaafpAcademic,
            @RequestParam(name = "plaafpFunctional", required = false) String plaafpFunctional,
            @RequestParam(name = "plaafpParentInput", required = false) String plaafpParentInput,
            @RequestParam(name = "plaafpStudentStrengths", required = false) String plaafpStudentStrengths,
            @RequestParam(name = "specialFactorsJson", required = false) String specialFactorsJson,
            @RequestParam(name = "supplementaryAidsJson", required = false) String supplementaryAidsJson,
            @RequestParam(name = "stateAssessmentPathway", required = false) String stateAssessmentPathway,
            @RequestParam(name = "transitionRequired", required = false) String transitionRequired,
            @RequestParam(name = "transitionRequiredPresent", required = false) String transitionRequiredPresent,
            @RequestParam(name = "transferOfRightsNotifiedOn", required = false) String transferOfRightsNotifiedOn,
            @RequestParam(name = "meetingHeldOn", required = false) String meetingHeldOn,
            @RequestParam(name = "initialIepDate", required = false) String initialIepDate,
            @RequestParam(name = "primaryProgramServiceCode", required = false) String primaryProgramServiceCode,
            @RequestParam(name = "exitReasonCode", required = false) String exitReasonCode,
            @RequestParam(name = "exitedOn", required = false) String exitedOn,
            @RequestParam(name = "parentConsentStatus", required = false) String parentConsentStatus,
            @RequestParam(name = "transitionFormPresent", required = false) String transitionFormPresent,
            @RequestParam(name = "postsecondaryEducationGoal", required = false) String postsecondaryEducationGoal,
            @RequestParam(name = "postsecondaryEmploymentGoal", required = false) String postsecondaryEmploymentGoal,
            @RequestParam(name = "independentLivingGoal", required = false) String independentLivingGoal,
            @RequestParam(name = "transitionAssessmentsJson", required = false) String transitionAssessmentsJson,
            @RequestParam(name = "courseOfStudySummary", required = false) String courseOfStudySummary,
            @RequestParam(name = "linkedEdpId", required = false) String linkedEdpId,
            @RequestParam(name = "agencyLinkagesJson", required = false) String agencyLinkagesJson,
            @RequestParam(name = "agencyInviteConsentObtained", required = false) String agencyInviteConsentObtained,
            @RequestParam(name = "transferOfRightsAge17Notified", required = false)
                    String transferOfRightsAge17Notified,
            @RequestParam(name = "rightsTransferredAt18On", required = false) String rightsTransferredAt18On,
            @RequestParam(name = "courtGuardianshipOnFile", required = false) String courtGuardianshipOnFile,
            @RequestParam(name = "returnTo", required = false) String returnTo,
            @RequestParam(name = "section", required = false) String section,
            @RequestParam(name = "mode", required = false) String mode,
            HttpServletRequest request,
            HttpServletResponse response) {
        web.noStore(response);
        long actor = SpedWeb.actor(request);
        DataSource ds = web.ds();

        List<String> secCodes = secondaryDisabilityCodes == null
                ? null
                : SpedWeb.parseCsvList(secondaryDisabilityCodes);

        planService.updatePlanSections(
                ds,
                actor,
                studentId,
                planId,
                new UpdatePlanSectionsCommand(
                        SpedWeb.parseLongOrNull(schoolYearId),
                        SpedWeb.parseLongOrNull(programReferralId),
                        SpedWeb.parseLongOrNull(eligibilityEvaluationId),
                        SpedWeb.parseLongOrNull(supersedesPlanId),
                        SpedWeb.clean(primaryDisabilityCode),
                        secCodes,
                        SpedWeb.clean(lreCode),
                        SpedWeb.parseBigDecimalOrNull(lreGenEdPct),
                        SpedWeb.parseOptionalBoolean(esyRequired, esyRequiredPresent),
                        SpedWeb.clean(esyRationale),
                        SpedWeb.parseOptionalBoolean(
                                specializedTransportationRequired, specializedTransportationPresent),
                        SpedWeb.clean(plaafpAcademic),
                        SpedWeb.clean(plaafpFunctional),
                        SpedWeb.clean(plaafpParentInput),
                        SpedWeb.clean(plaafpStudentStrengths),
                        SpedWeb.clean(specialFactorsJson),
                        SpedWeb.clean(supplementaryAidsJson),
                        SpedWeb.clean(stateAssessmentPathway),
                        SpedWeb.parseOptionalBoolean(transitionRequired, transitionRequiredPresent),
                        SpedWeb.parseDateOrNull(transferOfRightsNotifiedOn),
                        SpedWeb.parseDateOrNull(meetingHeldOn),
                        SpedWeb.parseDateOrNull(initialIepDate),
                        SpedWeb.clean(primaryProgramServiceCode),
                        SpedWeb.clean(exitReasonCode),
                        SpedWeb.parseDateOrNull(exitedOn),
                        SpedWeb.clean(parentConsentStatus)));

        boolean hasTransitionPayload = transitionFormPresent != null
                || SpedWeb.clean(postsecondaryEducationGoal) != null
                || SpedWeb.clean(postsecondaryEmploymentGoal) != null
                || SpedWeb.clean(independentLivingGoal) != null
                || SpedWeb.clean(courseOfStudySummary) != null
                || SpedWeb.ticked(courtGuardianshipOnFile);
        if (hasTransitionPayload) {
            planService.upsertTransitionPlan(
                    ds,
                    actor,
                    studentId,
                    planId,
                    new UpsertTransitionPlanCommand(
                            SpedWeb.clean(postsecondaryEducationGoal),
                            SpedWeb.clean(postsecondaryEmploymentGoal),
                            SpedWeb.clean(independentLivingGoal),
                            SpedWeb.clean(transitionAssessmentsJson),
                            SpedWeb.clean(courseOfStudySummary),
                            SpedWeb.parseLongOrNull(linkedEdpId),
                            SpedWeb.clean(agencyLinkagesJson),
                            SpedWeb.ticked(agencyInviteConsentObtained),
                            SpedWeb.ticked(transferOfRightsAge17Notified),
                            SpedWeb.parseDateOrNull(transferOfRightsNotifiedOn),
                            SpedWeb.parseDateOrNull(rightsTransferredAt18On),
                            SpedWeb.ticked(courtGuardianshipOnFile)));
        }

        SpedWeb.flashNotice(request, SpedWeb.NoticePage.STUDENT, "Structured plan sections saved.");
        return web.redirect(SpedWeb.planRedirectTarget(studentId, planId, returnTo, section, mode));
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
            @RequestParam(name = "returnTo", required = false) String returnTo,
            @RequestParam(name = "section", required = false) String section,
            @RequestParam(name = "mode", required = false) String mode,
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
        return web.redirect(SpedWeb.planRedirectTarget(studentId, supportPlanId, returnTo, section, mode));
    }

    @PostMapping("/students/{studentId}/sped/goals/{goalId}/benchmarks")
    @AuditsStudentAccess(action = "added_goal_benchmark")
    public ModelAndView addGoalBenchmark(
            @PathVariable("studentId") long studentId,
            @PathVariable("goalId") long goalId,
            @RequestParam(name = "goalId", required = false) Long selectedGoalId,
            @RequestParam(name = "supportPlanId") long supportPlanId,
            @RequestParam(name = "sequenceNumber", required = false, defaultValue = "1") String sequenceNumber,
            @RequestParam(name = "benchmarkText") String benchmarkText,
            @RequestParam(name = "targetCriteria", required = false) String targetCriteria,
            @RequestParam(name = "targetDate", required = false) String targetDate,
            @RequestParam(name = "status", required = false) String status,
            @RequestParam(name = "returnTo", required = false) String returnTo,
            @RequestParam(name = "section", required = false) String section,
            @RequestParam(name = "mode", required = false) String mode,
            HttpServletRequest request,
            HttpServletResponse response) {
        web.noStore(response);
        long actor = SpedWeb.actor(request);
        long effectiveGoalId = selectedGoalId != null && selectedGoalId > 0 ? selectedGoalId : goalId;
        planService.addGoalBenchmark(
                web.ds(),
                actor,
                studentId,
                supportPlanId,
                effectiveGoalId,
                new AddPlanGoalBenchmarkCommand(
                        SpedWeb.parseIntOrDefault(sequenceNumber, 1),
                        benchmarkText,
                        SpedWeb.clean(targetCriteria),
                        SpedWeb.parseDateOrNull(targetDate),
                        SpedWeb.clean(status)));
        SpedWeb.flashNotice(request, SpedWeb.NoticePage.STUDENT, "Goal benchmark added.");
        return web.redirect(SpedWeb.planRedirectTarget(studentId, supportPlanId, returnTo, section, mode));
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
            @RequestParam(name = "returnTo", required = false) String returnTo,
            @RequestParam(name = "section", required = false) String section,
            @RequestParam(name = "mode", required = false) String mode,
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
        return web.redirect(SpedWeb.planRedirectTarget(studentId, supportPlanId, returnTo, section, mode));
    }

    @PostMapping("/students/{studentId}/sped/accommodations/{accommodationId}/host-visibility")
    @AuditsStudentAccess(action = "updated_accommodation_host_visibility")
    public ModelAndView toggleAccommodationHostVisibility(
            @PathVariable("studentId") long studentId,
            @PathVariable("accommodationId") long accommodationId,
            @RequestParam(name = "supportPlanId") long supportPlanId,
            @RequestParam(name = "appliesToHostSchools") String appliesToHostSchools,
            @RequestParam(name = "returnTo", required = false) String returnTo,
            @RequestParam(name = "section", required = false) String section,
            @RequestParam(name = "mode", required = false) String mode,
            HttpServletRequest request,
            HttpServletResponse response) {
        web.noStore(response);
        long actor = SpedWeb.actor(request);
        planService.setAccommodationHostVisibility(
                web.ds(), actor, studentId, supportPlanId, accommodationId, SpedWeb.ticked(appliesToHostSchools));
        SpedWeb.flashNotice(request, SpedWeb.NoticePage.STUDENT, "Host-school accommodation visibility updated.");
        return web.redirect(SpedWeb.planRedirectTarget(studentId, supportPlanId, returnTo, section, mode));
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
            @RequestParam(name = "returnTo", required = false) String returnTo,
            @RequestParam(name = "section", required = false) String section,
            @RequestParam(name = "mode", required = false) String mode,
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
        return web.redirect(SpedWeb.planRedirectTarget(studentId, supportPlanId, returnTo, section, mode));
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

    // ---- Custom Visual Form Designer Attachments (Tier 2+ Only) --------------------------------------

    @PostMapping("/students/{studentId}/sped/forms")
    @AuditsStudentAccess(action = "attached_sped_custom_form")
    public ModelAndView attachCustomForm(
            @PathVariable("studentId") long studentId,
            @RequestParam(name = "supportPlanId", required = false) String supportPlanId,
            @RequestParam(name = "templateId") long templateId,
            @RequestParam(name = "shareWithFamily", defaultValue = "false") boolean shareWithFamily,
            @RequestParam(name = "staffNotes", required = false) String staffNotes,
            @RequestParam Map<String, String> allParams,
            HttpServletRequest request,
            HttpServletResponse response) {
        web.noStore(response);
        long actor = SpedWeb.actor(request);
        SpedCustomFormService customFormsSvc = this.customFormService;
        if (customFormsSvc == null) {
            throw new SpedValidationException("Custom form attachments are not configured.");
        }
        Long parsedPlanId = SpedWeb.parseLongOrNull(supportPlanId);
        customFormsSvc.attachForm(
                web.ds(),
                actor,
                new SpedCustomFormService.AttachSpedFormCommand(
                        studentId, parsedPlanId, templateId, shareWithFamily, staffNotes, allParams));
        SpedWeb.flashNotice(
                request,
                SpedWeb.NoticePage.STUDENT,
                shareWithFamily
                        ? "Custom form attached and shared with Family Portal."
                        : "Custom form attached to plan.");
        return web.redirect(parsedPlanId != null
                ? "/students/" + studentId + "/sped?planId=" + parsedPlanId
                : "/students/" + studentId + "/sped");
    }

    @PostMapping("/students/{studentId}/sped/forms/{formId}/share")
    @AuditsStudentAccess(action = "shared_sped_custom_form")
    public ModelAndView shareCustomFormWithFamily(
            @PathVariable("studentId") long studentId,
            @PathVariable("formId") long formId,
            @RequestParam(name = "supportPlanId", required = false) String supportPlanId,
            HttpServletRequest request,
            HttpServletResponse response) {
        web.noStore(response);
        long actor = SpedWeb.actor(request);
        SpedCustomFormService customFormsSvc = this.customFormService;
        if (customFormsSvc == null) {
            throw new SpedValidationException("Custom form sharing is not configured.");
        }
        Long parsedPlanId = SpedWeb.parseLongOrNull(supportPlanId);
        customFormsSvc.shareWithFamily(web.ds(), actor, studentId, formId);
        SpedWeb.flashNotice(
                request,
                SpedWeb.NoticePage.STUDENT,
                "Form shared with Family Portal for review and signature.");
        return web.redirect(parsedPlanId != null
                ? "/students/" + studentId + "/sped?planId=" + parsedPlanId
                : "/students/" + studentId + "/sped");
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
        return SpedWeb.pdfResponse("support-plan-" + planId + ".pdf", pdfBytes);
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
        return SpedWeb.pdfResponse("support-plan-" + planId + "-clinical.pdf", pdfBytes);
    }
}
