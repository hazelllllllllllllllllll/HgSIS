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
 *   <li><b>Excessive absences</b>: absent for 38 or more hours in one school month, or 65 or more hours in one school
 *       year. HB 410 put these thresholds into ORC 3321.191.</li>
 * </ul>
 *
 * <p><b>The excessive-absence thresholds are superseded.</b> The current ORC 3321.191 (effective September 30, 2025)
 * no longer contains the 38/65-hour rule. It defines "chronically absent" (missing at least 10% of the minimum hours
 * required under ORC 3313.48) and has the board set its own parent-notice threshold, at most 5% of those hours. The two
 * {@code hb410_excessive_absences_*} rules are kept only for auditing school years under the earlier text. Do not use
 * them for current-year notices. The habitual-truant thresholds are current law (ORC 2151.011(B)(18), as in effect
 * January 1, 2025).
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

    /** The HB 410 text of ORC 3321.191 (superseded, see the class Javadoc): school-month and school-year hours absent. */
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
     * Compares the five hour totals with the HB 410 thresholds. A {@code null} total counts as zero. A negative total,
     * a total of 10,000,000 (10^7) hours or more, or one with more than 20 significant digits is refused with an
     * {@link IllegalArgumentException}.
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
     * Bounds an hours value before comparing it. {@code null}, zero or negligible ({@code < 0.0001}) hours are zero;
     * negative, absurdly large (10^7 or more) or over-precise hours are refused; excess scale is truncated, never
     * rounded up.
     */
    private static BigDecimal boundedHours(BigDecimal raw) {
        if (raw == null || raw.signum() == 0) {
            return ZERO;
        }
        if (raw.signum() < 0) {
            throw new IllegalArgumentException("Hours value must not be negative");
        }
        // bitLength is O(1); 20 significant digits fit in 67 bits
        if (raw.unscaledValue().bitLength() > 67 || raw.precision() > 20) {
            throw new IllegalArgumentException("Hours value exceeds safe precision");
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
