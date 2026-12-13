package org.hydrogen.domain.scheduling;

import java.time.LocalDate;
import java.time.ZoneId;

/**
 * The one "today" for scheduling: the calendar date in the district's time zone. Seat counts, rosters and the
 * student tab all use it, and a web request computes it once and passes it down.
 *
 * <p>Fixed to {@code America/Detroit} for now; wiring it to a {@code hydrogen.district-time-zone} setting is a
 * follow-up (no such property exists yet).
 */
public final class SchedulingClock {

    public static final ZoneId DISTRICT_ZONE = ZoneId.of("America/Detroit");

    private SchedulingClock() {}

    public static LocalDate today() {
        return LocalDate.now(DISTRICT_ZONE);
    }
}
