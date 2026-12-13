package org.hydrogen.domain.attendance;

import java.sql.Connection;
import java.sql.Date;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import javax.sql.DataSource;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Absence excuse submission with household sibling batching and clerk review (approve / deny).
 *
 * <p>Submitting an excuse with selected siblings verifies every sibling shares the primary student's
 * {@code dbo.household_members.household_id}, assigns a shared {@code batch_token}, inserts ONE
 * {@code dbo.absence_excuses} row per student inside an audited transaction (so every student's row is
 * recorded in {@code dbo.record_changes}).
 *
 * <p>Approving an excuse stamps {@code status = 'approved'}, {@code reviewed_by_user_id},
 * {@code reviewed_at}, and {@code applied_attendance_code_id}, upserts clerk-locked period attendance
 * marks ({@code source = 'excuse'}, {@code clerk_locked = 1}) with a non-narrative structured comment
 * ({@code "Parent excuse: <Category>"}) across every in-session scheduled section in
 * {@code start_date..end_date}, and triggers {@link DailyAttendanceRollupService}.
 */
public class ReviewAbsenceExcuseService {

    public static final Map<String, String> REASON_CATEGORY_LABELS = Map.of(
            "illness", "Illness",
            "medical_appointment", "Medical appointment",
            "family_personal", "Family / personal",
            "student_in_class_error", "In class (error)",
            "transportation", "Transportation",
            "other", "Other");

    private static final System.Logger LOG = System.getLogger(ReviewAbsenceExcuseService.class.getName());

    /** The one answer for an excuse that does not exist and one at a school the clerk does not serve. */
    static final String EXCUSE_NOT_FOUND = "Absence excuse was not found.";

    /** The longest date range one excuse may cover; approval writes marks for every day in it. */
    public static final int MAX_EXCUSE_DAYS = 31;

    public record HouseholdSibling(
            long studentId,
            String sisId,
            String displayName,
            String gradeLevel,
            long schoolId,
            String schoolName,
            long householdId) {}

    public record SubmitExcuseRequest(
            long primaryStudentId,
            List<Long> siblingStudentIds,
            LocalDate startDate,
            LocalDate endDate,
            String reasonCategory,
            String reasonNote,
            String submittedByName) {}

    public record SubmitExcuseResult(
            boolean ok,
            String batchToken,
            List<Long> excuseIds,
            List<Long> studentIds,
            String error) {

        static SubmitExcuseResult failure(String error) {
            return new SubmitExcuseResult(false, null, List.of(), List.of(), error);
        }
    }

    public record ReviewResult(
            boolean ok,
            int reviewedCount,
            int updatedPeriodRecordsCount,
            int affectedDatesCount,
            String status,
            String error) {

        static ReviewResult failure(String error) {
            return new ReviewResult(false, 0, 0, 0, null, error);
        }
    }

    private record ExcuseRow(
            long id,
            long studentId,
            long schoolId,
            String batchToken,
            LocalDate startDate,
            LocalDate endDate,
            String reasonCategory,
            String status) {}

    private final AttendanceAccessService accessService;
    private final AttendanceCodeRepository codeRepository;
    private final RecordClerkMarkService clerkMarkService;
    private final DailyAttendanceRollupService rollupService;

    public ReviewAbsenceExcuseService(
            AttendanceAccessService accessService,
            AttendanceCodeRepository codeRepository,
            RecordClerkMarkService clerkMarkService,
            DailyAttendanceRollupService rollupService) {
        this.accessService = Objects.requireNonNull(accessService, "accessService");
        this.codeRepository = Objects.requireNonNull(codeRepository, "codeRepository");
        this.clerkMarkService = Objects.requireNonNull(clerkMarkService, "clerkMarkService");
        this.rollupService = Objects.requireNonNull(rollupService, "rollupService");
    }

    public static String reasonCategoryLabel(String category) {
        if (category == null) {
            return "Other";
        }
        return REASON_CATEGORY_LABELS.getOrDefault(category.trim(), "Other");
    }

    public static String structuredNoteFor(String reasonCategory) {
        return "Parent excuse: " + reasonCategoryLabel(reasonCategory);
    }

    /** Finds other students who share at least one {@code dbo.household_members.household_id} with {@code studentId}. */
    public List<HouseholdSibling> findHouseholdSiblings(DataSource ds, long studentId) {
        Objects.requireNonNull(ds, "ds");
        return JdbcClient.create(ds)
                .sql("""
                        SELECT DISTINCT
                               st.id AS student_id,
                               st.sis_id,
                               COALESCE(NULLIF(LTRIM(RTRIM(st.preferred_first_name)), N''), st.first_name)
                                   + N' ' + st.last_name AS display_name,
                               st.grade_level,
                               COALESCE(
                                   (SELECT TOP (1) e.school_id
                                    FROM dbo.enrollments e
                                    WHERE e.student_id = st.id AND e.is_primary = 1 AND e.end_date IS NULL
                                    ORDER BY e.start_date DESC, e.id DESC),
                                   st.school_id
                               ) AS home_school_id,
                               sc.name AS school_name,
                               hm2.household_id
                        FROM dbo.household_members hm1
                        JOIN dbo.household_members hm2
                          ON hm2.household_id = hm1.household_id
                         AND hm2.student_id IS NOT NULL
                         AND hm2.student_id <> hm1.student_id
                        JOIN dbo.students st ON st.id = hm2.student_id
                        JOIN dbo.schools sc ON sc.id = COALESCE(
                            (SELECT TOP (1) e.school_id
                             FROM dbo.enrollments e
                             WHERE e.student_id = st.id AND e.is_primary = 1 AND e.end_date IS NULL
                             ORDER BY e.start_date DESC, e.id DESC),
                            st.school_id
                        )
                        WHERE hm1.student_id = ?
                        ORDER BY display_name, st.id
                        """)
                .param(studentId)
                .query((rs, n) -> new HouseholdSibling(
                        rs.getLong("student_id"),
                        rs.getString("sis_id"),
                        rs.getString("display_name"),
                        rs.getString("grade_level"),
                        rs.getLong("home_school_id"),
                        rs.getString("school_name"),
                        rs.getLong("household_id")))
                .list();
    }

    /**
     * Submits an absence excuse for {@code primaryStudentId} and optionally any selected siblings sharing
     * the same {@code household_id}. All rows in a sibling submission share one {@code batch_token} and are
     * inserted and audited per student inside one transaction.
     */
    public SubmitExcuseResult submitExcuse(DataSource ds, Long actorUserId, SubmitExcuseRequest request) {
        Objects.requireNonNull(ds, "ds");
        if (actorUserId == null || actorUserId <= 0) {
            return SubmitExcuseResult.failure("Sign in as attendance desk staff to record an absence excuse.");
        }
        if (request == null || request.primaryStudentId() <= 0
                || request.startDate() == null || request.endDate() == null) {
            return SubmitExcuseResult.failure("Student, start date, and end date are required.");
        }
        if (request.endDate().isBefore(request.startDate())) {
            return SubmitExcuseResult.failure("End date must be on or after start date.");
        }
        if (request.startDate().plusDays(MAX_EXCUSE_DAYS - 1L).isBefore(request.endDate())) {
            return SubmitExcuseResult.failure("An excuse can cover at most " + MAX_EXCUSE_DAYS + " days.");
        }
        String category = AttendanceDb.clean(request.reasonCategory());
        if (category == null) {
            category = "other";
        }
        if (!REASON_CATEGORY_LABELS.containsKey(category)) {
            return SubmitExcuseResult.failure("Choose a reason from the list.");
        }
        final String effectiveCategory = category;
        String note = AttendanceDb.clean(request.reasonNote());
        if (note != null && note.length() > 1000) {
            return SubmitExcuseResult.failure("The note can be at most 1000 characters.");
        }
        String submittedByName = AttendanceDb.clean(request.submittedByName());
        if (submittedByName != null && submittedByName.length() > 120) {
            return SubmitExcuseResult.failure("The name of who reported it can be at most 120 characters.");
        }
        AttendanceAccessService.SchoolAccess writeAccess = accessService.clerkWriteAccess(ds, actorUserId);
        if (!writeAccess.hasAny()) {
            return SubmitExcuseResult.failure("You do not have permission to record absence excuses.");
        }

        Set<Long> requestedSiblings = new LinkedHashSet<>();
        if (request.siblingStudentIds() != null) {
            for (Long sid : request.siblingStudentIds()) {
                if (sid != null && sid > 0 && sid != request.primaryStudentId()) {
                    requestedSiblings.add(sid);
                }
            }
        }

        return AttendanceDb.auditedInTransaction(ds, actorUserId, connection -> {
            // 1. Resolve primary student's household_id(s) and home school.
            List<Long> primaryHouseholds = findStudentHouseholdIds(connection, request.primaryStudentId());
            Long sharedHouseholdId = primaryHouseholds.isEmpty() ? null : primaryHouseholds.get(0);

            if (!requestedSiblings.isEmpty()) {
                if (primaryHouseholds.isEmpty()) {
                    return SubmitExcuseResult.failure(
                            "Cannot batch siblings because the primary student is not linked to a household.");
                }
                // Find a household shared by ALL requested siblings + primary student.
                sharedHouseholdId = findSharedHouseholdId(connection, primaryHouseholds, requestedSiblings);
                if (sharedHouseholdId == null) {
                    return SubmitExcuseResult.failure(
                            "Every selected sibling must belong to the same household as the primary student.");
                }
            }

            List<Long> allStudentIds = new ArrayList<>();
            allStudentIds.add(request.primaryStudentId());
            allStudentIds.addAll(requestedSiblings);

            Map<Long, Long> homeSchoolByStudent = new LinkedHashMap<>();
            for (Long sid : allStudentIds) {
                Long homeSchool = findHomeSchool(connection, sid);
                if (homeSchool == null) {
                    return SubmitExcuseResult.failure("Student " + sid + " was not found.");
                }
                if (!writeAccess.covers(homeSchool)) {
                    return SubmitExcuseResult.failure(
                            "You do not have attendance desk access at every selected student's school.");
                }
                homeSchoolByStudent.put(sid, homeSchool);
            }

            String batchToken = allStudentIds.size() > 1 ? UUID.randomUUID().toString() : null;
            List<Long> createdIds = new ArrayList<>(allStudentIds.size());
            Date sqlStart = Date.valueOf(request.startDate());
            Date sqlEnd = Date.valueOf(request.endDate());

            String insertSql = """
                    INSERT INTO dbo.absence_excuses
                        (student_id, school_id, household_id, batch_token, start_date, end_date,
                         reason_category, reason_note, submitted_by_name, submitted_by_user_id, status)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, N'pending');
                    SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                    """;

            for (Long sid : allStudentIds) {
                try (PreparedStatement ps = connection.prepareStatement(insertSql)) {
                    ps.setLong(1, sid);
                    ps.setLong(2, homeSchoolByStudent.get(sid));
                    if (sharedHouseholdId == null) {
                        ps.setNull(3, Types.BIGINT);
                    } else {
                        ps.setLong(3, sharedHouseholdId);
                    }
                    if (batchToken == null) {
                        ps.setNull(4, Types.NVARCHAR);
                    } else {
                        ps.setString(4, batchToken);
                    }
                    ps.setDate(5, sqlStart);
                    ps.setDate(6, sqlEnd);
                    ps.setString(7, effectiveCategory);
                    if (note == null) {
                        ps.setNull(8, Types.NVARCHAR);
                    } else {
                        ps.setString(8, note);
                    }
                    if (submittedByName == null) {
                        ps.setNull(9, Types.NVARCHAR);
                    } else {
                        ps.setString(9, submittedByName);
                    }
                    if (actorUserId == null) {
                        ps.setNull(10, Types.BIGINT);
                    } else {
                        ps.setLong(10, actorUserId);
                    }
                    boolean hasResult = ps.execute();
                    while (!hasResult && ps.getUpdateCount() != -1) {
                        hasResult = ps.getMoreResults();
                    }
                    if (hasResult) {
                        try (ResultSet rs = ps.getResultSet()) {
                            if (rs.next()) {
                                createdIds.add(rs.getLong(1));
                            }
                        }
                    }
                }
            }

            return new SubmitExcuseResult(true, batchToken, List.copyOf(createdIds), List.copyOf(allStudentIds), null);
        });
    }

    /** Approves one pending absence excuse and applies clerk-locked period marks across its date range. */
    public ReviewResult approveExcuse(
            DataSource ds, long actorUserId, long excuseId, String attendanceCode, String reviewNote) {
        return approveExcusesInternal(ds, actorUserId, excuseId, false, attendanceCode, reviewNote);
    }

    /** Approves a pending excuse AND all sibling pending excuses sharing its {@code batch_token} at authorized schools. */
    public ReviewResult approveExcuseBatch(
            DataSource ds, long actorUserId, long excuseId, String attendanceCode, String reviewNote) {
        return approveExcusesInternal(ds, actorUserId, excuseId, true, attendanceCode, reviewNote);
    }

    private ReviewResult approveExcusesInternal(
            DataSource ds,
            long actorUserId,
            long excuseId,
            boolean includeBatchSiblings,
            String attendanceCode,
            String reviewNote) {
        Objects.requireNonNull(ds, "ds");
        if (actorUserId <= 0 || excuseId <= 0) {
            return ReviewResult.failure("Absence excuse and signed-in clerk are required.");
        }
        AttendanceAccessService.SchoolAccess writeAccess = accessService.clerkWriteAccess(ds, actorUserId);
        if (!writeAccess.hasAny()) {
            return ReviewResult.failure("You do not have permission to review absence excuses.");
        }

        String cleanedNote = AttendanceDb.clean(reviewNote);
        if (cleanedNote != null && cleanedNote.length() > 400) {
            return ReviewResult.failure("The review note can be at most 400 characters.");
        }

        return AttendanceDb.auditedInTransaction(ds, actorUserId, connection -> {
            Map<String, AttendanceCode> codes = codeRepository.activeByCode(connection);
            AttendanceCode resolvedCode = resolveExcusedCode(codes, attendanceCode);
            if (resolvedCode == null) {
                return ReviewResult.failure("Attendance code must be an active excused absence code.");
            }

            ExcuseRow primary = loadExcuseForUpdate(connection, excuseId);
            // Access before status, one answer for both: another school's excuse is "not found", whatever its state.
            if (primary == null || !writeAccess.covers(primary.schoolId())) {
                return ReviewResult.failure(EXCUSE_NOT_FOUND);
            }
            if (!"pending".equals(primary.status())) {
                return ReviewResult.failure("This absence excuse has already been " + primary.status() + ".");
            }

            List<ExcuseRow> targets = new ArrayList<>();
            targets.add(primary);
            if (includeBatchSiblings && primary.batchToken() != null) {
                for (ExcuseRow sibling : loadPendingBatchForUpdate(connection, primary.batchToken(), primary.id())) {
                    if (writeAccess.covers(sibling.schoolId())) {
                        targets.add(sibling);
                    }
                }
            }

            int totalPeriodRecords = 0;
            Set<LocalDate> affectedDates = new LinkedHashSet<>();
            LocalDate today = rollupService.settings().today();
            // Locks are taken in (student id, date) order, the same order every attendance writer uses.
            targets.sort((a, b) -> a.studentId() != b.studentId()
                    ? Long.compare(a.studentId(), b.studentId())
                    : Long.compare(a.id(), b.id()));

            for (ExcuseRow excuse : targets) {
                try (PreparedStatement ps = connection.prepareStatement("""
                        UPDATE dbo.absence_excuses
                        SET status = N'approved',
                            reviewed_by_user_id = ?,
                            reviewed_at = SYSUTCDATETIME(),
                            review_note = ?,
                            applied_attendance_code_id = ?,
                            updated_at = SYSUTCDATETIME()
                        WHERE id = ?
                        """)) {
                    ps.setLong(1, actorUserId);
                    if (cleanedNote == null) {
                        ps.setNull(2, Types.NVARCHAR);
                    } else {
                        ps.setString(2, cleanedNote);
                    }
                    ps.setLong(3, resolvedCode.id());
                    ps.setLong(4, excuse.id());
                    ps.executeUpdate();
                }

                // Days up to today are written now; later days are applied on the morning of each day by
                // applyApprovedExcusesForDate, as unlocked marks a teacher can still change if the student turns up.
                LocalDate lastNow = excuse.endDate().isAfter(today) ? today : excuse.endDate();
                for (LocalDate d = excuse.startDate(); !d.isAfter(lastNow); d = d.plusDays(1)) {
                    int written = applyExcuseForDay(connection, ds, actorUserId, writeAccess, excuse, resolvedCode, d, false);
                    if (written > 0) {
                        totalPeriodRecords += written;
                        affectedDates.add(d);
                    }
                }
            }

            return new ReviewResult(true, targets.size(), totalPeriodRecords, affectedDates.size(), "approved", null);
        });
    }

    /**
     * Writes one approved excuse onto one day for one student, at the sections the clerk's schools cover: a period
     * with an absence mark becomes the excused code, locked; a period with no mark yet gets it too, locked on a past
     * day but unlocked today or later, so a teacher who sees the student can still mark them present; a period the
     * student attended keeps its mark. Takes the student's attendance-day lock and recomputes the daily rollup.
     * Returns the rows written.
     *
     * <p>With {@code automatic} (the 05:00 step and the nightly catch-up, no clerk at the keyboard) it only fills
     * periods with no mark or an unlocked teacher absence, always unlocked; desk, barcode, excuse and locked rows are
     * never replaced. Past days are locked afterwards by {@link #lockPastExcuseMarks}.
     */
    private int applyExcuseForDay(
            java.sql.Connection connection,
            DataSource ds,
            long actorUserId,
            AttendanceAccessService.SchoolAccess writeAccess,
            ExcuseRow excuse,
            AttendanceCode code,
            LocalDate day,
            boolean automatic) throws SQLException {
        List<RecordClerkMarkService.ScheduledSectionTarget> scheduled = clerkMarkService
                .loadScheduledSectionsForStudent(connection, excuse.studentId(), day)
                .stream()
                .filter(t -> RecordClerkMarkService.coversSection(writeAccess, t))
                .toList();
        if (scheduled.isEmpty()) {
            return 0;
        }
        AttendanceDb.lockStudentDay(ds, excuse.studentId(), day);
        Set<Long> marked = markedSections(connection, excuse.studentId(), day);
        List<RecordClerkMarkService.ScheduledSectionTarget> withMark = new ArrayList<>();
        List<RecordClerkMarkService.ScheduledSectionTarget> unmarked = new ArrayList<>();
        for (var t : scheduled) {
            (marked.contains(t.sectionId()) ? withMark : unmarked).add(t);
        }
        String label = structuredNoteFor(excuse.reasonCategory());
        // A past day is over: the desk's excuse is locked everywhere. Today, a period nobody has taken yet stays open
        // so a teacher who sees the student can still mark them present.
        boolean pastDay = day.isBefore(rollupService.settings().today());
        int written = clerkMarkService.upsertExcuseRowsInTransaction(
                connection, actorUserId, day, excuse.studentId(), withMark, code, label, !automatic, automatic)
                + clerkMarkService.upsertExcuseRowsInTransaction(
                        connection, actorUserId, day, excuse.studentId(), unmarked, code, label,
                        !automatic && pastDay, automatic);
        if (written > 0) {
            rollupService.recomputeInTransaction(connection, day, List.of(excuse.studentId()), true);
        }
        return written;
    }

    /**
     * The morning step: applies every approved excuse that covers {@code day} as unlocked desk marks (see
     * {@link #applyExcuseForDay}), each under its reviewer as the audit actor and within that reviewer's current
     * schools. Safe to run more than once: a period already carrying the excuse's code, or any present mark, is left
     * alone. Returns the rows written.
     */
    public int applyApprovedExcusesForDate(DataSource ds, LocalDate day) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(day, "day");
        record Approved(ExcuseRow excuse, long reviewerId, long codeId) {}
        List<Approved> approved = JdbcClient.create(ds)
                .sql("""
                        SELECT id, student_id, school_id, batch_token, start_date, end_date, reason_category, status,
                               reviewed_by_user_id, applied_attendance_code_id
                        FROM dbo.absence_excuses
                        WHERE status = N'approved'
                          AND start_date <= ? AND end_date >= ?
                          AND reviewed_by_user_id IS NOT NULL
                          AND applied_attendance_code_id IS NOT NULL
                        -- Per student, the excuse approved first fills the day; a later one finds it filled.
                        ORDER BY student_id, reviewed_at, id
                        """)
                .params(Date.valueOf(day), Date.valueOf(day))
                .query((rs, n) -> new Approved(
                        mapExcuse(rs), rs.getLong("reviewed_by_user_id"), rs.getLong("applied_attendance_code_id")))
                .list();
        int total = 0;
        for (Approved a : approved) {
            AttendanceAccessService.SchoolAccess access = accessService.clerkWriteAccess(ds, a.reviewerId());
            if (!access.hasAny()) {
                LOG.log(System.Logger.Level.WARNING,
                        "Approved excuse {0} was not applied on {1}: its reviewer no longer records attendance marks; "
                                + "the Attendance Desk must mark the day", a.excuse().id(), day);
                continue;
            }
            total += AttendanceDb.auditedInTransaction(ds, a.reviewerId(), connection -> {
                AttendanceCode code = codeRepository.activeList(connection).stream()
                        .filter(c -> c.id() == a.codeId() && c.isAbsentExcused())
                        .findFirst()
                        .orElse(null);
                if (code == null) {
                    return 0;
                }
                return applyExcuseForDay(connection, ds, a.reviewerId(), access, a.excuse(), code, day, true);
            });
        }
        return total;
    }

    /**
     * End of day for excuses: locks every excuse mark ({@code source = 'excuse'}) still unlocked on a day before
     * {@code today}, so past days are uniformly locked once the chance for a teacher to mark the student present has
     * gone. Run by the nightly sweep as a system job (no audit actor); the lock is credited to whoever recorded the
     * mark. Desk marks a clerk chose to leave unlocked ({@code source = 'clerk'}) are left as the clerk chose. Returns
     * the rows locked.
     */
    public int lockPastExcuseMarks(DataSource ds, LocalDate today) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(today, "today");
        return AttendanceDb.auditedInTransaction(ds, null, connection -> {
            try (PreparedStatement ps = connection.prepareStatement("""
                    UPDATE dbo.attendance_records
                    SET clerk_locked = 1,
                        locked_by_user_id = recorded_by_user_id,
                        locked_at = SYSUTCDATETIME(),
                        updated_at = SYSUTCDATETIME()
                    WHERE source = N'excuse'
                      AND clerk_locked = 0
                      AND attendance_date < ?
                    """)) {
                ps.setDate(1, Date.valueOf(today));
                return ps.executeUpdate();
            }
        });
    }

    private static Set<Long> markedSections(java.sql.Connection connection, long studentId, LocalDate day)
            throws SQLException {
        Set<Long> sections = new java.util.HashSet<>();
        try (PreparedStatement ps = connection.prepareStatement(
                "SELECT section_id FROM dbo.attendance_records WHERE student_id = ? AND attendance_date = ?")) {
            ps.setLong(1, studentId);
            ps.setDate(2, Date.valueOf(day));
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    sections.add(rs.getLong(1));
                }
            }
        }
        return sections;
    }

    /** Denies one pending absence excuse. */
    public ReviewResult denyExcuse(DataSource ds, long actorUserId, long excuseId, String reviewNote) {
        Objects.requireNonNull(ds, "ds");
        if (actorUserId <= 0 || excuseId <= 0) {
            return ReviewResult.failure("Absence excuse and signed-in clerk are required.");
        }
        AttendanceAccessService.SchoolAccess writeAccess = accessService.clerkWriteAccess(ds, actorUserId);
        if (!writeAccess.hasAny()) {
            return ReviewResult.failure("You do not have permission to review absence excuses.");
        }
        String cleanedNote = AttendanceDb.clean(reviewNote);
        if (cleanedNote != null && cleanedNote.length() > 400) {
            return ReviewResult.failure("The review note can be at most 400 characters.");
        }

        return AttendanceDb.auditedInTransaction(ds, actorUserId, connection -> {
            ExcuseRow excuse = loadExcuseForUpdate(connection, excuseId);
            // Access before status, one answer for both: another school's excuse is "not found", whatever its state.
            if (excuse == null || !writeAccess.covers(excuse.schoolId())) {
                return ReviewResult.failure(EXCUSE_NOT_FOUND);
            }
            if (!"pending".equals(excuse.status())) {
                return ReviewResult.failure("This absence excuse has already been " + excuse.status() + ".");
            }
            try (PreparedStatement ps = connection.prepareStatement("""
                    UPDATE dbo.absence_excuses
                    SET status = N'denied',
                        reviewed_by_user_id = ?,
                        reviewed_at = SYSUTCDATETIME(),
                        review_note = ?,
                        updated_at = SYSUTCDATETIME()
                    WHERE id = ?
                    """)) {
                ps.setLong(1, actorUserId);
                if (cleanedNote == null) {
                    ps.setNull(2, Types.NVARCHAR);
                } else {
                    ps.setString(2, cleanedNote);
                }
                ps.setLong(3, excuse.id());
                ps.executeUpdate();
            }
            return new ReviewResult(true, 1, 0, 0, "denied", null);
        });
    }

    /** Like l24's ReviewAbsenceExcuse: only an active excused-absence code may be applied. */
    private static AttendanceCode resolveExcusedCode(Map<String, AttendanceCode> codes, String requestedCode) {
        String normalized = AttendanceCodeRepository.normalizeCode(requestedCode);
        if (normalized == null) {
            return codes.values().stream()
                    .filter(c -> c.active() && c.isAbsentExcused())
                    .findFirst()
                    .orElse(null);
        }
        AttendanceCode chosen = codes.get(normalized);
        return chosen != null && chosen.active() && chosen.isAbsentExcused() ? chosen : null;
    }

    /** The student's home school (open primary enrollment, else {@code students.school_id}), if the student exists. */
    public java.util.Optional<Long> homeSchoolOf(DataSource ds, long studentId) {
        Objects.requireNonNull(ds, "ds");
        return JdbcClient.create(ds)
                .sql("""
                        SELECT COALESCE(
                            (SELECT TOP (1) e.school_id
                             FROM dbo.enrollments e
                             WHERE e.student_id = st.id AND e.is_primary = 1 AND e.end_date IS NULL
                             ORDER BY e.start_date DESC, e.id DESC),
                            st.school_id)
                        FROM dbo.students st
                        WHERE st.id = ?
                        """)
                .param(studentId)
                .query(Long.class)
                .optional();
    }

    private static List<Long> findStudentHouseholdIds(Connection connection, long studentId) throws SQLException {
        List<Long> ids = new ArrayList<>();
        try (PreparedStatement ps = connection.prepareStatement(
                "SELECT household_id FROM dbo.household_members WHERE student_id = ? ORDER BY household_id")) {
            ps.setLong(1, studentId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    ids.add(rs.getLong(1));
                }
            }
        }
        return ids;
    }

    private static Long findSharedHouseholdId(
            Connection connection, List<Long> candidateHouseholds, Set<Long> siblingIds) throws SQLException {
        String sibJson = AttendanceDb.JSON.writeValueAsString(siblingIds);
        for (Long hhId : candidateHouseholds) {
            try (PreparedStatement ps = connection.prepareStatement("""
                    SELECT COUNT(DISTINCT hm.student_id)
                    FROM dbo.household_members hm
                    JOIN (SELECT CAST([value] AS BIGINT) AS student_id FROM OPENJSON(?)) sib
                      ON sib.student_id = hm.student_id
                    WHERE hm.household_id = ?
                    """)) {
                ps.setString(1, sibJson);
                ps.setLong(2, hhId);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next() && rs.getInt(1) == siblingIds.size()) {
                        return hhId;
                    }
                }
            }
        }
        return null;
    }

    private static Long findHomeSchool(Connection connection, long studentId) throws SQLException {
        try (PreparedStatement ps = connection.prepareStatement("""
                SELECT COALESCE(
                    (SELECT TOP (1) e.school_id
                     FROM dbo.enrollments e
                     WHERE e.student_id = st.id AND e.is_primary = 1 AND e.end_date IS NULL
                     ORDER BY e.start_date DESC, e.id DESC),
                    st.school_id
                )
                FROM dbo.students st
                WHERE st.id = ?
                """)) {
            ps.setLong(1, studentId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getLong(1) : null;
            }
        }
    }

    private static ExcuseRow loadExcuseForUpdate(Connection connection, long excuseId) throws SQLException {
        try (PreparedStatement ps = connection.prepareStatement("""
                SELECT id, student_id, school_id, batch_token, start_date, end_date, reason_category, status
                FROM dbo.absence_excuses WITH (UPDLOCK, ROWLOCK)
                WHERE id = ?
                """)) {
            ps.setLong(1, excuseId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? mapExcuse(rs) : null;
            }
        }
    }

    private static List<ExcuseRow> loadPendingBatchForUpdate(
            Connection connection, String batchToken, long excludeId) throws SQLException {
        List<ExcuseRow> rows = new ArrayList<>();
        try (PreparedStatement ps = connection.prepareStatement("""
                SELECT id, student_id, school_id, batch_token, start_date, end_date, reason_category, status
                FROM dbo.absence_excuses WITH (UPDLOCK, ROWLOCK)
                WHERE batch_token = ? AND status = N'pending' AND id <> ?
                ORDER BY id
                """)) {
            ps.setString(1, batchToken);
            ps.setLong(2, excludeId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    rows.add(mapExcuse(rs));
                }
            }
        }
        return rows;
    }

    private static ExcuseRow mapExcuse(ResultSet rs) throws SQLException {
        return new ExcuseRow(
                rs.getLong("id"),
                rs.getLong("student_id"),
                rs.getLong("school_id"),
                rs.getString("batch_token"),
                rs.getDate("start_date").toLocalDate(),
                rs.getDate("end_date").toLocalDate(),
                rs.getString("reason_category"),
                rs.getString("status"));
    }
}
