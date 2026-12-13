package org.hydrogen.spi.grading;

import java.math.BigDecimal;
import java.time.Instant;

/**
 * One high-school or middle-school transcript row with the facts GPA, retake policy and graduation audits read.
 *
 * @param id                         stable row id (retake ranking tie-break)
 * @param courseCode                 may be {@code null} or blank (never grouped as a retake)
 * @param mmcRequirementArea         graduation area the credit counts toward, or {@code null}
 * @param gpaCredits                 the credit weight this row carries in GPA after retake policy
 * @param recordedAt                 when the row was recorded ({@code null} sorts as the epoch)
 */
public record TranscriptEntry(
        long id,
        String courseCode,
        String courseTitle,
        String mark,
        String gpaWeightTier,
        boolean highSchoolCredit,
        String mmcRequirementArea,
        BigDecimal creditsAttempted,
        BigDecimal creditsEarned,
        boolean countsInGpa,
        BigDecimal gpaCredits,
        BigDecimal gpaPoints,
        BigDecimal weightedGpaPoints,
        boolean retakeExcludedFromCredit,
        boolean retakeExcludedFromGpa,
        Instant recordedAt) {

    /** Copy with the retake-policy outcome applied. */
    public TranscriptEntry withRetake(boolean excludedFromCredit, boolean excludedFromGpa, BigDecimal newGpaCredits) {
        return new TranscriptEntry(id, courseCode, courseTitle, mark, gpaWeightTier, highSchoolCredit,
                mmcRequirementArea, creditsAttempted, creditsEarned, countsInGpa, newGpaCredits, gpaPoints,
                weightedGpaPoints, excludedFromCredit, excludedFromGpa, recordedAt);
    }
}
