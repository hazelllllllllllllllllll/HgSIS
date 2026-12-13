package org.hydrogen.domain.reports;

import java.util.List;
import java.util.Objects;

/**
 * Full execution outcome for a {@link BlockReport} and all of its blocks.
 */
public record ExecutedBlockReport(BlockReport report, List<ExecutedReportBlock> executedBlocks) {

    public ExecutedBlockReport {
        Objects.requireNonNull(report, "report");
        executedBlocks = List.copyOf(Objects.requireNonNull(executedBlocks, "executedBlocks"));
    }
}
