package org.hydrogen.domain.reports;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Verified count-only summary payload dispatched to one recipient by {@link ReportEmailSender}.
 * Guaranteed by {@code ScheduledReportEmailService} to carry only aggregate counts/percentages and
 * safe non-PII grouping labels — never student PII rows.
 */
public record CountOnlyReportEmail(
        String districtSlug,
        long scheduleId,
        long reportId,
        String reportTitle,
        long recipientUserId,
        String recipientEmail,
        List<BlockSummary> blockSummaries,
        Instant generatedAt) {

    /** Counts and measures of a group smaller than {@link #SMALL_CELL_THRESHOLD} are replaced by this text. */
    public static final String SUPPRESSED_CELL = "<10 (suppressed)";

    /** A group with at least one but fewer than this many members is never shown (FERPA small-cell suppression). */
    public static final int SMALL_CELL_THRESHOLD = 10;

    /** @param truncated whether the block had more rows than an email table carries, and only the first are shown */
    public record BlockSummary(
            String blockId,
            String blockTitle,
            List<String> columns,
            List<Map<String, Object>> rows,
            boolean truncated) {

        public BlockSummary(String blockId, String blockTitle, List<String> columns, List<Map<String, Object>> rows) {
            this(blockId, blockTitle, columns, rows, false);
        }

        public BlockSummary {
            Objects.requireNonNull(blockId, "blockId");
            Objects.requireNonNull(blockTitle, "blockTitle");
            columns = List.copyOf(Objects.requireNonNull(columns, "columns"));
            rows = List.copyOf(Objects.requireNonNull(rows, "rows"));
        }
    }

    public CountOnlyReportEmail {
        Objects.requireNonNull(districtSlug, "districtSlug");
        Objects.requireNonNull(reportTitle, "reportTitle");
        Objects.requireNonNull(recipientEmail, "recipientEmail");
        blockSummaries = List.copyOf(Objects.requireNonNull(blockSummaries, "blockSummaries"));
        Objects.requireNonNull(generatedAt, "generatedAt");
    }
}
