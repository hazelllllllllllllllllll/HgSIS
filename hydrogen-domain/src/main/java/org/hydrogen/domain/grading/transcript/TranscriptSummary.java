package org.hydrogen.domain.grading.transcript;

import java.math.BigDecimal;
import java.util.List;
import java.util.Objects;
import org.hydrogen.spi.grading.GraduationAudit;

/**
 * Aggregated transcript summary for a student: exact {@link BigDecimal} GPA metrics,
 * 8-area Michigan Merit Curriculum graduation progress, chronological transcript entries, and
 * append-only amendment history.
 */
public record TranscriptSummary(
        long studentId,
        GpaMetrics gpa,
        GraduationAudit mmcAudit,
        List<TranscriptEntryRecord> entries,
        List<TranscriptAmendmentRecord> amendments,
        String retakePolicy) {

    /** Domain-owned view of exact 3-decimal GPA and 2-decimal credit totals produced by {@code GpaCalculator}. */
    public record GpaMetrics(
            BigDecimal unweightedGpa,
            BigDecimal weightedGpa,
            BigDecimal creditsAttempted,
            BigDecimal creditsEarned,
            int entryCount) {

        public GpaMetrics {
            Objects.requireNonNull(creditsAttempted, "creditsAttempted");
            Objects.requireNonNull(creditsEarned, "creditsEarned");
        }
    }

    public TranscriptSummary {
        Objects.requireNonNull(gpa, "gpa");
        Objects.requireNonNull(mmcAudit, "mmcAudit");
        entries = entries == null ? List.of() : List.copyOf(entries);
        amendments = amendments == null ? List.of() : List.copyOf(amendments);
        retakePolicy = retakePolicy == null || retakePolicy.isBlank() ? "keep_both_single_credit" : retakePolicy;
    }

    public String mmcStatusLabel() {
        return switch (mmcAudit.status()) {
            case GraduationAudit.Status.MET -> "Met";
            case GraduationAudit.Status.ON_TRACK -> "On track";
            case GraduationAudit.Status.BEHIND -> "Behind";
            case GraduationAudit.Status.ACTION_NEEDED -> "Action needed";
            default -> mmcAudit.status();
        };
    }
}
