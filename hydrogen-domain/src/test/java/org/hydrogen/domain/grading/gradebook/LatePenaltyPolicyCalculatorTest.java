package org.hydrogen.domain.grading.gradebook;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.time.LocalDate;
import org.hydrogen.domain.grading.gradebook.GradebookPowerToolsModels.LatePenaltyOutcome;
import org.hydrogen.domain.grading.gradebook.GradebookPowerToolsModels.LatePenaltyPolicy;
import org.junit.jupiter.api.Test;

/** Pure-JVM exact BigDecimal unit tests for {@link LatePenaltyPolicyCalculator}. */
class LatePenaltyPolicyCalculatorTest {

    private static final LocalDate DUE = LocalDate.of(2026, 10, 1);

    @Test
    void disabledPolicyLeavesScoreUnchanged() {
        LatePenaltyPolicy off = new LatePenaltyPolicy(
                1L, false, new BigDecimal("10.00"), new BigDecimal("50.00"), 0, null);
        LatePenaltyOutcome out = LatePenaltyPolicyCalculator.applyLatePenalty(
                new BigDecimal("18.00"), new BigDecimal("20.00"), DUE, DUE.plusDays(4), off);

        assertThat(out.effectiveLateDays()).isZero();
        assertThat(out.penaltyPctApplied()).isEqualByComparingTo("0.00");
        assertThat(out.adjustedScore()).isEqualByComparingTo("18.00");
    }

    @Test
    void onTimeAndWithinGracePeriodReceiveZeroPenalty() {
        LatePenaltyPolicy policy = new LatePenaltyPolicy(
                1L, true, new BigDecimal("10.00"), new BigDecimal("50.00"), 2, null);

        LatePenaltyOutcome onTime = LatePenaltyPolicyCalculator.applyLatePenalty(
                new BigDecimal("20.00"), new BigDecimal("20.00"), DUE, DUE, policy);
        assertThat(onTime.adjustedScore()).isEqualByComparingTo("20.00");

        LatePenaltyOutcome withinGrace = LatePenaltyPolicyCalculator.applyLatePenalty(
                new BigDecimal("20.00"), new BigDecimal("20.00"), DUE, DUE.plusDays(2), policy);
        assertThat(withinGrace.effectiveLateDays()).isZero();
        assertThat(withinGrace.penaltyPctApplied()).isEqualByComparingTo("0.00");
        assertThat(withinGrace.adjustedScore()).isEqualByComparingTo("20.00");

        LatePenaltyOutcome oneDayPastGrace = LatePenaltyPolicyCalculator.applyLatePenalty(
                new BigDecimal("20.00"), new BigDecimal("20.00"), DUE, DUE.plusDays(3), policy);
        assertThat(oneDayPastGrace.effectiveLateDays()).isEqualTo(1);
        assertThat(oneDayPastGrace.penaltyPctApplied()).isEqualByComparingTo("10.00");
        assertThat(oneDayPastGrace.adjustedScore()).isEqualByComparingTo("18.00");
    }

    @Test
    void penaltyIsCappedAtMaxPenaltyAndClampedAtZero() {
        LatePenaltyPolicy policy = new LatePenaltyPolicy(
                1L, true, new BigDecimal("15.00"), new BigDecimal("40.00"), 0, new BigDecimal("50.00"));

        // 5 days * 15% = 75%, capped at 40% of 20 pts = 8.00 deduction -> 20 - 8 = 12.00
        LatePenaltyOutcome capped = LatePenaltyPolicyCalculator.applyLatePenalty(
                new BigDecimal("20.00"), new BigDecimal("20.00"), DUE, DUE.plusDays(5), policy);
        assertThat(capped.effectiveLateDays()).isEqualTo(5);
        assertThat(capped.penaltyPctApplied()).isEqualByComparingTo("40.00");
        assertThat(capped.adjustedScore()).isEqualByComparingTo("12.00");

        // Low raw score clamps at 0.00 (never negative)
        LatePenaltyOutcome clamped = LatePenaltyPolicyCalculator.applyLatePenalty(
                new BigDecimal("5.00"), new BigDecimal("20.00"), DUE, DUE.plusDays(5), policy);
        assertThat(clamped.adjustedScore()).isEqualByComparingTo("0.00");

        // Missing floor helper
        BigDecimal floorPts = LatePenaltyPolicyCalculator.effectiveMissingFloorPoints(new BigDecimal("20.00"), policy);
        assertThat(floorPts).isEqualByComparingTo("10.00");
    }

    @Test
    void exactBigDecimalHalfUpRoundingOnFractionalPoints() {
        LatePenaltyPolicy policy = new LatePenaltyPolicy(
                1L, true, new BigDecimal("7.50"), new BigDecimal("50.00"), 0, null);
        // 33.33 * 7.50 / 100 = 2.49975 -> 2.50 deduction; 30.00 - 2.50 = 27.50
        LatePenaltyOutcome out = LatePenaltyPolicyCalculator.applyLatePenalty(
                new BigDecimal("30.00"), new BigDecimal("33.33"), DUE, DUE.plusDays(1), policy);
        assertThat(out.penaltyPctApplied()).isEqualByComparingTo("7.50");
        assertThat(out.adjustedScore()).isEqualByComparingTo("27.50");
        assertThat(LatePenaltyPolicyCalculator.workedExample(policy)).contains("20-point assignment");
    }
}
