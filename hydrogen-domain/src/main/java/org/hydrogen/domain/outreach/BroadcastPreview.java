package org.hydrogen.domain.outreach;

import java.util.Map;
import java.util.Objects;

/**
 * Audience &amp; compliance preview counts before launching a broadcast.
 */
public record BroadcastPreview(
        Long schoolId,
        String gradeLevel,
        Long sectionId,
        OutreachPriority priority,
        int matchedStudents,
        int reachableGuardians,
        int excludedRestrictedGuardians,
        int totalQueued,
        int totalSuppressedOptOut,
        int totalSuppressedCarrierStop,
        int totalSuppressedQuietHours,
        Map<OutreachChannel, Integer> queuedByChannel,
        Map<OutreachChannel, Integer> suppressedByChannel) {

    public BroadcastPreview {
        queuedByChannel = Map.copyOf(Objects.requireNonNull(queuedByChannel, "queuedByChannel"));
        suppressedByChannel = Map.copyOf(Objects.requireNonNull(suppressedByChannel, "suppressedByChannel"));
    }
}
