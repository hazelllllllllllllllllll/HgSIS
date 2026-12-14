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
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import javax.sql.DataSource;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Cross-campus instructional-minutes daily attendance rollup.
 *
 * <p>Executes in 2 batched SQL round-trips per student batch (1 multi-resultset read + 1 set-based
 * {@code MERGE} via {@code OPENJSON}), zero N+1 queries:
 * <ol>
 *   <li>Takes each student's attendance-day application lock ({@code attendance-day:<id>:<date>}) in ascending
 *       student-id order, unless the caller already holds them, so two saves for the same student and date never
 *       compute from each other's half-written marks.</li>
 *   <li>Inspects every active scheduled section across BOTH the student's home school and any host school
 *       ({@code COALESCE(s.host_school_id, s.school_id)}) that is in session on {@code attendance_date},
 *       respecting {@code rotation_days.in_session}, {@code rotation_days.day_code}, alternate bell schedules,
 *       and {@code calendar_days}, weighting each by {@code bell_periods.instructional_minutes} (defaulting to
 *       {@value #DEFAULT_PERIOD_MINUTES} minutes when no bell period is assigned).</li>
 *   <li>Like l24's {@code Attendance::Rollup}, divides by RECORDED time only: the ratio is present minutes over the
 *       minutes of the periods that have an {@code attendance_records} row. A period nobody has taken yet is left
 *       out, so a student marked Present in 1st hour reads present at 8:05, not absent, and a section whose teacher
 *       never submits never counts against the student. {@code minutes_scheduled} still holds every scheduled
 *       minute. A mark on a section the calendar leaves out that day still counts, at its own
 *       {@code minutes_possible}, as l24 unions recorded periods into the day.</li>
 *   <li>Classifies with the district's thresholds ({@link AttendanceSettings}, default 0.75 and 0.50):
 *       {@code present} at or above the present threshold, {@code half_day_present} at or above the half-day one,
 *       else {@code absent_excused} if every absent mark is an excused absence, else {@code absent_unexcused}.</li>
 *   <li>When no period is recorded at all, writes nothing and leaves any existing row alone: the schema has no
 *       "not yet taken" status, so the day simply has no row until the first mark.</li>
 *   <li>Upserts ONE {@code dbo.daily_attendances} row at the student's home school AS OF the date (the primary
 *       enrollment covering it, falling back to {@code students.school_id}), preserving any existing
 *       {@code clerk_override = 1} row without overwriting it.</li>
 * </ol>
 */
public class DailyAttendanceRollupService {

    public static final int DEFAULT_PERIOD_MINUTES = 50;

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

    private record PeriodMark(
            int minutesPresentOrNegative, int minutesPossibleOrNegative, boolean countsAsPresent, String category) {}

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

    /** The student ids come in once, as the 1st parameter, and are read through OPENJSON (no table variable). */
    private static final String READ_ROLLUP_INPUTS = """
            SET NOCOUNT ON;
            DECLARE @ids NVARCHAR(MAX) = ?, @day DATE = ?;

            SELECT st.id AS student_id,
                   COALESCE(e.school_id, st.school_id) AS home_school_id
            FROM OPENJSON(@ids) WITH (student_id BIGINT '$') AS ids
            JOIN dbo.students st ON st.id = ids.student_id
            OUTER APPLY (
                SELECT TOP (1) pe.school_id
                FROM dbo.enrollments pe
                WHERE pe.student_id = st.id
                  AND pe.is_primary = 1
                  AND pe.start_date <= @day
                  AND (pe.end_date IS NULL OR pe.end_date >= @day)
                ORDER BY pe.start_date DESC, pe.id DESC
            ) e
            ORDER BY st.id;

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
            FROM OPENJSON(@ids) WITH (student_id BIGINT '$') AS ids
            JOIN dbo.student_schedules ss ON ss.student_id = ids.student_id
            JOIN dbo.sections s ON s.id = ss.section_id
            LEFT JOIN dbo.terms t ON t.id = s.term_id
            LEFT JOIN dbo.bell_periods bp ON bp.id = s.bell_period_id
            LEFT JOIN dbo.rotation_days rd
              ON rd.school_id = COALESCE(s.host_school_id, s.school_id)
             AND rd.calendar_date = @day
            LEFT JOIN dbo.bell_periods rbp
              ON rd.bell_schedule_id IS NOT NULL
             AND bp.id IS NOT NULL
             AND rbp.bell_schedule_id = rd.bell_schedule_id
             AND rbp.code = bp.code
            WHERE ss.status = N'active'
              AND ss.start_date <= @day
              AND (ss.end_date IS NULL OR ss.end_date >= @day)
              AND s.active = 1
              AND s.takes_attendance = 1
              AND (s.term_id IS NULL OR (t.starts_on <= @day AND t.ends_on >= @day))
            ORDER BY ss.student_id, s.id;

            SELECT school_id, day_type, rotation
            FROM dbo.calendar_days
            WHERE calendar_date = @day;

            SELECT ar.student_id,
                   ar.section_id,
                   ar.minutes_present,
                   ar.minutes_possible,
                   ac.counts_as_present,
                   ac.category
            FROM OPENJSON(@ids) WITH (student_id BIGINT '$') AS ids
            JOIN dbo.attendance_records ar ON ar.student_id = ids.student_id
            JOIN dbo.attendance_codes ac ON ac.id = ar.attendance_code_id
            WHERE ar.attendance_date = @day
            ORDER BY ar.student_id, ar.section_id;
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

    /**
     * Whether the date is a school day anywhere in the district: a rotation day in session, or a calendar day that
     * is not a no-school or staff-only day; otherwise a weekend, a district-wide day off, or a date every rotation
     * calendar marks out of session is not one. A weekday with no calendar data is a school day.
     */
    private static final String IS_INSTRUCTIONAL_DAY = """
            SELECT CASE
                WHEN EXISTS (SELECT 1 FROM dbo.rotation_days WHERE calendar_date = ? AND in_session = 1) THEN 1
                WHEN EXISTS (SELECT 1 FROM dbo.calendar_days
                             WHERE calendar_date = ?
                               AND day_type NOT IN (N'no_school', N'staff_only', N'forgiven_weather', N'forgiven_waiver', N'pd_counted')) THEN 1
                WHEN EXISTS (SELECT 1 FROM dbo.rotation_days WHERE calendar_date = ?) THEN 0
                WHEN EXISTS (SELECT 1 FROM dbo.calendar_days WHERE calendar_date = ? AND school_id IS NULL) THEN 0
                WHEN ? = 1 THEN 0
                ELSE 1
            END
            """;

    private final AttendanceSettings settings;

    public DailyAttendanceRollupService() {
        this(AttendanceSettings.defaults());
    }

    public DailyAttendanceRollupService(AttendanceSettings settings) {
        this.settings = Objects.requireNonNull(settings, "settings");
    }

    public AttendanceSettings settings() {
        return settings;
    }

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

    /**
     * Recomputes and upserts daily rollups for a batch of students inside an audited transaction (retried on a
     * deadlock). Returns how many students had a recorded period and so a computed row.
     */
    public int recomputeForStudents(
            DataSource ds, Long actorUserId, LocalDate attendanceDate, Collection<Long> studentIds) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(attendanceDate, "attendanceDate");
        if (studentIds == null || studentIds.isEmpty()) {
            return 0;
        }
        return AttendanceDb.auditedInTransaction(
                ds, actorUserId, connection -> recomputeInTransaction(connection, attendanceDate, studentIds, false));
    }

    /**
     * Reconciles daily rollups across the entire district for {@code attendanceDate}: every student with an active
     * schedule in a section that takes attendance, or any mark, on that date, in batches of
     * {@link AttendanceSettings#rollupBatchSize()}. A date that is not a school day anywhere in the district is
     * skipped entirely, and students with nothing scheduled or recorded get no row.
     */
    public int recomputeDistrictForDate(DataSource ds, Long actorUserId, LocalDate attendanceDate) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(attendanceDate, "attendanceDate");
        if (!isInstructionalDay(ds, attendanceDate)) {
            return 0;
        }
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
        int batch = settings.rollupBatchSize();
        int total = 0;
        for (int i = 0; i < allStudentIds.size(); i += batch) {
            List<Long> chunk = allStudentIds.subList(i, Math.min(allStudentIds.size(), i + batch));
            total += recomputeForStudents(ds, actorUserId, attendanceDate, chunk);
        }
        return total;
    }

    /** Whether {@code date} is a school day anywhere in the district (see {@link #IS_INSTRUCTIONAL_DAY}). */
    public boolean isInstructionalDay(DataSource ds, LocalDate date) {
        Date sqlDate = Date.valueOf(date);
        Integer flag = JdbcClient.create(ds)
                .sql(IS_INSTRUCTIONAL_DAY)
                .params(sqlDate, sqlDate, sqlDate, sqlDate, isWeekend(date) ? 1 : 0)
                .query(Integer.class)
                .single();
        return flag != null && flag == 1;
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
     *
     * @param locksHeld true when the caller already holds every student's attendance-day lock for the date; otherwise
     *     the read takes them first, in ascending student-id order
     */
    int recomputeInTransaction(
            Connection connection, LocalDate attendanceDate, Collection<Long> rawStudentIds, boolean locksHeld)
            throws SQLException {
        String idsJson = AttendanceDb.sortedIdsJson(rawStudentIds);
        if ("[]".equals(idsJson)) {
            return 0;
        }
        Date sqlDate = Date.valueOf(attendanceDate);
        boolean weekend = isWeekend(attendanceDate);

        Map<Long, Long> homeSchools = new TreeMap<>();
        List<RawSectionRow> rawSections = new ArrayList<>();
        Map<Long, CalendarDayInfo> schoolCalDays = new HashMap<>();
        CalendarDayInfo districtCalDay = null;
        Map<Long, Map<Long, PeriodMark>> marksByStudent = new HashMap<>();

        String sql = locksHeld ? READ_ROLLUP_INPUTS : "SET NOCOUNT ON;\n" + AttendanceDb.LOCK_STUDENT_DAYS + READ_ROLLUP_INPUTS;
        // Trip 1: (locks), home schools, scheduled sections, calendar_days, and period marks in ONE batch.
        try (PreparedStatement ps = connection.prepareStatement(sql)) {
            int p = 1;
            if (!locksHeld) {
                ps.setString(p++, idsJson);
                ps.setDate(p++, sqlDate);
            }
            ps.setString(p++, idsJson);
            ps.setDate(p, sqlDate);

            // RS 1: home schools
            if (advanceToNextResultSet(ps, ps.execute())) {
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
                        int mpos = rs.getInt("minutes_possible");
                        int minutesPossibleOrNeg = rs.wasNull() ? -1 : mpos;
                        marksByStudent
                                .computeIfAbsent(studentId, k -> new HashMap<>())
                                .put(sectionId, new PeriodMark(
                                        minutesPresentOrNeg,
                                        minutesPossibleOrNeg,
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

        AttendanceSettings.Thresholds thresholds = settings.currentThresholds();
        List<RollupRowJson> rows = new ArrayList<>(homeSchools.size());
        for (Map.Entry<Long, Long> entry : homeSchools.entrySet()) {
            long studentId = entry.getKey();
            RollupRowJson row = computeRow(
                    studentId,
                    entry.getValue(),
                    slotsByStudent.getOrDefault(studentId, List.of()),
                    marksByStudent.getOrDefault(studentId, Map.of()),
                    thresholds);
            if (row != null) {
                rows.add(row);
            }
        }
        if (rows.isEmpty()) {
            return 0;
        }

        // Trip 2: Single set-based MERGE into dbo.daily_attendances, rows in student-id order.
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

    /**
     * The day's row for one student, or {@code null} when no period has a mark yet. The ratio is present minutes over
     * recorded minutes; {@code minutesScheduled} is every scheduled minute plus any recorded period outside them.
     */
    static RollupRowJson computeRow(
            long studentId,
            long homeSchoolId,
            List<ScheduledSlot> slots,
            Map<Long, PeriodMark> marks,
            AttendanceSettings.Thresholds thresholds) {
        int minutesScheduled = 0;
        int minutesRecorded = 0;
        int minutesPresent = 0;
        int absentMarkCount = 0;
        int excusedAbsentMarkCount = 0;
        Set<Long> slotSections = new HashSet<>();

        for (ScheduledSlot slot : slots) {
            if (!slotSections.add(slot.sectionId())) {
                continue;
            }
            minutesScheduled += slot.minutes();
            PeriodMark mark = marks.get(slot.sectionId());
            if (mark != null) {
                minutesRecorded += slot.minutes();
                int[] tally = tally(mark, slot.minutes());
                minutesPresent += tally[0];
                absentMarkCount += tally[1];
                excusedAbsentMarkCount += tally[2];
            }
        }
        // l24 unions recorded periods into the day: a mark on a section the calendar leaves out today still counts.
        for (Long sectionId : new TreeSet<>(marks.keySet())) {
            if (slotSections.contains(sectionId)) {
                continue;
            }
            PeriodMark mark = marks.get(sectionId);
            int minutes = mark.minutesPossibleOrNegative() > 0 ? mark.minutesPossibleOrNegative() : DEFAULT_PERIOD_MINUTES;
            minutesScheduled += minutes;
            minutesRecorded += minutes;
            int[] tally = tally(mark, minutes);
            minutesPresent += tally[0];
            absentMarkCount += tally[1];
            excusedAbsentMarkCount += tally[2];
        }

        if (minutesRecorded <= 0) {
            return null;
        }

        int clampedPresent = Math.min(minutesPresent, minutesRecorded);
        BigDecimal ratio = BigDecimal.valueOf(clampedPresent)
                .divide(BigDecimal.valueOf(minutesRecorded), 4, RoundingMode.HALF_UP);

        String status;
        if (ratio.compareTo(thresholds.present()) >= 0) {
            status = "present";
        } else if (ratio.compareTo(thresholds.halfDay()) >= 0) {
            status = "half_day_present";
        } else if (absentMarkCount > 0 && absentMarkCount == excusedAbsentMarkCount) {
            status = "absent_excused";
        } else {
            status = "absent_unexcused";
        }

        return new RollupRowJson(studentId, homeSchoolId, status, clampedPresent, minutesScheduled, ratio);
    }

    /** {present minutes, 1 if an absent mark, 1 if an excused absent mark}. */
    private static int[] tally(PeriodMark mark, int periodMinutes) {
        if (mark.countsAsPresent()) {
            int present = mark.minutesPresentOrNegative() >= 0
                    ? Math.min(mark.minutesPresentOrNegative(), periodMinutes)
                    : periodMinutes;
            return new int[] {Math.max(0, present), 0, 0};
        }
        return new int[] {0, 1, "absent_excused".equals(mark.category()) ? 1 : 0};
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

        if ("no_school".equals(calDayType)
                || "staff_only".equals(calDayType)
                || "forgiven_weather".equals(calDayType)
                || "forgiven_waiver".equals(calDayType)
                || "pd_counted".equals(calDayType)) {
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
