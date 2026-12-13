package org.hydrogen.hub.suppression;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class SmallCellSuppressorTest {

    private final SmallCellSuppressor suppressor = new SmallCellSuppressor();

    // ---- Threshold configuration -------------------------------------------------------------------

    @Test
    void defaultThresholdIsTen() {
        assertThat(suppressor.threshold()).isEqualTo(10);
    }

    @ParameterizedTest
    @ValueSource(ints = {-5, 0, 1, 5, 9})
    void thresholdBelowTenIsRejected(int invalidThreshold) {
        assertThatThrownBy(() -> new SmallCellSuppressor(invalidThreshold))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("10");
    }

    @Test
    void customThresholdAboveTenIsHonored() {
        SmallCellSuppressor strict = new SmallCellSuppressor(15);

        SuppressedCount suppressed = strict.suppressCount(14);
        assertThat(suppressed.suppressed()).isTrue();
        assertThat(suppressed.count()).isNull();
        assertThat(suppressed.displayLabel()).isEqualTo("<15");
        assertThat(suppressed.reason()).isEqualTo(SuppressionReason.PRIMARY);

        SuppressedCount visible = strict.suppressCount(15);
        assertThat(visible.suppressed()).isFalse();
        assertThat(visible.count()).isEqualTo(15);
        assertThat(visible.displayLabel()).isEqualTo("15");
        assertThat(visible.reason()).isEqualTo(SuppressionReason.NONE);
    }

    // ---- Primary count suppression -----------------------------------------------------------------

    @Test
    void zeroPassesWithoutSuppression() {
        SuppressedCount result = suppressor.suppressCount(0);

        assertThat(result.suppressed()).isFalse();
        assertThat(result.count()).isEqualTo(0);
        assertThat(result.displayLabel()).isEqualTo("0");
        assertThat(result.reason()).isEqualTo(SuppressionReason.NONE);
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 2, 3, 4, 5, 6, 7, 8, 9})
    void countsBetweenOneAndNineAreSuppressed(int count) {
        SuppressedCount result = suppressor.suppressCount(count);

        assertThat(result.suppressed()).isTrue();
        assertThat(result.count()).isNull();
        assertThat(result.displayLabel()).isEqualTo("<10");
        assertThat(result.reason()).isEqualTo(SuppressionReason.PRIMARY);
    }

    @ParameterizedTest
    @ValueSource(ints = {10, 11, 42, 25000})
    void countsAtOrAboveTenPass(int count) {
        SuppressedCount result = suppressor.suppressCount(count);

        assertThat(result.suppressed()).isFalse();
        assertThat(result.count()).isEqualTo(count);
        assertThat(result.displayLabel()).isEqualTo(Integer.toString(count));
        assertThat(result.reason()).isEqualTo(SuppressionReason.NONE);
    }

    @ParameterizedTest
    @ValueSource(ints = {-1, -10, Integer.MIN_VALUE})
    void negativeCountIsRejected(int negative) {
        assertThatThrownBy(() -> suppressor.suppressCount(negative))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void defenseInDepthCountSuppressionHonorsStoredFlagOrRawSmallCount() {
        assertThat(suppressor.suppressCount(null, true).suppressed()).isTrue();
        assertThat(suppressor.suppressCount(50, true).suppressed()).isTrue();
        assertThat(suppressor.suppressCount(4, false).suppressed()).isTrue();
        assertThat(suppressor.suppressCount(4, false).count()).isNull();
        assertThat(suppressor.suppressCount(4, false).displayLabel()).isEqualTo("<10");
        assertThat(suppressor.suppressCount(50, false).suppressed()).isFalse();
        assertThat(suppressor.suppressCount(50, false).count()).isEqualTo(50);
    }

    // ---- Complementary (secondary) suppression -----------------------------------------------------

    @Test
    void singlePrimarilySuppressedSubgroupTriggersComplementarySuppressionOnNextSmallestNonZero() {
        Map<String, Integer> grades = new LinkedHashMap<>();
        grades.put("grade_09", 45);
        grades.put("grade_10", 6);   // primary (<10)
        grades.put("grade_11", 0);   // zero must NOT be picked as complementary target
        grades.put("grade_12", 18);  // next smallest non-zero -> complementary!

        Map<String, SuppressedCount> result = suppressor.suppressBreakdown(grades);

        assertThat(result.keySet()).containsExactly("grade_09", "grade_10", "grade_11", "grade_12");
        assertThat(result.get("grade_09").suppressed()).isFalse();
        assertThat(result.get("grade_09").count()).isEqualTo(45);

        assertThat(result.get("grade_10").suppressed()).isTrue();
        assertThat(result.get("grade_10").count()).isNull();
        assertThat(result.get("grade_10").displayLabel()).isEqualTo("<10");
        assertThat(result.get("grade_10").reason()).isEqualTo(SuppressionReason.PRIMARY);

        assertThat(result.get("grade_11").suppressed()).isFalse();
        assertThat(result.get("grade_11").count()).isEqualTo(0);

        assertThat(result.get("grade_12").suppressed()).isTrue();
        assertThat(result.get("grade_12").count()).isNull();
        assertThat(result.get("grade_12").displayLabel()).isEqualTo("Suppressed");
        assertThat(result.get("grade_12").reason()).isEqualTo(SuppressionReason.COMPLEMENTARY);
    }

    @Test
    void twoPrimarilySuppressedSubgroupsNeedNoExtraComplementarySuppression() {
        Map<String, Integer> grades = new LinkedHashMap<>();
        grades.put("grade_09", 4);   // primary
        grades.put("grade_10", 7);   // primary
        grades.put("grade_11", 12);  // stays visible
        grades.put("grade_12", 30);  // stays visible

        Map<String, SuppressedCount> result = suppressor.suppressBreakdown(grades);

        assertThat(result.get("grade_09").suppressed()).isTrue();
        assertThat(result.get("grade_09").reason()).isEqualTo(SuppressionReason.PRIMARY);
        assertThat(result.get("grade_10").suppressed()).isTrue();
        assertThat(result.get("grade_10").reason()).isEqualTo(SuppressionReason.PRIMARY);
        assertThat(result.get("grade_11").suppressed()).isFalse();
        assertThat(result.get("grade_11").count()).isEqualTo(12);
        assertThat(result.get("grade_12").suppressed()).isFalse();
        assertThat(result.get("grade_12").count()).isEqualTo(30);
    }

    @Test
    void noPrimarilySuppressedSubgroupsLeavesAllVisible() {
        Map<String, Integer> grades = new LinkedHashMap<>();
        grades.put("grade_09", 0);
        grades.put("grade_10", 10);
        grades.put("grade_11", 25);

        Map<String, SuppressedCount> result = suppressor.suppressBreakdown(grades);

        assertThat(result.values()).allMatch(c -> !c.suppressed());
        assertThat(result.get("grade_09").count()).isEqualTo(0);
        assertThat(result.get("grade_10").count()).isEqualTo(10);
        assertThat(result.get("grade_11").count()).isEqualTo(25);
    }

    @Test
    void singlePrimarilySuppressedSubgroupWithOnlyZerosElsewhereDoesNotSuppressZero() {
        Map<String, Integer> grades = new LinkedHashMap<>();
        grades.put("grade_09", 5);
        grades.put("grade_10", 0);

        Map<String, SuppressedCount> result = suppressor.suppressBreakdown(grades);

        assertThat(result.get("grade_09").suppressed()).isTrue();
        assertThat(result.get("grade_10").suppressed()).isFalse();
        assertThat(result.get("grade_10").count()).isEqualTo(0);
    }

    @Test
    void breakdownRejectsNegativeOrNullInputs() {
        Map<String, Integer> negative = new LinkedHashMap<>();
        negative.put("grade_09", -1);
        assertThatThrownBy(() -> suppressor.suppressBreakdown(negative))
                .isInstanceOf(IllegalArgumentException.class);

        Map<String, Integer> nullValue = new LinkedHashMap<>();
        nullValue.put("grade_09", null);
        assertThatThrownBy(() -> suppressor.suppressBreakdown(nullValue))
                .isInstanceOf(IllegalArgumentException.class);

        assertThatThrownBy(() -> suppressor.suppressBreakdown(null))
                .isInstanceOf(NullPointerException.class);
    }

    // ---- Rate / numerator-denominator protection ---------------------------------------------------

    @Test
    void rateWithDenominatorUnderTenIsSuppressed() {
        for (int den = 0; den < 10; den++) {
            SuppressedRate result = suppressor.suppressRate(den, den);
            assertThat(result.suppressed()).as("den=%d", den).isTrue();
            assertThat(result.numerator()).isNull();
            assertThat(result.denominator()).isNull();
            assertThat(result.rateBps()).isNull();
            assertThat(result.displayLabel()).isEqualTo("<10");
            assertThat(result.reason()).isEqualTo(SuppressionReason.RATE_SMALL_DENOMINATOR);
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 2, 5, 9})
    void rateWithNumeratorBetweenOneAndNineIsSuppressed(int numerator) {
        SuppressedRate result = suppressor.suppressRate(numerator, 100);

        assertThat(result.suppressed()).isTrue();
        assertThat(result.numerator()).isNull();
        assertThat(result.denominator()).isNull();
        assertThat(result.rateBps()).isNull();
        assertThat(result.displayLabel()).isEqualTo("<10");
        assertThat(result.reason()).isEqualTo(SuppressionReason.RATE_SMALL_NUMERATOR);
    }

    @ParameterizedTest
    @ValueSource(ints = {91, 95, 96, 99})
    void nearHundredPercentRateWithComplementBetweenOneAndNineIsSuppressed(int numerator) {
        // Complement (100 - numerator) is in 1..9 -> must suppress to prevent small-cell recovery.
        SuppressedRate result = suppressor.suppressRate(numerator, 100);

        assertThat(result.suppressed()).isTrue();
        assertThat(result.numerator()).isNull();
        assertThat(result.denominator()).isNull();
        assertThat(result.rateBps()).isNull();
        assertThat(result.displayLabel()).isEqualTo("<10");
        assertThat(result.reason()).isEqualTo(SuppressionReason.RATE_SMALL_COMPLEMENT);
    }

    @Test
    void rateAtBoundaryWithComplementTenOrZeroPasses() {
        // 90/100 -> complement = 10 -> OK
        SuppressedRate ninety = suppressor.suppressRate(90, 100);
        assertThat(ninety.suppressed()).isFalse();
        assertThat(ninety.rateBps()).isEqualTo(9000);
        assertThat(ninety.displayLabel()).isEqualTo("90.0%");

        // 190/200 (95.0%) -> complement = 10 -> OK
        SuppressedRate ninetyFiveLarge = suppressor.suppressRate(190, 200);
        assertThat(ninetyFiveLarge.suppressed()).isFalse();
        assertThat(ninetyFiveLarge.rateBps()).isEqualTo(9500);
        assertThat(ninetyFiveLarge.displayLabel()).isEqualTo("95.0%");

        // 10/100 -> numerator = 10, complement = 90 -> OK
        SuppressedRate ten = suppressor.suppressRate(10, 100);
        assertThat(ten.suppressed()).isFalse();
        assertThat(ten.rateBps()).isEqualTo(1000);
        assertThat(ten.displayLabel()).isEqualTo("10.0%");

        // 0/100 -> numerator = 0, complement = 100 -> OK
        SuppressedRate zero = suppressor.suppressRate(0, 100);
        assertThat(zero.suppressed()).isFalse();
        assertThat(zero.rateBps()).isEqualTo(0);
        assertThat(zero.displayLabel()).isEqualTo("0.0%");

        // 100/100 -> complement = 0 -> OK
        SuppressedRate hundred = suppressor.suppressRate(100, 100);
        assertThat(hundred.suppressed()).isFalse();
        assertThat(hundred.rateBps()).isEqualTo(10000);
        assertThat(hundred.displayLabel()).isEqualTo("100.0%");

        // 10/10 -> denominator = 10, numerator = 10, complement = 0 -> OK
        SuppressedRate tenOfTen = suppressor.suppressRate(10, 10);
        assertThat(tenOfTen.suppressed()).isFalse();
        assertThat(tenOfTen.rateBps()).isEqualTo(10000);
    }

    @Test
    void rateRejectsNegativeOrNumeratorGreaterThanDenominator() {
        assertThatThrownBy(() -> suppressor.suppressRate(-1, 100))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> suppressor.suppressRate(10, -1))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> suppressor.suppressRate(101, 100))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void storedBasisPointRateDefenseInDepthSuppressesSmallDenominatorAndSmallComplement() {
        // Small denominator suppresses any stored rate
        assertThat(suppressor.suppressStoredRateBps(9210, 9, false).suppressed()).isTrue();
        assertThat(suppressor.suppressStoredRateBps(9210, null, false).suppressed()).isTrue();

        // Average rate (attendance) with denominator >= 10 passes even at 96.0%
        SuppressedRate attendance = suppressor.suppressStoredRateBps(9600, 100, false);
        assertThat(attendance.suppressed()).isFalse();
        assertThat(attendance.rateBps()).isEqualTo(9600);
        assertThat(attendance.displayLabel()).isEqualTo("96.0%");

        // Trait rate (graduation) with denominator 100 and 96.0% implies 4 non-graduates (<10) -> suppressed
        SuppressedRate graduationSmallComplement = suppressor.suppressStoredRateBps(9600, 100, true);
        assertThat(graduationSmallComplement.suppressed()).isTrue();
        assertThat(graduationSmallComplement.reason()).isEqualTo(SuppressionReason.RATE_SMALL_COMPLEMENT);

        // Trait rate with denominator 200 and 95.0% implies 10 non-graduates (>=10) -> passes
        SuppressedRate graduationSafe = suppressor.suppressStoredRateBps(9500, 200, true);
        assertThat(graduationSafe.suppressed()).isFalse();
        assertThat(graduationSafe.displayLabel()).isEqualTo("95.0%");

        // Out-of-range basis points rejected
        assertThatThrownBy(() -> suppressor.suppressStoredRateBps(-1, 100, false))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> suppressor.suppressStoredRateBps(10001, 100, false))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
