package org.hydrogen.domain.sped;

import java.math.BigDecimal;
import java.sql.Date;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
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
 * Evaluates Phase 1 Special Programs Smart Home To-Dos, gated fail-closed on
 * {@code dbo.district_modules('special_ed') = 1} and strictly scoped to enrollment reach
 * ({@code sped_director}, {@code special_programs_director}, {@code school_admin}), active
 * {@code iep_caseload} ({@code case_manager}), or active {@code dbo.plan_service_providers} assignments
 * ({@code related_service_provider}, {@code reach = 'none'}):
 * <ol>
 *   <li>{@code iep_review_due} ({@code todos.iep_review_due}): active IEP/504 annual reviews overdue or due soon;</li>
 *   <li>{@code reeval_due} ({@code todos.reeval_due}): active IEP/504 triennial re-evaluations overdue or due soon;</li>
 *   <li>{@code sped_eval_deadlines} ({@code todos.sped_eval_deadlines}): 10-school-day referral notice deadlines
 *       and 30-school-day evaluation deadlines overdue or approaching;</li>
 *   <li>{@code sped_mdr_alerts} ({@code todos.sped_mdr_alerts}): open IDEA 10-day MDR reviews or cumulative
 *       {@code V014} removals approaching ({@code >= 7.00}) or reaching ({@code >= 10.00}) the MDR threshold.</li>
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

    public static final String RULE_IEP_REVIEW_DUE = "iep_review_due";
    public static final String RULE_REEVAL_DUE = "reeval_due";
    public static final String RULE_EVAL_DEADLINES = "sped_eval_deadlines";
    public static final String RULE_MDR_ALERTS = "sped_mdr_alerts";

    private static final Set<String> RULE_IDS = Set.of(
            RULE_IEP_REVIEW_DUE,
            RULE_REEVAL_DUE,
            RULE_EVAL_DEADLINES,
            RULE_MDR_ALERTS);

    private static final int REFERRAL_LOOKAHEAD_DAYS = 5;
    private static final int EVAL_LOOKAHEAD_DAYS = 14;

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
                || reach.hasPermission(PERM_MDR_ALERTS);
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
