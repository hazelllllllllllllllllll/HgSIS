package org.hydrogen.domain.attendance;

import java.sql.Connection;
import java.sql.Date;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import javax.sql.DataSource;

/**
 * 8 a.m. fast batched class attendance submission service ({@code <= 100 ms} budget for a 35-student section).
 *
 * <p>Executes inside ONE transaction under {@link org.hydrogen.db.audit.ActorContextConnection} with zero
 * per-student SQL round-trips (4 batched SQL trips across read, write, and daily rollup):
 * <ol>
 *   <li>Single multi-resultset read for section + rotation/calendar day, active attendance codes, and active
 *       roster joined with existing {@code dbo.attendance_records}.</li>
 *   <li>Single combined write batch: takes every roster student's attendance-day lock in student-id order, runs the
 *       set-based {@code MERGE dbo.attendance_records} (skipping any {@code clerk_locked = 1} row), reads back how many
 *       marks were accepted and which students the desk has locked, and upserts {@code dbo.attendance_submissions}.</li>
 *   <li>Batched {@link DailyAttendanceRollupService#recomputeInTransaction} pass in the same transaction, under the
 *       locks already held.</li>
 * </ol>
 */
public class TakeClassAttendanceService {

    /** {@code attendance_records.comment} is NVARCHAR(400). */
    static final int MAX_COMMENT_LENGTH = 400;

    /** Per-student input from the teacher roll-call form. */
    public record MarkInput(String code, Integer minutesPresent, String comment, boolean hasComment) {
        public static MarkInput ofCode(String code) {
            return new MarkInput(code, null, null, false);
        }

        public static MarkInput of(String code, Integer minutesPresent, String comment) {
            return new MarkInput(code, minutesPresent, comment, comment != null);
        }
    }

    /** Result of submitting attendance for a section. */
    public record SubmitResult(
            boolean ok,
            int savedCount,
            int skippedLockedCount,
            int totalRosterCount,
            List<Long> skippedLockedStudentIds,
            Long submissionId,
            String error) {

        static SubmitResult success(
                int savedCount,
                int skippedLockedCount,
                int totalRosterCount,
                List<Long> skippedLockedStudentIds,
                Long submissionId) {
            return new SubmitResult(
                    true,
                    savedCount,
                    skippedLockedCount,
                    totalRosterCount,
                    List.copyOf(skippedLockedStudentIds),
                    submissionId,
                    null);
        }

        static SubmitResult failure(String error) {
            return new SubmitResult(false, 0, 0, 0, List.of(), null, error);
        }
    }

    private record SectionInfo(
            long sectionId,
            long offeringSchoolId,
            long takenAtSchoolId,
            boolean takesAttendance,
            boolean active,
            int instructionalMinutes,
            boolean inSession,
            String notInSessionReason) {}

    private record RosterExisting(long studentId, boolean clerkLocked, Long existingCodeId, String existingComment) {}

    /** {@code explicit = 0} marks a default-Present row, which may only insert: it never replaces a mark. */
    private record UpsertMarkJson(
            long studentId,
            long attendanceCodeId,
            int minutesPresent,
            int minutesPossible,
            String comment,
            int explicit) {}

    private static final String BATCH_READ_SECTION_CODES_ROSTER = """
            SET NOCOUNT ON;
            SELECT s.id,
                   s.school_id,
                   COALESCE(s.host_school_id, s.school_id) AS taken_at_school_id,
                   s.takes_attendance,
                   s.active,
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
                   rbp.is_attendance_period AS override_attendance_period,
                   cd.day_type AS cal_day_type,
                   cd.rotation AS cal_rotation
            FROM dbo.sections s
            LEFT JOIN dbo.bell_periods bp ON bp.id = s.bell_period_id
            LEFT JOIN dbo.rotation_days rd
              ON rd.school_id = COALESCE(s.host_school_id, s.school_id)
             AND rd.calendar_date = ?
            LEFT JOIN dbo.bell_periods rbp
              ON rd.bell_schedule_id IS NOT NULL
             AND bp.id IS NOT NULL
             AND rbp.bell_schedule_id = rd.bell_schedule_id
             AND rbp.code = bp.code
            OUTER APPLY (
                SELECT TOP (1) c.day_type, c.rotation
                FROM dbo.calendar_days c
                WHERE c.calendar_date = ?
                  AND (c.school_id = COALESCE(s.host_school_id, s.school_id) OR c.school_id IS NULL)
                ORDER BY CASE WHEN c.school_id IS NOT NULL THEN 0 ELSE 1 END, c.id
            ) cd
            WHERE s.id = ?;

            SELECT id, code, label, category, counts_as_present, counts_for_count_day,
                   is_default_present, requires_note, teacher_selectable, sort_order, active
            FROM dbo.attendance_codes
            WHERE active = 1
            ORDER BY sort_order, id;

            SELECT ss.student_id,
                   ISNULL(ar.clerk_locked, 0) AS clerk_locked,
                   ar.attendance_code_id AS existing_code_id,
                   ar.comment AS existing_comment
            FROM dbo.student_schedules ss
            LEFT JOIN dbo.attendance_records ar
              ON ar.student_id = ss.student_id
             AND ar.section_id = ss.section_id
             AND ar.attendance_date = ?
            WHERE ss.section_id = ?
              AND ss.status = N'active'
              AND ss.start_date <= ?
              AND (ss.end_date IS NULL OR ss.end_date >= ?)
            ORDER BY ss.student_id;
            """;

    /**
     * Parameters: (lock prelude) roster ids JSON, date; then marks JSON, section, date, school, actor, section,
     * school, date, actor; roster ids JSON, section, date; submission section, date, actor, count, actor, count;
     * section, date.
     */
    private static final String BATCH_WRITE_MARKS_AND_SUBMISSION = "SET NOCOUNT ON;\n" + AttendanceDb.LOCK_STUDENT_DAYS + """
            DECLARE @marks NVARCHAR(MAX) = ?, @section_id BIGINT = ?, @day DATE = ?, @school_id BIGINT = ?,
                    @actor BIGINT = ?;
            MERGE dbo.attendance_records WITH (HOLDLOCK) AS target
            USING (
                SELECT student_id, attendance_code_id, minutes_present, minutes_possible, comment, explicit
                FROM OPENJSON(@marks) WITH (
                    student_id BIGINT '$.studentId',
                    attendance_code_id BIGINT '$.attendanceCodeId',
                    minutes_present INT '$.minutesPresent',
                    minutes_possible INT '$.minutesPossible',
                    comment NVARCHAR(400) '$.comment',
                    explicit BIT '$.explicit'
                )
            ) AS src
               ON target.student_id = src.student_id
              AND target.section_id = @section_id
              AND target.attendance_date = @day
            -- A default Present (no mark when the roster was read) never replaces a mark written since, such as the
            -- desk's, before this transaction took the day locks.
            -- A mark someone else recorded (desk, barcode, excuse) is replaced only when the teacher picks a different
            -- code; resubmitting the same code never re-stamps its source or recorder.
            WHEN MATCHED AND target.clerk_locked = 0 AND src.explicit = 1
                         AND (target.attendance_code_id <> src.attendance_code_id
                           OR (target.source = N'teacher'
                               AND (ISNULL(target.minutes_present, -1) <> src.minutes_present
                                 OR ISNULL(target.minutes_possible, -1) <> src.minutes_possible
                                 OR ISNULL(target.comment, N'') <> ISNULL(src.comment, N'')))) THEN
                UPDATE SET
                    school_id = @school_id,
                    attendance_code_id = src.attendance_code_id,
                    minutes_present = src.minutes_present,
                    minutes_possible = src.minutes_possible,
                    comment = src.comment,
                    source = N'teacher',
                    recorded_by_user_id = @actor,
                    recorded_at = SYSUTCDATETIME(),
                    updated_at = SYSUTCDATETIME()
            WHEN NOT MATCHED THEN
                INSERT (student_id, section_id, school_id, attendance_date, attendance_code_id,
                        minutes_present, minutes_possible, comment, source, recorded_by_user_id,
                        recorded_at, clerk_locked, locked_by_user_id, locked_at, created_at, updated_at)
                VALUES (src.student_id, @section_id, @school_id, @day, src.attendance_code_id,
                        src.minutes_present, src.minutes_possible, src.comment, N'teacher', @actor,
                        SYSUTCDATETIME(), 0, NULL, NULL, SYSUTCDATETIME(), SYSUTCDATETIME());

            -- What the write actually did: marks now standing as the teacher sent them (inserted, updated or already
            -- equal), and every roster student whose row the desk holds locked at write time.
            SELECT COUNT(*) AS saved
            FROM OPENJSON(@marks) WITH (student_id BIGINT '$.studentId', attendance_code_id BIGINT '$.attendanceCodeId') AS src
            JOIN dbo.attendance_records ar
              ON ar.student_id = src.student_id AND ar.section_id = @section_id AND ar.attendance_date = @day
            WHERE ar.clerk_locked = 0 AND ar.attendance_code_id = src.attendance_code_id;

            SELECT ar.student_id
            FROM OPENJSON(@lock_ids) WITH (student_id BIGINT '$') AS r
            JOIN dbo.attendance_records ar
              ON ar.student_id = r.student_id AND ar.section_id = @section_id AND ar.attendance_date = @day
            WHERE ar.clerk_locked = 1
            ORDER BY ar.student_id;

            MERGE dbo.attendance_submissions WITH (HOLDLOCK) AS target
            USING (SELECT @section_id AS section_id, @day AS attendance_date) AS src
               ON target.section_id = src.section_id
              AND target.attendance_date = src.attendance_date
            WHEN MATCHED THEN
                UPDATE SET
                    submitted_by_user_id = @actor,
                    submitted_at = SYSUTCDATETIME(),
                    student_count = ?
            WHEN NOT MATCHED THEN
                INSERT (section_id, attendance_date, submitted_by_user_id, submitted_at, student_count)
                VALUES (src.section_id, src.attendance_date, @actor, SYSUTCDATETIME(), ?);

            SELECT id FROM dbo.attendance_submissions WHERE section_id = @section_id AND attendance_date = @day;
            """;

    private final AttendanceCodeRepository codeRepository;
    private final DailyAttendanceRollupService rollupService;

    public TakeClassAttendanceService(
            AttendanceCodeRepository codeRepository,
            DailyAttendanceRollupService rollupService) {
        this.codeRepository = Objects.requireNonNull(codeRepository, "codeRepository");
        this.rollupService = Objects.requireNonNull(rollupService, "rollupService");
    }

    /**
     * Submits teacher attendance for {@code sectionId} on {@code attendanceDate}.
     *
     * <p>Restricts codes strictly to {@code teacher_selectable = 1}, never overwrites any {@code clerk_locked = 1}
     * row, defaults only students who have NO mark yet to the default Present code, keeps any existing mark the
     * teacher did not change (including a desk-only code the desk set without locking), upserts
     * {@code dbo.attendance_submissions}, and recomputes {@code dbo.daily_attendances} in the same transaction.
     */
    public SubmitResult submitSectionAttendance(
            DataSource ds,
            long actorUserId,
            long sectionId,
            LocalDate attendanceDate,
            Map<Long, MarkInput> marksByStudentId) {
        Objects.requireNonNull(ds, "ds");
        if (actorUserId <= 0 || sectionId <= 0 || attendanceDate == null) {
            return SubmitResult.failure("Section, attendance date, and signed-in user are required.");
        }
        Map<Long, MarkInput> inputs = marksByStudentId == null ? Map.of() : marksByStudentId;

        return AttendanceDb.auditedInTransaction(
                ds, actorUserId, connection -> executeSubmission(connection, actorUserId, sectionId, attendanceDate, inputs));
    }

    private SubmitResult executeSubmission(
            Connection connection,
            long actorUserId,
            long sectionId,
            LocalDate attendanceDate,
            Map<Long, MarkInput> inputs) throws SQLException {
        Date sqlDate = Date.valueOf(attendanceDate);

        // Trip 1: Load section context, active attendance codes, and roster + existing marks in ONE round-trip.
        SectionInfo section = null;
        Map<String, AttendanceCode> activeCodes = new LinkedHashMap<>();
        Map<Long, AttendanceCode> codesById = new LinkedHashMap<>();
        List<RosterExisting> roster = new ArrayList<>();

        try (PreparedStatement ps = connection.prepareStatement(BATCH_READ_SECTION_CODES_ROSTER)) {
            ps.setDate(1, sqlDate);
            ps.setDate(2, sqlDate);
            ps.setLong(3, sectionId);
            ps.setDate(4, sqlDate);
            ps.setLong(5, sectionId);
            ps.setDate(6, sqlDate);
            ps.setDate(7, sqlDate);

            // RS 1: section
            if (DailyAttendanceRollupService.advanceToNextResultSet(ps, ps.execute())) {
                try (ResultSet rs = ps.getResultSet()) {
                    if (rs.next()) {
                        section = mapSectionInfo(rs, attendanceDate);
                    }
                }
            }
            // RS 2: active attendance codes
            if (DailyAttendanceRollupService.advanceToNextResultSet(ps, ps.getMoreResults())) {
                try (ResultSet rs = ps.getResultSet()) {
                    while (rs.next()) {
                        AttendanceCode c = new AttendanceCode(
                                rs.getLong("id"),
                                rs.getString("code"),
                                rs.getString("label"),
                                rs.getString("category"),
                                rs.getBoolean("counts_as_present"),
                                rs.getBoolean("counts_for_count_day"),
                                rs.getBoolean("is_default_present"),
                                rs.getBoolean("requires_note"),
                                rs.getBoolean("teacher_selectable"),
                                rs.getInt("sort_order"),
                                rs.getBoolean("active"));
                        activeCodes.put(c.code().toUpperCase(Locale.ROOT), c);
                        codesById.put(c.id(), c);
                    }
                }
            }
            // RS 3: roster + existing marks
            if (DailyAttendanceRollupService.advanceToNextResultSet(ps, ps.getMoreResults())) {
                try (ResultSet rs = ps.getResultSet()) {
                    while (rs.next()) {
                        long codeId = rs.getLong("existing_code_id");
                        Long existingCodeId = rs.wasNull() ? null : codeId;
                        roster.add(new RosterExisting(
                                rs.getLong("student_id"),
                                rs.getBoolean("clerk_locked"),
                                existingCodeId,
                                rs.getString("existing_comment")));
                    }
                }
            }
        }

        if (section == null || !section.active()) {
            return SubmitResult.failure("Section was not found or is inactive.");
        }
        if (!section.takesAttendance()) {
            return SubmitResult.failure("This section does not take attendance.");
        }
        if (!section.inSession()) {
            return SubmitResult.failure(section.notInSessionReason());
        }

        AttendanceCode defaultPresent = activeCodes.values().stream()
                .filter(c -> c.defaultPresent() && c.teacherSelectable())
                .findFirst()
                .orElseGet(() -> activeCodes.values().stream()
                        .filter(c -> c.countsAsPresent() && c.teacherSelectable())
                        .findFirst()
                        .orElse(null));
        if (defaultPresent == null) {
            return SubmitResult.failure("Default Present attendance code is missing or inactive.");
        }

        List<Long> rosterStudentIds = new ArrayList<>(roster.size());
        List<UpsertMarkJson> toUpsert = new ArrayList<>(roster.size());
        int minutesPossible = section.instructionalMinutes();

        for (RosterExisting r : roster) {
            rosterStudentIds.add(r.studentId());
            if (r.clerkLocked()) {
                continue;
            }
            MarkInput input = inputs.get(r.studentId());
            boolean noInput = input == null || AttendanceDb.clean(input.code()) == null;
            if (noInput && r.existingCodeId() != null) {
                // Already marked and not touched this time: keep it, whoever set it.
                continue;
            }
            AttendanceCode resolvedCode;
            Integer requestedMinutes = null;
            String comment;
            if (noInput) {
                resolvedCode = defaultPresent;
                comment = r.existingComment();
            } else {
                String normalized = input.code().trim().toUpperCase(Locale.ROOT);
                resolvedCode = activeCodes.get(normalized);
                if (resolvedCode == null) {
                    return SubmitResult.failure("Unknown or inactive attendance code: " + normalized + ".");
                }
                if (r.existingCodeId() != null && r.existingCodeId() == resolvedCode.id()
                        && !resolvedCode.teacherSelectable()) {
                    // The desk's own code sent back unchanged (a stale form): the teacher did not change it.
                    continue;
                }
                if (!resolvedCode.teacherSelectable()) {
                    return SubmitResult.failure(
                            "Attendance code " + resolvedCode.code() + " can only be recorded by an attendance clerk.");
                }
                requestedMinutes = input.minutesPresent();
                if (requestedMinutes != null && (requestedMinutes < 0 || requestedMinutes > minutesPossible)) {
                    return SubmitResult.failure(
                            "Minutes present must be between 0 and " + minutesPossible + ".");
                }
                comment = input.hasComment() ? AttendanceDb.clean(input.comment()) : r.existingComment();
                if (comment != null && comment.length() > MAX_COMMENT_LENGTH) {
                    return SubmitResult.failure("A comment can be at most " + MAX_COMMENT_LENGTH + " characters.");
                }
            }
            int minutesPresent = requestedMinutes != null
                    ? requestedMinutes
                    : (resolvedCode.countsAsPresent() ? minutesPossible : 0);
            toUpsert.add(new UpsertMarkJson(
                    r.studentId(),
                    resolvedCode.id(),
                    minutesPresent,
                    minutesPossible,
                    comment,
                    noInput ? 0 : 1));
        }

        // Trip 2: locks + marks MERGE + accepted/locked read-back + submission MERGE + submission id.
        String rosterJson = AttendanceDb.sortedIdsJson(rosterStudentIds);
        toUpsert.sort((a, b) -> Long.compare(a.studentId(), b.studentId()));
        String marksJson = AttendanceDb.JSON.writeValueAsString(toUpsert);
        int saved = 0;
        List<Long> lockedIds = new ArrayList<>();
        Long submissionId = null;
        try (PreparedStatement ps = connection.prepareStatement(BATCH_WRITE_MARKS_AND_SUBMISSION)) {
            int p = 1;
            ps.setString(p++, rosterJson);
            ps.setDate(p++, sqlDate);
            ps.setString(p++, marksJson);
            ps.setLong(p++, sectionId);
            ps.setDate(p++, sqlDate);
            ps.setLong(p++, section.takenAtSchoolId());
            ps.setLong(p++, actorUserId);
            ps.setInt(p++, roster.size());
            ps.setInt(p, roster.size());
            boolean hasResult = ps.execute();
            // RS 1: accepted marks
            if (DailyAttendanceRollupService.advanceToNextResultSet(ps, hasResult)) {
                try (ResultSet rs = ps.getResultSet()) {
                    if (rs.next()) {
                        saved = rs.getInt(1);
                    }
                }
            }
            // RS 2: locked students
            if (DailyAttendanceRollupService.advanceToNextResultSet(ps, ps.getMoreResults())) {
                try (ResultSet rs = ps.getResultSet()) {
                    while (rs.next()) {
                        lockedIds.add(rs.getLong(1));
                    }
                }
            }
            // RS 3: submission id
            if (DailyAttendanceRollupService.advanceToNextResultSet(ps, ps.getMoreResults())) {
                try (ResultSet rs = ps.getResultSet()) {
                    if (rs.next()) {
                        submissionId = rs.getLong(1);
                    }
                }
            }
        }

        // Trips 3-4: Recompute daily rollups for all roster students in 2 batched round-trips (locks already held).
        if (!rosterStudentIds.isEmpty()) {
            rollupService.recomputeInTransaction(connection, attendanceDate, rosterStudentIds, true);
        }

        return SubmitResult.success(saved, lockedIds.size(), roster.size(), lockedIds, submissionId);
    }

    private static SectionInfo mapSectionInfo(ResultSet rs, LocalDate attendanceDate) throws SQLException {
        long id = rs.getLong("id");
        long offeringSchoolId = rs.getLong("school_id");
        long takenAtSchoolId = rs.getLong("taken_at_school_id");
        boolean takesAttendance = rs.getBoolean("takes_attendance");
        boolean active = rs.getBoolean("active");
        boolean weekend = DailyAttendanceRollupService.isWeekend(attendanceDate);
        Integer minutes = DailyAttendanceRollupService.resolveInSessionMinutes(rs, weekend);
        if (minutes == null) {
            return new SectionInfo(
                    id,
                    offeringSchoolId,
                    takenAtSchoolId,
                    takesAttendance,
                    active,
                    DailyAttendanceRollupService.DEFAULT_PERIOD_MINUTES,
                    false,
                    "This section is not in session on " + attendanceDate + ".");
        }
        return new SectionInfo(id, offeringSchoolId, takenAtSchoolId, takesAttendance, active, minutes, true, null);
    }
}
