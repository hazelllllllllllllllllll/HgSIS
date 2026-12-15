package org.hydrogen.domain.grading.gradebook;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import org.hydrogen.domain.grading.gradebook.GradebookPowerToolsModels.LatePenaltyOutcome;
import org.hydrogen.domain.grading.gradebook.GradebookPowerToolsModels.LatePenaltyPolicy;

/**
 * Pure-JVM exact {@link BigDecimal} late-penalty calculation helper (additive to {@link GradebookCalculator},
 * leaving existing grade calculation behavior 100% unchanged).
 *
 * <p>Contains zero {@code double} or {@code float} arithmetic.
 */
public final class LatePenaltyPolicyCalculator {

    private static final BigDecimal ZERO = new BigDecimal("0.00");
    private static final BigDecimal HUNDRED = new BigDecimal("100.00");

    private LatePenaltyPolicyCalculator() {}

    /**
     * Applies a section's {@link LatePenaltyPolicy} to a submitted score using exact {@link BigDecimal} math.
     *
     * <p>Deduction is computed as a percentage of {@code pointsPossible}:
     * {@code deduction = pointsPossible * min(maxPenaltyPct, 100, penaltyPctPerDay * max(0, daysLate - graceDays)) / 100},
     * clamped so {@code adjustedScore >= 0.00}.
     */
    public static LatePenaltyOutcome applyLatePenalty(
            BigDecimal rawScore,
            BigDecimal pointsPossible,
            LocalDate dueDate,
            LocalDate submittedDate,
            LatePenaltyPolicy policy) {
        if (rawScore == null) {
            return new LatePenaltyOutcome(null, 0, ZERO, null);
        }
        BigDecimal scaledRaw = rawScore.setScale(2, RoundingMode.HALF_UP);
        if (policy == null
                || !policy.enabled()
                || pointsPossible == null
                || pointsPossible.signum() <= 0
                || dueDate == null
                || submittedDate == null
                || !submittedDate.isAfter(dueDate)) {
            return new LatePenaltyOutcome(scaledRaw, 0, ZERO, scaledRaw);
        }

        long calendarDaysLate = ChronoUnit.DAYS.between(dueDate, submittedDate);
        int grace = Math.max(0, policy.graceDays());
        long effectiveLong = Math.max(0L, calendarDaysLate - grace);
        int effectiveDays = effectiveLong > Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) effectiveLong;
        if (effectiveDays <= 0) {
            return new LatePenaltyOutcome(scaledRaw, 0, ZERO, scaledRaw);
        }

        BigDecimal perDay = policy.penaltyPctPerDay() == null ? ZERO : policy.penaltyPctPerDay();
        BigDecimal maxCap = policy.maxPenaltyPct() == null ? HUNDRED : policy.maxPenaltyPct();
        BigDecimal rawPenaltyPct = perDay.multiply(BigDecimal.valueOf(effectiveDays));
        BigDecimal cappedPenaltyPct = rawPenaltyPct.min(maxCap).min(HUNDRED).max(ZERO).setScale(2, RoundingMode.HALF_UP);

        if (cappedPenaltyPct.signum() <= 0) {
            return new LatePenaltyOutcome(scaledRaw, effectiveDays, ZERO, scaledRaw);
        }

        BigDecimal deduction = pointsPossible
                .multiply(cappedPenaltyPct)
                .divide(HUNDRED, 2, RoundingMode.HALF_UP);
        BigDecimal adjusted = scaledRaw.subtract(deduction).max(ZERO).setScale(2, RoundingMode.HALF_UP);
        return new LatePenaltyOutcome(scaledRaw, effectiveDays, cappedPenaltyPct, adjusted);
    }

    /**
     * Computes the exact point floor for missing/late floor display when {@code missingFloorPct} is configured,
     * or {@code null} when no floor is set.
     */
    public static BigDecimal effectiveMissingFloorPoints(BigDecimal pointsPossible, LatePenaltyPolicy policy) {
        if (policy == null || policy.missingFloorPct() == null || pointsPossible == null || pointsPossible.signum() <= 0) {
            return null;
        }
        BigDecimal floorPct = policy.missingFloorPct().max(ZERO).min(HUNDRED);
        return pointsPossible.multiply(floorPct).divide(HUNDRED, 2, RoundingMode.HALF_UP);
    }

    /** Plain-language worked example for a 20-point assignment under the given policy. */
    public static String workedExample(LatePenaltyPolicy policy) {
        if (policy == null || !policy.enabled()) {
            return "Automatic late penalty is off. Full earned scores are kept unless edited manually.";
        }
        BigDecimal samplePossible = new BigDecimal("20.00");
        LocalDate due = LocalDate.of(2026, 10, 1);
        int sampleDaysLate = Math.max(2, policy.graceDays() + 2);
        LatePenaltyOutcome twoDays = applyLatePenalty(
                samplePossible, samplePossible, due, due.plusDays(sampleDaysLate), policy);
        LatePenaltyOutcome capped = applyLatePenalty(
                samplePossible, samplePossible, due, due.plusDays(policy.graceDays() + 30), policy);

        StringBuilder sb = new StringBuilder();
        sb.append("A 20-point assignment turned in ").append(sampleDaysLate).append(" days late ");
        if (policy.graceDays() > 0) {
            sb.append("(after ").append(policy.graceDays())
                    .append(policy.graceDays() == 1 ? " grace day" : " grace days").append(") ");
        }
        sb.append("receives a ").append(GradebookCalculator.formatCompact(twoDays.penaltyPctApplied()))
                .append("% deduction (").append(GradebookCalculator.formatCompact(twoDays.adjustedScore()))
                .append(" / 20), capped at ")
                .append(GradebookCalculator.formatCompact(capped.penaltyPctApplied()))
                .append("% (").append(GradebookCalculator.formatCompact(capped.adjustedScore())).append(" / 20).");
        BigDecimal floorPts = effectiveMissingFloorPoints(samplePossible, policy);
        if (floorPts != null) {
            sb.append(" Missing-work reference floor: ")
                    .append(GradebookCalculator.formatCompact(policy.missingFloorPct()))
                    .append("% (").append(GradebookCalculator.formatCompact(floorPts)).append(" / 20).");
        }
        return sb.toString();
    }
}
