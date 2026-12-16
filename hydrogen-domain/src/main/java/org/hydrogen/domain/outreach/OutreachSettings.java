package org.hydrogen.domain.outreach;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.Objects;
import org.springframework.core.env.PropertyResolver;

/**
 * District time-zone and quiet-hours configuration for family outreach.
 *
 * <p>Defaults to {@code America/Detroit} with TCPA-compliant quiet hours {@code 21:00}–{@code 08:00}
 * local time ({@code 47 CFR § 64.1200(c)(1)}).
 */
public final class OutreachSettings {

    public static final String TIME_ZONE_PROPERTY = "hydrogen.district-time-zone";
    public static final String QUIET_START_PROPERTY = "hydrogen.outreach.quiet-hours.start";
    public static final String QUIET_END_PROPERTY = "hydrogen.outreach.quiet-hours.end";

    public static final ZoneId DEFAULT_ZONE = ZoneId.of("America/Detroit");
    public static final LocalTime DEFAULT_QUIET_START = LocalTime.of(21, 0);
    public static final LocalTime DEFAULT_QUIET_END = LocalTime.of(8, 0);

    private final Clock clock;
    private final ZoneId zone;
    private final LocalTime quietStart;
    private final LocalTime quietEnd;

    public OutreachSettings(Clock clock, ZoneId zone, LocalTime quietStart, LocalTime quietEnd) {
        this.zone = Objects.requireNonNull(zone, "zone");
        this.clock = Objects.requireNonNull(clock, "clock").withZone(zone);
        this.quietStart = Objects.requireNonNull(quietStart, "quietStart");
        this.quietEnd = Objects.requireNonNull(quietEnd, "quietEnd");
    }

    public static OutreachSettings defaults() {
        return new OutreachSettings(Clock.system(DEFAULT_ZONE), DEFAULT_ZONE, DEFAULT_QUIET_START, DEFAULT_QUIET_END);
    }

    public static OutreachSettings from(PropertyResolver env, Clock clock) {
        Objects.requireNonNull(env, "env");
        String zoneRaw = trimmed(env.getProperty(TIME_ZONE_PROPERTY));
        ZoneId zone = zoneRaw == null ? DEFAULT_ZONE : ZoneId.of(zoneRaw);
        String startRaw = trimmed(env.getProperty(QUIET_START_PROPERTY));
        LocalTime start = startRaw == null ? DEFAULT_QUIET_START : LocalTime.parse(startRaw);
        String endRaw = trimmed(env.getProperty(QUIET_END_PROPERTY));
        LocalTime end = endRaw == null ? DEFAULT_QUIET_END : LocalTime.parse(endRaw);
        Clock effectiveClock = clock == null ? Clock.system(zone) : clock.withZone(zone);
        return new OutreachSettings(effectiveClock, zone, start, end);
    }

    public OutreachSettings withClock(Clock other) {
        Objects.requireNonNull(other, "other");
        return new OutreachSettings(other.withZone(zone), zone, quietStart, quietEnd);
    }

    public OutreachSettings withQuietHours(LocalTime start, LocalTime end) {
        return new OutreachSettings(clock, zone, start, end);
    }

    public Clock clock() {
        return clock;
    }

    public ZoneId zone() {
        return zone;
    }

    public LocalTime quietStart() {
        return quietStart;
    }

    public LocalTime quietEnd() {
        return quietEnd;
    }

    public Instant nowInstant() {
        return clock.instant();
    }

    public LocalDate today() {
        return LocalDate.now(clock);
    }

    public boolean isQuietHours(Instant instant) {
        Objects.requireNonNull(instant, "instant");
        if (quietStart.equals(quietEnd)) {
            return false;
        }
        LocalTime localTime = instant.atZone(zone).toLocalTime();
        if (quietStart.isAfter(quietEnd)) {
            return !localTime.isBefore(quietStart) || localTime.isBefore(quietEnd);
        }
        return !localTime.isBefore(quietStart) && localTime.isBefore(quietEnd);
    }

    /** Returns the next instant at which quiet hours end when {@code instant} falls inside quiet hours. */
    public Instant nextAllowedInstant(Instant instant) {
        if (!isQuietHours(instant)) {
            return instant;
        }
        ZonedDateTime local = instant.atZone(zone);
        LocalDate endDay = quietStart.isAfter(quietEnd) && !local.toLocalTime().isBefore(quietStart)
                ? local.toLocalDate().plusDays(1)
                : local.toLocalDate();
        return ZonedDateTime.of(endDay, quietEnd, zone).toInstant();
    }

    private static String trimmed(String value) {
        if (value == null) {
            return null;
        }
        String t = value.trim();
        return t.isEmpty() ? null : t;
    }
}
