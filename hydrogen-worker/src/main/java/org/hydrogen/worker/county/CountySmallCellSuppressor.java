package org.hydrogen.worker.county;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * District-side FERPA / Michigan CEPI small-cell disclosure avoidance engine, mirroring
 * {@code org.hydrogen.hub.suppression.SmallCellSuppressor} so small cells ({@code 0 < n < 10}) are suppressed
 * BEFORE any aggregate snapshot payload ever leaves the district boundary.
 */
public final class CountySmallCellSuppressor {

    public static final int DEFAULT_THRESHOLD = 10;
    public static final int MINIMUM_THRESHOLD = 10;
    private static final int MAX_BASIS_POINTS = 10_000;

    public record SuppressedCount(boolean suppressed, Integer count) {
        public static SuppressedCount visible(int count) {
            return new SuppressedCount(false, count);
        }

        public static SuppressedCount hidden() {
            return new SuppressedCount(true, null);
        }
    }

    public record SuppressedRate(boolean suppressed, Integer rateBps) {
        public static SuppressedRate visible(int rateBps) {
            return new SuppressedRate(false, rateBps);
        }

        public static SuppressedRate hidden() {
            return new SuppressedRate(true, null);
        }

        public static SuppressedRate notReported() {
            return new SuppressedRate(false, null);
        }
    }

    private final int threshold;

    public CountySmallCellSuppressor() {
        this(DEFAULT_THRESHOLD);
    }

    public CountySmallCellSuppressor(int threshold) {
        if (threshold < MINIMUM_THRESHOLD) {
            throw new IllegalArgumentException(
                    "Small-cell suppression threshold must be at least " + MINIMUM_THRESHOLD + ", got " + threshold);
        }
        this.threshold = threshold;
    }

    public int threshold() {
        return threshold;
    }

    /** Primary suppression for a non-negative count: {@code 0 < count < threshold} becomes suppressed ({@code null}). */
    public SuppressedCount suppressCount(int count) {
        if (count < 0) {
            throw new IllegalArgumentException("Count must be non-negative: " + count);
        }
        if (count > 0 && count < threshold) {
            return SuppressedCount.hidden();
        }
        return SuppressedCount.visible(count);
    }

    /**
     * Suppresses a rate {@code numerator / denominator} (expressed in basis points {@code 0..10000}).
     *
     * <p>Withheld whenever {@code denominator < threshold}, {@code 0 < numerator < threshold}, or (when
     * {@code protectTraitComplement} is {@code true}, e.g. graduation or chronic absenteeism)
     * {@code 0 < (denominator - numerator) < threshold}.
     */
    public SuppressedRate suppressRate(int numerator, int denominator, boolean protectTraitComplement) {
        if (numerator < 0 || denominator < 0 || numerator > denominator) {
            throw new IllegalArgumentException("Invalid rate fraction: " + numerator + "/" + denominator);
        }
        if (denominator == 0) {
            return SuppressedRate.notReported();
        }
        if (denominator < threshold) {
            return SuppressedRate.hidden();
        }
        if (numerator > 0 && numerator < threshold) {
            return SuppressedRate.hidden();
        }
        if (protectTraitComplement) {
            int complement = denominator - numerator;
            if (complement > 0 && complement < threshold) {
                return SuppressedRate.hidden();
            }
        }
        int bps = BigDecimal.valueOf(numerator)
                .multiply(BigDecimal.valueOf(MAX_BASIS_POINTS))
                .divide(BigDecimal.valueOf(denominator), 0, RoundingMode.HALF_UP)
                .intValueExact();
        return SuppressedRate.visible(bps);
    }

    /**
     * Suppresses a weighted/continuous basis-point rate (such as daily attendance rate computed from instructional
     * minutes) against a student denominator count ({@code denominator < threshold} withholds the rate).
     */
    public SuppressedRate suppressContinuousRateBps(Integer rateBps, int studentDenominator) {
        if (studentDenominator == 0 || rateBps == null) {
            return SuppressedRate.notReported();
        }
        if (rateBps < 0 || rateBps > MAX_BASIS_POINTS) {
            throw new IllegalArgumentException("Rate bps must be in 0..10000: " + rateBps);
        }
        if (studentDenominator < threshold) {
            return SuppressedRate.hidden();
        }
        return SuppressedRate.visible(rateBps);
    }

    /**
     * Applies primary AND complementary (secondary) suppression across a breakdown of subgroup counts summing to a
     * total, so subtraction from the total can never recover a small suppressed subgroup.
     *
     * <p>After primary suppression ({@code 0 < n < threshold}), the next-smallest still-visible non-zero cell keeps
     * being suppressed until the SUM of everything suppressed is at least {@code threshold}. Suppressing a single
     * extra cell is not enough: 3 + 4 suppressed with the published total gives {@code total - visible = 7 < 10},
     * which would disclose a combined small cell, so a third cell is hidden as well.
     */
    public Map<String, SuppressedCount> suppressBreakdown(Map<String, Integer> subgroupCounts) {
        Objects.requireNonNull(subgroupCounts, "subgroupCounts");
        Map<String, SuppressedCount> out = new LinkedHashMap<>(subgroupCounts.size());
        long suppressedSum = 0;

        for (Map.Entry<String, Integer> entry : subgroupCounts.entrySet()) {
            String key = entry.getKey();
            Integer raw = entry.getValue();
            if (key == null || key.isBlank() || raw == null || raw < 0) {
                throw new IllegalArgumentException("Invalid subgroup entry: " + key + "=" + raw);
            }
            SuppressedCount cell = suppressCount(raw);
            out.put(key, cell);
            if (cell.suppressed()) {
                suppressedSum += raw;
            }
        }

        while (suppressedSum > 0 && suppressedSum < threshold) {
            String smallestKey = null;
            int smallest = Integer.MAX_VALUE;
            for (Map.Entry<String, Integer> entry : subgroupCounts.entrySet()) {
                int raw = entry.getValue();
                if (!out.get(entry.getKey()).suppressed() && raw > 0 && raw < smallest) {
                    smallest = raw;
                    smallestKey = entry.getKey();
                }
            }
            if (smallestKey == null) {
                break; // nothing visible is left to hide
            }
            out.put(smallestKey, SuppressedCount.hidden());
            suppressedSum += smallest;
        }
        return Collections.unmodifiableMap(out);
    }
}
