package org.hydrogen.documents;

import java.time.Instant;
import java.util.List;
import java.util.Objects;

/**
 * Immutable custom tabular report print model for multi-column report PDF exports.
 */
public record TabularReportDocument(
        String title,
        String subtitle,
        Instant generatedAt,
        DistrictHeader district,
        List<String> columns,
        List<List<String>> rows
) {
    public static final int MAX_ROWS = 10_000;

    public TabularReportDocument {
        Objects.requireNonNull(title, "title");
        if (title.isBlank()) {
            throw new IllegalArgumentException("title must not be blank");
        }
        Objects.requireNonNull(generatedAt, "generatedAt");
        Objects.requireNonNull(district, "district");
        if (rows != null && rows.size() > MAX_ROWS) {
            throw new IllegalArgumentException(
                    "TabularReportDocument exceeds maximum of " + MAX_ROWS + " rows (got " + rows.size() + ")");
        }
        subtitle = subtitle == null ? "" : subtitle;
        columns = columns == null
                ? List.of()
                : columns.stream().map(col -> col == null ? "" : col).toList();
        rows = rows == null
                ? List.of()
                : rows.stream()
                        .map(row -> row == null
                                ? List.<String>of()
                                : row.stream().map(cell -> cell == null ? "" : cell).toList())
                        .toList();
    }
}
