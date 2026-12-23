package org.hydrogen.state.oh.emis;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Locale;

/**
 * Pure-JDK fixed-width ODEW EMIS flat-file formatting helpers.
 *
 * <p>Uses {@link BigDecimal} with {@link RoundingMode#HALF_UP} exclusively (zero {@code float} or {@code double})
 * and strips CR, LF, and all ISO control characters so a field value can never inject a record delimiter or shift
 * fixed-width column offsets.
 */
public final class EmisFlatFileFormatter {

    public static final String BLANK_DATE = "00000000";
    private static final DateTimeFormatter EMIS_DATE = DateTimeFormatter.BASIC_ISO_DATE;
    private static final BigDecimal HUNDRED = new BigDecimal("100");

    private EmisFlatFileFormatter() {}

    /**
     * Strips CR, LF, NUL, and all ISO control characters from a raw value; tabs become a single ASCII space.
     */
    public static String sanitize(String raw) {
        if (raw == null || raw.isEmpty()) {
            return "";
        }
        StringBuilder out = new StringBuilder(raw.length());
        for (int i = 0; i < raw.length(); i++) {
            char ch = raw.charAt(i);
            if (ch == '\t') {
                out.append(' ');
            } else if (ch >= 0x20 && ch != 0x7F && !Character.isISOControl(ch)) {
                out.append(ch);
            }
        }
        return out.toString();
    }

    /**
     * Sanitizes, truncates if longer than {@code width}, and right-pads with ASCII spaces to exact {@code width}.
     */
    public static String padRight(String raw, int width) {
        requireNonNegativeWidth(width);
        String clean = sanitize(raw);
        if (clean.length() >= width) {
            return clean.substring(0, width);
        }
        return clean + " ".repeat(width - clean.length());
    }

    /**
     * Sanitizes, uppercases in {@link Locale#ROOT}, truncates if needed, and right-pads with spaces.
     */
    public static String padRightUpper(String raw, int width) {
        return padRight(sanitize(raw).toUpperCase(Locale.ROOT), width);
    }

    /**
     * Sanitizes, truncates if longer than {@code width}, and left-pads with {@code padChar} to exact {@code width}.
     */
    public static String padLeft(String raw, int width, char padChar) {
        requireNonNegativeWidth(width);
        String clean = sanitize(raw);
        if (clean.length() >= width) {
            return clean.substring(0, width);
        }
        return String.valueOf(padChar).repeat(width - clean.length()) + clean;
    }

    /**
     * Left-pads a sanitized value with {@code '0'} to exact {@code width}.
     */
    public static String padLeftZero(String raw, int width) {
        return padLeft(raw, width, '0');
    }

    /**
     * Formats a non-negative integer as a zero-padded decimal string of exact {@code width}. Negative inputs format as
     * zero; values exceeding {@code 10^width - 1} are clamped to all {@code '9'}s.
     */
    public static String formatInt(int value, int width) {
        requireNonNegativeWidth(width);
        if (width == 0) {
            return "";
        }
        int clamped = Math.max(0, value);
        String digits = Integer.toString(clamped);
        if (digits.length() > width) {
            return "9".repeat(width);
        }
        return "0".repeat(width - digits.length()) + digits;
    }

    /**
     * Formats a {@link LocalDate} as {@code YYYYMMDD} (8 chars), or {@code "00000000"} when {@code null}.
     */
    public static String formatDate(LocalDate date) {
        return date == null ? BLANK_DATE : EMIS_DATE.format(date);
    }

    /**
     * Derives the 4-digit Ohio EMIS fiscal year ({@code YYYY}) from a school-year label (e.g. {@code "2026-2027"} ->
     * {@code "2027"}) or falls back to {@code fallbackDate} (July 1 marks the start of the next fiscal year).
     */
    public static String formatFiscalYear(String schoolYearLabel, LocalDate fallbackDate) {
        if (schoolYearLabel != null && !schoolYearLabel.isBlank()) {
            String trimmed = sanitize(schoolYearLabel).trim();
            int dash = trimmed.lastIndexOf('-');
            if (dash >= 0 && dash + 1 < trimmed.length()) {
                String tail = trimmed.substring(dash + 1).trim();
                if (tail.length() == 4 && isAllAsciiDigits(tail)) {
                    return tail;
                }
                if (tail.length() == 2 && isAllAsciiDigits(tail)) {
                    return "20" + tail;
                }
            }
            if (trimmed.length() == 4 && isAllAsciiDigits(trimmed)) {
                return trimmed;
            }
        }
        if (fallbackDate != null) {
            int fy = fallbackDate.getMonthValue() >= 7
                    ? fallbackDate.getYear() + 1
                    : fallbackDate.getYear();
            return formatInt(fy, 4);
        }
        return "0000";
    }

    /**
     * Formats a non-negative {@link BigDecimal} with an explicit decimal point at fixed {@code width} and
     * {@code scale}, zero-padded on the left (e.g., {@code width=6, scale=4} formats {@code 1.00} as
     * {@code "1.0000"}, {@code width=7, scale=2} formats {@code 150} as {@code "0150.00"}).
     */
    public static String formatDecimalFixed(BigDecimal value, int width, int scale) {
        requireNonNegativeWidth(width);
        if (scale < 0) {
            throw new IllegalArgumentException("Scale must not be negative");
        }
        BigDecimal safe = (value == null || value.signum() < 0) ? BigDecimal.ZERO : value;
        BigDecimal scaled = safe.setScale(scale, RoundingMode.HALF_UP);
        String text = scaled.toPlainString();
        if (text.length() > width) {
            int intChars = scale == 0 ? width : Math.max(0, width - scale - 1);
            if (scale == 0) {
                return "9".repeat(width);
            }
            return "9".repeat(intChars) + "." + "9".repeat(scale);
        }
        return "0".repeat(width - text.length()) + text;
    }

    /**
     * Formats an FTE fraction ({@code 0.00..1.00}) as a 3-digit ODEW percent-of-time integer ({@code "000".."100"})
     * using {@link BigDecimal} and {@link RoundingMode#HALF_UP}.
     */
    public static String formatPercentOfTime(BigDecimal fte) {
        if (fte == null || fte.signum() <= 0) {
            return "000";
        }
        BigDecimal bounded = fte.compareTo(BigDecimal.ONE) > 0 ? BigDecimal.ONE : fte;
        BigInteger pct = bounded.multiply(HUNDRED).setScale(0, RoundingMode.HALF_UP).toBigIntegerExact();
        return formatInt(pct.intValue(), 3);
    }

    /**
     * Formats a boolean as {@code "Y"} or {@code "N"}.
     */
    public static String formatFlag(boolean flag) {
        return flag ? "Y" : "N";
    }

    /**
     * Builds the shared 13-character ODEW EMIS record header prefix:
     * {@code recordType(2) + fiscalYear(4) + reportingPeriod(1) + districtIrn(6)}.
     */
    public static String formatRecordPrefix(
            String recordType,
            String fiscalYear,
            String reportingPeriod,
            String districtIrn) {
        return padRightUpper(recordType, 2)
                + padLeftZero(fiscalYear, 4)
                + padRightUpper(reportingPeriod, 1)
                + padLeftZero(districtIrn, 6);
    }

    /**
     * Verifies that a formatted flat-file line matches its exact fixed-width record length.
     */
    public static String verifyLength(String line, int expectedLength, String recordType) {
        if (line.length() != expectedLength) {
            throw new IllegalStateException("EMIS " + recordType + " record length mismatch: expected "
                    + expectedLength + " but got " + line.length());
        }
        return line;
    }

    /**
     * Encodes formatted fixed-width lines to UTF-8 bytes separated by LF ({@code '\n'}) with a trailing LF when
     * non-empty.
     */
    public static byte[] toUtf8Bytes(List<String> lines) {
        if (lines == null || lines.isEmpty()) {
            return new byte[0];
        }
        StringBuilder sb = new StringBuilder(lines.size() * 96);
        for (String line : lines) {
            sb.append(line).append('\n');
        }
        return sb.toString().getBytes(StandardCharsets.UTF_8);
    }

    private static void requireNonNegativeWidth(int width) {
        if (width < 0) {
            throw new IllegalArgumentException("Fixed field width must not be negative");
        }
    }

    private static boolean isAllAsciiDigits(String text) {
        if (text.isEmpty()) {
            return false;
        }
        for (int i = 0; i < text.length(); i++) {
            char ch = text.charAt(i);
            if (ch < '0' || ch > '9') {
                return false;
            }
        }
        return true;
    }
}
