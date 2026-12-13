package org.hydrogen.state.mi.grading;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.util.List;
import org.hydrogen.spi.GpaWeightingPolicy;
import org.hydrogen.spi.grading.GradeBand;
import org.hydrogen.spi.grading.TranscriptEntry;

/**
 * Builds a transcript row from a mark the way the oracle's posting helper does: credits are earned in full when the
 * mark earns credit, and the row carries its full attempted credits as GPA weight when the mark counts in GPA.
 */
public final class TranscriptEntryFactory {

    private static final BigDecimal ZERO_CREDITS = new BigDecimal("0.00");

    private TranscriptEntryFactory() {}

    public static TranscriptEntry fromMark(long id, String courseCode, String courseTitle, String mark,
                                           String weightTier, boolean highSchoolCredit, String mmcRequirementArea,
                                           BigDecimal creditsAttempted, Instant recordedAt, List<GradeBand> scale,
                                           GpaWeightingPolicy weighting) {
        MarkResolver.ResolvedMark resolved = MarkResolver.resolve(mark, weightTier, "completed", scale, weighting);
        BigDecimal attempted = creditsAttempted.setScale(2, RoundingMode.HALF_UP);
        return new TranscriptEntry(id, courseCode, courseTitle, resolved.mark(),
                weightTier == null || weightTier.isBlank() ? "standard" : weightTier.strip(),
                highSchoolCredit, mmcRequirementArea, attempted,
                resolved.earnsCredit() ? attempted : ZERO_CREDITS,
                resolved.countsInGpa(),
                resolved.countsInGpa() ? attempted : ZERO_CREDITS,
                resolved.gpaPoints(), resolved.weightedGpaPoints(), false, false, recordedAt);
    }
}
