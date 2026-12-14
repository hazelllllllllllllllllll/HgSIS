package org.hydrogen.domain.outreach;

import java.time.Instant;
import java.util.List;
import java.util.Objects;

/**
 * A persisted {@code dbo.outreach_broadcasts} record with aggregated per-status delivery statistics.
 */
public record OutreachBroadcast(
        long id,
        Long schoolId,
        String schoolName,
        String title,
        String bodyText,
        List<OutreachChannel> channels,
        OutreachPriority priority,
        String audienceSummary,
        String audienceFilterJson,
        String status,
        Instant scheduledFor,
        Instant sentAt,
        Long createdByUserId,
        String createdByName,
        Instant createdAt,
        int totalDeliveries,
        int queuedCount,
        int sentCount,
        int suppressedOptOutCount,
        int suppressedCarrierStopCount,
        int suppressedQuietHoursCount,
        int failedCount) {

    public OutreachBroadcast {
        channels = List.copyOf(Objects.requireNonNull(channels, "channels"));
    }

    public int totalSuppressedCount() {
        return suppressedOptOutCount + suppressedQuietHoursCount;
    }
}
