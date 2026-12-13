package org.hydrogen.domain.scheduling;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Function;
import javax.sql.DataSource;
import org.hydrogen.db.lock.AppLockService;
import org.hydrogen.domain.enrollment.Problem;
import org.hydrogen.domain.enrollment.ServiceResult;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Assigns students to sections under per-student transaction locks ({@code schedule:<studentId>}),
 * drops students from sections without ever deleting history rows (audited via
 * {@link org.hydrogen.db.audit.ActorContextConnection}), queries section rosters and student schedules,
 * and exports rosters to RFC-4180 CSV and TSV with spreadsheet formula-injection neutralization.
 */
public final class StudentScheduleService {

    private static final int LOCK_TIMEOUT_SECONDS = 10;

    private record SectionCheckRow(long id, long schoolId, long schoolYearId, Integer maxEnrollment, boolean active) {}

    private record ScheduleRow(long id, long studentId, long sectionId, LocalDate startDate, LocalDate endDate, String status) {}

    private final AppLockService locks;
    private final ScheduleConflictChecker conflictChecker;

    public StudentScheduleService(AppLockService locks, ScheduleConflictChecker conflictChecker) {
        this.locks = Objects.requireNonNull(locks, "locks");
        this.conflictChecker = Objects.requireNonNull(conflictChecker, "conflictChecker");
    }

    public static String lockKey(long studentId) {
        return "schedule:" + studentId;
    }

    /**
     * Enrolls a student in a section under {@code AppLockService.withTransactionLock(ds, "schedule:" + studentId, ...)}
     * after verifying capacity, rotation-day period time overlap, and cross-campus travel buffers.
     */
    public ServiceResult<Long> enrollInSection(DataSource ds, long actorUserId, EnrollStudentRequest request) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(request, "request");
        if (request.startDate() == null) {
            return ServiceResult.failed("startDate", "Enter the date the student starts in the section.");
        }
        if (request.endDate() != null && request.endDate().isBefore(request.startDate())) {
            return ServiceResult.failed("endDate", "The end date cannot be before the start date.");
        }
        String seat = SchedulingDb.clean(request.seatNumber());
        if (seat != null && seat.length() > 16) {
            return ServiceResult.failed("seatNumber", "Seat number can be at most 16 characters.");
        }

        return locked(ds, request.studentId(), jdbc -> {
            if (!studentExists(jdbc, request.studentId())) {
                return ServiceResult.failed("studentId", "That student was not found.");
            }
            Optional<SectionCheckRow> sectionOpt = jdbc.sql("""
                    SELECT id, school_id, school_year_id, max_enrollment, active
                    FROM dbo.sections WITH (UPDLOCK, HOLDLOCK)
                    WHERE id = ?
                    """)
                    .param(request.sectionId())
                    .query((rs, n) -> {
                        int max = rs.getInt("max_enrollment");
                        return new SectionCheckRow(
                                rs.getLong("id"),
                                rs.getLong("school_id"),
                                rs.getLong("school_year_id"),
                                rs.wasNull() ? null : max,
                                rs.getBoolean("active"));
                    })
                    .optional();
            if (sectionOpt.isEmpty() || !sectionOpt.get().active()) {
                return ServiceResult.failed("sectionId", "That section was not found or is inactive.");
            }
            SectionCheckRow section = sectionOpt.get();

            // 0. Duplicate active seat in the same section
            long duplicateCount = jdbc.sql("""
                    SELECT COUNT(*) FROM dbo.student_schedules
                    WHERE student_id = ? AND section_id = ? AND status = N'active'
                    """).params(request.studentId(), request.sectionId()).query(Long.class).single();
            if (duplicateCount > 0) {
                return ServiceResult.failed("sectionId", "This student is already actively enrolled in that section.");
            }

            // 1. Active section capacity check
            if (section.maxEnrollment() != null) {
                long activeSeats = countOverlappingActiveSeats(
                        jdbc, request.sectionId(), request.startDate(), request.endDate());
                if (activeSeats >= section.maxEnrollment()) {
                    return ServiceResult.failed("sectionId",
                            "This section is full (" + activeSeats + " of " + section.maxEnrollment() + " seats filled).");
                }
            }

            // 2 & 3. Time overlap & cross-campus travel buffer check
            List<ScheduleConflict> conflicts = conflictChecker.checkConflicts(
                    jdbc, request.studentId(), request.sectionId(), request.startDate(), request.endDate(), null);
            if (!conflicts.isEmpty()) {
                List<Problem> problems = conflicts.stream()
                        .map(c -> Problem.of("sectionId", c.message()))
                        .toList();
                return ServiceResult.failed(problems);
            }

            Long enrollmentId = resolveStudentEnrollmentId(jdbc, request.studentId(), section.schoolId(), section.schoolYearId());
            long scheduleId = SchedulingDb.audited(ds, actorUserId, () -> SchedulingDb.insertId(jdbc, """
                    INSERT INTO dbo.student_schedules
                        (student_id, section_id, enrollment_id, start_date, end_date, seat_number, status)
                    VALUES (?, ?, ?, ?, ?, ?, N'active')
                    """,
                    request.studentId(),
                    request.sectionId(),
                    SchedulingDb.bigint(enrollmentId),
                    SchedulingDb.date(request.startDate()),
                    SchedulingDb.date(request.endDate()),
                    SchedulingDb.text(seat)));
            return ServiceResult.ok(scheduleId);
        });
    }

    /**
     * Drops a student from a section by setting {@code status = 'dropped'} and {@code end_date = endDate}
     * inside {@link org.hydrogen.db.audit.ActorContextConnection}. Never deletes {@code student_schedules} rows.
     */
    public ServiceResult<Void> dropFromSection(DataSource ds, long actorUserId, long scheduleId, LocalDate endDate) {
        Objects.requireNonNull(ds, "ds");
        if (endDate == null) {
            return ServiceResult.failed("endDate", "Enter the drop date.");
        }
        Optional<ScheduleRow> existingOpt = findScheduleRow(JdbcClient.create(ds), scheduleId);
        if (existingOpt.isEmpty()) {
            return ServiceResult.failed("scheduleId", "That schedule entry was not found.");
        }
        return locked(ds, existingOpt.get().studentId(), jdbc -> {
            Optional<ScheduleRow> currentOpt = findScheduleRow(jdbc, scheduleId);
            if (currentOpt.isEmpty()) {
                return ServiceResult.failed("scheduleId", "That schedule entry was not found.");
            }
            ScheduleRow current = currentOpt.get();
            if (!"active".equalsIgnoreCase(current.status())) {
                return ServiceResult.failed("scheduleId", "This class has already been dropped or completed.");
            }
            if (endDate.isBefore(current.startDate())) {
                return ServiceResult.failed("endDate",
                        "The drop date cannot be before the class started on " + current.startDate() + ".");
            }
            SchedulingDb.audited(ds, actorUserId, () -> {
                jdbc.sql("""
                        UPDATE dbo.student_schedules
                        SET status = N'dropped', end_date = ?, updated_at = SYSUTCDATETIME()
                        WHERE id = ?
                        """)
                        .params(SchedulingDb.date(endDate), scheduleId)
                        .update();
                return null;
            });
            return ServiceResult.ok(null);
        });
    }

    public Optional<StudentScheduleEntry> findScheduleEntry(DataSource ds, long scheduleId) {
        return JdbcClient.create(ds)
                .sql(SELECT_STUDENT_SCHEDULE + " WHERE ss.id = ?")
                .param(scheduleId)
                .query(StudentScheduleService::mapStudentSchedule)
                .optional();
    }

    /**
     * Returns active students scheduled into {@code sectionId}. When {@code asOfDate} is non-null, filters
     * to rows whose {@code [start_date, end_date]} covers {@code asOfDate}.
     */
    public List<RosterEntry> sectionRoster(DataSource ds, long sectionId, LocalDate asOfDate) {
        Objects.requireNonNull(ds, "ds");
        StringBuilder sql = new StringBuilder("""
                SELECT ss.id AS schedule_id, ss.section_id, ss.student_id,
                       st.sis_id, st.first_name, st.last_name, st.preferred_first_name, st.grade_level,
                       st.school_id AS home_school_id, hsc.name AS home_school_name,
                       ss.seat_number, ss.start_date, ss.end_date, ss.status
                FROM dbo.student_schedules ss
                JOIN dbo.students st ON st.id = ss.student_id
                JOIN dbo.schools hsc ON hsc.id = st.school_id
                WHERE ss.section_id = ?
                  AND ss.status = N'active'
                """);
        List<Object> params = new ArrayList<>();
        params.add(sectionId);
        if (asOfDate != null) {
            sql.append(" AND ss.start_date <= ? AND (ss.end_date IS NULL OR ss.end_date >= ?)");
            params.add(SchedulingDb.date(asOfDate));
            params.add(SchedulingDb.date(asOfDate));
        }
        sql.append(" ORDER BY st.last_name ASC, st.first_name ASC, st.id ASC");
        return JdbcClient.create(ds).sql(sql.toString()).params(params).query(StudentScheduleService::mapRosterEntry).list();
    }

    /**
     * Returns a student's active class schedule. When {@code asOfDate} is non-null, filters to rows whose
     * {@code [start_date, end_date]} covers {@code asOfDate}.
     */
    public List<StudentScheduleEntry> studentSchedule(DataSource ds, long studentId, LocalDate asOfDate) {
        Objects.requireNonNull(ds, "ds");
        StringBuilder sql = new StringBuilder(SELECT_STUDENT_SCHEDULE)
                .append(" WHERE ss.student_id = ? AND ss.status = N'active'");
        List<Object> params = new ArrayList<>();
        params.add(studentId);
        if (asOfDate != null) {
            sql.append(" AND ss.start_date <= ? AND (ss.end_date IS NULL OR ss.end_date >= ?)");
            params.add(SchedulingDb.date(asOfDate));
            params.add(SchedulingDb.date(asOfDate));
        }
        sql.append(" ORDER BY COALESCE(bp.sort_order, 9999) ASC, bp.starts_at ASC, c.course_code ASC, ss.id ASC");
        return JdbcClient.create(ds).sql(sql.toString()).params(params).query(StudentScheduleService::mapStudentSchedule).list();
    }

    /** Returns dropped or completed schedule rows for {@code studentId}, newest first. */
    public List<StudentScheduleEntry> studentPastSchedule(DataSource ds, long studentId) {
        Objects.requireNonNull(ds, "ds");
        return JdbcClient.create(ds)
                .sql(SELECT_STUDENT_SCHEDULE
                        + " WHERE ss.student_id = ? AND ss.status <> N'active' ORDER BY ss.end_date DESC, ss.id DESC")
                .param(studentId)
                .query(StudentScheduleService::mapStudentSchedule)
                .list();
    }

    public String exportRosterCsv(DataSource ds, long sectionId, LocalDate asOfDate) {
        return exportRosterCsv(sectionRoster(ds, sectionId, asOfDate));
    }

    /**
     * Exports a section roster to RFC-4180 CSV ({@code CRLF} line endings) with spreadsheet
     * formula-injection neutralization ({@code =}, {@code +}, {@code -}, {@code @} prefixed with {@code '}).
     */
    public String exportRosterCsv(List<RosterEntry> roster) {
        Objects.requireNonNull(roster, "roster");
        StringBuilder out = new StringBuilder();
        out.append("Student ID,Student Name,Grade,Home School,Seat,Start Date,Status\r\n");
        for (RosterEntry row : roster) {
            out.append(csvCell(row.sisId())).append(',')
                    .append(csvCell(row.displayName())).append(',')
                    .append(csvCell(row.gradeLevel())).append(',')
                    .append(csvCell(row.homeSchoolName())).append(',')
                    .append(csvCell(row.seatNumber())).append(',')
                    .append(csvCell(row.startDate() == null ? "" : row.startDate().toString())).append(',')
                    .append(csvCell(row.status())).append("\r\n");
        }
        return out.toString();
    }

    public String exportRosterTsv(DataSource ds, long sectionId, LocalDate asOfDate) {
        return exportRosterTsv(sectionRoster(ds, sectionId, asOfDate));
    }

    /**
     * Exports a section roster to tab-separated values (TSV) for clipboard copy, neutralizing leading
     * spreadsheet formula starters ({@code =}, {@code +}, {@code -}, {@code @}) with {@code '}.
     */
    public String exportRosterTsv(List<RosterEntry> roster) {
        Objects.requireNonNull(roster, "roster");
        StringBuilder out = new StringBuilder();
        out.append("Student ID\tStudent Name\tGrade\tHome School\tSeat\tStart Date\tStatus\n");
        for (RosterEntry row : roster) {
            out.append(tsvCell(row.sisId())).append('\t')
                    .append(tsvCell(row.displayName())).append('\t')
                    .append(tsvCell(row.gradeLevel())).append('\t')
                    .append(tsvCell(row.homeSchoolName())).append('\t')
                    .append(tsvCell(row.seatNumber())).append('\t')
                    .append(tsvCell(row.startDate() == null ? "" : row.startDate().toString())).append('\t')
                    .append(tsvCell(row.status())).append('\n');
        }
        return out.toString();
    }

    static String neutralizeFormula(String raw) {
        if (raw == null || raw.isEmpty()) {
            return "";
        }
        char first = raw.charAt(0);
        if (first == '=' || first == '+' || first == '-' || first == '@') {
            return "'" + raw;
        }
        String strippedLeading = raw.stripLeading();
        if (!strippedLeading.isEmpty()) {
            char firstNonWs = strippedLeading.charAt(0);
            if (firstNonWs == '=' || firstNonWs == '+' || firstNonWs == '-' || firstNonWs == '@') {
                return "'" + raw;
            }
        }
        return raw;
    }

    private static String csvCell(String raw) {
        String safe = neutralizeFormula(raw);
        boolean needsQuotes = safe.indexOf(',') >= 0
                || safe.indexOf('"') >= 0
                || safe.indexOf('\r') >= 0
                || safe.indexOf('\n') >= 0;
        if (!needsQuotes) {
            return safe;
        }
        return "\"" + safe.replace("\"", "\"\"") + "\"";
    }

    private static String tsvCell(String raw) {
        if (raw == null || raw.isEmpty()) {
            return "";
        }
        String flattened = raw.replace('\t', ' ').replace('\r', ' ').replace('\n', ' ');
        return neutralizeFormula(flattened);
    }

    // ---- helpers ------------------------------------------------------------------------------------

    private <T> ServiceResult<T> locked(DataSource ds, long studentId, Function<JdbcClient, ServiceResult<T>> work) {
        try {
            return locks.withTransactionLock(ds, lockKey(studentId), LOCK_TIMEOUT_SECONDS, work);
        } catch (RuntimeException e) {
            Problem problem = SchedulingDb.asProblem(e);
            if (problem != null) {
                return ServiceResult.failed(List.of(problem));
            }
            throw e;
        }
    }

    private static boolean studentExists(JdbcClient jdbc, long studentId) {
        return jdbc.sql("SELECT COUNT(*) FROM dbo.students WHERE id = ?").param(studentId).query(Long.class).single() > 0;
    }

    private static long countOverlappingActiveSeats(
            JdbcClient jdbc, long sectionId, LocalDate startDate, LocalDate endDate) {
        if (endDate == null) {
            return jdbc.sql("""
                    SELECT COUNT(*) FROM dbo.student_schedules
                    WHERE section_id = ?
                      AND status = N'active'
                      AND (end_date IS NULL OR end_date >= ?)
                    """).params(sectionId, SchedulingDb.date(startDate)).query(Long.class).single();
        }
        return jdbc.sql("""
                SELECT COUNT(*) FROM dbo.student_schedules
                WHERE section_id = ?
                  AND status = N'active'
                  AND start_date <= ?
                  AND (end_date IS NULL OR end_date >= ?)
                """)
                .params(sectionId, SchedulingDb.date(endDate), SchedulingDb.date(startDate))
                .query(Long.class)
                .single();
    }

    private static Long resolveStudentEnrollmentId(
            JdbcClient jdbc, long studentId, long sectionSchoolId, long schoolYearId) {
        return jdbc.sql("""
                SELECT TOP (1) id
                FROM dbo.enrollments
                WHERE student_id = ?
                  AND (school_year_id = ? OR school_year_id IS NULL)
                  AND end_date IS NULL
                ORDER BY CASE WHEN school_id = ? THEN 0 ELSE 1 END,
                         is_primary DESC,
                         start_date DESC,
                         id DESC
                """)
                .params(studentId, schoolYearId, sectionSchoolId)
                .query(Long.class)
                .optional()
                .orElse(null);
    }

    private static Optional<ScheduleRow> findScheduleRow(JdbcClient jdbc, long scheduleId) {
        return jdbc.sql("""
                SELECT id, student_id, section_id, start_date, end_date, status
                FROM dbo.student_schedules WHERE id = ?
                """)
                .param(scheduleId)
                .query((rs, n) -> new ScheduleRow(
                        rs.getLong("id"),
                        rs.getLong("student_id"),
                        rs.getLong("section_id"),
                        rs.getObject("start_date", LocalDate.class),
                        rs.getObject("end_date", LocalDate.class),
                        rs.getString("status")))
                .optional();
    }

    private static final String SELECT_STUDENT_SCHEDULE = """
            SELECT ss.id AS schedule_id, ss.student_id, ss.section_id, ss.enrollment_id,
                   s.course_id, c.course_code, c.title AS course_title, s.section_number,
                   s.school_id, sc.name AS school_name,
                   s.host_school_id, hsc.name AS host_school_name,
                   s.term_id, t.name AS term_name,
                   s.bell_period_id, bp.code AS period_code, bp.name AS period_name, bp.starts_at, bp.ends_at,
                   s.rotation_day_code, s.room,
                   (SELECT STRING_AGG(u.display_name, N', ') WITHIN GROUP (ORDER BY st.teacher_role, u.display_name)
                    FROM dbo.section_teachers st
                    JOIN dbo.users u ON u.id = st.user_id
                    WHERE st.section_id = s.id AND st.active = 1) AS teacher_names,
                   ss.seat_number, ss.start_date, ss.end_date, ss.status
            FROM dbo.student_schedules ss
            JOIN dbo.sections s ON s.id = ss.section_id
            JOIN dbo.courses c ON c.id = s.course_id
            JOIN dbo.schools sc ON sc.id = s.school_id
            LEFT JOIN dbo.schools hsc ON hsc.id = s.host_school_id
            LEFT JOIN dbo.terms t ON t.id = s.term_id
            LEFT JOIN dbo.bell_periods bp ON bp.id = s.bell_period_id
            """;

    private static RosterEntry mapRosterEntry(ResultSet rs, int n) throws SQLException {
        String first = rs.getString("first_name");
        String last = rs.getString("last_name");
        String preferred = rs.getString("preferred_first_name");
        String displayName = preferred != null && !preferred.isBlank() && !preferred.equals(first)
                ? last + ", " + first + " (" + preferred + ")"
                : last + ", " + first;
        return new RosterEntry(
                rs.getLong("schedule_id"),
                rs.getLong("section_id"),
                rs.getLong("student_id"),
                rs.getString("sis_id"),
                first,
                last,
                displayName,
                rs.getString("grade_level"),
                rs.getLong("home_school_id"),
                rs.getString("home_school_name"),
                rs.getString("seat_number"),
                rs.getObject("start_date", LocalDate.class),
                rs.getObject("end_date", LocalDate.class),
                rs.getString("status"));
    }

    private static StudentScheduleEntry mapStudentSchedule(ResultSet rs, int n) throws SQLException {
        long enroll = rs.getLong("enrollment_id");
        Long enrollmentId = rs.wasNull() ? null : enroll;
        long host = rs.getLong("host_school_id");
        Long hostId = rs.wasNull() ? null : host;
        long term = rs.getLong("term_id");
        Long termId = rs.wasNull() ? null : term;
        long period = rs.getLong("bell_period_id");
        Long periodId = rs.wasNull() ? null : period;
        return new StudentScheduleEntry(
                rs.getLong("schedule_id"),
                rs.getLong("student_id"),
                rs.getLong("section_id"),
                enrollmentId,
                rs.getLong("course_id"),
                rs.getString("course_code"),
                rs.getString("course_title"),
                rs.getString("section_number"),
                rs.getLong("school_id"),
                rs.getString("school_name"),
                hostId,
                rs.getString("host_school_name"),
                termId,
                rs.getString("term_name"),
                periodId,
                rs.getString("period_code"),
                rs.getString("period_name"),
                rs.getObject("starts_at", LocalTime.class),
                rs.getObject("ends_at", LocalTime.class),
                rs.getString("rotation_day_code"),
                rs.getString("room"),
                rs.getString("teacher_names"),
                rs.getString("seat_number"),
                rs.getObject("start_date", LocalDate.class),
                rs.getObject("end_date", LocalDate.class),
                rs.getString("status"));
    }
}
