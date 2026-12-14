package org.hydrogen.domain.substitute;

import java.sql.Date;
import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalTime;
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
 * Evaluates the 3 Substitute Console &amp; Coverage Desk Smart Home To-Dos seeded in {@code V024},
 * gated fail-closed on {@code dbo.district_modules('substitutes') = 1}:
 * <ol>
 *   <li>{@code todos.substitutes_uncovered}: unfilled teacher absences today or unredeemed Day Passes
 *       past first bell;</li>
 *   <li>{@code todos.substitutes_review_pending}: substitute-submitted attendance sheets awaiting clerk confirmation;</li>
 *   <li>{@code todos.substitutes_notes_unread}: unread End-of-Day substitute notes for returning teachers
 *       and unreviewed admin-flagged notes for school administrators.</li>
 * </ol>
 *
 * <p>Returns counts and deep links only — never teacher or student names.
 */
public final class SubstituteTodoProvider {

    public static final String PERM_UNCOVERED = "todos.substitutes_uncovered";
    public static final String PERM_REVIEW_PENDING = "todos.substitutes_review_pending";
    public static final String PERM_NOTES_UNREAD = "todos.substitutes_notes_unread";

    public static final String RULE_UNCOVERED = "substitutes_uncovered";
    public static final String RULE_REVIEW_PENDING = "substitutes_review_pending";
    public static final String RULE_NOTES_UNREAD = "substitutes_notes_unread";

    private static final Set<String> RULE_IDS = Set.of(
            RULE_UNCOVERED,
            RULE_REVIEW_PENDING,
            RULE_NOTES_UNREAD);

    private static final LocalTime FIRST_BELL_FALLBACK = LocalTime.of(8, 30);

    private final Clock clock;
    private final ZoneId districtZone;

    public SubstituteTodoProvider() {
        this(Clock.system(PortalAccessService.DISTRICT_ZONE), PortalAccessService.DISTRICT_ZONE);
    }

    public SubstituteTodoProvider(String timeZone) {
        this(Clock.system(ZoneId.of(timeZone)), ZoneId.of(timeZone));
    }

    public SubstituteTodoProvider(Clock clock, ZoneId districtZone) {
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
        return reach.hasPermission(PERM_UNCOVERED)
                || reach.hasPermission(PERM_REVIEW_PENDING)
                || reach.hasPermission(PERM_NOTES_UNREAD);
    }

    public List<TodoItem> evaluate(DataSource ds, HomeReach reach, LocalDate today) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(reach, "reach");
        Objects.requireNonNull(today, "today");
        Map<Long, String> schoolNames = new HashMap<>();
        JdbcClient.create(ds).sql("SELECT id, name FROM dbo.schools").query((rs, n) -> {
            schoolNames.put(rs.getLong("id"), rs.getString("name"));
            return null;
        }).list();
        return evaluate(ds, reach, 0L, today, schoolNames);
    }

    public List<TodoItem> evaluate(
            DataSource ds, HomeReach reach, long schoolYear, LocalDate today, Map<Long, String> schoolNames) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(reach, "reach");
        Objects.requireNonNull(today, "today");
        if (!isModuleEnabled(ds)) {
            return List.of();
        }
        Map<Long, String> names = schoolNames == null ? Map.of() : schoolNames;
        List<TodoItem> out = new ArrayList<>();
        out.addAll(evalUncovered(ds, reach, today, names));
        out.addAll(evalReviewPending(ds, reach, today, names));
        out.addAll(evalNotesUnread(ds, reach, names));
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
        if (!hasRule(ruleId) || !isModuleEnabled(ds)) {
            return List.of();
        }
        Map<Long, String> names = schoolNames == null ? Map.of() : schoolNames;
        return switch (ruleId) {
            case RULE_UNCOVERED -> evalUncovered(ds, reach, today, names);
            case RULE_REVIEW_PENDING -> evalReviewPending(ds, reach, today, names);
            case RULE_NOTES_UNREAD -> evalNotesUnread(ds, reach, names);
            default -> List.of();
        };
    }

    // ---- Rule 1: Uncovered absences & unredeemed Day Passes past first bell -----------------------------

    private List<TodoItem> evalUncovered(
            DataSource ds, HomeReach reach, LocalDate today, Map<Long, String> schoolNames) {
        PermissionScope scope = reach.permissionScope(PERM_UNCOVERED);
        if (scope.isEmpty()) {
            return List.of();
        }
        JdbcClient jdbc = JdbcClient.create(ds);
        Date sqlToday = Date.valueOf(today);
        boolean pastFirstBell = !LocalTime.now(clock.withZone(districtZone)).isBefore(FIRST_BELL_FALLBACK);

        List<Object> params = new ArrayList<>();
        params.add(sqlToday);
        params.add(sqlToday);
        StringBuilder sql = new StringBuilder("""
                SELECT sa.school_id,
                       SUM(CASE WHEN sa.coverage_tier = N'unfilled' THEN 1 ELSE 0 END) AS unfilled_count,
                       SUM(CASE WHEN sa.coverage_tier = N'day_pass' AND dp.has_unredeemed = 1 THEN 1 ELSE 0 END) AS unredeemed_count
                FROM dbo.substitute_assignments AS sa
                OUTER APPLY (
                    SELECT TOP (1) 1 AS has_unredeemed
                    FROM dbo.substitute_day_passes AS d
                    WHERE d.assignment_id = sa.id
                      AND d.revoked_at IS NULL
                      AND d.redeemed_at IS NULL
                ) AS dp
                WHERE sa.status = N'active'
                  AND sa.starts_on <= ?
                  AND sa.ends_on >= ?
                """);
        if (!scope.districtWide()) {
            sql.append(" AND sa.school_id IN (");
            appendPlaceholders(sql, scope.schoolIds().size());
            sql.append(")");
            params.addAll(scope.schoolIds());
        }
        sql.append(" GROUP BY sa.school_id");

        List<TodoItem> out = new ArrayList<>();
        jdbc.sql(sql.toString()).params(params).query((rs, n) -> {
            long schoolId = rs.getLong("school_id");
            int unfilled = rs.getInt("unfilled_count");
            int unredeemed = pastFirstBell ? rs.getInt("unredeemed_count") : 0;
            int total = unfilled + unredeemed;
            if (total > 0) {
                TodoSeverity sev = unfilled > 0 ? TodoSeverity.CRITICAL : TodoSeverity.WARNING;
                String desc = unfilled > 0
                        ? unfilled + " teacher absence(s) still need coverage today."
                        : unredeemed + " substitute Day Pass(es) have not been redeemed yet.";
                out.add(new TodoItem(
                        RULE_UNCOVERED + ":s" + schoolId + ":" + today,
                        RULE_UNCOVERED,
                        "Absence coverage needed",
                        desc,
                        sev,
                        total,
                        "/substitutes?schoolId=" + schoolId,
                        schoolId,
                        schoolNames.getOrDefault(schoolId, "School"),
                        false,
                        null,
                        false,
                        false));
            }
            return null;
        }).list();

        return out;
    }

    // ---- Rule 2: Substitute attendance sheets awaiting clerk spot-check ---------------------------------

    private List<TodoItem> evalReviewPending(
            DataSource ds, HomeReach reach, LocalDate today, Map<Long, String> schoolNames) {
        PermissionScope scope = reach.permissionScope(PERM_REVIEW_PENDING);
        if (scope.isEmpty()) {
            return List.of();
        }
        JdbcClient jdbc = JdbcClient.create(ds);
        List<Object> params = new ArrayList<>();
        StringBuilder sql = new StringBuilder("""
                SELECT sa.school_id, COUNT(*) AS pending_sheets,
                       MIN(sub.attendance_date) AS oldest_date
                FROM dbo.attendance_submissions AS sub
                JOIN dbo.substitute_assignments AS sa ON sa.id = sub.substitute_assignment_id
                WHERE sub.substitute_assignment_id IS NOT NULL
                  AND sub.clerk_confirmed_at IS NULL
                """);
        if (!scope.districtWide()) {
            sql.append(" AND sa.school_id IN (");
            appendPlaceholders(sql, scope.schoolIds().size());
            sql.append(")");
            params.addAll(scope.schoolIds());
        }
        sql.append(" GROUP BY sa.school_id");

        List<TodoItem> out = new ArrayList<>();
        jdbc.sql(sql.toString()).params(params).query((rs, n) -> {
            long schoolId = rs.getLong("school_id");
            int count = rs.getInt("pending_sheets");
            Date oldest = rs.getDate("oldest_date");
            if (count > 0) {
                boolean overdue = oldest != null && oldest.toLocalDate().isBefore(today);
                out.add(new TodoItem(
                        RULE_REVIEW_PENDING + ":s" + schoolId,
                        RULE_REVIEW_PENDING,
                        "Substitute sheets awaiting review",
                        count + " substitute-submitted attendance sheet(s) await clerk confirmation.",
                        overdue ? TodoSeverity.CRITICAL : TodoSeverity.WARNING,
                        count,
                        "/substitutes?schoolId=" + schoolId,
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

    // ---- Rule 3: Unread End-of-Day notes (teacher) & admin-flagged notes (school admin) -----------------

    private List<TodoItem> evalNotesUnread(DataSource ds, HomeReach reach, Map<Long, String> schoolNames) {
        PermissionScope scope = reach.permissionScope(PERM_NOTES_UNREAD);
        if (scope.isEmpty()) {
            return List.of();
        }
        JdbcClient jdbc = JdbcClient.create(ds);
        List<TodoItem> out = new ArrayList<>();

        // Admin-flagged notes awaiting administrative review (for building/district admin reach).
        PermissionScope adminScope = reach.officeScope(PERM_NOTES_UNREAD);
        if (!adminScope.isEmpty()) {
            List<Object> params = new ArrayList<>();
            StringBuilder sql = new StringBuilder("""
                    SELECT school_id, COUNT(*) AS flagged_unread
                    FROM dbo.substitute_period_notes
                    WHERE flag_for_admin = 1
                      AND admin_reviewed_at IS NULL
                    """);
            if (!adminScope.districtWide()) {
                sql.append(" AND school_id IN (");
                appendPlaceholders(sql, adminScope.schoolIds().size());
                sql.append(")");
                params.addAll(adminScope.schoolIds());
            }
            sql.append(" GROUP BY school_id");
            jdbc.sql(sql.toString()).params(params).query((rs, n) -> {
                long schoolId = rs.getLong("school_id");
                int count = rs.getInt("flagged_unread");
                if (count > 0) {
                    out.add(new TodoItem(
                            RULE_NOTES_UNREAD + ":admin:s" + schoolId,
                            RULE_NOTES_UNREAD,
                            "Flagged substitute notes awaiting review",
                            count + " substitute note(s) flagged for administration need follow-up.",
                            TodoSeverity.CRITICAL,
                            count,
                            "/substitutes/feedback?flaggedOnly=true&schoolId=" + schoolId,
                            schoolId,
                            schoolNames.getOrDefault(schoolId, "School"),
                            false,
                            null,
                            false,
                            false));
                }
                return null;
            }).list();
        }

        // Unread returning-teacher notes for this signed-in user's own covered classes.
        int teacherUnread = jdbc.sql("""
                        SELECT COUNT(*)
                        FROM dbo.substitute_period_notes AS n
                        JOIN dbo.substitute_assignments AS sa ON sa.id = n.assignment_id
                        WHERE sa.absent_teacher_user_id = ?
                          AND n.teacher_reviewed_at IS NULL
                        """)
                .param(reach.userId())
                .query(Integer.class)
                .optional()
                .orElse(0);
        if (teacherUnread > 0) {
            out.add(new TodoItem(
                    RULE_NOTES_UNREAD + ":teacher:u" + reach.userId(),
                    RULE_NOTES_UNREAD,
                    "Substitute notes waiting for you",
                    teacherUnread + " end-of-day note(s) from your substitute are unread.",
                    TodoSeverity.INFO,
                    teacherUnread,
                    "/substitutes/feedback?unreadOnly=true",
                    null,
                    "My classes",
                    false,
                    null,
                    false,
                    true));
        }

        return out;
    }

    private static boolean isModuleEnabled(DataSource ds) {
        return JdbcClient.create(ds)
                .sql("SELECT enabled FROM dbo.district_modules WHERE module_key = N'substitutes'")
                .query(Boolean.class)
                .optional()
                .orElse(false);
    }

    private static void appendPlaceholders(StringBuilder sql, int count) {
        for (int i = 0; i < count; i++) {
            if (i > 0) sql.append(',');
            sql.append('?');
        }
    }
}
