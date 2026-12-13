package org.hydrogen.domain.dataworkspace;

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
                Object value = row.get(columns.get(i));
                out.append(csvCell(value == null ? "" : value.toString()));
            }
            out.append("\r\n");
        }
        return out.toString();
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
        String stripped = raw.stripLeading();
        if (!stripped.isEmpty()) {
            char firstNonWs = stripped.charAt(0);
            if (firstNonWs == '=' || firstNonWs == '+' || firstNonWs == '-' || firstNonWs == '@') {
                return "'" + raw;
            }
        }
        return raw;
    }

    public static String csvCell(String raw) {
        String safe = neutralizeFormula(raw);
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
