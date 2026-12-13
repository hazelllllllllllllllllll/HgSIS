package org.hydrogen.domain.outreach;

import java.time.LocalDate;
import java.util.List;
import java.util.Objects;

/**
 * Request to run (or preview) an unexcused daily attendance callout for one school and date.
 */
public record AttendanceCalloutRequest(
        long schoolId,
        LocalDate attendanceDate,
        List<OutreachChannel> channels,
        Long ruleId,
        String customBodyText) {

    public AttendanceCalloutRequest {
        Objects.requireNonNull(attendanceDate, "attendanceDate");
        channels = channels == null || channels.isEmpty()
                ? List.of(OutreachChannel.VOICE, OutreachChannel.SMS)
                : List.copyOf(channels);
        customBodyText = customBodyText == null || customBodyText.isBlank() ? null : customBodyText.trim();
    }

    public AttendanceCalloutRequest(long schoolId, LocalDate attendanceDate, List<OutreachChannel> channels) {
        this(schoolId, attendanceDate, channels, null, null);
    }
}
