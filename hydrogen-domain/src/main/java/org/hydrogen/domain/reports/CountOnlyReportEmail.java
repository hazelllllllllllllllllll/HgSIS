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

    public record BlockSummary(
            String blockId,
            String blockTitle,
            List<String> columns,
            List<Map<String, Object>> rows) {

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
