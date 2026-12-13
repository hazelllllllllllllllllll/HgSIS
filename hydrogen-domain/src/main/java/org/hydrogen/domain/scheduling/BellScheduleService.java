package org.hydrogen.domain.scheduling;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import javax.sql.DataSource;
import org.hydrogen.domain.enrollment.Problem;
import org.hydrogen.domain.enrollment.ServiceResult;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Manages bell schedules, bell periods, and the rotation day calendar, and resolves whether a school is in
 * session on a given calendar date along with its rotation {@code day_code} and active bell periods.
 */
public final class BellScheduleService {

    public static final Set<String> SCHEDULE_KINDS = Set.of(
            "regular", "half_day", "late_start", "early_release", "assembly", "testing", "other");

    public ServiceResult<Long> createSchedule(DataSource ds, BellScheduleInput input) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(input, "input");
        JdbcClient jdbc = JdbcClient.create(ds);
        List<Problem> problems = new ArrayList<>();
        String name = SchedulingDb.clean(input.name());
        String kind = input.scheduleKind() == null || input.scheduleKind().isBlank()
                ? "regular"
                : input.scheduleKind().trim();
        if (name == null) {
            problems.add(Problem.of("name", "Enter a name for the bell schedule."));
        } else if (name.length() > 100) {
            problems.add(Problem.of("name", "Bell schedule name can be at most 100 characters."));
        }
        if (!SCHEDULE_KINDS.contains(kind)) {
            problems.add(Problem.of("scheduleKind", "Choose a valid bell schedule kind."));
        }
        if (!exists(jdbc, "SELECT COUNT(*) FROM dbo.schools WHERE id = ?", input.schoolId())) {
            problems.add(Problem.of("schoolId", "That school was not found."));
        }
        if (!exists(jdbc, "SELECT COUNT(*) FROM dbo.school_years WHERE id = ?", input.schoolYearId())) {
            problems.add(Problem.of("schoolYearId", "That school year was not found."));
        }
        if (!problems.isEmpty()) {
            return ServiceResult.failed(problems);
        }
        try {
            long id = SchedulingDb.inTransaction(ds, () -> {
                if (input.isDefault()) {
                    jdbc.sql("""
                            UPDATE dbo.bell_schedules
                            SET is_default = 0, updated_at = SYSUTCDATETIME()
                            WHERE school_id = ? AND school_year_id = ? AND is_default = 1 AND active = 1
                            """).params(input.schoolId(), input.schoolYearId()).update();
                }
                return SchedulingDb.insertId(jdbc, """
                        INSERT INTO dbo.bell_schedules (school_id, school_year_id, name, schedule_kind, is_default, active)
                        VALUES (?, ?, ?, ?, ?, 1)
                        """, input.schoolId(), input.schoolYearId(), name, kind, input.isDefault());
            });
            return ServiceResult.ok(id);
        } catch (RuntimeException e) {
            Problem p = SchedulingDb.asProblem(e);
            if (p != null) {
                return ServiceResult.failed(List.of(p));
            }
            throw e;
        }
    }

    public ServiceResult<Void> updateSchedule(
            DataSource ds, long scheduleId, String name, String scheduleKind, boolean isDefault, boolean active) {
        Objects.requireNonNull(ds, "ds");
        JdbcClient jdbc = JdbcClient.create(ds);
        Optional<BellSchedule> existing = findSchedule(ds, scheduleId);
        if (existing.isEmpty()) {
            return ServiceResult.failed("scheduleId", "That bell schedule was not found.");
        }
        String cleanName = SchedulingDb.clean(name);
        String kind = scheduleKind == null || scheduleKind.isBlank() ? existing.get().scheduleKind() : scheduleKind.trim();
        List<Problem> problems = new ArrayList<>();
        if (cleanName == null || cleanName.length() > 100) {
            problems.add(Problem.of("name", "Enter a bell schedule name of 1 to 100 characters."));
        }
        if (!SCHEDULE_KINDS.contains(kind)) {
            problems.add(Problem.of("scheduleKind", "Choose a valid bell schedule kind."));
        }
        if (!problems.isEmpty()) {
            return ServiceResult.failed(problems);
        }
        try {
            SchedulingDb.inTransaction(ds, () -> {
                if (isDefault && active) {
                    jdbc.sql("""
                            UPDATE dbo.bell_schedules
                            SET is_default = 0, updated_at = SYSUTCDATETIME()
                            WHERE school_id = ? AND school_year_id = ? AND is_default = 1 AND active = 1 AND id <> ?
                            """).params(existing.get().schoolId(), existing.get().schoolYearId(), scheduleId).update();
                }
                jdbc.sql("""
                        UPDATE dbo.bell_schedules
                        SET name = ?, schedule_kind = ?, is_default = ?, active = ?, updated_at = SYSUTCDATETIME()
                        WHERE id = ?
                        """).params(cleanName, kind, isDefault, active, scheduleId).update();
                return null;
            });
            return ServiceResult.ok(null);
        } catch (RuntimeException e) {
            Problem p = SchedulingDb.asProblem(e);
            if (p != null) {
                return ServiceResult.failed(List.of(p));
            }
            throw e;
        }
    }

    public Optional<BellSchedule> findSchedule(DataSource ds, long scheduleId) {
        return JdbcClient.create(ds)
                .sql("""
                        SELECT id, school_id, school_year_id, name, schedule_kind, is_default, active
                        FROM dbo.bell_schedules WHERE id = ?
                        """)
                .param(scheduleId)
                .query(BellScheduleService::mapSchedule)
                .optional();
    }

    public List<BellSchedule> listSchedules(DataSource ds, long schoolId, Long schoolYearId) {
        JdbcClient jdbc = JdbcClient.create(ds);
        if (schoolYearId == null) {
            return jdbc.sql("""
                    SELECT id, school_id, school_year_id, name, schedule_kind, is_default, active
                    FROM dbo.bell_schedules WHERE school_id = ? ORDER BY is_default DESC, name, id
                    """).param(schoolId).query(BellScheduleService::mapSchedule).list();
        }
        return jdbc.sql("""
                SELECT id, school_id, school_year_id, name, schedule_kind, is_default, active
                FROM dbo.bell_schedules WHERE school_id = ? AND school_year_id = ?
                ORDER BY is_default DESC, name, id
                """).params(schoolId, schoolYearId).query(BellScheduleService::mapSchedule).list();
    }

    public ServiceResult<Long> createPeriod(DataSource ds, BellPeriodInput input) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(input, "input");
        JdbcClient jdbc = JdbcClient.create(ds);
        List<Problem> problems = validatePeriod(jdbc, input);
        if (!problems.isEmpty()) {
            return ServiceResult.failed(problems);
        }
        try {
            long id = SchedulingDb.insertId(jdbc, """
                    INSERT INTO dbo.bell_periods
                        (bell_schedule_id, period_number, code, name, starts_at, ends_at,
                         instructional_minutes, is_homeroom, is_attendance_period, sort_order)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                    """,
                    input.bellScheduleId(),
                    input.periodNumber(),
                    input.code().trim(),
                    input.name().trim(),
                    SchedulingDb.time(input.startsAt()),
                    SchedulingDb.time(input.endsAt()),
                    input.instructionalMinutes(),
                    input.homeroom(),
                    input.attendancePeriod(),
                    input.sortOrder());
            return ServiceResult.ok(id);
        } catch (RuntimeException e) {
            Problem p = SchedulingDb.asProblem(e);
            if (p != null) {
                return ServiceResult.failed(List.of(p));
            }
            throw e;
        }
    }

    public ServiceResult<Void> updatePeriod(DataSource ds, long periodId, BellPeriodInput input) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(input, "input");
        JdbcClient jdbc = JdbcClient.create(ds);
        if (findPeriod(ds, periodId).isEmpty()) {
            return ServiceResult.failed("periodId", "That bell period was not found.");
        }
        List<Problem> problems = validatePeriod(jdbc, input);
        if (!problems.isEmpty()) {
            return ServiceResult.failed(problems);
        }
        try {
            jdbc.sql("""
                    UPDATE dbo.bell_periods
                    SET period_number = ?, code = ?, name = ?, starts_at = ?, ends_at = ?,
                        instructional_minutes = ?, is_homeroom = ?, is_attendance_period = ?, sort_order = ?,
                        updated_at = SYSUTCDATETIME()
                    WHERE id = ?
                    """)
                    .params(input.periodNumber(), input.code().trim(), input.name().trim(),
                            SchedulingDb.time(input.startsAt()), SchedulingDb.time(input.endsAt()),
                            input.instructionalMinutes(), input.homeroom(), input.attendancePeriod(),
                            input.sortOrder(), periodId)
                    .update();
            return ServiceResult.ok(null);
        } catch (RuntimeException e) {
            Problem p = SchedulingDb.asProblem(e);
            if (p != null) {
                return ServiceResult.failed(List.of(p));
            }
            throw e;
        }
    }

    public ServiceResult<Void> deletePeriod(DataSource ds, long periodId) {
        JdbcClient jdbc = JdbcClient.create(ds);
        if (exists(jdbc, "SELECT COUNT(*) FROM dbo.sections WHERE bell_period_id = ?", periodId)) {
            return ServiceResult.failed("periodId", "Cannot delete a bell period that sections still use.");
        }
        int deleted = jdbc.sql("DELETE FROM dbo.bell_periods WHERE id = ?").param(periodId).update();
        return deleted > 0
                ? ServiceResult.ok(null)
                : ServiceResult.failed("periodId", "That bell period was not found.");
    }

    public Optional<BellPeriod> findPeriod(DataSource ds, long periodId) {
        return JdbcClient.create(ds)
                .sql("""
                        SELECT id, bell_schedule_id, period_number, code, name, starts_at, ends_at,
                               instructional_minutes, is_homeroom, is_attendance_period, sort_order
                        FROM dbo.bell_periods WHERE id = ?
                        """)
                .param(periodId)
                .query(BellScheduleService::mapPeriod)
                .optional();
    }

    public List<BellPeriod> listPeriods(DataSource ds, long bellScheduleId) {
        return listPeriods(JdbcClient.create(ds), bellScheduleId);
    }

    private static List<BellPeriod> listPeriods(JdbcClient jdbc, long bellScheduleId) {
        return jdbc.sql("""
                SELECT id, bell_schedule_id, period_number, code, name, starts_at, ends_at,
                       instructional_minutes, is_homeroom, is_attendance_period, sort_order
                FROM dbo.bell_periods
                WHERE bell_schedule_id = ?
                ORDER BY sort_order ASC, period_number ASC, id ASC
                """)
                .param(bellScheduleId)
                .query(BellScheduleService::mapPeriod)
                .list();
    }

    /** Active bell periods across a school's active bell schedules (default schedule first). */
    public List<BellPeriod> listSchoolPeriods(DataSource ds, Long schoolId, Long schoolYearId) {
        StringBuilder sql = new StringBuilder("""
                SELECT bp.id, bp.bell_schedule_id, bp.period_number, bp.code, bp.name, bp.starts_at, bp.ends_at,
                       bp.instructional_minutes, bp.is_homeroom, bp.is_attendance_period, bp.sort_order
                FROM dbo.bell_periods bp
                JOIN dbo.bell_schedules bs ON bs.id = bp.bell_schedule_id
                WHERE bs.active = 1
                """);
        List<Object> params = new ArrayList<>();
        if (schoolId != null) {
            sql.append(" AND bs.school_id = ?");
            params.add(schoolId);
        }
        if (schoolYearId != null) {
            sql.append(" AND bs.school_year_id = ?");
            params.add(schoolYearId);
        }
        sql.append(" ORDER BY bs.is_default DESC, bp.sort_order ASC, bp.period_number ASC, bp.id ASC");
        return JdbcClient.create(ds).sql(sql.toString()).params(params).query(BellScheduleService::mapPeriod).list();
    }

    public ServiceResult<Long> upsertRotationDay(DataSource ds, RotationDayInput input) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(input, "input");
        JdbcClient jdbc = JdbcClient.create(ds);
        List<Problem> problems = new ArrayList<>();
        if (input.calendarDate() == null) {
            problems.add(Problem.of("calendarDate", "Enter the calendar date."));
        }
        if (!exists(jdbc, "SELECT COUNT(*) FROM dbo.schools WHERE id = ?", input.schoolId())) {
            problems.add(Problem.of("schoolId", "That school was not found."));
        }
        if (!exists(jdbc, "SELECT COUNT(*) FROM dbo.school_years WHERE id = ?", input.schoolYearId())) {
            problems.add(Problem.of("schoolYearId", "That school year was not found."));
        }
        if (input.bellScheduleId() != null
                && !exists(jdbc, "SELECT COUNT(*) FROM dbo.bell_schedules WHERE id = ? AND school_id = ?",
                        input.bellScheduleId(), input.schoolId())) {
            problems.add(Problem.of("bellScheduleId", "That bell schedule does not belong to the chosen school."));
        }
        String dayCode = SchedulingDb.cleanUpper(input.dayCode());
        if (dayCode != null && dayCode.length() > 16) {
            problems.add(Problem.of("dayCode", "Rotation day code can be at most 16 characters."));
        }
        String note = SchedulingDb.clean(input.note());
        if (note != null && note.length() > 200) {
            problems.add(Problem.of("note", "Note can be at most 200 characters."));
        }
        if (!problems.isEmpty()) {
            return ServiceResult.failed(problems);
        }
        long id = SchedulingDb.inTransaction(ds, () -> {
            Optional<Long> existingId = jdbc.sql("""
                    SELECT id FROM dbo.rotation_days WHERE school_id = ? AND calendar_date = ?
                    """).params(input.schoolId(), SchedulingDb.date(input.calendarDate())).query(Long.class).optional();
            if (existingId.isPresent()) {
                jdbc.sql("""
                        UPDATE dbo.rotation_days
                        SET school_year_id = ?, in_session = ?, day_code = ?, bell_schedule_id = ?, note = ?,
                            updated_at = SYSUTCDATETIME()
                        WHERE id = ?
                        """)
                        .params(input.schoolYearId(), input.inSession(), SchedulingDb.text(dayCode),
                                SchedulingDb.bigint(input.bellScheduleId()), SchedulingDb.text(note), existingId.get())
                        .update();
                return existingId.get();
            }
            return SchedulingDb.insertId(jdbc, """
                    INSERT INTO dbo.rotation_days
                        (school_id, school_year_id, calendar_date, in_session, day_code, bell_schedule_id, note)
                    VALUES (?, ?, ?, ?, ?, ?, ?)
                    """,
                    input.schoolId(), input.schoolYearId(), SchedulingDb.date(input.calendarDate()),
                    input.inSession(), SchedulingDb.text(dayCode), SchedulingDb.bigint(input.bellScheduleId()),
                    SchedulingDb.text(note));
        });
        return ServiceResult.ok(id);
    }

    public Optional<RotationDay> findRotationDay(DataSource ds, long schoolId, LocalDate date) {
        return JdbcClient.create(ds)
                .sql("""
                        SELECT id, school_id, school_year_id, calendar_date, in_session, day_code, bell_schedule_id, note
                        FROM dbo.rotation_days
                        WHERE school_id = ? AND calendar_date = ?
                        """)
                .params(schoolId, SchedulingDb.date(date))
                .query(BellScheduleService::mapRotationDay)
                .optional();
    }

    public List<RotationDay> listRotationDays(DataSource ds, long schoolId, LocalDate fromDate, LocalDate toDate) {
        return JdbcClient.create(ds)
                .sql("""
                        SELECT id, school_id, school_year_id, calendar_date, in_session, day_code, bell_schedule_id, note
                        FROM dbo.rotation_days
                        WHERE school_id = ? AND calendar_date >= ? AND calendar_date <= ?
                        ORDER BY calendar_date ASC
                        """)
                .params(schoolId, SchedulingDb.date(fromDate), SchedulingDb.date(toDate))
                .query(BellScheduleService::mapRotationDay)
                .list();
    }

    public ServiceResult<Void> deleteRotationDay(DataSource ds, long schoolId, LocalDate date) {
        int deleted = JdbcClient.create(ds)
                .sql("DELETE FROM dbo.rotation_days WHERE school_id = ? AND calendar_date = ?")
                .params(schoolId, SchedulingDb.date(date))
                .update();
        return deleted > 0
                ? ServiceResult.ok(null)
                : ServiceResult.failed("calendarDate", "No rotation day entry was found for that date.");
    }

    /**
     * Resolves whether {@code schoolId} is in session on {@code date}, its rotation {@code day_code}
     * ({@code A}/{@code B}/etc.), and the active bell schedule periods running that day.
     */
    public ResolvedSchoolDay resolveDay(DataSource ds, long schoolId, LocalDate date) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(date, "date");
        JdbcClient jdbc = JdbcClient.create(ds);
        Optional<RotationDay> rotationOpt = findRotationDay(ds, schoolId, date);
        if (rotationOpt.isEmpty()) {
            return new ResolvedSchoolDay(schoolId, date, false, null, null, null, List.of(), null);
        }
        RotationDay rotation = rotationOpt.get();
        if (!rotation.inSession()) {
            return new ResolvedSchoolDay(schoolId, date, false, rotation.dayCode(), null, null, List.of(), rotation.note());
        }
        Optional<BellSchedule> resolvedSchedule;
        if (rotation.bellScheduleId() != null) {
            resolvedSchedule = jdbc.sql("""
                    SELECT id, school_id, school_year_id, name, schedule_kind, is_default, active
                    FROM dbo.bell_schedules
                    WHERE id = ? AND active = 1
                    """).param(rotation.bellScheduleId()).query(BellScheduleService::mapSchedule).optional();
        } else {
            resolvedSchedule = jdbc.sql("""
                    SELECT TOP (1) id, school_id, school_year_id, name, schedule_kind, is_default, active
                    FROM dbo.bell_schedules
                    WHERE school_id = ? AND school_year_id = ? AND active = 1
                    ORDER BY is_default DESC, id ASC
                    """).params(schoolId, rotation.schoolYearId()).query(BellScheduleService::mapSchedule).optional();
        }
        if (resolvedSchedule.isEmpty()) {
            return new ResolvedSchoolDay(schoolId, date, true, rotation.dayCode(), null, null, List.of(), rotation.note());
        }
        BellSchedule sched = resolvedSchedule.get();
        List<BellPeriod> periods = listPeriods(jdbc, sched.id());
        return new ResolvedSchoolDay(
                schoolId, date, true, rotation.dayCode(), sched.id(), sched.name(), periods, rotation.note());
    }

    private static List<Problem> validatePeriod(JdbcClient jdbc, BellPeriodInput input) {
        List<Problem> problems = new ArrayList<>();
        if (!exists(jdbc, "SELECT COUNT(*) FROM dbo.bell_schedules WHERE id = ?", input.bellScheduleId())) {
            problems.add(Problem.of("bellScheduleId", "That bell schedule was not found."));
        }
        String code = SchedulingDb.clean(input.code());
        String name = SchedulingDb.clean(input.name());
        if (code == null || code.length() > 20) {
            problems.add(Problem.of("code", "Enter a period code of 1 to 20 characters."));
        }
        if (name == null || name.length() > 64) {
            problems.add(Problem.of("name", "Enter a period name of 1 to 64 characters."));
        }
        if (input.startsAt() == null || input.endsAt() == null) {
            problems.add(Problem.of("startsAt", "Enter both the start and end times for the period."));
        } else if (!input.endsAt().isAfter(input.startsAt())) {
            problems.add(Problem.of("endsAt", "The period end time must be after its start time."));
        }
        if (input.instructionalMinutes() < 0 || input.instructionalMinutes() > 1440) {
            problems.add(Problem.of("instructionalMinutes", "Instructional minutes must be between 0 and 1440."));
        }
        return problems;
    }

    private static boolean exists(JdbcClient jdbc, String countSql, Object... params) {
        return jdbc.sql(countSql).params(params).query(Long.class).single() > 0;
    }

    private static BellSchedule mapSchedule(ResultSet rs, int n) throws SQLException {
        return new BellSchedule(
                rs.getLong("id"),
                rs.getLong("school_id"),
                rs.getLong("school_year_id"),
                rs.getString("name"),
                rs.getString("schedule_kind"),
                rs.getBoolean("is_default"),
                rs.getBoolean("active"));
    }

    private static BellPeriod mapPeriod(ResultSet rs, int n) throws SQLException {
        return new BellPeriod(
                rs.getLong("id"),
                rs.getLong("bell_schedule_id"),
                rs.getInt("period_number"),
                rs.getString("code"),
                rs.getString("name"),
                rs.getObject("starts_at", LocalTime.class),
                rs.getObject("ends_at", LocalTime.class),
                rs.getInt("instructional_minutes"),
                rs.getBoolean("is_homeroom"),
                rs.getBoolean("is_attendance_period"),
                rs.getInt("sort_order"));
    }

    private static RotationDay mapRotationDay(ResultSet rs, int n) throws SQLException {
        long bs = rs.getLong("bell_schedule_id");
        Long bellScheduleId = rs.wasNull() ? null : bs;
        return new RotationDay(
                rs.getLong("id"),
                rs.getLong("school_id"),
                rs.getLong("school_year_id"),
                rs.getObject("calendar_date", LocalDate.class),
                rs.getBoolean("in_session"),
                rs.getString("day_code"),
                bellScheduleId,
                rs.getString("note"));
    }
}
