package org.hydrogen.domain.home;

import java.time.LocalDate;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import javax.sql.DataSource;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * The eight To-Do rules that read the district's own tables. (The ninth, the state's Count Day audit, is
 * {@link CountDayTodoRule}.) Each rule is one grouped query, so a page costs eight round trips whatever the
 * district's size, and each is bounded by the person's reach: office rules by the schools of their office
 * assignments and {@code StudentScopeService}'s student filter, teacher rules by the sections they teach today.
 *
 * <p>Plain wording only: nothing here names a vendor, and "Attendance Desk" is the place the front desk works.
 */
final class BuiltInTodoRules {

    /** A section with no bell period (a daily, homeroom-style class) is due after this local time. */
    static final LocalTime DAILY_ATTENDANCE_DUE = LocalTime.of(9, 0);
    static final int STREAK_DAYS = 14;
    static final int STREAK_ABSENCES = 3;

    /** {@code href} is null until the page the item should open exists (Home then shows no Open button). */
    record Rule(String id, String title, String description, TodoSeverity severity, String href) {}

    /**
     * @param schoolId the school the count covers; null for district totals and for the person's own classes
     * @param scope    {@code s<id>}, {@code district} or {@code own}: the middle of the item key
     */
    record Finding(Rule rule, Long schoolId, String scope, long count, String href, String keySuffix, String detail,
            TodoSeverity severity) {

        Finding(Rule rule, Long schoolId, String scope, long count, String href, String keySuffix) {
            this(rule, schoolId, scope, count, href, keySuffix, "", rule.severity());
        }
    }

    static final Rule UNSUBMITTED_ATTENDANCE = new Rule("unsubmitted_attendance", "Attendance not yet submitted",
            "Classes that have started and have no attendance submitted today.", TodoSeverity.CRITICAL, null);
    static final Rule PENDING_ABSENCE_EXCUSES = new Rule("pending_absence_excuses", "Absence excuses waiting for review",
            "Notes from families or staff that the Attendance Desk has not approved or denied.", TodoSeverity.WARNING,
            null);
    static final Rule UNEXCUSED_ABSENCE_STREAK = new Rule("unexcused_absence_streak", "Repeated unexcused absences",
            "Students with " + STREAK_ABSENCES + " or more unexcused school days in the last " + STREAK_DAYS + " days.",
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

    static final List<Rule> ALL = List.of(UNSUBMITTED_ATTENDANCE, PENDING_ABSENCE_EXCUSES, UNEXCUSED_ABSENCE_STREAK,
            MISSING_STATE_STUDENT_ID, MISSING_GUARDIAN_CONTACT, FTE_IMBALANCE, UNSCHEDULED_STUDENTS,
            UNASSIGNED_SECTION_TEACHER);

    private final JdbcClient jdbc;
    private final HomeReach reach;
    private final long schoolYear;
    private final LocalDate today;
    private final LocalTime now;
    private final Map<String, Object> base;

    BuiltInTodoRules(DataSource ds, HomeReach reach, long schoolYear, LocalDate today, LocalTime now) {
        this.jdbc = JdbcClient.create(ds);
        this.reach = reach;
        this.schoolYear = schoolYear;
        this.today = today;
        this.now = now;
        this.base = HomeSql.params(reach, schoolYear, today);
        base.put("officeAll", reach.officeDistrictWide() ? 1 : 0);
        base.put("teacherAll", reach.teacherDistrictWide() ? 1 : 0);
        // Sent as text and cast in SQL: the driver would send a time value as a datetime, which SQL Server cannot compare to TIME.
        base.put("nowTime", now.withNano(0).toString());
        base.put("dailyDue", DAILY_ATTENDANCE_DUE.toString());
    }

    List<Finding> evaluate() {
        List<Finding> findings = new ArrayList<>();
        if (reach.hasTeaching()) {
            teacherUnsubmitted().ifPresent(findings::add);
        }
        if (reach.hasOffice()) {
            findings.addAll(group(UNSUBMITTED_ATTENDANCE, officeUnsubmitted(), true));
            findings.addAll(group(PENDING_ABSENCE_EXCUSES, pendingExcuses(), false));
            findings.addAll(group(UNEXCUSED_ABSENCE_STREAK, unexcusedStreaks(), false));
            findings.addAll(group(MISSING_STATE_STUDENT_ID, missingStateIds(), false));
            findings.addAll(group(MISSING_GUARDIAN_CONTACT, studentCounts("""
                    NOT EXISTS (SELECT 1 FROM dbo.student_guardians sg WHERE sg.student_id = s.id AND sg.ended_at IS NULL)"""),
                    false));
            findings.addAll(group(FTE_IMBALANCE, studentCounts(FTE_PREDICATE), false));
            findings.addAll(group(UNSCHEDULED_STUDENTS, studentCounts("""
                    NOT EXISTS (SELECT 1 FROM dbo.student_schedules ss
                                WHERE ss.student_id = s.id AND ss.status = N'active' AND ss.start_date <= :today
                                  AND (ss.end_date IS NULL OR ss.end_date >= :today))"""), false));
            findings.addAll(group(UNASSIGNED_SECTION_TEACHER, unassignedSections(), false));
        }
        return findings;
    }

    // ---- the counts (also used by Staff Today) --------------------------------------------------------------

    Map<Long, Long> pendingExcuses() {
        Map<String, Object> p = new LinkedHashMap<>(base);
        String filter = HomeSql.named(reach.studentFilter(), p);
        return counts("""
                SELECT ae.school_id AS grp, COUNT(*) AS n
                FROM dbo.absence_excuses ae JOIN dbo.students s ON s.id = ae.student_id
                WHERE ae.status = N'pending' AND (:officeAll = 1 OR ae.school_id IN (:officeSchools)) AND\s""" + filter
                + " GROUP BY ae.school_id", p);
    }

    Map<Long, Long> missingStateIds() {
        return studentCounts("s.state_student_id IS NULL");
    }

    /** Students at the schools of the person's reach with an open enrollment, by school. */
    Map<Long, Long> enrolledStudents() {
        return studentCounts("1 = 1");
    }

    Map<Long, Long> unexcusedToday() {
        Map<String, Object> p = new LinkedHashMap<>(base);
        String filter = HomeSql.named(reach.studentFilter(), p);
        return counts("""
                SELECT da.home_school_id AS grp, COUNT(DISTINCT da.student_id) AS n
                FROM dbo.daily_attendances da JOIN dbo.students s ON s.id = da.student_id
                WHERE da.attendance_date = :today AND da.daily_status = N'absent_unexcused'
                  AND (:officeAll = 1 OR da.home_school_id IN (:officeSchools)) AND\s""" + filter
                + " GROUP BY da.home_school_id", p);
    }

    private Map<Long, Long> unexcusedStreaks() {
        Map<String, Object> p = new LinkedHashMap<>(base);
        p.put("since", today.minusDays(STREAK_DAYS));
        p.put("streak", STREAK_ABSENCES);
        String filter = HomeSql.named(reach.studentFilter(), p);
        return counts(String.join("\n",
                "SELECT x.grp AS grp, COUNT(*) AS n FROM (",
                "  SELECT da.home_school_id AS grp, da.student_id",
                "  FROM dbo.daily_attendances da JOIN dbo.students s ON s.id = da.student_id",
                "  WHERE da.attendance_date >= :since AND da.attendance_date <= :today",
                "    AND da.daily_status = N'absent_unexcused'",
                "    AND (:officeAll = 1 OR da.home_school_id IN (:officeSchools))",
                "    AND EXISTS (SELECT 1 FROM dbo.enrollments oe WHERE oe.student_id = da.student_id",
                "                AND oe.school_id = da.home_school_id AND oe.end_date IS NULL)",
                "    AND " + filter,
                "  GROUP BY da.home_school_id, da.student_id",
                "  HAVING COUNT(*) >= :streak) x",
                "GROUP BY x.grp"), p);
    }

    private Map<Long, Long> unassignedSections() {
        Map<String, Object> p = new LinkedHashMap<>(base);
        return counts("""
                SELECT s.school_id AS grp, COUNT(*) AS n
                FROM dbo.sections s LEFT JOIN dbo.terms t ON t.id = s.term_id
                WHERE s.active = 1 AND s.school_year_id = :sy
                  AND (s.term_id IS NULL OR (t.starts_on <= :today AND t.ends_on >= :today))
                  AND (:officeAll = 1 OR s.school_id IN (:officeSchools))
                  AND NOT\s""" + HomeSql.HAS_TEACHER + " GROUP BY s.school_id", p);
    }

    private Map<Long, Long> officeUnsubmitted() {
        Map<String, Object> p = new LinkedHashMap<>(base);
        return counts(String.join("\n",
                HomeSql.DAY_INFO_CTE,
                "SELECT x.grp AS grp, COUNT(*) AS n FROM (",
                "  SELECT DISTINCT s.id AS sid,",
                "         CASE WHEN :officeAll = 1 OR s.school_id IN (:officeSchools) THEN s.school_id",
                "              ELSE s.host_school_id END AS grp",
                HomeSql.MEETS_TODAY_FROM,
                "    AND s.takes_attendance = 1",
                "    AND " + HomeSql.officeSectionPredicate(reach),
                "    AND " + NOT_SUBMITTED,
                "    AND " + DUE,
                ") x GROUP BY x.grp"), p);
    }

    private java.util.Optional<Finding> teacherUnsubmitted() {
        Map<String, Object> p = new LinkedHashMap<>(base);
        String sql = String.join("\n",
                HomeSql.DAY_INFO_CTE,
                "SELECT s.id AS sid, MIN(COALESCE(bp.starts_at, CAST('23:59:59' AS TIME(0)))) AS first_start",
                HomeSql.MEETS_TODAY_FROM,
                "  AND s.takes_attendance = 1",
                "  AND " + HomeSql.teacherPredicate(reach),
                "  AND " + NOT_SUBMITTED,
                "  AND " + DUE,
                "GROUP BY s.id ORDER BY first_start, s.id");
        List<Long> sections = HomeSql.bind(jdbc, sql, p).query((rs, n) -> rs.getLong("sid")).list();
        if (sections.isEmpty()) {
            return java.util.Optional.empty();
        }
        String href = "/attendance/sections/" + sections.getFirst();
        return java.util.Optional.of(new Finding(UNSUBMITTED_ATTENDANCE, null, "own", sections.size(), href,
                ":" + today));
    }

    private static final String NOT_SUBMITTED = """
            NOT EXISTS (SELECT 1 FROM dbo.attendance_submissions sub
                        WHERE sub.section_id = s.id AND sub.attendance_date = :today)""";

    private static final String DUE = """
            ((s.bell_period_id IS NULL AND CAST(:nowTime AS TIME(0)) >= CAST(:dailyDue AS TIME(0)))
              OR (bp.starts_at IS NOT NULL AND bp.starts_at <= CAST(:nowTime AS TIME(0))))""";

    private static final String FTE_PREDICATE = """
            (NOT EXISTS (SELECT 1 FROM dbo.enrollments p WHERE p.student_id = s.id AND p.end_date IS NULL
                           AND p.is_primary = 1 AND (p.school_year_id IS NULL OR p.school_year_id = :sy))
             OR ((SELECT COALESCE(SUM(o.fte), 0) FROM dbo.enrollments o WHERE o.student_id = s.id AND o.end_date IS NULL
                    AND (o.school_year_id IS NULL OR o.school_year_id = :sy)) < 1.00
                 AND NOT EXISTS (SELECT 1 FROM dbo.enrollments sh WHERE sh.student_id = s.id AND sh.end_date IS NULL
                                   AND sh.enrollment_role IN (N'operating_shared_time', N'nonpublic_shared_time')
                                   AND (sh.school_year_id IS NULL OR sh.school_year_id = :sy))))""";

    /** Open enrollments at the person's schools, joined to the students they may see, filtered by one predicate on {@code s}. */
    private Map<Long, Long> studentCounts(String predicate) {
        Map<String, Object> p = new LinkedHashMap<>(base);
        String filter = HomeSql.named(reach.studentFilter(), p);
        return counts("""
                SELECT en.school_id AS grp, COUNT(DISTINCT s.id) AS n
                FROM dbo.enrollments en JOIN dbo.students s ON s.id = en.student_id
                WHERE en.end_date IS NULL AND en.start_date <= :today
                  AND (en.school_year_id IS NULL OR en.school_year_id = :sy)
                  AND (:officeAll = 1 OR en.school_id IN (:officeSchools))
                  AND\s""" + filter + " AND " + predicate + " GROUP BY en.school_id", p);
    }

    private Map<Long, Long> counts(String sql, Map<String, Object> params) {
        Map<Long, Long> counts = new LinkedHashMap<>();
        HomeSql.bind(jdbc, sql, params).query((rs, n) -> {
            counts.put(rs.getLong("grp"), rs.getLong("n"));
            return null;
        }).list();
        return counts;
    }

    /**
     * Turns per-school counts into findings: one total for a district-wide office role, otherwise one per school
     * (only the schools of the person's reach, never a school the query happened to touch).
     */
    List<Finding> group(Rule rule, Map<Long, Long> bySchool, boolean datedKey) {
        String suffix = datedKey ? ":" + today : "";
        if (reach.officeDistrictWide()) {
            long total = bySchool.values().stream().mapToLong(Long::longValue).sum();
            return total > 0 ? List.of(new Finding(rule, null, "district", total, rule.href(), suffix)) : List.of();
        }
        List<Finding> findings = new ArrayList<>();
        bySchool.entrySet().stream()
                .filter(e -> reach.officeSchoolIds().contains(e.getKey()) && e.getValue() > 0)
                .sorted(Map.Entry.comparingByKey())
                .forEach(e -> findings.add(new Finding(rule, e.getKey(), "s" + e.getKey(), e.getValue(), rule.href(), suffix)));
        return findings;
    }

    long schoolYear() {
        return schoolYear;
    }
}
