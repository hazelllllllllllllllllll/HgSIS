package org.hydrogen.domain.home;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import javax.sql.DataSource;
import org.hydrogen.domain.roles.StudentScopeService.ScopeFilter;
import org.hydrogen.spi.attendance.CountDayInput;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Loads the plain data a state's Count Day audit needs, for the schools and students of one person's reach.
 *
 * <p>The mapping from Hydrogen's tables to the auditor's vocabulary is explicit here, because a wrong word would
 * not fail: it would make every student look counted or every student look unmarked.
 * <ul>
 *   <li>A school is {@code period} when it has an active bell schedule this year, otherwise {@code daily}.
 *   <li>Attendance code category {@code absent_excused} becomes {@code excused_absent}; the rest pass through.
 *   <li>Daily status {@code half_day_present} becomes {@code half_day}, {@code tardy} counts as {@code present},
 *       {@code absent_excused} / {@code absent_unexcused} become {@code absent} with the excused flag, and
 *       {@code not_in_session} becomes {@code unmarked}.
 *   <li>A section with no rotation code meets {@code MTWRF}; a rotation code ({@code A}/{@code B}) is its own pattern.
 *   <li>A mark's school is the school that owns the student's schedule (the section's offering school), not the
 *       building it was taken in, so a hosted class is counted at the student's home school.
 *   <li>Marks before Count Day only matter as "this student attended before" and marks after it only as the earliest
 *       return, so both are collapsed in SQL: the load never reads a year of marks row by row.
 * </ul>
 * Every query that touches students joins {@code dbo.students s} and applies the person's {@link ScopeFilter}.
 */
final class CountDayInputLoader {

    private final JdbcClient jdbc;

    CountDayInputLoader(DataSource ds) {
        this.jdbc = JdbcClient.create(ds);
    }

    /**
     * @param schoolIds schools to audit (never empty)
     * @param unrestricted true only for a district-wide person who sees every student; then no caseload list is sent
     */
    CountDayInput load(LocalDate countDay, LocalDate asOf, long schoolYear, LocalDate yearStart, List<Long> schoolIds,
            ScopeFilter filter, boolean unrestricted) {
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("sy", schoolYear);
        p.put("schools", schoolIds);
        p.put("countDay", countDay);
        p.put("asOf", asOf);
        p.put("yearStart", yearStart);
        p.put("priorDay", countDay.minusDays(1));
        String visible = HomeSql.named(filter, p);

        List<CountDayInput.School> schools = query("""
                SELECT sch.id,
                       CASE WHEN EXISTS (SELECT 1 FROM dbo.bell_schedules b
                                         WHERE b.school_id = sch.id AND b.school_year_id = :sy AND b.active = 1)
                            THEN N'period' ELSE N'daily' END AS mode
                FROM dbo.schools sch WHERE sch.id IN (:schools)""", p,
                (rs, n) -> new CountDayInput.School(rs.getLong("id"), rs.getString("mode")));

        List<CountDayInput.BellSchedule> bells = query("""
                SELECT b.id, b.school_id, b.is_default FROM dbo.bell_schedules b
                WHERE b.school_id IN (:schools) AND b.school_year_id = :sy AND b.active = 1""", p,
                (rs, n) -> new CountDayInput.BellSchedule(rs.getLong("id"), rs.getLong("school_id"), rs.getBoolean("is_default")));

        List<CountDayInput.Period> periods = query("""
                SELECT bp.id, bp.bell_schedule_id, bp.code, bp.starts_at, bp.is_attendance_period
                FROM dbo.bell_periods bp JOIN dbo.bell_schedules b ON b.id = bp.bell_schedule_id
                WHERE b.school_id IN (:schools) AND b.school_year_id = :sy AND b.active = 1""", p,
                (rs, n) -> new CountDayInput.Period(rs.getLong("id"), rs.getLong("bell_schedule_id"), rs.getString("code"),
                        rs.getTime("starts_at").toLocalTime(), rs.getBoolean("is_attendance_period")));

        List<CountDayInput.CalendarDay> calendar = calendar(p);

        List<CountDayInput.Enrollment> enrollments = query("""
                SELECT en.id, en.student_id, en.school_id, en.fte, en.start_date, en.end_date, s.first_name, s.last_name
                FROM dbo.enrollments en JOIN dbo.students s ON s.id = en.student_id
                WHERE en.school_id IN (:schools) AND en.start_date <= :countDay
                  AND (en.end_date IS NULL OR en.end_date >= :countDay)
                  AND (en.school_year_id IS NULL OR en.school_year_id = :sy) AND\s""" + visible, p,
                (rs, n) -> new CountDayInput.Enrollment(rs.getLong("id"), rs.getLong("student_id"), rs.getLong("school_id"),
                        rs.getBigDecimal("fte"), rs.getDate("start_date").toLocalDate(),
                        rs.getDate("end_date") == null ? null : rs.getDate("end_date").toLocalDate(),
                        rs.getString("first_name"), rs.getString("last_name")));

        List<CountDayInput.Section> sections = sections(p);

        List<CountDayInput.SectionEnrollment> seats = query("""
                SELECT ss.student_id, ss.section_id, ss.status, ss.start_date, ss.end_date
                FROM dbo.student_schedules ss
                JOIN dbo.sections sec ON sec.id = ss.section_id
                JOIN dbo.students s ON s.id = ss.student_id
                WHERE sec.school_id IN (:schools) AND sec.school_year_id = :sy AND\s""" + visible, p,
                (rs, n) -> new CountDayInput.SectionEnrollment(rs.getLong("student_id"), rs.getLong("section_id"),
                        rs.getString("status"), rs.getDate("start_date").toLocalDate(),
                        rs.getDate("end_date") == null ? null : rs.getDate("end_date").toLocalDate(), null));

        List<CountDayInput.AttendanceCode> codes = query(
                "SELECT code, category, counts_as_present FROM dbo.attendance_codes", Map.of(),
                (rs, n) -> new CountDayInput.AttendanceCode(rs.getString("code"), auditorCategory(rs.getString("category")),
                        rs.getBoolean("counts_as_present")));

        List<CountDayInput.AttendanceRecord> records = records(p, visible);
        List<CountDayInput.DailyAttendance> daily = dailies(p, visible);

        List<Long> studentIds = unrestricted ? null : query("""
                SELECT DISTINCT en.student_id AS id
                FROM dbo.enrollments en JOIN dbo.students s ON s.id = en.student_id
                WHERE en.school_id IN (:schools) AND\s""" + visible, p, (rs, n) -> rs.getLong("id"));

        return new CountDayInput(countDay, asOf, schools, bells, periods, calendar, enrollments, sections, seats, codes,
                records, daily, studentIds);
    }

    private List<CountDayInput.CalendarDay> calendar(Map<String, Object> p) {
        Map<String, CountDayInput.CalendarDay> days = new LinkedHashMap<>();
        query("""
                SELECT cd.school_id, cd.calendar_date, cd.day_type, COALESCE(cd.rotation COLLATE Latin1_General_100_CI_AS, rd.day_code) AS rotation,
                       rd.bell_schedule_id
                FROM dbo.calendar_days cd
                LEFT JOIN dbo.rotation_days rd ON rd.school_id = cd.school_id AND rd.calendar_date = cd.calendar_date
                WHERE cd.school_year_id = :sy AND cd.calendar_date >= :countDay
                  AND (cd.school_id IS NULL OR cd.school_id IN (:schools))""", p, (rs, n) -> {
            long school = rs.getLong("school_id");
            Long schoolId = rs.wasNull() ? null : school;
            long bell = rs.getLong("bell_schedule_id");
            Long bellId = rs.wasNull() ? null : bell;
            LocalDate date = rs.getDate("calendar_date").toLocalDate();
            days.put(schoolId + "|" + date, new CountDayInput.CalendarDay(schoolId, date, rs.getString("day_type"),
                    rs.getString("rotation"), bellId));
            return null;
        });
        // A rotation day with no calendar entry still says whether the school ran and which bell schedule it used.
        query("""
                SELECT rd.school_id, rd.calendar_date, rd.in_session, rd.day_code, rd.bell_schedule_id
                FROM dbo.rotation_days rd
                WHERE rd.school_year_id = :sy AND rd.calendar_date >= :countDay AND rd.school_id IN (:schools)""", p,
                (rs, n) -> {
                    long school = rs.getLong("school_id");
                    LocalDate date = rs.getDate("calendar_date").toLocalDate();
                    long bell = rs.getLong("bell_schedule_id");
                    Long bellId = rs.wasNull() ? null : bell;
                    days.putIfAbsent(school + "|" + date, new CountDayInput.CalendarDay(school, date,
                            rs.getBoolean("in_session") ? "instructional" : "no_school", rs.getString("day_code"), bellId));
                    return null;
                });
        return new ArrayList<>(days.values());
    }

    private List<CountDayInput.Section> sections(Map<String, Object> p) {
        return query("""
                SELECT s.id, s.school_id, s.bell_period_id, s.rotation_day_code, t.starts_on, t.ends_on
                FROM dbo.sections s LEFT JOIN dbo.terms t ON t.id = s.term_id
                WHERE s.school_id IN (:schools) AND s.school_year_id = :sy AND s.active = 1 AND s.takes_attendance = 1""",
                p, (rs, n) -> {
                    var terms = rs.getDate("starts_on") == null ? List.<CountDayInput.Term>of()
                            : List.of(new CountDayInput.Term(rs.getDate("starts_on").toLocalDate(),
                                    rs.getDate("ends_on").toLocalDate()));
                    long period = rs.getLong("bell_period_id");
                    boolean noPeriod = rs.wasNull();
                    String rotation = rs.getString("rotation_day_code");
                    var meetings = noPeriod ? List.<CountDayInput.Meeting>of()
                            : List.of(new CountDayInput.Meeting(period, rotation == null ? "MTWRF" : rotation));
                    return new CountDayInput.Section(rs.getLong("id"), rs.getLong("school_id"), null, terms, meetings);
                });
    }

    private List<CountDayInput.AttendanceRecord> records(Map<String, Object> p, String visible) {
        String from = """
                FROM dbo.attendance_records ar
                JOIN dbo.attendance_codes ac ON ac.id = ar.attendance_code_id
                JOIN dbo.sections sec ON sec.id = ar.section_id
                JOIN dbo.students s ON s.id = ar.student_id
                WHERE sec.school_id IN (:schools) AND sec.school_year_id = :sy AND\s""" + visible;
        String sql = String.join("\n",
                "SELECT ar.student_id, sec.school_id, :countDay AS d, ar.section_id, sec.bell_period_id, ac.code",
                from + " AND ar.attendance_date = :countDay",
                "UNION ALL",
                "SELECT ar.student_id, sec.school_id, :priorDay AS d, ar.section_id, sec.bell_period_id, MIN(ac.code)",
                from + " AND ar.attendance_date >= :yearStart AND ar.attendance_date < :countDay AND ac.counts_as_present = 1",
                "GROUP BY ar.student_id, sec.school_id, ar.section_id, sec.bell_period_id",
                "UNION ALL",
                "SELECT ar.student_id, sec.school_id, MIN(ar.attendance_date) AS d, ar.section_id, sec.bell_period_id, MIN(ac.code)",
                from + " AND ar.attendance_date > :countDay AND ar.attendance_date <= :asOf AND ac.counts_as_present = 1",
                "GROUP BY ar.student_id, sec.school_id, ar.section_id, sec.bell_period_id");
        return query(sql, p, (rs, n) -> {
            long period = rs.getLong("bell_period_id");
            Long periodId = rs.wasNull() ? null : period;
            return new CountDayInput.AttendanceRecord(rs.getLong("student_id"), rs.getLong("school_id"),
                    rs.getDate("d").toLocalDate(), rs.getLong("section_id"), periodId, rs.getString("code"));
        });
    }

    private List<CountDayInput.DailyAttendance> dailies(Map<String, Object> p, String visible) {
        String from = """
                FROM dbo.daily_attendances da
                JOIN dbo.students s ON s.id = da.student_id
                WHERE da.home_school_id IN (:schools) AND da.attendance_date >= :yearStart AND\s""" + visible;
        String sql = String.join("\n",
                "SELECT da.student_id, da.home_school_id AS school_id, da.attendance_date AS d, da.daily_status AS status",
                from + " AND da.attendance_date = :countDay",
                "UNION ALL",
                "SELECT da.student_id, da.home_school_id, MAX(:priorDay), MAX(da.daily_status)",
                from + " AND da.attendance_date < :countDay AND da.daily_status IN (N'present', N'half_day_present', N'tardy')",
                "GROUP BY da.student_id, da.home_school_id",
                "UNION ALL",
                "SELECT da.student_id, da.home_school_id, MIN(da.attendance_date), MAX(da.daily_status)",
                from + " AND da.attendance_date > :countDay AND da.attendance_date <= :asOf",
                "  AND da.daily_status IN (N'present', N'half_day_present', N'tardy')",
                "GROUP BY da.student_id, da.home_school_id");
        return query(sql, p, (rs, n) -> {
            String status = rs.getString("status");
            boolean excused = "absent_excused".equals(status);
            return new CountDayInput.DailyAttendance(rs.getLong("student_id"), rs.getLong("school_id"),
                    rs.getDate("d").toLocalDate(), auditorDailyStatus(status), excused);
        });
    }

    static String auditorCategory(String category) {
        return "absent_excused".equals(category) ? "excused_absent" : category;
    }

    static String auditorDailyStatus(String status) {
        return switch (status) {
            case "present", "tardy" -> "present";
            case "half_day_present" -> "half_day";
            case "absent_excused", "absent_unexcused" -> "absent";
            default -> "unmarked"; // not_in_session, and anything a later migration adds
        };
    }

    private <T> List<T> query(String sql, Map<String, Object> params, org.springframework.jdbc.core.RowMapper<T> mapper) {
        return HomeSql.bind(jdbc, sql, params).query(mapper).list();
    }
}
