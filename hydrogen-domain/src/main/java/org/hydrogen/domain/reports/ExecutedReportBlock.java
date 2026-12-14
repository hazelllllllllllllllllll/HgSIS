package org.hydrogen.domain.reports;

import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Result of executing one {@link ReportBlock} as {@code sis_query} scoped to the requesting user. When
 * {@code truncated}, the block had more than {@link BlockReportService#BLOCK_ROW_CAP} rows and shows the first ones.
 */
public record ExecutedReportBlock(
        ReportBlock block,
        List<String> columns,
        List<Map<String, Object>> rows,
        long elapsedMs,
        boolean truncated) {

    public ExecutedReportBlock {
        Objects.requireNonNull(block, "block");
        columns = List.copyOf(Objects.requireNonNull(columns, "columns"));
        rows = List.copyOf(Objects.requireNonNull(rows, "rows"));
    }
}
