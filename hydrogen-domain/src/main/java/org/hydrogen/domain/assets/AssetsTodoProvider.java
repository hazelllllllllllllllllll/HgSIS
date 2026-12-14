package org.hydrogen.domain.assets;

import java.sql.Date;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import javax.sql.DataSource;
import org.hydrogen.domain.home.HomeReach;
import org.hydrogen.domain.home.HomeReach.PermissionScope;
import org.hydrogen.domain.home.TodoItem;
import org.hydrogen.domain.home.TodoSeverity;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Evaluates the 3 Asset Tracking Smart Home To-Dos ({@code V032}), gated fail-closed on
 * {@code dbo.district_modules('assets') = 1} and evaluated through {@link HomeReach#permissionScope(String)}
 * ({@code anyPermissions}) so {@code reach = 'none'} roles ({@code it_technician} and {@code media_specialist})
 * receive, snooze, and dismiss their school-scoped Asset To-Dos without gaining any student-record reach:
 * <ol>
 *   <li>{@code todos.assets_overdue_loaner}: daily or repair-swap loaners past {@code due_on};</li>
 *   <li>{@code todos.assets_withdrawn_unreturned}: withdrawn or transferred students holding unreturned items;</li>
 *   <li>{@code todos.assets_repair_backlog}: open repair tickets past the district SLA or repaired devices
 *       awaiting swap-back.</li>
 * </ol>
 *
 * <p>Returns counts, building names, and links only — never student names.
 */
public final class AssetsTodoProvider {

    public static final String PERM_OVERDUE_LOANER = "todos.assets_overdue_loaner";
    public static final String PERM_WITHDRAWN_UNRETURNED = "todos.assets_withdrawn_unreturned";
    public static final String PERM_REPAIR_BACKLOG = "todos.assets_repair_backlog";

    public static final String RULE_OVERDUE_LOANER = "assets_overdue_loaner";
    public static final String RULE_WITHDRAWN_UNRETURNED = "assets_withdrawn_unreturned";
    public static final String RULE_REPAIR_BACKLOG = "assets_repair_backlog";

    private static final Set<String> RULE_IDS = Set.of(
            RULE_OVERDUE_LOANER,
            RULE_WITHDRAWN_UNRETURNED,
            RULE_REPAIR_BACKLOG);

    private final ZoneId districtZone;

    public AssetsTodoProvider(ZoneId districtZone) {
        this.districtZone = Objects.requireNonNull(districtZone, "districtZone");
    }

    public static boolean hasRule(String ruleId) {
        return ruleId != null && RULE_IDS.contains(ruleId);
    }

    /** True when the user holds any {@code todos.assets_*} permission (including {@code reach = 'none'} roles). */
    public boolean hasAnyPermission(HomeReach reach) {
        if (reach == null) {
            return false;
        }
        return reach.hasPermission(PERM_OVERDUE_LOANER)
                || reach.hasPermission(PERM_WITHDRAWN_UNRETURNED)
                || reach.hasPermission(PERM_REPAIR_BACKLOG);
    }

    /** Convenience overload that loads the current school year and school names automatically. */
    public List<TodoItem> evaluate(DataSource ds, HomeReach reach, LocalDate today) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(reach, "reach");
        Objects.requireNonNull(today, "today");
        JdbcClient jdbc = JdbcClient.create(ds);
        long schoolYear = jdbc.sql("SELECT TOP (1) id FROM dbo.school_years WHERE is_current = 1 ORDER BY id DESC")
                .query(Long.class)
                .optional()
                .orElse(-1L);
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

    /** Evaluates all permitted Asset To-Dos for {@code reach}, including {@code reach = 'none'} roles. */
    public List<TodoItem> evaluate(
            DataSource ds, HomeReach reach, long schoolYear, LocalDate today, Map<Long, String> schoolNames) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(reach, "reach");
        Objects.requireNonNull(today, "today");
        if (schoolYear <= 0 || !hasAnyPermission(reach) || !isAssetsModuleEnabled(ds)) {
            return List.of();
        }
        Map<Long, String> names = schoolNames == null ? Map.of() : schoolNames;
        List<TodoItem> out = new ArrayList<>();
        out.addAll(evalOverdueLoaners(ds, reach, schoolYear, today, names));
        out.addAll(evalWithdrawnUnreturned(ds, reach, schoolYear, today, names));
        out.addAll(evalRepairBacklog(ds, reach, schoolYear, today, names));
        return out;
    }

    /** Evaluates ONLY the single Asset To-Do rule matching {@code ruleId} (for dismiss validation). */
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
        if (schoolYear <= 0 || !hasRule(ruleId) || !isAssetsModuleEnabled(ds)) {
            return List.of();
        }
        Map<Long, String> names = schoolNames == null ? Map.of() : schoolNames;
        return switch (ruleId) {
            case RULE_OVERDUE_LOANER -> evalOverdueLoaners(ds, reach, schoolYear, today, names);
            case RULE_WITHDRAWN_UNRETURNED -> evalWithdrawnUnreturned(ds, reach, schoolYear, today, names);
            case RULE_REPAIR_BACKLOG -> evalRepairBacklog(ds, reach, schoolYear, today, names);
            default -> List.of();
        };
    }

    // ---- Rule 1: Overdue loaners (daily_loaner, repair_swap_loaner) -------------------------------------

    private List<TodoItem> evalOverdueLoaners(
            DataSource ds, HomeReach reach, long schoolYear, LocalDate today, Map<Long, String> schoolNames) {
        PermissionScope scope = reach.permissionScope(PERM_OVERDUE_LOANER);
        if (scope.isEmpty()) {
            return List.of();
        }
        JdbcClient jdbc = JdbcClient.create(ds);
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("today", Date.valueOf(today));
        params.put("critCutoff", Date.valueOf(today.minusDays(3)));
        params.put("permAll", scope.districtWide() ? 1 : 0);
        params.put("permSchools", idsOrNone(scope.schoolIds()));

        String sql = """
                SELECT aa.school_id AS grp,
                       COUNT(*) AS n,
                       SUM(CASE WHEN aa.due_on < :critCutoff THEN 1 ELSE 0 END) AS urgent_n
                FROM dbo.asset_assignments AS aa
                WHERE aa.returned_at IS NULL
                  AND aa.assignment_kind IN (N'daily_loaner', N'repair_swap_loaner')
                  AND aa.due_on IS NOT NULL
                  AND aa.due_on < :today
                  AND (:permAll = 1 OR aa.school_id IN (:permSchools))
                GROUP BY aa.school_id
                """;
        Map<Long, CountPair> bySchool = countPairs(jdbc, sql, params);
        return groupPairs(
                RULE_OVERDUE_LOANER,
                "Overdue loaners",
                "Daily or repair-swap loaner devices past their return due date.",
                scope, schoolYear, schoolNames, bySchool,
                pair -> pair.urgent() > 0 ? TodoSeverity.CRITICAL : TodoSeverity.WARNING,
                schoolId -> "/assets/inventory?filter=overdue_loaners"
                        + (schoolId != null ? "&schoolId=" + schoolId : ""));
    }

    // ---- Rule 2: Withdrawn / transferred students holding unreturned equipment --------------------------

    private List<TodoItem> evalWithdrawnUnreturned(
            DataSource ds, HomeReach reach, long schoolYear, LocalDate today, Map<Long, String> schoolNames) {
        PermissionScope scope = reach.permissionScope(PERM_WITHDRAWN_UNRETURNED);
        if (scope.isEmpty()) {
            return List.of();
        }
        JdbcClient jdbc = JdbcClient.create(ds);
        Instant threeDaysAgo = today.minusDays(3).atStartOfDay(districtZone).toInstant();
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("critSince", Timestamp.from(threeDaysAgo));
        params.put("permAll", scope.districtWide() ? 1 : 0);
        params.put("permSchools", idsOrNone(scope.schoolIds()));

        String sql = """
                SELECT aa.school_id AS grp,
                       COUNT(DISTINCT aa.student_id) AS n,
                       COUNT(DISTINCT CASE
                           WHEN COALESCE(aa.clearance_flagged_at, aa.checked_out_at) <= :critSince
                           THEN aa.student_id
                       END) AS urgent_n
                FROM dbo.asset_assignments AS aa
                WHERE aa.returned_at IS NULL
                  AND aa.student_id IS NOT NULL
                  AND aa.clearance_status IN (N'withdrawn_unreturned', N'transfer_return_needed')
                  AND (:permAll = 1 OR aa.school_id IN (:permSchools))
                GROUP BY aa.school_id
                """;
        Map<Long, CountPair> bySchool = countPairs(jdbc, sql, params);
        return groupPairs(
                RULE_WITHDRAWN_UNRETURNED,
                "Withdrawn student equipment unreturned",
                "Withdrawn or transferred students still holding unreturned district devices or equipment.",
                scope, schoolYear, schoolNames, bySchool,
                pair -> pair.urgent() > 0 ? TodoSeverity.CRITICAL : TodoSeverity.WARNING,
                schoolId -> "/assets/withdrawals" + (schoolId != null ? "?schoolId=" + schoolId : ""));
    }

    // ---- Rule 3: Repair backlog past SLA or awaiting swap-back ------------------------------------------

    private List<TodoItem> evalRepairBacklog(
            DataSource ds, HomeReach reach, long schoolYear, LocalDate today, Map<Long, String> schoolNames) {
        PermissionScope scope = reach.permissionScope(PERM_REPAIR_BACKLOG);
        if (scope.isEmpty()) {
            return List.of();
        }
        JdbcClient jdbc = JdbcClient.create(ds);
        int slaDays = jdbc.sql("SELECT repair_sla_days FROM dbo.asset_district_settings WHERE id = 1")
                .query(Integer.class)
                .optional()
                .orElse(5);
        Instant slaCutoff = today.minusDays(Math.max(1, slaDays)).atStartOfDay(districtZone).toInstant();
        Instant swapCutoff = today.minusDays(3).atStartOfDay(districtZone).toInstant();
        Instant critCutoff = today.minusDays(14).atStartOfDay(districtZone).toInstant();

        Map<String, Object> params = new LinkedHashMap<>();
        params.put("slaCutoff", Timestamp.from(slaCutoff));
        params.put("swapCutoff", Timestamp.from(swapCutoff));
        params.put("critCutoff", Timestamp.from(critCutoff));
        params.put("permAll", scope.districtWide() ? 1 : 0);
        params.put("permSchools", idsOrNone(scope.schoolIds()));

        String sql = """
                SELECT rt.school_id AS grp,
                       COUNT(*) AS n,
                       SUM(CASE WHEN rt.reported_at <= :critCutoff THEN 1 ELSE 0 END) AS urgent_n
                FROM dbo.asset_repair_tickets AS rt
                WHERE (:permAll = 1 OR rt.school_id IN (:permSchools))
                  AND (
                      (rt.status IN (N'open', N'diagnosed', N'awaiting_parts', N'sent_to_vendor')
                       AND rt.reported_at <= :slaCutoff)
                      OR (rt.status = N'repaired_ready' AND rt.updated_at <= :swapCutoff)
                  )
                GROUP BY rt.school_id
                """;
        Map<Long, CountPair> bySchool = countPairs(jdbc, sql, params);
        return groupPairs(
                RULE_REPAIR_BACKLOG,
                "Asset repair backlog",
                "Open repair tickets past the district repair SLA or repaired devices awaiting student swap-back.",
                scope, schoolYear, schoolNames, bySchool,
                pair -> (pair.total() >= 10 || pair.urgent() > 0) ? TodoSeverity.CRITICAL : TodoSeverity.WARNING,
                schoolId -> "/assets/inventory?state=in_repair" + (schoolId != null ? "&schoolId=" + schoolId : ""));
    }

    // ---- Shared helpers ---------------------------------------------------------------------------------

    private record CountPair(long total, long urgent) {}

    private static boolean isAssetsModuleEnabled(DataSource ds) {
        return JdbcClient.create(ds)
                .sql("SELECT enabled FROM dbo.district_modules WHERE module_key = N'assets'")
                .query(Boolean.class)
                .optional()
                .orElse(false);
    }

    private static List<Long> idsOrNone(Set<Long> ids) {
        return ids == null || ids.isEmpty() ? List.of(-1L) : List.copyOf(ids);
    }

    private static Map<Long, CountPair> countPairs(JdbcClient jdbc, String sql, Map<String, Object> params) {
        JdbcClient.StatementSpec spec = jdbc.sql(sql);
        for (Map.Entry<String, Object> e : params.entrySet()) {
            spec = spec.param(e.getKey(), e.getValue());
        }
        Map<Long, CountPair> out = new LinkedHashMap<>();
        spec.query((rs, n) -> {
            long grp = rs.getLong("grp");
            long total = rs.getLong("n");
            long urgent = rs.getLong("urgent_n");
            boolean urgentNull = rs.wasNull();
            out.put(grp, new CountPair(total, urgentNull ? 0L : urgent));
            return null;
        }).list();
        return out;
    }

    private static List<TodoItem> groupPairs(
            String ruleId,
            String title,
            String description,
            PermissionScope scope,
            long schoolYear,
            Map<Long, String> schoolNames,
            Map<Long, CountPair> bySchool,
            Function<CountPair, TodoSeverity> severityFn,
            Function<Long, String> hrefForSchool) {
        if (scope.districtWide()) {
            long total = bySchool.values().stream().mapToLong(CountPair::total).sum();
            if (total <= 0) {
                return List.of();
            }
            long urgent = bySchool.values().stream().mapToLong(CountPair::urgent).sum();
            String key = ruleId + ":y" + schoolYear + ":district:c" + total;
            return List.of(new TodoItem(
                    key, ruleId, title, description, severityFn.apply(new CountPair(total, urgent)), total,
                    hrefForSchool.apply(null), null, "All schools", false, null, false, true));
        }
        List<TodoItem> items = new ArrayList<>();
        bySchool.entrySet().stream()
                .filter(e -> scope.covers(e.getKey()) && e.getValue().total() > 0)
                .sorted(Map.Entry.comparingByKey())
                .forEach(e -> {
                    long schoolId = e.getKey();
                    CountPair pair = e.getValue();
                    String key = ruleId + ":y" + schoolYear + ":s" + schoolId + ":c" + pair.total();
                    items.add(new TodoItem(
                            key, ruleId, title, description, severityFn.apply(pair), pair.total(),
                            hrefForSchool.apply(schoolId), schoolId, schoolNames.getOrDefault(schoolId, "School"),
                            false, null, false, true));
                });
        return items;
    }
}
