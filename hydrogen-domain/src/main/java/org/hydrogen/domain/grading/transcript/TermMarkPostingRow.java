package org.hydrogen.domain.grading.transcript;

import java.math.BigDecimal;
import java.time.Instant;

/** One {@code dbo.term_marks} row rendered on the registrar posting and controlled-unlock screen. */
public record TermMarkPostingRow(
        long id,
        long studentId,
        String sisId,
        String studentName,
        long sectionId,
        String courseCode,
        String courseTitle,
        long gradingPeriodId,
        String gradingPeriodName,
        long schoolId,
        String letterGrade,
        BigDecimal percentage,
        BigDecimal creditsAttempted,
        BigDecimal creditsEarned,
        String status,
        Instant postedAt,
        boolean hasTranscriptEntry,
        boolean transcriptAmended) {}
