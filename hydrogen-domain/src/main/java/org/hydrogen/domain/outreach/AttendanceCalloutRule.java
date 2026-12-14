package org.hydrogen.domain.outreach;

import java.time.Instant;
import java.time.LocalTime;
import java.util.List;
import java.util.Objects;

/**
 * Persisted {@code dbo.attendance_callout_rules} configuration for automated school attendance callouts.
 */
public record AttendanceCalloutRule(
        long id,
        Long schoolId,
        String name,
        LocalTime triggerTimeLocal,
        List<String> targetCodes,
        List<OutreachChannel> channels,
        boolean active,
        Instant updatedAt) {

    public AttendanceCalloutRule {
        Objects.requireNonNull(name, "name");
        Objects.requireNonNull(triggerTimeLocal, "triggerTimeLocal");
        targetCodes = List.copyOf(Objects.requireNonNull(targetCodes, "targetCodes"));
        channels = List.copyOf(Objects.requireNonNull(channels, "channels"));
    }
}
