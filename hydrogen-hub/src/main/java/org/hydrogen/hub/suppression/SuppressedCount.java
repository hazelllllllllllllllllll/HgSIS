package org.hydrogen.hub.suppression;

import java.util.Objects;

/**
 * Result of applying small-cell suppression to a count. When {@link #suppressed()} is {@code true},
 * {@link #count()} is always {@code null} so raw small counts cannot serialize to JSON or HTML.
 */
public record SuppressedCount(
        boolean suppressed, Integer count, String displayLabel, SuppressionReason reason) {

    public SuppressedCount {
        Objects.requireNonNull(displayLabel, "displayLabel");
        Objects.requireNonNull(reason, "reason");
        if (suppressed && count != null) {
            throw new IllegalArgumentException("Suppressed count must not expose a raw numeric count");
        }
        if (!suppressed && reason != SuppressionReason.NOT_REPORTED && count == null) {
            throw new IllegalArgumentException("Unsuppressed count must carry a numeric count");
        }
    }

    public static SuppressedCount visible(int count) {
        return new SuppressedCount(false, count, Integer.toString(count), SuppressionReason.NONE);
    }

    public static SuppressedCount notReported() {
        return new SuppressedCount(false, null, "Not reported", SuppressionReason.NOT_REPORTED);
    }

    public static SuppressedCount primary(int threshold) {
        return new SuppressedCount(true, null, "<" + threshold, SuppressionReason.PRIMARY);
    }

    public static SuppressedCount complementary() {
        return new SuppressedCount(true, null, "Suppressed", SuppressionReason.COMPLEMENTARY);
    }
}
