package org.hydrogen.domain.transportation;

import java.sql.Date;
import java.sql.Time;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import javax.sql.DataSource;
import org.hydrogen.domain.home.HomeReach;
import org.hydrogen.domain.home.HomeReach.PermissionScope;
import org.hydrogen.domain.home.TodoItem;
import org.hydrogen.domain.home.TodoSeverity;
import org.hydrogen.domain.portals.PortalAccessService;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Evaluates the 3 Transportation &amp; Daily Dismissal Smart Home To-Dos seeded in {@code V022},
 * gated fail-closed on {@code dbo.district_modules('transportation') = 1}:
 * <ol>
 *   <li>{@code todos.transport_changes_pending}: unreviewed address, enrollment, IEP-transport, and portal
 *       change requests ({@code WARNING} &gt; 24h, {@code CRITICAL} &gt; 72h);</li>
 *   <li>{@code todos.transport_dismissal_pending}: pending same-day dismissal requests today, escalating from
 *       {@code WARNING} to {@code CRITICAL} within 30 minutes of building cutoff;</li>
 *   <li>{@code todos.transport_compliance_due}: failed/unmatched vendor sync batches and SE-4094
 *       IEP-to-Specialized-Route mismatches.</li>
 * </ol>
 *
 * <p>Returns counts and links only — never student names.
 */
public final class TransportationTodoProvider {

    public static final String PERM_CHANGES_PENDING = "todos.transport_changes_pending";
    public static final String PERM_DISMISSAL_PENDING = "todos.transport_dismissal_pending";
    public static final String PERM_COMPLIANCE_DUE = "todos.transport_compliance_due";

    public static final String RULE_CHANGES_PENDING = "transport_changes_pending";
    public static final String RULE_DISMISSAL_PENDING = "transport_dismissal_pending";
    public static final String RULE_COMPLIANCE_DUE = "transport_compliance_due";

    private static final Set<String> RULE_IDS = Set.of(
            RULE_CHANGES_PENDING,
            RULE_DISMISSAL_PENDING,
            RULE_COMPLIANCE_DUE);

    private final Clock clock;
    private final ZoneId districtZone;

    public TransportationTodoProvider(String timeZone) {
        this(Clock.system(ZoneId.of(timeZone)), ZoneId.of(timeZone));
    }

    public TransportationTodoProvider() {
        this(Clock.system(PortalAccessService.DISTRICT_ZONE), PortalAccessService.DISTRICT_ZONE);
    }

    public TransportationTodoProvider(Clock clock, ZoneId districtZone) {
        this.clock = Objects.requireNonNull(clock, "clock");
        this.districtZone = Objects.requireNonNull(districtZone, "districtZone");
    }

    public static boolean hasRule(String ruleId) {
        return ruleId != null && RULE_IDS.contains(ruleId);
    }

    public boolean hasAnyPermission(HomeReach reach) {
        if (reach == null) {
            return false;
        }
        return reach.hasPermission(PERM_CHANGES_PENDING)
                || reach.hasPermission(PERM_DISMISSAL_PENDING)
                || reach.hasPermission(PERM_COMPLIANCE_DUE);
    }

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

    public List<TodoItem> evaluate(
            DataSource ds, HomeReach reach, long schoolYear, LocalDate today, Map<Long, String> schoolNames) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(reach, "reach");
        Objects.requireNonNull(today, "today");
        if (schoolYear <= 0 || !isModuleEnabled(ds)) {
            return List.of();
        }
        Map<Long, String> names = schoolNames == null ? Map.of() : schoolNames;
        List<TodoItem> out = new ArrayList<>();
        out.addAll(evalChangesPending(ds, reach, schoolYear, names));
        out.addAll(evalDismissalPending(ds, reach, today, names));
        out.addAll(evalComplianceDue(ds, reach, schoolYear, names));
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
        if (schoolYear <= 0 || !hasRule(ruleId) || !isModuleEnabled(ds)) {
            return List.of();
        }
        Map<Long, String> names = schoolNames == null ? Map.of() : schoolNames;
        return switch (ruleId) {
            case RULE_CHANGES_PENDING -> evalChangesPending(ds, reach, schoolYear, names);
            case RULE_DISMISSAL_PENDING -> evalDismissalPending(ds, reach, today, names);
            case RULE_COMPLIANCE_DUE -> evalComplianceDue(ds, reach, schoolYear, names);
            default -> List.of();
        };
    }

    // ---- Rule 1: Unreviewed transportation change requests ----------------------------------------------

    private List<TodoItem> evalChangesPending(
            DataSource ds, HomeReach reach, long schoolYear, Map<Long, String> schoolNames) {
        PermissionScope scope = reach.permissionScope(PERM_CHANGES_PENDING);
        if (scope.isEmpty()) {
            return List.of();
        }
        Instant now = clock.instant();
        Instant critCutoff = now.minus(72, ChronoUnit.HOURS);
        Instant warnCutoff = now.minus(24, ChronoUnit.HOURS);

        List<Object> params = new ArrayList<>();
        params.add(schoolYear);
        StringBuilder sql = new StringBuilder("""
                SELECT school_id, created_at
                FROM dbo.transport_change_requests
                WHERE school_year_id = ?
                  AND status IN (N'pending', N'in_routing')
                """);
        if (!scope.districtWide()) {
            sql.append(" AND school_id IN (");
            appendPlaceholders(sql, scope.schoolIds().size());
            sql.append(")");
            params.addAll(scope.schoolIds());
        }

        record Row(long schoolId, Instant createdAt) {}
        List<Row> rows = JdbcClient.create(ds).sql(sql.toString()).params(params)
                .query((rs, n) -> {
                    LocalDateTime dt = rs.getObject("created_at", LocalDateTime.class);
                    return new Row(rs.getLong("school_id"), dt != null ? dt.toInstant(ZoneOffset.UTC) : now);
                })
                .list();

        Map<Long, int[]> bySchool = new HashMap<>(); // [total, warn24, crit72]
        for (Row r : rows) {
            int[] c = bySchool.computeIfAbsent(r.schoolId(), k -> new int[3]);
            c[0]++;
            if (!r.createdAt().isAfter(critCutoff)) {
                c[2]++;
            } else if (!r.createdAt().isAfter(warnCutoff)) {
                c[1]++;
            }
        }

        List<TodoItem> out = new ArrayList<>();
        for (var entry : bySchool.entrySet()) {
            long schoolId = entry.getKey();
            int[] c = entry.getValue();
            if (c[0] <= 0) continue;
            TodoSeverity sev = c[2] > 0 ? TodoSeverity.CRITICAL
                    : (c[1] > 0 ? TodoSeverity.WARNING : TodoSeverity.INFO);
            String label = schoolNames.getOrDefault(schoolId, "School");
            out.add(new TodoItem(
                    RULE_CHANGES_PENDING + ":y" + schoolYear + ":s" + schoolId,
                    RULE_CHANGES_PENDING,
                    "Transportation change requests pending",
                    c[0] + " unreviewed routing change request(s) awaiting coordinator action.",
                    sev,
                    c[0],
                    "/transportation?tab=changes&schoolId=" + schoolId,
                    schoolId,
                    label,
                    false,
                    null,
                    false,
                    true));
        }
        return out;
    }

    // ---- Rule 2: Pending same-day dismissal requests ----------------------------------------------------

    private List<TodoItem> evalDismissalPending(
            DataSource ds, HomeReach reach, LocalDate today, Map<Long, String> schoolNames) {
        PermissionScope scope = reach.permissionScope(PERM_DISMISSAL_PENDING);
        if (scope.isEmpty()) {
            return List.of();
        }
        JdbcClient jdbc = JdbcClient.create(ds);
        LocalTime districtCutoff = jdbc.sql(
                        "SELECT default_dismissal_cutoff_time FROM dbo.transport_district_settings WHERE id = 1")
                .query((rs, n) -> {
                    Time t = rs.getTime(1);
                    return t != null ? t.toLocalTime() : LocalTime.of(13, 30);
                })
                .optional()
                .orElse(LocalTime.of(13, 30));

        Map<Long, LocalTime> schoolCutoffs = new HashMap<>();
        jdbc.sql("SELECT school_id, dismissal_cutoff_time FROM dbo.transport_school_settings WHERE dismissal_cutoff_time IS NOT NULL")
                .query((rs, n) -> {
                    Time t = rs.getTime("dismissal_cutoff_time");
                    if (t != null) {
                        schoolCutoffs.put(rs.getLong("school_id"), t.toLocalTime());
                    }
                    return null;
                })
                .list();

        List<Object> params = new ArrayList<>();
        params.add(Date.valueOf(today));
        StringBuilder sql = new StringBuilder("""
                SELECT school_id, COUNT(*) AS pending_count
                FROM dbo.transport_daily_dismissal_exceptions
                WHERE exception_date = ?
                  AND status = N'pending'
                """);
        if (!scope.districtWide()) {
            sql.append(" AND school_id IN (");
            appendPlaceholders(sql, scope.schoolIds().size());
            sql.append(")");
            params.addAll(scope.schoolIds());
        }
        sql.append(" GROUP BY school_id");

        LocalTime nowLocal = LocalTime.now(clock.withZone(districtZone));
        List<TodoItem> out = new ArrayList<>();
        jdbc.sql(sql.toString()).params(params).query((rs, n) -> {
            long schoolId = rs.getLong("school_id");
            int count = rs.getInt("pending_count");
            if (count > 0) {
                LocalTime cutoff = schoolCutoffs.getOrDefault(schoolId, districtCutoff);
                long minsLeft = nowLocal.isBefore(cutoff) ? Duration.between(nowLocal, cutoff).toMinutes() : 0;
                TodoSeverity sev = minsLeft <= 30 ? TodoSeverity.CRITICAL : TodoSeverity.WARNING;
                String schoolLabel = schoolNames.getOrDefault(schoolId, "School");
                String desc = minsLeft == 0
                        ? count + " same-day dismissal request(s) awaiting Front Desk review past cutoff."
                        : count + " same-day dismissal request(s) awaiting review (" + minsLeft + "m until cutoff).";
                out.add(new TodoItem(
                        RULE_DISMISSAL_PENDING + ":s" + schoolId + ":" + today,
                        RULE_DISMISSAL_PENDING,
                        "Dismissal requests awaiting review",
                        desc,
                        sev,
                        count,
                        "/dismissal?view=pending&schoolId=" + schoolId,
                        schoolId,
                        schoolLabel,
                        false,
                        null,
                        false,
                        false));
            }
            return null;
        }).list();

        return out;
    }

    // ---- Rule 3: Compliance due (failed/unmatched syncs & SE-4094 mismatches) ---------------------------

    private List<TodoItem> evalComplianceDue(
            DataSource ds, HomeReach reach, long schoolYear, Map<Long, String> schoolNames) {
        PermissionScope scope = reach.permissionScope(PERM_COMPLIANCE_DUE);
        if (scope.isEmpty()) {
            return List.of();
        }
        JdbcClient jdbc = JdbcClient.create(ds);
        LocalDateTime recentCutoffUtc = LocalDateTime.ofInstant(
                clock.instant().minus(14, ChronoUnit.DAYS), ZoneOffset.UTC);

        int syncIssues = jdbc.sql("""
                        SELECT COUNT(*) FROM dbo.transport_sync_batches
                        WHERE created_at >= ?
                          AND (status = N'failed' OR (status = N'committed' AND unmatched_count > 0))
                        """)
                .param(Timestamp.valueOf(recentCutoffUtc))
                .query(Integer.class)
                .optional()
                .orElse(0);

        List<Object> params = new ArrayList<>();
        params.add(schoolYear);
        params.add(schoolYear);
        params.add(schoolYear);
        StringBuilder sql = new StringBuilder("""
                SELECT e.school_id, COUNT(DISTINCT st.id) AS mismatch_count
                FROM dbo.students AS st
                JOIN dbo.enrollments AS e ON e.student_id = st.id AND e.is_primary = 1 AND e.end_date IS NULL
                WHERE e.school_year_id = ?
                  AND (
                      (EXISTS (
                          SELECT 1 FROM dbo.support_plans sp
                          WHERE sp.student_id = st.id AND sp.plan_type = N'iep'
                            AND sp.status = N'active' AND sp.specialized_transportation_required = 1
                      ) AND NOT EXISTS (
                          SELECT 1 FROM dbo.student_transport_assignments sta
                          JOIN dbo.transport_routes tr ON tr.id = sta.route_id AND tr.active = 1
                          WHERE sta.student_id = st.id AND sta.school_year_id = ? AND sta.active = 1
                            AND tr.vehicle_category IN (N'specialized_se', N'van_alternate')
                      ))
                      OR (NOT EXISTS (
                          SELECT 1 FROM dbo.support_plans sp
                          WHERE sp.student_id = st.id AND sp.plan_type = N'iep'
                            AND sp.status = N'active' AND sp.specialized_transportation_required = 1
                      ) AND EXISTS (
                          SELECT 1 FROM dbo.student_transport_assignments sta
                          JOIN dbo.transport_routes tr ON tr.id = sta.route_id AND tr.active = 1
                          WHERE sta.student_id = st.id AND sta.school_year_id = ? AND sta.active = 1
                            AND tr.vehicle_category = N'specialized_se'
                      ))
                  )
                """);
        if (!scope.districtWide()) {
            sql.append(" AND e.school_id IN (");
            appendPlaceholders(sql, scope.schoolIds().size());
            sql.append(")");
            params.addAll(scope.schoolIds());
        }
        sql.append(" GROUP BY e.school_id");

        List<TodoItem> out = new ArrayList<>();
        jdbc.sql(sql.toString()).params(params).query((rs, n) -> {
            long schoolId = rs.getLong("school_id");
            int mismatches = rs.getInt("mismatch_count");
            if (mismatches > 0) {
                String schoolLabel = schoolNames.getOrDefault(schoolId, "School");
                out.add(new TodoItem(
                        RULE_COMPLIANCE_DUE + ":se4094:y" + schoolYear + ":s" + schoolId,
                        RULE_COMPLIANCE_DUE,
                        "SE-4094 transportation mismatches",
                        mismatches + " student record(s) need IEP-to-specialized-route reconciliation.",
                        TodoSeverity.WARNING,
                        mismatches,
                        "/transportation?tab=compliance&schoolId=" + schoolId,
                        schoolId,
                        schoolLabel,
                        false,
                        null,
                        false,
                        true));
            }
            return null;
        }).list();

        if (syncIssues > 0 && scope.districtWide()) {
            out.add(new TodoItem(
                    RULE_COMPLIANCE_DUE + ":sync:y" + schoolYear,
                    RULE_COMPLIANCE_DUE,
                    "Routing vendor sync batches need review",
                    syncIssues + " recent sync batch(es) failed or had unmatched riders.",
                    TodoSeverity.WARNING,
                    syncIssues,
                    "/transportation?tab=sync",
                    null,
                    "All schools",
                    false,
                    null,
                    false,
                    true));
        }

        return out;
    }

    private static boolean isModuleEnabled(DataSource ds) {
        return JdbcClient.create(ds)
                .sql("SELECT enabled FROM dbo.district_modules WHERE module_key = N'transportation'")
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

    private static void appendPlaceholders(StringBuilder sql, int count) {
        for (int i = 0; i < count; i++) {
            if (i > 0) sql.append(',');
            sql.append('?');
        }
    }
}
