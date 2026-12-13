package org.hydrogen.spi.grading;

import java.math.BigDecimal;
import java.util.List;

/**
 * @param requirements per-area required credits (ordered)
 * @param entries      the student's transcript rows
 * @param overrides    Personal Curriculum overrides of required credits, at most one per area
 * @param gradeLevel   current grade (single digits are zero-padded), or {@code null} when unknown
 */
public record GraduationAuditInput(List<Requirement> requirements, List<TranscriptEntry> entries,
                                   List<CurriculumOverride> overrides, String gradeLevel) {

    public GraduationAuditInput {
        requirements = List.copyOf(requirements);
        entries = entries == null ? List.of() : List.copyOf(entries);
        overrides = overrides == null ? List.of() : List.copyOf(overrides);
    }

    public record Requirement(String area, String label, BigDecimal requiredCredits) {}

    public record CurriculumOverride(String area, BigDecimal requiredCredits) {}
}
