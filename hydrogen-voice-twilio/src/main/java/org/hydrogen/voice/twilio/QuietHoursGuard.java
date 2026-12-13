package org.hydrogen.voice.twilio;

import java.time.Instant;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.Objects;

/**
 * Enforces district quiet hours in the district's local {@link ZoneId}.
 * {@link Priority#EMERGENCY} outreach bypasses quiet hours.
 */
public final class QuietHoursGuard {

    private final LocalTime quietStart;
    private final LocalTime quietEnd;
    private final ZoneId districtZone;

    public QuietHoursGuard(LocalTime quietStart, LocalTime quietEnd, ZoneId districtZone) {
        this.quietStart = Objects.requireNonNull(quietStart, "quietStart is required");
        this.quietEnd = Objects.requireNonNull(quietEnd, "quietEnd is required");
        this.districtZone = Objects.requireNonNull(districtZone, "districtZone is required");
    }

    public boolean isQuietNow(Instant now) {
        Objects.requireNonNull(now, "now is required");
        if (quietStart.equals(quietEnd)) {
            return false;
        }
        LocalTime localTime = now.atZone(districtZone).toLocalTime();
        if (quietStart.isAfter(quietEnd)) {
            // Overnight window, e.g. 21:00 -> 07:00
            return !localTime.isBefore(quietStart) || localTime.isBefore(quietEnd);
        }
        // Same-day window, e.g. 13:00 -> 15:00
        return !localTime.isBefore(quietStart) && localTime.isBefore(quietEnd);
    }

    public boolean isBlocked(Instant now, Priority priority) {
        Objects.requireNonNull(priority, "priority is required");
        if (priority == Priority.EMERGENCY) {
            return false;
        }
        return isQuietNow(now);
    }

    public LocalTime quietStart() {
        return quietStart;
    }

    public LocalTime quietEnd() {
        return quietEnd;
    }

    public ZoneId districtZone() {
        return districtZone;
    }
}
