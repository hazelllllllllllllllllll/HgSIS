package org.hydrogen.domain.grading.gradebook;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import javax.sql.DataSource;
import org.hydrogen.domain.grading.gradebook.GradebookModels.AssignmentRecord;
import org.hydrogen.domain.grading.gradebook.GradebookModels.CategoryRecord;
import org.hydrogen.domain.grading.gradebook.GradebookModels.GradingPeriodSummary;
import org.hydrogen.domain.grading.gradebook.GradebookModels.ScoreRecord;
import org.hydrogen.domain.grading.gradebook.GradebookModels.SectionSummary;
import org.hydrogen.domain.grading.gradebook.GradebookModels.SyncMode;
import org.hydrogen.domain.grading.gradebook.GradebookModels.TermMarkRecord;
import org.hydrogen.domain.grading.gradebook.GradebookModels.TermMarkSyncResult;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Staged synchronization from calculated gradebook scores into {@code dbo.term_marks}.
 *
 * <p>Lifecycle enforced:
 * <ul>
 *   <li>{@link SyncMode#DRAFT}: writes or updates {@code dbo.term_marks} with {@code status = 'draft'}.</li>
 *   <li>{@link SyncMode#SUBMIT}: submits/posts {@code dbo.term_marks} with {@code status = 'posted'}, recording
 *       {@code posted_by_user_id} and {@code posted_at}.</li>
 *   <li>Once a {@code dbo.term_marks} row is {@code posted} (or {@code approved}), subsequent sync/submit attempts
 *       REFUSE to overwrite it unless the grading period has been explicitly unlocked
 *       ({@code dbo.grading_periods.unlocked_at IS NOT NULL}).</li>
 *   <li>All writes execute inside {@link GradebookDb#auditedInTransaction} so {@code dbo.trg_term_marks_record_changes}
 *       attributes every change to {@code actorUserId}.</li>
 * </ul>
 */
public class TermMarkSyncService {

    private static final BigDecimal ZERO_CREDITS = new BigDecimal("0.00");

    /**
     * Syncs calculated grades for all active students in {@code (sectionId, gradingPeriodId)} into
     * {@code dbo.term_marks}.
     */
    public TermMarkSyncResult syncSectionTermMarks(
            DataSource ds,
            long actorUserId,
            long sectionId,
            long gradingPeriodId,
            SyncMode mode) {
        Objects.requireNonNull(ds, "ds");
        SyncMode effectiveMode = mode == null ? SyncMode.DRAFT : mode;

        try {
            return GradebookDb.auditedInTransaction(ds, actorUserId, conn -> {
                JdbcClient jdbc = GradebookService.client(conn);
                Optional<SectionSummary> maybeSection = GradebookService.loadSectionSummary(jdbc, sectionId);
                if (maybeSection.isEmpty()) {
                    throw new RollbackSync(TermMarkSyncResult.failure("Section not found."));
                }
                SectionSummary section = maybeSection.get();
                Optional<GradingPeriodSummary> maybePeriod =
                        GradebookService.loadApplicablePeriodById(jdbc, section, gradingPeriodId);
                if (maybePeriod.isEmpty()) {
                    throw new RollbackSync(TermMarkSyncResult.failure("Select a valid grading period before syncing term marks."));
                }
                GradingPeriodSummary period = maybePeriod.get();
                if (period.isLocked()) {
                    throw new RollbackSync(TermMarkSyncResult.refused(
                            0, true, "Grading period \"" + period.name() + "\" is locked and cannot be updated until unlocked."));
                }

                List<CategoryRecord> categories = GradebookService.loadCategories(jdbc, sectionId);
                List<AssignmentRecord> assignments = GradebookService.loadAssignments(jdbc, sectionId, gradingPeriodId);
                List<Long> studentIds = GradebookService.loadActiveRosterIds(jdbc, sectionId);
                List<Long> assignmentIds = assignments.stream().map(AssignmentRecord::id).toList();
                List<ScoreRecord> scores = GradebookService.loadScores(jdbc, assignmentIds, studentIds);
                GradingScaleRules.ResolvedScale scale = GradingScaleRules.loadForSchool(jdbc, section.schoolId());

                Map<Long, GradebookCalculator.StudentGradeResult> gradeResults = GradebookCalculator.calculateSection(
                        studentIds,
                        categories.stream().map(CategoryRecord::toSpec).toList(),
                        assignments.stream().map(AssignmentRecord::toSpec).toList(),
                        scores.stream().map(ScoreRecord::toSpec).toList(),
                        scale.bands(),
                        section.gpaWeightTier());

                Map<Long, TermMarkRecord> existingMarks = GradebookService.loadTermMarks(jdbc, sectionId, gradingPeriodId);

                // Refuse overwrite if any enrolled student already has a posted/approved term mark and period is not unlocked.
                if (!period.isUnlocked()) {
                    int postedCount = 0;
                    for (Long studentId : studentIds) {
                        TermMarkRecord existing = existingMarks.get(studentId);
                        if (existing != null && existing.isPostedOrApproved()) {
                            postedCount++;
                        }
                    }
                    if (postedCount > 0) {
                        throw new RollbackSync(TermMarkSyncResult.refused(
                                postedCount,
                                false,
                                "Cannot overwrite " + postedCount + " posted term mark(s) unless the grading period is unlocked."));
                    }
                }

                String targetStatus = effectiveMode == SyncMode.SUBMIT ? "posted" : "draft";
                BigDecimal creditsAttempted = section.courseCredits().setScale(2, RoundingMode.HALF_UP);
                int syncedCount = 0;
                int skippedEmpty = 0;

                for (Long studentId : studentIds) {
                    GradebookCalculator.StudentGradeResult calc = gradeResults.get(studentId);
                    if (calc == null || (calc.percent() == null && !calc.incomplete())) {
                        skippedEmpty++;
                        continue;
                    }

                    BigDecimal percentage = calc.percent() != null
                            ? calc.percent().setScale(3, RoundingMode.HALF_UP)
                            : null;
                    String letterGrade = calc.letterGrade();
                    BigDecimal gpaPoints = calc.gpaPoints() != null
                            ? calc.gpaPoints().setScale(3, RoundingMode.HALF_UP)
                            : null;
                    BigDecimal creditsEarned = calc.earnsCredit() ? creditsAttempted : ZERO_CREDITS;

                    TermMarkRecord existing = existingMarks.get(studentId);
                    if (existing != null) {
                        int updated;
                        if (period.isUnlocked()) {
                            updated = jdbc.sql("""
                                            UPDATE dbo.term_marks
                                            SET percentage = ?,
                                                letter_grade = ?,
                                                gpa_points = ?,
                                                credits_attempted = ?,
                                                credits_earned = ?,
                                                status = ?,
                                                posted_by_user_id = CASE WHEN ? = N'posted' THEN ? ELSE posted_by_user_id END,
                                                posted_at = CASE WHEN ? = N'posted' THEN SYSUTCDATETIME() ELSE posted_at END,
                                                updated_at = SYSUTCDATETIME()
                                            WHERE id = ?
                                            """)
                                    .params(
                                            GradebookDb.decimal(percentage),
                                            GradebookDb.text(letterGrade),
                                            GradebookDb.decimal(gpaPoints),
                                            GradebookDb.decimal(creditsAttempted),
                                            GradebookDb.decimal(creditsEarned),
                                            targetStatus,
                                            targetStatus,
                                            actorUserId > 0 ? actorUserId : GradebookDb.bigint(null),
                                            targetStatus,
                                            existing.id())
                                    .update();
                        } else {
                            // Defense-in-depth: never overwrite a posted/approved row when period is not unlocked.
                            updated = jdbc.sql("""
                                            UPDATE dbo.term_marks
                                            SET percentage = ?,
                                                letter_grade = ?,
                                                gpa_points = ?,
                                                credits_attempted = ?,
                                                credits_earned = ?,
                                                status = ?,
                                                posted_by_user_id = CASE WHEN ? = N'posted' THEN ? ELSE posted_by_user_id END,
                                                posted_at = CASE WHEN ? = N'posted' THEN SYSUTCDATETIME() ELSE posted_at END,
                                                updated_at = SYSUTCDATETIME()
                                            WHERE id = ? AND status = N'draft'
                                            """)
                                    .params(
                                            GradebookDb.decimal(percentage),
                                            GradebookDb.text(letterGrade),
                                            GradebookDb.decimal(gpaPoints),
                                            GradebookDb.decimal(creditsAttempted),
                                            GradebookDb.decimal(creditsEarned),
                                            targetStatus,
                                            targetStatus,
                                            actorUserId > 0 ? actorUserId : GradebookDb.bigint(null),
                                            targetStatus,
                                            existing.id())
                                    .update();
                            if (updated == 0) {
                                throw new RollbackSync(TermMarkSyncResult.refused(
                                        1, false, "Term mark was already posted and cannot be overwritten unless unlocked."));
                            }
                        }
                        syncedCount += updated;
                    } else {
                        jdbc.sql("""
                                        INSERT INTO dbo.term_marks
                                            (student_id, section_id, grading_period_id, school_year_id, school_id,
                                             percentage, letter_grade, gpa_points, credits_attempted, credits_earned,
                                             status, posted_by_user_id, posted_at)
                                        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?,
                                                CASE WHEN ? = N'posted' THEN ? ELSE NULL END,
                                                CASE WHEN ? = N'posted' THEN SYSUTCDATETIME() ELSE NULL END)
                                        """)
                                .params(
                                        studentId,
                                        sectionId,
                                        gradingPeriodId,
                                        section.schoolYearId(),
                                        section.schoolId(),
                                        GradebookDb.decimal(percentage),
                                        GradebookDb.text(letterGrade),
                                        GradebookDb.decimal(gpaPoints),
                                        GradebookDb.decimal(creditsAttempted),
                                        GradebookDb.decimal(creditsEarned),
                                        targetStatus,
                                        targetStatus,
                                        actorUserId > 0 ? actorUserId : GradebookDb.bigint(null),
                                        targetStatus)
                                .update();
                        syncedCount++;
                    }
                }

                List<TermMarkRecord> freshMarks =
                        new ArrayList<>(GradebookService.loadTermMarks(jdbc, sectionId, gradingPeriodId).values());
                return TermMarkSyncResult.success(syncedCount, skippedEmpty, freshMarks);
            });
        } catch (RollbackSync rs) {
            return rs.result;
        }
    }

    /**
     * Marks a grading period as unlocked so authorized staff can update posted term marks, recording who unlocked it
     * and why.
     */
    public boolean unlockGradingPeriod(DataSource ds, long actorUserId, long gradingPeriodId, String reason) {
        Objects.requireNonNull(ds, "ds");
        String cleanReason = GradebookDb.clean(reason);
        if (cleanReason == null) {
            throw new IllegalArgumentException("An unlock reason is required.");
        }
        return GradebookDb.auditedInTransaction(ds, actorUserId, conn -> {
            JdbcClient jdbc = GradebookService.client(conn);
            int rows = jdbc.sql("""
                            UPDATE dbo.grading_periods
                            SET unlocked_at = SYSUTCDATETIME(),
                                unlocked_by_user_id = ?,
                                unlock_reason = ?,
                                updated_at = SYSUTCDATETIME()
                            WHERE id = ?
                            """)
                    .params(actorUserId > 0 ? actorUserId : GradebookDb.bigint(null), cleanReason, gradingPeriodId)
                    .update();
            return rows > 0;
        });
    }

    private static final class RollbackSync extends RuntimeException {
        final TermMarkSyncResult result;

        RollbackSync(TermMarkSyncResult result) {
            super(result.error(), null, false, false);
            this.result = result;
        }
    }
}
