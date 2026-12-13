package org.hydrogen.state.mi.grading;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.List;
import org.hydrogen.spi.grading.TranscriptEntry;

/**
 * Exact 3-decimal ROUND_HALF_UP unweighted and weighted cumulative GPA plus credit totals, over a student's
 * high-school transcript rows. Port of {@code Grading::GpaCalculator} (l24-sis).
 */
public final class GpaCalculator {

    private static final BigDecimal ZERO_CREDITS = new BigDecimal("0.00");
    private static final BigDecimal ZERO_POINTS = new BigDecimal("0.000");

    private GpaCalculator() {}

    /** GPAs are {@code null} when no row contributes GPA credit. */
    public record GpaSummary(BigDecimal unweightedGpa, BigDecimal weightedGpa, BigDecimal creditsAttempted,
                             BigDecimal creditsEarned, int entryCount) {}

    public static GpaSummary summarize(List<TranscriptEntry> entries) {
        BigDecimal attempted = ZERO_CREDITS;
        BigDecimal earned = ZERO_CREDITS;
        BigDecimal gpaCredits = ZERO_CREDITS;
        BigDecimal unweightedQuality = ZERO_POINTS;
        BigDecimal weightedQuality = ZERO_POINTS;
        int count = 0;

        for (TranscriptEntry entry : entries) {
            if (!entry.highSchoolCredit()) {
                continue;
            }
            count++;
            attempted = attempted.add(entry.creditsAttempted());
            if (!entry.retakeExcludedFromCredit()) {
                earned = earned.add(entry.creditsEarned());
            }
            if (entry.countsInGpa() && !entry.retakeExcludedFromGpa() && entry.gpaCredits().signum() > 0) {
                BigDecimal gc = entry.gpaCredits();
                gpaCredits = gpaCredits.add(gc);
                unweightedQuality = unweightedQuality.add(entry.gpaPoints().multiply(gc));
                weightedQuality = weightedQuality.add(entry.weightedGpaPoints().multiply(gc));
            }
        }

        BigDecimal unweighted = null;
        BigDecimal weighted = null;
        if (gpaCredits.signum() > 0) {
            unweighted = unweightedQuality.divide(gpaCredits, 3, RoundingMode.HALF_UP);
            weighted = weightedQuality.divide(gpaCredits, 3, RoundingMode.HALF_UP);
        }
        return new GpaSummary(unweighted, weighted, attempted.setScale(2, RoundingMode.HALF_UP),
                earned.setScale(2, RoundingMode.HALF_UP), count);
    }
}
