package org.hydrogen.domain.substitute;

import java.sql.Date;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import javax.sql.DataSource;
import org.hydrogen.domain.attendance.DailyAttendanceRollupService;
import org.hydrogen.domain.scheduling.SchedulingClock;
import org.hydrogen.domain.substitute.SubstituteModels.Accommodation;
import org.hydrogen.domain.substitute.SubstituteModels.CodeOption;
import org.hydrogen.domain.substitute.SubstituteModels.ConsoleSection;
import org.hydrogen.domain.substitute.SubstituteModels.HealthChip;
import org.hydrogen.domain.substitute.SubstituteModels.RollCallResult;
import org.hydrogen.domain.substitute.SubstituteModels.RosterStudent;
import org.hydrogen.domain.substitute.SubstituteModels.SectionSheet;
import org.hydrogen.domain.substitute.SubstituteModels.SubstituteActor;
import org.springframework.jdbc.core.simple.JdbcClient;
import tools.jackson.databind.json.JsonMapper;

/**
 * The substitute's classroom console: the covered sections for today, a roster with the minimum a substitute needs
 * (preferred name, seat, Tier-1 life-safety chips, a neutral "In Clinic" badge, essential classroom accommodations),
 * and roll-call submission.
 *
 * <p>What a substitute never gets from here: a link to a student profile, a clinical note, the clinic complaint,
 * a disability or MARSE code, discipline or grades. Roll-call marks are written with {@code source = 'substitute'}
 * and the substitute's own attribution (never the absent teacher's user id), and a mark the Attendance Desk has
 * locked ({@code clerk_locked = 1}) is left exactly as it is.
 */
public class SubstituteConsoleService {

    private static final DateTimeFormatter CLOCK = DateTimeFormatter.ofPattern("HH:mm", Locale.US);
    private static final DateTimeFormatter PERIOD_CLOCK = DateTimeFormatter.ofPattern("h:mm a", Locale.US);
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final int DEFAULT_PERIOD_MINUTES = 50;
    private static final int TIER2_DAYS_BACK = 7;

    /** Takes each roster student's attendance-day lock in ascending id order (the lock every attendance writer uses). */
    private static final String LOCK_STUDENT_DAYS = """
            SET NOCOUNT ON;
            DECLARE @lock_ids NVARCHAR(MAX) = ?, @lock_date DATE = ?, @lock_sid BIGINT, @lock_rc INT,
                    @lock_key NVARCHAR(255);
            IF @@TRANCOUNT = 0 SELECT TOP (1) @lock_rc = 0 FROM sys.objects;
            DECLARE lock_cursor CURSOR LOCAL FAST_FORWARD FOR
                SELECT DISTINCT CAST([value] AS BIGINT) AS sid FROM OPENJSON(@lock_ids) ORDER BY sid;
            OPEN lock_cursor;
            FETCH NEXT FROM lock_cursor INTO @lock_sid;
            WHILE @@FETCH_STATUS = 0
            BEGIN
                SET @lock_key = CONCAT(N'attendance-day:', @lock_sid, N':', CONVERT(NCHAR(10), @lock_date, 23));
                EXEC @lock_rc = sys.sp_getapplock @Resource = @lock_key, @LockMode = 'Exclusive',
                     @LockOwner = 'Transaction', @LockTimeout = 15000;
                IF @lock_rc < 0
                BEGIN
                    CLOSE lock_cursor;
                    DEALLOCATE lock_cursor;
                    THROW 51205, N'Could not take an attendance-day lock; try again.', 1;
                END;
                FETCH NEXT FROM lock_cursor INTO @lock_sid;
            END;
            CLOSE lock_cursor;
            DEALLOCATE lock_cursor;
            """;

    private static final String MERGE_MARKS = """
            SET NOCOUNT ON;
            DECLARE @marks NVARCHAR(MAX) = ?, @section_id BIGINT = ?, @day DATE = ?, @school_id BIGINT = ?,
                    @actor BIGINT = ?, @assignment_id BIGINT = ?;
            MERGE dbo.attendance_records WITH (HOLDLOCK) AS target
            USING (
                SELECT student_id, attendance_code_id, minutes_present, minutes_possible, explicit
                FROM OPENJSON(@marks) WITH (
                    student_id BIGINT '$.studentId',
                    attendance_code_id BIGINT '$.attendanceCodeId',
                    minutes_present INT '$.minutesPresent',
                    minutes_possible INT '$.minutesPossible',
                    explicit BIT '$.explicit'
                )
            ) AS src
               ON target.student_id = src.student_id
              AND target.section_id = @section_id
              AND target.attendance_date = @day
            -- A default Present never replaces a mark written since the roster was read, and the desk's lock always wins.
            WHEN MATCHED AND target.clerk_locked = 0 AND src.explicit = 1
                         AND target.attendance_code_id <> src.attendance_code_id THEN
                UPDATE SET
                    school_id = @school_id,
                    attendance_code_id = src.attendance_code_id,
                    minutes_present = src.minutes_present,
                    minutes_possible = src.minutes_possible,
                    source = N'substitute',
                    substitute_assignment_id = @assignment_id,
                    sub_verified_at = NULL,
                    sub_verified_by_user_id = NULL,
                    recorded_by_user_id = @actor,
                    recorded_at = SYSUTCDATETIME(),
                    updated_at = SYSUTCDATETIME()
            WHEN NOT MATCHED THEN
                INSERT (student_id, section_id, school_id, attendance_date, attendance_code_id,
                        minutes_present, minutes_possible, source, substitute_assignment_id, recorded_by_user_id,
                        recorded_at, clerk_locked, created_at, updated_at)
                VALUES (src.student_id, @section_id, @school_id, @day, src.attendance_code_id,
                        src.minutes_present, src.minutes_possible, N'substitute', @assignment_id, @actor,
                        SYSUTCDATETIME(), 0, SYSUTCDATETIME(), SYSUTCDATETIME());
            """;

    private static final String MERGE_SUBMISSION = """
            SET NOCOUNT ON;
            DECLARE @section_id BIGINT = ?, @day DATE = ?, @user BIGINT = ?, @pass BIGINT = ?, @assignment_id BIGINT = ?,
                    @name NVARCHAR(200) = ?, @count INT = ?;
            MERGE dbo.attendance_submissions WITH (HOLDLOCK) AS target
            USING (SELECT @section_id AS section_id, @day AS attendance_date) AS src
               ON target.section_id = src.section_id AND target.attendance_date = src.attendance_date
            WHEN MATCHED THEN
                UPDATE SET
                    submitted_by_user_id = @user,
                    submitted_by_pass_id = @pass,
                    substitute_assignment_id = @assignment_id,
                    submitted_by_display_name = @name,
                    submitted_at = SYSUTCDATETIME(),
                    student_count = @count,
                    clerk_confirmed_at = NULL,
                    clerk_confirmed_by_user_id = NULL
            WHEN NOT MATCHED THEN
                INSERT (section_id, attendance_date, submitted_by_user_id, submitted_by_pass_id, substitute_assignment_id,
                        submitted_by_display_name, submitted_at, student_count)
                VALUES (@section_id, @day, @user, @pass, @assignment_id, @name, SYSUTCDATETIME(), @count);
            SELECT id FROM dbo.attendance_submissions WHERE section_id = @section_id AND attendance_date = @day;
            """;

    private record UpsertMark(
            long studentId, long attendanceCodeId, int minutesPresent, int minutesPossible, int explicit) {}

    private record Code(long id, String code, boolean defaultPresent, boolean countsAsPresent) {}

    private final SubstituteAccessService access;
    private final DailyAttendanceRollupService rollup;

    public SubstituteConsoleService(SubstituteAccessService access, DailyAttendanceRollupService rollup) {
        this.access = Objects.requireNonNull(access, "access");
        this.rollup = Objects.requireNonNull(rollup, "rollup");
    }

    // ---- Which sections ------------------------------------------------------------------------------------------

    /** Whether the actor may work {@code date}: a Day Pass only today; an account today or up to a week back. */
    private static boolean dateAllowed(SubstituteActor actor, LocalDate date) {
        LocalDate today = SchedulingClock.today();
        if (date == null || date.isAfter(today)) {
            return false;
        }
        return actor.isPass() ? date.equals(today) : !date.isBefore(today.minusDays(TIER2_DAYS_BACK));
    }

    private static String scopeClause(SubstituteActor actor) {
        return actor.isPass() ? "a.id = :scopeId" : "a.substitute_user_id = :scopeId";
    }

    private static long scopeId(SubstituteActor actor) {
        return actor.isPass() ? actor.passAssignmentId() : actor.userId();
    }

    /** The covered sections of the actor on {@code date}, in bell order. Empty when the module is off. */
    public List<ConsoleSection> sections(DataSource ds, SubstituteActor actor, LocalDate date) {
        Objects.requireNonNull(actor, "actor");
        if (!dateAllowed(actor, date) || !access.moduleEnabled(ds)) {
            return List.of();
        }
        return JdbcClient.create(ds).sql("""
                        SELECT s.id AS section_id, a.id AS assignment_id, sc.name AS school_name, c.title,
                               s.section_number, s.room, bp.name AS period_name, bp.starts_at,
                               absent.display_name AS absent_name, a.allow_gradebook,
                               (SELECT COUNT(*) FROM dbo.student_schedules AS ss
                                 WHERE ss.section_id = s.id AND ss.status = N'active'
                                   AND ss.start_date <= :day AND (ss.end_date IS NULL OR ss.end_date >= :day)) AS student_count,
                               su.submitted_at
                        FROM dbo.substitute_assignments AS a
                        JOIN dbo.substitute_assignment_sections AS sas ON sas.assignment_id = a.id
                        JOIN dbo.sections AS s ON s.id = sas.section_id AND s.active = 1
                        JOIN dbo.courses AS c ON c.id = s.course_id
                        JOIN dbo.schools AS sc ON sc.id = a.school_id
                        JOIN dbo.users AS absent ON absent.id = a.absent_teacher_user_id
                        LEFT JOIN dbo.bell_periods AS bp ON bp.id = s.bell_period_id
                        LEFT JOIN dbo.attendance_submissions AS su
                               ON su.section_id = s.id AND su.attendance_date = :day
                        WHERE %s
                          AND a.status = N'active'
                          AND a.coverage_tier IN (N'day_pass', N'sub_account', N'internal_prep')
                          AND :day BETWEEN a.starts_on AND a.ends_on
                        ORDER BY bp.sort_order, s.id
                        """.formatted(scopeClause(actor)))
                .param("scopeId", scopeId(actor))
                .param("day", Date.valueOf(date))
                .query((rs, n) -> {
                    LocalTime start = rs.getObject("starts_at", LocalTime.class);
                    String period = rs.getString("period_name");
                    String periodLabel = period == null ? "" : period + (start == null ? "" : " · " + PERIOD_CLOCK.format(start));
                    LocalDateTime submitted = rs.getObject("submitted_at", LocalDateTime.class);
                    return new ConsoleSection(
                            rs.getLong("section_id"),
                            rs.getLong("assignment_id"),
                            rs.getString("school_name"),
                            rs.getString("title") + " " + rs.getString("section_number"),
                            periodLabel,
                            rs.getString("room"),
                            rs.getInt("student_count"),
                            submitted != null,
                            submitted == null ? null : clock(submitted),
                            rs.getString("absent_name"),
                            !actor.isPass() && rs.getBoolean("allow_gradebook"));
                })
                .list();
    }

    /** One covered section, or empty when the actor is not covering it on that date. */
    public Optional<ConsoleSection> section(DataSource ds, SubstituteActor actor, long sectionId, LocalDate date) {
        return sections(ds, actor, date).stream().filter(s -> s.sectionId() == sectionId).findFirst();
    }

    private static String clock(LocalDateTime utc) {
        return CLOCK.format(ZonedDateTime.ofInstant(utc.toInstant(ZoneOffset.UTC), SchedulingClock.districtZone()));
    }

    // ---- The roll-call sheet ---------------------------------------------------------------------------------------

    /** The roster sheet of a covered section; empty when the actor is not covering it (the caller answers 403/404). */
    public Optional<SectionSheet> sheet(DataSource ds, SubstituteActor actor, long sectionId, LocalDate date) {
        Optional<ConsoleSection> found = section(ds, actor, sectionId, date);
        if (found.isEmpty()) {
            return Optional.empty();
        }
        ConsoleSection section = found.get();
        JdbcClient jdbc = JdbcClient.create(ds);

        record Base(long id, String last, String first, String preferred, String seat, String code, boolean locked) {}
        List<Base> base = jdbc.sql("""
                        SELECT st.id, st.last_name, st.first_name, st.preferred_first_name, ss.seat_number,
                               ac.code, ISNULL(ar.clerk_locked, 0) AS clerk_locked
                        FROM dbo.student_schedules AS ss
                        JOIN dbo.students AS st ON st.id = ss.student_id
                        LEFT JOIN dbo.attendance_records AS ar
                               ON ar.student_id = ss.student_id AND ar.section_id = ss.section_id
                              AND ar.attendance_date = :day
                        LEFT JOIN dbo.attendance_codes AS ac ON ac.id = ar.attendance_code_id
                        WHERE ss.section_id = :section
                          AND ss.status = N'active'
                          AND ss.start_date <= :day
                          AND (ss.end_date IS NULL OR ss.end_date >= :day)
                        ORDER BY st.last_name, st.first_name, st.id
                        """)
                .param("section", sectionId)
                .param("day", Date.valueOf(date))
                .query((rs, n) -> new Base(
                        rs.getLong("id"), rs.getString("last_name"), rs.getString("first_name"),
                        rs.getString("preferred_first_name"), rs.getString("seat_number"), rs.getString("code"),
                        rs.getBoolean("clerk_locked")))
                .list();

        boolean hosted = Boolean.TRUE.equals(jdbc
                .sql("SELECT CASE WHEN host_school_id IS NOT NULL THEN 1 ELSE 0 END FROM dbo.sections WHERE id = ?")
                .param(sectionId)
                .query((rs, n) -> rs.getInt(1) == 1)
                .optional()
                .orElse(false));
        long schoolId = jdbc.sql("SELECT school_id FROM dbo.substitute_assignments WHERE id = ?")
                .param(section.assignmentId())
                .query(Long.class)
                .single();
        boolean accommodationsVisible = !actor.isPass() || access.settings(ds, schoolId).dayPassShowAccommodations();

        List<Long> ids = base.stream().map(Base::id).toList();
        Map<Long, List<HealthChip>> chips = new HashMap<>();
        Map<Long, List<Accommodation>> accommodations = new HashMap<>();
        Map<Long, String> inClinic = new HashMap<>();
        if (!ids.isEmpty()) {
            jdbc.sql("""
                            SELECT ha.student_id, ha.chip_label, ha.severity, ha.alert_category, ha.action_summary,
                                   ha.rescue_med_location
                            FROM dbo.health_alerts AS ha
                            WHERE ha.active = 1
                              AND ha.student_id IN (:ids)
                              AND (ha.effective_on IS NULL OR ha.effective_on <= :day)
                              AND (:hosted = 0 OR ha.applies_to_host_schools = 1)
                            ORDER BY CASE ha.severity WHEN N'life_threatening' THEN 0 WHEN N'high' THEN 1 ELSE 2 END, ha.id
                            """)
                    .param("ids", ids)
                    .param("day", Date.valueOf(date))
                    .param("hosted", hosted ? 1 : 0)
                    .query((rs, n) -> Map.entry(rs.getLong("student_id"), new HealthChip(
                            rs.getString("chip_label"), rs.getString("severity"), rs.getString("alert_category"),
                            rs.getString("action_summary"), rs.getString("rescue_med_location"))))
                    .list()
                    .forEach(e -> chips.computeIfAbsent(e.getKey(), k -> new ArrayList<>()).add(e.getValue()));

            if (accommodationsVisible) {
                jdbc.sql("""
                                SELECT sp.student_id, pa.category, pa.description
                                FROM dbo.support_plans AS sp
                                JOIN dbo.plan_accommodations AS pa ON pa.support_plan_id = sp.id
                                WHERE sp.student_id IN (:ids)
                                  AND sp.status = N'active'
                                  AND pa.active = 1
                                  AND (:hosted = 0 OR pa.applies_to_host_schools = 1)
                                ORDER BY pa.sort_order, pa.id
                                """)
                        .param("ids", ids)
                        .param("hosted", hosted ? 1 : 0)
                        .query((rs, n) -> Map.entry(rs.getLong("student_id"),
                                new Accommodation(rs.getString("category"), rs.getString("description"))))
                        .list()
                        .forEach(e -> accommodations.computeIfAbsent(e.getKey(), k -> new ArrayList<>()).add(e.getValue()));
            }

            // Neutral presence only: when they went in, never why.
            jdbc.sql("""
                            SELECT v.student_id, MIN(v.checked_in_at) AS since
                            FROM dbo.health_clinic_visits AS v
                            WHERE v.student_id IN (:ids)
                              AND v.visit_date = :day
                              AND v.checked_out_at IS NULL
                              AND v.status = N'in_clinic'
                            GROUP BY v.student_id
                            """)
                    .param("ids", ids)
                    .param("day", Date.valueOf(date))
                    .query((rs, n) -> Map.entry(rs.getLong("student_id"),
                            clock(rs.getObject("since", LocalDateTime.class))))
                    .list()
                    .forEach(e -> inClinic.put(e.getKey(), e.getValue()));
        }

        List<RosterStudent> roster = new ArrayList<>(base.size());
        for (Base b : base) {
            roster.add(new RosterStudent(
                    b.id(),
                    b.last() + ", " + b.first(),
                    b.preferred() == null || b.preferred().isBlank() ? null : b.preferred(),
                    b.seat(),
                    chips.getOrDefault(b.id(), List.of()),
                    accommodations.getOrDefault(b.id(), List.of()),
                    inClinic.get(b.id()),
                    b.code(),
                    b.locked()));
        }
        List<CodeOption> codes = jdbc.sql("""
                        SELECT code, label FROM dbo.attendance_codes
                        WHERE active = 1 AND teacher_selectable = 1
                        ORDER BY sort_order, id
                        """)
                .query((rs, n) -> new CodeOption(rs.getString("code"), rs.getString("label")))
                .list();
        return Optional.of(new SectionSheet(section, roster, codes, accommodationsVisible));
    }

    // ---- Roll-call -------------------------------------------------------------------------------------------------

    /**
     * Submits roll-call for a covered section. {@code marksByStudentId} holds the code the substitute chose per
     * student; a student with no choice and no mark yet becomes the default Present, one with a mark keeps it, and a
     * desk-locked mark is preserved untouched.
     *
     * @throws SecurityException if the actor is not covering this section on this date
     */
    public RollCallResult submitRollCall(
            DataSource ds, SubstituteActor actor, long sectionId, LocalDate date, Map<Long, String> marksByStudentId) {
        Objects.requireNonNull(actor, "actor");
        Optional<ConsoleSection> section = section(ds, actor, sectionId, date);
        if (section.isEmpty()) {
            throw new SecurityException("You are not covering this section today.");
        }
        long assignmentId = section.get().assignmentId();
        Map<Long, String> inputs = marksByStudentId == null ? Map.of() : marksByStudentId;
        JdbcClient jdbc = JdbcClient.create(ds);

        record Ctx(long takenAtSchoolId, boolean takesAttendance, int minutes, String dayType) {}
        Ctx ctx = jdbc.sql("""
                        SELECT COALESCE(s.host_school_id, s.school_id) AS taken_at, s.takes_attendance,
                               COALESCE(bp.instructional_minutes, ?) AS minutes,
                               (SELECT TOP (1) cd.day_type FROM dbo.calendar_days AS cd
                                 WHERE cd.calendar_date = ?
                                   AND (cd.school_id = COALESCE(s.host_school_id, s.school_id) OR cd.school_id IS NULL)
                                 ORDER BY CASE WHEN cd.school_id IS NOT NULL THEN 0 ELSE 1 END, cd.id) AS day_type
                        FROM dbo.sections AS s
                        LEFT JOIN dbo.bell_periods AS bp ON bp.id = s.bell_period_id
                        WHERE s.id = ?
                        """)
                .params(DEFAULT_PERIOD_MINUTES, Date.valueOf(date), sectionId)
                .query((rs, n) -> new Ctx(rs.getLong("taken_at"), rs.getBoolean("takes_attendance"),
                        rs.getInt("minutes"), rs.getString("day_type")))
                .optional()
                .orElse(null);
        if (ctx == null) {
            return RollCallResult.failure("Section was not found.");
        }
        if (!ctx.takesAttendance()) {
            return RollCallResult.failure("This section does not take attendance.");
        }
        if ("no_school".equals(ctx.dayType()) || "staff_only".equals(ctx.dayType())) {
            return RollCallResult.failure("This section is not in session today.");
        }

        Map<String, Code> codes = new LinkedHashMap<>();
        jdbc.sql("""
                        SELECT id, code, is_default_present, counts_as_present
                        FROM dbo.attendance_codes
                        WHERE active = 1 AND teacher_selectable = 1
                        ORDER BY sort_order, id
                        """)
                .query((rs, n) -> new Code(rs.getLong("id"), rs.getString("code"), rs.getBoolean("is_default_present"),
                        rs.getBoolean("counts_as_present")))
                .list()
                .forEach(c -> codes.put(c.code().toUpperCase(Locale.ROOT), c));
        Code defaultPresent = codes.values().stream().filter(Code::defaultPresent).findFirst()
                .orElseGet(() -> codes.values().stream().filter(Code::countsAsPresent).findFirst().orElse(null));
        if (defaultPresent == null) {
            return RollCallResult.failure("Default Present attendance code is missing or inactive.");
        }

        record Rostered(long studentId, boolean locked, Long existingCodeId) {}
        List<Rostered> roster = jdbc.sql("""
                        SELECT ss.student_id, ISNULL(ar.clerk_locked, 0) AS clerk_locked, ar.attendance_code_id
                        FROM dbo.student_schedules AS ss
                        LEFT JOIN dbo.attendance_records AS ar
                               ON ar.student_id = ss.student_id AND ar.section_id = ss.section_id
                              AND ar.attendance_date = ?
                        WHERE ss.section_id = ?
                          AND ss.status = N'active'
                          AND ss.start_date <= ?
                          AND (ss.end_date IS NULL OR ss.end_date >= ?)
                        ORDER BY ss.student_id
                        """)
                .params(Date.valueOf(date), sectionId, Date.valueOf(date), Date.valueOf(date))
                .query((rs, n) -> {
                    long codeId = rs.getLong("attendance_code_id");
                    Long existingCode = rs.wasNull() ? null : codeId;
                    return new Rostered(rs.getLong("student_id"), rs.getBoolean("clerk_locked"), existingCode);
                })
                .list();

        List<Long> rosterIds = new ArrayList<>(roster.size());
        List<UpsertMark> upserts = new ArrayList<>(roster.size());
        for (Rostered r : roster) {
            rosterIds.add(r.studentId());
            if (r.locked()) {
                continue;
            }
            String chosen = SubstituteDb.clean(inputs.get(r.studentId()));
            if (chosen == null && r.existingCodeId() != null) {
                continue;
            }
            Code code;
            int explicit;
            if (chosen == null) {
                code = defaultPresent;
                explicit = 0;
            } else {
                code = codes.get(chosen.toUpperCase(Locale.ROOT));
                if (code == null) {
                    return RollCallResult.failure("Attendance code " + chosen + " is not available to a substitute.");
                }
                explicit = 1;
            }
            upserts.add(new UpsertMark(r.studentId(), code.id(), code.countsAsPresent() ? ctx.minutes() : 0,
                    ctx.minutes(), explicit));
        }

        String rosterJson = JSON.writeValueAsString(rosterIds);
        String marksJson = JSON.writeValueAsString(upserts);
        Long userId = actor.userId();
        int[] counts = new int[2];
        Long submissionId = SubstituteDb.inTransaction(ds, userId, tx -> {
            tx.sql(LOCK_STUDENT_DAYS).params(rosterJson, Date.valueOf(date)).update();
            tx.sql(MERGE_MARKS)
                    .params(marksJson, sectionId, Date.valueOf(date), ctx.takenAtSchoolId(),
                            SubstituteDb.bigint(userId), assignmentId)
                    .update();
            counts[0] = tx.sql("""
                            SELECT COUNT(*)
                            FROM OPENJSON(?) WITH (student_id BIGINT '$.studentId', attendance_code_id BIGINT '$.attendanceCodeId') AS src
                            JOIN dbo.attendance_records AS ar
                              ON ar.student_id = src.student_id AND ar.section_id = ? AND ar.attendance_date = ?
                            WHERE ar.clerk_locked = 0 AND ar.attendance_code_id = src.attendance_code_id
                            """)
                    .params(marksJson, sectionId, Date.valueOf(date))
                    .query(Integer.class)
                    .single();
            counts[1] = tx.sql("""
                            SELECT COUNT(*)
                            FROM OPENJSON(?) WITH (student_id BIGINT '$') AS r
                            JOIN dbo.attendance_records AS ar
                              ON ar.student_id = r.student_id AND ar.section_id = ? AND ar.attendance_date = ?
                            WHERE ar.clerk_locked = 1
                            """)
                    .params(rosterJson, sectionId, Date.valueOf(date))
                    .query(Integer.class)
                    .single();
            return tx.sql(MERGE_SUBMISSION)
                    .params(sectionId, Date.valueOf(date), SubstituteDb.bigint(userId),
                            SubstituteDb.bigint(actor.passId()), assignmentId, actor.displayName(), roster.size())
                    .query(Long.class)
                    .single();
        });

        if (!rosterIds.isEmpty()) {
            rollup.recomputeForStudents(ds, userId, date, rosterIds);
        }
        return new RollCallResult(true, counts[0], counts[1], roster.size(), submissionId, null);
    }
}
