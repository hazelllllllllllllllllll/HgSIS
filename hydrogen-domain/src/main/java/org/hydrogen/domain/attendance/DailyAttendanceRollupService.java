package org.hydrogen.domain.attendance;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Connection;
import java.sql.Date;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import javax.sql.DataSource;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Cross-campus instructional-minutes daily attendance rollup.
 *
 * <p>Executes in 2 batched SQL round-trips per student batch (1 multi-resultset read + 1 set-based
 * {@code MERGE} via {@code OPENJSON}), zero N+1 queries:
 * <ol>
 *   <li>Inspects every active scheduled section across BOTH the student's home school and any host school
 *       ({@code COALESCE(s.host_school_id, s.school_id)}) that is in session on {@code attendance_date},
 *       respecting {@code rotation_days.in_session}, {@code rotation_days.day_code}, alternate bell schedules,
 *       and {@code calendar_days}.</li>
 *   <li>Weights each in-session scheduled section by {@code bell_periods.instructional_minutes}
 *       (defaulting to {@value #DEFAULT_PERIOD_MINUTES} minutes when no bell period is assigned).</li>
 *   <li>Sums {@code minutes_scheduled} and {@code minutes_present} from {@code dbo.attendance_records} where
 *       {@code attendance_codes.counts_as_present = 1} (using explicit {@code minutes_present} when set, else
 *       the period's instructional minutes; unmarked scheduled periods contribute {@code 0} present minutes while
 *       remaining in {@code minutes_scheduled} until marked). This differs from l24's {@code rollup.rb}, which
 *       divides by recorded periods only: here a day that is only partly marked reads low (often
 *       {@code absent_unexcused}) until the remaining periods are taken, and the nightly reconciliation settles
 *       it. An unmarked period never counts as excused.</li>
 *   <li>Computes {@code attendance_ratio} as an exact {@link BigDecimal} ({@code scale = 4, HALF_UP}) and
 *       classifies {@code daily_status}: {@code not_in_session} if {@code minutes_scheduled == 0},
 *       {@code present} if {@code ratio >= 0.75}, {@code half_day_present} if {@code ratio >= 0.25}, else
 *       {@code absent_excused} if all non-present scheduled periods are excused absences, else
 *       {@code absent_unexcused}.</li>
 *   <li>Upserts ONE {@code dbo.daily_attendances} row at the student's home school (open primary enrollment's
 *       {@code school_id}, falling back to {@code students.school_id}), preserving any existing
 *       {@code clerk_override = 1} row without overwriting it.</li>
 * </ol>
 */
public class DailyAttendanceRollupService {

    public static final int DEFAULT_PERIOD_MINUTES = 50;
    public static final BigDecimal PRESENT_THRESHOLD = new BigDecimal("0.7500");
    public static final BigDecimal HALF_DAY_THRESHOLD = new BigDecimal("0.2500");
    private static final int DISTRICT_BATCH_SIZE = 500;

    /** One computed or persisted daily attendance summary row. */
    public record DailyAttendanceSummary(
            long studentId,
            long homeSchoolId,
            LocalDate attendanceDate,
            String dailyStatus,
            int minutesPresent,
            int minutesScheduled,
            BigDecimal attendanceRatio,
            boolean clerkOverride,
            String overrideCode) {}

    private record ScheduledSlot(long studentId, long sectionId, int minutes) {}

    private record PeriodMark(int minutesPresentOrNegative, boolean countsAsPresent, String category) {}

    private record CalendarDayInfo(String dayType, String rotation) {}

    private record RawSectionRow(
            long studentId,
            long sectionId,
            long effectiveSchoolId,
            String sectionRotation,
            boolean hasBellPeriod,
            Integer baseMinutes,
            boolean baseAttendancePeriod,
            boolean hasRotationDay,
            boolean rdInSession,
            String rdDayCode,
            boolean hasOverrideSchedule,
            boolean hasOverridePeriod,
            int overrideMinutes,
            boolean overrideAttendancePeriod) {}

    private record RollupRowJson(
            long studentId,
            long homeSchoolId,
            String dailyStatus,
            int minutesPresent,
            int minutesScheduled,
            BigDecimal attendanceRatio) {}

    private static final String BATCH_READ_ROLLUP_INPUTS = """
            SET NOCOUNT ON;
            DECLARE @ids TABLE (student_id BIGINT NOT NULL PRIMARY KEY);
            INSERT INTO @ids (student_id)
            SELECT DISTINCT CAST([value] AS BIGINT) FROM OPENJSON(?);

            SELECT st.id AS student_id,
                   COALESCE(e.school_id, st.school_id) AS home_school_id
            FROM @ids ids
            JOIN dbo.students st ON st.id = ids.student_id
            OUTER APPLY (
                SELECT TOP (1) pe.school_id
                FROM dbo.enrollments pe
                WHERE pe.student_id = st.id
                  AND pe.is_primary = 1
                  AND pe.end_date IS NULL
                ORDER BY pe.start_date DESC, pe.id DESC
            ) e;

            SELECT ss.student_id,
                   s.id AS section_id,
                   COALESCE(s.host_school_id, s.school_id) AS effective_school_id,
                   s.rotation_day_code,
                   s.bell_period_id,
                   bp.instructional_minutes AS base_minutes,
                   bp.is_attendance_period AS base_attendance_period,
                   rd.id AS rotation_day_id,
                   rd.in_session AS rd_in_session,
                   rd.day_code AS rd_day_code,
                   rd.bell_schedule_id AS rd_bell_schedule_id,
                   rbp.id AS override_period_id,
                   rbp.instructional_minutes AS override_minutes,
                   rbp.is_attendance_period AS override_attendance_period
            FROM @ids ids
            JOIN dbo.student_schedules ss ON ss.student_id = ids.student_id
            JOIN dbo.sections s ON s.id = ss.section_id
            LEFT JOIN dbo.terms t ON t.id = s.term_id
            LEFT JOIN dbo.bell_periods bp ON bp.id = s.bell_period_id
            LEFT JOIN dbo.rotation_days rd
              ON rd.school_id = COALESCE(s.host_school_id, s.school_id)
             AND rd.calendar_date = ?
            LEFT JOIN dbo.bell_periods rbp
              ON rd.bell_schedule_id IS NOT NULL
             AND bp.id IS NOT NULL
             AND rbp.bell_schedule_id = rd.bell_schedule_id
             AND rbp.code = bp.code
            WHERE ss.status = N'active'
              AND ss.start_date <= ?
              AND (ss.end_date IS NULL OR ss.end_date >= ?)
              AND s.active = 1
              AND s.takes_attendance = 1
              AND (s.term_id IS NULL OR (t.starts_on <= ? AND t.ends_on >= ?));

            SELECT school_id, day_type, rotation
            FROM dbo.calendar_days
            WHERE calendar_date = ?;

            SELECT ar.student_id,
                   ar.section_id,
                   ar.minutes_present,
                   ac.counts_as_present,
                   ac.category
            FROM @ids ids
            JOIN dbo.attendance_records ar ON ar.student_id = ids.student_id
            JOIN dbo.attendance_codes ac ON ac.id = ar.attendance_code_id
            WHERE ar.attendance_date = ?;
            """;

    private static final String MERGE_DAILY_ATTENDANCES = """
            SET NOCOUNT ON;
            MERGE dbo.daily_attendances WITH (HOLDLOCK) AS target
            USING (
                SELECT student_id, home_school_id, daily_status, minutes_present, minutes_scheduled, attendance_ratio
                FROM OPENJSON(?) WITH (
                    student_id BIGINT '$.studentId',
                    home_school_id BIGINT '$.homeSchoolId',
                    daily_status NVARCHAR(24) '$.dailyStatus',
                    minutes_present INT '$.minutesPresent',
                    minutes_scheduled INT '$.minutesScheduled',
                    attendance_ratio DECIMAL(5,4) '$.attendanceRatio'
                )
            ) AS src
               ON target.student_id = src.student_id
              AND target.attendance_date = ?
            WHEN MATCHED AND target.clerk_override = 0
                         AND (target.home_school_id <> src.home_school_id
                           OR target.daily_status <> src.daily_status
                           OR target.minutes_present <> src.minutes_present
                           OR target.minutes_scheduled <> src.minutes_scheduled
                           OR target.attendance_ratio <> src.attendance_ratio) THEN
                UPDATE SET
                    home_school_id = src.home_school_id,
                    daily_status = src.daily_status,
                    minutes_present = src.minutes_present,
                    minutes_scheduled = src.minutes_scheduled,
                    attendance_ratio = src.attendance_ratio,
                    computed_at = SYSUTCDATETIME(),
                    updated_at = SYSUTCDATETIME()
            WHEN NOT MATCHED THEN
                INSERT (student_id, home_school_id, attendance_date, daily_status, minutes_present,
                        minutes_scheduled, attendance_ratio, clerk_override, computed_at, updated_at)
                VALUES (src.student_id, src.home_school_id, ?, src.daily_status, src.minutes_present,
                        src.minutes_scheduled, src.attendance_ratio, 0, SYSUTCDATETIME(), SYSUTCDATETIME());
            """;

    /** Recomputes and upserts the daily rollup for one student on {@code attendanceDate}. */
    public Optional<DailyAttendanceSummary> recomputeForStudent(
            DataSource ds, Long actorUserId, long studentId, LocalDate attendanceDate) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(attendanceDate, "attendanceDate");
        int count = recomputeForStudents(ds, actorUserId, attendanceDate, List.of(studentId));
        if (count == 0) {
            return Optional.empty();
        }
        return findDailyAttendance(ds, studentId, attendanceDate);
    }

    /** Recomputes and upserts daily rollups for a batch of students inside an audited transaction. */
    public int recomputeForStudents(
            DataSource ds, Long actorUserId, LocalDate attendanceDate, Collection<Long> studentIds) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(attendanceDate, "attendanceDate");
        if (studentIds == null || studentIds.isEmpty()) {
            return 0;
        }
        return AttendanceDb.auditedInTransaction(
                ds, actorUserId, connection -> recomputeInTransaction(connection, attendanceDate, studentIds));
    }

    /**
     * Reconciles daily rollups across the entire district for {@code attendanceDate}: every student with
     * an active schedule or any attendance mark on that date.
     */
    public int recomputeDistrictForDate(DataSource ds, Long actorUserId, LocalDate attendanceDate) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(attendanceDate, "attendanceDate");
        Date sqlDate = Date.valueOf(attendanceDate);
        List<Long> allStudentIds = JdbcClient.create(ds)
                .sql("""
                        SELECT DISTINCT student_id
                        FROM (
                            SELECT ss.student_id
                            FROM dbo.student_schedules ss
                            JOIN dbo.sections s ON s.id = ss.section_id
                            WHERE ss.status = N'active'
                              AND ss.start_date <= ?
                              AND (ss.end_date IS NULL OR ss.end_date >= ?)
                              AND s.active = 1
                              AND s.takes_attendance = 1
                            UNION
                            SELECT ar.student_id
                            FROM dbo.attendance_records ar
                            WHERE ar.attendance_date = ?
                        ) AS affected
                        ORDER BY student_id
                        """)
                .params(sqlDate, sqlDate, sqlDate)
                .query(Long.class)
                .list();
        int total = 0;
        for (int i = 0; i < allStudentIds.size(); i += DISTRICT_BATCH_SIZE) {
            List<Long> chunk = allStudentIds.subList(i, Math.min(allStudentIds.size(), i + DISTRICT_BATCH_SIZE));
            total += recomputeForStudents(ds, actorUserId, attendanceDate, chunk);
        }
        return total;
    }

    public Optional<DailyAttendanceSummary> findDailyAttendance(
            DataSource ds, long studentId, LocalDate attendanceDate) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(attendanceDate, "attendanceDate");
        return JdbcClient.create(ds)
                .sql("""
                        SELECT da.student_id, da.home_school_id, da.attendance_date, da.daily_status,
                               da.minutes_present, da.minutes_scheduled, da.attendance_ratio,
                               da.clerk_override, oc.code AS override_code
                        FROM dbo.daily_attendances da
                        LEFT JOIN dbo.attendance_codes oc ON oc.id = da.override_code_id
                        WHERE da.student_id = ? AND da.attendance_date = ?
                        """)
                .params(studentId, Date.valueOf(attendanceDate))
                .query((rs, n) -> new DailyAttendanceSummary(
                        rs.getLong("student_id"),
                        rs.getLong("home_school_id"),
                        rs.getDate("attendance_date").toLocalDate(),
                        rs.getString("daily_status"),
                        rs.getInt("minutes_present"),
                        rs.getInt("minutes_scheduled"),
                        rs.getBigDecimal("attendance_ratio"),
                        rs.getBoolean("clerk_override"),
                        rs.getString("override_code")))
                .optional();
    }

    /**
     * Runs batched rollup computation and single-statement {@code MERGE} on an already-open transactional
     * connection in 2 total SQL round-trips (1 multi-resultset read + 1 {@code MERGE}).
     */
    int recomputeInTransaction(Connection connection, LocalDate attendanceDate, Collection<Long> rawStudentIds)
            throws SQLException {
        Set<Long> uniqueIds = new LinkedHashSet<>();
        for (Long id : rawStudentIds) {
            if (id != null && id > 0) {
                uniqueIds.add(id);
            }
        }
        if (uniqueIds.isEmpty()) {
            return 0;
        }
        String idsJson = AttendanceDb.JSON.writeValueAsString(uniqueIds);
        Date sqlDate = Date.valueOf(attendanceDate);
        boolean weekend = isWeekend(attendanceDate);

        Map<Long, Long> homeSchools = new LinkedHashMap<>();
        List<RawSectionRow> rawSections = new ArrayList<>();
        Map<Long, CalendarDayInfo> schoolCalDays = new HashMap<>();
        CalendarDayInfo districtCalDay = null;
        Map<Long, Map<Long, PeriodMark>> marksByStudent = new HashMap<>();

        // Trip 1: Read home schools, scheduled sections, calendar_days, and period marks in ONE batch.
        try (PreparedStatement ps = connection.prepareStatement(BATCH_READ_ROLLUP_INPUTS)) {
            ps.setString(1, idsJson);
            ps.setDate(2, sqlDate);
            ps.setDate(3, sqlDate);
            ps.setDate(4, sqlDate);
            ps.setDate(5, sqlDate);
            ps.setDate(6, sqlDate);
            ps.setDate(7, sqlDate);
            ps.setDate(8, sqlDate);

            // RS 1: home schools
            boolean hasRs = advanceToNextResultSet(ps, ps.execute());
            if (hasRs) {
                try (ResultSet rs = ps.getResultSet()) {
                    while (rs.next()) {
                        homeSchools.putIfAbsent(rs.getLong("student_id"), rs.getLong("home_school_id"));
                    }
                }
            }
            // RS 2: scheduled sections
            if (advanceToNextResultSet(ps, ps.getMoreResults())) {
                try (ResultSet rs = ps.getResultSet()) {
                    while (rs.next()) {
                        rs.getLong("bell_period_id");
                        boolean hasBellPeriod = !rs.wasNull();
                        int baseMins = rs.getInt("base_minutes");
                        Integer baseMinutes = rs.wasNull() ? null : baseMins;
                        boolean baseAtt = !hasBellPeriod || rs.getBoolean("base_attendance_period");
                        rs.getLong("rotation_day_id");
                        boolean hasRd = !rs.wasNull();
                        boolean rdInSession = hasRd && rs.getBoolean("rd_in_session");
                        String rdDayCode = hasRd ? AttendanceDb.clean(rs.getString("rd_day_code")) : null;
                        rs.getLong("rd_bell_schedule_id");
                        boolean hasOverrideSched = hasRd && !rs.wasNull();
                        rs.getLong("override_period_id");
                        boolean hasOverridePeriod = hasOverrideSched && !rs.wasNull();
                        int overrideMins = hasOverridePeriod ? rs.getInt("override_minutes") : 0;
                        boolean overrideAtt = !hasOverridePeriod || rs.getBoolean("override_attendance_period");

                        rawSections.add(new RawSectionRow(
                                rs.getLong("student_id"),
                                rs.getLong("section_id"),
                                rs.getLong("effective_school_id"),
                                AttendanceDb.clean(rs.getString("rotation_day_code")),
                                hasBellPeriod,
                                baseMinutes,
                                baseAtt,
                                hasRd,
                                rdInSession,
                                rdDayCode,
                                hasOverrideSched,
                                hasOverridePeriod,
                                overrideMins,
                                overrideAtt));
                    }
                }
            }
            // RS 3: calendar_days for the date
            if (advanceToNextResultSet(ps, ps.getMoreResults())) {
                try (ResultSet rs = ps.getResultSet()) {
                    while (rs.next()) {
                        long scId = rs.getLong("school_id");
                        boolean isDistrict = rs.wasNull();
                        CalendarDayInfo info = new CalendarDayInfo(
                                AttendanceDb.clean(rs.getString("day_type")),
                                AttendanceDb.clean(rs.getString("rotation")));
                        if (isDistrict) {
                            districtCalDay = info;
                        } else {
                            schoolCalDays.put(scId, info);
                        }
                    }
                }
            }
            // RS 4: period attendance marks
            if (advanceToNextResultSet(ps, ps.getMoreResults())) {
                try (ResultSet rs = ps.getResultSet()) {
                    while (rs.next()) {
                        long studentId = rs.getLong("student_id");
                        long sectionId = rs.getLong("section_id");
                        int mp = rs.getInt("minutes_present");
                        int minutesPresentOrNeg = rs.wasNull() ? -1 : mp;
                        marksByStudent
                                .computeIfAbsent(studentId, k -> new HashMap<>())
                                .put(sectionId, new PeriodMark(
                                        minutesPresentOrNeg,
                                        rs.getBoolean("counts_as_present"),
                                        rs.getString("category")));
                    }
                }
            }
        }

        if (homeSchools.isEmpty()) {
            return 0;
        }

        Map<Long, List<ScheduledSlot>> slotsByStudent = new HashMap<>();
        for (RawSectionRow row : rawSections) {
            CalendarDayInfo cal = schoolCalDays.getOrDefault(row.effectiveSchoolId(), districtCalDay);
            Integer minutes = resolveInSessionMinutes(
                    row.sectionRotation(),
                    row.hasBellPeriod(),
                    row.baseMinutes(),
                    row.baseAttendancePeriod(),
                    row.hasRotationDay(),
                    row.rdInSession(),
                    row.rdDayCode(),
                    row.hasOverrideSchedule(),
                    row.hasOverridePeriod(),
                    row.overrideMinutes(),
                    row.overrideAttendancePeriod(),
                    cal == null ? null : cal.dayType(),
                    cal == null ? null : cal.rotation(),
                    weekend);
            if (minutes != null) {
                slotsByStudent
                        .computeIfAbsent(row.studentId(), k -> new ArrayList<>())
                        .add(new ScheduledSlot(row.studentId(), row.sectionId(), minutes));
            }
        }

        List<RollupRowJson> rows = new ArrayList<>(homeSchools.size());
        for (Map.Entry<Long, Long> entry : homeSchools.entrySet()) {
            long studentId = entry.getKey();
            long homeSchoolId = entry.getValue();
            List<ScheduledSlot> slots = slotsByStudent.getOrDefault(studentId, List.of());
            Map<Long, PeriodMark> studentMarks = marksByStudent.getOrDefault(studentId, Map.of());
            rows.add(computeRow(studentId, homeSchoolId, slots, studentMarks));
        }

        // Trip 2: Single set-based MERGE into dbo.daily_attendances.
        String rowsJson = AttendanceDb.JSON.writeValueAsString(rows);
        try (PreparedStatement ps = connection.prepareStatement(MERGE_DAILY_ATTENDANCES)) {
            ps.setString(1, rowsJson);
            ps.setDate(2, sqlDate);
            ps.setDate(3, sqlDate);
            ps.executeUpdate();
        }
        return rows.size();
    }

    static boolean advanceToNextResultSet(PreparedStatement ps, boolean initial) throws SQLException {
        boolean hasResult = initial;
        while (!hasResult) {
            if (ps.getUpdateCount() == -1) {
                return false;
            }
            hasResult = ps.getMoreResults();
        }
        return true;
    }

    private static RollupRowJson computeRow(
            long studentId,
            long homeSchoolId,
            List<ScheduledSlot> slots,
            Map<Long, PeriodMark> marks) {
        int minutesScheduled = 0;
        int minutesPresent = 0;
        int absentMarkCount = 0;
        int excusedAbsentMarkCount = 0;
        int unmarkedCount = 0;

        for (ScheduledSlot slot : slots) {
            minutesScheduled += slot.minutes();
            PeriodMark mark = marks.get(slot.sectionId());
            if (mark == null) {
                unmarkedCount++;
            } else if (mark.countsAsPresent()) {
                int present = mark.minutesPresentOrNegative() >= 0
                        ? Math.min(mark.minutesPresentOrNegative(), slot.minutes())
                        : slot.minutes();
                minutesPresent += Math.max(0, present);
            } else {
                absentMarkCount++;
                if ("absent_excused".equals(mark.category())) {
                    excusedAbsentMarkCount++;
                }
            }
        }

        if (minutesScheduled <= 0) {
            return new RollupRowJson(
                    studentId,
                    homeSchoolId,
                    "not_in_session",
                    0,
                    0,
                    BigDecimal.ZERO.setScale(4, RoundingMode.HALF_UP));
        }

        int clampedPresent = Math.min(minutesPresent, minutesScheduled);
        BigDecimal ratio = BigDecimal.valueOf(clampedPresent)
                .divide(BigDecimal.valueOf(minutesScheduled), 4, RoundingMode.HALF_UP);
        if (ratio.compareTo(BigDecimal.ONE) > 0) {
            ratio = BigDecimal.ONE.setScale(4, RoundingMode.HALF_UP);
        } else if (ratio.compareTo(BigDecimal.ZERO) < 0) {
            ratio = BigDecimal.ZERO.setScale(4, RoundingMode.HALF_UP);
        }

        String status;
        if (ratio.compareTo(PRESENT_THRESHOLD) >= 0) {
            status = "present";
        } else if (ratio.compareTo(HALF_DAY_THRESHOLD) >= 0) {
            status = "half_day_present";
        } else if (absentMarkCount > 0 && absentMarkCount == excusedAbsentMarkCount && unmarkedCount == 0) {
            status = "absent_excused";
        } else {
            status = "absent_unexcused";
        }

        return new RollupRowJson(studentId, homeSchoolId, status, clampedPresent, minutesScheduled, ratio);
    }

    /**
     * Returns instructional minutes for the scheduled section if it is in session on the target date,
     * or {@code null} if the building/section is not in session.
     */
    static Integer resolveInSessionMinutes(ResultSet rs, boolean weekend) throws SQLException {
        String sectionRotation = AttendanceDb.clean(rs.getString("rotation_day_code"));
        rs.getLong("bell_period_id");
        boolean hasBellPeriod = !rs.wasNull();
        int baseMinutesRaw = rs.getInt("base_minutes");
        Integer baseMinutes = rs.wasNull() ? null : baseMinutesRaw;
        boolean baseAttendancePeriod = !hasBellPeriod || rs.getBoolean("base_attendance_period");

        rs.getLong("rotation_day_id");
        boolean hasRotationDay = !rs.wasNull();
        boolean rdInSession = hasRotationDay && rs.getBoolean("rd_in_session");
        String rdDayCode = hasRotationDay ? AttendanceDb.clean(rs.getString("rd_day_code")) : null;
        rs.getLong("rd_bell_schedule_id");
        boolean hasOverrideSchedule = hasRotationDay && !rs.wasNull();
        rs.getLong("override_period_id");
        boolean hasOverridePeriod = hasOverrideSchedule && !rs.wasNull();
        int overrideMinutes = hasOverridePeriod ? rs.getInt("override_minutes") : 0;
        boolean overrideAttendancePeriod = !hasOverridePeriod || rs.getBoolean("override_attendance_period");

        String calDayType = AttendanceDb.clean(rs.getString("cal_day_type"));
        String calRotation = AttendanceDb.clean(rs.getString("cal_rotation"));

        return resolveInSessionMinutes(
                sectionRotation,
                hasBellPeriod,
                baseMinutes,
                baseAttendancePeriod,
                hasRotationDay,
                rdInSession,
                rdDayCode,
                hasOverrideSchedule,
                hasOverridePeriod,
                overrideMinutes,
                overrideAttendancePeriod,
                calDayType,
                calRotation,
                weekend);
    }

    static Integer resolveInSessionMinutes(
            String sectionRotation,
            boolean hasBellPeriod,
            Integer baseMinutes,
            boolean baseAttendancePeriod,
            boolean hasRotationDay,
            boolean rdInSession,
            String rdDayCode,
            boolean hasOverrideSchedule,
            boolean hasOverridePeriod,
            int overrideMinutes,
            boolean overrideAttendancePeriod,
            String calDayType,
            String calRotation,
            boolean weekend) {
        if (hasRotationDay) {
            if (!rdInSession) {
                return null;
            }
            if (sectionRotation != null && rdDayCode != null && !sectionRotation.equalsIgnoreCase(rdDayCode)) {
                return null;
            }
            if (hasOverrideSchedule && hasBellPeriod) {
                if (!hasOverridePeriod || !overrideAttendancePeriod) {
                    return null;
                }
                return overrideMinutes;
            }
            if (!baseAttendancePeriod) {
                return null;
            }
            return baseMinutes != null ? baseMinutes : DEFAULT_PERIOD_MINUTES;
        }

        if ("no_school".equals(calDayType) || "staff_only".equals(calDayType)) {
            return null;
        }
        if (weekend && calDayType == null) {
            return null;
        }
        if (sectionRotation != null && calRotation != null && !sectionRotation.equalsIgnoreCase(calRotation)) {
            return null;
        }
        if (!baseAttendancePeriod) {
            return null;
        }
        return baseMinutes != null ? baseMinutes : DEFAULT_PERIOD_MINUTES;
    }

    static boolean isWeekend(LocalDate date) {
        DayOfWeek dow = date.getDayOfWeek();
        return dow == DayOfWeek.SATURDAY || dow == DayOfWeek.SUNDAY;
    }
}
