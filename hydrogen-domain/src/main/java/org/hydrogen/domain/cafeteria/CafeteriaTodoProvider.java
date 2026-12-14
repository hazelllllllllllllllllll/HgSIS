package org.hydrogen.domain.cafeteria;

import java.sql.Date;
import java.sql.Time;
import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.Month;
import java.time.ZoneId;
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
 * Evaluates the 5 Cafeteria POS &amp; Child Nutrition Smart Home To-Dos ({@code V026}), gated
 * fail-closed on {@code dbo.district_modules('cafeteria') = 1}, exact {@code todos.cafeteria_*}
 * permissions, and per-assignment school reach:
 * <ol>
 *   <li>{@code todos.cafeteria_direct_cert_due}: alerts eligibility staff when no Direct Certification
 *       batch has been imported for the current school year;</li>
 *   <li>{@code todos.cafeteria_carryover_expiring}: alerts eligibility staff when 30-operating-day
 *       prior-year carryover expires within 5 days;</li>
 *   <li>{@code todos.cafeteria_verification_due}: alerts eligibility staff for open Federal Verification
 *       cases or Oct 1 - Nov 15 sampling deadlines;</li>
 *   <li>{@code todos.cafeteria_pos_exceptions}: alerts directors/admins to open offline POS sync conflicts,
 *       prior-day unclosed cashier shifts, or uncertified monthly attendance edit-check warnings;</li>
 *   <li>{@code todos.cafeteria_lunch_count_pending}: reminds elementary homeroom teachers before kitchen
 *       cutoff when today's morning Classroom Lunch Count has not been submitted.</li>
 * </ol>
 *
 * <p>Emits counts, severity, school names, and links ONLY — never student names.
 */
public final class CafeteriaTodoProvider {

    public static final String PERM_DIRECT_CERT_DUE = "todos.cafeteria_direct_cert_due";
    public static final String PERM_CARRYOVER_EXPIRING = "todos.cafeteria_carryover_expiring";
    public static final String PERM_VERIFICATION_DUE = "todos.cafeteria_verification_due";
    public static final String PERM_POS_EXCEPTIONS = "todos.cafeteria_pos_exceptions";
    public static final String PERM_LUNCH_COUNT_PENDING = "todos.cafeteria_lunch_count_pending";

    public static final String RULE_DIRECT_CERT_DUE = "cafeteria_direct_cert_due";
    public static final String RULE_CARRYOVER_EXPIRING = "cafeteria_carryover_expiring";
    public static final String RULE_VERIFICATION_DUE = "cafeteria_verification_due";
    public static final String RULE_POS_EXCEPTIONS = "cafeteria_pos_exceptions";
    public static final String RULE_LUNCH_COUNT_PENDING = "cafeteria_lunch_count_pending";

    private static final Set<String> RULE_IDS = Set.of(
            RULE_DIRECT_CERT_DUE,
            RULE_CARRYOVER_EXPIRING,
            RULE_VERIFICATION_DUE,
            RULE_POS_EXCEPTIONS,
            RULE_LUNCH_COUNT_PENDING);

    private final Clock clock;
    private final ZoneId districtZone;

    public CafeteriaTodoProvider() {
        this(Clock.system(PortalAccessService.DISTRICT_ZONE), PortalAccessService.DISTRICT_ZONE);
    }

    public CafeteriaTodoProvider(Clock clock, ZoneId districtZone) {
        this.clock = Objects.requireNonNull(clock, "clock");
        this.districtZone = Objects.requireNonNull(districtZone, "districtZone");
    }

    /** True when {@code ruleId} is one of the 5 Cafeteria Smart Home To-Do rule IDs. */
    public static boolean hasRule(String ruleId) {
        return ruleId != null && RULE_IDS.contains(ruleId);
    }

    /** True when {@code reach} holds at least one {@code todos.cafeteria_*} permission. */
    public boolean hasAnyPermission(HomeReach reach) {
        if (reach == null) {
            return false;
        }
        return reach.hasPermission(PERM_DIRECT_CERT_DUE)
                || reach.hasPermission(PERM_CARRYOVER_EXPIRING)
                || reach.hasPermission(PERM_VERIFICATION_DUE)
                || reach.hasPermission(PERM_POS_EXCEPTIONS)
                || reach.hasPermission(PERM_LUNCH_COUNT_PENDING);
    }

    /** Convenience overload resolving current school year and school names automatically. */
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

    /** Evaluates all applicable Cafeteria Smart Home To-Dos for {@code reach}. */
    public List<TodoItem> evaluate(
            DataSource ds, HomeReach reach, long schoolYear, LocalDate today, Map<Long, String> schoolNames) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(reach, "reach");
        Objects.requireNonNull(today, "today");
        if (schoolYear <= 0 || !isCafeteriaEnabled(ds)) {
            return List.of();
        }
        Map<Long, String> names = schoolNames == null ? Map.of() : schoolNames;
        List<TodoItem> out = new ArrayList<>();
        out.addAll(evalDirectCertDue(ds, reach, schoolYear));
        out.addAll(evalCarryoverExpiring(ds, reach, schoolYear, today, names));
        out.addAll(evalVerificationDue(ds, reach, schoolYear, today));
        if (isPosEnabled(ds)) {
            out.addAll(evalPosExceptions(ds, reach, today, names));
            out.addAll(evalLunchCountPending(ds, reach, schoolYear, today, names));
        }
        return out;
    }

    /** Evaluates ONLY the single Cafeteria To-Do rule matching {@code ruleId} (for dismiss validation). */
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
        if (schoolYear <= 0 || !hasRule(ruleId) || !isCafeteriaEnabled(ds)) {
            return List.of();
        }
        Map<Long, String> names = schoolNames == null ? Map.of() : schoolNames;
        return switch (ruleId) {
            case RULE_DIRECT_CERT_DUE -> evalDirectCertDue(ds, reach, schoolYear);
            case RULE_CARRYOVER_EXPIRING -> evalCarryoverExpiring(ds, reach, schoolYear, today, names);
            case RULE_VERIFICATION_DUE -> evalVerificationDue(ds, reach, schoolYear, today);
            case RULE_POS_EXCEPTIONS -> isPosEnabled(ds) ? evalPosExceptions(ds, reach, today, names) : List.of();
            case RULE_LUNCH_COUNT_PENDING -> isPosEnabled(ds)
                    ? evalLunchCountPending(ds, reach, schoolYear, today, names) : List.of();
            default -> List.of();
        };
    }

    // ---- Rule 1: Direct Certification pull due ---------------------------------------------------------

    private List<TodoItem> evalDirectCertDue(DataSource ds, HomeReach reach, long schoolYear) {
        PermissionScope scope = reach.permissionScope(PERM_DIRECT_CERT_DUE);
        if (scope.isEmpty()) {
            return List.of();
        }
        int batchCount = JdbcClient.create(ds)
                .sql("SELECT COUNT(*) FROM dbo.cafeteria_direct_cert_batches WHERE school_year_id = ?")
                .param(schoolYear)
                .query(Integer.class)
                .optional()
                .orElse(0);
        if (batchCount > 0) {
            return List.of();
        }
        return List.of(new TodoItem(
                RULE_DIRECT_CERT_DUE + ":y" + schoolYear,
                RULE_DIRECT_CERT_DUE,
                "Direct certification pull due",
                "No CEPI Direct Certification batch has been imported for the current school year.",
                TodoSeverity.WARNING,
                1,
                "/cafeteria/eligibility/direct-cert",
                null,
                "All schools",
                false,
                null,
                false,
                true));
    }

    // ---- Rule 2: 30-operating-day carryover expiring within 5 days -------------------------------------

    private List<TodoItem> evalCarryoverExpiring(
            DataSource ds, HomeReach reach, long schoolYear, LocalDate today, Map<Long, String> schoolNames) {
        PermissionScope scope = reach.permissionScope(PERM_CARRYOVER_EXPIRING);
        if (scope.isEmpty()) {
            return List.of();
        }
        LocalDate warnUntil = today.plusDays(5);
        List<Object> params = new ArrayList<>();
        params.add(schoolYear);
        params.add(Date.valueOf(warnUntil));
        StringBuilder sql = new StringBuilder("""
                SELECT s.school_id, COUNT(*) AS cnt,
                       SUM(CASE WHEN ce.carryover_expires_on <= ? THEN 1 ELSE 0 END) AS expired_cnt
                FROM dbo.cafeteria_student_eligibility AS ce
                JOIN dbo.students AS s ON s.id = ce.student_id AND s.status = N'active'
                WHERE ce.school_year_id = ?
                  AND ce.active = 1
                  AND ce.is_carryover = 1
                  AND ce.carryover_expires_on IS NOT NULL
                  AND ce.carryover_expires_on <= ?
                """);
        // Reorder params to match placeholder order: today, schoolYear, warnUntil
        params.clear();
        params.add(Date.valueOf(today));
        params.add(schoolYear);
        params.add(Date.valueOf(warnUntil));
        if (!scope.districtWide()) {
            sql.append(" AND s.school_id IN (");
            CafeteriaPosService.appendPlaceholders(sql, scope.schoolIds().size());
            sql.append(")");
            params.addAll(scope.schoolIds());
        }
        sql.append(" GROUP BY s.school_id");

        List<TodoItem> out = new ArrayList<>();
        JdbcClient.create(ds).sql(sql.toString()).params(params).query((rs, n) -> {
            long schoolId = rs.getLong("school_id");
            int count = rs.getInt("cnt");
            int expired = rs.getInt("expired_cnt");
            if (count > 0) {
                TodoSeverity sev = expired > 0 ? TodoSeverity.CRITICAL : TodoSeverity.WARNING;
                out.add(new TodoItem(
                        RULE_CARRYOVER_EXPIRING + ":y" + schoolYear + ":s" + schoolId,
                        RULE_CARRYOVER_EXPIRING,
                        "Meal carryover expiring soon",
                        count + " prior-year carryover record(s) expire within 5 days.",
                        sev,
                        count,
                        "/cafeteria/eligibility/carryover",
                        schoolId,
                        schoolNames.getOrDefault(schoolId, "School"),
                        false,
                        null,
                        false,
                        true));
            }
            return null;
        }).list();
        return out;
    }

    // ---- Rule 3: Federal Verification due (Oct 1 - Nov 15 / open cases) --------------------------------

    private List<TodoItem> evalVerificationDue(DataSource ds, HomeReach reach, long schoolYear, LocalDate today) {
        PermissionScope scope = reach.permissionScope(PERM_VERIFICATION_DUE);
        if (scope.isEmpty()) {
            return List.of();
        }
        int openCases = JdbcClient.create(ds)
                .sql("""
                        SELECT COUNT(*)
                        FROM dbo.cafeteria_verification_cases
                        WHERE school_year_id = ? AND stage <> N'completed'
                        """)
                .param(schoolYear)
                .query(Integer.class)
                .optional()
                .orElse(0);
        boolean inSeason = (today.getMonth() == Month.OCTOBER)
                || (today.getMonth() == Month.NOVEMBER && today.getDayOfMonth() <= 15);
        if (openCases <= 0 && !inSeason) {
            return List.of();
        }
        if (openCases > 0) {
            boolean urgent = today.getMonth() == Month.NOVEMBER;
            return List.of(new TodoItem(
                    RULE_VERIFICATION_DUE + ":y" + schoolYear,
                    RULE_VERIFICATION_DUE,
                    "Federal meal verification cases open",
                    openCases + " verification case(s) awaiting completion before Nov 15.",
                    urgent ? TodoSeverity.CRITICAL : TodoSeverity.WARNING,
                    openCases,
                    "/cafeteria/eligibility/verification",
                    null,
                    "All schools",
                    false,
                    null,
                    false,
                    true));
        }
        int totalCases = JdbcClient.create(ds)
                .sql("SELECT COUNT(*) FROM dbo.cafeteria_verification_cases WHERE school_year_id = ?")
                .param(schoolYear)
                .query(Integer.class)
                .optional()
                .orElse(0);
        if (totalCases > 0) {
            return List.of();
        }
        return List.of(new TodoItem(
                RULE_VERIFICATION_DUE + ":draw:y" + schoolYear,
                RULE_VERIFICATION_DUE,
                "Federal verification sample due",
                "Draw the October 1 USDA 3% Federal Verification sample.",
                TodoSeverity.WARNING,
                1,
                "/cafeteria/eligibility/verification",
                null,
                "All schools",
                false,
                null,
                false,
                true));
    }

    // ---- Rule 4: Cafeteria POS exceptions (conflicts, unclosed shifts, edit-check warnings) ------------

    private List<TodoItem> evalPosExceptions(
            DataSource ds, HomeReach reach, LocalDate today, Map<Long, String> schoolNames) {
        PermissionScope scope = reach.permissionScope(PERM_POS_EXCEPTIONS);
        if (scope.isEmpty()) {
            return List.of();
        }
        JdbcClient jdbc = JdbcClient.create(ds);
        Map<Long, int[]> bySchool = new HashMap<>(); // [openConflicts, priorDayOpenShifts, draftEditWarnings]

        // 1. Open offline sync conflicts
        List<Object> conflictParams = new ArrayList<>();
        StringBuilder conflictSql = new StringBuilder(
                "SELECT school_id, COUNT(*) AS cnt FROM dbo.cafeteria_sync_conflicts WHERE status = N'open'");
        appendSchoolScope(conflictSql, conflictParams, scope, "school_id");
        conflictSql.append(" GROUP BY school_id");
        jdbc.sql(conflictSql.toString()).params(conflictParams).query((rs, n) -> {
            bySchool.computeIfAbsent(rs.getLong("school_id"), k -> new int[3])[0] += rs.getInt("cnt");
            return null;
        }).list();

        // 2. Prior-day unclosed cashier shifts
        List<Object> shiftParams = new ArrayList<>();
        shiftParams.add(Date.valueOf(today));
        StringBuilder shiftSql = new StringBuilder(
                "SELECT school_id, COUNT(*) AS cnt FROM dbo.cafeteria_pos_shifts WHERE status = N'open' AND service_date < ?");
        appendSchoolScope(shiftSql, shiftParams, scope, "school_id");
        shiftSql.append(" GROUP BY school_id");
        jdbc.sql(shiftSql.toString()).params(shiftParams).query((rs, n) -> {
            bySchool.computeIfAbsent(rs.getLong("school_id"), k -> new int[3])[1] += rs.getInt("cnt");
            return null;
        }).list();

        // 3. Draft monthly claims with unresolved attendance edit-check warnings
        List<Object> claimParams = new ArrayList<>();
        StringBuilder claimSql = new StringBuilder("""
                SELECT school_id, SUM(edit_check_warning_count) AS cnt
                FROM dbo.cafeteria_monthly_claims
                WHERE status = N'draft' AND edit_check_warning_count > 0
                """);
        appendSchoolScope(claimSql, claimParams, scope, "school_id");
        claimSql.append(" GROUP BY school_id");
        jdbc.sql(claimSql.toString()).params(claimParams).query((rs, n) -> {
            bySchool.computeIfAbsent(rs.getLong("school_id"), k -> new int[3])[2] += rs.getInt("cnt");
            return null;
        }).list();

        List<TodoItem> out = new ArrayList<>();
        for (var entry : bySchool.entrySet()) {
            long schoolId = entry.getKey();
            int[] c = entry.getValue();
            int total = c[0] + c[1] + c[2];
            if (total <= 0) {
                continue;
            }
            List<String> parts = new ArrayList<>();
            if (c[0] > 0) parts.add(c[0] + " offline sync conflict(s)");
            if (c[1] > 0) parts.add(c[1] + " unclosed prior-day shift(s)");
            if (c[2] > 0) parts.add(c[2] + " attendance edit-check warning(s)");
            String href = c[0] > 0
                    ? "/cafeteria/accounts?schoolId=" + schoolId
                    : (c[1] > 0 ? "/cafeteria/shifts?schoolId=" + schoolId : "/cafeteria/claims?schoolId=" + schoolId);
            TodoSeverity sev = (c[0] > 0 || c[1] > 0) ? TodoSeverity.CRITICAL : TodoSeverity.WARNING;
            out.add(new TodoItem(
                    RULE_POS_EXCEPTIONS + ":s" + schoolId + ":" + today,
                    RULE_POS_EXCEPTIONS,
                    "Cafeteria POS exceptions need review",
                    String.join("; ", parts) + ".",
                    sev,
                    total,
                    href,
                    schoolId,
                    schoolNames.getOrDefault(schoolId, "School"),
                    false,
                    null,
                    false,
                    false));
        }
        return out;
    }

    // ---- Rule 5: Elementary morning Classroom Lunch Count pending --------------------------------------

    private List<TodoItem> evalLunchCountPending(
            DataSource ds, HomeReach reach, long schoolYear, LocalDate today, Map<Long, String> schoolNames) {
        PermissionScope scope = reach.permissionScope(PERM_LUNCH_COUNT_PENDING);
        if (scope.isEmpty()) {
            return List.of();
        }
        LocalTime nowLocal = LocalTime.now(clock.withZone(districtZone));
        record PendingSec(long sectionId, long schoolId, LocalTime cutoff) {}
        List<PendingSec> sections = JdbcClient.create(ds).sql("""
                        SELECT sec.id AS section_id, sec.school_id, cs.lunch_count_cutoff_time
                        FROM dbo.section_teachers AS st
                        JOIN dbo.sections AS sec ON sec.id = st.section_id
                        JOIN dbo.cafeteria_school_settings AS cs ON cs.school_id = sec.school_id
                        WHERE st.user_id = ?
                          AND st.active = 1
                          AND sec.school_year_id = ?
                          AND sec.active = 1
                          AND cs.classroom_lunch_count_enabled = 1
                          AND NOT EXISTS (
                              SELECT 1 FROM dbo.cafeteria_classroom_counts AS cc
                              WHERE cc.section_id = sec.id AND cc.service_date = ?
                          )
                        """)
                .params(reach.userId(), schoolYear, Date.valueOf(today))
                .query((rs, n) -> {
                    Time t = rs.getTime("lunch_count_cutoff_time");
                    return new PendingSec(
                            rs.getLong("section_id"),
                            rs.getLong("school_id"),
                            t == null ? LocalTime.of(9, 15) : t.toLocalTime());
                })
                .list();

        List<TodoItem> out = new ArrayList<>();
        for (PendingSec sec : sections) {
            if (!scope.covers(sec.schoolId())) {
                continue;
            }
            // Fire starting 15 minutes before kitchen cutoff (and stay visible while pending during morning).
            if (nowLocal.isBefore(sec.cutoff().minusMinutes(15))) {
                continue;
            }
            TodoSeverity sev = nowLocal.isAfter(sec.cutoff()) ? TodoSeverity.CRITICAL : TodoSeverity.WARNING;
            out.add(new TodoItem(
                    RULE_LUNCH_COUNT_PENDING + ":sec" + sec.sectionId() + ":" + today,
                    RULE_LUNCH_COUNT_PENDING,
                    "Classroom lunch count pending",
                    "Morning homeroom lunch count is due by " + sec.cutoff() + ".",
                    sev,
                    1,
                    "/cafeteria/classroom-counts?schoolId=" + sec.schoolId() + "&sectionId=" + sec.sectionId(),
                    sec.schoolId(),
                    schoolNames.getOrDefault(sec.schoolId(), "My classes"),
                    false,
                    null,
                    false,
                    false));
        }
        return out;
    }

    // ---- Internal Helpers ------------------------------------------------------------------------------

    private static void appendSchoolScope(
            StringBuilder sql, List<Object> params, PermissionScope scope, String col) {
        if (!scope.districtWide()) {
            sql.append(" AND ").append(col).append(" IN (");
            CafeteriaPosService.appendPlaceholders(sql, scope.schoolIds().size());
            sql.append(")");
            params.addAll(scope.schoolIds());
        }
    }

    private static boolean isCafeteriaEnabled(DataSource ds) {
        return JdbcClient.create(ds)
                .sql("SELECT enabled FROM dbo.district_modules WHERE module_key = N'cafeteria'")
                .query(Boolean.class)
                .optional()
                .orElse(false);
    }

    private static boolean isPosEnabled(DataSource ds) {
        return JdbcClient.create(ds)
                .sql("SELECT pos_enabled FROM dbo.cafeteria_district_settings WHERE id = 1")
                .query(Boolean.class)
                .optional()
                .orElse(true);
    }

    private static long currentSchoolYear(DataSource ds) {
        return JdbcClient.create(ds)
                .sql("SELECT TOP (1) id FROM dbo.school_years ORDER BY is_current DESC, starts_on DESC")
                .query(Long.class)
                .optional()
                .orElse(0L);
    }
}
