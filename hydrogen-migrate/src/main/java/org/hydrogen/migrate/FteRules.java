package org.hydrogen.migrate;

import java.math.BigDecimal;
import java.util.Objects;

/**
 * Limits on what a student holds at any single moment of a school year, checked over every enrollment row of
 * that year whatever the profile's cutover date. A same-day handoff (one exit date equal to another's entry date)
 * is not an overlap; identical ranges always are. See {@link CutoverMappingProfile}. All arithmetic is
 * {@link BigDecimal}.
 *
 * @param maxTotalOpen        the most total FTE a student may hold at one moment (default 1.00); "open" in the
 *                            name means held at the same moment, not the cutover's open status
 * @param maxNonpublicShared  the most nonpublic shared-time FTE a student may hold at one moment (default 0.75)
 * @param maxOpenPrimary      how many primary enrollments a student may hold at one moment (default 1)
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
