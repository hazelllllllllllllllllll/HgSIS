package org.hydrogen.spi;

import java.math.BigDecimal;
import org.hydrogen.spi.grading.GradeBand;

/**
 * Hook for a district's weighted-GPA scale. Given the grading-scale band a mark resolved to and the course's
 * weight tier ({@code standard}, {@code honors}, {@code ap_ib}, {@code dual_enrollment}, or a district tier),
 * returns the weighted quality points for one credit. Unweighted points always come from the band itself.
 *
 * <p>Implementations must be pure and deterministic and return an exact {@link BigDecimal} (never a double).
 */
@FunctionalInterface
public interface GpaWeightingPolicy extends SpiComponent {

    BigDecimal weightedPoints(GradeBand band, String weightTier);
}
