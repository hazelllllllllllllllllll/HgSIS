package org.hydrogen.state.oh.attendance;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.List;

/**
 * The hour thresholds that Ohio HB 410 (131st General Assembly) put into the Revised Code. This class only compares
 * hour totals with them. It does not run an attendance audit, read attendance records, or report anything to EMIS.
 *
 * <ul>
 *   <li><b>Habitual truant</b>, ORC 2151.011(B)(18): absent <em>without legitimate excuse</em> for 30 or more
 *       consecutive hours, 42 or more hours in one school month, or 72 or more hours in one school year.</li>
 *   <li><b>Excessive absences</b>, ORC 3321.191: absent <em>with or without legitimate excuse</em> for 38 or more
 *       hours in one school month, or 65 or more hours in one school year.</li>
 * </ul>
 *
 * <p>The caller is responsible for the totals it passes in. It decides which absences are excused, uses school months
 * rather than calendar months, and counts consecutive hours across days. The comparison is exact {@link BigDecimal},
 * with no rounding, so 29.99 hours never reaches the 30-hour threshold.
 */
public final class OhioAttendanceThresholds {

    /** ORC 2151.011(B)(18): consecutive, school-month and school-year unexcused hours. */
    public static final BigDecimal HB410_CONSECUTIVE_UNEXCUSED_HOURS = new BigDecimal("30.00");
    public static final BigDecimal HB410_MONTHLY_UNEXCUSED_HOURS = new BigDecimal("42.00");
    public static final BigDecimal HB410_YEARLY_UNEXCUSED_HOURS = new BigDecimal("72.00");

    /** ORC 3321.191: school-month and school-year hours absent, excused or not. */
    public static final BigDecimal HB410_MONTHLY_EXCESSIVE_HOURS = new BigDecimal("38.00");
    public static final BigDecimal HB410_YEARLY_EXCESSIVE_HOURS = new BigDecimal("65.00");

    private static final BigDecimal ZERO = new BigDecimal("0.00");

    /** Result of comparing hour totals with the HB 410 thresholds. */
    public record Hb410Status(boolean habituallyTruant, boolean excessiveAbsences, List<String> triggeredRules) {
        public Hb410Status {
            triggeredRules = List.copyOf(triggeredRules);
        }
    }

    private OhioAttendanceThresholds() {}

    /**
     * Compares the five hour totals with the HB 410 thresholds. A {@code null} or negative total counts as zero, and a
     * total above one million hours is refused as hostile input.
     */
    public static Hb410Status evaluateHb410(
            BigDecimal consecutiveUnexcusedHours,
            BigDecimal monthlyUnexcusedHours,
            BigDecimal yearlyUnexcusedHours,
            BigDecimal monthlyTotalAbsentHours,
            BigDecimal yearlyTotalAbsentHours) {
        BigDecimal consec = boundedHours(consecutiveUnexcusedHours);
        BigDecimal monthUnexc = boundedHours(monthlyUnexcusedHours);
        BigDecimal yearUnexc = boundedHours(yearlyUnexcusedHours);
        BigDecimal monthTotal = boundedHours(monthlyTotalAbsentHours);
        BigDecimal yearTotal = boundedHours(yearlyTotalAbsentHours);

        List<String> rules = new ArrayList<>();
        boolean truant = false;
        if (consec.compareTo(HB410_CONSECUTIVE_UNEXCUSED_HOURS) >= 0) {
            truant = true;
            rules.add("hb410_habitual_truancy_30h_consecutive");
        }
        if (monthUnexc.compareTo(HB410_MONTHLY_UNEXCUSED_HOURS) >= 0) {
            truant = true;
            rules.add("hb410_habitual_truancy_42h_month");
        }
        if (yearUnexc.compareTo(HB410_YEARLY_UNEXCUSED_HOURS) >= 0) {
            truant = true;
            rules.add("hb410_habitual_truancy_72h_year");
        }

        boolean excessive = false;
        if (monthTotal.compareTo(HB410_MONTHLY_EXCESSIVE_HOURS) >= 0) {
            excessive = true;
            rules.add("hb410_excessive_absences_38h_month");
        }
        if (yearTotal.compareTo(HB410_YEARLY_EXCESSIVE_HOURS) >= 0) {
            excessive = true;
            rules.add("hb410_excessive_absences_65h_year");
        }

        return new Hb410Status(truant, excessive, rules);
    }

    /**
     * Bounds an hours value before comparing it. Non-positive or negligible ({@code < 0.0001}) hours are zero, absurdly
     * large hours are refused, and excess scale is truncated, never rounded up.
     */
    private static BigDecimal boundedHours(BigDecimal raw) {
        if (raw == null || raw.signum() <= 0) {
            return ZERO;
        }
        // Decimal exponent of the leading digit, in long so extreme scales cannot wrap an int.
        long magnitude = (long) raw.precision() - raw.scale() - 1;
        if (magnitude < -4) {
            return ZERO;
        }
        if (magnitude > 6) {
            throw new IllegalArgumentException("Hours value exceeds safe bounds");
        }
        return raw.scale() > 10 ? raw.setScale(10, RoundingMode.DOWN) : raw;
    }
}
