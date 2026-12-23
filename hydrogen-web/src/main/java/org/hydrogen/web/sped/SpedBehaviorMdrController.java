package org.hydrogen.web.sped;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import javax.sql.DataSource;
import org.hydrogen.core.role.ConditionalOnHydrogenRole;
import org.hydrogen.core.role.HydrogenRole;
import org.hydrogen.domain.enrollment.Student;
import org.hydrogen.domain.enrollment.StudentService;
import org.hydrogen.domain.sped.SpecialProgramsModels.CompleteMdrDeterminationCommand;
import org.hydrogen.domain.sped.SpecialProgramsModels.SaveBehaviorPlanCommand;
import org.hydrogen.domain.sped.SpecialProgramsModels.SpedBehaviorPlan;
import org.hydrogen.domain.sped.SpecialProgramsModels.SpedMdrReview;
import org.hydrogen.domain.sped.SpedAccessDeniedException;
import org.hydrogen.domain.sped.SpedAccessService;
import org.hydrogen.domain.sped.SpedBehaviorMdrService;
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
 * Web controller for Phase 1 IDEA Manifestation Determination Reviews (MDR), 10-day removal threshold monitoring,
 * 2-prong IDEA determination checklist with 45-school-day IAES validation, and FBA/BIP behavior plans.
 */
@Controller
@ConditionalOnHydrogenRole(HydrogenRole.WEB)
@AuditsStudentAccess(action = "sped_mdr")
public class SpedBehaviorMdrController {

    private static final BigDecimal THRESHOLD_TEN = new BigDecimal("10.00");

    private final SpedWeb web;
    private final StudentService students;
    private final SpedAccessService accessService;
    private final SpedBehaviorMdrService behaviorMdrService;

    public SpedBehaviorMdrController(
            SpedWeb web,
            StudentService students,
            SpedAccessService accessService,
            SpedBehaviorMdrService behaviorMdrService) {
        this.web = Objects.requireNonNull(web, "web");
        this.students = Objects.requireNonNull(students, "students");
        this.accessService = Objects.requireNonNull(accessService, "accessService");
        this.behaviorMdrService = Objects.requireNonNull(behaviorMdrService, "behaviorMdrService");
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

    @GetMapping("/sped/mdr")
    @AuditsStudentAccess(action = "viewed_sped_mdr_queue")
    public ModelAndView mdrQueue(
            @RequestParam(name = "status", required = false, defaultValue = "all") String status,
            @RequestParam(name = "schoolId", required = false) Long schoolId,
            HttpServletRequest request,
            HttpServletResponse response) {
        web.noStore(response);
        long actor = SpedWeb.actor(request);
        List<SpedMdrReview> reviews = behaviorMdrService.listMdrReviews(web.ds(), actor, status, schoolId);

        int openCount = (int) reviews.stream()
                .filter(r -> "open".equalsIgnoreCase(r.status()) || "scheduled".equalsIgnoreCase(r.status()))
                .count();
        int thresholdReachedCount = (int) reviews.stream()
                .filter(r -> ("open".equalsIgnoreCase(r.status()) || "scheduled".equalsIgnoreCase(r.status()))
                        && r.cumulativeRemovalDays() != null
                        && r.cumulativeRemovalDays().compareTo(THRESHOLD_TEN) >= 0)
                .count();
        int completedCount = (int) reviews.stream()
                .filter(r -> "completed".equalsIgnoreCase(r.status()))
                .count();
        int manifestationCount = (int) reviews.stream()
                .filter(r -> Boolean.TRUE.equals(r.isManifestation()))
                .count();

        Map<String, Object> model = SpedWeb.model();
        model.put("districtName", web.tenant().displayName());
        model.put("privacyBlurred", PrivacyBlurFilter.isBlurred(request));
        model.put("currentPath", "/sped/mdr");
        model.put("reviews", reviews);
        model.put("statusFilter", status == null || status.isBlank() ? "all" : status.trim());
        model.put("openCount", openCount);
        model.put("thresholdReachedCount", thresholdReachedCount);
        model.put("completedCount", completedCount);
        model.put("manifestationCount", manifestationCount);
        SpedWeb.putPivotFlags(model, web.pivotFlags(accessService, actor));
        model.put("notice", SpedWeb.takeNotice(request, SpedWeb.NoticePage.MDR));
        return web.page("sped/mdr_index", model);
    }

    @GetMapping("/students/{studentId}/sped/mdr/{mdrId}")
    @AuditsStudentAccess(action = "viewed_sped_mdr")
    public ModelAndView mdrDetail(
            @PathVariable("studentId") long studentId,
            @PathVariable("mdrId") long mdrId,
            HttpServletRequest request,
            HttpServletResponse response) {
        web.noStore(response);
        long actor = SpedWeb.actor(request);
        DataSource ds = web.ds();

        SpedMdrReview mdr = behaviorMdrService.getMdrReview(ds, actor, mdrId);
        if (mdr.studentId() != studentId) {
            throw new SpedNotFoundException("MDR review " + mdrId + " not found for student " + studentId);
        }
        Student student = students.find(ds, studentId)
                .orElseThrow(() -> new SpedNotFoundException("Student " + studentId + " not found"));

        List<SpedBehaviorPlan> behaviorPlans = List.of();
        if (mdr.supportPlanId() != null) {
            try {
                behaviorPlans = behaviorMdrService.listBehaviorPlansForPlan(ds, actor, studentId, mdr.supportPlanId());
            } catch (SpedAccessDeniedException ignored) {
                behaviorPlans = List.of();
            }
        }

        int clockElapsed = 0;
        long daysRemaining = 0;
        if (mdr.removalDecisionOn() != null && mdr.mdrDueOn() != null) {
            LocalDate today = LocalDate.now();
            long span = Math.max(1L, ChronoUnit.DAYS.between(mdr.removalDecisionOn(), mdr.mdrDueOn()));
            long elapsed = Math.max(0L, ChronoUnit.DAYS.between(mdr.removalDecisionOn(), today));
            daysRemaining = ChronoUnit.DAYS.between(today, mdr.mdrDueOn());
            clockElapsed = (int) Math.min(10, Math.round((elapsed * 10.0) / span));
        }

        Map<String, Object> model = SpedWeb.model();
        model.put("districtName", web.tenant().displayName());
        model.put("privacyBlurred", PrivacyBlurFilter.isBlurred(request));
        model.put("currentPath", "/students/" + studentId + "/sped/mdr/" + mdrId);
        model.put("student", student);
        model.put("mdr", mdr);
        model.put("behaviorPlans", behaviorPlans);
        model.put("clockElapsed", clockElapsed);
        model.put("daysRemaining", daysRemaining);
        model.put("notice", SpedWeb.takeNotice(request, SpedWeb.NoticePage.MDR));
        return web.page("sped/mdr_detail", model);
    }

    @PostMapping("/students/{studentId}/sped/mdr/{mdrId}/determine")
    @AuditsStudentAccess(action = "completed_sped_mdr")
    public ModelAndView completeMdr(
            @PathVariable("studentId") long studentId,
            @PathVariable("mdrId") long mdrId,
            @RequestParam(name = "mdrHeldOn", required = false) String mdrHeldOn,
            @RequestParam(name = "prong1CausedByDisability") String prong1CausedByDisability,
            @RequestParam(name = "prong2FailureToImplement") String prong2FailureToImplement,
            @RequestParam(name = "determinationRationale") String determinationRationale,
            @RequestParam(name = "specialCircumstanceIaes", required = false) String specialCircumstanceIaes,
            @RequestParam(name = "iaesMaxSchoolDays", required = false) String iaesMaxSchoolDays,
            @RequestParam(name = "iaesPlacementSummary", required = false) String iaesPlacementSummary,
            @RequestParam(name = "linkedBehaviorPlanId", required = false) String linkedBehaviorPlanId,
            @RequestParam(name = "parentSafeguardsProvidedOn", required = false) String parentSafeguardsProvidedOn,
            HttpServletRequest request,
            HttpServletResponse response) {
        web.noStore(response);
        long actor = SpedWeb.actor(request);
        SpedMdrReview existing = behaviorMdrService.getMdrReview(web.ds(), actor, mdrId);
        if (existing.studentId() != studentId) {
            throw new SpedNotFoundException("MDR review " + mdrId + " not found for student " + studentId);
        }
        behaviorMdrService.completeMdrDetermination(
                web.ds(),
                actor,
                mdrId,
                new CompleteMdrDeterminationCommand(
                        SpedWeb.parseDateOrNull(mdrHeldOn),
                        SpedWeb.ticked(prong1CausedByDisability),
                        SpedWeb.ticked(prong2FailureToImplement),
                        determinationRationale,
                        SpedWeb.clean(specialCircumstanceIaes),
                        SpedWeb.parseIntegerOrNull(iaesMaxSchoolDays),
                        SpedWeb.clean(iaesPlacementSummary),
                        SpedWeb.parseLongOrNull(linkedBehaviorPlanId),
                        SpedWeb.parseDateOrNull(parentSafeguardsProvidedOn)));
        SpedWeb.flashNotice(request, SpedWeb.NoticePage.MDR, "Manifestation determination completed.");
        return web.redirect("/students/" + studentId + "/sped/mdr/" + mdrId);
    }

    @PostMapping("/students/{studentId}/sped/plans/{planId}/behavior-plans")
    @AuditsStudentAccess(action = "saved_sped_behavior_plan")
    public ModelAndView saveBehaviorPlan(
            @PathVariable("studentId") long studentId,
            @PathVariable("planId") long planId,
            @RequestParam(name = "id", required = false) String id,
            @RequestParam(name = "planKind", defaultValue = "fba_bip") String planKind,
            @RequestParam(name = "status", defaultValue = "active") String status,
            @RequestParam(name = "effectiveOn", required = false) String effectiveOn,
            @RequestParam(name = "reviewDueOn", required = false) String reviewDueOn,
            @RequestParam(name = "targetBehaviorsJson", required = false) String targetBehaviorsJson,
            @RequestParam(name = "hypothesizedFunction", required = false) String hypothesizedFunction,
            @RequestParam(name = "preventionStrategies", required = false) String preventionStrategies,
            @RequestParam(name = "replacementBehaviors", required = false) String replacementBehaviors,
            @RequestParam(name = "responseConsequences", required = false) String responseConsequences,
            @RequestParam(name = "crisisSafetyProtocol", required = false) String crisisSafetyProtocol,
            @RequestParam(name = "appliesToHostSchools", required = false) String appliesToHostSchools,
            @RequestParam(name = "returnToMdrId", required = false) String returnToMdrId,
            @RequestParam(name = "returnTo", required = false) String returnTo,
            @RequestParam(name = "section", required = false) String section,
            @RequestParam(name = "mode", required = false) String mode,
            HttpServletRequest request,
            HttpServletResponse response) {
        web.noStore(response);
        long actor = SpedWeb.actor(request);
        behaviorMdrService.saveBehaviorPlan(
                web.ds(),
                actor,
                new SaveBehaviorPlanCommand(
                        SpedWeb.parseLongOrNull(id),
                        planId,
                        studentId,
                        planKind,
                        status,
                        SpedWeb.parseDateOrNull(effectiveOn),
                        SpedWeb.parseDateOrNull(reviewDueOn),
                        SpedWeb.clean(targetBehaviorsJson),
                        SpedWeb.clean(hypothesizedFunction),
                        SpedWeb.clean(preventionStrategies),
                        SpedWeb.clean(replacementBehaviors),
                        SpedWeb.clean(responseConsequences),
                        SpedWeb.clean(crisisSafetyProtocol),
                        SpedWeb.ticked(appliesToHostSchools)));
        Long mdrId = SpedWeb.parseLongOrNull(returnToMdrId);
        if (mdrId != null) {
            SpedWeb.flashNotice(request, SpedWeb.NoticePage.MDR, "Behavior plan saved.");
            return web.redirect("/students/" + studentId + "/sped/mdr/" + mdrId);
        }
        SpedWeb.flashNotice(request, SpedWeb.NoticePage.STUDENT, "Behavior plan saved.");
        return web.redirect(SpedWeb.planRedirectTarget(studentId, planId, returnTo, section, mode));
    }
}
