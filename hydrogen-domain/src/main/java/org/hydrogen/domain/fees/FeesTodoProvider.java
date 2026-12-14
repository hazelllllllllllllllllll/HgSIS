package org.hydrogen.domain.fees;

import java.math.BigDecimal;
import java.sql.Date;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import javax.sql.DataSource;
import org.hydrogen.domain.fees.FeeModels.DistrictSettings;
import org.hydrogen.domain.home.HomeReach;
import org.hydrogen.domain.home.HomeReach.PermissionScope;
import org.hydrogen.domain.home.TodoItem;
import org.hydrogen.domain.home.TodoSeverity;
import org.hydrogen.domain.portals.PortalAccessService;
import org.hydrogen.domain.roles.StudentScopeService.ScopeFilter;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * Evaluates the 3 Fees Smart Home To-Dos ({@code V028}), gated fail-closed on
 * {@code dbo.district_modules('fees') = 1}, the signed-in person's exact {@code todos.fees_*}
 * permissions, and their per-assignment school scope:
 * <ol>
 *   <li>{@code todos.fees_unclosed_drawers}: open cash drawers from prior days ({@code CRITICAL}),
 *       open drawers past dismissal ({@code WARNING}), or {@code submitted_variance} drawers awaiting verification;</li>
 *   <li>{@code todos.fees_waivers_pending}: unreviewed confidential fee-waiver requests older than
 *       2 days ({@code WARNING}) or 5+ days ({@code CRITICAL});</li>
 *   <li>{@code todos.fees_high_balances}: active students above the district high-balance or overdue
 *       threshold, plus disputed online payment intents ({@code CRITICAL}).</li>
 * </ol>
 *
 * <p>Returns {@link TodoItem} records carrying counts and links only — never student names.
 */
@Component
public final class FeesTodoProvider {

    public static final String PERM_UNCLOSED_DRAWERS = "todos.fees_unclosed_drawers";
    public static final String PERM_WAIVERS_PENDING = "todos.fees_waivers_pending";
    public static final String PERM_HIGH_BALANCES = "todos.fees_high_balances";

    public static final String RULE_UNCLOSED_DRAWERS = "fees_unclosed_drawers";
    public static final String RULE_WAIVERS_PENDING = "fees_waivers_pending";
    public static final String RULE_HIGH_BALANCES = "fees_high_balances";

    private static final Set<String> RULE_IDS = Set.of(
            RULE_UNCLOSED_DRAWERS,
            RULE_WAIVERS_PENDING,
            RULE_HIGH_BALANCES);

    private static final LocalTime END_OF_DAY_CUTOFF = LocalTime.of(15, 30);

    private final Clock clock;
    private final ZoneId districtZone;

    @Autowired
    public FeesTodoProvider(
            @Value("${hydrogen.district-time-zone:America/Detroit}") String timeZone) {
        this(Clock.system(ZoneId.of(timeZone)), ZoneId.of(timeZone));
    }

    public FeesTodoProvider() {
        this(Clock.system(PortalAccessService.DISTRICT_ZONE), PortalAccessService.DISTRICT_ZONE);
    }

    public FeesTodoProvider(Clock clock, ZoneId districtZone) {
        this.clock = Objects.requireNonNull(clock, "clock");
        this.districtZone = Objects.requireNonNull(districtZone, "districtZone");
    }

    /** True when {@code ruleId} is one of the 3 Fees Smart Home To-Do rule IDs. */
    public static boolean hasRule(String ruleId) {
        return ruleId != null && RULE_IDS.contains(ruleId);
    }

    /** Convenience overload that resolves the current school year and school names automatically. */
    public List<TodoItem> evaluate(DataSource ds, HomeReach reach, LocalDate today) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(reach, "reach");
        Objects.requireNonNull(today, "today");
        long schoolYear = currentSchoolYear(ds);
        if (schoolYear <= 0) {
            return List.of();
        }
        Map<Long, String> schoolNames = new HashMap<>();
        JdbcClient.create(ds).sql("SELECT id, name FROM dbo.schools").query((rs, n) -> {
            schoolNames.put(rs.getLong("id"), rs.getString("name"));
            return null;
        }).list();
        return evaluate(ds, reach, schoolYear, today, schoolNames);
    }

    /** Evaluates all 3 Fees Smart Home To-Dos for {@code reach}. */
    public List<TodoItem> evaluate(
            DataSource ds, HomeReach reach, long schoolYear, LocalDate today, Map<Long, String> schoolNames) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(reach, "reach");
        Objects.requireNonNull(today, "today");
        if (schoolYear <= 0 || !isFeesModuleEnabled(ds)) {
            return List.of();
        }
        Map<Long, String> names = schoolNames == null ? Map.of() : schoolNames;
        List<TodoItem> out = new ArrayList<>();
        out.addAll(evalUnclosedDrawers(ds, reach, today, names));
        out.addAll(evalPendingWaivers(ds, reach, today, names));
        out.addAll(evalHighBalances(ds, reach, schoolYear, today, names));
        return out;
    }

    /** Evaluates ONLY the single Fees To-Do rule matching {@code ruleId} (for dismiss validation). */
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
        if (schoolYear <= 0 || !hasRule(ruleId) || !isFeesModuleEnabled(ds)) {
            return List.of();
        }
        Map<Long, String> names = schoolNames == null ? Map.of() : schoolNames;
        return switch (ruleId) {
            case RULE_UNCLOSED_DRAWERS -> evalUnclosedDrawers(ds, reach, today, names);
            case RULE_WAIVERS_PENDING -> evalPendingWaivers(ds, reach, today, names);
            case RULE_HIGH_BALANCES -> evalHighBalances(ds, reach, schoolYear, today, names);
            default -> List.of();
        };
    }

    // ---- Rule 1: Unclosed or variance cash drawers -----------------------------------------------------

    private List<TodoItem> evalUnclosedDrawers(
            DataSource ds, HomeReach reach, LocalDate today, Map<Long, String> schoolNames) {
        PermissionScope scope = reach.permissionScope(PERM_UNCLOSED_DRAWERS);
        if (scope.isEmpty()) {
            return List.of();
        }
        LocalTime nowLocal = LocalTime.now(clock.withZone(districtZone));
        boolean pastDismissal = !nowLocal.isBefore(END_OF_DAY_CUTOFF);

        List<Object> params = new ArrayList<>();
        StringBuilder sql = new StringBuilder("""
                SELECT school_id, business_date, status
                FROM dbo.fee_cash_drawers
                WHERE status IN (N'open', N'submitted_variance')
                """);
        if (!scope.districtWide()) {
            sql.append(" AND school_id IN (");
            FeeLedgerService.appendPlaceholders(sql, scope.schoolIds().size());
            sql.append(") ");
            params.addAll(scope.schoolIds());
        }
        record Row(long schoolId, LocalDate businessDate, String status) {}
        List<Row> rows = JdbcClient.create(ds).sql(sql.toString()).params(params)
                .query((rs, n) -> {
                    Date d = rs.getDate("business_date");
                    return new Row(rs.getLong("school_id"), d != null ? d.toLocalDate() : today, rs.getString("status"));
                })
                .list();

        Map<Long, int[]> bySchool = new HashMap<>(); // [priorDayOpen, todayOpenPastCutoff, variancePending]
        for (Row r : rows) {
            if ("open".equals(r.status()) && r.businessDate().isBefore(today)) {
                bySchool.computeIfAbsent(r.schoolId(), k -> new int[3])[0]++;
            } else if ("open".equals(r.status()) && pastDismissal) {
                bySchool.computeIfAbsent(r.schoolId(), k -> new int[3])[1]++;
            } else if ("submitted_variance".equals(r.status())) {
                bySchool.computeIfAbsent(r.schoolId(), k -> new int[3])[2]++;
            }
        }

        List<TodoItem> out = new ArrayList<>();
        for (var entry : bySchool.entrySet()) {
            long schoolId = entry.getKey();
            int[] c = entry.getValue();
            int total = c[0] + c[1] + c[2];
            if (total <= 0) continue;
            TodoSeverity sev = c[0] > 0 ? TodoSeverity.CRITICAL : TodoSeverity.WARNING;
            String schoolLabel = schoolNames.getOrDefault(schoolId, "School");
            String desc = c[0] > 0
                    ? c[0] + " prior-day drawer(s) still open; " + c[2] + " variance closeout(s) awaiting review."
                    : (c[2] > 0 ? c[2] + " variance closeout(s) awaiting supervisor verification." : c[1] + " open drawer(s) past end of day.");
            out.add(new TodoItem(
                    RULE_UNCLOSED_DRAWERS + ":s" + schoolId + ":" + today,
                    RULE_UNCLOSED_DRAWERS,
                    "Cash drawers need closeout or review",
                    desc,
                    sev,
                    total,
                    "/fees/drawers?schoolId=" + schoolId,
                    schoolId,
                    schoolLabel,
                    false,
                    null,
                    false,
                    false));
        }
        return out;
    }

    // ---- Rule 2: Pending confidential fee-waiver requests (> 2 days warn, >= 5 days critical) ----------

    private List<TodoItem> evalPendingWaivers(
            DataSource ds, HomeReach reach, LocalDate today, Map<Long, String> schoolNames) {
        PermissionScope scope = reach.permissionScope(PERM_WAIVERS_PENDING);
        if (scope.isEmpty()) {
            return List.of();
        }
        Instant now = clock.instant();
        Instant warnCutoff = now.minus(2, ChronoUnit.DAYS);
        Instant critCutoff = now.minus(5, ChronoUnit.DAYS);

        List<Object> params = new ArrayList<>();
        params.add(Timestamp.from(warnCutoff));
        StringBuilder sql = new StringBuilder("""
                SELECT school_id, submitted_at
                FROM dbo.fee_waiver_requests
                WHERE status = N'pending'
                  AND submitted_at <= ?
                """);
        if (!scope.districtWide()) {
            sql.append(" AND school_id IN (");
            FeeLedgerService.appendPlaceholders(sql, scope.schoolIds().size());
            sql.append(") ");
            params.addAll(scope.schoolIds());
        }
        record Row(long schoolId, Instant submittedAt) {}
        List<Row> rows = JdbcClient.create(ds).sql(sql.toString()).params(params)
                .query((rs, n) -> {
                    Timestamp ts = rs.getTimestamp("submitted_at");
                    return new Row(rs.getLong("school_id"), ts != null ? ts.toInstant() : now);
                })
                .list();

        Map<Long, int[]> bySchool = new HashMap<>(); // [total, critical]
        for (Row r : rows) {
            int[] c = bySchool.computeIfAbsent(r.schoolId(), k -> new int[2]);
            c[0]++;
            if (!r.submittedAt().isAfter(critCutoff)) {
                c[1]++;
            }
        }
        List<TodoItem> out = new ArrayList<>();
        for (var entry : bySchool.entrySet()) {
            long schoolId = entry.getKey();
            int total = entry.getValue()[0];
            int crit = entry.getValue()[1];
            TodoSeverity sev = crit > 0 ? TodoSeverity.CRITICAL : TodoSeverity.WARNING;
            String schoolLabel = schoolNames.getOrDefault(schoolId, "School");
            out.add(new TodoItem(
                    RULE_WAIVERS_PENDING + ":s" + schoolId,
                    RULE_WAIVERS_PENDING,
                    "Fee waiver requests awaiting review",
                    total + " confidential request(s) open more than 2 days.",
                    sev,
                    total,
                    "/fees/waivers?schoolId=" + schoolId,
                    schoolId,
                    schoolLabel,
                    false,
                    null,
                    false,
                    true));
        }
        return out;
    }

    // ---- Rule 3: High/overdue student balances & disputed online intents -------------------------------

    private List<TodoItem> evalHighBalances(
            DataSource ds, HomeReach reach, long schoolYear, LocalDate today, Map<Long, String> schoolNames) {
        PermissionScope scope = reach.permissionScope(PERM_HIGH_BALANCES);
        if (scope.isEmpty()) {
            return List.of();
        }
        ScopeFilter studentFilter = reach.studentFilter();
        if (studentFilter.isNone()) {
            return List.of();
        }
        JdbcClient jdbc = JdbcClient.create(ds);
        record Threshold(BigDecimal highBal, int overdueDays) {}
        Threshold th = jdbc.sql("SELECT high_balance_threshold, overdue_days_threshold FROM dbo.fee_district_settings WHERE id = 1")
                .query((rs, n) -> new Threshold(rs.getBigDecimal("high_balance_threshold"), rs.getInt("overdue_days_threshold")))
                .optional()
                .orElse(new Threshold(new BigDecimal("100.00"), 30));
        LocalDate overdueCutoff = today.minusDays(th.overdueDays());

        List<Object> params = new ArrayList<>();
        params.add(FeeModels.money(th.highBal()));
        params.add(Date.valueOf(overdueCutoff));
        StringBuilder sql = new StringBuilder("""
                SELECT s.school_id, COUNT(DISTINCT s.id) AS student_count
                FROM dbo.students AS s
                JOIN dbo.fee_student_accounts AS a ON a.student_id = s.id
                WHERE s.status = N'active'
                  AND (
                      a.current_balance >= ?
                      OR EXISTS (
                          SELECT 1 FROM dbo.fee_student_obligations AS ob
                          WHERE ob.student_id = s.id
                            AND ob.remaining_balance > 0.00
                            AND ob.status IN (N'open', N'partially_paid')
                            AND ob.due_on IS NOT NULL
                            AND ob.due_on <= ?
                      )
                  )
                """);
        if (!scope.districtWide()) {
            sql.append(" AND s.school_id IN (");
            FeeLedgerService.appendPlaceholders(sql, scope.schoolIds().size());
            sql.append(") ");
            params.addAll(scope.schoolIds());
        }
        sql.append(" AND ").append(studentFilter.sql());
        params.addAll(studentFilter.params());
        sql.append(" GROUP BY s.school_id");

        int disputedIntents = jdbc.sql("SELECT COUNT(*) FROM dbo.fee_payment_intents WHERE status = N'disputed'")
                .query(Integer.class).optional().orElse(0);

        List<TodoItem> out = new ArrayList<>();
        jdbc.sql(sql.toString()).params(params).query((rs, n) -> {
            long schoolId = rs.getLong("school_id");
            long count = rs.getLong("student_count");
            if (count > 0) {
                String schoolLabel = schoolNames.getOrDefault(schoolId, "School");
                TodoSeverity sev = disputedIntents > 0 ? TodoSeverity.CRITICAL : TodoSeverity.WARNING;
                String desc = count + " student account(s) at or above " + FeeModels.formatUsd(th.highBal())
                        + " or overdue more than " + th.overdueDays() + " days.";
                out.add(new TodoItem(
                        RULE_HIGH_BALANCES + ":y" + schoolYear + ":s" + schoolId,
                        RULE_HIGH_BALANCES,
                        "High or overdue student fee balances",
                        desc,
                        sev,
                        count,
                        "/fees/accounts?schoolId=" + schoolId + "&openOnly=true",
                        schoolId,
                        schoolLabel,
                        false,
                        null,
                        false,
                        true));
            }
            return null;
        }).list();

        if (disputedIntents > 0 && out.isEmpty() && scope.districtWide()) {
            out.add(new TodoItem(
                    RULE_HIGH_BALANCES + ":disputes",
                    RULE_HIGH_BALANCES,
                    "Disputed online fee payments need review",
                    disputedIntents + " disputed payment intent(s) awaiting resolution.",
                    TodoSeverity.CRITICAL,
                    disputedIntents,
                    "/fees/accounts",
                    null,
                    "All schools",
                    false,
                    null,
                    false,
                    false));
        }
        return out;
    }

    private static boolean isFeesModuleEnabled(DataSource ds) {
        return JdbcClient.create(ds)
                .sql("SELECT enabled FROM dbo.district_modules WHERE module_key = N'fees'")
                .query(Boolean.class)
                .optional()
                .orElse(false);
    }

    private static long currentSchoolYear(DataSource ds) {
        return JdbcClient.create(ds)
                .sql("SELECT TOP (1) id FROM dbo.school_years ORDER BY is_current DESC, starts_on DESC")
                .query(Long.class)
                .optional()
                .orElse(0L);
    }
}
