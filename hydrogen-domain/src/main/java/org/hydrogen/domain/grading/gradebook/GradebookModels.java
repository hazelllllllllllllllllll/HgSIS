package org.hydrogen.domain.grading.gradebook;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.hydrogen.spi.grading.GradeBand;

/**
 * Immutable data models for section gradebooks, categories, assignments, scores, and staged term marks.
 */
public final class GradebookModels {

    private GradebookModels() {}

    public record SectionSummary(
            long sectionId,
            long schoolYearId,
            String schoolYearName,
            Long termId,
            String termName,
            long schoolId,
            String schoolName,
            Long hostSchoolId,
            String hostSchoolName,
            long courseId,
            String courseCode,
            String courseTitle,
            BigDecimal courseCredits,
            String gpaWeightTier,
            String sectionNumber,
            String room,
            String periodCode) {

        public String teachingBuildingName() {
            return hostSchoolName != null && !hostSchoolName.isBlank() ? hostSchoolName : schoolName;
        }
    }

    public record GradingPeriodSummary(
            long id,
            long schoolYearId,
            Long schoolId,
            Long termId,
            String code,
            String name,
            LocalDate startsOn,
            LocalDate endsOn,
            String status,
            Instant postedAt,
            Instant unlockedAt,
            String unlockReason) {

        public boolean isUnlocked() {
            return unlockedAt != null;
        }

        public boolean isLocked() {
            if (unlockedAt != null) {
                return false;
            }
            return "locked".equalsIgnoreCase(status);
        }

        public boolean isPosted() {
            return "posted".equalsIgnoreCase(status);
        }
    }

    public record CategoryRecord(
            long id,
            long sectionId,
            String name,
            BigDecimal weightPercent,
            int dropLowest,
            int sortOrder,
            boolean active) {

        public GradebookCalculator.CategorySpec toSpec() {
            return new GradebookCalculator.CategorySpec(id, name, weightPercent, dropLowest, sortOrder, active);
        }
    }

    public record AssignmentRecord(
            long id,
            long sectionId,
            long gradingPeriodId,
            Long categoryId,
            String title,
            String description,
            BigDecimal pointsPossible,
            LocalDate dueDate,
            boolean publishedToPortal,
            Instant publishedAt,
            boolean countsInGrade,
            boolean extraCredit,
            int sortOrder,
            boolean active) {

        public GradebookCalculator.AssignmentSpec toSpec() {
            return new GradebookCalculator.AssignmentSpec(
                    id, categoryId, title, pointsPossible, countsInGrade, extraCredit, active);
        }
    }

    public record ScoreRecord(
            long id,
            long assignmentId,
            long studentId,
            BigDecimal rawScore,
            ScoreStatus status,
            String comment,
            Long recordedByUserId,
            Instant recordedAt,
            Instant updatedAt) {

        public GradebookCalculator.ScoreSpec toSpec() {
            return new GradebookCalculator.ScoreSpec(assignmentId, studentId, rawScore, status);
        }

        public String displayValue() {
            return GradebookCalculator.formatCellDisplay(rawScore, status);
        }
    }

    public record TermMarkRecord(
            long id,
            long studentId,
            long sectionId,
            long gradingPeriodId,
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
            Instant postedAt,
            Long approvedByUserId,
            Instant approvedAt) {

        public boolean isPostedOrApproved() {
            return "posted".equalsIgnoreCase(status) || "approved".equalsIgnoreCase(status);
        }
    }

    public record RosterStudent(
            long studentId,
            String sisId,
            String firstName,
            String lastName,
            String preferredFirstName,
            String gradeLevel,
            String seatNumber,
            boolean canViewProfile) {

        public String displayName() {
            String given = (preferredFirstName != null && !preferredFirstName.isBlank())
                    ? preferredFirstName
                    : firstName;
            return lastName + ", " + given;
        }
    }

    public record ScoreKey(long studentId, long assignmentId) {}

    public record SectionGradebookView(
            SectionSummary section,
            List<GradingPeriodSummary> gradingPeriods,
            GradingPeriodSummary selectedPeriod,
            List<CategoryRecord> categories,
            List<AssignmentRecord> assignments,
            List<RosterStudent> roster,
            Map<ScoreKey, ScoreRecord> scoresByKey,
            Map<Long, GradebookCalculator.StudentGradeResult> gradeResults,
            Map<Long, TermMarkRecord> termMarksByStudent,
            String scaleName,
            List<GradeBand> scaleBands,
            boolean weightedMode,
            BigDecimal totalWeight,
            boolean editable) {

        public SectionGradebookView {
            Objects.requireNonNull(section, "section");
            gradingPeriods = List.copyOf(Objects.requireNonNull(gradingPeriods, "gradingPeriods"));
            categories = List.copyOf(Objects.requireNonNull(categories, "categories"));
            assignments = List.copyOf(Objects.requireNonNull(assignments, "assignments"));
            roster = List.copyOf(Objects.requireNonNull(roster, "roster"));
            scoresByKey = Map.copyOf(Objects.requireNonNull(scoresByKey, "scoresByKey"));
            gradeResults = Map.copyOf(Objects.requireNonNull(gradeResults, "gradeResults"));
            termMarksByStudent = Map.copyOf(Objects.requireNonNull(termMarksByStudent, "termMarksByStudent"));
            scaleBands = List.copyOf(Objects.requireNonNull(scaleBands, "scaleBands"));
        }

        public ScoreRecord scoreFor(long studentId, long assignmentId) {
            return scoresByKey.get(new ScoreKey(studentId, assignmentId));
        }

        public GradebookCalculator.StudentGradeResult gradeFor(long studentId) {
            return gradeResults.get(studentId);
        }

        public TermMarkRecord termMarkFor(long studentId) {
            return termMarksByStudent.get(studentId);
        }

        public CategoryRecord categoryFor(Long categoryId) {
            if (categoryId == null) {
                return null;
            }
            for (CategoryRecord c : categories) {
                if (c.id() == categoryId) {
                    return c;
                }
            }
            return null;
        }

        public boolean hasPostedMarks() {
            return termMarksByStudent.values().stream().anyMatch(TermMarkRecord::isPostedOrApproved);
        }
    }

    public record CategoryInput(
            String name,
            BigDecimal weightPercent,
            int dropLowest,
            Integer sortOrder) {}

    public record AssignmentInput(
            long gradingPeriodId,
            Long categoryId,
            String title,
            String description,
            BigDecimal pointsPossible,
            LocalDate dueDate,
            boolean publishedToPortal,
            boolean countsInGrade,
            boolean extraCredit,
            Integer sortOrder) {}

    public record ScoreCellInput(
            long studentId,
            long assignmentId,
            String rawInput,
            BigDecimal rawScore,
            ScoreStatus explicitStatus,
            String comment,
            boolean hasComment,
            Instant expectedUpdatedAt) {

        public static ScoreCellInput fromShorthand(long studentId, long assignmentId, String rawInput) {
            return new ScoreCellInput(studentId, assignmentId, rawInput, null, null, null, false, null);
        }

        public static ScoreCellInput fromShorthand(
                long studentId, long assignmentId, String rawInput, String comment, boolean hasComment, Instant expectedUpdatedAt) {
            return new ScoreCellInput(studentId, assignmentId, rawInput, null, null, comment, hasComment, expectedUpdatedAt);
        }

        public static ScoreCellInput fromExplicit(
                long studentId, long assignmentId, BigDecimal rawScore, ScoreStatus status, String comment, boolean hasComment,
                Instant expectedUpdatedAt) {
            return new ScoreCellInput(studentId, assignmentId, null, rawScore, status, comment, hasComment, expectedUpdatedAt);
        }
    }

    public record MutationResult<T>(boolean ok, T value, String error, boolean conflict) {
        public static <T> MutationResult<T> success(T value) {
            return new MutationResult<>(true, value, null, false);
        }

        public static <T> MutationResult<T> failure(String error) {
            return new MutationResult<>(false, null, error, false);
        }

        public static <T> MutationResult<T> conflict(String error) {
            return new MutationResult<>(false, null, error, true);
        }
    }

    public record BatchSaveResult(
            boolean ok,
            int savedCount,
            int deletedCount,
            int unchangedCount,
            boolean conflict,
            String error,
            Map<Long, GradebookCalculator.StudentGradeResult> updatedGrades,
            List<ScoreRecord> savedScores) {

        public static BatchSaveResult success(
                int saved, int deleted, int unchanged,
                Map<Long, GradebookCalculator.StudentGradeResult> updatedGrades,
                List<ScoreRecord> savedScores) {
            return new BatchSaveResult(true, saved, deleted, unchanged, false, null,
                    Map.copyOf(updatedGrades), List.copyOf(savedScores));
        }

        public static BatchSaveResult failure(String error) {
            return new BatchSaveResult(false, 0, 0, 0, false, error, Map.of(), List.of());
        }

        public static BatchSaveResult conflict(String error) {
            return new BatchSaveResult(false, 0, 0, 0, true, error, Map.of(), List.of());
        }
    }

    public enum SyncMode {
        DRAFT,
        SUBMIT
    }

    public record TermMarkSyncResult(
            boolean ok,
            int syncedCount,
            int skippedEmptyCount,
            int refusedPostedCount,
            boolean refusedLocked,
            String error,
            List<TermMarkRecord> syncedMarks) {

        public static TermMarkSyncResult success(int synced, int skippedEmpty, List<TermMarkRecord> marks) {
            return new TermMarkSyncResult(true, synced, skippedEmpty, 0, false, null, List.copyOf(marks));
        }

        public static TermMarkSyncResult refused(int refusedPosted, boolean locked, String error) {
            return new TermMarkSyncResult(false, 0, 0, refusedPosted, locked, error, List.of());
        }

        public static TermMarkSyncResult failure(String error) {
            return new TermMarkSyncResult(false, 0, 0, 0, false, error, List.of());
        }
    }
}
