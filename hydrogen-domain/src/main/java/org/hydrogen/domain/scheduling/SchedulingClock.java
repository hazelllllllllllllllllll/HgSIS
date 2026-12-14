package org.hydrogen.domain.scheduling;

import java.time.LocalDate;
import java.time.ZoneId;
import java.util.Objects;

/**
 * The one "today" for scheduling: the calendar date in the district's time zone. Seat counts, rosters and the
 * student tab all use it, and a web request computes it once and passes it down.
 *
 * <p>Defaults to {@code America/Detroit} and honors {@value #TIME_ZONE_PROPERTY} when configured at startup.
 */
public final class SchedulingClock {

    public static final String TIME_ZONE_PROPERTY = "hydrogen.district-time-zone";
    public static final ZoneId DISTRICT_ZONE = ZoneId.of("America/Detroit");

    private static volatile ZoneId configuredZone = DISTRICT_ZONE;

    private SchedulingClock() {}

    /** Configures the active district time zone for scheduling (null resets to {@link #DISTRICT_ZONE}). */
    public static void configureDistrictZone(ZoneId zone) {
        configuredZone = zone == null ? DISTRICT_ZONE : zone;
    }

    /** Returns the active district time zone. */
    public static ZoneId districtZone() {
        return configuredZone;
    }

    public static LocalDate today() {
        return LocalDate.now(configuredZone);
    }

    public static LocalDate today(ZoneId zone) {
        return LocalDate.now(Objects.requireNonNull(zone, "zone"));
    }
}
