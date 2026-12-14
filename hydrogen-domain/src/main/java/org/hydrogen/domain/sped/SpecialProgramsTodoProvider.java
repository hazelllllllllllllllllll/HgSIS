package org.hydrogen.domain.sped;

import java.math.BigDecimal;
import java.sql.Date;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import javax.sql.DataSource;
import org.hydrogen.domain.home.HomeReach;
import org.hydrogen.domain.home.TodoItem;
import org.hydrogen.domain.home.TodoSeverity;
import org.hydrogen.domain.sped.SpedAccessService.ComplianceScope;
import org.hydrogen.domain.sped.SpecialProgramsModels.SpedDistrictSettings;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Evaluates Phase 1 and Phase 2 Special Programs Smart Home To-Dos, gated fail-closed on
 * {@code dbo.district_modules('special_ed') = 1} and strictly scoped to enrollment reach
 * ({@code sped_director}, {@code special_programs_director}, {@code school_admin}), active
 * {@code iep_caseload} ({@code case_manager}), active {@code dbo.plan_service_providers} assignments
 * ({@code related_service_provider}, {@code reach = 'none'}), or active classroom rosters ({@code teacher}):
 * <ol>
 *   <li>{@code iep_review_due} ({@code todos.iep_review_due}): active IEP/504 annual reviews overdue or due soon;</li>
 *   <li>{@code reeval_due} ({@code todos.reeval_due}): active IEP/504 triennial re-evaluations overdue or due soon;</li>
 *   <li>{@code sped_eval_deadlines} ({@code todos.sped_eval_deadlines}): 10-school-day referral notice deadlines
 *       and 30-school-day evaluation deadlines overdue or approaching;</li>
 *   <li>{@code sped_mdr_alerts} ({@code todos.sped_mdr_alerts}): open IDEA 10-day MDR reviews or cumulative
 *       {@code V014} removals approaching ({@code >= 7.00}) or reaching ({@code >= 10.00}) the MDR threshold;</li>
 *   <li>{@code sped_service_variance} ({@code todos.sped_service_variance}): missed/under-delivered related-service
 *       minutes, makeup-minute balances, and pending clinical supervisor co-signs;</li>
 *   <li>{@code sped_progress_and_receipts} ({@code todos.sped_progress_and_receipts}): unpublished grading-period
 *       IEP goal progress reports and unacknowledged teacher Tier-1 accommodation read-receipts.</li>
 * </ol>
 *
 * <p><strong>Zero-PII invariant:</strong> Returns counts, urgency severity, and deep links ONLY — NEVER
 * student names, SIS IDs, or disability codes.
 */
public final class SpecialProgramsTodoProvider {

    public static final String PERM_IEP_REVIEW_DUE = "todos.iep_review_due";
    public static final String PERM_REEVAL_DUE = "todos.reeval_due";
    public static final String PERM_EVAL_DEADLINES = "todos.sped_eval_deadlines";
    public static final String PERM_MDR_ALERTS = "todos.sped_mdr_alerts";
    public static final String PERM_SERVICE_VARIANCE = "todos.sped_service_variance";
    public static final String PERM_PROGRESS_AND_RECEIPTS = "todos.sped_progress_and_receipts";

    public static final String RULE_IEP_REVIEW_DUE = "iep_review_due";
    public static final String RULE_REEVAL_DUE = "reeval_due";
    public static final String RULE_EVAL_DEADLINES = "sped_eval_deadlines";
    public static final String RULE_MDR_ALERTS = "sped_mdr_alerts";
    public static final String RULE_SERVICE_VARIANCE = "sped_service_variance";
    public static final String RULE_PROGRESS_AND_RECEIPTS = "sped_progress_and_receipts";

    private static final Set<String> RULE_IDS = Set.of(
            RULE_IEP_REVIEW_DUE,
            RULE_REEVAL_DUE,
            RULE_EVAL_DEADLINES,
            RULE_MDR_ALERTS,
            RULE_SERVICE_VARIANCE,
            RULE_PROGRESS_AND_RECEIPTS);

    private static final int REFERRAL_LOOKAHEAD_DAYS = 5;
    private static final int EVAL_LOOKAHEAD_DAYS = 14;
    private static final int PROGRESS_LOOKAHEAD_DAYS = 14;
    private static final int COSIGN_CRITICAL_AGE_DAYS = 7;

    private final SpedAccessService accessService;
    private final SpedDistrictSettingsService settingsService;

    public SpecialProgramsTodoProvider(
            SpedAccessService accessService, SpedDistrictSettingsService settingsService) {
        this.accessService = Objects.requireNonNull(accessService, "accessService");
        this.settingsService = Objects.requireNonNull(settingsService, "settingsService");
    }

    public SpecialProgramsTodoProvider() {
        this(new SpedAccessService(), new SpedDistrictSettingsService(new SpedAccessService()));
    }

    public static boolean hasRule(String ruleId) {
        return ruleId != null && RULE_IDS.contains(ruleId);
    }

    public boolean hasAnyPermission(HomeReach reach) {
        if (reach == null) {
            return false;
        }
        return reach.hasPermission(PERM_IEP_REVIEW_DUE)
                || reach.hasPermission(PERM_REEVAL_DUE)
                || reach.hasPermission(PERM_EVAL_DEADLINES)
                || reach.hasPermission(PERM_MDR_ALERTS)
                || reach.hasPermission(PERM_SERVICE_VARIANCE)
                || reach.hasPermission(PERM_PROGRESS_AND_RECEIPTS);
    }

    public List<TodoItem> evaluate(DataSource ds, HomeReach reach, LocalDate today) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(reach, "reach");
        Objects.requireNonNull(today, "today");
        JdbcClient jdbc = JdbcClient.create(ds);
        long schoolYear = jdbc.sql("SELECT TOP (1) id FROM dbo.school_years ORDER BY is_current DESC, starts_on DESC, id DESC")
                .query(Long.class)
                .optional()
                .orElse(0L);
        if (schoolYear <= 0) {
            return List.of();
        }
        Map<Long, String> schoolNames = new HashMap<>();
        jdbc.sql("SELECT id, name FROM dbo.schools").query((rs, n) -> {
            schoolNames.put(rs.getLong("id"), rs.getString("name"));
            return null;
        }).list();
        return evaluate(ds, reach, schoolYear, today, schoolNames);
    }

    public List<TodoItem> evaluate(
            DataSource ds, HomeReach reach, long schoolYear, LocalDate today, Map<Long, String> schoolNames) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(reach, "reach");
        Objects.requireNonNull(today, "today");
        if (schoolYear <= 0 || !hasAnyPermission(reach) || !accessService.isModuleEnabled(ds)) {
            return List.of();
        }
        Map<Long, String> names = schoolNames == null ? Map.of() : schoolNames;
        SpedDistrictSettings settings = settingsService.getSettings(ds);
        List<TodoItem> out = new ArrayList<>();
        out.addAll(evalIepReviewDue(ds, reach, schoolYear, today, settings, names));
        out.addAll(evalReevalDue(ds, reach, schoolYear, today, settings, names));
        out.addAll(evalReferralAndEvaluationDeadlines(ds, reach, schoolYear, today, names));
        out.addAll(evalMdrAlerts(ds, reach, schoolYear, settings, names));
        out.addAll(evalServiceVariance(ds, reach, schoolYear, today, names));
        out.addAll(evalProgressAndReceipts(ds, reach, schoolYear, today, names));
        return out;
    }

    public List<TodoItem> evaluateRule(
            DataSource ds,
            HomeReach reach,
            long schoolYear,
            LocalDate today,
            Map<Long, String> schoolNames,
            String ruleId) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(reach, "reach");
        Objects.requireNonNull(today, "today");
        if (schoolYear <= 0 || !hasRule(ruleId) || !accessService.isModuleEnabled(ds)) {
            return List.of();
        }
        Map<Long, String> names = schoolNames == null ? Map.of() : schoolNames;
        SpedDistrictSettings settings = settingsService.getSettings(ds);
        return switch (ruleId) {
            case RULE_IEP_REVIEW_DUE -> evalIepReviewDue(ds, reach, schoolYear, today, settings, names);
            case RULE_REEVAL_DUE -> evalReevalDue(ds, reach, schoolYear, today, settings, names);
            case RULE_EVAL_DEADLINES -> evalReferralAndEvaluationDeadlines(ds, reach, schoolYear, today, names);
            case RULE_MDR_ALERTS -> evalMdrAlerts(ds, reach, schoolYear, settings, names);
            case RULE_SERVICE_VARIANCE -> evalServiceVariance(ds, reach, schoolYear, today, names);
            case RULE_PROGRESS_AND_RECEIPTS -> evalProgressAndReceipts(ds, reach, schoolYear, today, names);
            default -> List.of();
        };
    }

    // ---- Rule 1: IEP / 504 Annual Reviews Due ----------------------------------------------------------

    private List<TodoItem> evalIepReviewDue(
            DataSource ds,
            HomeReach reach,
            long schoolYear,
            LocalDate today,
            SpedDistrictSettings settings,
            Map<Long, String> schoolNames) {
        if (!reach.hasPermission(PERM_IEP_REVIEW_DUE)) {
            return List.of();
        }
        ComplianceScope scope = accessService.resolveComplianceScope(ds, reach.userId(), PERM_IEP_REVIEW_DUE);
        if (!scope.hasAccess()) {
            return List.of();
        }
        LocalDate earlyCutoff = today.plusDays(settings.annualReviewEarlyWarnDays());
        LocalDate warnCutoff = today.plusDays(settings.annualReviewWarnDays());

        List<Object> params = new ArrayList<>();
        StringBuilder sql = new StringBuilder("""
                SELECT sp.school_id,
                       COUNT(*) AS total_cnt,
                       SUM(CASE WHEN sp.annual_review_due_on < ? THEN 1 ELSE 0 END) AS overdue_cnt,
                       SUM(CASE WHEN sp.annual_review_due_on <= ? THEN 1 ELSE 0 END) AS warn_cnt
                FROM dbo.support_plans sp
                WHERE sp.status = N'active'
                  AND sp.plan_type IN (N'iep', N'plan_504')
                  AND sp.annual_review_due_on IS NOT NULL
                  AND sp.annual_review_due_on <= ?
                """);
        params.add(Date.valueOf(today));
        params.add(Date.valueOf(warnCutoff));
        params.add(Date.valueOf(earlyCutoff));

        if (!appendPlanScope(sql, params, scope, reach.userId(), "sp.school_id", "sp.id", "sp.case_manager_user_id")) {
            return List.of();
        }
        sql.append(" GROUP BY sp.school_id");

        Map<Long, TripleCount> counts = queryTripleCounts(JdbcClient.create(ds), sql.toString(), params);
        return emitScopedItems(
                RULE_IEP_REVIEW_DUE,
                "IEP & 504 annual reviews due",
                "active support plan(s) have an overdue or upcoming annual review deadline.",
                "/sped/deadlines?type=annual_review",
                scope,
                schoolYear,
                schoolNames,
                counts);
    }

    // ---- Rule 2: Triennial Re-Evaluations Due ----------------------------------------------------------

    private List<TodoItem> evalReevalDue(
            DataSource ds,
            HomeReach reach,
            long schoolYear,
            LocalDate today,
            SpedDistrictSettings settings,
            Map<Long, String> schoolNames) {
        if (!reach.hasPermission(PERM_REEVAL_DUE)) {
            return List.of();
        }
        ComplianceScope scope = accessService.resolveComplianceScope(ds, reach.userId(), PERM_REEVAL_DUE);
        if (!scope.hasAccess()) {
            return List.of();
        }
        LocalDate triCutoff = today.plusDays(settings.triennialWarnDays());
        LocalDate warnCutoff = today.plusDays(settings.annualReviewWarnDays());

        List<Object> params = new ArrayList<>();
        StringBuilder sql = new StringBuilder("""
                SELECT sp.school_id,
                       COUNT(*) AS total_cnt,
                       SUM(CASE WHEN sp.reeval_due_on < ? THEN 1 ELSE 0 END) AS overdue_cnt,
                       SUM(CASE WHEN sp.reeval_due_on <= ? THEN 1 ELSE 0 END) AS warn_cnt
                FROM dbo.support_plans sp
                WHERE sp.status = N'active'
                  AND sp.plan_type IN (N'iep', N'plan_504')
                  AND sp.reeval_due_on IS NOT NULL
                  AND sp.reeval_due_on <= ?
                """);
        params.add(Date.valueOf(today));
        params.add(Date.valueOf(warnCutoff));
        params.add(Date.valueOf(triCutoff));

        if (!appendPlanScope(sql, params, scope, reach.userId(), "sp.school_id", "sp.id", "sp.case_manager_user_id")) {
            return List.of();
        }
        sql.append(" GROUP BY sp.school_id");

        Map<Long, TripleCount> counts = queryTripleCounts(JdbcClient.create(ds), sql.toString(), params);
        return emitScopedItems(
                RULE_REEVAL_DUE,
                "Triennial re-evaluations due",
                "active support plan(s) have an overdue or upcoming triennial re-evaluation deadline.",
                "/sped/deadlines?type=triennial_reeval",
                scope,
                schoolYear,
                schoolNames,
                counts);
    }

    // ---- Rule 3: Child Find Referral Notice & Evaluation Statutory Deadlines ---------------------------

    private List<TodoItem> evalReferralAndEvaluationDeadlines(
            DataSource ds,
            HomeReach reach,
            long schoolYear,
            LocalDate today,
            Map<Long, String> schoolNames) {
        if (!reach.hasPermission(PERM_EVAL_DEADLINES)) {
            return List.of();
        }
        ComplianceScope scope = accessService.resolveComplianceScope(ds, reach.userId(), PERM_EVAL_DEADLINES);
        if (!scope.hasAccess()) {
            return List.of();
        }

        JdbcClient jdbc = JdbcClient.create(ds);
        Map<Long, TripleCount> merged = new LinkedHashMap<>();

        // 3a. Open referrals due within 5 days or overdue
        List<Object> refParams = new ArrayList<>();
        StringBuilder refSql = new StringBuilder("""
                SELECT r.school_id,
                       COUNT(*) AS total_cnt,
                       SUM(CASE WHEN r.response_due_on < ? THEN 1 ELSE 0 END) AS overdue_cnt,
                       COUNT(*) AS warn_cnt
                FROM dbo.sped_referrals r
                WHERE r.status IN (N'received', N'reed_in_progress', N'consent_requested')
                  AND r.response_due_on <= ?
                """);
        refParams.add(Date.valueOf(today));
        refParams.add(Date.valueOf(today.plusDays(REFERRAL_LOOKAHEAD_DAYS)));
        if (appendStudentEntityScope(refSql, refParams, scope, reach.userId(),
                "r.school_id", "r.student_id", "r.assigned_user_id")) {
            refSql.append(" GROUP BY r.school_id");
            mergeCounts(merged, queryTripleCounts(jdbc, refSql.toString(), refParams));
        }

        // 3b. Open evaluations due within 14 days or overdue
        List<Object> evalParams = new ArrayList<>();
        StringBuilder evalSql = new StringBuilder("""
                SELECT e.school_id,
                       COUNT(*) AS total_cnt,
                       SUM(CASE WHEN COALESCE(e.mutually_extended_due_on, e.statutory_due_on) < ? THEN 1 ELSE 0 END) AS overdue_cnt,
                       COUNT(*) AS warn_cnt
                FROM dbo.sped_evaluations e
                WHERE e.status IN (N'reed_open', N'awaiting_consent', N'assessing', N'met_complete')
                  AND COALESCE(e.mutually_extended_due_on, e.statutory_due_on) IS NOT NULL
                  AND COALESCE(e.mutually_extended_due_on, e.statutory_due_on) <= ?
                """);
        evalParams.add(Date.valueOf(today));
        evalParams.add(Date.valueOf(today.plusDays(EVAL_LOOKAHEAD_DAYS)));
        if (appendStudentEntityScope(evalSql, evalParams, scope, reach.userId(),
                "e.school_id", "e.student_id", "e.lead_evaluator_user_id")) {
            evalSql.append(" GROUP BY e.school_id");
            mergeCounts(merged, queryTripleCounts(jdbc, evalSql.toString(), evalParams));
        }

        return emitScopedItems(
                RULE_EVAL_DEADLINES,
                "Referral & evaluation deadlines",
                "Child Find referral or evaluation deadline(s) are overdue or approaching.",
                "/sped/deadlines?type=evaluation_due",
                scope,
                schoolYear,
                schoolNames,
                merged);
    }

    // ---- Rule 4: IDEA 10-Day MDR Removal Alerts --------------------------------------------------------

    private List<TodoItem> evalMdrAlerts(
            DataSource ds,
            HomeReach reach,
            long schoolYear,
            SpedDistrictSettings settings,
            Map<Long, String> schoolNames) {
        if (!reach.hasPermission(PERM_MDR_ALERTS)) {
            return List.of();
        }
        ComplianceScope scope = accessService.resolveComplianceScope(ds, reach.userId(), PERM_MDR_ALERTS);
        if (!scope.hasAccess()) {
            return List.of();
        }

        JdbcClient jdbc = JdbcClient.create(ds);
        Map<Long, TripleCount> merged = new LinkedHashMap<>();

        // 4a. Open or scheduled MDR reviews (always CRITICAL)
        List<Object> mdrParams = new ArrayList<>();
        StringBuilder mdrSql = new StringBuilder("""
                SELECT m.school_id,
                       COUNT(*) AS total_cnt,
                       COUNT(*) AS overdue_cnt,
                       COUNT(*) AS warn_cnt
                FROM dbo.sped_mdr_reviews m
                WHERE m.status IN (N'open', N'scheduled')
                """);
        if (appendStudentEntityScope(mdrSql, mdrParams, scope, reach.userId(),
                "m.school_id", "m.student_id", "m.lead_user_id")) {
            mdrSql.append(" GROUP BY m.school_id");
            mergeCounts(merged, queryTripleCounts(jdbc, mdrSql.toString(), mdrParams));
        }

        // 4b. Active IEP/504 (or open eval) students approaching (7.00-9.99) or at (>= 10.00) threshold without open MDR
        BigDecimal approaching = settings.mdrApproachingRemovalDays();
        BigDecimal trigger = settings.mdrTriggerRemovalDays();
        List<Object> remParams = new ArrayList<>();
        remParams.add(trigger);
        remParams.add(schoolYear);
        StringBuilder remSql = new StringBuilder("""
                SELECT x.school_id,
                       COUNT(*) AS total_cnt,
                       SUM(CASE WHEN x.total_days >= ? THEN 1 ELSE 0 END) AS overdue_cnt,
                       COUNT(*) AS warn_cnt
                FROM (
                    SELECT di.school_id, da.student_id,
                           CAST(SUM(da.removal_days) AS DECIMAL(5,2)) AS total_days
                    FROM dbo.discipline_actions da
                    JOIN dbo.discipline_incidents di ON di.id = da.incident_id
                    WHERE di.school_year_id = ?
                      AND (
                          EXISTS (
                              SELECT 1 FROM dbo.support_plans sp
                              WHERE sp.student_id = da.student_id
                                AND sp.plan_type IN (N'iep', N'plan_504')
                                AND sp.status = N'active'
                          )
                          OR EXISTS (
                              SELECT 1 FROM dbo.sped_evaluations ev
                              WHERE ev.student_id = da.student_id
                                AND ev.status IN (N'reed_open', N'awaiting_consent', N'assessing', N'met_complete')
                          )
                      )
                      AND NOT EXISTS (
                          SELECT 1 FROM dbo.sped_mdr_reviews m
                          WHERE m.student_id = da.student_id
                            AND m.school_year_id = di.school_year_id
                            AND m.status IN (N'open', N'scheduled')
                      )
                """);
        if (appendStudentOnlyScope(remSql, remParams, scope, reach.userId(), "di.school_id", "da.student_id")) {
            remSql.append(" GROUP BY di.school_id, da.student_id HAVING SUM(da.removal_days) >= ?) x GROUP BY x.school_id");
            remParams.add(approaching);
            mergeCounts(merged, queryTripleCounts(jdbc, remSql.toString(), remParams));
        }

        return emitScopedItems(
                RULE_MDR_ALERTS,
                "IDEA 10-day MDR removal alerts",
                "Special Education removal alert(s) require MDR review or approaching-threshold monitoring.",
                "/sped/mdr",
                scope,
                schoolYear,
                schoolNames,
                merged);
    }

    // ---- Rule 5: Related-Service Variance & Pending Clinical Co-Signs (Phase 2) ------------------------

    private List<TodoItem> evalServiceVariance(
            DataSource ds,
            HomeReach reach,
            long schoolYear,
            LocalDate today,
            Map<Long, String> schoolNames) {
        if (!reach.hasPermission(PERM_SERVICE_VARIANCE)) {
            return List.of();
        }
        ComplianceScope scope = accessService.resolveComplianceScope(ds, reach.userId(), PERM_SERVICE_VARIANCE);
        if (!scope.hasAccess()) {
            return List.of();
        }

        JdbcClient jdbc = JdbcClient.create(ds);
        Map<Long, TripleCount> merged = new LinkedHashMap<>();

        // 5a. Missed/under-delivered service lines & makeup minutes owed
        List<Object> varParams = new ArrayList<>();
        StringBuilder varSql = new StringBuilder("""
                SELECT x.school_id,
                       COUNT(*) AS total_cnt,
                       SUM(CASE WHEN x.makeup_owed > 0.00 THEN 1 ELSE 0 END) AS overdue_cnt,
                       COUNT(*) AS warn_cnt
                FROM (
                    SELECT sp.school_id,
                           psm.id,
                           psm.minutes_per_period,
                           CAST(COALESCE(SUM(s.delivered_minutes), 0.00) AS DECIMAL(9,2)) AS delivered_mins,
                           CAST(COALESCE(SUM(s.makeup_owed_minutes), 0.00) AS DECIMAL(9,2)) AS makeup_owed
                    FROM dbo.plan_service_minutes psm
                    JOIN dbo.support_plans sp ON sp.id = psm.support_plan_id
                    JOIN dbo.sped_service_delivery_sessions s
                      ON s.plan_service_minutes_id = psm.id
                     AND s.voided_at IS NULL
                    WHERE sp.status = N'active'
                      AND psm.active = 1
                """);
        if (appendPlanScope(varSql, varParams, scope, reach.userId(), "sp.school_id", "sp.id", "sp.case_manager_user_id")) {
            varSql.append("""
                    GROUP BY sp.school_id, psm.id, psm.minutes_per_period
                    HAVING SUM(s.makeup_owed_minutes) > 0.00
                        OR SUM(s.delivered_minutes) < psm.minutes_per_period
                ) x
                GROUP BY x.school_id
                """);
            mergeCounts(merged, queryTripleCounts(jdbc, varSql.toString(), varParams));
        }

        // 5b. Pending clinical supervisor co-signs
        LocalDate criticalCutoff = today.minusDays(COSIGN_CRITICAL_AGE_DAYS);
        List<Object> cosignParams = new ArrayList<>();
        cosignParams.add(Date.valueOf(criticalCutoff));
        StringBuilder cosignSql = new StringBuilder("""
                SELECT s.school_id,
                       COUNT(*) AS total_cnt,
                       SUM(CASE WHEN s.session_date < ? THEN 1 ELSE 0 END) AS overdue_cnt,
                       COUNT(*) AS warn_cnt
                FROM dbo.sped_service_delivery_sessions s
                JOIN dbo.support_plans sp ON sp.id = s.support_plan_id
                WHERE s.voided_at IS NULL
                  AND s.cosign_status = N'pending_cosign'
                """);
        boolean canRunCosign = false;
        if (scope.districtWide()) {
            canRunCosign = true;
        } else if (!scope.schoolIds().isEmpty()) {
            cosignSql.append(" AND (s.school_id IN (");
            appendPlaceholders(cosignSql, scope.schoolIds().size());
            cosignSql.append(") OR EXISTS (SELECT 1 FROM dbo.plan_service_providers psp"
                    + " WHERE psp.support_plan_id = s.support_plan_id"
                    + "   AND psp.provider_user_id = s.provider_user_id"
                    + "   AND psp.supervisor_user_id = ?"
                    + "   AND psp.active = 1))");
            cosignParams.addAll(scope.schoolIds());
            cosignParams.add(reach.userId());
            canRunCosign = true;
        } else if (scope.caseloadOnly()) {
            cosignSql.append(" AND (sp.case_manager_user_id = ? OR s.provider_user_id = ?)");
            cosignParams.add(reach.userId());
            cosignParams.add(reach.userId());
            canRunCosign = true;
        } else if (scope.providerOnly()) {
            cosignSql.append(" AND (s.provider_user_id = ? OR EXISTS (SELECT 1 FROM dbo.plan_service_providers psp"
                    + " WHERE psp.support_plan_id = s.support_plan_id"
                    + "   AND psp.provider_user_id = s.provider_user_id"
                    + "   AND psp.supervisor_user_id = ?"
                    + "   AND psp.active = 1))");
            cosignParams.add(reach.userId());
            cosignParams.add(reach.userId());
            canRunCosign = true;
        }
        if (canRunCosign) {
            cosignSql.append(" GROUP BY s.school_id");
            mergeCounts(merged, queryTripleCounts(jdbc, cosignSql.toString(), cosignParams));
        }

        return emitScopedItems(
                RULE_SERVICE_VARIANCE,
                "Service minutes & co-sign alerts",
                "related-service delivery shortfall(s), makeup-minute balance(s), or pending clinical co-sign(s) need attention.",
                "/sped/services",
                scope,
                schoolYear,
                schoolNames,
                merged);
    }

    // ---- Rule 6: Unpublished Goal Progress Reports & Unacknowledged Teacher Receipts (Phase 2) ---------

    private List<TodoItem> evalProgressAndReceipts(
            DataSource ds,
            HomeReach reach,
            long schoolYear,
            LocalDate today,
            Map<Long, String> schoolNames) {
        if (!reach.hasPermission(PERM_PROGRESS_AND_RECEIPTS)) {
            return List.of();
        }

        JdbcClient jdbc = JdbcClient.create(ds);
        List<TodoItem> out = new ArrayList<>();

        // 6a. Case manager / director scope: unpublished grading-period progress reports & unacknowledged receipts
        ComplianceScope scope = accessService.resolveComplianceScope(ds, reach.userId(), PERM_PROGRESS_AND_RECEIPTS);
        if (scope.hasAccess()) {
            Map<Long, TripleCount> merged = new LinkedHashMap<>();

            // Unpublished draft/ready progress reports
            List<Object> draftParams = new ArrayList<>();
            draftParams.add(Date.valueOf(today));
            draftParams.add(schoolYear);
            StringBuilder draftSql = new StringBuilder("""
                    SELECT r.school_id,
                           COUNT(*) AS total_cnt,
                           SUM(CASE WHEN gp.ends_on < ? THEN 1 ELSE 0 END) AS overdue_cnt,
                           COUNT(*) AS warn_cnt
                    FROM dbo.sped_goal_progress_reports r
                    JOIN dbo.support_plans sp ON sp.id = r.support_plan_id
                    JOIN dbo.grading_periods gp ON gp.id = r.grading_period_id
                    WHERE gp.school_year_id = ?
                      AND sp.status = N'active'
                      AND (r.status <> N'published' OR r.published_to_portal = 0)
                    """);
            if (appendPlanScope(draftSql, draftParams, scope, reach.userId(), "r.school_id", "r.support_plan_id", "sp.case_manager_user_id")) {
                draftSql.append(" GROUP BY r.school_id");
                mergeCounts(merged, queryTripleCounts(jdbc, draftSql.toString(), draftParams));
            }

            // Missing progress reports for active plans with active goals in due/overdue grading periods
            List<Object> missingParams = new ArrayList<>();
            missingParams.add(Date.valueOf(today));
            missingParams.add(schoolYear);
            missingParams.add(Date.valueOf(today.plusDays(PROGRESS_LOOKAHEAD_DAYS)));
            StringBuilder missingSql = new StringBuilder("""
                    SELECT sp.school_id,
                           COUNT(*) AS total_cnt,
                           SUM(CASE WHEN gp.ends_on < ? THEN 1 ELSE 0 END) AS overdue_cnt,
                           COUNT(*) AS warn_cnt
                    FROM dbo.support_plans sp
                    JOIN dbo.grading_periods gp
                      ON gp.school_year_id = ?
                     AND (gp.school_id IS NULL OR gp.school_id = sp.school_id)
                     AND gp.ends_on <= ?
                    WHERE sp.status = N'active'
                      AND sp.plan_type IN (N'iep', N'plan_504')
                      AND EXISTS (SELECT 1 FROM dbo.plan_goals pg WHERE pg.support_plan_id = sp.id AND pg.active = 1)
                      AND NOT EXISTS (
                          SELECT 1 FROM dbo.sped_goal_progress_reports r
                          WHERE r.support_plan_id = sp.id AND r.grading_period_id = gp.id
                      )
                    """);
            if (appendPlanScope(missingSql, missingParams, scope, reach.userId(), "sp.school_id", "sp.id", "sp.case_manager_user_id")) {
                missingSql.append(" GROUP BY sp.school_id");
                mergeCounts(merged, queryTripleCounts(jdbc, missingSql.toString(), missingParams));
            }

            // Unacknowledged teacher accommodation receipts for active plans in scope
            mergeCounts(merged, countUnacknowledgedReceiptsInScope(jdbc, scope, reach.userId(), schoolYear, today));

            out.addAll(emitScopedItems(
                    RULE_PROGRESS_AND_RECEIPTS,
                    "IEP progress & accommodation receipts",
                    "unpublished goal progress report(s) or unacknowledged teacher accommodation receipt(s) need attention.",
                    "/sped/progress",
                    scope,
                    schoolYear,
                    schoolNames,
                    merged));
        }

        // 6b. Teacher Tier-1 own_classes scope: unacknowledged accommodations for students on my roster
        if (!reach.teacherScope(PERM_PROGRESS_AND_RECEIPTS).isEmpty()) {
            long unackPlans = countUnacknowledgedPlansForTeacher(jdbc, reach.userId(), schoolYear, today);
            if (unackPlans > 0) {
                String key = RULE_PROGRESS_AND_RECEIPTS + ":y" + schoolYear + ":own:c" + unackPlans;
                out.add(new TodoItem(
                        key,
                        RULE_PROGRESS_AND_RECEIPTS,
                        "Student accommodations awaiting receipt",
                        unackPlans + " assigned student support plan(s) have active accommodations awaiting your read-receipt acknowledgment.",
                        TodoSeverity.WARNING,
                        unackPlans,
                        "/sped/accommodations/my-receipts",
                        null,
                        "My classes",
                        false,
                        null,
                        false,
                        true));
            }
        }

        return out;
    }

    private Map<Long, TripleCount> countUnacknowledgedReceiptsInScope(
            JdbcClient jdbc, ComplianceScope scope, long userId, long schoolYear, LocalDate today) {
        record PlanTeacherPair(long supportPlanId, long schoolId, long teacherUserId) {}
        List<Object> params = new ArrayList<>();
        params.add(Date.valueOf(today));
        params.add(schoolYear);
        params.add(Date.valueOf(today));
        params.add(Date.valueOf(today));
        StringBuilder sql = new StringBuilder("""
                SELECT DISTINCT sp.id AS support_plan_id,
                                sp.school_id,
                                stch.user_id AS teacher_user_id
                FROM dbo.support_plans sp
                JOIN dbo.student_schedules ss
                  ON ss.student_id = sp.student_id
                 AND ss.status = N'active'
                 AND (ss.end_date IS NULL OR ss.end_date >= ?)
                JOIN dbo.sections sec
                  ON sec.id = ss.section_id
                 AND sec.active = 1
                 AND sec.school_year_id = ?
                JOIN dbo.section_teachers stch
                  ON stch.section_id = sec.id
                 AND stch.active = 1
                 AND (stch.starts_on IS NULL OR stch.starts_on <= ?)
                 AND (stch.ends_on IS NULL OR stch.ends_on >= ?)
                JOIN dbo.users tu ON tu.id = stch.user_id AND tu.status = N'active'
                WHERE sp.status = N'active'
                  AND EXISTS (SELECT 1 FROM dbo.plan_accommodations pa WHERE pa.support_plan_id = sp.id AND pa.active = 1)
                """);
        if (!appendPlanScope(sql, params, scope, userId, "sp.school_id", "sp.id", "sp.case_manager_user_id")) {
            return Map.of();
        }
        List<PlanTeacherPair> pairs = jdbc.sql(sql.toString())
                .params(params)
                .query((rs, n) -> new PlanTeacherPair(
                        rs.getLong("support_plan_id"),
                        rs.getLong("school_id"),
                        rs.getLong("teacher_user_id")))
                .list();
        if (pairs.isEmpty()) {
            return Map.of();
        }

        Map<Long, String> shaByPlan = new HashMap<>();
        Map<Long, Set<Long>> ackedTeachersByPlan = new HashMap<>();
        for (PlanTeacherPair p : pairs) {
            shaByPlan.computeIfAbsent(p.supportPlanId(), pid -> {
                String sha = SpedAccommodationReceiptService.computePlanRevisionSha256(jdbc, pid);
                Set<Long> acked = new HashSet<>(jdbc.sql("""
                                SELECT teacher_user_id
                                FROM dbo.plan_accommodation_receipts
                                WHERE support_plan_id = ?
                                  AND plan_revision_sha256 = ?
                                """)
                        .params(pid, sha)
                        .query(Long.class)
                        .list());
                ackedTeachersByPlan.put(pid, acked);
                return sha;
            });
        }

        Map<Long, Long> unackBySchool = new LinkedHashMap<>();
        for (PlanTeacherPair p : pairs) {
            Set<Long> acked = ackedTeachersByPlan.getOrDefault(p.supportPlanId(), Set.of());
            if (!acked.contains(p.teacherUserId())) {
                unackBySchool.merge(p.schoolId(), 1L, Long::sum);
            }
        }
        Map<Long, TripleCount> result = new LinkedHashMap<>();
        for (Map.Entry<Long, Long> entry : unackBySchool.entrySet()) {
            result.put(entry.getKey(), new TripleCount(entry.getValue(), 0L, entry.getValue()));
        }
        return result;
    }

    private long countUnacknowledgedPlansForTeacher(
            JdbcClient jdbc, long teacherUserId, long schoolYear, LocalDate today) {
        record TeacherPlanRow(long supportPlanId, long planSchoolId, long sectionSchoolId, Long hostSchoolId) {
            boolean isHome() {
                return hostSchoolId == null && sectionSchoolId == planSchoolId;
            }
        }
        List<TeacherPlanRow> rows = jdbc.sql("""
                        SELECT sp.id AS support_plan_id,
                               sp.school_id AS plan_school_id,
                               sec.school_id AS section_school_id,
                               sec.host_school_id
                        FROM dbo.section_teachers stch
                        JOIN dbo.sections sec
                          ON sec.id = stch.section_id
                         AND sec.active = 1
                         AND sec.school_year_id = ?
                        JOIN dbo.student_schedules ss
                          ON ss.section_id = sec.id
                         AND ss.status = N'active'
                         AND (ss.end_date IS NULL OR ss.end_date >= ?)
                        JOIN dbo.support_plans sp
                          ON sp.student_id = ss.student_id
                         AND sp.status = N'active'
                        WHERE stch.user_id = ?
                          AND stch.active = 1
                          AND (stch.starts_on IS NULL OR stch.starts_on <= ?)
                          AND (stch.ends_on IS NULL OR stch.ends_on >= ?)
                          AND EXISTS (SELECT 1 FROM dbo.plan_accommodations pa WHERE pa.support_plan_id = sp.id AND pa.active = 1)
                        """)
                .params(schoolYear, Date.valueOf(today), teacherUserId, Date.valueOf(today), Date.valueOf(today))
                .query((rs, n) -> {
                    long hostRaw = rs.getLong("host_school_id");
                    Long host = rs.wasNull() ? null : hostRaw;
                    return new TeacherPlanRow(
                            rs.getLong("support_plan_id"),
                            rs.getLong("plan_school_id"),
                            rs.getLong("section_school_id"),
                            host);
                })
                .list();
        if (rows.isEmpty()) {
            return 0L;
        }
        Map<Long, Boolean> hostOnlyByPlan = new LinkedHashMap<>();
        for (TeacherPlanRow row : rows) {
            boolean currentHostOnly = hostOnlyByPlan.getOrDefault(row.supportPlanId(), true);
            hostOnlyByPlan.put(row.supportPlanId(), row.isHome() ? false : currentHostOnly);
        }

        long unack = 0L;
        for (Map.Entry<Long, Boolean> entry : hostOnlyByPlan.entrySet()) {
            long planId = entry.getKey();
            boolean hostOnly = entry.getValue();
            if (hostOnly) {
                Integer hostAccommCount = jdbc.sql("""
                                SELECT COUNT(*)
                                FROM dbo.plan_accommodations
                                WHERE support_plan_id = ? AND active = 1 AND applies_to_host_schools = 1
                                """)
                        .param(planId)
                        .query(Integer.class)
                        .single();
                if (hostAccommCount == null || hostAccommCount == 0) {
                    continue;
                }
            }
            String currentSha = SpedAccommodationReceiptService.computePlanRevisionSha256(jdbc, planId);
            Integer ackCount = jdbc.sql("""
                            SELECT COUNT(*)
                            FROM dbo.plan_accommodation_receipts
                            WHERE support_plan_id = ?
                              AND teacher_user_id = ?
                              AND plan_revision_sha256 = ?
                            """)
                    .params(planId, teacherUserId, currentSha)
                    .query(Integer.class)
                    .single();
            if (ackCount == null || ackCount == 0) {
                unack++;
            }
        }
        return unack;
    }

    // ---- Shared zero-PII grouping & scoping helpers ----------------------------------------------------

    private record TripleCount(long total, long critical, long warning) {}

    private static Map<Long, TripleCount> queryTripleCounts(JdbcClient jdbc, String sql, List<Object> params) {
        Map<Long, TripleCount> out = new LinkedHashMap<>();
        jdbc.sql(sql).params(params).query((rs, n) -> {
            long total = rs.getLong("total_cnt");
            if (total > 0) {
                out.put(rs.getLong("school_id"),
                        new TripleCount(total, rs.getLong("overdue_cnt"), rs.getLong("warn_cnt")));
            }
            return null;
        }).list();
        return out;
    }

    private static void mergeCounts(Map<Long, TripleCount> target, Map<Long, TripleCount> addition) {
        for (Map.Entry<Long, TripleCount> entry : addition.entrySet()) {
            target.merge(entry.getKey(), entry.getValue(),
                    (a, b) -> new TripleCount(
                            a.total() + b.total(),
                            a.critical() + b.critical(),
                            a.warning() + b.warning()));
        }
    }

    private static List<TodoItem> emitScopedItems(
            String ruleId,
            String title,
            String descriptionSuffix,
            String baseHref,
            ComplianceScope scope,
            long schoolYear,
            Map<Long, String> schoolNames,
            Map<Long, TripleCount> bySchool) {
        if (bySchool.isEmpty()) {
            return List.of();
        }
        if (scope.districtWide()) {
            long total = 0;
            long crit = 0;
            long warn = 0;
            for (TripleCount tc : bySchool.values()) {
                total += tc.total();
                crit += tc.critical();
                warn += tc.warning();
            }
            if (total <= 0) {
                return List.of();
            }
            TodoSeverity sev = crit > 0 ? TodoSeverity.CRITICAL : (warn > 0 ? TodoSeverity.WARNING : TodoSeverity.INFO);
            String key = ruleId + ":y" + schoolYear + ":district:c" + total;
            return List.of(new TodoItem(
                    key, ruleId, title, total + " " + descriptionSuffix,
                    sev, total, baseHref, null, "All schools", false, null, false, true));
        }

        if (scope.caseloadOnly() || scope.providerOnly()) {
            long total = 0;
            long crit = 0;
            long warn = 0;
            for (TripleCount tc : bySchool.values()) {
                total += tc.total();
                crit += tc.critical();
                warn += tc.warning();
            }
            if (total <= 0) {
                return List.of();
            }
            TodoSeverity sev = crit > 0 ? TodoSeverity.CRITICAL : (warn > 0 ? TodoSeverity.WARNING : TodoSeverity.INFO);
            String suffix = scope.caseloadOnly() ? "caseload" : "provider";
            String label = scope.caseloadOnly() ? "My caseload" : "My assigned plans";
            String key = ruleId + ":y" + schoolYear + ":" + suffix + ":c" + total;
            return List.of(new TodoItem(
                    key, ruleId, title, total + " " + descriptionSuffix,
                    sev, total, baseHref, null, label, false, null, false, true));
        }

        List<TodoItem> items = new ArrayList<>();
        bySchool.entrySet().stream()
                .filter(e -> scope.coversSchool(e.getKey()) && e.getValue().total() > 0)
                .sorted(Map.Entry.comparingByKey())
                .forEach(entry -> {
                    long schoolId = entry.getKey();
                    TripleCount tc = entry.getValue();
                    TodoSeverity sev = tc.critical() > 0
                            ? TodoSeverity.CRITICAL
                            : (tc.warning() > 0 ? TodoSeverity.WARNING : TodoSeverity.INFO);
                    String schoolLabel = schoolNames.getOrDefault(schoolId, "School");
                    String sep = baseHref.contains("?") ? "&" : "?";
                    String key = ruleId + ":y" + schoolYear + ":s" + schoolId + ":c" + tc.total();
                    items.add(new TodoItem(
                            key, ruleId, title, tc.total() + " " + descriptionSuffix,
                            sev, tc.total(), baseHref + sep + "schoolId=" + schoolId,
                            schoolId, schoolLabel, false, null, false, true));
                });
        return items;
    }

    private static boolean appendPlanScope(
            StringBuilder sql,
            List<Object> params,
            ComplianceScope scope,
            long userId,
            String schoolCol,
            String planIdCol,
            String caseMgrCol) {
        if (scope.districtWide()) {
            return true;
        }
        if (!scope.schoolIds().isEmpty()) {
            sql.append(" AND ").append(schoolCol).append(" IN (");
            appendPlaceholders(sql, scope.schoolIds().size());
            sql.append(")");
            params.addAll(scope.schoolIds());
            return true;
        }
        if (scope.caseloadOnly()) {
            sql.append(" AND ").append(caseMgrCol).append(" = ?");
            params.add(userId);
            return true;
        }
        if (scope.providerOnly()) {
            if (scope.assignedPlanIds().isEmpty()) {
                return false;
            }
            sql.append(" AND ").append(planIdCol).append(" IN (");
            appendPlaceholders(sql, scope.assignedPlanIds().size());
            sql.append(")");
            params.addAll(scope.assignedPlanIds());
            return true;
        }
        return false;
    }

    private static boolean appendStudentEntityScope(
            StringBuilder sql,
            List<Object> params,
            ComplianceScope scope,
            long userId,
            String schoolCol,
            String studentCol,
            String ownerCol) {
        if (scope.districtWide()) {
            return true;
        }
        if (!scope.schoolIds().isEmpty()) {
            sql.append(" AND ").append(schoolCol).append(" IN (");
            appendPlaceholders(sql, scope.schoolIds().size());
            sql.append(")");
            params.addAll(scope.schoolIds());
            return true;
        }
        if (scope.caseloadOnly()) {
            sql.append(" AND (").append(ownerCol).append(" = ? OR EXISTS (")
                    .append("SELECT 1 FROM dbo.support_plans spx WHERE spx.student_id = ").append(studentCol)
                    .append(" AND spx.case_manager_user_id = ? AND spx.status <> N'exited'))");
            params.add(userId);
            params.add(userId);
            return true;
        }
        if (scope.providerOnly()) {
            if (scope.assignedStudentIds().isEmpty()) {
                return false;
            }
            sql.append(" AND ").append(studentCol).append(" IN (");
            appendPlaceholders(sql, scope.assignedStudentIds().size());
            sql.append(")");
            params.addAll(scope.assignedStudentIds());
            return true;
        }
        return false;
    }

    private static boolean appendStudentOnlyScope(
            StringBuilder sql,
            List<Object> params,
            ComplianceScope scope,
            long userId,
            String schoolCol,
            String studentCol) {
        if (scope.districtWide()) {
            return true;
        }
        if (!scope.schoolIds().isEmpty()) {
            sql.append(" AND ").append(schoolCol).append(" IN (");
            appendPlaceholders(sql, scope.schoolIds().size());
            sql.append(")");
            params.addAll(scope.schoolIds());
            return true;
        }
        if (scope.caseloadOnly()) {
            sql.append(" AND EXISTS (SELECT 1 FROM dbo.support_plans spx WHERE spx.student_id = ")
                    .append(studentCol)
                    .append(" AND spx.case_manager_user_id = ? AND spx.status <> N'exited')");
            params.add(userId);
            return true;
        }
        if (scope.providerOnly()) {
            if (scope.assignedStudentIds().isEmpty()) {
                return false;
            }
            sql.append(" AND ").append(studentCol).append(" IN (");
            appendPlaceholders(sql, scope.assignedStudentIds().size());
            sql.append(")");
            params.addAll(scope.assignedStudentIds());
            return true;
        }
        return false;
    }

    private static void appendPlaceholders(StringBuilder sql, int count) {
        for (int i = 0; i < count; i++) {
            if (i > 0) sql.append(',');
            sql.append('?');
        }
    }
}
