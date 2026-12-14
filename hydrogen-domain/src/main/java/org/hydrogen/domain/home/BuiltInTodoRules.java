package org.hydrogen.domain.home;

import java.time.LocalDate;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import javax.sql.DataSource;
import org.hydrogen.domain.home.HomeReach.PermissionScope;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * The built-in To-Do rules that read the district's own tables. (The state's Count Day audit is
 * {@link CountDayTodoRule}.) Each rule is gated on the user's actual granted permissions from
 * {@code dbo.role_permissions}, preserving the school scope of the role assignment that grants each permission.
 *
 * <p>Plain wording only: nothing here names a vendor, and "Attendance Desk" is the place the front desk works.
 */
final class BuiltInTodoRules {

    static final String PERM_ATTENDANCE_NOT_TAKEN = "todos.attendance_not_taken";
    static final String PERM_ABSENCE_STREAK = "todos.absence_streak_unverified";
    static final String PERM_TARDIES_PILING_UP = "todos.tardies_piling_up";
    static final String PERM_SCHEDULE_CHANGE = "todos.schedule_change";
    static final String PERM_COUNT_DAY_WINDOW_RISK = "todos.count_day_window_risk";
    static final String PERM_ENROLLMENT_CODES_MISSING = "todos.enrollment_codes_missing";
    static final String PERM_SCHEDULING_EDIT_MASTER = "scheduling.edit_master";
    static final String PERM_SCHEDULING_VIEW = "scheduling.view";
    static final String PERM_STUDENTS_MENU = "students.menu";

    /** A section with no bell period (a daily, homeroom-style class) is due after this local time. */
    static final LocalTime DAILY_ATTENDANCE_DUE = LocalTime.of(9, 0);
    /** Ten-minute grace period after period start before a class counts as unsubmitted/overdue. */
    static final int ATTENDANCE_GRACE_SECONDS = 600;
    static final int STREAK_DAYS = 15;
    static final int STREAK_ABSENCES = 3;
    static final int TARDY_INSTRUCTIONAL_DAYS = 10;
    static final int TARDY_THRESHOLD = 3;
    static final int SCHEDULE_CHANGE_DAYS = 3;

    /** Shared due predicate (10-minute grace after period start; 9:00 a.m. for all-day classes). */
    static final String DUE = """
            ((s.bell_period_id IS NULL AND CAST(:nowTime AS TIME(0)) >= CAST(:dailyDue AS TIME(0)))
              OR (bp.starts_at IS NOT NULL AND DATEDIFF(SECOND, bp.starts_at, CAST(:nowTime AS TIME(0))) >= 600))""";

    /** {@code href} is null when the person lacks permission for the target page or no target page exists. */
    record Rule(String id, String title, String description, TodoSeverity severity, String href) {}

    /**
     * @param schoolId  the school the count covers; null for district totals and for the person's own classes
     * @param scope     middle segment of the item key ({@code s<id>}, {@code district}, {@code own}, or {@code y<sy>:...})
     * @param canSnooze false on same-day dated items (which already reset tomorrow), true otherwise
     */
    record Finding(Rule rule, Long schoolId, String scope, long count, String href, String keySuffix, String detail,
            TodoSeverity severity, boolean canSnooze) {}

    static final Rule UNSUBMITTED_ATTENDANCE = new Rule("unsubmitted_attendance", "Attendance not yet submitted",
            "Classes that have started and have no attendance submitted today.", TodoSeverity.CRITICAL,
            "/attendance/clerk");
    static final Rule PENDING_ABSENCE_EXCUSES = new Rule("pending_absence_excuses", "Absence excuses waiting for review",
            "Notes from families or staff that the Attendance Desk has not approved or denied.", TodoSeverity.WARNING,
            "/attendance/excuses");
    static final Rule UNEXCUSED_ABSENCE_STREAK = new Rule("unexcused_absence_streak", "Unverified absence streak",
            "Students with " + STREAK_ABSENCES + " or more consecutive unexcused, unverified days in the last "
                    + STREAK_DAYS + " days.", TodoSeverity.WARNING, "/students");
    static final Rule TARDIES_PILING_UP = new Rule("tardies_piling_up", "Tardies piling up",
            "Students with " + TARDY_THRESHOLD + " or more tardies in the last " + TARDY_INSTRUCTIONAL_DAYS
                    + " instructional days.", TodoSeverity.WARNING, "/students");
    static final Rule SCHEDULE_CHANGE = new Rule("schedule_change", "Recent schedule changes",
            "Students added to or dropped from your active classes in the last " + SCHEDULE_CHANGE_DAYS + " days.",
            TodoSeverity.INFO, null);
    static final Rule ENROLLMENT_CODES_MISSING = new Rule("enrollment_codes_missing", "Missing enrollment codes",
            "Current-year enrollments missing a state entry code, or exited enrollments missing an exit code.",
            TodoSeverity.WARNING, "/students");
    static final Rule MISSING_STATE_STUDENT_ID = new Rule("missing_state_student_id", "Missing state student ID",
            "Enrolled students with no state student ID on file.", TodoSeverity.WARNING, "/students");
    static final Rule MISSING_GUARDIAN_CONTACT = new Rule("missing_guardian_contact", "No guardian on file",
            "Enrolled students with no guardian linked to them.", TodoSeverity.INFO, "/students");
    static final Rule FTE_IMBALANCE = new Rule("fte_imbalance_alert", "Enrollment FTE needs attention",
            "Enrolled students whose open enrollments add up to less than 1.00 FTE (and are not shared-time), "
                    + "or who have no primary enrollment.", TodoSeverity.WARNING, "/students");
    static final Rule UNSCHEDULED_STUDENTS = new Rule("unscheduled_enrolled_students", "Enrolled but not scheduled",
            "Enrolled students with no active class in their schedule.", TodoSeverity.WARNING, "/students");
    static final Rule UNASSIGNED_SECTION_TEACHER = new Rule("unassigned_section_teacher", "Sections with no teacher",
            "Active sections with no teacher assigned for today.", TodoSeverity.CRITICAL, "/scheduling");

    static final List<Rule> ALL = List.of(
            UNSUBMITTED_ATTENDANCE,
            PENDING_ABSENCE_EXCUSES,
            UNEXCUSED_ABSENCE_STREAK,
            TARDIES_PILING_UP,
            SCHEDULE_CHANGE,
            ENROLLMENT_CODES_MISSING,
            MISSING_STATE_STUDENT_ID,
            MISSING_GUARDIAN_CONTACT,
            FTE_IMBALANCE,
            UNSCHEDULED_STUDENTS,
            UNASSIGNED_SECTION_TEACHER);

    private static final Set<String> RULE_IDS = Set.copyOf(ALL.stream().map(Rule::id).toList());

    private final JdbcClient jdbc;
    private final HomeReach reach;
    private final long schoolYear;
    private final LocalDate today;
    private final Map<String, Object> base;

    BuiltInTodoRules(DataSource ds, HomeReach reach, long schoolYear, LocalDate today, LocalTime now) {
        this.jdbc = JdbcClient.create(ds);
        this.reach = reach;
        this.schoolYear = schoolYear;
        this.today = today;
        this.base = HomeSql.params(reach, schoolYear, today);
        // Sent as text and cast in SQL: the driver would send a time value as a datetime, which SQL Server cannot compare to TIME.
        base.put("nowTime", now.withNano(0).toString());
        base.put("dailyDue", DAILY_ATTENDANCE_DUE.toString());
    }

    static boolean hasRule(String ruleId) {
        return RULE_IDS.contains(ruleId);
    }

    List<Finding> evaluate() {
        List<Finding> findings = new ArrayList<>();
        for (Rule rule : ALL) {
            findings.addAll(evaluateRule(rule.id()));
        }
        return findings;
    }

    /** Evaluates ONLY the single built-in rule matching {@code ruleId} (used by single-rule dismiss validation). */
    List<Finding> evaluateRule(String ruleId) {
        return switch (ruleId) {
            case "unsubmitted_attendance" -> evalUnsubmittedAttendance();
            case "pending_absence_excuses" -> evalPendingExcuses();
            case "unexcused_absence_streak" -> evalAbsenceStreak();
            case "tardies_piling_up" -> evalTardiesPilingUp();
            case "schedule_change" -> evalScheduleChange();
            case "enrollment_codes_missing" -> evalEnrollmentCodesMissing();
            case "missing_state_student_id" -> evalMissingStateId();
            case "missing_guardian_contact" -> evalMissingGuardian();
            case "fte_imbalance_alert" -> evalFteImbalance();
            case "unscheduled_enrolled_students" -> evalUnscheduledStudents();
            case "unassigned_section_teacher" -> evalUnassignedSectionTeacher();
            default -> List.of();
        };
    }

    // ---- per-rule evaluators (each enforces its exact V004 permission & per-assignment school scope) --------

    private List<Finding> evalUnsubmittedAttendance() {
        List<Finding> out = new ArrayList<>();
        PermissionScope teacherScope = reach.teacherScope(PERM_ATTENDANCE_NOT_TAKEN);
        if (!teacherScope.isEmpty()) {
            teacherUnsubmitted(teacherScope).ifPresent(out::add);
        }
        PermissionScope officeScope = reach.officeScope(PERM_ATTENDANCE_NOT_TAKEN);
        if (!officeScope.isEmpty()) {
            out.addAll(group(UNSUBMITTED_ATTENDANCE, officeScope, officeUnsubmitted(officeScope), true,
                    schoolId -> reach.canOpenOfficeAttendance(schoolId) ? "/attendance/clerk" : null));
        }
        return out;
    }

    private List<Finding> evalPendingExcuses() {
        PermissionScope officeScope = reach.officeScope(PERM_ATTENDANCE_NOT_TAKEN);
        if (officeScope.isEmpty()) {
            return List.of();
        }
        return group(PENDING_ABSENCE_EXCUSES, officeScope, pendingExcuses(officeScope), false,
                schoolId -> reach.canOpenOfficeAttendance(schoolId) ? "/attendance/excuses" : null);
    }

    private List<Finding> evalAbsenceStreak() {
        List<Finding> out = new ArrayList<>();
        PermissionScope teacherScope = reach.teacherScope(PERM_ABSENCE_STREAK);
        if (!teacherScope.isEmpty()) {
            teacherUnexcusedStreaks(teacherScope).ifPresent(out::add);
        }
        PermissionScope officeScope = reach.officeScope(PERM_ABSENCE_STREAK);
        if (!officeScope.isEmpty()) {
            out.addAll(group(UNEXCUSED_ABSENCE_STREAK, officeScope, officeUnexcusedStreaks(officeScope), false,
                    this::studentsHref));
        }
        return out;
    }

    private List<Finding> evalTardiesPilingUp() {
        List<Finding> out = new ArrayList<>();
        PermissionScope teacherScope = reach.teacherScope(PERM_TARDIES_PILING_UP);
        if (!teacherScope.isEmpty()) {
            teacherTardies(teacherScope).ifPresent(out::add);
        }
        PermissionScope officeScope = reach.officeScope(PERM_TARDIES_PILING_UP);
        if (!officeScope.isEmpty()) {
            out.addAll(group(TARDIES_PILING_UP, officeScope, officeTardies(officeScope), false, this::studentsHref));
        }
        return out;
    }

    private List<Finding> evalScheduleChange() {
        PermissionScope teacherScope = reach.teacherScope(PERM_SCHEDULE_CHANGE);
        if (teacherScope.isEmpty()) {
            return List.of();
        }
        Map<String, Object> p = new LinkedHashMap<>(base);
        p.put("permTeacherSchools", HomeSql.idsOrNone(teacherScope.schoolIds()));
        p.put("changeSince", today.minusDays(SCHEDULE_CHANGE_DAYS));
        String sql = String.join("\n",
                "SELECT COUNT(*) AS cnt,",
                "       MIN(CASE WHEN s.takes_attendance = 1 THEN s.id END) AS first_section",
                "FROM dbo.student_schedules ss",
                "JOIN dbo.sections s ON s.id = ss.section_id",
                "LEFT JOIN dbo.terms t ON t.id = s.term_id",
                "WHERE s.active = 1 AND s.school_year_id = :sy",
                "  AND (s.term_id IS NULL OR (t.starts_on <= :today AND t.ends_on >= :today))",
                "  AND " + HomeSql.teacherPredicate(teacherScope, "permTeacherSchools"),
                "  AND ((ss.status = N'active' AND ss.start_date >= :changeSince AND ss.start_date <= :today)",
                "       OR (ss.status = N'dropped' AND ss.end_date >= :changeSince AND ss.end_date <= :today))");
        long[] row = HomeSql.bind(jdbc, sql, p).query((rs, n) -> {
            long firstSec = rs.getLong("first_section");
            boolean firstNull = rs.wasNull();
            long cnt = rs.getLong("cnt");
            return new long[] {cnt, firstNull ? 0L : firstSec};
        }).single();
        if (row[0] <= 0) {
            return List.of();
        }
        String href = row[1] > 0 ? "/attendance/sections/" + row[1] : null;
        return List.of(undatedOwnFinding(SCHEDULE_CHANGE, row[0], href));
    }

    private List<Finding> evalEnrollmentCodesMissing() {
        PermissionScope officeScope = reach.officeScope(PERM_ENROLLMENT_CODES_MISSING);
        if (officeScope.isEmpty()) {
            return List.of();
        }
        Map<String, Object> p = scopeParams(officeScope);
        String filter = HomeSql.named(reach.studentFilter(), p);
        Map<Long, Long> bySchool = counts("""
                SELECT en.school_id AS grp, COUNT(DISTINCT en.id) AS n
                FROM dbo.enrollments en JOIN dbo.students s ON s.id = en.student_id
                WHERE en.start_date <= :today
                  AND (en.school_year_id IS NULL OR en.school_year_id = :sy)
                  AND (:permAll = 1 OR en.school_id IN (:permSchools))
                  AND\s""" + filter + """
                  AND ((en.entry_code IS NULL OR LTRIM(RTRIM(en.entry_code)) = N'')
                       OR (en.end_date IS NOT NULL AND (en.exit_code IS NULL OR LTRIM(RTRIM(en.exit_code)) = N'')))
                GROUP BY en.school_id""", p);
        return group(ENROLLMENT_CODES_MISSING, officeScope, bySchool, false, this::studentsHref);
    }

    private List<Finding> evalMissingStateId() {
        PermissionScope officeScope = reach.officeScope(PERM_ENROLLMENT_CODES_MISSING);
        if (officeScope.isEmpty()) {
            return List.of();
        }
        return group(MISSING_STATE_STUDENT_ID, officeScope, missingStateIds(officeScope), false, this::studentsHref);
    }

    private List<Finding> evalMissingGuardian() {
        PermissionScope officeScope = reach.officeScope(PERM_ENROLLMENT_CODES_MISSING);
        if (officeScope.isEmpty()) {
            return List.of();
        }
        return group(MISSING_GUARDIAN_CONTACT, officeScope, studentCounts(officeScope, """
                NOT EXISTS (SELECT 1 FROM dbo.student_guardians sg WHERE sg.student_id = s.id AND sg.ended_at IS NULL)"""),
                false, this::studentsHref);
    }

    private List<Finding> evalFteImbalance() {
        PermissionScope officeScope = reach.officeScope(PERM_ENROLLMENT_CODES_MISSING);
        if (officeScope.isEmpty()) {
            return List.of();
        }
        return group(FTE_IMBALANCE, officeScope, studentCounts(officeScope, FTE_PREDICATE), false, this::studentsHref);
    }

    private List<Finding> evalUnscheduledStudents() {
        PermissionScope officeScope = reach.officeScope(PERM_ENROLLMENT_CODES_MISSING);
        if (officeScope.isEmpty()) {
            return List.of();
        }
        return group(UNSCHEDULED_STUDENTS, officeScope, studentCounts(officeScope, """
                NOT EXISTS (SELECT 1 FROM dbo.student_schedules ss
                            WHERE ss.student_id = s.id AND ss.status = N'active' AND ss.start_date <= :today
                              AND (ss.end_date IS NULL OR ss.end_date >= :today))"""), false, this::studentsHref);
    }

    private List<Finding> evalUnassignedSectionTeacher() {
        PermissionScope officeScope = reach.officeScope(PERM_SCHEDULING_EDIT_MASTER);
        if (officeScope.isEmpty()) {
            return List.of();
        }
        return group(UNASSIGNED_SECTION_TEACHER, officeScope, unassignedSections(officeScope), false,
                schoolId -> reach.hasPermissionAt(PERM_SCHEDULING_VIEW, schoolId) ? "/scheduling" : null);
    }

    // ---- shared counts (also used by Staff Today) -----------------------------------------------------------

    Map<Long, Long> pendingExcuses(PermissionScope scope) {
        Map<String, Object> p = scopeParams(scope);
        String filter = HomeSql.named(reach.studentFilter(), p);
        return counts("""
                SELECT ae.school_id AS grp, COUNT(*) AS n
                FROM dbo.absence_excuses ae JOIN dbo.students s ON s.id = ae.student_id
                WHERE ae.status = N'pending' AND (:permAll = 1 OR ae.school_id IN (:permSchools)) AND\s""" + filter
                + " GROUP BY ae.school_id", p);
    }

    Map<Long, Long> missingStateIds(PermissionScope scope) {
        return studentCounts(scope, "s.state_student_id IS NULL");
    }

    /** Students at the schools of {@code scope} with an open enrollment, by school. */
    Map<Long, Long> enrolledStudents(PermissionScope scope) {
        return studentCounts(scope, "1 = 1");
    }

    Map<Long, Long> unexcusedToday(PermissionScope scope) {
        Map<String, Object> p = scopeParams(scope);
        String filter = HomeSql.named(reach.studentFilter(), p);
        return counts("""
                SELECT da.home_school_id AS grp, COUNT(DISTINCT da.student_id) AS n
                FROM dbo.daily_attendances da JOIN dbo.students s ON s.id = da.student_id
                WHERE da.attendance_date = :today AND da.daily_status = N'absent_unexcused'
                  AND (:permAll = 1 OR da.home_school_id IN (:permSchools)) AND\s""" + filter
                + " GROUP BY da.home_school_id", p);
    }

    private Map<Long, Long> officeUnexcusedStreaks(PermissionScope scope) {
        Map<String, Object> p = scopeParams(scope);
        p.put("since", today.minusDays(STREAK_DAYS - 1L));
        p.put("streak", STREAK_ABSENCES);
        String filter = HomeSql.named(reach.studentFilter(), p);
        return counts(String.join("\n",
                "WITH recorded AS (",
                "  SELECT da.home_school_id AS grp, da.student_id, da.attendance_date,",
                "         CASE WHEN da.daily_status = N'absent_unexcused'",
                "               AND da.clerk_override = 0",
                "               AND NOT EXISTS (SELECT 1 FROM dbo.attendance_records ar",
                "                               WHERE ar.student_id = da.student_id",
                "                                 AND ar.attendance_date = da.attendance_date",
                "                                 AND ar.clerk_locked = 1)",
                "              THEN 1 ELSE 0 END AS unverified_unexcused,",
                "         ROW_NUMBER() OVER (PARTITION BY da.home_school_id, da.student_id ORDER BY da.attendance_date) AS rn_all",
                "  FROM dbo.daily_attendances da JOIN dbo.students s ON s.id = da.student_id",
                "  WHERE da.attendance_date >= :since AND da.attendance_date <= :today",
                "    AND da.daily_status <> N'not_in_session'",
                "    AND (:permAll = 1 OR da.home_school_id IN (:permSchools))",
                "    AND EXISTS (SELECT 1 FROM dbo.enrollments oe WHERE oe.student_id = da.student_id",
                "                AND oe.school_id = da.home_school_id AND oe.end_date IS NULL)",
                "    AND " + filter,
                "),",
                "streaks AS (",
                "  SELECT grp, student_id,",
                "         rn_all - ROW_NUMBER() OVER (PARTITION BY grp, student_id ORDER BY attendance_date) AS island",
                "  FROM recorded WHERE unverified_unexcused = 1",
                ")",
                "SELECT x.grp AS grp, COUNT(*) AS n FROM (",
                "  SELECT DISTINCT grp, student_id FROM streaks",
                "  GROUP BY grp, student_id, island HAVING COUNT(*) >= :streak",
                ") x GROUP BY x.grp"), p);
    }

    private Optional<Finding> teacherUnexcusedStreaks(PermissionScope teacherScope) {
        Map<String, Object> p = new LinkedHashMap<>(base);
        p.put("permTeacherSchools", HomeSql.idsOrNone(teacherScope.schoolIds()));
        p.put("since", today.minusDays(STREAK_DAYS - 1L));
        p.put("streak", STREAK_ABSENCES);
        String sql = String.join("\n",
                "WITH teacher_students AS (",
                "  SELECT DISTINCT ss.student_id",
                "  FROM dbo.student_schedules ss",
                "  JOIN dbo.sections s ON s.id = ss.section_id",
                "  LEFT JOIN dbo.terms t ON t.id = s.term_id",
                "  WHERE ss.status = N'active' AND ss.start_date <= :today",
                "    AND (ss.end_date IS NULL OR ss.end_date >= :today)",
                "    AND s.active = 1 AND s.school_year_id = :sy",
                "    AND (s.term_id IS NULL OR (t.starts_on <= :today AND t.ends_on >= :today))",
                "    AND " + HomeSql.teacherPredicate(teacherScope, "permTeacherSchools"),
                "),",
                "recorded AS (",
                "  SELECT da.student_id, da.attendance_date,",
                "         CASE WHEN da.daily_status = N'absent_unexcused'",
                "               AND da.clerk_override = 0",
                "               AND NOT EXISTS (SELECT 1 FROM dbo.attendance_records ar",
                "                               WHERE ar.student_id = da.student_id",
                "                                 AND ar.attendance_date = da.attendance_date",
                "                                 AND ar.clerk_locked = 1)",
                "              THEN 1 ELSE 0 END AS unverified_unexcused,",
                "         ROW_NUMBER() OVER (PARTITION BY da.student_id ORDER BY da.attendance_date) AS rn_all",
                "  FROM dbo.daily_attendances da",
                "  WHERE da.attendance_date >= :since AND da.attendance_date <= :today",
                "    AND da.daily_status <> N'not_in_session'",
                "    AND EXISTS (SELECT 1 FROM teacher_students ts WHERE ts.student_id = da.student_id)",
                "),",
                "streaks AS (",
                "  SELECT student_id,",
                "         rn_all - ROW_NUMBER() OVER (PARTITION BY student_id ORDER BY attendance_date) AS island",
                "  FROM recorded WHERE unverified_unexcused = 1",
                ")",
                "SELECT COUNT(*) AS n FROM (",
                "  SELECT DISTINCT student_id FROM streaks",
                "  GROUP BY student_id, island HAVING COUNT(*) >= :streak",
                ") x");
        long n = HomeSql.bind(jdbc, sql, p).query(Long.class).single();
        return n > 0 ? Optional.of(undatedOwnFinding(UNEXCUSED_ABSENCE_STREAK, n,
                reach.hasPermission(PERM_STUDENTS_MENU) ? "/students" : null)) : Optional.empty();
    }

    private Map<Long, Long> officeTardies(PermissionScope scope) {
        List<Long> schoolIds = scope.districtWide()
                ? jdbc.sql("SELECT id FROM dbo.schools WHERE active = 1").query(Long.class).list()
                : List.copyOf(scope.schoolIds());
        if (schoolIds.isEmpty()) {
            return Map.of();
        }
        Map<LocalDate, List<Long>> schoolsByCutoff = groupSchoolsByInstructionalCutoff(schoolIds, TARDY_INSTRUCTIONAL_DAYS);
        Map<Long, Long> merged = new LinkedHashMap<>();
        for (var entry : schoolsByCutoff.entrySet()) {
            Map<String, Object> p = new LinkedHashMap<>(base);
            p.put("permAll", 0);
            p.put("permSchools", HomeSql.idsOrNone(entry.getValue()));
            p.put("tardySince", entry.getKey());
            p.put("tardyThreshold", TARDY_THRESHOLD);
            String filter = HomeSql.named(reach.studentFilter(), p);
            Map<Long, Long> partial = counts(String.join("\n",
                    "SELECT x.grp AS grp, COUNT(*) AS n FROM (",
                    "  SELECT t.grp, t.student_id FROM (",
                    "    SELECT DISTINCT en.school_id AS grp, ar.student_id, ar.attendance_date, ar.section_id AS src_id",
                    "    FROM dbo.attendance_records ar",
                    "    JOIN dbo.attendance_codes ac ON ac.id = ar.attendance_code_id",
                    "    JOIN dbo.enrollments en ON en.student_id = ar.student_id AND en.end_date IS NULL",
                    "         AND (en.school_year_id IS NULL OR en.school_year_id = :sy)",
                    "    JOIN dbo.students s ON s.id = ar.student_id",
                    "    WHERE ac.category = N'tardy'",
                    "      AND ar.attendance_date >= :tardySince AND ar.attendance_date <= :today",
                    "      AND en.school_id IN (:permSchools)",
                    "      AND " + filter,
                    "    UNION ALL",
                    "    SELECT da.home_school_id AS grp, da.student_id, da.attendance_date, CAST(-1 AS BIGINT) AS src_id",
                    "    FROM dbo.daily_attendances da JOIN dbo.students s ON s.id = da.student_id",
                    "    WHERE da.daily_status = N'tardy'",
                    "      AND da.attendance_date >= :tardySince AND da.attendance_date <= :today",
                    "      AND da.home_school_id IN (:permSchools)",
                    "      AND EXISTS (SELECT 1 FROM dbo.enrollments oe WHERE oe.student_id = da.student_id",
                    "                  AND oe.school_id = da.home_school_id AND oe.end_date IS NULL)",
                    "      AND NOT EXISTS (SELECT 1 FROM dbo.attendance_records ar2",
                    "                      JOIN dbo.attendance_codes ac2 ON ac2.id = ar2.attendance_code_id",
                    "                      WHERE ar2.student_id = da.student_id AND ar2.attendance_date = da.attendance_date",
                    "                        AND ac2.category = N'tardy')",
                    "      AND " + filter,
                    "  ) t GROUP BY t.grp, t.student_id HAVING COUNT(*) >= :tardyThreshold",
                    ") x GROUP BY x.grp"), p);
            partial.forEach((k, v) -> merged.merge(k, v, Long::sum));
        }
        return merged;
    }

    private Optional<Finding> teacherTardies(PermissionScope teacherScope) {
        List<Long> schoolIds = teacherScope.districtWide()
                ? jdbc.sql("SELECT id FROM dbo.schools WHERE active = 1").query(Long.class).list()
                : List.copyOf(teacherScope.schoolIds());
        LocalDate cutoff = schoolIds.isEmpty()
                ? tenthInstructionalFallback(today, TARDY_INSTRUCTIONAL_DAYS)
                : groupSchoolsByInstructionalCutoff(schoolIds, TARDY_INSTRUCTIONAL_DAYS).keySet().stream()
                        .min(LocalDate::compareTo).orElse(today.minusDays(14));
        Map<String, Object> p = new LinkedHashMap<>(base);
        p.put("permTeacherSchools", HomeSql.idsOrNone(teacherScope.schoolIds()));
        p.put("tardySince", cutoff);
        p.put("tardyThreshold", TARDY_THRESHOLD);
        String sql = String.join("\n",
                "WITH teacher_students AS (",
                "  SELECT DISTINCT ss.student_id",
                "  FROM dbo.student_schedules ss",
                "  JOIN dbo.sections s ON s.id = ss.section_id",
                "  LEFT JOIN dbo.terms t ON t.id = s.term_id",
                "  WHERE ss.status = N'active' AND ss.start_date <= :today",
                "    AND (ss.end_date IS NULL OR ss.end_date >= :today)",
                "    AND s.active = 1 AND s.school_year_id = :sy",
                "    AND (s.term_id IS NULL OR (t.starts_on <= :today AND t.ends_on >= :today))",
                "    AND " + HomeSql.teacherPredicate(teacherScope, "permTeacherSchools"),
                ")",
                "SELECT COUNT(*) AS n FROM (",
                "  SELECT t.student_id FROM (",
                "    SELECT ar.student_id, ar.attendance_date, ar.section_id AS src_id",
                "    FROM dbo.attendance_records ar",
                "    JOIN dbo.attendance_codes ac ON ac.id = ar.attendance_code_id",
                "    WHERE ac.category = N'tardy'",
                "      AND ar.attendance_date >= :tardySince AND ar.attendance_date <= :today",
                "      AND EXISTS (SELECT 1 FROM teacher_students ts WHERE ts.student_id = ar.student_id)",
                "    UNION ALL",
                "    SELECT da.student_id, da.attendance_date, CAST(-1 AS BIGINT) AS src_id",
                "    FROM dbo.daily_attendances da",
                "    WHERE da.daily_status = N'tardy'",
                "      AND da.attendance_date >= :tardySince AND da.attendance_date <= :today",
                "      AND EXISTS (SELECT 1 FROM teacher_students ts WHERE ts.student_id = da.student_id)",
                "      AND NOT EXISTS (SELECT 1 FROM dbo.attendance_records ar2",
                "                      JOIN dbo.attendance_codes ac2 ON ac2.id = ar2.attendance_code_id",
                "                      WHERE ar2.student_id = da.student_id AND ar2.attendance_date = da.attendance_date",
                "                        AND ac2.category = N'tardy')",
                "  ) t GROUP BY t.student_id HAVING COUNT(*) >= :tardyThreshold",
                ") x");
        long n = HomeSql.bind(jdbc, sql, p).query(Long.class).single();
        return n > 0 ? Optional.of(undatedOwnFinding(TARDIES_PILING_UP, n,
                reach.hasPermission(PERM_STUDENTS_MENU) ? "/students" : null)) : Optional.empty();
    }

    private Map<LocalDate, List<Long>> groupSchoolsByInstructionalCutoff(List<Long> schoolIds, int instructionalDays) {
        LocalDate floor = today.minusDays(Math.max(45L, instructionalDays * 4L));
        Map<LocalDate, String> districtCal = new HashMap<>();
        Map<Long, Map<LocalDate, String>> schoolCal = new HashMap<>();
        HomeSql.bind(jdbc, """
                SELECT school_id, calendar_date, day_type FROM dbo.calendar_days
                WHERE school_year_id = :sy AND calendar_date >= :floor AND calendar_date <= :today
                  AND (school_id IS NULL OR school_id IN (:schools))""",
                Map.of("sy", schoolYear, "floor", floor, "today", today, "schools", HomeSql.idsOrNone(schoolIds)))
                .query((rs, n) -> {
                    long sch = rs.getLong("school_id");
                    boolean districtRow = rs.wasNull();
                    LocalDate d = rs.getDate("calendar_date").toLocalDate();
                    String type = rs.getString("day_type");
                    if (districtRow) {
                        districtCal.put(d, type);
                    } else {
                        schoolCal.computeIfAbsent(sch, k -> new HashMap<>()).put(d, type);
                    }
                    return null;
                }).list();

        Map<Long, Map<LocalDate, Boolean>> schoolRd = new HashMap<>();
        HomeSql.bind(jdbc, """
                SELECT school_id, calendar_date, in_session FROM dbo.rotation_days
                WHERE school_year_id = :sy AND calendar_date >= :floor AND calendar_date <= :today
                  AND school_id IN (:schools)""",
                Map.of("sy", schoolYear, "floor", floor, "today", today, "schools", HomeSql.idsOrNone(schoolIds)))
                .query((rs, n) -> {
                    schoolRd.computeIfAbsent(rs.getLong("school_id"), k -> new HashMap<>())
                            .put(rs.getDate("calendar_date").toLocalDate(), rs.getBoolean("in_session"));
                    return null;
                }).list();

        Map<LocalDate, List<Long>> byCutoff = new LinkedHashMap<>();
        for (Long schoolId : schoolIds) {
            Map<LocalDate, String> cal = schoolCal.getOrDefault(schoolId, Map.of());
            Map<LocalDate, Boolean> rd = schoolRd.getOrDefault(schoolId, Map.of());
            LocalDate cutoff = floor;
            int found = 0;
            for (LocalDate d = today; !d.isBefore(floor); d = d.minusDays(1)) {
                String type = cal.getOrDefault(d, districtCal.get(d));
                Boolean inSess = rd.get(d);
                boolean open = (type == null ? d.getDayOfWeek().getValue() <= 5
                        : ("instructional".equals(type) || "half_day".equals(type) || "count_day".equals(type)
                                || "delayed_start".equals(type) || "early_release_weather".equals(type)))
                        && (inSess == null || inSess);
                if (open && ++found == instructionalDays) {
                    cutoff = d;
                    break;
                }
            }
            byCutoff.computeIfAbsent(cutoff, k -> new ArrayList<>()).add(schoolId);
        }
        return byCutoff;
    }

    private static LocalDate tenthInstructionalFallback(LocalDate today, int instructionalDays) {
        int found = 0;
        for (LocalDate d = today; !d.isBefore(today.minusDays(45)); d = d.minusDays(1)) {
            if (d.getDayOfWeek().getValue() <= 5 && ++found == instructionalDays) {
                return d;
            }
        }
        return today.minusDays(14);
    }

    private Map<Long, Long> unassignedSections(PermissionScope scope) {
        Map<String, Object> p = scopeParams(scope);
        return counts("""
                SELECT s.school_id AS grp, COUNT(*) AS n
                FROM dbo.sections s LEFT JOIN dbo.terms t ON t.id = s.term_id
                WHERE s.active = 1 AND s.school_year_id = :sy
                  AND (s.term_id IS NULL OR (t.starts_on <= :today AND t.ends_on >= :today))
                  AND (:permAll = 1 OR s.school_id IN (:permSchools))
                  AND NOT\s""" + HomeSql.HAS_TEACHER + " GROUP BY s.school_id", p);
    }

    private Map<Long, Long> officeUnsubmitted(PermissionScope scope) {
        Map<String, Object> p = scopeParams(scope);
        return counts(String.join("\n",
                HomeSql.DAY_INFO_CTE,
                "SELECT x.grp AS grp, COUNT(*) AS n FROM (",
                "  SELECT DISTINCT s.id AS sid,",
                "         CASE WHEN :permAll = 1 OR s.school_id IN (:permSchools) THEN s.school_id",
                "              ELSE s.host_school_id END AS grp",
                HomeSql.MEETS_TODAY_FROM,
                "    AND s.takes_attendance = 1",
                "    AND " + HomeSql.officeSectionPredicate(scope, "permSchools"),
                "    AND " + NOT_SUBMITTED,
                "    AND " + DUE,
                ") x GROUP BY x.grp"), p);
    }

    private Optional<Finding> teacherUnsubmitted(PermissionScope teacherScope) {
        Map<String, Object> p = new LinkedHashMap<>(base);
        p.put("permTeacherSchools", HomeSql.idsOrNone(teacherScope.schoolIds()));
        String sql = String.join("\n",
                HomeSql.DAY_INFO_CTE,
                "SELECT s.id AS sid, MIN(COALESCE(bp.starts_at, CAST('23:59:59' AS TIME(0)))) AS first_start",
                HomeSql.MEETS_TODAY_FROM,
                "  AND s.takes_attendance = 1",
                "  AND " + HomeSql.teacherPredicate(teacherScope, "permTeacherSchools"),
                "  AND " + NOT_SUBMITTED,
                "  AND " + DUE,
                "GROUP BY s.id ORDER BY first_start, s.id");
        List<Long> sections = HomeSql.bind(jdbc, sql, p).query((rs, n) -> rs.getLong("sid")).list();
        if (sections.isEmpty()) {
            return Optional.empty();
        }
        String href = "/attendance/sections/" + sections.getFirst();
        return Optional.of(new Finding(UNSUBMITTED_ATTENDANCE, null, "own", sections.size(), href,
                ":" + today, "", UNSUBMITTED_ATTENDANCE.severity(), false));
    }

    private static final String NOT_SUBMITTED = """
            NOT EXISTS (SELECT 1 FROM dbo.attendance_submissions sub
                        WHERE sub.section_id = s.id AND sub.attendance_date = :today)""";

    private static final String FTE_PREDICATE = """
            (NOT EXISTS (SELECT 1 FROM dbo.enrollments p WHERE p.student_id = s.id AND p.end_date IS NULL
                           AND p.is_primary = 1 AND (p.school_year_id IS NULL OR p.school_year_id = :sy))
             OR ((SELECT COALESCE(SUM(o.fte), 0) FROM dbo.enrollments o WHERE o.student_id = s.id AND o.end_date IS NULL
                    AND (o.school_year_id IS NULL OR o.school_year_id = :sy)) < 1.00
                 AND NOT EXISTS (SELECT 1 FROM dbo.enrollments sh WHERE sh.student_id = s.id AND sh.end_date IS NULL
                                   AND sh.enrollment_role IN (N'operating_shared_time', N'nonpublic_shared_time')
                                   AND (sh.school_year_id IS NULL OR sh.school_year_id = :sy))))""";

    /** Open enrollments at the schools of {@code scope}, joined to visible students, filtered by {@code predicate} on {@code s}. */
    private Map<Long, Long> studentCounts(PermissionScope scope, String predicate) {
        Map<String, Object> p = scopeParams(scope);
        String filter = HomeSql.named(reach.studentFilter(), p);
        return counts("""
                SELECT en.school_id AS grp, COUNT(DISTINCT s.id) AS n
                FROM dbo.enrollments en JOIN dbo.students s ON s.id = en.student_id
                WHERE en.end_date IS NULL AND en.start_date <= :today
                  AND (en.school_year_id IS NULL OR en.school_year_id = :sy)
                  AND (:permAll = 1 OR en.school_id IN (:permSchools))
                  AND\s""" + filter + " AND " + predicate + " GROUP BY en.school_id", p);
    }

    private Map<String, Object> scopeParams(PermissionScope scope) {
        Map<String, Object> p = new LinkedHashMap<>(base);
        p.put("permAll", scope.districtWide() ? 1 : 0);
        p.put("permSchools", HomeSql.idsOrNone(scope.schoolIds()));
        return p;
    }

    private Map<Long, Long> counts(String sql, Map<String, Object> params) {
        Map<Long, Long> counts = new LinkedHashMap<>();
        HomeSql.bind(jdbc, sql, params).query((rs, n) -> {
            counts.put(rs.getLong("grp"), rs.getLong("n"));
            return null;
        }).list();
        return counts;
    }

    private String studentsHref(Long schoolId) {
        return reach.hasPermissionAt(PERM_STUDENTS_MENU, schoolId) ? "/students" : null;
    }

    private Finding undatedOwnFinding(Rule rule, long count, String href) {
        return new Finding(rule, null, "y" + schoolYear + ":own", count, href, ":c" + count, "", rule.severity(), true);
    }

    /**
     * Turns per-school counts into findings: one total for a district-wide permission scope, otherwise one per school
     * covered by {@code scope}. Dated keys carry {@code :today} (and omit 24h snooze); undated keys carry
     * {@code :y<yearId>:<scope>:c<count>} so dismissals reset across school years and resurface when counts increase.
     */
    private List<Finding> group(Rule rule, PermissionScope scope, Map<Long, Long> bySchool, boolean datedKey,
            Function<Long, String> hrefForSchool) {
        if (scope.districtWide()) {
            long total = bySchool.values().stream().mapToLong(Long::longValue).sum();
            if (total <= 0) {
                return List.of();
            }
            String href = hrefForSchool.apply(null);
            if (datedKey) {
                return List.of(new Finding(rule, null, "district", total, href, ":" + today, "",
                        rule.severity(), false));
            }
            return List.of(new Finding(rule, null, "y" + schoolYear + ":district", total, href, ":c" + total, "",
                    rule.severity(), true));
        }
        List<Finding> findings = new ArrayList<>();
        bySchool.entrySet().stream()
                .filter(e -> scope.covers(e.getKey()) && e.getValue() > 0)
                .sorted(Map.Entry.comparingByKey())
                .forEach(e -> {
                    long schoolId = e.getKey();
                    long count = e.getValue();
                    String href = hrefForSchool.apply(schoolId);
                    if (datedKey) {
                        findings.add(new Finding(rule, schoolId, "s" + schoolId, count, href, ":" + today, "",
                                rule.severity(), false));
                    } else {
                        findings.add(new Finding(rule, schoolId, "y" + schoolYear + ":s" + schoolId, count, href,
                                ":c" + count, "", rule.severity(), true));
                    }
                });
        return findings;
    }

    long schoolYear() {
        return schoolYear;
    }
}
