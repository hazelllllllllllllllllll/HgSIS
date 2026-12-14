package org.hydrogen.domain.reports;

import java.time.Instant;
import java.util.List;
import java.util.Objects;

/**
 * Unified block report stored in {@code dbo.custom_reports}.
 */
public record BlockReport(
        long id,
        String title,
        String description,
        List<ReportBlock> blocks,
        String blocksJson,
        long ownerUserId,
        boolean sharedWithDistrict,
        boolean active,
        Instant createdAt,
        Instant updatedAt) {

    public BlockReport {
        Objects.requireNonNull(title, "title");
        blocks = List.copyOf(Objects.requireNonNull(blocks, "blocks"));
        Objects.requireNonNull(blocksJson, "blocksJson");
    }
}
