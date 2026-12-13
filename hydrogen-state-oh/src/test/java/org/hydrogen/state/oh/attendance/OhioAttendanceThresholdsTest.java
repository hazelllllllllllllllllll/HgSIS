package org.hydrogen.state.oh.attendance;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigDecimal;
import org.hydrogen.state.oh.attendance.OhioAttendanceThresholds.Hb410Status;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/**
 * The HB 410 hour thresholds: ORC 2151.011(B)(18) habitual truant (current law) and the earlier HB 410 text of ORC
 * 3321.191 excessive absences (superseded on September 30, 2025). The caller supplies the hour totals; this only
 * compares them.
 */
class OhioAttendanceThresholdsTest {

    private static BigDecimal bd(String s) {
        return new BigDecimal(s);
    }

    @ParameterizedTest
    @CsvSource({
        "29.99,false", "30.00,true", "30,true", "29.9999999999999,false", "29.995,false", "31,true"
    })
    void habitualTruancyConsecutiveThresholdIs30UnexcusedHours(String hours, boolean truant) {
        Hb410Status s = OhioAttendanceThresholds.evaluateHb410(bd(hours), bd("0"), bd("0"), bd("0"), bd("0"));
        assertThat(s.habituallyTruant()).isEqualTo(truant);
        assertThat(s.excessiveAbsences()).isFalse();
        assertThat(s.triggeredRules().contains("hb410_habitual_truancy_30h_consecutive")).isEqualTo(truant);
    }

    @ParameterizedTest
    @CsvSource({"41.99,false", "42.00,true", "42,true", "41.9999999999,false"})
    void habitualTruancyMonthlyThresholdIs42UnexcusedHours(String hours, boolean truant) {
        Hb410Status s = OhioAttendanceThresholds.evaluateHb410(bd("0"), bd(hours), bd("0"), bd("0"), bd("0"));
        assertThat(s.habituallyTruant()).isEqualTo(truant);
        assertThat(s.triggeredRules().contains("hb410_habitual_truancy_42h_month")).isEqualTo(truant);
    }

    @ParameterizedTest
    @CsvSource({"71.99,false", "72.00,true", "72,true", "71.9999999999999999,false"})
    void habitualTruancyYearlyThresholdIs72UnexcusedHours(String hours, boolean truant) {
        Hb410Status s = OhioAttendanceThresholds.evaluateHb410(bd("0"), bd("0"), bd(hours), bd("0"), bd("0"));
        assertThat(s.habituallyTruant()).isEqualTo(truant);
        assertThat(s.triggeredRules().contains("hb410_habitual_truancy_72h_year")).isEqualTo(truant);
    }

    @ParameterizedTest
    @CsvSource({"37.99,false", "38.00,true", "38,true"})
    void excessiveAbsenceMonthlyThresholdIs38TotalHours(String hours, boolean excessive) {
        Hb410Status s = OhioAttendanceThresholds.evaluateHb410(bd("0"), bd("0"), bd("0"), bd(hours), bd("0"));
        assertThat(s.excessiveAbsences()).isEqualTo(excessive);
        assertThat(s.habituallyTruant()).isFalse();
        assertThat(s.triggeredRules().contains("hb410_excessive_absences_38h_month")).isEqualTo(excessive);
    }

    @ParameterizedTest
    @CsvSource({"64.99,false", "65.00,true", "65,true"})
    void excessiveAbsenceYearlyThresholdIs65TotalHours(String hours, boolean excessive) {
        Hb410Status s = OhioAttendanceThresholds.evaluateHb410(bd("0"), bd("0"), bd("0"), bd("0"), bd(hours));
        assertThat(s.excessiveAbsences()).isEqualTo(excessive);
        assertThat(s.triggeredRules().contains("hb410_excessive_absences_65h_year")).isEqualTo(excessive);
    }

    @Test
    void hb410NullHoursAreZeroNegativeHoursAreRefusedAndEveryRuleCanFireTogether() {
        Hb410Status none = OhioAttendanceThresholds.evaluateHb410(null, null, null, null, null);
        assertThat(none.habituallyTruant()).isFalse();
        assertThat(none.excessiveAbsences()).isFalse();
        assertThat(none.triggeredRules()).isEmpty();
        assertThatThrownBy(() -> OhioAttendanceThresholds.evaluateHb410(null, bd("-5"), null, null, null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Hours value must not be negative");

        Hb410Status all = OhioAttendanceThresholds.evaluateHb410(bd("30"), bd("42"), bd("72"), bd("38"), bd("65"));
        assertThat(all.habituallyTruant()).isTrue();
        assertThat(all.excessiveAbsences()).isTrue();
        assertThat(all.triggeredRules()).containsExactly(
                "hb410_habitual_truancy_30h_consecutive", "hb410_habitual_truancy_42h_month",
                "hb410_habitual_truancy_72h_year", "hb410_excessive_absences_38h_month",
                "hb410_excessive_absences_65h_year");
        assertThatThrownBy(() -> all.triggeredRules().add("x")).isInstanceOf(UnsupportedOperationException.class);
    }

    @Test
    void hb410RejectsAbsurdHoursInsteadOfAllocatingForThem() {
        assertThatThrownBy(() -> OhioAttendanceThresholds.evaluateHb410(
                bd("1E+50000000"), bd("0"), bd("0"), bd("0"), bd("0"))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> OhioAttendanceThresholds.evaluateHb410(
                bd("0"), bd("0"), bd("10E+2147483647"), bd("0"), bd("0"))).isInstanceOf(IllegalArgumentException.class);
        assertThat(OhioAttendanceThresholds.evaluateHb410(bd("1E-50000000"), bd("0"), bd("0"), bd("0"), bd("0"))
                .habituallyTruant()).isFalse();
        // the bound is 10^7 hours: 9,999,999 is accepted, 10,000,000 is refused
        assertThat(OhioAttendanceThresholds.evaluateHb410(bd("9999999"), bd("0"), bd("0"), bd("0"), bd("0"))
                .habituallyTruant()).isTrue();
        assertThatThrownBy(() -> OhioAttendanceThresholds.evaluateHb410(
                bd("10000000"), bd("0"), bd("0"), bd("0"), bd("0"))).isInstanceOf(IllegalArgumentException.class);
        // precision is bounded too, so a 2-million-digit total is refused at once
        // built from a bit shift: parsing a 2M-digit string would itself be the slow part
        BigDecimal longHours = new BigDecimal(
                java.math.BigInteger.ONE.shiftLeft(6_650_000).subtract(java.math.BigInteger.ONE), 2_000_000);
        org.junit.jupiter.api.Assertions.assertTimeoutPreemptively(java.time.Duration.ofSeconds(1), () ->
                assertThatThrownBy(() -> OhioAttendanceThresholds.evaluateHb410(longHours, null, null, null, null))
                        .isInstanceOf(IllegalArgumentException.class));
    }

    @Test
    void theUtilityCannotBeInstantiated() throws Exception {
        var ctor = OhioAttendanceThresholds.class.getDeclaredConstructors();
        assertThat(ctor).singleElement().satisfies(c -> assertThat(java.lang.reflect.Modifier.isPrivate(c.getModifiers()))
                .as("private constructor").isTrue());
        assertThat(org.hydrogen.spi.CountDayAuditor.class.isAssignableFrom(OhioAttendanceThresholds.class))
                .as("the HB 410 evaluator is not a Count Day / ADM auditor").isFalse();
    }
}
