package org.hydrogen.domain.reports;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;
import java.util.Locale;
import java.util.Objects;

/**
 * One JSON-defined block inside {@code dbo.custom_reports.blocks_json}: a metric card, table, or chart
 * backed by an allowlist-validated {@code reporting.*} query.
 */
public record ReportBlock(String id, Kind kind, String title, String sql) {

    public enum Kind {
        METRIC("metric"),
        TABLE("table"),
        CHART("chart");

        private final String jsonValue;

        Kind(String jsonValue) {
            this.jsonValue = jsonValue;
        }

        @JsonValue
        public String jsonValue() {
            return jsonValue;
        }

        @JsonCreator
        public static Kind fromString(String raw) {
            if (raw == null || raw.isBlank()) {
                throw new IllegalArgumentException("Block kind is required (metric, table, or chart).");
            }
            return switch (raw.trim().toLowerCase(Locale.ROOT)) {
                case "metric" -> METRIC;
                case "table" -> TABLE;
                case "chart" -> CHART;
                default -> throw new IllegalArgumentException(
                        "Unsupported block kind '" + raw + "' (expected metric, table, or chart).");
            };
        }
    }

    public ReportBlock {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(kind, "kind");
        Objects.requireNonNull(title, "title");
        Objects.requireNonNull(sql, "sql");
    }
}
