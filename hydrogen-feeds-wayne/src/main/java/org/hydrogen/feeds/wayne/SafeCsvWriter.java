package org.hydrogen.feeds.wayne;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;

/**
 * RFC-4180 CSV/TSV writer for outbound vendor feeds that is safe to open in a spreadsheet.
 *
 * <ul>
 *   <li><b>Formula-injection defense (OWASP CSV injection):</b> a cell whose first character is {@code =}, {@code +},
 *       {@code -}, {@code @}, TAB, CR or LF is prefixed with {@code '} so Excel/Sheets/LibreOffice treat it as text.
 *       The trigger test runs on the raw value <em>and</em> on the value after control-character stripping, so a
 *       control-character prefix cannot smuggle a trigger past the check.</li>
 *   <li><b>Control characters:</b> CR, LF and TAB inside a cell collapse to one space; every other C0/C1 control,
 *       DEL, line/paragraph separator, BOM and bidi/zero-width format character is dropped.</li>
 *   <li><b>Quoting:</b> a cell is quoted when it contains the delimiter or {@code "}; embedded quotes double.</li>
 *   <li><b>Deterministic bytes:</b> UTF-8 without BOM, CRLF after every row (including the last).</li>
 * </ul>
 */
public final class SafeCsvWriter {

    public static final char COMMA = ',';
    public static final char TAB = '\t';

    private static final String CRLF = "\r\n";

    private final char delimiter;
    private final StringBuilder out = new StringBuilder();
    private final int columnCount;

    private SafeCsvWriter(char delimiter, List<String> header) {
        if (delimiter != COMMA && delimiter != TAB) {
            throw new IllegalArgumentException("delimiter must be ',' or TAB");
        }
        Objects.requireNonNull(header, "header");
        if (header.isEmpty()) {
            throw new IllegalArgumentException("header must not be empty");
        }
        this.delimiter = delimiter;
        this.columnCount = header.size();
        appendRow(header);
    }

    public static SafeCsvWriter csv(List<String> header) {
        return new SafeCsvWriter(COMMA, header);
    }

    public static SafeCsvWriter tsv(List<String> header) {
        return new SafeCsvWriter(TAB, header);
    }

    /** Appends one data row; the cell count must match the header. */
    public SafeCsvWriter row(List<String> cells) {
        Objects.requireNonNull(cells, "cells");
        if (cells.size() != columnCount) {
            throw new IllegalArgumentException("row has " + cells.size() + " cells, header has " + columnCount);
        }
        appendRow(cells);
        return this;
    }

    public SafeCsvWriter row(String... cells) {
        return row(Arrays.asList(cells));
    }

    public byte[] toBytes() {
        return out.toString().getBytes(StandardCharsets.UTF_8);
    }

    private void appendRow(List<String> cells) {
        boolean first = true;
        for (String cell : cells) {
            if (!first) {
                out.append(delimiter);
            }
            first = false;
            out.append(escapeCell(cell, delimiter));
        }
        out.append(CRLF);
    }

    /** Escapes one cell (null becomes empty) exactly as {@link #row} would write it. */
    public static String escapeCell(String raw, char delimiter) {
        if (raw == null || raw.isEmpty()) {
            return "";
        }
        String cleaned = stripControls(raw);
        boolean trigger = isTrigger(raw.charAt(0)) || startsWithTriggerAfterSpaces(cleaned);
        String value = trigger ? "'" + cleaned : cleaned;
        boolean quote = value.indexOf('"') >= 0 || value.indexOf(delimiter) >= 0;
        if (!quote) {
            return value;
        }
        return '"' + value.replace("\"", "\"\"") + '"';
    }

    private static boolean startsWithTriggerAfterSpaces(String cleaned) {
        for (int i = 0; i < cleaned.length(); ) {
            int cp = cleaned.codePointAt(i);
            if (Character.isWhitespace(cp) || Character.isSpaceChar(cp)) {
                i += Character.charCount(cp);
                continue;
            }
            return cp <= 0xFFFF && isTrigger((char) cp);
        }
        return false;
    }

    private static boolean isTrigger(char c) {
        return c == '=' || c == '+' || c == '-' || c == '@' || c == '\t' || c == '\r' || c == '\n';
    }

    static String stripControls(String raw) {
        StringBuilder sb = new StringBuilder(raw.length());
        boolean pendingSpace = false;
        int i = 0;
        while (i < raw.length()) {
            int cp = raw.codePointAt(i);
            int width = Character.charCount(cp);
            i += width;
            if (cp == '\r' || cp == '\n' || cp == '\t') {
                pendingSpace = true;
                continue;
            }
            // codePointAt returns a lone surrogate as-is (it would encode to '?'); a valid pair is one code point.
            if (isDropped(cp) || (width == 1 && Character.isSurrogate((char) cp))) {
                continue;
            }
            if (pendingSpace) {
                sb.append(' ');
                pendingSpace = false;
            }
            sb.appendCodePoint(cp);
        }
        if (pendingSpace) {
            sb.append(' ');
        }
        return sb.toString();
    }

    /** C0/C1 controls, DEL, line/paragraph separators, bidi/zero-width format chars, BOM and XML-illegal non-characters. */
    private static boolean isDropped(int c) {
        return c < 0x20
                || (c >= 0x7F && c <= 0x9F)
                || c == 0x00AD
                || c == 0x061C
                || c == 0x2028
                || c == 0x2029
                || (c >= 0x200B && c <= 0x200F)
                || (c >= 0x202A && c <= 0x202E)
                || (c >= 0x2060 && c <= 0x2064)
                || (c >= 0x2066 && c <= 0x2069)
                || (c >= 0xFDD0 && c <= 0xFDEF)
                || c == 0xFEFF
                || (c & 0xFFFE) == 0xFFFE;
    }
}
