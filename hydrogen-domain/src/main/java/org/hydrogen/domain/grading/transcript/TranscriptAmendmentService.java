package org.hydrogen.domain.grading.transcript;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import javax.sql.DataSource;
import org.hydrogen.db.lock.AppLockService;
import org.hydrogen.spi.grading.GradeBand;
import org.hydrogen.state.mi.grading.MarkResolver;
import org.springframework.jdbc.core.simple.JdbcClient;
import tools.jackson.databind.json.JsonMapper;

/**
 * Append-only transcript amendment workflow.
 *
 * <p>Every post-hoc correction to a {@code dbo.transcript_entries} row runs inside a single
 * transaction (under {@link AppLockService} per student and {@link org.hydrogen.db.audit.ActorContextConnection}):
 * <ol>
 *   <li>Validates a mandatory non-blank reason and home-school {@code transcripts.edit} permission;</li>
 *   <li>Captures the full prior snapshot JSON and computes new GPA points / credit eligibility via
 *       {@link MarkResolver};</li>
 *   <li>Inserts a new immutable row into {@code dbo.transcript_amendments} (enforced append-only by
 *       {@code dbo.trg_transcript_amendments_append_only});</li>
 *   <li>Updates {@code dbo.transcript_entries} with {@code status = 'amended'} and {@code amended_at};</li>
 *   <li>Re-applies {@link org.hydrogen.state.mi.grading.RetakePolicy} across the student's entries.</li>
 * </ol>
 */
public class TranscriptAmendmentService {

    private static final BigDecimal ZERO_CREDITS = new BigDecimal("0.00");
    private static final BigDecimal MAX_CREDITS = new BigDecimal("99.99");
    private static final BigDecimal MAX_PERCENT = new BigDecimal("999.999");
    private static final JsonMapper JSON = JsonMapper.builder().build();

    /** Result returned when an amendment commits. */
    public record AmendmentOutcome(
            long amendmentId,
            long transcriptEntryId,
            long studentId,
            String courseCode,
            String courseTitle,
            String previousLetterGrade,
            String newLetterGrade,
            String reason) {}

    private record EntrySnapshot(
            long id,
            long studentId,
            long schoolId,
            String courseCode,
            String courseTitle,
            String scedCode,
            String subjectArea,
            String gradeLevel,
            String termLabel,
            String letterGrade,
            BigDecimal percentage,
            BigDecimal gpaPoints,
            BigDecimal weightedGpaPoints,
            BigDecimal creditsAttempted,
            BigDecimal creditsEarned,
            String courseLevel,
            String status) {}

    private final TranscriptAccessService access;
    private final TranscriptSummaryService summaryService;
    private final AppLockService appLock;

    public TranscriptAmendmentService(
            TranscriptAccessService access,
            TranscriptSummaryService summaryService,
            AppLockService appLock) {
        this.access = Objects.requireNonNull(access, "access");
        this.summaryService = Objects.requireNonNull(summaryService, "summaryService");
        this.appLock = Objects.requireNonNull(appLock, "appLock");
    }

    /** Amends an existing transcript entry under the default retake policy. */
    public AmendmentOutcome amendEntry(
            DataSource ds, long actorUserId, long studentId, long entryId, AmendEntryCommand command) {
        return amendEntry(ds, actorUserId, studentId, entryId, command, TranscriptSummaryService.DEFAULT_RETAKE_POLICY);
    }

    /** Amends an existing transcript entry and appends an immutable ledger row in the same transaction. */
    public AmendmentOutcome amendEntry(
            DataSource ds,
            long actorUserId,
            long studentId,
            long entryId,
            AmendEntryCommand command,
            String retakePolicy) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(command, "command");

        String reason = TranscriptDb.clean(command.reason());
        if (reason == null) {
            throw new TranscriptValidationException("An amendment reason is required.");
        }
        if (reason.length() > 1000) {
            throw new TranscriptValidationException("Amendment reason must be 1000 characters or fewer.");
        }

        access.requireCanAmendStudentTranscript(ds, actorUserId, studentId);
        validateCommandValues(command);

        return TranscriptDb.withStudentLockAudited(appLock, ds, studentId, actorUserId, jdbc -> {
            EntrySnapshot prior = loadEntry(jdbc, studentId, entryId);
            if (prior == null) {
                throw new TranscriptNotFoundException("Transcript entry not found: " + entryId);
            }

            String newCourseCode = command.courseCode() != null ? TranscriptDb.clean(command.courseCode()) : prior.courseCode();
            if (newCourseCode == null) {
                throw new TranscriptValidationException("Course code cannot be blank.");
            }
            String newCourseTitle = command.courseTitle() != null ? TranscriptDb.clean(command.courseTitle()) : prior.courseTitle();
            if (newCourseTitle == null) {
                throw new TranscriptValidationException("Course title cannot be blank.");
            }
            String newScedCode = command.scedCode() != null ? TranscriptDb.clean(command.scedCode()) : prior.scedCode();
            // The MMC area keys are lower-case; normalise before persisting so the audit and views agree.
            String newSubjectArea = command.subjectArea() != null
                    ? lowerOrNull(TranscriptDb.clean(command.subjectArea()))
                    : lowerOrNull(prior.subjectArea());
            String newGradeLevel = command.gradeLevel() != null ? TranscriptDb.clean(command.gradeLevel()) : prior.gradeLevel();
            String newTermLabel = command.termLabel() != null ? TranscriptDb.clean(command.termLabel()) : prior.termLabel();
            if (newTermLabel == null) {
                throw new TranscriptValidationException("Term label cannot be blank.");
            }

            String newCourseLevel = command.courseLevel() != null
                    ? command.courseLevel().strip().toLowerCase(Locale.ROOT)
                    : prior.courseLevel();
            String requestedLetter = command.letterGrade() != null
                    ? command.letterGrade().strip().toUpperCase(Locale.ROOT)
                    : prior.letterGrade();
            if (requestedLetter.isEmpty() || requestedLetter.length() > 10) {
                throw new TranscriptValidationException("Letter grade must be between 1 and 10 characters.");
            }
            List<GradeBand> scale = GradingScaleLoader.loadDefaultScale(ds, prior.schoolId());
            // Only a grade the registrar typed is checked; an unrelated amendment must not trip over a
            // legacy mark already on the row.
            if (command.letterGrade() != null && !GradingScaleLoader.isRecognizedMark(requestedLetter, scale)) {
                throw new TranscriptValidationException(
                        "Letter grade " + requestedLetter + " is not on this school's grading scale.");
            }

            BigDecimal newPercentage = command.percentage() != null
                    ? command.percentage().setScale(3, RoundingMode.HALF_UP)
                    : prior.percentage();
            BigDecimal newAttempted = command.creditsAttempted() != null
                    ? command.creditsAttempted().setScale(2, RoundingMode.HALF_UP)
                    : prior.creditsAttempted().setScale(2, RoundingMode.HALF_UP);
            // Compare against the attempted credits that will actually be stored, which may be the prior
            // value when the command only supplies credits earned.
            if (command.creditsEarned() != null && command.creditsEarned().compareTo(newAttempted) > 0) {
                throw new TranscriptValidationException("Credits earned cannot exceed credits attempted.");
            }

            boolean gradeOrCreditChanged = !requestedLetter.equalsIgnoreCase(prior.letterGrade())
                    || !newCourseLevel.equalsIgnoreCase(prior.courseLevel())
                    || newAttempted.compareTo(prior.creditsAttempted()) != 0
                    || command.creditsEarned() != null;

            String finalLetter = requestedLetter;
            BigDecimal newGpaPoints = prior.gpaPoints().setScale(3, RoundingMode.HALF_UP);
            BigDecimal newWeightedGpaPoints = prior.weightedGpaPoints().setScale(3, RoundingMode.HALF_UP);
            BigDecimal newEarned = prior.creditsEarned().setScale(2, RoundingMode.HALF_UP);

            if (gradeOrCreditChanged) {
                String weightTier = GradingScaleLoader.weightTierFromCourseLevel(newCourseLevel);
                MarkResolver.ResolvedMark resolved = MarkResolver.resolve(
                        requestedLetter, weightTier, "completed", scale, GradingScaleLoader.WEIGHTING);
                if (!resolved.mark().isEmpty()) {
                    finalLetter = resolved.mark();
                }
                newGpaPoints = resolved.gpaPoints().setScale(3, RoundingMode.HALF_UP);
                newWeightedGpaPoints = resolved.weightedGpaPoints().setScale(3, RoundingMode.HALF_UP);
                if (!resolved.earnsCredit()) {
                    newEarned = ZERO_CREDITS;
                } else if (command.creditsEarned() != null) {
                    newEarned = command.creditsEarned().setScale(2, RoundingMode.HALF_UP);
                } else {
                    newEarned = newAttempted;
                }
            }

            EntrySnapshot updated = new EntrySnapshot(
                    prior.id(),
                    prior.studentId(),
                    prior.schoolId(),
                    newCourseCode,
                    newCourseTitle,
                    newScedCode,
                    newSubjectArea,
                    newGradeLevel,
                    newTermLabel,
                    finalLetter,
                    newPercentage,
                    newGpaPoints,
                    newWeightedGpaPoints,
                    newAttempted,
                    newEarned,
                    newCourseLevel,
                    "amended");

            String priorJson = toSnapshotJson(prior);
            String newJson = toSnapshotJson(updated);

            long amendmentId = TranscriptDb.insertId(
                    jdbc,
                    """
                    INSERT INTO dbo.transcript_amendments
                        (transcript_entry_id, student_id, amendment_reason,
                         prior_snapshot_json, new_snapshot_json,
                         requested_by_user_id, approved_by_user_id, approved_at)
                    VALUES (?, ?, ?, ?, ?, ?, ?, SYSUTCDATETIME())
                    """,
                    entryId,
                    studentId,
                    reason,
                    priorJson,
                    newJson,
                    actorUserId,
                    actorUserId);

            jdbc.sql("""
                    UPDATE dbo.transcript_entries
                    SET course_code = ?,
                        course_title = ?,
                        sced_code = ?,
                        subject_area = ?,
                        grade_level = ?,
                        term_label = ?,
                        letter_grade = ?,
                        percentage = ?,
                        gpa_points = ?,
                        weighted_gpa_points = ?,
                        credits_attempted = ?,
                        credits_earned = ?,
                        course_level = ?,
                        status = N'amended',
                        amended_at = SYSUTCDATETIME(),
                        updated_at = SYSUTCDATETIME()
                    WHERE id = ? AND student_id = ?
                    """)
                    .params(
                            updated.courseCode(),
                            updated.courseTitle(),
                            TranscriptDb.text(updated.scedCode()),
                            TranscriptDb.text(updated.subjectArea()),
                            TranscriptDb.text(updated.gradeLevel()),
                            updated.termLabel(),
                            updated.letterGrade(),
                            TranscriptDb.decimal(updated.percentage()),
                            updated.gpaPoints(),
                            updated.weightedGpaPoints(),
                            updated.creditsAttempted(),
                            updated.creditsEarned(),
                            updated.courseLevel(),
                            entryId,
                            studentId)
                    .update();

            summaryService.recomputeAndPersistRetakeFlags(jdbc, ds, studentId, retakePolicy);

            return new AmendmentOutcome(
                    amendmentId,
                    entryId,
                    studentId,
                    updated.courseCode(),
                    updated.courseTitle(),
                    prior.letterGrade(),
                    updated.letterGrade(),
                    reason);
        });
    }

    private static String lowerOrNull(String value) {
        return value == null ? null : value.strip().toLowerCase(Locale.ROOT);
    }

    private static void validateCommandValues(AmendEntryCommand cmd) {
        if (cmd.percentage() != null
                && (cmd.percentage().signum() < 0 || cmd.percentage().compareTo(MAX_PERCENT) > 0)) {
            throw new TranscriptValidationException("Percentage must be between 0 and 999.999.");
        }
        if (cmd.creditsAttempted() != null
                && (cmd.creditsAttempted().signum() < 0 || cmd.creditsAttempted().compareTo(MAX_CREDITS) > 0)) {
            throw new TranscriptValidationException("Credits attempted must be between 0 and 99.99.");
        }
        if (cmd.creditsEarned() != null
                && (cmd.creditsEarned().signum() < 0 || cmd.creditsEarned().compareTo(MAX_CREDITS) > 0)) {
            throw new TranscriptValidationException("Credits earned must be between 0 and 99.99.");
        }
        if (cmd.creditsAttempted() != null && cmd.creditsEarned() != null
                && cmd.creditsEarned().compareTo(cmd.creditsAttempted()) > 0) {
            throw new TranscriptValidationException("Credits earned cannot exceed credits attempted.");
        }
        if (cmd.courseLevel() != null) {
            String lvl = cmd.courseLevel().strip().toLowerCase(Locale.ROOT);
            if (!GradingScaleLoader.VALID_COURSE_LEVELS.contains(lvl)) {
                throw new TranscriptValidationException("Course level is not valid: " + cmd.courseLevel());
            }
        }
        if (cmd.subjectArea() != null && !cmd.subjectArea().isBlank()) {
            String area = cmd.subjectArea().strip().toLowerCase(Locale.ROOT);
            if (!GradingScaleLoader.VALID_MMC_AREAS.contains(area)) {
                throw new TranscriptValidationException("Subject area is not a valid MMC area: " + cmd.subjectArea());
            }
        }
    }

    private static EntrySnapshot loadEntry(JdbcClient jdbc, long studentId, long entryId) {
        return jdbc.sql("""
                SELECT id, student_id, school_id, course_code, course_title, sced_code, subject_area,
                       grade_level, term_label, letter_grade, percentage, gpa_points, weighted_gpa_points,
                       credits_attempted, credits_earned, course_level, status
                FROM dbo.transcript_entries
                WHERE id = ? AND student_id = ?
                """)
                .params(entryId, studentId)
                .query((rs, n) -> new EntrySnapshot(
                        rs.getLong("id"),
                        rs.getLong("student_id"),
                        rs.getLong("school_id"),
                        rs.getString("course_code"),
                        rs.getString("course_title"),
                        rs.getString("sced_code"),
                        rs.getString("subject_area"),
                        rs.getString("grade_level"),
                        rs.getString("term_label"),
                        rs.getString("letter_grade"),
                        rs.getBigDecimal("percentage"),
                        rs.getBigDecimal("gpa_points"),
                        rs.getBigDecimal("weighted_gpa_points"),
                        rs.getBigDecimal("credits_attempted"),
                        rs.getBigDecimal("credits_earned"),
                        rs.getString("course_level"),
                        rs.getString("status")))
                .optional()
                .orElse(null);
    }

    private static String toSnapshotJson(EntrySnapshot s) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("course_code", s.courseCode());
        map.put("course_title", s.courseTitle());
        map.put("sced_code", s.scedCode());
        map.put("subject_area", s.subjectArea());
        map.put("grade_level", s.gradeLevel());
        map.put("term_label", s.termLabel());
        map.put("letter_grade", s.letterGrade());
        map.put("percentage", s.percentage() != null ? s.percentage().toPlainString() : null);
        map.put("gpa_points", s.gpaPoints().toPlainString());
        map.put("weighted_gpa_points", s.weightedGpaPoints().toPlainString());
        map.put("credits_attempted", s.creditsAttempted().toPlainString());
        map.put("credits_earned", s.creditsEarned().toPlainString());
        map.put("course_level", s.courseLevel());
        map.put("status", s.status());
        return JSON.writeValueAsString(map);
    }
}
