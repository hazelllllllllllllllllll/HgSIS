package org.hydrogen.reporting.verify;

import java.util.List;
import java.util.Locale;
import java.util.Objects;

/**
 * Structured, non-SQL query specification produced by the Visual Report Builder and compiled into
 * allowlist-verified T-SQL by {@link VisualQueryCompiler}.
 *
 * <p>Pure-JVM value model with zero JDBC, domain, or Jackson compile-time dependencies so it can be shared
 * cleanly across {@code hydrogen-reporting}, {@code hydrogen-ai-bedrock}, and {@code hydrogen-domain}.
 */
public record VisualQuerySpec(
        String view,
        List<String> columns,
        List<FilterSpec> filters,
        List<String> groupBy,
        List<AggregateSpec> aggregates,
        List<SortSpec> orderBy,
        int limit) {

    public static final int DEFAULT_LIMIT = 100;
    public static final int MAX_LIMIT = 500;

    public VisualQuerySpec {
        view = view == null ? "" : view.trim();
        columns = columns == null ? List.of() : List.copyOf(columns);
        filters = filters == null ? List.of() : List.copyOf(filters);
        groupBy = groupBy == null ? List.of() : List.copyOf(groupBy);
        aggregates = aggregates == null ? List.of() : List.copyOf(aggregates);
        orderBy = orderBy == null ? List.of() : List.copyOf(orderBy);
    }

    /** Coarse SQL type classification used to validate and escape filter literals safely. */
    public enum ColumnKind {
        TEXT,
        NUMBER,
        DATE,
        BOOLEAN;

        public static ColumnKind fromSqlType(String sqlType) {
            if (sqlType == null || sqlType.isBlank()) {
                return TEXT;
            }
            String lower = sqlType.trim().toLowerCase(Locale.ROOT);
            int paren = lower.indexOf('(');
            String base = paren >= 0 ? lower.substring(0, paren).trim() : lower;
            return switch (base) {
                case "int", "integer", "bigint", "smallint", "tinyint",
                        "decimal", "numeric", "money", "smallmoney", "float", "real" -> NUMBER;
                case "bit", "boolean" -> BOOLEAN;
                case "date", "datetime", "datetime2", "smalldatetime", "datetimeoffset", "time" -> DATE;
                default -> TEXT;
            };
        }
    }

    /** Allowlisted column metadata for one reporting view. */
    public record AllowedColumn(String name, ColumnKind kind) {
        public AllowedColumn {
            Objects.requireNonNull(name, "name");
            Objects.requireNonNull(kind, "kind");
        }
    }

    /** Allowlisted {@code reporting*.*} view definition supplied from {@code SchemaCatalogService}. */
    public record AllowedView(String qualifiedName, List<AllowedColumn> columns) {
        public AllowedView {
            Objects.requireNonNull(qualifiedName, "qualifiedName");
            columns = List.copyOf(Objects.requireNonNull(columns, "columns"));
        }
    }

    public enum FilterOp {
        EQ("="),
        NE("!="),
        GT(">"),
        GTE(">="),
        LT("<"),
        LTE("<="),
        CONTAINS("CONTAINS"),
        IN("IN");

        private final String symbol;

        FilterOp(String symbol) {
            this.symbol = symbol;
        }

        public String symbol() {
            return symbol;
        }

        public static FilterOp fromString(String raw) {
            if (raw == null || raw.isBlank()) {
                throw new IllegalArgumentException("Filter operator is required.");
            }
            String norm = raw.trim().toUpperCase(Locale.ROOT);
            return switch (norm) {
                case "=", "EQ" -> EQ;
                case "!=", "<>", "NE" -> NE;
                case ">", "GT" -> GT;
                case ">=", "GTE" -> GTE;
                case "<", "LT" -> LT;
                case "<=", "LTE" -> LTE;
                case "CONTAINS" -> CONTAINS;
                case "IN" -> IN;
                default -> throw new IllegalArgumentException(
                        "Unsupported filter operator '" + raw + "' (expected =, !=, >, >=, <, <=, CONTAINS, or IN).");
            };
        }
    }

    public record FilterSpec(String column, FilterOp operator, String value, List<String> values) {
        public FilterSpec {
            column = column == null ? "" : column.trim();
            Objects.requireNonNull(operator, "operator");
            value = value == null ? "" : value;
            values = values == null ? List.of() : List.copyOf(values);
        }

        public FilterSpec(String column, FilterOp operator, String value) {
            this(column, operator, value, List.of());
        }
    }

    public enum AggregateFn {
        COUNT,
        SUM,
        AVG,
        MIN,
        MAX;

        public static AggregateFn fromString(String raw) {
            if (raw == null || raw.isBlank()) {
                throw new IllegalArgumentException("Aggregate function is required.");
            }
            return switch (raw.trim().toUpperCase(Locale.ROOT)) {
                case "COUNT" -> COUNT;
                case "SUM" -> SUM;
                case "AVG" -> AVG;
                case "MIN" -> MIN;
                case "MAX" -> MAX;
                default -> throw new IllegalArgumentException(
                        "Unsupported aggregate function '" + raw + "' (expected COUNT, SUM, AVG, MIN, or MAX).");
            };
        }
    }

    public record AggregateSpec(AggregateFn function, String column, String alias) {
        public AggregateSpec {
            Objects.requireNonNull(function, "function");
            column = column == null ? "" : column.trim();
            alias = alias == null ? "" : alias.trim();
        }
    }

    public enum SortDirection {
        ASC,
        DESC;

        public static SortDirection fromString(String raw) {
            if (raw == null || raw.isBlank()) {
                return ASC;
            }
            return switch (raw.trim().toUpperCase(Locale.ROOT)) {
                case "ASC" -> ASC;
                case "DESC" -> DESC;
                default -> throw new IllegalArgumentException(
                        "Unsupported sort direction '" + raw + "' (expected ASC or DESC).");
            };
        }
    }

    public record SortSpec(String field, SortDirection direction) {
        public SortSpec {
            field = field == null ? "" : field.trim();
            direction = direction == null ? SortDirection.ASC : direction;
        }
    }

    /** Serializes this specification into valid RFC-8259 JSON for {@code dbo.visual_report_specs.spec_json}. */
    public String toJson() {
        StringBuilder sb = new StringBuilder(256);
        sb.append('{');
        sb.append("\"view\":").append(NumericCitationVerifier.jsonString(view));
        sb.append(",\"columns\":");
        appendStringArray(sb, columns);
        sb.append(",\"filters\":[");
        for (int i = 0; i < filters.size(); i++) {
            if (i > 0) {
                sb.append(',');
            }
            FilterSpec f = filters.get(i);
            sb.append("{\"column\":").append(NumericCitationVerifier.jsonString(f.column()));
            sb.append(",\"operator\":").append(NumericCitationVerifier.jsonString(f.operator().symbol()));
            sb.append(",\"value\":").append(NumericCitationVerifier.jsonString(f.value()));
            sb.append(",\"values\":");
            appendStringArray(sb, f.values());
            sb.append('}');
        }
        sb.append("],\"groupBy\":");
        appendStringArray(sb, groupBy);
        sb.append(",\"aggregates\":[");
        for (int i = 0; i < aggregates.size(); i++) {
            if (i > 0) {
                sb.append(',');
            }
            AggregateSpec a = aggregates.get(i);
            sb.append("{\"function\":").append(NumericCitationVerifier.jsonString(a.function().name()));
            sb.append(",\"column\":").append(NumericCitationVerifier.jsonString(a.column()));
            sb.append(",\"alias\":").append(NumericCitationVerifier.jsonString(a.alias()));
            sb.append('}');
        }
        sb.append("],\"orderBy\":[");
        for (int i = 0; i < orderBy.size(); i++) {
            if (i > 0) {
                sb.append(',');
            }
            SortSpec s = orderBy.get(i);
            sb.append("{\"field\":").append(NumericCitationVerifier.jsonString(s.field()));
            sb.append(",\"direction\":").append(NumericCitationVerifier.jsonString(s.direction().name()));
            sb.append('}');
        }
        sb.append("],\"limit\":").append(limit);
        sb.append('}');
        return sb.toString();
    }

    private static void appendStringArray(StringBuilder sb, List<String> items) {
        sb.append('[');
        for (int i = 0; i < items.size(); i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append(NumericCitationVerifier.jsonString(items.get(i)));
        }
        sb.append(']');
    }
}
