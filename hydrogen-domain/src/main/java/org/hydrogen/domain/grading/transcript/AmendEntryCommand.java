package org.hydrogen.domain.grading.transcript;

import java.math.BigDecimal;

/**
 * Requested post-hoc amendment to an existing {@code dbo.transcript_entries} row.
 * Null optional fields preserve the existing stored value; {@code reason} is always mandatory.
 */
public record AmendEntryCommand(
        String letterGrade,
        BigDecimal percentage,
        BigDecimal creditsAttempted,
        BigDecimal creditsEarned,
        String courseLevel,
        String subjectArea,
        String courseCode,
        String courseTitle,
        String scedCode,
        String gradeLevel,
        String termLabel,
        String reason) {

    public static AmendEntryCommand ofGradeChange(String letterGrade, BigDecimal percentage, String reason) {
        return new AmendEntryCommand(
                letterGrade, percentage, null, null, null, null, null, null, null, null, null, reason);
    }
}
