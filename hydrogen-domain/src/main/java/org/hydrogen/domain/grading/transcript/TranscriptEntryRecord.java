package org.hydrogen.domain.grading.transcript;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.Objects;

/**
 * One persisted {@code dbo.transcript_entries} row enriched with school/year labels and the
 * retake-policy outcomes computed by {@link org.hydrogen.state.mi.grading.RetakePolicy}.
 */
public record TranscriptEntryRecord(
        long id,
        long studentId,
        long schoolYearId,
        String schoolYearName,
        long schoolId,
        String schoolName,
        Long termMarkId,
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
        boolean transfer,
        String transferSchoolName,
        boolean retakeExcluded,
        boolean retakeExcludedFromCredit,
        boolean retakeExcludedFromGpa,
        boolean countsInGpa,
        BigDecimal gpaCredits,
        String status,
        Long postedByUserId,
        Instant postedAt,
        Instant amendedAt) {

    public TranscriptEntryRecord {
        Objects.requireNonNull(schoolYearName, "schoolYearName");
        Objects.requireNonNull(schoolName, "schoolName");
        Objects.requireNonNull(courseCode, "courseCode");
        Objects.requireNonNull(courseTitle, "courseTitle");
        Objects.requireNonNull(termLabel, "termLabel");
        Objects.requireNonNull(letterGrade, "letterGrade");
        Objects.requireNonNull(gpaPoints, "gpaPoints");
        Objects.requireNonNull(weightedGpaPoints, "weightedGpaPoints");
        Objects.requireNonNull(creditsAttempted, "creditsAttempted");
        Objects.requireNonNull(creditsEarned, "creditsEarned");
        Objects.requireNonNull(courseLevel, "courseLevel");
        Objects.requireNonNull(gpaCredits, "gpaCredits");
        Objects.requireNonNull(status, "status");
    }

    public boolean amended() {
        return "amended".equalsIgnoreCase(status) || amendedAt != null;
    }

    public String courseLevelLabel() {
        return GradingScaleLoader.courseLevelDisplayLabel(courseLevel);
    }
}
