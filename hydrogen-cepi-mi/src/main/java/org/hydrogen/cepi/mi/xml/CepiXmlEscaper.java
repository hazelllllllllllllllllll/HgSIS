package org.hydrogen.cepi.mi.xml;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Objects;

/**
 * Strict XML 1.0 character filter, entity escaper, and exact {@link BigDecimal} formatter for CEPI XML output.
 *
 * <p>Control characters illegal in XML 1.0 ({@code 0x00-0x08}, {@code 0x0B}, {@code 0x0C}, {@code 0x0E-0x1F},
 * unpaired surrogates, {@code 0xFFFE}, {@code 0xFFFF}) are stripped before escaping {@code &}, {@code <},
 * {@code >}, {@code "}, and {@code '}.
 */
public final class CepiXmlEscaper {

    private CepiXmlEscaper() {}

    /** Strips XML 1.0 illegal control characters and escapes all 5 XML special characters. Null yields {@code ""}. */
    public static String escape(String input) {
        if (input == null || input.isEmpty()) {
            return "";
        }
        StringBuilder out = new StringBuilder(input.length() + 16);
        int i = 0;
        while (i < input.length()) {
            int cp = input.codePointAt(i);
            i += Character.charCount(cp);
            if (!isValidXml10CodePoint(cp)) {
                continue;
            }
            switch (cp) {
                case '&' -> out.append("&amp;");
                case '<' -> out.append("&lt;");
                case '>' -> out.append("&gt;");
                case '"' -> out.append("&quot;");
                case '\'' -> out.append("&apos;");
                default -> out.appendCodePoint(cp);
            }
        }
        return out.toString();
    }

    /** Strips XML 1.0 illegal control characters without entity escaping. */
    public static String stripIllegalXml10Chars(String input) {
        if (input == null || input.isEmpty()) {
            return "";
        }
        StringBuilder out = new StringBuilder(input.length());
        int i = 0;
        while (i < input.length()) {
            int cp = input.codePointAt(i);
            i += Character.charCount(cp);
            if (isValidXml10CodePoint(cp)) {
                out.appendCodePoint(cp);
            }
        }
        return out.toString();
    }

    /**
     * Formats an exact {@link BigDecimal} in plain notation (never scientific notation) with at least
     * {@code minScale} fractional digits and without rounding away any significant digits.
     */
    public static String formatDecimal(BigDecimal value, int minScale) {
        Objects.requireNonNull(value, "value");
        if (minScale < 0) {
            throw new IllegalArgumentException("minScale must be >= 0");
        }
        BigDecimal stripped = value.stripTrailingZeros();
        int significantScale = Math.max(0, stripped.scale());
        int targetScale = Math.max(minScale, significantScale);
        return value.setScale(targetScale, RoundingMode.UNNECESSARY).toPlainString();
    }

    private static boolean isValidXml10CodePoint(int cp) {
        return cp == 0x09
                || cp == 0x0A
                || cp == 0x0D
                || (cp >= 0x20 && cp <= 0xD7FF)
                || (cp >= 0xE000 && cp <= 0xFFFD)
                || (cp >= 0x10000 && cp <= 0x10FFFF);
    }
}
