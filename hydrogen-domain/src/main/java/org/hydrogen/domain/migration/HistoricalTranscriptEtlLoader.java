package org.hydrogen.domain.migration;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.time.LocalDateTime;
import java.util.Locale;
import java.util.Objects;
import org.hydrogen.domain.migration.MigrationModels.AppliedKeyEntry;
import org.hydrogen.domain.migration.MigrationModels.LoadRowOutcome;
import org.hydrogen.domain.migration.MigrationModels.StagedRowRecord;
import org.hydrogen.migrate.historical.AttendanceTranscriptSpecs;
import org.hydrogen.migrate.historical.HistoricalDomain;
import org.hydrogen.migrate.historical.HistoricalRowSpec;
import tools.jackson.databind.json.JsonMapper;

/**
 * {@link HistoricalDomainLoader} implementation for historical transcript entries
 * ({@link HistoricalDomain#TRANSCRIPT_HISTORY} -> {@code dbo.transcript_entries}) and historical term marks
 * ({@link HistoricalDomain#TERM_MARKS} -> {@code dbo.term_marks}).
 *
 * <p>Enforces:
 * <ul>
 *   <li>Natural-key idempotency on {@code (student_id, school_year_id, course_code, term_label)} for
 *       transcript history and {@code (student_id, section_id, grading_period_id)} for term marks;</li>
 *   <li>Exact {@link BigDecimal} credits ({@code credits_earned <= credits_attempted}), GPA / weighted GPA
 *       points, transfer metadata, and {@code status = N'approved'} for imported term marks;</li>
 *   <li>Preservation of existing {@code status = N'amended'} official transcript rows (returns
 *       {@link LoadRowOutcome#SKIPPED});</li>
 *   <li>Full rollback safety using {@code SCOPE_IDENTITY()} (never {@code OUTPUT INSERTED.id}) and Jackson 3
 *       {@code priorSnapshotJson} restoration on {@code UPDATE} reversal.</li>
 * </ul>
 */
public final class HistoricalTranscriptEtlLoader implements HistoricalDomainLoader {

    public static final String TABLE_TRANSCRIPT_ENTRIES = "dbo.transcript_entries";
    public static final String TABLE_TERM_MARKS = "dbo.term_marks";

    private static final BigDecimal ZERO_CREDITS = new BigDecimal("0.00");
    private static final String DEFAULT_COURSE_LEVEL = "regular";
    private static final String STATUS_POSTED = "posted";
    private static final String STATUS_AMENDED = "amended";
    private static final String STATUS_APPROVED = "approved";
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final HistoricalDomain domain;
    private final HistoricalRowSpec rowSpec;

    /** Creates a loader for {@link HistoricalDomain#TRANSCRIPT_HISTORY}. */
    public static HistoricalTranscriptEtlLoader transcriptHistoryLoader() {
        return new HistoricalTranscriptEtlLoader(HistoricalDomain.TRANSCRIPT_HISTORY);
    }

    /** Creates a loader for {@link HistoricalDomain#TERM_MARKS}. */
    public static HistoricalTranscriptEtlLoader termMarksLoader() {
        return new HistoricalTranscriptEtlLoader(HistoricalDomain.TERM_MARKS);
    }

    public HistoricalTranscriptEtlLoader(HistoricalDomain domain) {
        this.domain = Objects.requireNonNull(domain, "domain");
        this.rowSpec = switch (domain) {
            case TRANSCRIPT_HISTORY -> AttendanceTranscriptSpecs.transcriptHistorySpec();
            case TERM_MARKS -> AttendanceTranscriptSpecs.termMarksSpec();
            default -> throw new IllegalArgumentException(
                    "HistoricalTranscriptEtlLoader supports only TRANSCRIPT_HISTORY and TERM_MARKS, got: "
                            + domain.code());
        };
    }

    @Override
    public HistoricalDomain domain() {
        return domain;
    }

    @Override
    public HistoricalRowSpec rowSpec() {
        return rowSpec;
    }

    @Override
    public LoadRowOutcome applyRow(
            Connection conn,
            long actorUserId,
            long batchId,
            StagedRowRecord row,
            AppliedKeyRecorder recorder) throws SQLException {
        Objects.requireNonNull(conn, "conn");
        Objects.requireNonNull(row, "row");
        Objects.requireNonNull(recorder, "recorder");
        return switch (domain) {
            case TRANSCRIPT_HISTORY -> applyTranscriptRow(conn, actorUserId, row, recorder);
            case TERM_MARKS -> applyTermMarkRow(conn, actorUserId, row, recorder);
            default -> throw new IllegalStateException("Unsupported transcript domain: " + domain.code());
        };
    }

    @Override
    public void rollbackAppliedKey(Connection conn, long actorUserId, AppliedKeyEntry key) throws SQLException {
        Objects.requireNonNull(conn, "conn");
        Objects.requireNonNull(key, "key");
        if (TABLE_TRANSCRIPT_ENTRIES.equalsIgnoreCase(key.targetTable())) {
            rollbackTranscriptEntry(conn, key);
        } else if (TABLE_TERM_MARKS.equalsIgnoreCase(key.targetTable())) {
            rollbackTermMark(conn, key);
        } else {
            throw new IllegalArgumentException(
                    "Unexpected target table for transcript/term-mark rollback: " + key.targetTable());
        }
    }

    // ---- 1. TRANSCRIPT_HISTORY (dbo.transcript_entries) ------------------------------------------------

    private record StudentRef(long id, long defaultSchoolId) {}

    private record ExistingTranscriptRow(
            long id,
            long schoolId,
            String courseTitle,
            String scedCode,
            String subjectArea,
            String gradeLevel,
            String letterGrade,
            BigDecimal percentage,
            BigDecimal gpaPoints,
            BigDecimal weightedGpaPoints,
            BigDecimal creditsAttempted,
            BigDecimal creditsEarned,
            String courseLevel,
            boolean isTransfer,
            String transferSchoolName,
            boolean retakeExcluded,
            String status,
            Long postedByUserId,
            LocalDateTime postedAt,
            LocalDateTime amendedAt,
            String mmcSubRequirement) {}

    record TranscriptEntrySnapshot(
            long schoolId,
            String courseTitle,
            String scedCode,
            String subjectArea,
            String gradeLevel,
            String letterGrade,
            String percentage,
            String gpaPoints,
            String weightedGpaPoints,
            String creditsAttempted,
            String creditsEarned,
            String courseLevel,
            boolean isTransfer,
            String transferSchoolName,
            boolean retakeExcluded,
            String status,
            Long postedByUserId,
            String postedAt,
            String amendedAt,
            String mmcSubRequirement) {}

    private LoadRowOutcome applyTranscriptRow(
            Connection conn,
            long actorUserId,
            StagedRowRecord row,
            AppliedKeyRecorder recorder) throws SQLException {
        String sisId = requireField(row, "student_sis_id");
        String schoolYear = requireField(row, "school_year");
        String courseCode = requireField(row, "course_code");
        String courseTitle = requireField(row, "course_title");
        String termLabel = requireField(row, "term_label");
        String letterGrade = requireField(row, "letter_grade");

        BigDecimal creditsAttempted = parseExactDecimal(requireField(row, "credits_attempted"), 2);
        BigDecimal creditsEarned = parseExactDecimal(requireField(row, "credits_earned"), 2);
        if (creditsEarned.compareTo(creditsAttempted) > 0) {
            throw new IllegalStateException(
                    "Line " + row.sourceLine() + ": credits_earned exceeds credits_attempted");
        }

        BigDecimal gpaPoints = parseExactDecimal(requireField(row, "gpa_points"), 3);
        BigDecimal weightedGpaPoints = parseOptionalDecimal(row.field("weighted_gpa_points"), 3);
        if (weightedGpaPoints == null) {
            weightedGpaPoints = gpaPoints;
        }
        BigDecimal percentage = parseOptionalDecimal(row.field("percentage"), 3);

        String scedCode = blankToNull(row.field("sced_code"));
        String subjectArea = blankToNull(row.field("subject_area"));
        String gradeLevel = blankToNull(row.field("grade_level"));
        String courseLevel = row.field("course_level").isEmpty()
                ? DEFAULT_COURSE_LEVEL
                : row.field("course_level").toLowerCase(Locale.ROOT);
        boolean isTransfer = parseOptionalBoolean(row.field("is_transfer"), false);
        String transferSchoolName = blankToNull(row.field("transfer_school_name"));
        boolean retakeExcluded = parseOptionalBoolean(row.field("retake_excluded"), false);
        String mmcSubRequirement = blankToNull(row.field("mmc_sub_requirement"));
        if (mmcSubRequirement != null) {
            mmcSubRequirement = mmcSubRequirement.toLowerCase(Locale.ROOT);
        }

        StudentRef student = resolveStudent(conn, sisId, row.sourceLine());
        long schoolYearId = resolveSchoolYearId(conn, schoolYear, row.sourceLine());
        long schoolId = resolveTranscriptSchoolId(conn, student, schoolYearId, row.field("school_code"),
                row.sourceLine());

        ExistingTranscriptRow existing = findExistingTranscript(conn, student.id(), schoolYearId, courseCode,
                termLabel);
        if (existing != null) {
            if (STATUS_AMENDED.equalsIgnoreCase(existing.status())) {
                return LoadRowOutcome.SKIPPED;
            }
            if (existing.schoolId() == schoolId
                    && Objects.equals(existing.courseTitle(), courseTitle)
                    && Objects.equals(existing.scedCode(), scedCode)
                    && Objects.equals(existing.subjectArea(), subjectArea)
                    && Objects.equals(existing.gradeLevel(), gradeLevel)
                    && Objects.equals(existing.letterGrade(), letterGrade)
                    && decimalsEqual(existing.percentage(), percentage)
                    && decimalsEqual(existing.gpaPoints(), gpaPoints)
                    && decimalsEqual(existing.weightedGpaPoints(), weightedGpaPoints)
                    && decimalsEqual(existing.creditsAttempted(), creditsAttempted)
                    && decimalsEqual(existing.creditsEarned(), creditsEarned)
                    && Objects.equals(existing.courseLevel(), courseLevel)
                    && existing.isTransfer() == isTransfer
                    && Objects.equals(existing.transferSchoolName(), transferSchoolName)
                    && existing.retakeExcluded() == retakeExcluded
                    && Objects.equals(existing.mmcSubRequirement(), mmcSubRequirement)) {
                return LoadRowOutcome.SKIPPED;
            }

            TranscriptEntrySnapshot prior = new TranscriptEntrySnapshot(
                    existing.schoolId(),
                    existing.courseTitle(),
                    existing.scedCode(),
                    existing.subjectArea(),
                    existing.gradeLevel(),
                    existing.letterGrade(),
                    decimalToString(existing.percentage()),
                    decimalToString(existing.gpaPoints()),
                    decimalToString(existing.weightedGpaPoints()),
                    decimalToString(existing.creditsAttempted()),
                    decimalToString(existing.creditsEarned()),
                    existing.courseLevel(),
                    existing.isTransfer(),
                    existing.transferSchoolName(),
                    existing.retakeExcluded(),
                    existing.status(),
                    existing.postedByUserId(),
                    existing.postedAt() == null ? null : existing.postedAt().toString(),
                    existing.amendedAt() == null ? null : existing.amendedAt().toString(),
                    existing.mmcSubRequirement());
            String priorJson = JSON.writeValueAsString(prior);

            try (PreparedStatement upd = conn.prepareStatement("""
                    UPDATE dbo.transcript_entries
                    SET school_id = ?,
                        course_title = ?,
                        sced_code = ?,
                        subject_area = ?,
                        grade_level = ?,
                        letter_grade = ?,
                        percentage = ?,
                        gpa_points = ?,
                        weighted_gpa_points = ?,
                        credits_attempted = ?,
                        credits_earned = ?,
                        course_level = ?,
                        is_transfer = ?,
                        transfer_school_name = ?,
                        retake_excluded = ?,
                        mmc_sub_requirement = ?,
                        posted_by_user_id = ?,
                        updated_at = SYSUTCDATETIME()
                    WHERE id = ?
                    """)) {
                upd.setLong(1, schoolId);
                upd.setString(2, courseTitle);
                setNullableString(upd, 3, scedCode);
                setNullableString(upd, 4, subjectArea);
                setNullableString(upd, 5, gradeLevel);
                upd.setString(6, letterGrade);
                setNullableDecimal(upd, 7, percentage);
                upd.setBigDecimal(8, gpaPoints);
                upd.setBigDecimal(9, weightedGpaPoints);
                upd.setBigDecimal(10, creditsAttempted);
                upd.setBigDecimal(11, creditsEarned);
                upd.setString(12, courseLevel);
                upd.setBoolean(13, isTransfer);
                setNullableString(upd, 14, transferSchoolName);
                upd.setBoolean(15, retakeExcluded);
                setNullableString(upd, 16, mmcSubRequirement);
                upd.setLong(17, actorUserId);
                upd.setLong(18, existing.id());
                upd.executeUpdate();
            }

            recorder.recordUpdate(row.id(), TABLE_TRANSCRIPT_ENTRIES, existing.id(), priorJson);
            return LoadRowOutcome.UPDATED;
        }

        String finalMmc = mmcSubRequirement;
        BigDecimal finalWeighted = weightedGpaPoints;
        long insertedId = insertReturningId(conn, """
                SET NOCOUNT ON;
                INSERT INTO dbo.transcript_entries (
                    student_id, school_year_id, school_id, term_mark_id,
                    course_code, course_title, sced_code, subject_area, grade_level, term_label,
                    letter_grade, percentage, gpa_points, weighted_gpa_points,
                    credits_attempted, credits_earned, course_level,
                    is_transfer, transfer_school_name, retake_excluded,
                    status, posted_by_user_id, mmc_sub_requirement
                ) VALUES (?, ?, ?, NULL, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, N'posted', ?, ?);
                SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                """, ps -> {
            ps.setLong(1, student.id());
            ps.setLong(2, schoolYearId);
            ps.setLong(3, schoolId);
            ps.setString(4, courseCode);
            ps.setString(5, courseTitle);
            setNullableString(ps, 6, scedCode);
            setNullableString(ps, 7, subjectArea);
            setNullableString(ps, 8, gradeLevel);
            ps.setString(9, termLabel);
            ps.setString(10, letterGrade);
            setNullableDecimal(ps, 11, percentage);
            ps.setBigDecimal(12, gpaPoints);
            ps.setBigDecimal(13, finalWeighted);
            ps.setBigDecimal(14, creditsAttempted);
            ps.setBigDecimal(15, creditsEarned);
            ps.setString(16, courseLevel);
            ps.setBoolean(17, isTransfer);
            setNullableString(ps, 18, transferSchoolName);
            ps.setBoolean(19, retakeExcluded);
            ps.setLong(20, actorUserId);
            setNullableString(ps, 21, finalMmc);
        });

        recorder.recordInsert(row.id(), TABLE_TRANSCRIPT_ENTRIES, insertedId);
        return LoadRowOutcome.INSERTED;
    }

    private void rollbackTranscriptEntry(Connection conn, AppliedKeyEntry key) throws SQLException {
        if (key.isInsert()) {
            try (PreparedStatement del = conn.prepareStatement(
                    "DELETE FROM dbo.transcript_entries WHERE id = ?")) {
                del.setLong(1, key.targetRecordId());
                del.executeUpdate();
            }
            return;
        }
        if (key.isUpdate()) {
            TranscriptEntrySnapshot snap = JSON.readValue(key.priorSnapshotJson(), TranscriptEntrySnapshot.class);
            try (PreparedStatement upd = conn.prepareStatement("""
                    UPDATE dbo.transcript_entries
                    SET school_id = ?,
                        course_title = ?,
                        sced_code = ?,
                        subject_area = ?,
                        grade_level = ?,
                        letter_grade = ?,
                        percentage = ?,
                        gpa_points = ?,
                        weighted_gpa_points = ?,
                        credits_attempted = ?,
                        credits_earned = ?,
                        course_level = ?,
                        is_transfer = ?,
                        transfer_school_name = ?,
                        retake_excluded = ?,
                        status = ?,
                        posted_by_user_id = ?,
                        posted_at = COALESCE(?, posted_at),
                        amended_at = ?,
                        mmc_sub_requirement = ?,
                        updated_at = SYSUTCDATETIME()
                    WHERE id = ?
                    """)) {
                upd.setLong(1, snap.schoolId());
                upd.setString(2, snap.courseTitle());
                setNullableString(upd, 3, snap.scedCode());
                setNullableString(upd, 4, snap.subjectArea());
                setNullableString(upd, 5, snap.gradeLevel());
                upd.setString(6, snap.letterGrade());
                setNullableDecimal(upd, 7, stringToDecimal(snap.percentage()));
                upd.setBigDecimal(8, new BigDecimal(snap.gpaPoints()));
                upd.setBigDecimal(9, new BigDecimal(snap.weightedGpaPoints()));
                upd.setBigDecimal(10, new BigDecimal(snap.creditsAttempted()));
                upd.setBigDecimal(11, new BigDecimal(snap.creditsEarned()));
                upd.setString(12, snap.courseLevel());
                upd.setBoolean(13, snap.isTransfer());
                setNullableString(upd, 14, snap.transferSchoolName());
                upd.setBoolean(15, snap.retakeExcluded());
                upd.setString(16, snap.status() == null ? STATUS_POSTED : snap.status());
                setNullableLong(upd, 17, snap.postedByUserId());
                setNullableDateTime(upd, 18, snap.postedAt());
                setNullableDateTime(upd, 19, snap.amendedAt());
                setNullableString(upd, 20, snap.mmcSubRequirement());
                upd.setLong(21, key.targetRecordId());
                upd.executeUpdate();
            }
        }
    }

    // ---- 2. TERM_MARKS (dbo.term_marks) ----------------------------------------------------------------

    private record SectionInfo(long id, long schoolYearId, long schoolId) {}

    private record ExistingTermMarkRow(
            long id,
            long schoolYearId,
            long schoolId,
            BigDecimal percentage,
            String letterGrade,
            BigDecimal gpaPoints,
            BigDecimal creditsAttempted,
            BigDecimal creditsEarned,
            String comment,
            String status,
            Long postedByUserId,
            LocalDateTime postedAt,
            Long approvedByUserId,
            LocalDateTime approvedAt) {}

    record TermMarkSnapshot(
            long schoolYearId,
            long schoolId,
            String percentage,
            String letterGrade,
            String gpaPoints,
            String creditsAttempted,
            String creditsEarned,
            String comment,
            String status,
            Long postedByUserId,
            String postedAt,
            Long approvedByUserId,
            String approvedAt) {}

    private LoadRowOutcome applyTermMarkRow(
            Connection conn,
            long actorUserId,
            StagedRowRecord row,
            AppliedKeyRecorder recorder) throws SQLException {
        String sisId = requireField(row, "student_sis_id");
        String gradingPeriodCode = requireField(row, "grading_period_code");
        String letterGrade = blankToNull(row.field("letter_grade"));
        BigDecimal percentage = parseOptionalDecimal(row.field("percentage"), 3);
        BigDecimal gpaPoints = parseOptionalDecimal(row.field("gpa_points"), 3);
        BigDecimal creditsAttempted = parseOptionalDecimal(row.field("credits_attempted"), 2);
        if (creditsAttempted == null) {
            creditsAttempted = ZERO_CREDITS;
        }
        BigDecimal creditsEarned = parseOptionalDecimal(row.field("credits_earned"), 2);
        if (creditsEarned == null) {
            creditsEarned = ZERO_CREDITS;
        }
        if (creditsEarned.compareTo(creditsAttempted) > 0) {
            throw new IllegalStateException(
                    "Line " + row.sourceLine() + ": credits_earned exceeds credits_attempted");
        }
        String comment = blankToNull(row.field("comment"));

        StudentRef student = resolveStudent(conn, sisId, row.sourceLine());
        SectionInfo section = resolveSection(
                conn,
                row.field("section_id"),
                row.field("school_year"),
                row.field("course_code"),
                row.field("section_number"),
                row.field("school_code"),
                student.defaultSchoolId(),
                row.sourceLine());
        long gradingPeriodId = resolveGradingPeriodId(
                conn, section.schoolYearId(), section.schoolId(), gradingPeriodCode, row.sourceLine());

        ExistingTermMarkRow existing = findExistingTermMark(conn, student.id(), section.id(), gradingPeriodId);
        if (existing != null) {
            if (existing.schoolYearId() == section.schoolYearId()
                    && existing.schoolId() == section.schoolId()
                    && decimalsEqual(existing.percentage(), percentage)
                    && Objects.equals(existing.letterGrade(), letterGrade)
                    && decimalsEqual(existing.gpaPoints(), gpaPoints)
                    && decimalsEqual(existing.creditsAttempted(), creditsAttempted)
                    && decimalsEqual(existing.creditsEarned(), creditsEarned)
                    && Objects.equals(existing.comment(), comment)
                    && STATUS_APPROVED.equalsIgnoreCase(existing.status())) {
                return LoadRowOutcome.SKIPPED;
            }

            TermMarkSnapshot prior = new TermMarkSnapshot(
                    existing.schoolYearId(),
                    existing.schoolId(),
                    decimalToString(existing.percentage()),
                    existing.letterGrade(),
                    decimalToString(existing.gpaPoints()),
                    decimalToString(existing.creditsAttempted()),
                    decimalToString(existing.creditsEarned()),
                    existing.comment(),
                    existing.status(),
                    existing.postedByUserId(),
                    existing.postedAt() == null ? null : existing.postedAt().toString(),
                    existing.approvedByUserId(),
                    existing.approvedAt() == null ? null : existing.approvedAt().toString());
            String priorJson = JSON.writeValueAsString(prior);

            try (PreparedStatement upd = conn.prepareStatement("""
                    UPDATE dbo.term_marks
                    SET school_year_id = ?,
                        school_id = ?,
                        percentage = ?,
                        letter_grade = ?,
                        gpa_points = ?,
                        credits_attempted = ?,
                        credits_earned = ?,
                        comment = ?,
                        status = N'approved',
                        approved_by_user_id = ?,
                        approved_at = SYSUTCDATETIME(),
                        updated_at = SYSUTCDATETIME()
                    WHERE id = ?
                    """)) {
                upd.setLong(1, section.schoolYearId());
                upd.setLong(2, section.schoolId());
                setNullableDecimal(upd, 3, percentage);
                setNullableString(upd, 4, letterGrade);
                setNullableDecimal(upd, 5, gpaPoints);
                upd.setBigDecimal(6, creditsAttempted);
                upd.setBigDecimal(7, creditsEarned);
                setNullableString(upd, 8, comment);
                upd.setLong(9, actorUserId);
                upd.setLong(10, existing.id());
                upd.executeUpdate();
            }

            recorder.recordUpdate(row.id(), TABLE_TERM_MARKS, existing.id(), priorJson);
            return LoadRowOutcome.UPDATED;
        }

        BigDecimal finalCreditsAttempted = creditsAttempted;
        BigDecimal finalCreditsEarned = creditsEarned;
        long insertedId = insertReturningId(conn, """
                SET NOCOUNT ON;
                INSERT INTO dbo.term_marks (
                    student_id, section_id, grading_period_id, school_year_id, school_id,
                    percentage, letter_grade, gpa_points, credits_attempted, credits_earned,
                    comment, status, approved_by_user_id, approved_at
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, N'approved', ?, SYSUTCDATETIME());
                SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                """, ps -> {
            ps.setLong(1, student.id());
            ps.setLong(2, section.id());
            ps.setLong(3, gradingPeriodId);
            ps.setLong(4, section.schoolYearId());
            ps.setLong(5, section.schoolId());
            setNullableDecimal(ps, 6, percentage);
            setNullableString(ps, 7, letterGrade);
            setNullableDecimal(ps, 8, gpaPoints);
            ps.setBigDecimal(9, finalCreditsAttempted);
            ps.setBigDecimal(10, finalCreditsEarned);
            setNullableString(ps, 11, comment);
            ps.setLong(12, actorUserId);
        });

        recorder.recordInsert(row.id(), TABLE_TERM_MARKS, insertedId);
        return LoadRowOutcome.INSERTED;
    }

    private void rollbackTermMark(Connection conn, AppliedKeyEntry key) throws SQLException {
        if (key.isInsert()) {
            try (PreparedStatement del = conn.prepareStatement(
                    "DELETE FROM dbo.term_marks WHERE id = ?")) {
                del.setLong(1, key.targetRecordId());
                del.executeUpdate();
            }
            return;
        }
        if (key.isUpdate()) {
            TermMarkSnapshot snap = JSON.readValue(key.priorSnapshotJson(), TermMarkSnapshot.class);
            try (PreparedStatement upd = conn.prepareStatement("""
                    UPDATE dbo.term_marks
                    SET school_year_id = ?,
                        school_id = ?,
                        percentage = ?,
                        letter_grade = ?,
                        gpa_points = ?,
                        credits_attempted = ?,
                        credits_earned = ?,
                        comment = ?,
                        status = ?,
                        posted_by_user_id = ?,
                        posted_at = ?,
                        approved_by_user_id = ?,
                        approved_at = ?,
                        updated_at = SYSUTCDATETIME()
                    WHERE id = ?
                    """)) {
                upd.setLong(1, snap.schoolYearId());
                upd.setLong(2, snap.schoolId());
                setNullableDecimal(upd, 3, stringToDecimal(snap.percentage()));
                setNullableString(upd, 4, snap.letterGrade());
                setNullableDecimal(upd, 5, stringToDecimal(snap.gpaPoints()));
                upd.setBigDecimal(6, new BigDecimal(snap.creditsAttempted()));
                upd.setBigDecimal(7, new BigDecimal(snap.creditsEarned()));
                setNullableString(upd, 8, snap.comment());
                upd.setString(9, snap.status());
                setNullableLong(upd, 10, snap.postedByUserId());
                setNullableDateTime(upd, 11, snap.postedAt());
                setNullableLong(upd, 12, snap.approvedByUserId());
                setNullableDateTime(upd, 13, snap.approvedAt());
                upd.setLong(14, key.targetRecordId());
                upd.executeUpdate();
            }
        }
    }

    // ---- Shared JDBC Lookup & Binding Helpers ----------------------------------------------------------

    private static StudentRef resolveStudent(Connection conn, String sisId, int sourceLine) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT id, school_id
                FROM dbo.students
                WHERE sis_id COLLATE DATABASE_DEFAULT = ? COLLATE DATABASE_DEFAULT
                """)) {
            ps.setString(1, sisId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    throw new IllegalStateException(
                            "Line " + sourceLine + ": student could not be resolved in dbo.students");
                }
                return new StudentRef(rs.getLong("id"), rs.getLong("school_id"));
            }
        }
    }

    private static long resolveSchoolYearId(Connection conn, String schoolYear, int sourceLine) throws SQLException {
        String full = AttendanceTranscriptSpecs.canonicalSchoolYear(schoolYear);
        String shortForm = AttendanceTranscriptSpecs.shortSchoolYear(schoolYear);
        if (full.isEmpty()) {
            throw new IllegalStateException("Line " + sourceLine + ": invalid school_year");
        }
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT TOP (1) id
                FROM dbo.school_years
                WHERE name COLLATE DATABASE_DEFAULT = ? COLLATE DATABASE_DEFAULT
                   OR name COLLATE DATABASE_DEFAULT = ? COLLATE DATABASE_DEFAULT
                ORDER BY id ASC
                """)) {
            ps.setString(1, full);
            ps.setString(2, shortForm);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    throw new IllegalStateException(
                            "Line " + sourceLine + ": school_year could not be resolved in dbo.school_years");
                }
                return rs.getLong("id");
            }
        }
    }

    private static long resolveSchoolId(Connection conn, String schoolCode, int sourceLine) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT TOP (1) id
                FROM dbo.schools
                WHERE state_school_code COLLATE DATABASE_DEFAULT = ? COLLATE DATABASE_DEFAULT
                   OR name COLLATE DATABASE_DEFAULT = ? COLLATE DATABASE_DEFAULT
                ORDER BY CASE WHEN state_school_code COLLATE DATABASE_DEFAULT = ? COLLATE DATABASE_DEFAULT THEN 0 ELSE 1 END,
                         id ASC
                """)) {
            ps.setString(1, schoolCode);
            ps.setString(2, schoolCode);
            ps.setString(3, schoolCode);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    throw new IllegalStateException(
                            "Line " + sourceLine + ": school_code could not be resolved in dbo.schools");
                }
                return rs.getLong("id");
            }
        }
    }

    private static long resolveTranscriptSchoolId(
            Connection conn,
            StudentRef student,
            long schoolYearId,
            String schoolCode,
            int sourceLine) throws SQLException {
        if (!schoolCode.isEmpty()) {
            return resolveSchoolId(conn, schoolCode, sourceLine);
        }
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT TOP (1) school_id
                FROM dbo.enrollments
                WHERE student_id = ?
                  AND school_year_id = ?
                  AND is_primary = 1
                ORDER BY start_date DESC, id DESC
                """)) {
            ps.setLong(1, student.id());
            ps.setLong(2, schoolYearId);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    return rs.getLong("school_id");
                }
            }
        }
        return student.defaultSchoolId();
    }

    private static SectionInfo resolveSection(
            Connection conn,
            String rawSectionId,
            String schoolYear,
            String courseCode,
            String sectionNumber,
            String schoolCode,
            long preferredSchoolId,
            int sourceLine) throws SQLException {
        if (!rawSectionId.isEmpty()) {
            long sectionId = Long.parseLong(rawSectionId);
            try (PreparedStatement ps = conn.prepareStatement("""
                    SELECT id, school_year_id, school_id
                    FROM dbo.sections
                    WHERE id = ?
                    """)) {
                ps.setLong(1, sectionId);
                try (ResultSet rs = ps.executeQuery()) {
                    if (!rs.next()) {
                        throw new IllegalStateException(
                                "Line " + sourceLine + ": section_id could not be resolved in dbo.sections");
                    }
                    return new SectionInfo(
                            rs.getLong("id"),
                            rs.getLong("school_year_id"),
                            rs.getLong("school_id"));
                }
            }
        }

        long schoolYearId = resolveSchoolYearId(conn, schoolYear, sourceLine);
        if (!schoolCode.isEmpty()) {
            long schoolId = resolveSchoolId(conn, schoolCode, sourceLine);
            try (PreparedStatement ps = conn.prepareStatement("""
                    SELECT TOP (1) s.id, s.school_year_id, s.school_id
                    FROM dbo.sections AS s
                    JOIN dbo.courses AS c ON c.id = s.course_id
                    WHERE s.school_year_id = ?
                      AND s.school_id = ?
                      AND c.course_code COLLATE DATABASE_DEFAULT = ? COLLATE DATABASE_DEFAULT
                      AND s.section_number COLLATE DATABASE_DEFAULT = ? COLLATE DATABASE_DEFAULT
                    ORDER BY s.active DESC, s.id ASC
                    """)) {
                ps.setLong(1, schoolYearId);
                ps.setLong(2, schoolId);
                ps.setString(3, courseCode);
                ps.setString(4, sectionNumber);
                try (ResultSet rs = ps.executeQuery()) {
                    if (!rs.next()) {
                        throw new IllegalStateException(
                                "Line " + sourceLine + ": section could not be resolved in dbo.sections");
                    }
                    return new SectionInfo(
                            rs.getLong("id"),
                            rs.getLong("school_year_id"),
                            rs.getLong("school_id"));
                }
            }
        }

        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT TOP (1) s.id, s.school_year_id, s.school_id
                FROM dbo.sections AS s
                JOIN dbo.courses AS c ON c.id = s.course_id
                WHERE s.school_year_id = ?
                  AND c.course_code COLLATE DATABASE_DEFAULT = ? COLLATE DATABASE_DEFAULT
                  AND s.section_number COLLATE DATABASE_DEFAULT = ? COLLATE DATABASE_DEFAULT
                ORDER BY CASE WHEN s.school_id = ? THEN 0 ELSE 1 END, s.active DESC, s.id ASC
                """)) {
            ps.setLong(1, schoolYearId);
            ps.setString(2, courseCode);
            ps.setString(3, sectionNumber);
            ps.setLong(4, preferredSchoolId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    throw new IllegalStateException(
                            "Line " + sourceLine + ": section could not be resolved in dbo.sections");
                }
                return new SectionInfo(
                        rs.getLong("id"),
                        rs.getLong("school_year_id"),
                        rs.getLong("school_id"));
            }
        }
    }

    private static long resolveGradingPeriodId(
            Connection conn,
            long schoolYearId,
            long schoolId,
            String gradingPeriodCode,
            int sourceLine) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT TOP (1) id
                FROM dbo.grading_periods
                WHERE school_year_id = ?
                  AND code COLLATE DATABASE_DEFAULT = ? COLLATE DATABASE_DEFAULT
                  AND (school_id = ? OR school_id IS NULL)
                ORDER BY CASE WHEN school_id = ? THEN 0 ELSE 1 END, id ASC
                """)) {
            ps.setLong(1, schoolYearId);
            ps.setString(2, gradingPeriodCode);
            ps.setLong(3, schoolId);
            ps.setLong(4, schoolId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    throw new IllegalStateException(
                            "Line " + sourceLine + ": grading_period_code could not be resolved in dbo.grading_periods");
                }
                return rs.getLong("id");
            }
        }
    }

    private static ExistingTranscriptRow findExistingTranscript(
            Connection conn,
            long studentId,
            long schoolYearId,
            String courseCode,
            String termLabel) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT TOP (1)
                       id, school_id, course_title, sced_code, subject_area, grade_level,
                       letter_grade, percentage, gpa_points, weighted_gpa_points,
                       credits_attempted, credits_earned, course_level,
                       is_transfer, transfer_school_name, retake_excluded,
                       status, posted_by_user_id, posted_at, amended_at, mmc_sub_requirement
                FROM dbo.transcript_entries
                WHERE student_id = ?
                  AND school_year_id = ?
                  AND course_code COLLATE DATABASE_DEFAULT = ? COLLATE DATABASE_DEFAULT
                  AND term_label COLLATE DATABASE_DEFAULT = ? COLLATE DATABASE_DEFAULT
                ORDER BY id ASC
                """)) {
            ps.setLong(1, studentId);
            ps.setLong(2, schoolYearId);
            ps.setString(3, courseCode);
            ps.setString(4, termLabel);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return null;
                }
                return new ExistingTranscriptRow(
                        rs.getLong("id"),
                        rs.getLong("school_id"),
                        rs.getString("course_title"),
                        rs.getString("sced_code"),
                        rs.getString("subject_area"),
                        rs.getString("grade_level"),
                        rs.getString("letter_grade"),
                        rs.getBigDecimal("percentage"),
                        rs.getBigDecimal("gpa_points"),
                        rs.getBigDecimal("weighted_gpa_points"),
                        rs.getBigDecimal("credits_attempted"),
                        rs.getBigDecimal("credits_earned"),
                        rs.getString("course_level"),
                        rs.getBoolean("is_transfer"),
                        rs.getString("transfer_school_name"),
                        rs.getBoolean("retake_excluded"),
                        rs.getString("status"),
                        nullableLong(rs, "posted_by_user_id"),
                        rs.getObject("posted_at", LocalDateTime.class),
                        rs.getObject("amended_at", LocalDateTime.class),
                        rs.getString("mmc_sub_requirement"));
            }
        }
    }

    private static ExistingTermMarkRow findExistingTermMark(
            Connection conn,
            long studentId,
            long sectionId,
            long gradingPeriodId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT id, school_year_id, school_id, percentage, letter_grade, gpa_points,
                       credits_attempted, credits_earned, comment, status,
                       posted_by_user_id, posted_at, approved_by_user_id, approved_at
                FROM dbo.term_marks
                WHERE student_id = ? AND section_id = ? AND grading_period_id = ?
                """)) {
            ps.setLong(1, studentId);
            ps.setLong(2, sectionId);
            ps.setLong(3, gradingPeriodId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return null;
                }
                return new ExistingTermMarkRow(
                        rs.getLong("id"),
                        rs.getLong("school_year_id"),
                        rs.getLong("school_id"),
                        rs.getBigDecimal("percentage"),
                        rs.getString("letter_grade"),
                        rs.getBigDecimal("gpa_points"),
                        rs.getBigDecimal("credits_attempted"),
                        rs.getBigDecimal("credits_earned"),
                        rs.getString("comment"),
                        rs.getString("status"),
                        nullableLong(rs, "posted_by_user_id"),
                        rs.getObject("posted_at", LocalDateTime.class),
                        nullableLong(rs, "approved_by_user_id"),
                        rs.getObject("approved_at", LocalDateTime.class));
            }
        }
    }

    @FunctionalInterface
    private interface SqlBinder {
        void bind(PreparedStatement ps) throws SQLException;
    }

    private static long insertReturningId(Connection conn, String sql, SqlBinder binder) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            binder.bind(ps);
            boolean hasResult = ps.execute();
            while (!hasResult && ps.getUpdateCount() != -1) {
                hasResult = ps.getMoreResults();
            }
            if (!hasResult) {
                throw new SQLException("Expected generated SCOPE_IDENTITY() result set");
            }
            try (ResultSet rs = ps.getResultSet()) {
                if (!rs.next()) {
                    throw new SQLException("Empty generated SCOPE_IDENTITY() result set");
                }
                return rs.getLong(1);
            }
        }
    }

    private static String requireField(StagedRowRecord row, String name) {
        String val = row.field(name);
        if (val.isEmpty()) {
            throw new IllegalStateException("Line " + row.sourceLine() + ": missing required field " + name);
        }
        return val;
    }

    private static BigDecimal parseExactDecimal(String raw, int scale) {
        return new BigDecimal(raw).stripTrailingZeros().setScale(scale, RoundingMode.UNNECESSARY);
    }

    private static BigDecimal parseOptionalDecimal(String raw, int scale) {
        if (raw == null || raw.isEmpty()) {
            return null;
        }
        return parseExactDecimal(raw, scale);
    }

    private static boolean parseOptionalBoolean(String raw, boolean defaultValue) {
        if (raw == null || raw.isEmpty()) {
            return defaultValue;
        }
        return HistoricalRowSpec.parseBoolean(raw).orElse(defaultValue);
    }

    private static String blankToNull(String raw) {
        return raw == null || raw.isEmpty() ? null : raw;
    }

    private static String decimalToString(BigDecimal value) {
        return value == null ? null : value.toPlainString();
    }

    private static BigDecimal stringToDecimal(String value) {
        return value == null || value.isBlank() ? null : new BigDecimal(value);
    }

    private static boolean decimalsEqual(BigDecimal a, BigDecimal b) {
        if (a == null && b == null) {
            return true;
        }
        if (a == null || b == null) {
            return false;
        }
        return a.compareTo(b) == 0;
    }

    private static Long nullableLong(ResultSet rs, String col) throws SQLException {
        long v = rs.getLong(col);
        return rs.wasNull() ? null : v;
    }

    private static void setNullableLong(PreparedStatement ps, int idx, Long val) throws SQLException {
        if (val == null) {
            ps.setNull(idx, Types.BIGINT);
        } else {
            ps.setLong(idx, val);
        }
    }

    private static void setNullableString(PreparedStatement ps, int idx, String val) throws SQLException {
        if (val == null) {
            ps.setNull(idx, Types.NVARCHAR);
        } else {
            ps.setString(idx, val);
        }
    }

    private static void setNullableDecimal(PreparedStatement ps, int idx, BigDecimal val) throws SQLException {
        if (val == null) {
            ps.setNull(idx, Types.DECIMAL);
        } else {
            ps.setBigDecimal(idx, val);
        }
    }

    private static void setNullableDateTime(PreparedStatement ps, int idx, String isoDateTime) throws SQLException {
        if (isoDateTime == null || isoDateTime.isBlank()) {
            ps.setNull(idx, Types.TIMESTAMP);
        } else {
            ps.setObject(idx, LocalDateTime.parse(isoDateTime));
        }
    }
}
