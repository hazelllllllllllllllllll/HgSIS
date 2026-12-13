package org.hydrogen.domain.dataworkspace;

import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * RFC-4180 CSV serializer with spreadsheet formula-injection neutralization.
 *
 * <p>Cells (and column headers) beginning with {@code =}, {@code +}, {@code -}, {@code @}, {@code \t},
 * or {@code \r} — as well as cells whose first non-whitespace character is {@code =}, {@code +}, {@code -},
 * or {@code @} — are prefixed with {@code '} before RFC-4180 quoting so spreadsheet software never evaluates
 * untrusted data as a formula.
 */
public class DataWorkspaceCsvExporter {

    /**
     * Serializes {@code columns} and {@code rows} to RFC-4180 CSV ({@code CRLF} line endings) without a
     * UTF-8 BOM (the HTTP export route prepends the BOM for spreadsheet compatibility).
     */
    public String export(List<String> columns, List<Map<String, Object>> rows) {
        Objects.requireNonNull(columns, "columns");
        Objects.requireNonNull(rows, "rows");

        StringBuilder out = new StringBuilder();
        for (int i = 0; i < columns.size(); i++) {
            if (i > 0) {
                out.append(',');
            }
            out.append(csvCell(columns.get(i)));
        }
        out.append("\r\n");

        for (Map<String, Object> row : rows) {
            for (int i = 0; i < columns.size(); i++) {
                if (i > 0) {
                    out.append(',');
                }
                out.append(cell(row.get(columns.get(i))));
            }
            out.append("\r\n");
        }
        return out.toString();
    }

    /**
     * Renders one typed value. Numbers are written as-is (a negative number is data, not a formula), binary
     * values as hex, and everything else is neutralized like text.
     */
    static String cell(Object value) {
        if (value == null) {
            return "";
        }
        if (value instanceof Number number) {
            return csvCell(number.toString(), false);
        }
        if (value instanceof byte[] bytes) {
            return csvCell("0x" + HexFormat.of().withUpperCase().formatHex(bytes), false);
        }
        return csvCell(value.toString());
    }

    public String export(QueryExecutionResult result) {
        Objects.requireNonNull(result, "result");
        return export(result.columns(), result.rows());
    }

    public static String neutralizeFormula(String raw) {
        if (raw == null || raw.isEmpty()) {
            return "";
        }
        char first = raw.charAt(0);
        if (first == '=' || first == '+' || first == '-' || first == '@' || first == '\t' || first == '\r') {
            return "'" + raw;
        }
        // Whitespace and control characters before the trigger character must not hide it.
        int idx = 0;
        while (idx < raw.length() && (raw.charAt(idx) <= ' ' || Character.isWhitespace(raw.charAt(idx)))) {
            idx++;
        }
        if (idx < raw.length()) {
            char firstNonWs = raw.charAt(idx);
            if (firstNonWs == '=' || firstNonWs == '+' || firstNonWs == '-' || firstNonWs == '@') {
                return "'" + raw;
            }
        }
        return raw;
    }

    public static String csvCell(String raw) {
        return csvCell(raw, true);
    }

    private static String csvCell(String raw, boolean neutralize) {
        String safe = neutralize ? neutralizeFormula(raw) : raw;
        boolean needsQuotes = safe.indexOf(',') >= 0
                || safe.indexOf('"') >= 0
                || safe.indexOf('\r') >= 0
                || safe.indexOf('\n') >= 0;
        if (!needsQuotes) {
            return safe;
        }
        return "\"" + safe.replace("\"", "\"\"") + "\"";
    }
}
