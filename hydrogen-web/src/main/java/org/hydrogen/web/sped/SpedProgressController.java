package org.hydrogen.web.sped;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.math.BigDecimal;
import java.sql.Date;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import javax.sql.DataSource;
import org.hydrogen.core.role.ConditionalOnHydrogenRole;
import org.hydrogen.core.role.HydrogenRole;
import org.hydrogen.domain.sped.PlanGoal;
import org.hydrogen.domain.sped.SpecialProgramsPhase2Models.BatchPublishProgressResult;
import org.hydrogen.domain.sped.SpecialProgramsPhase2Models.GoalProgressEntryInput;
import org.hydrogen.domain.sped.SpecialProgramsPhase2Models.GoalProgressReport;
import org.hydrogen.domain.sped.SpecialProgramsPhase2Models.SaveGoalProgressReportCommand;
import org.hydrogen.domain.sped.SpedAccessDeniedException;
import org.hydrogen.domain.sped.SpedAccessService;
import org.hydrogen.domain.sped.SpedAccessTier;
import org.hydrogen.domain.sped.SpedDistrictSettingsService;
import org.hydrogen.domain.sped.SpedGoalProgressService;
import org.hydrogen.domain.sped.SpedNotFoundException;
import org.hydrogen.domain.sped.SpedValidationException;
import org.hydrogen.domain.sped.StudentSpedWorkspace;
import org.hydrogen.domain.sped.SupportPlanService;
import org.hydrogen.domain.sped.SupportPlanSummary;
import org.hydrogen.web.audit.AuditsStudentAccess;
import org.hydrogen.web.ui.PrivacyBlurFilter;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.servlet.ModelAndView;

/**
 * Web controller for Phase 2 Periodic IEP / Section 504 Goal Progress Reports synced with district
 * {@code dbo.grading_periods}, batch portal publishing, and flat zero-egress PDF packet downloads.
 */
@Controller
@ConditionalOnHydrogenRole(HydrogenRole.WEB)
@AuditsStudentAccess(action = "sped_progress")
public class SpedProgressController {

    public record GradingPeriodOption(
            long id,
            String code,
            String name,
            LocalDate startsOn,
            LocalDate endsOn,
            String status) {}

    public record SchoolOption(long id, String name) {}

    private final SpedWeb web;
    private final SpedAccessService accessService;
    private final SpedGoalProgressService goalProgressService;
    private final SpedDistrictSettingsService settingsService;
    private final SupportPlanService planService;

    public SpedProgressController(
            SpedWeb web,
            SpedAccessService accessService,
            SpedGoalProgressService goalProgressService,
            SpedDistrictSettingsService settingsService,
            SupportPlanService planService) {
        this.web = Objects.requireNonNull(web, "web");
        this.accessService = Objects.requireNonNull(accessService, "accessService");
        this.goalProgressService = Objects.requireNonNull(goalProgressService, "goalProgressService");
        this.settingsService = Objects.requireNonNull(settingsService, "settingsService");
        this.planService = Objects.requireNonNull(planService, "planService");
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

    @GetMapping("/sped/progress")
    @AuditsStudentAccess(action = "viewed_goal_progress_desk")
    public ModelAndView progressDesk(
            @RequestParam(name = "gradingPeriodId", required = false) Long gradingPeriodId,
            @RequestParam(name = "schoolId", required = false) Long schoolId,
            @RequestParam(name = "status", required = false, defaultValue = "all") String status,
            @RequestParam(name = "planId", required = false) Long planId,
            HttpServletRequest request,
            HttpServletResponse response) {
        web.noStore(response);
        long actor = SpedWeb.actor(request);
        DataSource ds = web.ds();
        accessService.requirePermission(ds, actor, SpedAccessService.PERM_PROGRESS_MANAGE);

        long currentYearId = settingsService.resolveCurrentSchoolYearId(ds);
        List<GradingPeriodOption> gradingPeriods = loadGradingPeriods(ds, currentYearId);
        Long resolvedPeriodId = resolveGradingPeriodId(gradingPeriodId, gradingPeriods);

        List<GoalProgressReport> allReports = resolvedPeriodId != null
                ? goalProgressService.listProgressReportsForPeriod(ds, actor, schoolId, resolvedPeriodId)
                : List.of();

        String cleanStatus = (status == null || status.isBlank()) ? "all" : status.trim().toLowerCase(Locale.ROOT);
        List<GoalProgressReport> filteredReports = "all".equals(cleanStatus)
                ? allReports
                : allReports.stream().filter(r -> cleanStatus.equalsIgnoreCase(r.status())).toList();

        List<SupportPlanSummary> visiblePlans = List.of();
        try {
            visiblePlans = planService.listVisiblePlans(ds, actor, "active", null);
        } catch (SpedAccessDeniedException ignored) {
            visiblePlans = List.of();
        }
        Map<Long, SchoolOption> schoolMap = new LinkedHashMap<>();
        for (SupportPlanSummary p : visiblePlans) {
            schoolMap.putIfAbsent(p.schoolId(), new SchoolOption(p.schoolId(), p.schoolName()));
        }
        for (GoalProgressReport r : allReports) {
            schoolMap.putIfAbsent(r.schoolId(), new SchoolOption(r.schoolId(), r.schoolName()));
        }
        List<SchoolOption> schools = List.copyOf(schoolMap.values());

        SupportPlanSummary selectedPlan = resolveSelectedPlan(planId, visiblePlans);
        List<PlanGoal> selectedPlanGoals = List.of();
        if (selectedPlan != null) {
            try {
                StudentSpedWorkspace ws = planService.loadStudentWorkspace(
                        ds, actor, selectedPlan.studentId(), selectedPlan.id());
                selectedPlanGoals = ws.goals();
            } catch (SpedAccessDeniedException ignored) {
                selectedPlanGoals = List.of();
            }
        }

        int draftCount = (int) allReports.stream().filter(r -> "draft".equalsIgnoreCase(r.status())).count();
        int readyCount = (int) allReports.stream().filter(r -> "ready".equalsIgnoreCase(r.status())).count();
        int publishedCount = (int) allReports.stream().filter(GoalProgressReport::isPublished).count();
        int insufficientCount = (int) allReports.stream()
                .flatMap(r -> r.entries().stream())
                .filter(e -> "insufficient_progress".equalsIgnoreCase(e.progressCode()))
                .count();

        Map<String, Object> model = SpedWeb.model();
        model.put("districtName", web.tenant().displayName());
        model.put("privacyBlurred", PrivacyBlurFilter.isBlurred(request));
        model.put("currentPath", "/sped/progress");
        model.put("gradingPeriods", gradingPeriods);
        model.put("selectedGradingPeriodId", resolvedPeriodId);
        model.put("schools", schools);
        model.put("selectedSchoolId", schoolId != null ? schoolId : (!schools.isEmpty() ? schools.getFirst().id() : null));
        model.put("statusFilter", cleanStatus);
        model.put("reports", filteredReports);
        model.put("visiblePlans", visiblePlans);
        model.put("selectedPlan", selectedPlan);
        model.put("selectedPlanGoals", selectedPlanGoals);
        model.put("draftCount", draftCount);
        model.put("readyCount", readyCount);
        model.put("publishedCount", publishedCount);
        model.put("insufficientCount", insufficientCount);
        model.put("canPublish", accessService.canPublishProgress(ds, actor));
        SpedWeb.putPivotFlags(model, web.pivotFlags(accessService, actor));
        model.put("notice", SpedWeb.takeNotice(request, SpedWeb.NoticePage.PROGRESS));
        return web.page("sped/progress", model);
    }

    @PostMapping("/students/{studentId}/sped/plans/{planId}/progress")
    @AuditsStudentAccess(action = "saved_goal_progress")
    public ModelAndView saveGoalProgress(
            @PathVariable("studentId") long studentId,
            @PathVariable("planId") long planId,
            @RequestParam(name = "gradingPeriodId") long gradingPeriodId,
            @RequestParam(name = "status", required = false, defaultValue = "draft") String status,
            @RequestParam(name = "goalIds", required = false) List<String> goalIds,
            @RequestParam(name = "planGoalId", required = false) String planGoalId,
            @RequestParam(name = "progressCode", required = false) String progressCode,
            @RequestParam(name = "probeScoreValue", required = false) String probeScoreValue,
            @RequestParam(name = "probeScoreUnit", required = false) String probeScoreUnit,
            @RequestParam(name = "narrative", required = false) String narrative,
            HttpServletRequest request,
            HttpServletResponse response) {
        web.noStore(response);
        long actor = SpedWeb.actor(request);
        DataSource ds = web.ds();
        accessService.requirePlanTier(ds, actor, studentId, planId, SpedAccessTier.FULL_PLAN);

        List<GoalProgressEntryInput> entries = new ArrayList<>();
        if (goalIds != null && !goalIds.isEmpty()) {
            for (String rawGoalId : goalIds) {
                Long gid = SpedWeb.parseLongOrNull(rawGoalId);
                if (gid == null) {
                    continue;
                }
                String suffix = "_" + gid;
                String code = SpedWeb.clean(request.getParameter("progressCode" + suffix));
                String text = SpedWeb.clean(request.getParameter("narrative" + suffix));
                if (code == null && text == null) {
                    continue;
                }
                BigDecimal score = SpedWeb.parseBigDecimalOrNull(request.getParameter("probeScoreValue" + suffix));
                String unit = SpedWeb.clean(request.getParameter("probeScoreUnit" + suffix));
                entries.add(new GoalProgressEntryInput(gid, code, score, unit, text));
            }
        } else {
            Long singleGoalId = SpedWeb.parseLongOrNull(planGoalId);
            if (singleGoalId != null) {
                entries.add(new GoalProgressEntryInput(
                        singleGoalId,
                        SpedWeb.clean(progressCode),
                        SpedWeb.parseBigDecimalOrNull(probeScoreValue),
                        SpedWeb.clean(probeScoreUnit),
                        SpedWeb.clean(narrative)));
            }
        }

        if (entries.isEmpty()) {
            throw new SpedValidationException("Provide at least one goal progress entry.");
        }

        goalProgressService.saveProgressReport(
                ds, actor, new SaveGoalProgressReportCommand(planId, gradingPeriodId, status, entries));
        SpedWeb.flashNotice(request, SpedWeb.NoticePage.PROGRESS, "Goal progress report saved.");
        return web.redirect("/sped/progress?gradingPeriodId=" + gradingPeriodId + "&planId=" + planId);
    }

    @PostMapping("/sped/progress/publish-batch")
    @AuditsStudentAccess(action = "published_goal_progress_batch")
    public ModelAndView publishBatch(
            @RequestParam(name = "schoolId") long schoolId,
            @RequestParam(name = "gradingPeriodId") long gradingPeriodId,
            @RequestParam(name = "languageCode", required = false, defaultValue = "en") String languageCode,
            HttpServletRequest request,
            HttpServletResponse response) {
        web.noStore(response);
        long actor = SpedWeb.actor(request);
        BatchPublishProgressResult result = goalProgressService.batchPublishToPortal(
                web.ds(), web.tenant().displayName(), actor, schoolId, gradingPeriodId, languageCode);
        SpedWeb.flashNotice(
                request,
                SpedWeb.NoticePage.PROGRESS,
                "Published " + result.publishedCount() + " goal progress report(s) to the family portal.");
        return web.redirect("/sped/progress?gradingPeriodId=" + gradingPeriodId);
    }

    @GetMapping("/students/{studentId}/sped/progress/{reportId}/pdf")
    @AuditsStudentAccess(action = "downloaded_goal_progress_pdf")
    public ResponseEntity<byte[]> downloadProgressPdf(
            @PathVariable("studentId") long studentId,
            @PathVariable("reportId") long reportId,
            @RequestParam(name = "lang", required = false, defaultValue = "en") String languageCode,
            HttpServletRequest request,
            HttpServletResponse response) {
        web.noStore(response);
        long actor = SpedWeb.actor(request);
        String lang = (languageCode == null || languageCode.isBlank())
                ? "en"
                : languageCode.trim().toLowerCase(Locale.ROOT);
        byte[] pdfBytes = goalProgressService.renderProgressReportPdf(
                web.ds(), web.tenant().displayName(), actor, studentId, reportId, lang);
        return SpedWeb.pdfResponse("goal-progress-" + reportId + "-" + lang + ".pdf", pdfBytes);
    }

    // ---- Helpers -------------------------------------------------------------------------------------

    private static List<GradingPeriodOption> loadGradingPeriods(DataSource ds, long schoolYearId) {
        JdbcClient jdbc = JdbcClient.create(ds);
        String sql = schoolYearId > 0
                ? "SELECT id, code, name, starts_on, ends_on, status FROM dbo.grading_periods WHERE school_year_id = ? ORDER BY starts_on ASC, id ASC"
                : "SELECT id, code, name, starts_on, ends_on, status FROM dbo.grading_periods ORDER BY starts_on DESC, id DESC";
        var spec = schoolYearId > 0 ? jdbc.sql(sql).param(schoolYearId) : jdbc.sql(sql);
        return spec.query((rs, n) -> {
            Date s = rs.getDate("starts_on");
            Date e = rs.getDate("ends_on");
            return new GradingPeriodOption(
                    rs.getLong("id"),
                    rs.getString("code"),
                    rs.getString("name"),
                    s == null ? null : s.toLocalDate(),
                    e == null ? null : e.toLocalDate(),
                    rs.getString("status"));
        }).list();
    }

    private static Long resolveGradingPeriodId(Long requestedId, List<GradingPeriodOption> periods) {
        if (requestedId != null && requestedId > 0) {
            return requestedId;
        }
        return periods.isEmpty() ? null : periods.getFirst().id();
    }

    private static SupportPlanSummary resolveSelectedPlan(Long requestedPlanId, List<SupportPlanSummary> plans) {
        if (plans.isEmpty()) {
            return null;
        }
        if (requestedPlanId != null && requestedPlanId > 0) {
            for (SupportPlanSummary p : plans) {
                if (p.id() == requestedPlanId) {
                    return p;
                }
            }
        }
        return plans.getFirst();
    }
}
