package org.hydrogen.domain.attendance;

import java.math.BigDecimal;
import java.sql.Date;
import java.sql.Time;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import javax.sql.DataSource;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Read-only query projections for the Teacher Take-Attendance sheet, Clerk Desk, Excuse Queue, and
 * Student Attendance Tab. All multi-row reads are batched (zero N+1).
 */
public class AttendanceQueryService {

    // ---- Teacher section sheet ----------------------------------------------------------------------

    public record SectionHeader(
            long sectionId,
            long schoolId,
            String schoolName,
            Long hostSchoolId,
            String hostSchoolName,
            String courseCode,
            String courseTitle,
            String sectionNumber,
            String room,
            String periodCode,
            LocalTime startsAt,
            LocalTime endsAt,
            int instructionalMinutes,
            boolean submitted,
            String submittedByName,
            Instant submittedAt) {}

    public record EarlierPeriodMark(String periodCode, String code, String category) {}

    public record RosterStudentRow(
            long studentId,
            String sisId,
            String displayName,
            String legalName,
            String gradeLevel,
            String seatNumber,
            String currentCode,
            String currentCodeLabel,
            Integer minutesPresent,
            String comment,
            String source,
            boolean clerkLocked,
            String lockedByName,
            List<EarlierPeriodMark> earlierMarks) {}

    public record SectionAttendanceSheet(
            SectionHeader section,
            LocalDate attendanceDate,
            List<RosterStudentRow> roster,
            List<AttendanceCode> teacherCodes) {}

    // ---- Clerk desk ---------------------------------------------------------------------------------

    public record UnsubmittedSectionRow(
            long sectionId,
            long schoolId,
            String schoolName,
            String courseCode,
            String courseTitle,
            String sectionNumber,
            String periodCode,
            String teacherName,
            int rosterCount) {}

    public record ClerkDailyRow(
            long studentId,
            String sisId,
            String displayName,
            String gradeLevel,
            long homeSchoolId,
            String homeSchoolName,
            String dailyStatus,
            int minutesPresent,
            int minutesScheduled,
            BigDecimal attendanceRatio,
            boolean clerkOverride,
            String overrideCode,
            boolean crossCampus) {}

    public record AbsenceExcuseView(
            long id,
            long studentId,
            String sisId,
            String studentName,
            long schoolId,
            String schoolName,
            Long householdId,
            String batchToken,
            int batchSize,
            LocalDate startDate,
            LocalDate endDate,
            String reasonCategory,
            String reasonCategoryLabel,
            String reasonNote,
            String submittedByName,
            String status,
            String reviewedByName,
            String appliedCode,
            String reviewNote) {}

    public record ClerkStudentOption(long studentId, String sisId, String displayName, String gradeLevel, long schoolId) {}

    // ---- Student tab --------------------------------------------------------------------------------

    public record StudentPeriodMarkRow(
            LocalDate attendanceDate,
            long sectionId,
            String courseCode,
            String courseTitle,
            String sectionNumber,
            String periodCode,
            String buildingName,
            boolean crossCampus,
            String code,
            String codeLabel,
            String category,
            Integer minutesPresent,
            Integer minutesPossible,
            String source,
            boolean clerkLocked,
            String comment) {}

    public record StudentDailyRollupRow(
            LocalDate attendanceDate,
            String homeSchoolName,
            String dailyStatus,
            int minutesPresent,
            int minutesScheduled,
            BigDecimal attendanceRatio,
            boolean clerkOverride,
            String overrideCode) {}

    public record SchoolSummary(long id, String name) {}

    // ---- queries ------------------------------------------------------------------------------------

    public Optional<SectionAttendanceSheet> loadSectionSheet(
            DataSource ds, long sectionId, LocalDate attendanceDate) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(attendanceDate, "attendanceDate");
        JdbcClient jdbc = JdbcClient.create(ds);
        Date sqlDate = Date.valueOf(attendanceDate);

        Optional<SectionHeader> headerOpt = jdbc.sql("""
                        SELECT s.id AS section_id,
                               s.school_id,
                               sc.name AS school_name,
                               s.host_school_id,
                               hsc.name AS host_school_name,
                               c.course_code,
                               c.title AS course_title,
                               s.section_number,
                               s.room,
                               bp.code AS period_code,
                               bp.starts_at,
                               bp.ends_at,
                               ISNULL(bp.instructional_minutes, ?) AS instructional_minutes,
                               sub.id AS submission_id,
                               subu.display_name AS submitted_by_name,
                               sub.submitted_at
                        FROM dbo.sections s
                        JOIN dbo.schools sc ON sc.id = s.school_id
                        LEFT JOIN dbo.schools hsc ON hsc.id = s.host_school_id
                        JOIN dbo.courses c ON c.id = s.course_id
                        LEFT JOIN dbo.bell_periods bp ON bp.id = s.bell_period_id
                        LEFT JOIN dbo.attendance_submissions sub
                          ON sub.section_id = s.id AND sub.attendance_date = ?
                        LEFT JOIN dbo.users subu ON subu.id = sub.submitted_by_user_id
                        WHERE s.id = ? AND s.active = 1
                        """)
                .params(DailyAttendanceRollupService.DEFAULT_PERIOD_MINUTES, sqlDate, sectionId)
                .query((rs, n) -> {
                    long hostRaw = rs.getLong("host_school_id");
                    Long hostId = rs.wasNull() ? null : hostRaw;
                    Time starts = rs.getTime("starts_at");
                    Time ends = rs.getTime("ends_at");
                    rs.getLong("submission_id");
                    boolean submitted = !rs.wasNull();
                    Timestamp subAt = rs.getTimestamp("submitted_at");
                    return new SectionHeader(
                            rs.getLong("section_id"),
                            rs.getLong("school_id"),
                            rs.getString("school_name"),
                            hostId,
                            rs.getString("host_school_name"),
                            rs.getString("course_code"),
                            rs.getString("course_title"),
                            rs.getString("section_number"),
                            rs.getString("room"),
                            rs.getString("period_code"),
                            starts == null ? null : starts.toLocalTime(),
                            ends == null ? null : ends.toLocalTime(),
                            rs.getInt("instructional_minutes"),
                            submitted,
                            rs.getString("submitted_by_name"),
                            subAt == null ? null : subAt.toInstant());
                })
                .optional();

        if (headerOpt.isEmpty()) {
            return Optional.empty();
        }

        // Single batched query for roster + current marks for this section/date.
        record RawRoster(
                long studentId,
                String sisId,
                String displayName,
                String legalName,
                String gradeLevel,
                String seatNumber,
                String currentCode,
                String currentCodeLabel,
                Integer minutesPresent,
                String comment,
                String source,
                boolean clerkLocked,
                String lockedByName) {}

        List<RawRoster> rawRows = jdbc.sql("""
                        SELECT ss.student_id,
                               st.sis_id,
                               COALESCE(NULLIF(LTRIM(RTRIM(st.preferred_first_name)), N''), st.first_name)
                                   + N' ' + st.last_name AS display_name,
                               st.last_name + N', ' + st.first_name AS legal_name,
                               st.grade_level,
                               ss.seat_number,
                               ac.code AS current_code,
                               ac.label AS current_code_label,
                               ar.minutes_present,
                               ar.comment,
                               ar.source,
                               ISNULL(ar.clerk_locked, 0) AS clerk_locked,
                               lu.display_name AS locked_by_name
                        FROM dbo.student_schedules ss
                        JOIN dbo.students st ON st.id = ss.student_id
                        LEFT JOIN dbo.attendance_records ar
                          ON ar.student_id = ss.student_id
                         AND ar.section_id = ss.section_id
                         AND ar.attendance_date = ?
                        LEFT JOIN dbo.attendance_codes ac ON ac.id = ar.attendance_code_id
                        LEFT JOIN dbo.users lu ON lu.id = ar.locked_by_user_id
                        WHERE ss.section_id = ?
                          AND ss.status = N'active'
                          AND ss.start_date <= ?
                          AND (ss.end_date IS NULL OR ss.end_date >= ?)
                        ORDER BY st.last_name, st.first_name, st.id
                        """)
                .params(sqlDate, sectionId, sqlDate, sqlDate)
                .query((rs, n) -> {
                    int mp = rs.getInt("minutes_present");
                    Integer minutesPresent = rs.wasNull() ? null : mp;
                    return new RawRoster(
                            rs.getLong("student_id"),
                            rs.getString("sis_id"),
                            rs.getString("display_name"),
                            rs.getString("legal_name"),
                            rs.getString("grade_level"),
                            rs.getString("seat_number"),
                            rs.getString("current_code"),
                            rs.getString("current_code_label"),
                            minutesPresent,
                            rs.getString("comment"),
                            rs.getString("source"),
                            rs.getBoolean("clerk_locked"),
                            rs.getString("locked_by_name"));
                })
                .list();

        // Single batched query for earlier/other period marks on the same date (zero N+1).
        Map<Long, List<EarlierPeriodMark>> otherMarksByStudent = new LinkedHashMap<>();
        if (!rawRows.isEmpty()) {
            List<Long> studentIds = rawRows.stream().map(RawRoster::studentId).toList();
            String idsJson = AttendanceDb.JSON.writeValueAsString(studentIds);
            jdbc.sql("""
                            SELECT ar.student_id,
                                   COALESCE(bp.code, s.section_number) AS period_code,
                                   ac.code,
                                   ac.category
                            FROM dbo.attendance_records ar
                            JOIN (SELECT CAST([value] AS BIGINT) AS student_id FROM OPENJSON(?)) ids
                              ON ids.student_id = ar.student_id
                            JOIN dbo.sections s ON s.id = ar.section_id
                            LEFT JOIN dbo.bell_periods bp ON bp.id = s.bell_period_id
                            JOIN dbo.attendance_codes ac ON ac.id = ar.attendance_code_id
                            WHERE ar.attendance_date = ?
                              AND ar.section_id <> ?
                            ORDER BY COALESCE(bp.sort_order, 999), ar.section_id
                            """)
                    .params(idsJson, sqlDate, sectionId)
                    .query((rs, n) -> {
                        otherMarksByStudent
                                .computeIfAbsent(rs.getLong("student_id"), k -> new ArrayList<>())
                                .add(new EarlierPeriodMark(
                                        rs.getString("period_code"),
                                        rs.getString("code"),
                                        rs.getString("category")));
                        return null;
                    })
                    .list();
        }

        List<RosterStudentRow> roster = new ArrayList<>(rawRows.size());
        for (RawRoster r : rawRows) {
            roster.add(new RosterStudentRow(
                    r.studentId(),
                    r.sisId(),
                    r.displayName(),
                    r.legalName(),
                    r.gradeLevel(),
                    r.seatNumber(),
                    r.currentCode(),
                    r.currentCodeLabel(),
                    r.minutesPresent(),
                    r.comment(),
                    r.source(),
                    r.clerkLocked(),
                    r.lockedByName(),
                    List.copyOf(otherMarksByStudent.getOrDefault(r.studentId(), List.of()))));
        }

        List<AttendanceCode> teacherCodes = new AttendanceCodeRepository().listTeacherSelectable(ds);
        return Optional.of(new SectionAttendanceSheet(headerOpt.get(), attendanceDate, List.copyOf(roster), teacherCodes));
    }

    public List<SchoolSummary> accessibleSchools(DataSource ds, AttendanceAccessService.SchoolAccess access) {
        Objects.requireNonNull(ds, "ds");
        if (!access.hasAny()) {
            return List.of();
        }
        JdbcClient jdbc = JdbcClient.create(ds);
        if (access.districtWide()) {
            return jdbc.sql("SELECT id, name FROM dbo.schools WHERE active = 1 ORDER BY name")
                    .query((rs, n) -> new SchoolSummary(rs.getLong("id"), rs.getString("name")))
                    .list();
        }
        String idsJson = AttendanceDb.JSON.writeValueAsString(access.schoolIds());
        return jdbc.sql("""
                        SELECT s.id, s.name
                        FROM dbo.schools s
                        JOIN (SELECT CAST([value] AS BIGINT) AS id FROM OPENJSON(?)) ids ON ids.id = s.id
                        WHERE s.active = 1
                        ORDER BY s.name
                        """)
                .param(idsJson)
                .query((rs, n) -> new SchoolSummary(rs.getLong("id"), rs.getString("name")))
                .list();
    }

    public List<UnsubmittedSectionRow> unsubmittedSections(
            DataSource ds, AttendanceAccessService.SchoolAccess access, Long schoolFilterId, LocalDate attendanceDate) {
        Objects.requireNonNull(ds, "ds");
        if (!access.hasAny()) {
            return List.of();
        }
        List<Long> targetSchools = resolveSchoolIds(ds, access, schoolFilterId);
        if (targetSchools.isEmpty()) {
            return List.of();
        }
        Date sqlDate = Date.valueOf(attendanceDate);
        String schoolJson = AttendanceDb.JSON.writeValueAsString(targetSchools);
        return JdbcClient.create(ds)
                .sql("""
                        SELECT s.id AS section_id,
                               COALESCE(s.host_school_id, s.school_id) AS effective_school_id,
                               sc.name AS school_name,
                               c.course_code,
                               c.title AS course_title,
                               s.section_number,
                               bp.code AS period_code,
                               (SELECT TOP (1) u.display_name
                                FROM dbo.section_teachers st
                                JOIN dbo.users u ON u.id = st.user_id
                                WHERE st.section_id = s.id
                                  AND st.active = 1
                                  AND (st.starts_on IS NULL OR st.starts_on <= ?)
                                  AND (st.ends_on IS NULL OR st.ends_on >= ?)
                                ORDER BY CASE WHEN st.teacher_role = N'primary' THEN 0 ELSE 1 END, st.id) AS teacher_name,
                               (SELECT COUNT(*)
                                FROM dbo.student_schedules ss
                                WHERE ss.section_id = s.id
                                  AND ss.status = N'active'
                                  AND ss.start_date <= ?
                                  AND (ss.end_date IS NULL OR ss.end_date >= ?)) AS roster_count
                        FROM dbo.sections s
                        JOIN dbo.courses c ON c.id = s.course_id
                        JOIN dbo.schools sc ON sc.id = COALESCE(s.host_school_id, s.school_id)
                        LEFT JOIN dbo.bell_periods bp ON bp.id = s.bell_period_id
                        WHERE s.active = 1
                          AND s.takes_attendance = 1
                          AND (s.school_id IN (SELECT CAST([value] AS BIGINT) FROM OPENJSON(?))
                               OR s.host_school_id IN (SELECT CAST([value] AS BIGINT) FROM OPENJSON(?)))
                          AND NOT EXISTS (
                              SELECT 1 FROM dbo.attendance_submissions sub
                              WHERE sub.section_id = s.id AND sub.attendance_date = ?
                          )
                        ORDER BY sc.name, COALESCE(bp.sort_order, 999), c.course_code, s.section_number
                        """)
                .params(sqlDate, sqlDate, sqlDate, sqlDate, schoolJson, schoolJson, sqlDate)
                .query((rs, n) -> new UnsubmittedSectionRow(
                        rs.getLong("section_id"),
                        rs.getLong("effective_school_id"),
                        rs.getString("school_name"),
                        rs.getString("course_code"),
                        rs.getString("course_title"),
                        rs.getString("section_number"),
                        rs.getString("period_code"),
                        rs.getString("teacher_name"),
                        rs.getInt("roster_count")))
                .list();
    }

    public List<ClerkDailyRow> dailyRollupsForDesk(
            DataSource ds, AttendanceAccessService.SchoolAccess access, Long schoolFilterId, LocalDate attendanceDate) {
        Objects.requireNonNull(ds, "ds");
        if (!access.hasAny()) {
            return List.of();
        }
        List<Long> targetSchools = resolveSchoolIds(ds, access, schoolFilterId);
        if (targetSchools.isEmpty()) {
            return List.of();
        }
        Date sqlDate = Date.valueOf(attendanceDate);
        String schoolJson = AttendanceDb.JSON.writeValueAsString(targetSchools);
        return JdbcClient.create(ds)
                .sql("""
                        SELECT da.student_id,
                               st.sis_id,
                               COALESCE(NULLIF(LTRIM(RTRIM(st.preferred_first_name)), N''), st.first_name)
                                   + N' ' + st.last_name AS display_name,
                               st.grade_level,
                               da.home_school_id,
                               sc.name AS home_school_name,
                               da.daily_status,
                               da.minutes_present,
                               da.minutes_scheduled,
                               da.attendance_ratio,
                               da.clerk_override,
                               oc.code AS override_code,
                               CASE WHEN EXISTS (
                                   SELECT 1
                                   FROM dbo.student_schedules ss
                                   JOIN dbo.sections s ON s.id = ss.section_id
                                   WHERE ss.student_id = da.student_id
                                     AND ss.status = N'active'
                                     AND ss.start_date <= ?
                                     AND (ss.end_date IS NULL OR ss.end_date >= ?)
                                     AND s.host_school_id IS NOT NULL
                                     AND s.host_school_id <> da.home_school_id
                               ) THEN 1 ELSE 0 END AS cross_campus
                        FROM dbo.daily_attendances da
                        JOIN dbo.students st ON st.id = da.student_id
                        JOIN dbo.schools sc ON sc.id = da.home_school_id
                        LEFT JOIN dbo.attendance_codes oc ON oc.id = da.override_code_id
                        WHERE da.attendance_date = ?
                          AND da.home_school_id IN (SELECT CAST([value] AS BIGINT) FROM OPENJSON(?))
                        ORDER BY st.last_name, st.first_name, st.id
                        """)
                .params(sqlDate, sqlDate, sqlDate, schoolJson)
                .query((rs, n) -> new ClerkDailyRow(
                        rs.getLong("student_id"),
                        rs.getString("sis_id"),
                        rs.getString("display_name"),
                        rs.getString("grade_level"),
                        rs.getLong("home_school_id"),
                        rs.getString("home_school_name"),
                        rs.getString("daily_status"),
                        rs.getInt("minutes_present"),
                        rs.getInt("minutes_scheduled"),
                        rs.getBigDecimal("attendance_ratio"),
                        rs.getBoolean("clerk_override"),
                        rs.getString("override_code"),
                        rs.getInt("cross_campus") == 1))
                .list();
    }

    public List<AbsenceExcuseView> listExcuses(
            DataSource ds, AttendanceAccessService.SchoolAccess access, Long schoolFilterId, String statusFilter) {
        Objects.requireNonNull(ds, "ds");
        if (!access.hasAny()) {
            return List.of();
        }
        List<Long> targetSchools = resolveSchoolIds(ds, access, schoolFilterId);
        if (targetSchools.isEmpty()) {
            return List.of();
        }
        String schoolJson = AttendanceDb.JSON.writeValueAsString(targetSchools);
        String cleanedStatus = AttendanceDb.clean(statusFilter);
        String statusClause = cleanedStatus != null ? " AND ae.status = ? " : "";
        List<Object> params = new ArrayList<>();
        params.add(schoolJson);
        if (cleanedStatus != null) {
            params.add(cleanedStatus);
        }
        return JdbcClient.create(ds)
                .sql("""
                        SELECT ae.id,
                               ae.student_id,
                               st.sis_id,
                               COALESCE(NULLIF(LTRIM(RTRIM(st.preferred_first_name)), N''), st.first_name)
                                   + N' ' + st.last_name AS student_name,
                               ae.school_id,
                               sc.name AS school_name,
                               ae.household_id,
                               ae.batch_token,
                               CASE WHEN ae.batch_token IS NULL THEN 1
                                    ELSE (SELECT COUNT(*) FROM dbo.absence_excuses b WHERE b.batch_token = ae.batch_token)
                               END AS batch_size,
                               ae.start_date,
                               ae.end_date,
                               ae.reason_category,
                               ae.reason_note,
                               ae.submitted_by_name,
                               ae.status,
                               ru.display_name AS reviewed_by_name,
                               ac.code AS applied_code,
                               ae.review_note
                        FROM dbo.absence_excuses ae
                        JOIN dbo.students st ON st.id = ae.student_id
                        JOIN dbo.schools sc ON sc.id = ae.school_id
                        LEFT JOIN dbo.users ru ON ru.id = ae.reviewed_by_user_id
                        LEFT JOIN dbo.attendance_codes ac ON ac.id = ae.applied_attendance_code_id
                        WHERE ae.school_id IN (SELECT CAST([value] AS BIGINT) FROM OPENJSON(?))
                        """ + statusClause + """
                        ORDER BY CASE WHEN ae.status = N'pending' THEN 0 ELSE 1 END,
                                 ae.created_at DESC, ae.id DESC
                        """)
                .params(params)
                .query((rs, n) -> {
                    long hhRaw = rs.getLong("household_id");
                    Long hhId = rs.wasNull() ? null : hhRaw;
                    String cat = rs.getString("reason_category");
                    return new AbsenceExcuseView(
                            rs.getLong("id"),
                            rs.getLong("student_id"),
                            rs.getString("sis_id"),
                            rs.getString("student_name"),
                            rs.getLong("school_id"),
                            rs.getString("school_name"),
                            hhId,
                            rs.getString("batch_token"),
                            rs.getInt("batch_size"),
                            rs.getDate("start_date").toLocalDate(),
                            rs.getDate("end_date").toLocalDate(),
                            cat,
                            ReviewAbsenceExcuseService.reasonCategoryLabel(cat),
                            rs.getString("reason_note"),
                            rs.getString("submitted_by_name"),
                            rs.getString("status"),
                            rs.getString("reviewed_by_name"),
                            rs.getString("applied_code"),
                            rs.getString("review_note"));
                })
                .list();
    }

    public List<ClerkStudentOption> studentsForDesk(
            DataSource ds, AttendanceAccessService.SchoolAccess access, Long schoolFilterId) {
        Objects.requireNonNull(ds, "ds");
        if (!access.hasAny()) {
            return List.of();
        }
        List<Long> targetSchools = resolveSchoolIds(ds, access, schoolFilterId);
        if (targetSchools.isEmpty()) {
            return List.of();
        }
        String schoolJson = AttendanceDb.JSON.writeValueAsString(targetSchools);
        return JdbcClient.create(ds)
                .sql("""
                        SELECT TOP (200)
                               st.id AS student_id,
                               st.sis_id,
                               st.last_name + N', ' + st.first_name AS display_name,
                               st.grade_level,
                               st.school_id
                        FROM dbo.students st
                        WHERE st.status = N'active'
                          AND COALESCE(
                              (SELECT TOP (1) e.school_id
                               FROM dbo.enrollments e
                               WHERE e.student_id = st.id AND e.is_primary = 1 AND e.end_date IS NULL
                               ORDER BY e.start_date DESC, e.id DESC),
                              st.school_id
                          ) IN (SELECT CAST([value] AS BIGINT) FROM OPENJSON(?))
                        ORDER BY st.last_name, st.first_name, st.id
                        """)
                .param(schoolJson)
                .query((rs, n) -> new ClerkStudentOption(
                        rs.getLong("student_id"),
                        rs.getString("sis_id"),
                        rs.getString("display_name"),
                        rs.getString("grade_level"),
                        rs.getLong("school_id")))
                .list();
    }

    public List<StudentPeriodMarkRow> studentPeriodMarks(DataSource ds, long studentId, int limit) {
        Objects.requireNonNull(ds, "ds");
        int capped = Math.max(1, Math.min(limit, 200));
        return JdbcClient.create(ds)
                .sql("""
                        SELECT TOP (?)
                               ar.attendance_date,
                               ar.section_id,
                               c.course_code,
                               c.title AS course_title,
                               s.section_number,
                               bp.code AS period_code,
                               sc.name AS building_name,
                               CASE WHEN s.host_school_id IS NOT NULL AND s.host_school_id <> s.school_id THEN 1 ELSE 0 END AS cross_campus,
                               ac.code,
                               ac.label AS code_label,
                               ac.category,
                               ar.minutes_present,
                               ar.minutes_possible,
                               ar.source,
                               ar.clerk_locked,
                               ar.comment
                        FROM dbo.attendance_records ar
                        JOIN dbo.sections s ON s.id = ar.section_id
                        JOIN dbo.courses c ON c.id = s.course_id
                        JOIN dbo.schools sc ON sc.id = ar.school_id
                        LEFT JOIN dbo.bell_periods bp ON bp.id = s.bell_period_id
                        JOIN dbo.attendance_codes ac ON ac.id = ar.attendance_code_id
                        WHERE ar.student_id = ?
                        ORDER BY ar.attendance_date DESC, COALESCE(bp.sort_order, 999), ar.section_id
                        """)
                .params(capped, studentId)
                .query((rs, n) -> {
                    int mpRaw = rs.getInt("minutes_present");
                    Integer mp = rs.wasNull() ? null : mpRaw;
                    int posRaw = rs.getInt("minutes_possible");
                    Integer pos = rs.wasNull() ? null : posRaw;
                    return new StudentPeriodMarkRow(
                            rs.getDate("attendance_date").toLocalDate(),
                            rs.getLong("section_id"),
                            rs.getString("course_code"),
                            rs.getString("course_title"),
                            rs.getString("section_number"),
                            rs.getString("period_code"),
                            rs.getString("building_name"),
                            rs.getInt("cross_campus") == 1,
                            rs.getString("code"),
                            rs.getString("code_label"),
                            rs.getString("category"),
                            mp,
                            pos,
                            rs.getString("source"),
                            rs.getBoolean("clerk_locked"),
                            rs.getString("comment"));
                })
                .list();
    }

    public List<StudentDailyRollupRow> studentDailyRollups(DataSource ds, long studentId, int limit) {
        Objects.requireNonNull(ds, "ds");
        int capped = Math.max(1, Math.min(limit, 200));
        return JdbcClient.create(ds)
                .sql("""
                        SELECT TOP (?)
                               da.attendance_date,
                               sc.name AS home_school_name,
                               da.daily_status,
                               da.minutes_present,
                               da.minutes_scheduled,
                               da.attendance_ratio,
                               da.clerk_override,
                               oc.code AS override_code
                        FROM dbo.daily_attendances da
                        JOIN dbo.schools sc ON sc.id = da.home_school_id
                        LEFT JOIN dbo.attendance_codes oc ON oc.id = da.override_code_id
                        WHERE da.student_id = ?
                        ORDER BY da.attendance_date DESC
                        """)
                .params(capped, studentId)
                .query((rs, n) -> new StudentDailyRollupRow(
                        rs.getDate("attendance_date").toLocalDate(),
                        rs.getString("home_school_name"),
                        rs.getString("daily_status"),
                        rs.getInt("minutes_present"),
                        rs.getInt("minutes_scheduled"),
                        rs.getBigDecimal("attendance_ratio"),
                        rs.getBoolean("clerk_override"),
                        rs.getString("override_code")))
                .list();
    }

    public List<AbsenceExcuseView> studentExcuses(DataSource ds, long studentId) {
        Objects.requireNonNull(ds, "ds");
        return JdbcClient.create(ds)
                .sql("""
                        SELECT ae.id,
                               ae.student_id,
                               st.sis_id,
                               COALESCE(NULLIF(LTRIM(RTRIM(st.preferred_first_name)), N''), st.first_name)
                                   + N' ' + st.last_name AS student_name,
                               ae.school_id,
                               sc.name AS school_name,
                               ae.household_id,
                               ae.batch_token,
                               CASE WHEN ae.batch_token IS NULL THEN 1
                                    ELSE (SELECT COUNT(*) FROM dbo.absence_excuses b WHERE b.batch_token = ae.batch_token)
                               END AS batch_size,
                               ae.start_date,
                               ae.end_date,
                               ae.reason_category,
                               ae.reason_note,
                               ae.submitted_by_name,
                               ae.status,
                               ru.display_name AS reviewed_by_name,
                               ac.code AS applied_code,
                               ae.review_note
                        FROM dbo.absence_excuses ae
                        JOIN dbo.students st ON st.id = ae.student_id
                        JOIN dbo.schools sc ON sc.id = ae.school_id
                        LEFT JOIN dbo.users ru ON ru.id = ae.reviewed_by_user_id
                        LEFT JOIN dbo.attendance_codes ac ON ac.id = ae.applied_attendance_code_id
                        WHERE ae.student_id = ?
                        ORDER BY ae.start_date DESC, ae.id DESC
                        """)
                .param(studentId)
                .query((rs, n) -> {
                    long hhRaw = rs.getLong("household_id");
                    Long hhId = rs.wasNull() ? null : hhRaw;
                    String cat = rs.getString("reason_category");
                    return new AbsenceExcuseView(
                            rs.getLong("id"),
                            rs.getLong("student_id"),
                            rs.getString("sis_id"),
                            rs.getString("student_name"),
                            rs.getLong("school_id"),
                            rs.getString("school_name"),
                            hhId,
                            rs.getString("batch_token"),
                            rs.getInt("batch_size"),
                            rs.getDate("start_date").toLocalDate(),
                            rs.getDate("end_date").toLocalDate(),
                            cat,
                            ReviewAbsenceExcuseService.reasonCategoryLabel(cat),
                            rs.getString("reason_note"),
                            rs.getString("submitted_by_name"),
                            rs.getString("status"),
                            rs.getString("reviewed_by_name"),
                            rs.getString("applied_code"),
                            rs.getString("review_note"));
                })
                .list();
    }

    private List<Long> resolveSchoolIds(
            DataSource ds, AttendanceAccessService.SchoolAccess access, Long schoolFilterId) {
        if (schoolFilterId != null) {
            return access.covers(schoolFilterId) ? List.of(schoolFilterId) : List.of();
        }
        return accessibleSchools(ds, access).stream().map(SchoolSummary::id).toList();
    }
}
