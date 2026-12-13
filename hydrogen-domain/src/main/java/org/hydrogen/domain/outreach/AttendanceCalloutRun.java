package org.hydrogen.domain.outreach;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Objects;

/**
 * Summary of an executed unexcused-absence attendance callout run.
 */
public record AttendanceCalloutRun(
        long broadcastId,
        long schoolId,
        String schoolName,
        LocalDate attendanceDate,
        List<OutreachChannel> channels,
        String status,
        int unexcusedStudentCount,
        int householdCount,
        int excludedRestrictedCount,
        int queuedCount,
        int sentCount,
        int suppressedOptOutCount,
        int suppressedQuietHoursCount,
        int failedCount,
        Long triggeredByUserId,
        String triggeredByName,
        Instant createdAt) {

    public AttendanceCalloutRun {
        channels = List.copyOf(Objects.requireNonNull(channels, "channels"));
    }
}
