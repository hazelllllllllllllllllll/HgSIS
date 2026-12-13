package org.hydrogen.state.mi.grading;

import java.math.BigDecimal;
import org.hydrogen.spi.GpaWeightingPolicy;
import org.hydrogen.spi.grading.GradeBand;

/**
 * The oracle's weighting: {@code honors} uses the band's honors points, {@code ap_ib} and {@code dual_enrollment}
 * use its AP points, every other (or blank) tier uses the unweighted points.
 */
public final class DefaultGpaWeightingPolicy implements GpaWeightingPolicy {

    @Override
    public BigDecimal weightedPoints(GradeBand band, String weightTier) {
        String tier = weightTier == null ? "" : weightTier.strip();
        return switch (tier) {
            case "honors" -> band.honorsGpaPoints();
            case "ap_ib", "dual_enrollment" -> band.apGpaPoints();
            default -> band.gpaPoints();
        };
    }
}
