package org.hydrogen.migrate;

import java.math.BigDecimal;
import java.util.Objects;

/**
 * Limits on a student's enrollments within one school year, applied to what the student holds on any single
 * day: among open enrollments when the profile has a cutover date, among all of them otherwise. A same-day
 * handoff (one exit date equal to another's entry date) is not an overlap; see {@link CutoverMappingProfile}.
 * All arithmetic is {@link BigDecimal}.
 *
 * @param maxTotalOpen        the most total FTE a student's open enrollments may add up to (default 1.00)
 * @param maxNonpublicShared  the most FTE a student's open nonpublic shared-time enrollments may add up to
 *                            (default 0.75)
 * @param maxOpenPrimary      how many open primary enrollments a student may have (default 1)
 */
public record FteRules(BigDecimal maxTotalOpen, BigDecimal maxNonpublicShared, int maxOpenPrimary) {

    public static final FteRules DEFAULT = new FteRules(new BigDecimal("1.00"), new BigDecimal("0.75"), 1);

    public FteRules {
        Objects.requireNonNull(maxTotalOpen, "maxTotalOpen");
        Objects.requireNonNull(maxNonpublicShared, "maxNonpublicShared");
        if (maxTotalOpen.signum() <= 0 || maxNonpublicShared.signum() <= 0 || maxOpenPrimary < 1) {
            throw new IllegalArgumentException("FTE limits must be positive");
        }
    }
}
