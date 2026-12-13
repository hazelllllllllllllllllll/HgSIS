package org.hydrogen.domain.scheduling;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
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
 *
 * <p><b>Seat dates.</b> An active or completed seat holds its place through its {@code end_date}. A dropped
 * seat's {@code end_date} is the day the student leaves: the student stays on the roster and holds the seat
 * on the days before it, so a future-dated drop takes effect on its date and a drop dated today frees the
 * seat today.
 */
public final class StudentScheduleService {

    /** The {@link Problem#field()} of the "section is full" refusal, which master-schedule editors may override. */
    public static final String CAPACITY_FIELD = "capacity";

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
     *
     * <p>A full section is refused with {@link #CAPACITY_FIELD} unless {@link EnrollStudentRequest#overrideCapacity()}
     * is set; an override is written to {@code record_changes} ({@code column_name = 'capacity_override'}) with
     * the actor. Period overlaps and travel-buffer conflicts are always refused.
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
                        Integer maxEnrollment = rs.wasNull() ? null : max;
                        return new SectionCheckRow(
                                rs.getLong("id"),
                                rs.getLong("school_id"),
                                rs.getLong("school_year_id"),
                                maxEnrollment,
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
                    WHERE student_id = ? AND section_id = ?
                      AND (status = N'active' OR (status = N'dropped' AND end_date > ?))
                    """).params(request.studentId(), request.sectionId(), SchedulingDb.date(request.startDate()))
                    .query(Long.class).single();
            if (duplicateCount > 0) {
                return ServiceResult.failed("sectionId", "This student is already actively enrolled in that section.");
            }

            // 1. Capacity: the most seats held on any one day of the requested range. A full section is a
            //    warning the caller may override; conflicts never are.
            long peakSeats = 0;
            boolean overCapacity = false;
            if (section.maxEnrollment() != null) {
                peakSeats = peakSeatsHeld(jdbc, request.sectionId(), request.startDate(), request.endDate());
                overCapacity = peakSeats >= section.maxEnrollment();
                if (overCapacity && !request.overrideCapacity()) {
                    return ServiceResult.failed(CAPACITY_FIELD,
                            "This section is full (" + peakSeats + " of " + section.maxEnrollment() + " seats filled).");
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
            String overrideNote = overCapacity
                    ? "Enrolled over capacity: " + peakSeats + " of " + section.maxEnrollment() + " seats filled"
                    : null;
            long scheduleId = SchedulingDb.audited(ds, actorUserId, () -> {
                long id = SchedulingDb.insertId(jdbc, """
                        INSERT INTO dbo.student_schedules
                            (student_id, section_id, enrollment_id, start_date, end_date, seat_number, status)
                        VALUES (?, ?, ?, ?, ?, ?, N'active')
                        """,
                        request.studentId(),
                        request.sectionId(),
                        SchedulingDb.bigint(enrollmentId),
                        SchedulingDb.date(request.startDate()),
                        SchedulingDb.date(request.endDate()),
                        SchedulingDb.text(seat));
                if (overrideNote != null) {
                    // No column records an override, so it goes into the audit trail beside the insert.
                    jdbc.sql("""
                            INSERT INTO dbo.record_changes
                                (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
                            VALUES (N'student_schedules', ?, 'INSERT', N'capacity_override', NULL, ?, ?)
                            """).params(id, overrideNote, actorUserId).update();
                }
                return id;
            });
            return ServiceResult.ok(scheduleId);
        });
    }

    /**
     * Drops a student from a section by setting {@code status = 'dropped'} and {@code end_date = endDate}
     * inside {@link org.hydrogen.db.audit.ActorContextConnection}. Never deletes {@code student_schedules} rows.
     * {@code endDate} is the day the student leaves; until then the student keeps the seat and stays on the roster.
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
     * Returns the students holding a seat in {@code sectionId}. When {@code asOfDate} is null this is every
     * active seat plus future-dated drops that have not reached their drop date; otherwise it is the seats
     * held on {@code asOfDate}.
     */
    public List<RosterEntry> sectionRoster(DataSource ds, long sectionId, LocalDate asOfDate) {
        Objects.requireNonNull(ds, "ds");
        List<Object> params = new ArrayList<>();
        String sql = ROSTER_SELECT + " FROM " + ROSTER_FROM
                + rosterWhere(sectionId, asOfDate, SchedulingClock.today(), params) + ROSTER_ORDER;
        return JdbcClient.create(ds).sql(sql).params(params).query(StudentScheduleService::mapRosterEntry).list();
    }

    /**
     * The roster as one viewer may see it, resolved in a single query whatever the roster size: rows outside
     * {@code visibility} are left out and rows the viewer may not open in full lose the student number.
     */
    public ScopedRoster sectionRoster(DataSource ds, long sectionId, LocalDate asOfDate, RosterVisibility visibility) {
        return sectionRoster(ds, sectionId, asOfDate, visibility, SchedulingClock.today());
    }

    /**
     * {@link #sectionRoster(DataSource, long, LocalDate, RosterVisibility)} with an explicit {@code today}, so
     * one request uses one date for the roster, its seat count and the student tab.
     */
    public ScopedRoster sectionRoster(
            DataSource ds, long sectionId, LocalDate asOfDate, RosterVisibility visibility, LocalDate today) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(visibility, "visibility");
        List<Object> params = new ArrayList<>(visibility.fullViewParams());
        params.addAll(visibility.editParams());
        StringBuilder sql = new StringBuilder(ROSTER_SELECT)
                .append(", CASE WHEN ").append(visibility.fullViewSql()).append(" THEN 1 ELSE 0 END AS full_view")
                .append(", CASE WHEN ").append(visibility.editSql()).append(" THEN 1 ELSE 0 END AS can_edit")
                .append(" FROM ").append(ROSTER_FROM)
                .append(rosterWhere(sectionId, asOfDate, today, params));
        if (!visibility.allRows()) {
            sql.append(" AND ").append(visibility.rowSql());
            params.addAll(visibility.rowParams());
        }
        sql.append(ROSTER_ORDER);
        Set<Long> fullView = new LinkedHashSet<>();
        Set<Long> editable = new LinkedHashSet<>();
        List<RosterEntry> rows = JdbcClient.create(ds).sql(sql.toString()).params(params).query((rs, n) -> {
            RosterEntry entry = mapRosterEntry(rs, n);
            if (rs.getInt("can_edit") == 1) {
                editable.add(entry.studentId());
            }
            if (rs.getInt("full_view") == 1) {
                fullView.add(entry.studentId());
                return entry;
            }
            return entry.withoutStudentNumber();
        }).list();
        return new ScopedRoster(rows, fullView, editable, !visibility.allRows());
    }

    private static final String ROSTER_SELECT = """
            SELECT ss.id AS schedule_id, ss.section_id, ss.student_id,
                   s.sis_id, s.first_name, s.last_name, s.preferred_first_name, s.grade_level,
                   s.school_id AS home_school_id, hsc.name AS home_school_name,
                   ss.seat_number, ss.start_date, ss.end_date, ss.status""";

    private static final String ROSTER_FROM = """
             dbo.student_schedules ss
            JOIN dbo.students s ON s.id = ss.student_id
            JOIN dbo.schools hsc ON hsc.id = s.school_id""";

    private static final String ROSTER_ORDER = " ORDER BY s.last_name ASC, s.first_name ASC, s.id ASC";

    private static String rosterWhere(long sectionId, LocalDate asOfDate, LocalDate today, List<Object> params) {
        params.add(sectionId);
        if (asOfDate == null) {
            params.add(SchedulingDb.date(today));
            return " WHERE ss.section_id = ? AND (ss.status = N'active' OR (ss.status = N'dropped' AND ss.end_date > ?))";
        }
        Object d = SchedulingDb.date(asOfDate);
        params.add(d);
        params.add(d);
        params.add(d);
        return " WHERE ss.section_id = ? AND ss.status IN (N'active', N'dropped')"
                + " AND ss.start_date <= ? AND (ss.end_date IS NULL"
                + " OR (ss.status = N'dropped' AND ss.end_date > ?)"
                + " OR (ss.status <> N'dropped' AND ss.end_date >= ?))";
    }

    /** {@link #studentSchedule(DataSource, long, LocalDate, LocalDate)} as of the district's today. */
    public List<StudentScheduleEntry> studentSchedule(DataSource ds, long studentId, LocalDate asOfDate) {
        return studentSchedule(ds, studentId, asOfDate, SchedulingClock.today());
    }

    /**
     * Returns a student's classes. When {@code asOfDate} is null: active seats plus future-dated drops that
     * have not reached their drop date on {@code today}. Otherwise: the seats held on {@code asOfDate}, with
     * the same leave-day rule as the roster (a dropped seat is held on the days before its drop date).
     */
    public List<StudentScheduleEntry> studentSchedule(
            DataSource ds, long studentId, LocalDate asOfDate, LocalDate today) {
        Objects.requireNonNull(ds, "ds");
        List<Object> params = new ArrayList<>();
        params.add(studentId);
        StringBuilder sql = new StringBuilder(SELECT_STUDENT_SCHEDULE).append(" WHERE ss.student_id = ?");
        if (asOfDate == null) {
            sql.append(" AND (ss.status = N'active' OR (ss.status = N'dropped' AND ss.end_date > ?))");
            params.add(SchedulingDb.date(today));
        } else {
            Object d = SchedulingDb.date(asOfDate);
            sql.append(" AND ss.status IN (N'active', N'dropped') AND ss.start_date <= ? AND (ss.end_date IS NULL"
                    + " OR (ss.status = N'dropped' AND ss.end_date > ?)"
                    + " OR (ss.status <> N'dropped' AND ss.end_date >= ?))");
            params.add(d);
            params.add(d);
            params.add(d);
        }
        sql.append(" ORDER BY COALESCE(bp.sort_order, 9999) ASC, bp.starts_at ASC, c.course_code ASC, ss.id ASC");
        return JdbcClient.create(ds).sql(sql.toString()).params(params).query(StudentScheduleService::mapStudentSchedule).list();
    }

    /** {@link #studentPastSchedule(DataSource, long, LocalDate)} as of the district's today. */
    public List<StudentScheduleEntry> studentPastSchedule(DataSource ds, long studentId) {
        return studentPastSchedule(ds, studentId, SchedulingClock.today());
    }

    /** Returns completed rows and drops that have reached their drop date by {@code today}, newest first. */
    public List<StudentScheduleEntry> studentPastSchedule(DataSource ds, long studentId, LocalDate today) {
        Objects.requireNonNull(ds, "ds");
        return JdbcClient.create(ds)
                .sql(SELECT_STUDENT_SCHEDULE
                        + " WHERE ss.student_id = ? AND ss.status <> N'active'"
                        + " AND NOT (ss.status = N'dropped' AND ss.end_date > ?)"
                        + " ORDER BY ss.end_date DESC, ss.id DESC")
                .params(studentId, SchedulingDb.date(today))
                .query(StudentScheduleService::mapStudentSchedule)
                .list();
    }

    public String exportRosterCsv(DataSource ds, long sectionId, LocalDate asOfDate) {
        return exportRosterCsv(sectionRoster(ds, sectionId, asOfDate));
    }

    /**
     * Exports a section roster to RFC-4180 CSV ({@code CRLF} line endings) with spreadsheet formula-injection
     * neutralization ({@code =}, {@code +}, {@code -}, {@code @}, or a leading tab or carriage return, prefixed
     * with {@code '}). The download route adds the UTF-8 byte-order mark; this string has none.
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
        // A bare leading tab or carriage return is neutralized too: spreadsheets strip it and may then read
        // whatever follows as a formula.
        if (first == '=' || first == '+' || first == '-' || first == '@' || first == '\t' || first == '\r') {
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

    /**
     * Runs {@code work} under the student's app lock. Row locks taken inside (the section's {@code UPDLOCK},
     * seat inserts) wait at most as long as the app lock does ({@code SET LOCK_TIMEOUT}); a timeout reads as
     * the "try again" problem. The session setting is put back before the connection returns to the pool.
     */
    private <T> ServiceResult<T> locked(DataSource ds, long studentId, Function<JdbcClient, ServiceResult<T>> work) {
        try {
            return locks.withTransactionLock(ds, lockKey(studentId), LOCK_TIMEOUT_SECONDS, jdbc -> {
                jdbc.sql("SET LOCK_TIMEOUT " + (LOCK_TIMEOUT_SECONDS * 1000)).update();
                try {
                    return work.apply(jdbc);
                } finally {
                    jdbc.sql("SET LOCK_TIMEOUT -1").update();
                }
            });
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

    /**
     * The most seats held in {@code sectionId} on any single day from {@code startDate} to {@code endDate}
     * (open-ended when null). The count only rises on days a seat starts, so the peak is the largest of the
     * counts on {@code startDate} and on each later seat start inside the range.
     */
    private static long peakSeatsHeld(JdbcClient jdbc, long sectionId, LocalDate startDate, LocalDate endDate) {
        Object start = SchedulingDb.date(startDate);
        Object end = SchedulingDb.date(endDate);
        return jdbc.sql("""
                SELECT COALESCE(MAX(t.held), 0) FROM (
                    SELECT (SELECT COUNT(*) FROM dbo.student_schedules x
                            WHERE x.section_id = ? AND x.status IN (N'active', N'dropped')
                              AND x.start_date <= p.d AND (x.end_date IS NULL
                                  OR (x.status = N'dropped' AND x.end_date > p.d)
                                  OR (x.status <> N'dropped' AND x.end_date >= p.d))) AS held
                    FROM (
                        SELECT CAST(? AS DATE) AS d
                        UNION
                        SELECT y.start_date FROM dbo.student_schedules y
                        WHERE y.section_id = ? AND y.status IN (N'active', N'dropped')
                          AND y.start_date > ? AND (CAST(? AS DATE) IS NULL OR y.start_date <= ?)
                    ) p
                ) t
                """)
                .params(sectionId, start, sectionId, start, end, end)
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
