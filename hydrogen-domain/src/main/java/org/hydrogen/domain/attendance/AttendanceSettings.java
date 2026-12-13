package org.hydrogen.domain.attendance;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import org.hydrogen.core.tenant.TenantContext;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.springframework.core.env.PropertyResolver;

/**
 * The attendance module's district clock and daily-rollup settings.
 *
 * <ul>
 *   <li>{@code hydrogen.district-time-zone} (default {@code America/Detroit}): every "today" and "now" the attendance
 *       code uses, so a server running in UTC never moves a teacher's 8 p.m. submit into tomorrow.</li>
 *   <li>{@code hydrogen.attendance.present-threshold} (default {@code 0.75}) and
 *       {@code hydrogen.attendance.half-day-threshold} (default {@code 0.50}): the share of recorded minutes a student
 *       must be present for a present or half day. A district can override both with
 *       {@code hydrogen.attendance.districts.<slug>.present-threshold} and
 *       {@code hydrogen.attendance.districts.<slug>.half-day-threshold}.</li>
 *   <li>{@code hydrogen.attendance.rollup-batch-size} (default {@value #DEFAULT_ROLLUP_BATCH_SIZE}): students per
 *       transaction in the nightly district sweep. Each new daily row writes about eight audit rows, so the default
 *       keeps a batch near 1,600 {@code record_changes} rows, well under SQL Server's 5,000-lock escalation point.</li>
 * </ul>
 *
 * <p>This class never reads the application's {@link Clock} beans (the sign-in code has a UTC one); a test supplies
 * its own clock through {@link #withClock}.
 */
public final class AttendanceSettings {

    public static final String TIME_ZONE_PROPERTY = "hydrogen.district-time-zone";
    public static final String PRESENT_PROPERTY = "hydrogen.attendance.present-threshold";
    public static final String HALF_DAY_PROPERTY = "hydrogen.attendance.half-day-threshold";
    public static final String BATCH_SIZE_PROPERTY = "hydrogen.attendance.rollup-batch-size";
    static final String DISTRICT_PREFIX = "hydrogen.attendance.districts.";

    public static final ZoneId DEFAULT_ZONE = ZoneId.of("America/Detroit");
    public static final BigDecimal DEFAULT_PRESENT_THRESHOLD = new BigDecimal("0.7500");
    public static final BigDecimal DEFAULT_HALF_DAY_THRESHOLD = new BigDecimal("0.5000");
    public static final int DEFAULT_ROLLUP_BATCH_SIZE = 200;

    /** The two ratios a day is classified by. */
    public record Thresholds(BigDecimal present, BigDecimal halfDay) {
        public Thresholds {
            Objects.requireNonNull(present, "present");
            Objects.requireNonNull(halfDay, "halfDay");
            present = present.setScale(4, RoundingMode.HALF_UP);
            halfDay = halfDay.setScale(4, RoundingMode.HALF_UP);
            if (halfDay.signum() <= 0 || halfDay.compareTo(present) > 0 || present.compareTo(BigDecimal.ONE) > 0) {
                throw new IllegalArgumentException("Attendance thresholds must satisfy 0 < half-day (" + halfDay
                        + ") <= present (" + present + ") <= 1");
            }
        }
    }

    private final Clock clock;
    private final Thresholds defaults;
    private final Function<String, String> properties;
    private final int rollupBatchSize;
    private final Map<String, Thresholds> perDistrict = new ConcurrentHashMap<>();

    private AttendanceSettings(
            Clock clock, Thresholds defaults, Function<String, String> properties, int rollupBatchSize) {
        this.clock = Objects.requireNonNull(clock, "clock");
        this.defaults = Objects.requireNonNull(defaults, "defaults");
        this.properties = Objects.requireNonNull(properties, "properties");
        if (rollupBatchSize < 1 || rollupBatchSize > 1000) {
            throw new IllegalArgumentException(BATCH_SIZE_PROPERTY + " must be between 1 and 1000, not " + rollupBatchSize);
        }
        this.rollupBatchSize = rollupBatchSize;
    }

    /** Built-in defaults on the system clock in {@link #DEFAULT_ZONE}. */
    public static AttendanceSettings defaults() {
        return new AttendanceSettings(
                Clock.system(DEFAULT_ZONE),
                new Thresholds(DEFAULT_PRESENT_THRESHOLD, DEFAULT_HALF_DAY_THRESHOLD),
                key -> null,
                DEFAULT_ROLLUP_BATCH_SIZE);
    }

    /** Reads the settings above from {@code env}; {@code clock} (if not null) replaces the system clock. */
    public static AttendanceSettings from(PropertyResolver env, Clock clock) {
        Objects.requireNonNull(env, "env");
        String zoneRaw = trimmed(env.getProperty(TIME_ZONE_PROPERTY));
        ZoneId zone = zoneRaw == null ? DEFAULT_ZONE : ZoneId.of(zoneRaw);
        Clock base = clock == null ? Clock.system(zone) : clock.withZone(zone);
        Thresholds defaults = new Thresholds(
                decimal(env.getProperty(PRESENT_PROPERTY), DEFAULT_PRESENT_THRESHOLD, PRESENT_PROPERTY),
                decimal(env.getProperty(HALF_DAY_PROPERTY), DEFAULT_HALF_DAY_THRESHOLD, HALF_DAY_PROPERTY));
        String batchRaw = trimmed(env.getProperty(BATCH_SIZE_PROPERTY));
        int batch = batchRaw == null ? DEFAULT_ROLLUP_BATCH_SIZE : Integer.parseInt(batchRaw);
        return new AttendanceSettings(base, defaults, env::getProperty, batch);
    }

    /** The same settings on another clock (kept in this settings' zone unless the clock carries its own). */
    public AttendanceSettings withClock(Clock other) {
        return new AttendanceSettings(other, defaults, properties, rollupBatchSize);
    }

    public AttendanceSettings withRollupBatchSize(int size) {
        return new AttendanceSettings(clock, defaults, properties, size);
    }

    public Clock clock() {
        return clock;
    }

    public ZoneId zone() {
        return clock.getZone();
    }

    /** Today in the district's time zone. */
    public LocalDate today() {
        return LocalDate.now(clock);
    }

    /** The district's wall-clock time now. */
    public LocalTime now() {
        return LocalTime.now(clock);
    }

    public int rollupBatchSize() {
        return rollupBatchSize;
    }

    public Thresholds defaultThresholds() {
        return defaults;
    }

    /** The thresholds for {@code districtSlug}: its override when one is configured, else the defaults. */
    public Thresholds thresholdsFor(String districtSlug) {
        if (districtSlug == null || districtSlug.isBlank()) {
            return defaults;
        }
        return perDistrict.computeIfAbsent(districtSlug, slug -> {
            String present = trimmed(properties.apply(DISTRICT_PREFIX + slug + ".present-threshold"));
            String half = trimmed(properties.apply(DISTRICT_PREFIX + slug + ".half-day-threshold"));
            if (present == null && half == null) {
                return defaults;
            }
            return new Thresholds(
                    present == null ? defaults.present() : new BigDecimal(present),
                    half == null ? defaults.halfDay() : new BigDecimal(half));
        });
    }

    /** The thresholds for the district bound in {@link TenantContext}, or the defaults when none is bound. */
    public Thresholds currentThresholds() {
        return thresholdsFor(TenantContext.current().map(TenantDescriptor::slug).orElse(null));
    }

    private static BigDecimal decimal(String raw, BigDecimal fallback, String key) {
        String value = trimmed(raw);
        if (value == null) {
            return fallback;
        }
        try {
            return new BigDecimal(value);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException(key + " must be a decimal such as 0.75, not '" + value + "'", e);
        }
    }

    private static String trimmed(String raw) {
        if (raw == null) {
            return null;
        }
        String t = raw.trim();
        return t.isEmpty() ? null : t;
    }
}
