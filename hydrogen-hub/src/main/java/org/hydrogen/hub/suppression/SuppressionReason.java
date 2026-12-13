package org.hydrogen.hub.suppression;

/**
 * Why a county aggregate cell was withheld under FERPA / Michigan CEPI small-cell disclosure rules.
 */
public enum SuppressionReason {
    NONE,
    NOT_REPORTED,
    PRIMARY,
    COMPLEMENTARY,
    RATE_SMALL_DENOMINATOR,
    RATE_SMALL_NUMERATOR,
    RATE_SMALL_COMPLEMENT
}
