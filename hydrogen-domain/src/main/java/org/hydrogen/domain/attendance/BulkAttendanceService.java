package org.hydrogen.domain.attendance;

import java.sql.Connection;
import java.sql.Date;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import javax.sql.DataSource;
import org.hydrogen.domain.attendance.AttendanceAccessService.SchoolAccess;
import org.hydrogen.domain.attendance.AttendanceProductivityModels.AttendanceProductivityAccessDeniedException;
import org.hydrogen.domain.attendance.AttendanceProductivityModels.BulkBatchHistoryRow;
import org.hydrogen.domain.attendance.AttendanceProductivityModels.BulkConflictRow;
import org.hydrogen.domain.attendance.AttendanceProductivityModels.BulkEntryCommitResult;
import org.hydrogen.domain.attendance.AttendanceProductivityModels.BulkEntryPreview;
import org.hydrogen.domain.attendance.AttendanceProductivityModels.BulkEntryRequest;
import org.hydrogen.domain.attendance.AttendanceProductivityModels.BulkPreviewSlot;
import org.hydrogen.domain.attendance.AttendanceProductivityModels.BusRouteOption;
import org.hydrogen.domain.attendance.AttendanceProductivityModels.PeriodCodeOption;
import org.hydrogen.domain.attendance.AttendanceProductivityModels.SectionOption;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Attendance Clerk Bulk Entry service (Track 2B / {@code V045}).
 *
 * <p>Resolves target students by Bus Route ({@code dbo.student_transport_assignments} respecting weekday
 * {@code days_mask} and effective dates), Section ({@code dbo.student_schedules}), Grade Level
 * ({@code dbo.enrollments} with {@code end_date IS NULL}), or pasted SIS IDs, runs a zero-write dry-run
 * preview surfacing desk-locked conflicts, and commits marks atomically inside {@code ActorContextConnection}
 * with {@code source = N'clerk'}, logging {@code dbo.attendance_bulk_batches} and recomputing daily rollups
 * via {@link DailyAttendanceRollupService#recomputeForStudents}.
 */
public class BulkAttendanceService {

    public static final int MAX_DATE_SPAN_DAYS = 30;
    public static final int MAX_MANUAL_SIS_IDS = 500;
    private static final int MAX_PREVIEW_SLOTS_RETURNED = 250;

    private record TargetStudent(long id, String sisId, String displayName) {}

    private record CandidateSlot(
            long studentId,
            String sisId,
            String displayName,
            LocalDate attendanceDate,
            long sectionId,
            long takenAtSchoolId,
            String sectionLabel,
            String periodCode,
            int instructionalMinutes) {}

    private record ExistingMark(String code, boolean clerkLocked, String source) {}

    private record BulkUpsertJson(
            long studentId,
            long sectionId,
            long schoolId,
            long attendanceCodeId,
            int minutesPresent,
            int minutesPossible,
            String comment,
            int clerkLocked) {}

    private record ResolutionPlan(
            String normalizedTargetKind,
            String targetLabel,
            String normalizedPeriodScope,
            List<String> normalizedPeriodCodes,
            AttendanceCode code,
            String cleanedComment,
            int matchedStudentCount,
            int unscheduledStudentDays,
            List<String> unmatchedSisIds,
            List<CandidateSlot> candidateSlots,
            String error) {}

    private static final String MERGE_BULK_MARKS_SKIP_LOCKED = """
            MERGE dbo.attendance_records WITH (HOLDLOCK) AS target
            USING (
                SELECT student_id, section_id, school_id, attendance_code_id,
                       minutes_present, minutes_possible, comment, clerk_locked
                FROM OPENJSON(?) WITH (
                    student_id BIGINT '$.studentId',
                    section_id BIGINT '$.sectionId',
                    school_id BIGINT '$.schoolId',
                    attendance_code_id BIGINT '$.attendanceCodeId',
                    minutes_present INT '$.minutesPresent',
                    minutes_possible INT '$.minutesPossible',
                    comment NVARCHAR(400) '$.comment',
                    clerk_locked BIT '$.clerkLocked'
                )
            ) AS src
               ON target.student_id = src.student_id
              AND target.section_id = src.section_id
              AND target.attendance_date = ?
            WHEN MATCHED AND target.clerk_locked = 0 THEN
                UPDATE SET
                    school_id = src.school_id,
                    attendance_code_id = src.attendance_code_id,
                    minutes_present = src.minutes_present,
                    minutes_possible = src.minutes_possible,
                    comment = COALESCE(src.comment, target.comment),
                    source = N'clerk',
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
                        src.minutes_present, src.minutes_possible, src.comment, N'clerk', ?,
                        SYSUTCDATETIME(), src.clerk_locked,
                        CASE WHEN src.clerk_locked = 1 THEN ? ELSE NULL END,
                        CASE WHEN src.clerk_locked = 1 THEN SYSUTCDATETIME() ELSE NULL END,
                        SYSUTCDATETIME(), SYSUTCDATETIME());
            """;

    private static final String MERGE_BULK_MARKS_OVERWRITE_LOCKED = MERGE_BULK_MARKS_SKIP_LOCKED.replace(
            "WHEN MATCHED AND target.clerk_locked = 0 THEN",
            "WHEN MATCHED THEN");

    private final AttendanceProductivityAccessService access;
    private final AttendanceCodeRepository codes;
    private final DailyAttendanceRollupService rollupService;
    private final AttendanceSettings settings;

    public BulkAttendanceService(
            AttendanceProductivityAccessService access,
            AttendanceCodeRepository codes,
            DailyAttendanceRollupService rollupService,
            AttendanceSettings settings) {
        this.access = Objects.requireNonNull(access, "access");
        this.codes = Objects.requireNonNull(codes, "codes");
        this.rollupService = Objects.requireNonNull(rollupService, "rollupService");
        this.settings = Objects.requireNonNull(settings, "settings");
    }

    public LocalDate today() {
        return settings.today();
    }

    /** Parses raw pasted SIS IDs (comma, semicolon, newline, or whitespace separated) with deduplication. */
    public static List<String> parseManualSisIds(String raw) {
        if (raw == null || raw.isBlank()) {
            return List.of();
        }
        Set<String> seen = new LinkedHashSet<>();
        for (String token : raw.split("[\\s,;]+")) {
            String trimmed = token.trim();
            if (!trimmed.isEmpty()) {
                seen.add(trimmed);
            }
        }
        return List.copyOf(seen);
    }

    /** Weekday bit matching {@code dbo.student_transport_assignments.days_mask} (Mon=1..Fri=16; weekend=0). */
    static int weekdayMask(LocalDate date) {
        return switch (date.getDayOfWeek()) {
            case MONDAY -> 1;
            case TUESDAY -> 2;
            case WEDNESDAY -> 4;
            case THURSDAY -> 8;
            case FRIDAY -> 16;
            case SATURDAY, SUNDAY -> 0;
        };
    }

    // ---- Dry-Run Preview & Atomic Commit ------------------------------------------------------------

    /** Resolves target students, scheduled slots, and desk-locked conflicts without writing any rows. */
    public BulkEntryPreview previewBulkEntry(DataSource ds, long actorUserId, BulkEntryRequest request) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(request, "request");
        requireSchoolBulkAccess(ds, actorUserId, request.schoolId());

        ResolutionPlan plan = resolvePlan(ds, request);
        if (plan.error() != null) {
            return BulkEntryPreview.failure(request.schoolId(), plan.error());
        }

        Map<String, ExistingMark> existing = loadExistingMarks(ds, plan.candidateSlots());
        List<BulkConflictRow> lockedConflicts = new ArrayList<>();
        List<BulkPreviewSlot> previewSlots = new ArrayList<>();
        int willApply = 0;

        for (CandidateSlot slot : plan.candidateSlots()) {
            ExistingMark mark = existing.get(slotKey(slot.studentId(), slot.sectionId(), slot.attendanceDate()));
            boolean locked = mark != null && mark.clerkLocked();
            String rowStatus;
            if (locked) {
                lockedConflicts.add(new BulkConflictRow(
                        slot.studentId(),
                        slot.sisId(),
                        slot.displayName(),
                        slot.attendanceDate(),
                        slot.sectionId(),
                        slot.periodCode(),
                        mark.code(),
                        true,
                        mark.source()));
                if (request.overwriteLocked()) {
                    willApply++;
                    rowStatus = "locked_overwrite";
                } else {
                    rowStatus = "locked_skip";
                }
            } else {
                willApply++;
                rowStatus = "ready";
            }
            if (previewSlots.size() < MAX_PREVIEW_SLOTS_RETURNED) {
                previewSlots.add(new BulkPreviewSlot(
                        slot.studentId(),
                        slot.sisId(),
                        slot.displayName(),
                        slot.attendanceDate(),
                        slot.sectionId(),
                        slot.sectionLabel(),
                        slot.periodCode(),
                        mark != null ? mark.code() : null,
                        locked,
                        mark != null ? mark.source() : null,
                        rowStatus));
            }
        }

        return new BulkEntryPreview(
                request.schoolId(),
                plan.targetLabel(),
                plan.code().code(),
                plan.code().label(),
                request.startDate(),
                request.endDate(),
                plan.matchedStudentCount(),
                plan.candidateSlots().size(),
                willApply,
                lockedConflicts.size(),
                plan.unscheduledStudentDays(),
                plan.unmatchedSisIds(),
                lockedConflicts,
                previewSlots,
                request.overwriteLocked(),
                null);
    }

    /**
     * Atomically applies bulk attendance marks under {@code ActorContextConnection}, writes a ledger row in
     * {@code dbo.attendance_bulk_batches}, and recomputes {@code dbo.daily_attendances} via
     * {@link DailyAttendanceRollupService#recomputeForStudents}.
     */
    public BulkEntryCommitResult commitBulkEntry(DataSource ds, long actorUserId, BulkEntryRequest request) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(request, "request");
        requireSchoolBulkAccess(ds, actorUserId, request.schoolId());

        ResolutionPlan plan = resolvePlan(ds, request);
        if (plan.error() != null) {
            return BulkEntryCommitResult.failure(plan.error());
        }
        if (plan.candidateSlots().isEmpty()) {
            return BulkEntryCommitResult.failure(
                    "No scheduled in-session attendance slots matched the selected target and dates.");
        }

        return AttendanceDb.auditedInTransaction(ds, actorUserId, connection -> {
            // 1. Lock every (studentId, date) pair in deterministic ascending order before reading/writing marks.
            TreeSet<String> lockPairs = new TreeSet<>();
            List<Map.Entry<Long, LocalDate>> orderedLocks = new ArrayList<>();
            for (CandidateSlot slot : plan.candidateSlots()) {
                String k = slot.studentId() + "|" + slot.attendanceDate();
                if (lockPairs.add(k)) {
                    orderedLocks.add(Map.entry(slot.studentId(), slot.attendanceDate()));
                }
            }
            orderedLocks.sort(Comparator.<Map.Entry<Long, LocalDate>>comparingLong(Map.Entry::getKey)
                    .thenComparing(Map.Entry::getValue));
            for (Map.Entry<Long, LocalDate> pair : orderedLocks) {
                AttendanceDb.lockStudentDay(ds, pair.getKey(), pair.getValue());
            }

            // 2. Inspect locked rows under the held transaction locks so skip/apply counts are exact.
            Map<String, ExistingMark> existing = loadExistingMarks(connection, plan.candidateSlots());
            Map<LocalDate, List<BulkUpsertJson>> upsertsByDate = new TreeMap<>();
            Map<LocalDate, Set<Long>> affectedStudentsByDate = new TreeMap<>();
            int appliedCount = 0;
            int skippedLockedCount = 0;

            for (CandidateSlot slot : plan.candidateSlots()) {
                ExistingMark mark = existing.get(slotKey(slot.studentId(), slot.sectionId(), slot.attendanceDate()));
                if (mark != null && mark.clerkLocked() && !request.overwriteLocked()) {
                    skippedLockedCount++;
                    continue;
                }
                int possible = slot.instructionalMinutes();
                int present = plan.code().countsAsPresent() ? possible : 0;
                upsertsByDate.computeIfAbsent(slot.attendanceDate(), d -> new ArrayList<>())
                        .add(new BulkUpsertJson(
                                slot.studentId(),
                                slot.sectionId(),
                                slot.takenAtSchoolId(),
                                plan.code().id(),
                                present,
                                possible,
                                plan.cleanedComment(),
                                request.lockMarks() ? 1 : 0));
                affectedStudentsByDate.computeIfAbsent(slot.attendanceDate(), d -> new TreeSet<>())
                        .add(slot.studentId());
                appliedCount++;
            }

            // 3. Set-based MERGE dbo.attendance_records with source = N'clerk' per affected date.
            String mergeSql = request.overwriteLocked() ? MERGE_BULK_MARKS_OVERWRITE_LOCKED : MERGE_BULK_MARKS_SKIP_LOCKED;
            for (Map.Entry<LocalDate, List<BulkUpsertJson>> entry : upsertsByDate.entrySet()) {
                Date sqlDate = Date.valueOf(entry.getKey());
                String jsonPayload = AttendanceDb.JSON.writeValueAsString(entry.getValue());
                try (PreparedStatement ps = connection.prepareStatement(mergeSql)) {
                    ps.setString(1, jsonPayload);
                    ps.setDate(2, sqlDate);
                    ps.setLong(3, actorUserId);
                    ps.setLong(4, actorUserId);
                    ps.setDate(5, sqlDate);
                    ps.setLong(6, actorUserId);
                    ps.setLong(7, actorUserId);
                    ps.executeUpdate();
                }
            }

            // 4. Insert audit ledger row into dbo.attendance_bulk_batches.
            String periodCodesJson = AttendanceDb.JSON.writeValueAsString(plan.normalizedPeriodCodes());
            String truncatedLabel = plan.targetLabel() != null && plan.targetLabel().length() > 160
                    ? plan.targetLabel().substring(0, 160)
                    : plan.targetLabel();
            long batchId;
            try (PreparedStatement ps = connection.prepareStatement("""
                    INSERT INTO dbo.attendance_bulk_batches
                        (school_id, target_kind, target_label, start_date, end_date,
                         period_scope, period_codes_json, attendance_code_id, attendance_code,
                         lock_marks, overwrite_locked, target_student_count, applied_count,
                         skipped_locked_count, skipped_unscheduled_count, comment, actor_user_id)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?);
                    SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                    """)) {
                ps.setLong(1, request.schoolId());
                ps.setString(2, plan.normalizedTargetKind());
                ps.setString(3, truncatedLabel);
                ps.setDate(4, Date.valueOf(request.startDate()));
                ps.setDate(5, Date.valueOf(request.endDate()));
                ps.setString(6, plan.normalizedPeriodScope());
                ps.setString(7, periodCodesJson);
                ps.setLong(8, plan.code().id());
                ps.setString(9, plan.code().code());
                ps.setBoolean(10, request.lockMarks());
                ps.setBoolean(11, request.overwriteLocked());
                ps.setInt(12, plan.matchedStudentCount());
                ps.setInt(13, appliedCount);
                ps.setInt(14, skippedLockedCount);
                ps.setInt(15, plan.unscheduledStudentDays());
                if (plan.cleanedComment() == null) {
                    ps.setNull(16, java.sql.Types.NVARCHAR);
                } else {
                    ps.setString(16, plan.cleanedComment());
                }
                ps.setLong(17, actorUserId);
                try (ResultSet rs = ps.executeQuery()) {
                    if (!rs.next()) {
                        throw new SQLException("Failed to read generated attendance_bulk_batches id.");
                    }
                    batchId = rs.getLong(1);
                }
            }

            // 5. Recompute daily attendance rollups for every affected (date, studentIds) batch.
            for (Map.Entry<LocalDate, Set<Long>> entry : affectedStudentsByDate.entrySet()) {
                rollupService.recomputeForStudents(ds, actorUserId, entry.getKey(), entry.getValue());
            }

            return BulkEntryCommitResult.success(
                    batchId, plan.matchedStudentCount(), appliedCount, skippedLockedCount, plan.unscheduledStudentDays());
        });
    }

    // ---- Batch History & Selector Queries -----------------------------------------------------------

    /** Returns up to 50 most recent bulk attendance batches within the actor's {@code attendance.bulk_entry} scope. */
    public List<BulkBatchHistoryRow> listRecentBatches(DataSource ds, long actorUserId, Long schoolFilter) {
        Objects.requireNonNull(ds, "ds");
        SchoolAccess scope = access.bulkEntryScope(ds, actorUserId);
        if (!scope.hasAny()) {
            throw new AttendanceProductivityAccessDeniedException("You do not have bulk attendance entry access.");
        }
        if (schoolFilter != null && !scope.covers(schoolFilter)) {
            throw new AttendanceProductivityAccessDeniedException("You do not have bulk attendance access at this school.");
        }
        StringBuilder sql = new StringBuilder("""
                SELECT TOP (50)
                       b.id, b.school_id, sc.name AS school_name, b.target_kind, b.target_label,
                       b.start_date, b.end_date, b.period_scope, b.attendance_code,
                       b.target_student_count, b.applied_count, b.skipped_locked_count,
                       b.comment, u.display_name AS actor_name, b.created_at
                FROM dbo.attendance_bulk_batches b
                JOIN dbo.schools sc ON sc.id = b.school_id
                JOIN dbo.users u ON u.id = b.actor_user_id
                WHERE 1 = 1
                """);
        List<Object> params = new ArrayList<>();
        if (schoolFilter != null) {
            sql.append(" AND b.school_id = ?");
            params.add(schoolFilter);
        } else if (!scope.districtWide()) {
            String placeholders = String.join(", ", scope.schoolIds().stream().map(id -> "?").toList());
            sql.append(" AND b.school_id IN (").append(placeholders).append(")");
            params.addAll(scope.schoolIds());
        }
        sql.append(" ORDER BY b.created_at DESC, b.id DESC");

        return JdbcClient.create(ds)
                .sql(sql.toString())
                .params(params)
                .query((rs, n) -> new BulkBatchHistoryRow(
                        rs.getLong("id"),
                        rs.getLong("school_id"),
                        rs.getString("school_name"),
                        rs.getString("target_kind"),
                        rs.getString("target_label"),
                        rs.getDate("start_date").toLocalDate(),
                        rs.getDate("end_date").toLocalDate(),
                        rs.getString("period_scope"),
                        rs.getString("attendance_code"),
                        rs.getInt("target_student_count"),
                        rs.getInt("applied_count"),
                        rs.getInt("skipped_locked_count"),
                        rs.getString("comment"),
                        rs.getString("actor_name"),
                        rs.getTimestamp("created_at").toInstant()))
                .list();
    }

    /** Active bus routes for the given school (including district-wide routes serving the school's students). */
    public List<BusRouteOption> listActiveBusRoutes(DataSource ds, long schoolId) {
        Objects.requireNonNull(ds, "ds");
        return JdbcClient.create(ds)
                .sql("""
                        SELECT tr.id, tr.route_code, tr.route_name, tr.leg_type,
                               COUNT(DISTINCT CASE
                                   WHEN sta.active = 1 AND s.status = N'active' AND (enr.in_school = 1 OR s.school_id = ?)
                                   THEN sta.student_id END) AS rider_count
                        FROM dbo.transport_routes tr
                        LEFT JOIN dbo.student_transport_assignments sta ON sta.route_id = tr.id AND sta.active = 1
                        LEFT JOIN dbo.students s ON s.id = sta.student_id
                        OUTER APPLY (
                            SELECT CASE WHEN s.id IS NOT NULL AND EXISTS (
                                SELECT 1 FROM dbo.enrollments e
                                WHERE e.student_id = s.id AND e.school_id = ? AND e.end_date IS NULL
                            ) THEN 1 ELSE 0 END AS in_school
                        ) enr
                        WHERE tr.active = 1
                          AND (tr.school_id IS NULL OR tr.school_id = ?)
                        GROUP BY tr.id, tr.route_code, tr.route_name, tr.leg_type
                        ORDER BY tr.route_code, tr.leg_type, tr.id
                        """)
                .params(schoolId, schoolId, schoolId)
                .query((rs, n) -> new BusRouteOption(
                        rs.getLong("id"),
                        rs.getString("route_code"),
                        rs.getString("route_name"),
                        rs.getString("leg_type"),
                        rs.getInt("rider_count")))
                .list();
    }

    /** Active attendance-taking sections at the given offering or host school. */
    public List<SectionOption> listActiveSections(DataSource ds, long schoolId) {
        Objects.requireNonNull(ds, "ds");
        return JdbcClient.create(ds)
                .sql("""
                        SELECT s.id, c.course_code, c.title AS course_title, s.section_number,
                               bp.code AS period_code,
                               COUNT(DISTINCT CASE WHEN ss.status = N'active' AND st.status = N'active'
                                   THEN ss.student_id END) AS roster_count
                        FROM dbo.sections s
                        JOIN dbo.courses c ON c.id = s.course_id
                        LEFT JOIN dbo.bell_periods bp ON bp.id = s.bell_period_id
                        LEFT JOIN dbo.student_schedules ss ON ss.section_id = s.id AND ss.status = N'active'
                        LEFT JOIN dbo.students st ON st.id = ss.student_id
                        WHERE s.active = 1
                          AND s.takes_attendance = 1
                          AND (s.school_id = ? OR s.host_school_id = ?)
                        GROUP BY s.id, c.course_code, c.title, s.section_number, bp.code, bp.sort_order
                        ORDER BY COALESCE(bp.sort_order, 999), c.course_code, s.section_number, s.id
                        """)
                .params(schoolId, schoolId)
                .query((rs, n) -> new SectionOption(
                        rs.getLong("id"),
                        rs.getString("course_code"),
                        rs.getString("course_title"),
                        rs.getString("section_number"),
                        rs.getString("period_code"),
                        rs.getInt("roster_count")))
                .list();
    }

    /** Active grade levels currently open at {@code schoolId}. */
    public List<String> listActiveGradeLevels(DataSource ds, long schoolId) {
        Objects.requireNonNull(ds, "ds");
        return JdbcClient.create(ds)
                .sql("""
                        SELECT DISTINCT COALESCE(e.grade_level, s.grade_level) AS grade_level
                        FROM dbo.enrollments e
                        JOIN dbo.students s ON s.id = e.student_id
                        WHERE e.school_id = ?
                          AND e.end_date IS NULL
                          AND s.status = N'active'
                          AND COALESCE(e.grade_level, s.grade_level) IS NOT NULL
                          AND LTRIM(RTRIM(COALESCE(e.grade_level, s.grade_level))) <> N''
                        ORDER BY grade_level
                        """)
                .param(schoolId)
                .query(String.class)
                .list();
    }

    /** Active bell period codes used by attendance-taking sections at {@code schoolId}. */
    public List<PeriodCodeOption> listActivePeriodCodes(DataSource ds, long schoolId) {
        Objects.requireNonNull(ds, "ds");
        return JdbcClient.create(ds)
                .sql("""
                        SELECT bp.code, MIN(bp.name) AS label, MIN(bp.sort_order) AS sort_order
                        FROM dbo.bell_periods bp
                        JOIN dbo.bell_schedules bs ON bs.id = bp.bell_schedule_id
                        WHERE bs.school_id = ?
                          AND bp.is_attendance_period = 1
                        GROUP BY bp.code
                        ORDER BY MIN(bp.sort_order), bp.code
                        """)
                .param(schoolId)
                .query((rs, n) -> new PeriodCodeOption(rs.getString("code"), rs.getString("label")))
                .list();
    }

    // ---- Internal Target & Slot Resolution ----------------------------------------------------------

    private void requireSchoolBulkAccess(DataSource ds, long actorUserId, long schoolId) {
        if (actorUserId <= 0 || schoolId <= 0) {
            throw new AttendanceProductivityAccessDeniedException("Signed-in staff member and school are required.");
        }
        SchoolAccess scope = access.bulkEntryScope(ds, actorUserId);
        if (!scope.covers(schoolId)) {
            throw new AttendanceProductivityAccessDeniedException("You do not have bulk attendance entry access at this school.");
        }
    }

    private ResolutionPlan resolvePlan(DataSource ds, BulkEntryRequest request) {
        if (request.startDate() == null || request.endDate() == null) {
            return planError("Start date and end date are required.");
        }
        if (request.endDate().isBefore(request.startDate())) {
            return planError("End date must be on or after the start date.");
        }
        long spanDays = ChronoUnit.DAYS.between(request.startDate(), request.endDate());
        if (spanDays > MAX_DATE_SPAN_DAYS) {
            return planError("Bulk attendance date range cannot exceed " + MAX_DATE_SPAN_DAYS + " days.");
        }

        String normalizedKind = normalizeTargetKind(request.targetKind());
        if (normalizedKind == null) {
            return planError("Select a valid target group (bus route, section, grade level, or manual student list).");
        }

        String periodScope = normalizePeriodScope(request.periodScope());
        List<String> normalizedPeriods = normalizePeriodCodes(request.periodCodes());
        if ("specific_periods".equals(periodScope) && normalizedPeriods.isEmpty()) {
            return planError("Select at least one period code when using specific-period scope.");
        }

        Optional<AttendanceCode> codeOpt = codes.findActiveByCode(ds, request.attendanceCode());
        if (codeOpt.isEmpty()) {
            return planError("Select an active attendance code.");
        }
        AttendanceCode code = codeOpt.get();
        String comment = AttendanceDb.clean(request.comment());
        if (comment != null && comment.length() > 400) {
            return planError("Comment must be 400 characters or fewer.");
        }
        if (code.requiresNote() && comment == null) {
            return planError("Attendance code " + code.code() + " requires a note explaining the reason.");
        }

        JdbcClient jdbc = JdbcClient.create(ds);
        String targetLabel;
        List<String> unmatchedSisIds = List.of();
        Map<LocalDate, List<TargetStudent>> studentsByDate = new TreeMap<>();
        Set<Long> uniqueMatchedStudentIds = new LinkedHashSet<>();

        List<LocalDate> dates = new ArrayList<>();
        for (LocalDate d = request.startDate(); !d.isAfter(request.endDate()); d = d.plusDays(1)) {
            dates.add(d);
        }

        switch (normalizedKind) {
            case "bus_route" -> {
                if (request.routeId() == null || request.routeId() <= 0) {
                    return planError("Select a bus route.");
                }
                Optional<String> routeLabel = jdbc.sql("""
                                SELECT route_code, route_name, leg_type
                                FROM dbo.transport_routes
                                WHERE id = ? AND active = 1
                                  AND (school_id IS NULL OR school_id = ?)
                                """)
                        .params(request.routeId(), request.schoolId())
                        .query((rs, n) -> rs.getString("route_code") + " — " + rs.getString("route_name")
                                + " (" + String.valueOf(rs.getString("leg_type")).toUpperCase(Locale.ROOT) + ")")
                        .optional();
                if (routeLabel.isEmpty()) {
                    return planError("Selected bus route was not found or is inactive for this school.");
                }
                targetLabel = routeLabel.get();
                for (LocalDate d : dates) {
                    int bit = weekdayMask(d);
                    if (bit == 0) {
                        continue;
                    }
                    List<TargetStudent> riders = resolveBusRouteStudents(jdbc, request.schoolId(), request.routeId(), d, bit);
                    if (!riders.isEmpty()) {
                        studentsByDate.put(d, riders);
                        riders.forEach(s -> uniqueMatchedStudentIds.add(s.id()));
                    }
                }
            }
            case "section" -> {
                if (request.sectionId() == null || request.sectionId() <= 0) {
                    return planError("Select a section.");
                }
                Optional<String> sectionLabel = jdbc.sql("""
                                SELECT c.course_code, s.section_number, c.title
                                FROM dbo.sections s
                                JOIN dbo.courses c ON c.id = s.course_id
                                WHERE s.id = ? AND s.active = 1
                                  AND (s.school_id = ? OR s.host_school_id = ?)
                                """)
                        .params(request.sectionId(), request.schoolId(), request.schoolId())
                        .query((rs, n) -> rs.getString("course_code") + " §" + rs.getString("section_number")
                                + " — " + rs.getString("title"))
                        .optional();
                if (sectionLabel.isEmpty()) {
                    return planError("Selected section was not found or is not at this school.");
                }
                targetLabel = sectionLabel.get();
                for (LocalDate d : dates) {
                    List<TargetStudent> roster = resolveSectionStudents(jdbc, request.sectionId(), d);
                    if (!roster.isEmpty()) {
                        studentsByDate.put(d, roster);
                        roster.forEach(s -> uniqueMatchedStudentIds.add(s.id()));
                    }
                }
            }
            case "grade_level" -> {
                String grade = AttendanceDb.clean(request.gradeLevel());
                if (grade == null) {
                    return planError("Select a grade level.");
                }
                targetLabel = "Grade " + grade;
                List<TargetStudent> gradeStudents = resolveGradeLevelStudents(jdbc, request.schoolId(), grade);
                for (LocalDate d : dates) {
                    if (!gradeStudents.isEmpty()) {
                        studentsByDate.put(d, gradeStudents);
                    }
                }
                gradeStudents.forEach(s -> uniqueMatchedStudentIds.add(s.id()));
            }
            case "manual_list" -> {
                List<String> cleanedIds = cleanManualIds(request.manualSisIds());
                if (cleanedIds.isEmpty()) {
                    return planError("Enter at least one Student ID.");
                }
                if (cleanedIds.size() > MAX_MANUAL_SIS_IDS) {
                    return planError("Manual list is limited to " + MAX_MANUAL_SIS_IDS + " Student IDs per batch.");
                }
                ManualMatchResult match = resolveManualListStudents(jdbc, request.schoolId(), cleanedIds);
                unmatchedSisIds = match.unmatchedSisIds();
                targetLabel = "Manual IDs (" + match.students().size() + " matched)";
                for (LocalDate d : dates) {
                    if (!match.students().isEmpty()) {
                        studentsByDate.put(d, match.students());
                    }
                }
                match.students().forEach(s -> uniqueMatchedStudentIds.add(s.id()));
            }
            default -> {
                return planError("Unsupported target group.");
            }
        }

        Set<String> periodFilterSet = new LinkedHashSet<>();
        for (String p : normalizedPeriods) {
            periodFilterSet.add(p.toUpperCase(Locale.ROOT));
        }

        List<CandidateSlot> candidateSlots = new ArrayList<>();
        int unscheduledStudentDays = 0;

        for (Map.Entry<LocalDate, List<TargetStudent>> entry : studentsByDate.entrySet()) {
            LocalDate date = entry.getKey();
            List<TargetStudent> students = entry.getValue();
            Map<Long, TargetStudent> byId = new LinkedHashMap<>();
            students.forEach(st -> byId.put(st.id(), st));

            Map<Long, List<CandidateSlot>> slotsForDate = loadInSessionScheduledSlots(
                    ds, request.schoolId(), date, byId, "specific_periods".equals(periodScope) ? periodFilterSet : null);

            for (TargetStudent st : students) {
                List<CandidateSlot> studentSlots = slotsForDate.getOrDefault(st.id(), List.of());
                if (studentSlots.isEmpty()) {
                    unscheduledStudentDays++;
                } else {
                    candidateSlots.addAll(studentSlots);
                }
            }
        }

        return new ResolutionPlan(
                normalizedKind,
                targetLabel,
                periodScope,
                normalizedPeriods,
                code,
                comment,
                uniqueMatchedStudentIds.size(),
                unscheduledStudentDays,
                unmatchedSisIds,
                candidateSlots,
                null);
    }

    private static ResolutionPlan planError(String error) {
        return new ResolutionPlan(null, null, null, List.of(), null, null, 0, 0, List.of(), List.of(), error);
    }

    private List<TargetStudent> resolveBusRouteStudents(
            JdbcClient jdbc, long schoolId, long routeId, LocalDate date, int dayBit) {
        Date sqlDate = Date.valueOf(date);
        return jdbc.sql("""
                        SELECT DISTINCT s.id, s.sis_id,
                               CONCAT(COALESCE(NULLIF(LTRIM(RTRIM(s.preferred_first_name)), N''), s.first_name),
                                      N' ', s.last_name) AS display_name,
                               s.last_name, s.first_name
                        FROM dbo.student_transport_assignments sta
                        JOIN dbo.transport_routes tr ON tr.id = sta.route_id
                        JOIN dbo.students s ON s.id = sta.student_id
                        WHERE sta.route_id = ?
                          AND sta.active = 1
                          AND tr.active = 1
                          AND sta.effective_from <= ?
                          AND (sta.effective_to IS NULL OR sta.effective_to >= ?)
                          AND (sta.days_mask & ?) <> 0
                          AND s.status = N'active'
                          AND (
                              EXISTS (
                                  SELECT 1 FROM dbo.enrollments e
                                  WHERE e.student_id = s.id AND e.school_id = ? AND e.end_date IS NULL
                              )
                              OR (s.school_id = ? AND NOT EXISTS (
                                  SELECT 1 FROM dbo.enrollments e WHERE e.student_id = s.id AND e.end_date IS NULL
                              ))
                          )
                        ORDER BY s.last_name, s.first_name, s.id
                        """)
                .params(routeId, sqlDate, sqlDate, dayBit, schoolId, schoolId)
                .query((rs, n) -> new TargetStudent(
                        rs.getLong("id"), rs.getString("sis_id"), rs.getString("display_name")))
                .list();
    }

    private List<TargetStudent> resolveSectionStudents(JdbcClient jdbc, long sectionId, LocalDate date) {
        Date sqlDate = Date.valueOf(date);
        return jdbc.sql("""
                        SELECT DISTINCT s.id, s.sis_id,
                               CONCAT(COALESCE(NULLIF(LTRIM(RTRIM(s.preferred_first_name)), N''), s.first_name),
                                      N' ', s.last_name) AS display_name,
                               s.last_name, s.first_name
                        FROM dbo.student_schedules ss
                        JOIN dbo.students s ON s.id = ss.student_id
                        WHERE ss.section_id = ?
                          AND ss.status = N'active'
                          AND ss.start_date <= ?
                          AND (ss.end_date IS NULL OR ss.end_date >= ?)
                          AND s.status = N'active'
                        ORDER BY s.last_name, s.first_name, s.id
                        """)
                .params(sectionId, sqlDate, sqlDate)
                .query((rs, n) -> new TargetStudent(
                        rs.getLong("id"), rs.getString("sis_id"), rs.getString("display_name")))
                .list();
    }

    private List<TargetStudent> resolveGradeLevelStudents(JdbcClient jdbc, long schoolId, String gradeLevel) {
        return jdbc.sql("""
                        SELECT DISTINCT s.id, s.sis_id,
                               CONCAT(COALESCE(NULLIF(LTRIM(RTRIM(s.preferred_first_name)), N''), s.first_name),
                                      N' ', s.last_name) AS display_name,
                               s.last_name, s.first_name
                        FROM dbo.enrollments e
                        JOIN dbo.students s ON s.id = e.student_id
                        WHERE e.school_id = ?
                          AND e.end_date IS NULL
                          AND s.status = N'active'
                          AND COALESCE(e.grade_level, s.grade_level) = ?
                        ORDER BY s.last_name, s.first_name, s.id
                        """)
                .params(schoolId, gradeLevel)
                .query((rs, n) -> new TargetStudent(
                        rs.getLong("id"), rs.getString("sis_id"), rs.getString("display_name")))
                .list();
    }

    private record ManualMatchResult(List<TargetStudent> students, List<String> unmatchedSisIds) {}

    private ManualMatchResult resolveManualListStudents(JdbcClient jdbc, long schoolId, List<String> sisIds) {
        String idsJson = AttendanceDb.JSON.writeValueAsString(sisIds);
        List<TargetStudent> matched = jdbc.sql("""
                        SELECT DISTINCT s.id, s.sis_id,
                               CONCAT(COALESCE(NULLIF(LTRIM(RTRIM(s.preferred_first_name)), N''), s.first_name),
                                      N' ', s.last_name) AS display_name,
                               s.last_name, s.first_name
                        FROM OPENJSON(?) WITH (sis_id NVARCHAR(64) '$') AS req
                        JOIN dbo.students s ON s.sis_id = req.sis_id
                        WHERE s.status = N'active'
                          AND (
                              EXISTS (
                                  SELECT 1 FROM dbo.enrollments e
                                  WHERE e.student_id = s.id AND e.school_id = ? AND e.end_date IS NULL
                              )
                              OR (s.school_id = ? AND NOT EXISTS (
                                  SELECT 1 FROM dbo.enrollments e WHERE e.student_id = s.id AND e.end_date IS NULL
                              ))
                          )
                        ORDER BY s.last_name, s.first_name, s.id
                        """)
                .params(idsJson, schoolId, schoolId)
                .query((rs, n) -> new TargetStudent(
                        rs.getLong("id"), rs.getString("sis_id"), rs.getString("display_name")))
                .list();

        Set<String> matchedUpper = new LinkedHashSet<>();
        for (TargetStudent st : matched) {
            if (st.sisId() != null) {
                matchedUpper.add(st.sisId().trim().toUpperCase(Locale.ROOT));
            }
        }
        List<String> unmatched = new ArrayList<>();
        for (String id : sisIds) {
            if (!matchedUpper.contains(id.toUpperCase(Locale.ROOT))) {
                unmatched.add(id);
            }
        }
        return new ManualMatchResult(matched, unmatched);
    }

    private Map<Long, List<CandidateSlot>> loadInSessionScheduledSlots(
            DataSource ds,
            long schoolId,
            LocalDate date,
            Map<Long, TargetStudent> studentsById,
            Set<String> periodCodesFilterUpper) {
        if (studentsById.isEmpty()) {
            return Map.of();
        }
        String idsJson = AttendanceDb.sortedIdsJson(studentsById.keySet());
        Date sqlDate = Date.valueOf(date);
        boolean weekend = DailyAttendanceRollupService.isWeekend(date);

        Map<Long, List<CandidateSlot>> result = new LinkedHashMap<>();
        try (Connection conn = ds.getConnection();
                PreparedStatement ps = conn.prepareStatement("""
                        SELECT ss.student_id,
                               s.id AS section_id,
                               COALESCE(s.host_school_id, s.school_id) AS taken_at_school_id,
                               c.course_code,
                               s.section_number,
                               s.rotation_day_code,
                               s.bell_period_id,
                               COALESCE(rbp.code, bp.code) AS effective_period_code,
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
                        FROM OPENJSON(?) WITH (student_id BIGINT '$') AS ids
                        JOIN dbo.student_schedules ss ON ss.student_id = ids.student_id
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
                        WHERE ss.status = N'active'
                          AND ss.start_date <= ?
                          AND (ss.end_date IS NULL OR ss.end_date >= ?)
                          AND s.active = 1
                          AND s.takes_attendance = 1
                          AND (s.school_id = ? OR s.host_school_id = ?)
                          AND (s.term_id IS NULL OR (t.starts_on <= ? AND t.ends_on >= ?))
                        ORDER BY ss.student_id, COALESCE(rbp.sort_order, bp.sort_order, 999), s.id
                        """)) {
            ps.setString(1, idsJson);
            ps.setDate(2, sqlDate);
            ps.setDate(3, sqlDate);
            ps.setDate(4, sqlDate);
            ps.setDate(5, sqlDate);
            ps.setLong(6, schoolId);
            ps.setLong(7, schoolId);
            ps.setDate(8, sqlDate);
            ps.setDate(9, sqlDate);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    Integer minutes = DailyAttendanceRollupService.resolveInSessionMinutes(rs, weekend);
                    if (minutes == null) {
                        continue;
                    }
                    String periodCode = AttendanceDb.clean(rs.getString("effective_period_code"));
                    if (periodCodesFilterUpper != null) {
                        if (periodCode == null || !periodCodesFilterUpper.contains(periodCode.toUpperCase(Locale.ROOT))) {
                            continue;
                        }
                    }
                    long studentId = rs.getLong("student_id");
                    TargetStudent st = studentsById.get(studentId);
                    if (st == null) {
                        continue;
                    }
                    String courseCode = rs.getString("course_code");
                    String secNum = rs.getString("section_number");
                    String label = courseCode + " §" + secNum + (periodCode != null ? " (" + periodCode + ")" : "");
                    result.computeIfAbsent(studentId, k -> new ArrayList<>())
                            .add(new CandidateSlot(
                                    studentId,
                                    st.sisId(),
                                    st.displayName(),
                                    date,
                                    rs.getLong("section_id"),
                                    rs.getLong("taken_at_school_id"),
                                    label,
                                    periodCode,
                                    minutes));
                }
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to load scheduled slots for bulk attendance.", e);
        }
        return result;
    }

    private Map<String, ExistingMark> loadExistingMarks(DataSource ds, List<CandidateSlot> slots) {
        if (slots.isEmpty()) {
            return Map.of();
        }
        try (Connection conn = ds.getConnection()) {
            return loadExistingMarks(conn, slots);
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to inspect existing attendance marks.", e);
        }
    }

    private Map<String, ExistingMark> loadExistingMarks(Connection conn, List<CandidateSlot> slots) throws SQLException {
        if (slots.isEmpty()) {
            return Map.of();
        }
        Map<LocalDate, Set<Long>> studentIdsByDate = new TreeMap<>();
        for (CandidateSlot slot : slots) {
            studentIdsByDate.computeIfAbsent(slot.attendanceDate(), d -> new TreeSet<>()).add(slot.studentId());
        }
        Map<String, ExistingMark> map = new HashMap<>();
        for (Map.Entry<LocalDate, Set<Long>> entry : studentIdsByDate.entrySet()) {
            String idsJson = AttendanceDb.sortedIdsJson(entry.getValue());
            Date sqlDate = Date.valueOf(entry.getKey());
            try (PreparedStatement ps = conn.prepareStatement("""
                    SELECT ar.student_id, ar.section_id, ac.code, ar.clerk_locked, ar.source
                    FROM OPENJSON(?) WITH (student_id BIGINT '$') AS ids
                    JOIN dbo.attendance_records ar ON ar.student_id = ids.student_id
                    JOIN dbo.attendance_codes ac ON ac.id = ar.attendance_code_id
                    WHERE ar.attendance_date = ?
                    """)) {
                ps.setString(1, idsJson);
                ps.setDate(2, sqlDate);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        map.put(
                                slotKey(rs.getLong("student_id"), rs.getLong("section_id"), entry.getKey()),
                                new ExistingMark(
                                        rs.getString("code"),
                                        rs.getBoolean("clerk_locked"),
                                        rs.getString("source")));
                    }
                }
            }
        }
        return map;
    }

    private static String slotKey(long studentId, long sectionId, LocalDate date) {
        return studentId + ":" + sectionId + ":" + date;
    }

    private static String normalizeTargetKind(String raw) {
        String clean = AttendanceDb.clean(raw);
        if (clean == null) {
            return null;
        }
        String lower = clean.toLowerCase(Locale.ROOT);
        return switch (lower) {
            case "bus_route" -> "bus_route";
            case "section" -> "section";
            case "grade_level" -> "grade_level";
            case "manual_list", "pasted_ids" -> "manual_list";
            default -> null;
        };
    }

    private static String normalizePeriodScope(String raw) {
        String clean = AttendanceDb.clean(raw);
        if (clean == null) {
            return "full_day";
        }
        return "specific_periods".equalsIgnoreCase(clean) ? "specific_periods" : "full_day";
    }

    private static List<String> normalizePeriodCodes(List<String> rawCodes) {
        if (rawCodes == null || rawCodes.isEmpty()) {
            return List.of();
        }
        Set<String> seen = new LinkedHashSet<>();
        for (String raw : rawCodes) {
            String c = AttendanceDb.clean(raw);
            if (c != null) {
                seen.add(c);
            }
        }
        return List.copyOf(seen);
    }

    private static List<String> cleanManualIds(List<String> rawIds) {
        if (rawIds == null || rawIds.isEmpty()) {
            return List.of();
        }
        Set<String> seen = new LinkedHashSet<>();
        for (String raw : rawIds) {
            if (raw == null) {
                continue;
            }
            for (String token : raw.split("[\\s,;]+")) {
                String trimmed = token.trim();
                if (!trimmed.isEmpty()) {
                    seen.add(trimmed);
                }
            }
        }
        return List.copyOf(seen);
    }
}
