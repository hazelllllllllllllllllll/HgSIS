package org.hydrogen.spi;

import java.util.Locale;
import java.util.Objects;

/**
 * Identity of a state compliance pack: {@code (stateCode, schoolYearStart)}. Packs for different school years
 * of the same state coexist side by side in one JVM, so a historical audit or re-submission for 2025-26 keeps
 * running against exactly the 2025-26 statutory rules.
 *
 * @param stateCode       upper-case postal code, e.g. {@code MI}
 * @param schoolYearStart the calendar year the school year starts in, e.g. {@code 2026} for 2026-27
 */
public record PackKey(String stateCode, int schoolYearStart) {

    public PackKey {
        Objects.requireNonNull(stateCode, "stateCode");
        stateCode = stateCode.strip().toUpperCase(Locale.ROOT);
        if (stateCode.isEmpty()) {
            throw new IllegalArgumentException("stateCode must not be blank");
        }
        if (schoolYearStart < 1900 || schoolYearStart > 2200) {
            throw new IllegalArgumentException("schoolYearStart out of range: " + schoolYearStart);
        }
    }

    @Override
    public String toString() {
        return stateCode + "-" + schoolYearStart;
    }
}
