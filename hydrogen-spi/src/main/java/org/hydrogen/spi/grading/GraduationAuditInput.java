package org.hydrogen.spi.grading;

import java.math.BigDecimal;
import java.util.List;

/**
 * @param requirements              per-area required credits (ordered)
 * @param entries                   the student's transcript rows
 * @param overrides                 Personal Curriculum / district overrides of required credits, at most one per area
 * @param gradeLevel                current grade (single digits are zero-padded), or {@code null} when unknown
 * @param ninthGradeEntryYear       calendar year the student first entered 9th grade (e.g. {@code 2022}), or
 *                                  {@code null} when unknown
 * @param financialLiteracyExcused  true when a district board explicitly excused the student from Financial Literacy
 *                                  under statutory equivalency (e.g. Ohio ORC 3313.603(O) bank/credit-union program)
 */
public record GraduationAuditInput(
        List<Requirement> requirements,
        List<TranscriptEntry> entries,
        List<CurriculumOverride> overrides,
        String gradeLevel,
        Integer ninthGradeEntryYear,
        boolean financialLiteracyExcused) {

    public GraduationAuditInput(List<Requirement> requirements, List<TranscriptEntry> entries,
                                List<CurriculumOverride> overrides, String gradeLevel) {
        this(requirements, entries, overrides, gradeLevel, null, false);
    }

    public GraduationAuditInput(List<Requirement> requirements, List<TranscriptEntry> entries,
                                List<CurriculumOverride> overrides, String gradeLevel,
                                Integer ninthGradeEntryYear) {
        this(requirements, entries, overrides, gradeLevel, ninthGradeEntryYear, false);
    }

    public GraduationAuditInput {
        requirements = List.copyOf(requirements);
        entries = entries == null ? List.of() : List.copyOf(entries);
        overrides = overrides == null ? List.of() : List.copyOf(overrides);
    }

    public record Requirement(String area, String label, BigDecimal requiredCredits) {}

    public record CurriculumOverride(String area, BigDecimal requiredCredits) {}
}
