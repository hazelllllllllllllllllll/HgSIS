package org.hydrogen.hub.suppression;

import java.util.Locale;
import java.util.Objects;

/**
 * Result of applying small-cell suppression to a rate (numerator/denominator or pre-aggregated basis
 * points). When {@link #suppressed()} is {@code true}, all numeric fields are {@code null}.
 */
public record SuppressedRate(
        boolean suppressed,
        Integer numerator,
        Integer denominator,
        Integer rateBps,
        String displayLabel,
        SuppressionReason reason) {

    public SuppressedRate {
        Objects.requireNonNull(displayLabel, "displayLabel");
        Objects.requireNonNull(reason, "reason");
        if (suppressed && (numerator != null || denominator != null || rateBps != null)) {
            throw new IllegalArgumentException("Suppressed rate must not expose raw numeric components");
        }
    }

    public static SuppressedRate visible(Integer numerator, Integer denominator, int rateBps) {
        return new SuppressedRate(
                false, numerator, denominator, rateBps, formatBps(rateBps), SuppressionReason.NONE);
    }

    public static SuppressedRate suppressed(int threshold, SuppressionReason reason) {
        return new SuppressedRate(true, null, null, null, "<" + threshold, reason);
    }

    public static SuppressedRate notReported() {
        return new SuppressedRate(false, null, null, null, "Not reported", SuppressionReason.NONE);
    }

    public static String formatBps(int rateBps) {
        return String.format(Locale.US, "%.1f%%", rateBps / 100.0);
    }
}
