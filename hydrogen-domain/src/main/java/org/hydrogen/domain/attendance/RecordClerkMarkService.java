package org.hydrogen.domain.attendance;

import java.sql.Connection;
import java.sql.Date;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Time;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import javax.sql.DataSource;

/**
 * Clerk / Attendance Desk mark recording, locking/unlocking, daily status override, and barcode check-in.
 *
 * <p>Clerks with {@code attendance.record_marks} at the target school may record ANY active attendance code
 * (including desk-only codes such as {@code E}, {@code TE}, {@code SR}, {@code ISS}, {@code OSS}), lock rows
 * ({@code clerk_locked = 1}) so later teacher submissions cannot overwrite them, unlock rows explicitly,
 * and process barcode check-ins ({@code source = 'barcode'}, {@code clerk_locked = 1}).
 */
public class RecordClerkMarkService {

    /** Input for recording one clerk mark across one or all scheduled sections for a student on a date. */
    public record ClerkMarkRequest(
            long studentId,
            LocalDate attendanceDate,
            String attendanceCode,
            List<Long> sectionIds,
            boolean lock,
            Integer minutesPresent,
            String comment,
            String source) {

        public static ClerkMarkRequest fullDay(
                long studentId, LocalDate attendanceDate, String attendanceCode, String comment) {
            return new ClerkMarkRequest(studentId, attendanceDate, attendanceCode, List.of(), true, null, comment, "clerk");
        }

        public static ClerkMarkRequest forSection(
                long studentId, long sectionId, LocalDate attendanceDate, String attendanceCode, boolean lock, String comment) {
            return new ClerkMarkRequest(
                    studentId, attendanceDate, attendanceCode, List.of(sectionId), lock, null, comment, "clerk");
        }
    }

    public record ClerkMarkResult(
            boolean ok,
            int updatedCount,
            DailyAttendanceRollupService.DailyAttendanceSummary dailyAttendance,
            String error) {

        static ClerkMarkResult success(int updatedCount, DailyAttendanceRollupService.DailyAttendanceSummary daily) {
            return new ClerkMarkResult(true, updatedCount, daily, null);
        }

        static ClerkMarkResult failure(String error) {
            return new ClerkMarkResult(false, 0, null, error);
        }
    }

    public record UnlockResult(boolean ok, int unlockedCount, String error) {}

    public record BarcodeCheckInResult(
            boolean ok,
            Long studentId,
            String sisId,
            String studentName,
            Long sectionId,
            String sectionLabel,
            String periodCode,
            String attendanceCode,
            int minutesPresent,
            int minutesPossible,
            DailyAttendanceRollupService.DailyAttendanceSummary dailyAttendance,
            String error) {

        static BarcodeCheckInResult failure(String error) {
            return new BarcodeCheckInResult(false, null, null, null, null, null, null, null, 0, 0, null, error);
        }
    }

    /** Result of a barcode check-out (early dismissal). */
    public record BarcodeCheckOutResult(
            boolean ok,
            Long studentId,
            String sisId,
            String studentName,
            int periodsUpdated,
            String attendanceCode,
            DailyAttendanceRollupService.DailyAttendanceSummary dailyAttendance,
            String error) {

        static BarcodeCheckOutResult failure(String error) {
            return new BarcodeCheckOutResult(false, null, null, null, 0, null, null, error);
        }
    }

    /**
     * The one answer a barcode scan gives for an unknown ID, a student outside the clerk's schools, or a student with
     * no class at them that day, so a scan can never reveal that a student exists, let alone their name.
     */
    public static final String NO_MATCH_AT_YOUR_SCHOOLS = "No match for that ID at your schools.";

    /** A scanned ID longer than this is a miss (the generic answer), never truncated. */
    static final int MAX_SCANNED_ID_LENGTH = 64;

    record ScheduledSectionTarget(
            long sectionId,
            long offeringSchoolId,
            Long hostSchoolId,
            long takenAtSchoolId,
            String courseCode,
            String courseTitle,
            String sectionNumber,
            String periodCode,
            LocalTime startsAt,
            LocalTime endsAt,
            int instructionalMinutes) {

        String label() {
            return courseCode + " §" + sectionNumber + (periodCode != null ? " (" + periodCode + ")" : "");
        }
    }

    private record ClerkUpsertJson(
            long studentId,
            long sectionId,
            long schoolId,
            long attendanceCodeId,
            int minutesPresent,
            int minutesPossible,
            String comment,
            String source,
            int clerkLocked) {}

    private static final String SELECT_STUDENT_SCHEDULED_SECTIONS = """
            SELECT s.id AS section_id,
                   s.school_id,
                   s.host_school_id,
                   COALESCE(s.host_school_id, s.school_id) AS taken_at_school_id,
                   c.course_code,
                   c.title AS course_title,
                   s.section_number,
                   s.rotation_day_code,
                   s.bell_period_id,
                   COALESCE(rbp.code, bp.code) AS effective_period_code,
                   COALESCE(rbp.starts_at, bp.starts_at) AS effective_starts_at,
                   COALESCE(rbp.ends_at, bp.ends_at) AS effective_ends_at,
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
            FROM dbo.student_schedules ss
            JOIN dbo.sections s ON s.id = ss.section_id
            JOIN dbo.courses c ON c.id = s.course_id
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
            OUTER APPLY (
                SELECT TOP (1) cal.day_type, cal.rotation
                FROM dbo.calendar_days cal
                WHERE cal.calendar_date = ?
                  AND (cal.school_id = COALESCE(s.host_school_id, s.school_id) OR cal.school_id IS NULL)
                ORDER BY CASE WHEN cal.school_id IS NOT NULL THEN 0 ELSE 1 END, cal.id
            ) cd
            WHERE ss.student_id = ?
              AND ss.status = N'active'
              AND ss.start_date <= ?
              AND (ss.end_date IS NULL OR ss.end_date >= ?)
              AND s.active = 1
              AND s.takes_attendance = 1
              AND (s.term_id IS NULL OR (t.starts_on <= ? AND t.ends_on >= ?))
            ORDER BY COALESCE(rbp.sort_order, bp.sort_order, 999), s.id
            """;

    private static final String MERGE_CLERK_MARKS = """
            MERGE dbo.attendance_records WITH (HOLDLOCK) AS target
            USING (
                SELECT student_id, section_id, school_id, attendance_code_id,
                       minutes_present, minutes_possible, comment, source, clerk_locked
                FROM OPENJSON(?) WITH (
                    student_id BIGINT '$.studentId',
                    section_id BIGINT '$.sectionId',
                    school_id BIGINT '$.schoolId',
                    attendance_code_id BIGINT '$.attendanceCodeId',
                    minutes_present INT '$.minutesPresent',
                    minutes_possible INT '$.minutesPossible',
                    comment NVARCHAR(400) '$.comment',
                    source NVARCHAR(24) '$.source',
                    clerk_locked BIT '$.clerkLocked'
                )
            ) AS src
               ON target.student_id = src.student_id
              AND target.section_id = src.section_id
              AND target.attendance_date = ?
            WHEN MATCHED THEN
                UPDATE SET
                    school_id = src.school_id,
                    attendance_code_id = src.attendance_code_id,
                    minutes_present = src.minutes_present,
                    minutes_possible = src.minutes_possible,
                    comment = COALESCE(src.comment, target.comment),
                    source = src.source,
                    recorded_by_user_id = ?,
                    recorded_at = SYSUTCDATETIME(),
                    clerk_locked = src.clerk_locked,
                    locked_by_user_id = CASE WHEN src.clerk_locked = 1 THEN ? ELSE NULL END,
                    locked_at = CASE WHEN src.clerk_locked = 1 THEN SYSUTCDATETIME() ELSE NULL END,
                    updated_at = SYSUTCDATETIME()
            WHEN NOT MATCHED THEN
                INSERT (student_id, section_id, school_id, attendance_date, attendance_code_id,
                        minutes_present, minutes_possible, comment, source, recorded_by_user_id,
                        recorded_at, clerk_locked, locked_by_user_id, locked_at, created_at, updated_at)
                VALUES (src.student_id, src.section_id, src.school_id, ?, src.attendance_code_id,
                        src.minutes_present, src.minutes_possible, src.comment, src.source, ?,
                        SYSUTCDATETIME(), src.clerk_locked,
                        CASE WHEN src.clerk_locked = 1 THEN ? ELSE NULL END,
                        CASE WHEN src.clerk_locked = 1 THEN SYSUTCDATETIME() ELSE NULL END,
                        SYSUTCDATETIME(), SYSUTCDATETIME());
            """;

    /**
     * An excuse's write: like {@link #MERGE_CLERK_MARKS}, but an existing mark is replaced only when its code does
     * not count as present, so a period the student attended (P, T, ...) keeps its mark. Same parameters.
     */
    private static final String MERGE_EXCUSE_MARKS = """
            MERGE dbo.attendance_records WITH (HOLDLOCK) AS target
            USING (
                SELECT student_id, section_id, school_id, attendance_code_id,
                       minutes_present, minutes_possible, comment, source, clerk_locked
                FROM OPENJSON(?) WITH (
                    student_id BIGINT '$.studentId',
                    section_id BIGINT '$.sectionId',
                    school_id BIGINT '$.schoolId',
                    attendance_code_id BIGINT '$.attendanceCodeId',
                    minutes_present INT '$.minutesPresent',
                    minutes_possible INT '$.minutesPossible',
                    comment NVARCHAR(400) '$.comment',
                    source NVARCHAR(24) '$.source',
                    clerk_locked BIT '$.clerkLocked'
                )
            ) AS src
               ON target.student_id = src.student_id
              AND target.section_id = src.section_id
              AND target.attendance_date = ?
            WHEN MATCHED AND target.attendance_code_id <> src.attendance_code_id
                         AND NOT EXISTS (
                             SELECT 1 FROM dbo.attendance_codes present_code
                             WHERE present_code.id = target.attendance_code_id
                               AND present_code.counts_as_present = 1)
                         /*AUTOMATIC*/ THEN
                UPDATE SET
                    school_id = src.school_id,
                    attendance_code_id = src.attendance_code_id,
                    minutes_present = src.minutes_present,
                    minutes_possible = src.minutes_possible,
                    comment = src.comment,
                    source = src.source,
                    recorded_by_user_id = ?,
                    recorded_at = SYSUTCDATETIME(),
                    clerk_locked = CASE WHEN target.clerk_locked = 1 OR src.clerk_locked = 1 THEN 1 ELSE 0 END,
                    locked_by_user_id = CASE WHEN target.clerk_locked = 1 THEN target.locked_by_user_id
                                             WHEN src.clerk_locked = 1 THEN ? ELSE NULL END,
                    locked_at = CASE WHEN target.clerk_locked = 1 THEN target.locked_at
                                     WHEN src.clerk_locked = 1 THEN SYSUTCDATETIME() ELSE NULL END,
                    updated_at = SYSUTCDATETIME()
            WHEN NOT MATCHED THEN
                INSERT (student_id, section_id, school_id, attendance_date, attendance_code_id,
                        minutes_present, minutes_possible, comment, source, recorded_by_user_id,
                        recorded_at, clerk_locked, locked_by_user_id, locked_at, created_at, updated_at)
                VALUES (src.student_id, src.section_id, src.school_id, ?, src.attendance_code_id,
                        src.minutes_present, src.minutes_possible, src.comment, src.source, ?,
                        SYSUTCDATETIME(), src.clerk_locked,
                        CASE WHEN src.clerk_locked = 1 THEN ? ELSE NULL END,
                        CASE WHEN src.clerk_locked = 1 THEN SYSUTCDATETIME() ELSE NULL END,
                        SYSUTCDATETIME(), SYSUTCDATETIME());
            SELECT @@ROWCOUNT;
            """;

    /**
     * The automatic excuse write (the 05:00 step and the nightly catch-up): like {@link #MERGE_EXCUSE_MARKS}, but it
     * replaces only an unlocked TEACHER mark. A desk, barcode or excuse row, or any locked row, is never touched, so a
     * desk mark recorded after approval stands, and a second excuse on the same day (or a rerun) changes nothing.
     */
    private static final String MERGE_AUTOMATIC_EXCUSE_MARKS = MERGE_EXCUSE_MARKS.replace(
            "/*AUTOMATIC*/", "AND target.source = N'teacher' AND target.clerk_locked = 0");

    private final AttendanceAccessService accessService;
    private final AttendanceCodeRepository codeRepository;
    private final DailyAttendanceRollupService rollupService;
    private final AttendanceSettings settings;

    public RecordClerkMarkService(
            AttendanceAccessService accessService,
            AttendanceCodeRepository codeRepository,
            DailyAttendanceRollupService rollupService) {
        this.accessService = Objects.requireNonNull(accessService, "accessService");
        this.codeRepository = Objects.requireNonNull(codeRepository, "codeRepository");
        this.rollupService = Objects.requireNonNull(rollupService, "rollupService");
        this.settings = rollupService.settings();
    }

    /** Records clerk-verified attendance mark(s), locking against teacher overwrite when {@code request.lock()} is true. */
    public ClerkMarkResult recordMark(DataSource ds, long actorUserId, ClerkMarkRequest request) {
        Objects.requireNonNull(ds, "ds");
        if (actorUserId <= 0 || request == null || request.studentId() <= 0 || request.attendanceDate() == null) {
            return ClerkMarkResult.failure("Student, date, and signed-in clerk are required.");
        }
        AttendanceAccessService.SchoolAccess writeAccess = accessService.clerkWriteAccess(ds, actorUserId);
        if (!writeAccess.hasAny()) {
            return ClerkMarkResult.failure("You do not have permission to record attendance clerk marks.");
        }

        String normalizedCode = AttendanceCodeRepository.normalizeCode(request.attendanceCode());
        if (normalizedCode == null) {
            return ClerkMarkResult.failure("Select an attendance code.");
        }
        String source = AttendanceDb.clean(request.source());
        if (source == null) {
            source = "clerk";
        }
        final String effectiveSource = source;

        ClerkMarkResult result = AttendanceDb.auditedInTransaction(ds, actorUserId, connection -> {
            AttendanceDb.lockStudentDay(ds, request.studentId(), request.attendanceDate());
            Map<String, AttendanceCode> codes = codeRepository.activeByCode(connection);
            AttendanceCode code = codes.get(normalizedCode);
            if (code == null) {
                return ClerkMarkResult.failure("Attendance code is invalid or inactive: " + normalizedCode + ".");
            }

            List<ScheduledSectionTarget> allScheduled =
                    loadScheduledSectionsForStudent(connection, request.studentId(), request.attendanceDate());
            List<ScheduledSectionTarget> targets;
            boolean explicitSections = request.sectionIds() != null && !request.sectionIds().isEmpty();
            if (explicitSections) {
                Set<Long> wanted = new LinkedHashSet<>(request.sectionIds());
                targets = allScheduled.stream().filter(s -> wanted.contains(s.sectionId())).toList();
                // A section the student is scheduled in on the date but which the rotation calendar leaves out
                // (a make-up day, a calendar not yet loaded) may still be marked when named explicitly. A
                // section the student has no active schedule row in on the date may not.
                if (targets.size() < wanted.size()) {
                    Set<Long> found = new LinkedHashSet<>();
                    targets.forEach(t -> found.add(t.sectionId()));
                    List<ScheduledSectionTarget> merged = new ArrayList<>(targets);
                    for (Long secId : wanted) {
                        if (!found.contains(secId)) {
                            ScheduledSectionTarget explicit = loadExplicitScheduledSection(
                                    connection, request.studentId(), secId, request.attendanceDate());
                            if (explicit == null) {
                                return ClerkMarkResult.failure(
                                        "This student is not scheduled in that class on " + request.attendanceDate() + ".");
                            }
                            merged.add(explicit);
                        }
                    }
                    targets = merged;
                }
                // Every section named explicitly must be at a school the clerk covers.
                for (ScheduledSectionTarget t : targets) {
                    if (!covers(writeAccess, t)) {
                        return ClerkMarkResult.failure(
                                "You do not have attendance clerk access for one or more selected sections.");
                    }
                }
            } else {
                // A full-day mark covers the student's classes at the clerk's schools; a cross-campus class at a
                // building the clerk does not serve is left to that building's desk.
                targets = allScheduled.stream().filter(t -> covers(writeAccess, t)).toList();
            }

            if (targets.isEmpty()) {
                return ClerkMarkResult.failure("No scheduled attendance sections at your schools were found for this "
                        + "student on " + request.attendanceDate() + ".");
            }

            String cleanedComment = AttendanceDb.clean(request.comment());
            if (cleanedComment != null && cleanedComment.length() > 400) {
                return ClerkMarkResult.failure("The comment can be at most 400 characters.");
            }
            List<ClerkUpsertJson> rows = new ArrayList<>(targets.size());
            for (ScheduledSectionTarget t : targets) {
                int possible = t.instructionalMinutes();
                Integer requestedMins = request.minutesPresent();
                if (requestedMins != null && (requestedMins < 0 || requestedMins > possible)) {
                    return ClerkMarkResult.failure("Minutes present must be between 0 and " + possible + ".");
                }
                int present = requestedMins != null ? requestedMins : (code.countsAsPresent() ? possible : 0);
                rows.add(new ClerkUpsertJson(
                        request.studentId(),
                        t.sectionId(),
                        t.takenAtSchoolId(),
                        code.id(),
                        present,
                        possible,
                        cleanedComment,
                        effectiveSource,
                        request.lock() ? 1 : 0));
            }

            upsertClerkRows(connection, actorUserId, request.attendanceDate(), rows);
            rollupService.recomputeInTransaction(
                    connection, request.attendanceDate(), List.of(request.studentId()), true);
            return ClerkMarkResult.success(rows.size(), null);
        });

        if (!result.ok()) {
            return result;
        }
        var daily = rollupService.findDailyAttendance(ds, request.studentId(), request.attendanceDate()).orElse(null);
        return ClerkMarkResult.success(result.updatedCount(), daily);
    }

    /** Explicitly removes the clerk lock on one period attendance row so teachers may edit it again. */
    public UnlockResult unlockMark(
            DataSource ds, long actorUserId, long studentId, long sectionId, LocalDate attendanceDate) {
        Objects.requireNonNull(ds, "ds");
        if (actorUserId <= 0 || studentId <= 0 || sectionId <= 0 || attendanceDate == null) {
            return new UnlockResult(false, 0, "Student, section, date, and clerk are required.");
        }
        AttendanceAccessService.SchoolAccess writeAccess = accessService.clerkWriteAccess(ds, actorUserId);
        if (!writeAccess.hasAny()) {
            return new UnlockResult(false, 0, "You do not have permission to unlock attendance marks.");
        }
        return AttendanceDb.auditedInTransaction(ds, actorUserId, connection -> {
            ScheduledSectionTarget section = loadExplicitSection(connection, sectionId);
            if (section == null) {
                return new UnlockResult(false, 0, "Section was not found.");
            }
            boolean allowed = writeAccess.covers(section.offeringSchoolId())
                    || (section.hostSchoolId() != null && writeAccess.covers(section.hostSchoolId()));
            if (!allowed) {
                return new UnlockResult(false, 0, "You do not have attendance clerk access for this section.");
            }
            try (PreparedStatement ps = connection.prepareStatement("""
                    UPDATE dbo.attendance_records
                    SET clerk_locked = 0,
                        locked_by_user_id = NULL,
                        locked_at = NULL,
                        updated_at = SYSUTCDATETIME()
                    WHERE student_id = ?
                      AND section_id = ?
                      AND attendance_date = ?
                    """)) {
                ps.setLong(1, studentId);
                ps.setLong(2, sectionId);
                ps.setDate(3, Date.valueOf(attendanceDate));
                int updated = ps.executeUpdate();
                return new UnlockResult(true, updated, null);
            }
        });
    }

    /** Sets a clerk daily override on {@code dbo.daily_attendances} that survives future rollup runs. */
    public ClerkMarkResult overrideDailyStatus(
            DataSource ds,
            long actorUserId,
            long studentId,
            LocalDate attendanceDate,
            String overrideCode,
            String dailyStatus) {
        Objects.requireNonNull(ds, "ds");
        AttendanceAccessService.SchoolAccess writeAccess = accessService.clerkWriteAccess(ds, actorUserId);
        if (!writeAccess.hasAny()) {
            return ClerkMarkResult.failure("You do not have permission to override daily attendance.");
        }
        String normalizedCode = AttendanceCodeRepository.normalizeCode(overrideCode);
        if (normalizedCode == null) {
            return ClerkMarkResult.failure("An override attendance code is required.");
        }

        ClerkMarkResult res = AttendanceDb.auditedInTransaction(ds, actorUserId, connection -> {
            AttendanceDb.lockStudentDay(ds, studentId, attendanceDate);
            AttendanceCode code = codeRepository.activeByCode(connection).get(normalizedCode);
            if (code == null) {
                return ClerkMarkResult.failure("Attendance code is invalid or inactive: " + normalizedCode + ".");
            }
            Long homeSchoolId = findStudentHomeSchool(connection, studentId, attendanceDate);
            if (homeSchoolId == null) {
                return ClerkMarkResult.failure("Student was not found.");
            }
            if (!writeAccess.covers(homeSchoolId)) {
                return ClerkMarkResult.failure("You do not have clerk access at the student's home school.");
            }
            String resolvedStatus = AttendanceDb.clean(dailyStatus);
            if (resolvedStatus == null) {
                resolvedStatus = switch (code.category()) {
                    case "present", "school_related" -> "present";
                    case "tardy", "tardy_excused" -> "tardy";
                    case "absent_excused" -> "absent_excused";
                    default -> "absent_unexcused";
                };
            }
            Date sqlDate = Date.valueOf(attendanceDate);
            try (PreparedStatement ps = connection.prepareStatement("""
                    MERGE dbo.daily_attendances WITH (HOLDLOCK) AS target
                    USING (SELECT ? AS student_id, ? AS attendance_date) AS src
                       ON target.student_id = src.student_id
                      AND target.attendance_date = src.attendance_date
                    WHEN MATCHED THEN
                        UPDATE SET
                            daily_status = ?,
                            clerk_override = 1,
                            override_code_id = ?,
                            override_by_user_id = ?,
                            updated_at = SYSUTCDATETIME()
                    WHEN NOT MATCHED THEN
                        INSERT (student_id, home_school_id, attendance_date, daily_status,
                                minutes_present, minutes_scheduled, attendance_ratio,
                                clerk_override, override_code_id, override_by_user_id, computed_at, updated_at)
                        VALUES (?, ?, ?, ?, 0, 0, 0.0000, 1, ?, ?, SYSUTCDATETIME(), SYSUTCDATETIME());
                    """)) {
                ps.setLong(1, studentId);
                ps.setDate(2, sqlDate);
                ps.setString(3, resolvedStatus);
                ps.setLong(4, code.id());
                ps.setLong(5, actorUserId);
                ps.setLong(6, studentId);
                ps.setLong(7, homeSchoolId);
                ps.setDate(8, sqlDate);
                ps.setString(9, resolvedStatus);
                ps.setLong(10, code.id());
                ps.setLong(11, actorUserId);
                ps.executeUpdate();
            }
            return ClerkMarkResult.success(1, null);
        });
        if (!res.ok()) {
            return res;
        }
        return ClerkMarkResult.success(
                1, rollupService.findDailyAttendance(ds, studentId, attendanceDate).orElse(null));
    }

    /**
     * Barcode check-in / tardy scan: looks up the student by {@code sis_id}, locates their current scheduled
     * period at {@code scanTime}, writes a clerk-locked {@code source = 'barcode'} period mark, and triggers
     * daily rollup recomputation.
     */
    public BarcodeCheckInResult recordBarcodeCheckIn(
            DataSource ds,
            long actorUserId,
            Long schoolId,
            String sisId,
            LocalDate attendanceDate,
            LocalTime scanTime,
            String reasonCode,
            String comment) {
        Objects.requireNonNull(ds, "ds");
        String cleanedSisId = AttendanceDb.clean(sisId);
        if (actorUserId <= 0 || cleanedSisId == null || attendanceDate == null) {
            return BarcodeCheckInResult.failure("Student ID and attendance date are required.");
        }
        AttendanceAccessService.SchoolAccess writeAccess = accessService.clerkWriteAccess(ds, actorUserId);
        if (!writeAccess.hasAny()) {
            return BarcodeCheckInResult.failure("You do not have permission to record barcode check-ins.");
        }
        if (schoolId != null && !writeAccess.covers(schoolId)) {
            return BarcodeCheckInResult.failure("You do not have attendance clerk access at this school.");
        }
        LocalTime effectiveTime = scanTime != null ? scanTime : settings.now();
        StudentLookup found = findStudentInScope(ds, cleanedSisId, writeAccess, attendanceDate);
        if (found == null) {
            return BarcodeCheckInResult.failure(NO_MATCH_AT_YOUR_SCHOOLS);
        }

        BarcodeCheckInResult result = AttendanceDb.auditedInTransaction(ds, actorUserId, connection -> {
            AttendanceDb.lockStudentDay(ds, found.id(), attendanceDate);
            StudentLookup student = found;

            List<ScheduledSectionTarget> scheduled =
                    loadScheduledSectionsForStudent(connection, student.id(), attendanceDate);
            List<ScheduledSectionTarget> eligible = scheduled.stream()
                    .filter(s -> schoolId == null
                            || s.takenAtSchoolId() == schoolId
                            || s.offeringSchoolId() == schoolId)
                    .filter(s -> writeAccess.covers(s.offeringSchoolId())
                            || (s.hostSchoolId() != null && writeAccess.covers(s.hostSchoolId())))
                    .toList();

            if (eligible.isEmpty()) {
                return BarcodeCheckInResult.failure(NO_MATCH_AT_YOUR_SCHOOLS);
            }

            ScheduledSectionTarget target = selectCurrentPeriod(eligible, effectiveTime);
            Map<String, AttendanceCode> codes = codeRepository.activeByCode(connection);

            AttendanceCode resolvedCode;
            String normalizedReason = AttendanceCodeRepository.normalizeCode(reasonCode);
            if (normalizedReason != null) {
                resolvedCode = codes.get(normalizedReason);
                if (resolvedCode == null) {
                    return BarcodeCheckInResult.failure("Unknown or inactive attendance code: " + normalizedReason + ".");
                }
            } else {
                boolean arrivedAfterStart = target.startsAt() != null && effectiveTime.isAfter(target.startsAt());
                resolvedCode = arrivedAfterStart
                        ? codes.getOrDefault("T", codes.values().stream()
                                .filter(AttendanceCode::isTardy)
                                .findFirst()
                                .orElse(codes.get("P")))
                        : codes.getOrDefault("P", codes.values().stream()
                                .filter(AttendanceCode::defaultPresent)
                                .findFirst()
                                .orElse(null));
                if (resolvedCode == null) {
                    return BarcodeCheckInResult.failure("Default barcode check-in attendance code is missing.");
                }
            }

            int possible = target.instructionalMinutes();
            int present;
            if (!resolvedCode.countsAsPresent()) {
                present = 0;
            } else if (resolvedCode.isTardy() && target.startsAt() != null && effectiveTime.isAfter(target.startsAt())) {
                long lateMinutes = Duration.between(target.startsAt(), effectiveTime).toMinutes();
                present = (int) Math.max(0, possible - Math.max(0, lateMinutes));
            } else {
                present = possible;
            }

            String resolvedComment = AttendanceDb.clean(comment);
            if (resolvedComment != null && resolvedComment.length() > 400) {
                return BarcodeCheckInResult.failure("The comment can be at most 400 characters.");
            }
            if (resolvedComment == null) {
                resolvedComment = "Barcode check-in at " + effectiveTime.toString();
            }

            upsertClerkRows(
                    connection,
                    actorUserId,
                    attendanceDate,
                    List.of(new ClerkUpsertJson(
                            student.id(),
                            target.sectionId(),
                            target.takenAtSchoolId(),
                            resolvedCode.id(),
                            present,
                            possible,
                            resolvedComment,
                            "barcode",
                            1)));
            rollupService.recomputeInTransaction(connection, attendanceDate, List.of(student.id()), true);

            return new BarcodeCheckInResult(
                    true,
                    student.id(),
                    student.sisId(),
                    student.displayName(),
                    target.sectionId(),
                    target.label(),
                    target.periodCode(),
                    resolvedCode.code(),
                    present,
                    possible,
                    null,
                    null);
        });

        if (!result.ok()) {
            return result;
        }
        var daily = rollupService.findDailyAttendance(ds, result.studentId(), attendanceDate).orElse(null);
        return new BarcodeCheckInResult(
                true,
                result.studentId(),
                result.sisId(),
                result.studentName(),
                result.sectionId(),
                result.sectionLabel(),
                result.periodCode(),
                result.attendanceCode(),
                result.minutesPresent(),
                result.minutesPossible(),
                daily,
                null);
    }

    /**
     * Barcode check-out (early dismissal): finds the student the same scoped way as a check-in, cuts the period in
     * progress at {@code scanTime} short (present for the minutes already attended, keeping a present mark's code),
     * and writes {@code reasonCode} (default: the first active excused-absence code) as a clerk-locked
     * {@code source = 'barcode'} mark on every later class at the clerk's schools that day. Earlier periods are not
     * touched.
     */
    public BarcodeCheckOutResult recordBarcodeCheckOut(
            DataSource ds,
            long actorUserId,
            Long schoolId,
            String sisId,
            LocalDate attendanceDate,
            LocalTime scanTime,
            String reasonCode,
            String comment) {
        Objects.requireNonNull(ds, "ds");
        String cleanedSisId = AttendanceDb.clean(sisId);
        if (actorUserId <= 0 || cleanedSisId == null || attendanceDate == null) {
            return BarcodeCheckOutResult.failure("Student ID and attendance date are required.");
        }
        AttendanceAccessService.SchoolAccess writeAccess = accessService.clerkWriteAccess(ds, actorUserId);
        if (!writeAccess.hasAny()) {
            return BarcodeCheckOutResult.failure("You do not have permission to record barcode check-outs.");
        }
        if (schoolId != null && !writeAccess.covers(schoolId)) {
            return BarcodeCheckOutResult.failure("You do not have attendance clerk access at this school.");
        }
        String resolvedComment = AttendanceDb.clean(comment);
        if (resolvedComment != null && resolvedComment.length() > 400) {
            return BarcodeCheckOutResult.failure("The comment can be at most 400 characters.");
        }
        LocalTime at = scanTime != null ? scanTime : settings.now();
        StudentLookup student = findStudentInScope(ds, cleanedSisId, writeAccess, attendanceDate);
        if (student == null) {
            return BarcodeCheckOutResult.failure(NO_MATCH_AT_YOUR_SCHOOLS);
        }
        String note = resolvedComment != null ? resolvedComment : "Barcode check-out at " + at;

        BarcodeCheckOutResult result = AttendanceDb.auditedInTransaction(ds, actorUserId, connection -> {
            AttendanceDb.lockStudentDay(ds, student.id(), attendanceDate);
            List<ScheduledSectionTarget> eligible = loadScheduledSectionsForStudent(connection, student.id(), attendanceDate)
                    .stream()
                    .filter(s -> schoolId == null || s.takenAtSchoolId() == schoolId || s.offeringSchoolId() == schoolId)
                    .filter(s -> covers(writeAccess, s))
                    .toList();
            if (eligible.isEmpty()) {
                return BarcodeCheckOutResult.failure(NO_MATCH_AT_YOUR_SCHOOLS);
            }
            Map<String, AttendanceCode> codes = codeRepository.activeByCode(connection);
            String normalizedReason = AttendanceCodeRepository.normalizeCode(reasonCode);
            AttendanceCode reason = normalizedReason != null
                    ? codes.get(normalizedReason)
                    : codes.values().stream().filter(AttendanceCode::isAbsentExcused).findFirst().orElse(null);
            if (reason == null) {
                return BarcodeCheckOutResult.failure(normalizedReason != null
                        ? "Unknown or inactive attendance code: " + normalizedReason + "."
                        : "No active excused-absence code is set up for check-outs.");
            }
            AttendanceCode defaultPresent = codes.values().stream()
                    .filter(AttendanceCode::defaultPresent).findFirst().orElse(codes.get("P"));
            Map<Long, Long> existingCodes = existingCodeIds(connection, student.id(), attendanceDate);
            Map<Long, AttendanceCode> codesById = new java.util.HashMap<>();
            codes.values().forEach(c -> codesById.put(c.id(), c));

            List<ClerkUpsertJson> rows = new ArrayList<>();
            for (ScheduledSectionTarget t : eligible) {
                int possible = t.instructionalMinutes();
                boolean inProgress = t.startsAt() != null && t.endsAt() != null
                        && !at.isBefore(t.startsAt()) && at.isBefore(t.endsAt());
                boolean later = t.startsAt() != null && !at.isAfter(t.startsAt()) && !inProgress;
                if (inProgress) {
                    Long existing = existingCodes.get(t.sectionId());
                    AttendanceCode kept = existing == null ? defaultPresent : codesById.get(existing);
                    if (kept == null || !kept.countsAsPresent()) {
                        continue; // marked absent for this period already: leave it
                    }
                    int attended = (int) Math.max(0, Math.min(possible, Duration.between(t.startsAt(), at).toMinutes()));
                    rows.add(new ClerkUpsertJson(student.id(), t.sectionId(), t.takenAtSchoolId(), kept.id(),
                            attended, possible, note, "barcode", 1));
                } else if (later) {
                    rows.add(new ClerkUpsertJson(student.id(), t.sectionId(), t.takenAtSchoolId(), reason.id(),
                            reason.countsAsPresent() ? possible : 0, possible, note, "barcode", 1));
                }
            }
            if (rows.isEmpty()) {
                return BarcodeCheckOutResult.failure("No classes remain today after " + at + ".");
            }
            upsertClerkRows(connection, actorUserId, attendanceDate, rows);
            rollupService.recomputeInTransaction(connection, attendanceDate, List.of(student.id()), true);
            return new BarcodeCheckOutResult(
                    true, student.id(), student.sisId(), student.displayName(), rows.size(), reason.code(), null, null);
        });
        if (!result.ok()) {
            return result;
        }
        return new BarcodeCheckOutResult(true, result.studentId(), result.sisId(), result.studentName(),
                result.periodsUpdated(), result.attendanceCode(),
                rollupService.findDailyAttendance(ds, result.studentId(), attendanceDate).orElse(null), null);
    }

    /**
     * An approved excuse's write for one student and date: only periods that have no mark, or whose mark does not
     * count as present, take {@code code}; an existing lock is never lowered. With {@code automatic} (no clerk at the
     * keyboard), only empty periods and unlocked teacher absences are filled. Returns the rows written.
     */
    int upsertExcuseRowsInTransaction(
            Connection connection,
            long actorUserId,
            LocalDate attendanceDate,
            long studentId,
            List<ScheduledSectionTarget> targets,
            AttendanceCode code,
            String comment,
            boolean lock,
            boolean automatic) throws SQLException {
        if (targets.isEmpty()) {
            return 0;
        }
        List<ClerkUpsertJson> rows = new ArrayList<>(targets.size());
        for (ScheduledSectionTarget t : targets) {
            int possible = t.instructionalMinutes();
            rows.add(new ClerkUpsertJson(studentId, t.sectionId(), t.takenAtSchoolId(), code.id(),
                    code.countsAsPresent() ? possible : 0, possible, comment, "excuse", lock ? 1 : 0));
        }
        rows.sort((a, b) -> Long.compare(a.sectionId(), b.sectionId()));
        Date sqlDate = Date.valueOf(attendanceDate);
        try (PreparedStatement ps = connection.prepareStatement(automatic ? MERGE_AUTOMATIC_EXCUSE_MARKS : MERGE_EXCUSE_MARKS)) {
            ps.setString(1, AttendanceDb.JSON.writeValueAsString(rows));
            ps.setDate(2, sqlDate);
            ps.setLong(3, actorUserId);
            ps.setLong(4, actorUserId);
            ps.setDate(5, sqlDate);
            ps.setLong(6, actorUserId);
            ps.setLong(7, actorUserId);
            if (DailyAttendanceRollupService.advanceToNextResultSet(ps, ps.execute())) {
                try (ResultSet rs = ps.getResultSet()) {
                    return rs.next() ? rs.getInt(1) : 0;
                }
            }
            return 0;
        }
    }

    /** Whether the clerk's schools cover the section's offering or host school. */
    static boolean coversSection(AttendanceAccessService.SchoolAccess access, ScheduledSectionTarget t) {
        return covers(access, t);
    }

    private static Map<Long, Long> existingCodeIds(Connection connection, long studentId, LocalDate date)
            throws SQLException {
        Map<Long, Long> bySection = new java.util.HashMap<>();
        try (PreparedStatement ps = connection.prepareStatement(
                "SELECT section_id, attendance_code_id FROM dbo.attendance_records WHERE student_id = ? AND attendance_date = ?")) {
            ps.setLong(1, studentId);
            ps.setDate(2, Date.valueOf(date));
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    bySection.put(rs.getLong(1), rs.getLong(2));
                }
            }
        }
        return bySection;
    }

    List<ScheduledSectionTarget> loadScheduledSectionsForStudent(
            Connection connection, long studentId, LocalDate attendanceDate) throws SQLException {
        Date sqlDate = Date.valueOf(attendanceDate);
        boolean weekend = DailyAttendanceRollupService.isWeekend(attendanceDate);
        List<ScheduledSectionTarget> result = new ArrayList<>();
        try (PreparedStatement ps = connection.prepareStatement(SELECT_STUDENT_SCHEDULED_SECTIONS)) {
            ps.setDate(1, sqlDate);
            ps.setDate(2, sqlDate);
            ps.setLong(3, studentId);
            ps.setDate(4, sqlDate);
            ps.setDate(5, sqlDate);
            ps.setDate(6, sqlDate);
            ps.setDate(7, sqlDate);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    Integer minutes = DailyAttendanceRollupService.resolveInSessionMinutes(rs, weekend);
                    if (minutes == null) {
                        continue;
                    }
                    long hostRaw = rs.getLong("host_school_id");
                    Long hostSchoolId = rs.wasNull() ? null : hostRaw;
                    Time starts = rs.getTime("effective_starts_at");
                    Time ends = rs.getTime("effective_ends_at");
                    result.add(new ScheduledSectionTarget(
                            rs.getLong("section_id"),
                            rs.getLong("school_id"),
                            hostSchoolId,
                            rs.getLong("taken_at_school_id"),
                            rs.getString("course_code"),
                            rs.getString("course_title"),
                            rs.getString("section_number"),
                            rs.getString("effective_period_code"),
                            starts == null ? null : starts.toLocalTime(),
                            ends == null ? null : ends.toLocalTime(),
                            minutes));
                }
            }
        }
        return result;
    }

    private static void upsertClerkRows(
            Connection connection, long actorUserId, LocalDate attendanceDate, List<ClerkUpsertJson> rows)
            throws SQLException {
        Date sqlDate = Date.valueOf(attendanceDate);
        String json = AttendanceDb.JSON.writeValueAsString(rows);
        try (PreparedStatement ps = connection.prepareStatement(MERGE_CLERK_MARKS)) {
            ps.setString(1, json);
            ps.setDate(2, sqlDate);
            ps.setLong(3, actorUserId);
            ps.setLong(4, actorUserId);
            ps.setDate(5, sqlDate);
            ps.setLong(6, actorUserId);
            ps.setLong(7, actorUserId);
            ps.executeUpdate();
        }
    }

    private static ScheduledSectionTarget selectCurrentPeriod(
            List<ScheduledSectionTarget> eligible, LocalTime scanTime) {
        // 1. Exact active period window: starts_at <= scanTime < ends_at
        for (ScheduledSectionTarget t : eligible) {
            if (t.startsAt() != null && t.endsAt() != null
                    && !scanTime.isBefore(t.startsAt())
                    && scanTime.isBefore(t.endsAt())) {
                return t;
            }
        }
        // 2. Nearest period by start time
        ScheduledSectionTarget closest = null;
        long bestDistance = Long.MAX_VALUE;
        for (ScheduledSectionTarget t : eligible) {
            if (t.startsAt() != null) {
                long distance = Math.abs(Duration.between(t.startsAt(), scanTime).toSeconds());
                if (distance < bestDistance) {
                    bestDistance = distance;
                    closest = t;
                }
            }
        }
        return closest != null ? closest : eligible.get(0);
    }

    private static boolean covers(AttendanceAccessService.SchoolAccess access, ScheduledSectionTarget t) {
        return access.covers(t.offeringSchoolId()) || (t.hostSchoolId() != null && access.covers(t.hostSchoolId()));
    }

    /** The section, if the student holds an active schedule row in it on {@code date}. */
    private static ScheduledSectionTarget loadExplicitScheduledSection(
            Connection connection, long studentId, long sectionId, LocalDate date) throws SQLException {
        try (PreparedStatement ps = connection.prepareStatement("""
                SELECT COUNT(*)
                FROM dbo.student_schedules
                WHERE student_id = ?
                  AND section_id = ?
                  AND status = N'active'
                  AND start_date <= ?
                  AND (end_date IS NULL OR end_date >= ?)
                """)) {
            ps.setLong(1, studentId);
            ps.setLong(2, sectionId);
            ps.setDate(3, Date.valueOf(date));
            ps.setDate(4, Date.valueOf(date));
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next() || rs.getInt(1) == 0) {
                    return null;
                }
            }
        }
        return loadExplicitSection(connection, sectionId);
    }

    private static ScheduledSectionTarget loadExplicitSection(Connection connection, long sectionId)
            throws SQLException {
        try (PreparedStatement ps = connection.prepareStatement("""
                SELECT s.id AS section_id,
                       s.school_id,
                       s.host_school_id,
                       COALESCE(s.host_school_id, s.school_id) AS taken_at_school_id,
                       c.course_code,
                       c.title AS course_title,
                       s.section_number,
                       bp.code AS period_code,
                       bp.starts_at,
                       bp.ends_at,
                       ISNULL(bp.instructional_minutes, ?) AS instructional_minutes
                FROM dbo.sections s
                JOIN dbo.courses c ON c.id = s.course_id
                LEFT JOIN dbo.bell_periods bp ON bp.id = s.bell_period_id
                WHERE s.id = ? AND s.active = 1
                """)) {
            ps.setInt(1, DailyAttendanceRollupService.DEFAULT_PERIOD_MINUTES);
            ps.setLong(2, sectionId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return null;
                }
                long hostRaw = rs.getLong("host_school_id");
                Long hostId = rs.wasNull() ? null : hostRaw;
                Time starts = rs.getTime("starts_at");
                Time ends = rs.getTime("ends_at");
                return new ScheduledSectionTarget(
                        rs.getLong("section_id"),
                        rs.getLong("school_id"),
                        hostId,
                        rs.getLong("taken_at_school_id"),
                        rs.getString("course_code"),
                        rs.getString("course_title"),
                        rs.getString("section_number"),
                        rs.getString("period_code"),
                        starts == null ? null : starts.toLocalTime(),
                        ends == null ? null : ends.toLocalTime(),
                        rs.getInt("instructional_minutes"));
            }
        }
    }

    /** The student's home school on {@code date}: the primary enrollment covering it, else {@code students.school_id}. */
    private static Long findStudentHomeSchool(Connection connection, long studentId, LocalDate date) throws SQLException {
        try (PreparedStatement ps = connection.prepareStatement("""
                SELECT COALESCE(
                    (SELECT TOP (1) e.school_id
                     FROM dbo.enrollments e
                     WHERE e.student_id = st.id
                       AND e.is_primary = 1
                       AND e.start_date <= ?
                       AND (e.end_date IS NULL OR e.end_date >= ?)
                     ORDER BY e.start_date DESC, e.id DESC),
                    st.school_id
                )
                FROM dbo.students st
                WHERE st.id = ?
                """)) {
            ps.setDate(1, Date.valueOf(date));
            ps.setDate(2, Date.valueOf(date));
            ps.setLong(3, studentId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getLong(1) : null;
            }
        }
    }

    private record StudentLookup(long id, String sisId, String displayName) {}

    /**
     * The student with {@code sisId}, only if their home school on {@code date} (primary enrollment covering it, else
     * {@code students.school_id}) or a section they are actively scheduled in that day (offering or host school) is
     * one of the clerk's schools. Anyone else is {@code null}, exactly like an unknown ID.
     */
    private static StudentLookup findStudentInScope(
            DataSource ds, String sisId, AttendanceAccessService.SchoolAccess access, LocalDate date) {
        if (sisId.length() > MAX_SCANNED_ID_LENGTH) {
            return null; // never truncated to look for a partial match
        }
        String schoolsJson = AttendanceDb.JSON.writeValueAsString(List.copyOf(new java.util.TreeSet<>(access.schoolIds())));
        Date sqlDate = Date.valueOf(date);
        return org.springframework.jdbc.core.simple.JdbcClient.create(ds)
                .sql("""
                        DECLARE @sis NVARCHAR(64) = ?, @district_wide BIT = ?, @schools NVARCHAR(MAX) = ?, @day DATE = ?;
                        SELECT TOP (1) st.id, st.sis_id, st.first_name, st.preferred_first_name, st.last_name
                        FROM dbo.students st
                        WHERE st.sis_id = @sis
                          AND (
                              @district_wide = 1
                              OR COALESCE(
                                     (SELECT TOP (1) e.school_id
                                      FROM dbo.enrollments e
                                      WHERE e.student_id = st.id AND e.is_primary = 1
                                        AND e.start_date <= @day AND (e.end_date IS NULL OR e.end_date >= @day)
                                      ORDER BY e.start_date DESC, e.id DESC),
                                     st.school_id
                                 ) IN (SELECT CAST([value] AS BIGINT) FROM OPENJSON(@schools))
                              OR EXISTS (
                                  SELECT 1
                                  FROM dbo.student_schedules ss
                                  JOIN dbo.sections s ON s.id = ss.section_id
                                  WHERE ss.student_id = st.id
                                    AND ss.status = N'active'
                                    AND ss.start_date <= @day
                                    AND (ss.end_date IS NULL OR ss.end_date >= @day)
                                    AND s.active = 1
                                    AND (s.school_id IN (SELECT CAST([value] AS BIGINT) FROM OPENJSON(@schools))
                                         OR s.host_school_id IN (SELECT CAST([value] AS BIGINT) FROM OPENJSON(@schools))))
                          )
                        ORDER BY st.id
                        """)
                .params(sisId, access.districtWide(), schoolsJson, sqlDate)
                .query((rs, n) -> {
                    String pref = AttendanceDb.clean(rs.getString("preferred_first_name"));
                    String first = pref != null ? pref : rs.getString("first_name");
                    return new StudentLookup(rs.getLong("id"), rs.getString("sis_id"), first + " " + rs.getString("last_name"));
                })
                .optional()
                .orElse(null);
    }
}
