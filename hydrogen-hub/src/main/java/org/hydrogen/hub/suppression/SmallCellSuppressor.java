package org.hydrogen.hub.suppression;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * FERPA / Michigan CEPI small-cell disclosure avoidance engine.
 *
 * <ul>
 *   <li><strong>Primary suppression:</strong> any count {@code 0 < count < threshold} (default and
 *       minimum {@code 10}) is withheld with {@code count = null} and label {@code "<10"}.
 *   <li><strong>Complementary (secondary) suppression:</strong> across a subgroup breakdown summing
 *       to a total, if exactly one subgroup is primarily suppressed, the next-smallest non-zero
 *       subgroup is also suppressed so subtraction from the total cannot recover the hidden count.
 *   <li><strong>Rate protection:</strong> rates with {@code denominator < threshold}, {@code 0 <
 *       numerator < threshold}, or {@code 0 < (denominator - numerator) < threshold} are withheld.
 * </ul>
 */
public final class SmallCellSuppressor {

    public static final int DEFAULT_THRESHOLD = 10;
    public static final int MINIMUM_THRESHOLD = 10;
    private static final int MAX_BASIS_POINTS = 10_000;

    private final int threshold;

    public SmallCellSuppressor() {
        this(DEFAULT_THRESHOLD);
    }

    public SmallCellSuppressor(int threshold) {
        if (threshold < MINIMUM_THRESHOLD) {
            throw new IllegalArgumentException(
                    "Small-cell suppression threshold must be at least "
                            + MINIMUM_THRESHOLD
                            + ", but was "
                            + threshold);
        }
        this.threshold = threshold;
    }

    public int threshold() {
        return threshold;
    }

    /** Applies primary suppression to a non-negative count. */
    public SuppressedCount suppressCount(int count) {
        if (count < 0) {
            throw new IllegalArgumentException("Count must be non-negative, but was " + count);
        }
        if (count > 0 && count < threshold) {
            return SuppressedCount.primary(threshold);
        }
        return SuppressedCount.visible(count);
    }

    /**
     * Defense-in-depth count suppression on the read path: honors a stored suppression flag or null
     * count, and still suppresses raw counts {@code 0 < count < threshold} if stored unsuppressed.
     */
    public SuppressedCount suppressCount(Integer count, boolean alreadySuppressed) {
        if (alreadySuppressed || count == null) {
            return SuppressedCount.primary(threshold);
        }
        return suppressCount(count.intValue());
    }

    /**
     * Applies primary and complementary (secondary) suppression across a breakdown of subgroups
     * summing to a total, preserving insertion order.
     */
    public Map<String, SuppressedCount> suppressBreakdown(Map<String, Integer> subgroupCounts) {
        return suppressBreakdown(subgroupCounts, Set.of());
    }

    /**
     * Applies primary and complementary (secondary) suppression across a breakdown of subgroups
     * summing to a total, preserving insertion order. Any key in {@code preSuppressedKeys} is treated
     * as already primarily suppressed so complementary suppression still protects it against
     * subtraction from the total.
     */
    public Map<String, SuppressedCount> suppressBreakdown(
            Map<String, Integer> subgroupCounts, Set<String> preSuppressedKeys) {
        Objects.requireNonNull(subgroupCounts, "subgroupCounts");
        Objects.requireNonNull(preSuppressedKeys, "preSuppressedKeys");

        Map<String, SuppressedCount> result = new LinkedHashMap<>(subgroupCounts.size() + preSuppressedKeys.size());
        int primarySuppressedCount = 0;
        String complementaryTargetKey = null;
        int complementaryTargetCount = Integer.MAX_VALUE;

        for (Map.Entry<String, Integer> entry : subgroupCounts.entrySet()) {
            String key = entry.getKey();
            Integer raw = entry.getValue();
            if (key == null || key.isBlank()) {
                throw new IllegalArgumentException("Subgroup key must not be null or blank");
            }
            if (preSuppressedKeys.contains(key)) {
                result.put(key, SuppressedCount.primary(threshold));
                primarySuppressedCount++;
                continue;
            }
            if (raw == null || raw < 0) {
                throw new IllegalArgumentException(
                        "Subgroup count for '" + key + "' must be a non-negative integer, but was " + raw);
            }

            SuppressedCount cell = suppressCount(raw.intValue());
            result.put(key, cell);
            if (cell.suppressed()) {
                primarySuppressedCount++;
            } else if (raw > 0 && raw < complementaryTargetCount) {
                complementaryTargetCount = raw;
                complementaryTargetKey = key;
            }
        }

        for (String key : preSuppressedKeys) {
            if (key == null || key.isBlank()) {
                throw new IllegalArgumentException("Subgroup key must not be null or blank");
            }
            if (!result.containsKey(key)) {
                result.put(key, SuppressedCount.primary(threshold));
                primarySuppressedCount++;
            }
        }

        if (primarySuppressedCount == 1 && complementaryTargetKey != null) {
            result.put(complementaryTargetKey, SuppressedCount.complementary());
        }

        return Collections.unmodifiableMap(result);
    }

    /** Applies small-cell suppression to a rate expressed as {@code numerator / denominator}. */
    public SuppressedRate suppressRate(int numerator, int denominator) {
        if (numerator < 0 || denominator < 0) {
            throw new IllegalArgumentException(
                    "Numerator and denominator must be non-negative: " + numerator + "/" + denominator);
        }
        if (numerator > denominator) {
            throw new IllegalArgumentException(
                    "Numerator must not exceed denominator: " + numerator + "/" + denominator);
        }
        if (denominator < threshold) {
            return SuppressedRate.suppressed(threshold, SuppressionReason.RATE_SMALL_DENOMINATOR);
        }
        if (numerator > 0 && numerator < threshold) {
            return SuppressedRate.suppressed(threshold, SuppressionReason.RATE_SMALL_NUMERATOR);
        }
        int complement = denominator - numerator;
        if (complement > 0 && complement < threshold) {
            return SuppressedRate.suppressed(threshold, SuppressionReason.RATE_SMALL_COMPLEMENT);
        }
        int rateBps = BigDecimal.valueOf(numerator)
                .multiply(BigDecimal.valueOf(MAX_BASIS_POINTS))
                .divide(BigDecimal.valueOf(denominator), 0, RoundingMode.HALF_UP)
                .intValueExact();
        return SuppressedRate.visible(numerator, denominator, rateBps);
    }

    /** Defense-in-depth rate suppression for nullable stored numerator/denominator rows. */
    public SuppressedRate suppressRate(Integer numerator, Integer denominator, boolean alreadySuppressed) {
        if (alreadySuppressed || numerator == null || denominator == null) {
            return SuppressedRate.suppressed(threshold, SuppressionReason.PRIMARY);
        }
        return suppressRate(numerator.intValue(), denominator.intValue());
    }

    /**
     * Defense-in-depth suppression for pre-aggregated basis-point rates ({@code 0..10000}). When
     * {@code protectTraitComplement} is {@code true} (student-trait rates such as graduation), checks
     * the implied numerator and complement against the threshold as well.
     */
    public SuppressedRate suppressStoredRateBps(
            Integer rateBps, Integer denominator, boolean protectTraitComplement) {
        if (rateBps != null && (rateBps < 0 || rateBps > MAX_BASIS_POINTS)) {
            throw new IllegalArgumentException(
                    "Rate in basis points must be within 0..10000, but was " + rateBps);
        }
        if (denominator != null && denominator < 0) {
            throw new IllegalArgumentException(
                    "Denominator must be non-negative, but was " + denominator);
        }
        if (denominator == null || denominator < threshold) {
            return SuppressedRate.suppressed(threshold, SuppressionReason.RATE_SMALL_DENOMINATOR);
        }
        if (rateBps == null) {
            return SuppressedRate.notReported();
        }
        if (protectTraitComplement) {
            int impliedNumerator = BigDecimal.valueOf(rateBps)
                    .multiply(BigDecimal.valueOf(denominator))
                    .divide(BigDecimal.valueOf(MAX_BASIS_POINTS), 0, RoundingMode.HALF_UP)
                    .intValueExact();
            if (impliedNumerator > 0 && impliedNumerator < threshold) {
                return SuppressedRate.suppressed(threshold, SuppressionReason.RATE_SMALL_NUMERATOR);
            }
            int impliedComplement = denominator - impliedNumerator;
            if (impliedComplement > 0 && impliedComplement < threshold) {
                return SuppressedRate.suppressed(threshold, SuppressionReason.RATE_SMALL_COMPLEMENT);
            }
        }
        return SuppressedRate.visible(null, denominator, rateBps);
    }
}
