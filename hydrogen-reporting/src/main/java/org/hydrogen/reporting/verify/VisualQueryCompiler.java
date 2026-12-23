package org.hydrogen.reporting.verify;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;
import org.hydrogen.reporting.tsql.TsqlAllowlistValidator;
import org.hydrogen.reporting.tsql.ValidationPolicy;
import org.hydrogen.reporting.tsql.ValidationResult;
import org.hydrogen.reporting.verify.VisualQuerySpec.AggregateFn;
import org.hydrogen.reporting.verify.VisualQuerySpec.AggregateSpec;
import org.hydrogen.reporting.verify.VisualQuerySpec.AllowedColumn;
import org.hydrogen.reporting.verify.VisualQuerySpec.AllowedView;
import org.hydrogen.reporting.verify.VisualQuerySpec.ColumnKind;
import org.hydrogen.reporting.verify.VisualQuerySpec.FilterOp;
import org.hydrogen.reporting.verify.VisualQuerySpec.FilterSpec;
import org.hydrogen.reporting.verify.VisualQuerySpec.SortSpec;

/**
 * Compiles a {@link VisualQuerySpec} strictly against an allowlisted reporting catalog into read-only T-SQL
 * ({@code SELECT TOP N ... FROM reporting*.*}) and validates every generated query through
 * {@link TsqlAllowlistValidator}.
 *
 * <p>Security invariants:
 * <ul>
 *   <li>Only two-part {@code reporting*.*} views present in the supplied catalog are accepted.</li>
 *   <li>Every column name is resolved against the view's catalog metadata; raw user text is never
 *       interpolated as an identifier.</li>
 *   <li>Every filter literal is strictly type-validated and escaped according to its {@link ColumnKind}.</li>
 *   <li>Every compiled statement passes {@link TsqlAllowlistValidator} before returning.</li>
 * </ul>
 */
public final class VisualQueryCompiler {

    public static final int MAX_COLUMNS = 50;
    public static final int MAX_FILTERS = 25;
    public static final int MAX_AGGREGATES = 20;
    public static final int MAX_SORTS = 10;
    public static final int MAX_IN_VALUES = 50;
    public static final int MAX_TEXT_LITERAL_LENGTH = 500;

    private static final Pattern SAFE_IDENTIFIER = Pattern.compile("^[A-Za-z_][A-Za-z0-9_]{0,127}$");
    private static final Pattern SAFE_ALIAS = Pattern.compile("^[A-Za-z_][A-Za-z0-9_]{0,63}$");
    private static final Pattern ISO_DATE_OR_DATETIME =
            Pattern.compile("^\\d{4}-\\d{2}-\\d{2}(?:[T ]\\d{2}:\\d{2}(?::\\d{2}(?:\\.\\d{1,7})?)?)?$");

    private final TsqlAllowlistValidator validator;

    public VisualQueryCompiler() {
        this(new TsqlAllowlistValidator());
    }

    public VisualQueryCompiler(TsqlAllowlistValidator validator) {
        this.validator = Objects.requireNonNull(validator, "validator");
    }

    public record CompiledVisualQuery(
            String sql,
            String view,
            List<String> projectedColumns,
            List<String> referencedViews,
            int limit) {

        public CompiledVisualQuery {
            Objects.requireNonNull(sql, "sql");
            Objects.requireNonNull(view, "view");
            projectedColumns = List.copyOf(Objects.requireNonNull(projectedColumns, "projectedColumns"));
            referencedViews = List.copyOf(Objects.requireNonNull(referencedViews, "referencedViews"));
        }
    }

    public static final class VisualQueryCompilationException extends RuntimeException {

        private static final long serialVersionUID = 1L;

        private final String code;

        public VisualQueryCompilationException(String code, String message) {
            super(message);
            this.code = Objects.requireNonNull(code, "code");
        }

        public String code() {
            return code;
        }
    }

    public CompiledVisualQuery compile(VisualQuerySpec spec, List<AllowedView> catalog) {
        return compile(spec, catalog, ValidationPolicy.DEFAULT);
    }

    public CompiledVisualQuery compile(
            VisualQuerySpec spec, List<AllowedView> catalog, ValidationPolicy policy) {
        if (spec == null) {
            throw new VisualQueryCompilationException("MISSING_SPEC", "Visual query specification is required.");
        }
        if (catalog == null || catalog.isEmpty()) {
            throw new VisualQueryCompilationException("EMPTY_CATALOG", "Reporting schema catalog is empty.");
        }
        ValidationPolicy effectivePolicy = policy == null ? ValidationPolicy.DEFAULT : policy;

        // 1. Resolve and allowlist view.
        AllowedView view = resolveAllowedView(spec.view(), catalog, effectivePolicy);
        Map<String, AllowedColumn> columnMap = indexColumns(view);

        // 2. Validate bounds.
        int limit = spec.limit() <= 0 ? VisualQuerySpec.DEFAULT_LIMIT : spec.limit();
        if (limit > VisualQuerySpec.MAX_LIMIT) {
            throw new VisualQueryCompilationException(
                    "LIMIT_EXCEEDED", "Row limit cannot exceed " + VisualQuerySpec.MAX_LIMIT + ".");
        }
        if (spec.columns().size() > MAX_COLUMNS) {
            throw new VisualQueryCompilationException(
                    "TOO_MANY_COLUMNS", "Cannot select more than " + MAX_COLUMNS + " columns.");
        }
        if (spec.filters().size() > MAX_FILTERS) {
            throw new VisualQueryCompilationException(
                    "TOO_MANY_FILTERS", "Cannot apply more than " + MAX_FILTERS + " filters.");
        }
        if (spec.aggregates().size() > MAX_AGGREGATES) {
            throw new VisualQueryCompilationException(
                    "TOO_MANY_AGGREGATES", "Cannot define more than " + MAX_AGGREGATES + " aggregates.");
        }
        if (spec.orderBy().size() > MAX_SORTS) {
            throw new VisualQueryCompilationException(
                    "TOO_MANY_SORTS", "Cannot define more than " + MAX_SORTS + " sort expressions.");
        }

        // 3. Resolve selected non-aggregate columns & GROUP BY columns.
        Set<String> plainColumns = new LinkedHashSet<>();
        for (String rawCol : spec.columns()) {
            AllowedColumn col = requireColumn(rawCol, columnMap, view.qualifiedName());
            plainColumns.add(col.name());
        }
        Set<String> explicitGroupBy = new LinkedHashSet<>();
        for (String rawGroup : spec.groupBy()) {
            AllowedColumn col = requireColumn(rawGroup, columnMap, view.qualifiedName());
            explicitGroupBy.add(col.name());
            plainColumns.add(col.name());
        }

        if (plainColumns.isEmpty() && spec.aggregates().isEmpty()) {
            throw new VisualQueryCompilationException(
                    "EMPTY_PROJECTION", "Select at least one column or aggregate function.");
        }

        // 4. Build SELECT list and track aggregate aliases.
        List<String> selectFragments = new ArrayList<>();
        List<String> projectedColumns = new ArrayList<>();
        Set<String> usedAliasesLower = new LinkedHashSet<>();

        for (String colName : plainColumns) {
            selectFragments.add(quoteIdentifier(colName));
            projectedColumns.add(colName);
            usedAliasesLower.add(colName.toLowerCase(Locale.ROOT));
        }

        Map<String, String> aggregateAliasMap = new LinkedHashMap<>();
        for (AggregateSpec agg : spec.aggregates()) {
            if (agg == null) {
                throw new VisualQueryCompilationException("INVALID_AGGREGATE", "Aggregate cannot be null.");
            }
            CompiledAggregate compiledAgg = compileAggregate(agg, columnMap, view.qualifiedName(), usedAliasesLower);
            selectFragments.add(compiledAgg.sqlFragment());
            projectedColumns.add(compiledAgg.alias());
            aggregateAliasMap.put(compiledAgg.alias().toLowerCase(Locale.ROOT), compiledAgg.alias());
        }

        // 5. Build WHERE clause.
        List<String> whereFragments = new ArrayList<>();
        for (FilterSpec filter : spec.filters()) {
            if (filter == null) {
                throw new VisualQueryCompilationException("INVALID_FILTER", "Filter cannot be null.");
            }
            whereFragments.add(compileFilter(filter, columnMap, view.qualifiedName()));
        }

        // 6. Determine GROUP BY clause.
        boolean needsGroupBy = (!spec.aggregates().isEmpty() && !plainColumns.isEmpty())
                || !explicitGroupBy.isEmpty();
        List<String> groupByFragments = new ArrayList<>();
        if (needsGroupBy) {
            for (String colName : plainColumns) {
                groupByFragments.add(quoteIdentifier(colName));
            }
        }

        // 7. Build ORDER BY clause.
        List<String> orderByFragments = new ArrayList<>();
        for (SortSpec sort : spec.orderBy()) {
            if (sort == null || sort.field().isBlank()) {
                throw new VisualQueryCompilationException("INVALID_SORT", "Sort field is required.");
            }
            String resolvedSortIdent = resolveSortIdentifier(
                    sort.field(), columnMap, plainColumns, aggregateAliasMap, needsGroupBy, view.qualifiedName());
            orderByFragments.add(quoteIdentifier(resolvedSortIdent) + " " + sort.direction().name());
        }

        // 8. Assemble deterministic T-SQL statement.
        StringBuilder sql = new StringBuilder(256);
        sql.append("SELECT TOP ").append(limit).append(' ');
        sql.append(String.join(", ", selectFragments));
        sql.append("\nFROM ").append(quoteQualifiedView(view.qualifiedName()));
        if (!whereFragments.isEmpty()) {
            sql.append("\nWHERE ").append(String.join("\n  AND ", whereFragments));
        }
        if (!groupByFragments.isEmpty()) {
            sql.append("\nGROUP BY ").append(String.join(", ", groupByFragments));
        }
        if (!orderByFragments.isEmpty()) {
            sql.append("\nORDER BY ").append(String.join(", ", orderByFragments));
        }

        // 9. Mandatory Layer 1 validation through TsqlAllowlistValidator.
        ValidationResult validation = validator.validate(sql.toString(), effectivePolicy);
        if (!validation.valid()) {
            throw new VisualQueryCompilationException(
                    "ALLOWLIST_REJECTED",
                    "Compiled query was rejected by TsqlAllowlistValidator ("
                            + validation.errorCode().name() + "): " + validation.reason());
        }

        return new CompiledVisualQuery(
                validation.sql(),
                view.qualifiedName(),
                projectedColumns,
                validation.referencedViews(),
                limit);
    }

    private static AllowedView resolveAllowedView(
            String requestedView, List<AllowedView> catalog, ValidationPolicy policy) {
        if (requestedView == null || requestedView.isBlank()) {
            throw new VisualQueryCompilationException("MISSING_VIEW", "Select a reporting view.");
        }
        String trimmed = requestedView.trim();
        int dot = trimmed.indexOf('.');
        if (dot <= 0 || dot != trimmed.lastIndexOf('.') || dot == trimmed.length() - 1) {
            throw new VisualQueryCompilationException(
                    "DISALLOWED_VIEW", "View '" + trimmed + "' must be a two-part reporting*.* view name.");
        }
        String schema = trimmed.substring(0, dot).toLowerCase(Locale.ROOT);
        if (!isReportingSchema(schema, policy)) {
            throw new VisualQueryCompilationException(
                    "DISALLOWED_SCHEMA",
                    "Schema '" + schema + "' is not permitted in the Visual Report Builder.");
        }
        for (AllowedView candidate : catalog) {
            if (candidate.qualifiedName().equalsIgnoreCase(trimmed)) {
                String catSchema = candidate.qualifiedName()
                        .substring(0, candidate.qualifiedName().indexOf('.'))
                        .toLowerCase(Locale.ROOT);
                if (!isReportingSchema(catSchema, policy)) {
                    throw new VisualQueryCompilationException(
                            "DISALLOWED_SCHEMA",
                            "Catalog view '" + candidate.qualifiedName() + "' is not in an allowed reporting schema.");
                }
                return candidate;
            }
        }
        throw new VisualQueryCompilationException(
                "UNKNOWN_VIEW", "View '" + trimmed + "' is not in the allowlisted reporting catalog.");
    }

    private static boolean isReportingSchema(String schemaLower, ValidationPolicy policy) {
        if (policy.reportingSchemaOnly()) {
            return "reporting".equals(schemaLower);
        }
        return "reporting".equals(schemaLower) || schemaLower.startsWith("reporting_");
    }

    private static Map<String, AllowedColumn> indexColumns(AllowedView view) {
        Map<String, AllowedColumn> map = new LinkedHashMap<>();
        for (AllowedColumn col : view.columns()) {
            if (!SAFE_IDENTIFIER.matcher(col.name()).matches()) {
                throw new VisualQueryCompilationException(
                        "UNSAFE_CATALOG_COLUMN",
                        "Catalog column '" + col.name() + "' contains unsupported identifier characters.");
            }
            map.put(col.name().toLowerCase(Locale.ROOT), col);
        }
        return map;
    }

    private static AllowedColumn requireColumn(
            String rawColumn, Map<String, AllowedColumn> columnMap, String viewName) {
        if (rawColumn == null || rawColumn.isBlank()) {
            throw new VisualQueryCompilationException("MISSING_COLUMN", "Column name cannot be blank.");
        }
        AllowedColumn col = columnMap.get(rawColumn.trim().toLowerCase(Locale.ROOT));
        if (col == null) {
            throw new VisualQueryCompilationException(
                    "UNKNOWN_COLUMN",
                    "Column '" + rawColumn.trim() + "' does not exist on view '" + viewName + "'.");
        }
        return col;
    }

    private record CompiledAggregate(String sqlFragment, String alias) {}

    private static CompiledAggregate compileAggregate(
            AggregateSpec agg,
            Map<String, AllowedColumn> columnMap,
            String viewName,
            Set<String> usedAliasesLower) {
        AggregateFn fn = agg.function();
        String rawCol = agg.column();
        boolean isStar = rawCol.isBlank() || "*".equals(rawCol);
        String expr;
        String defaultAlias;

        if (isStar) {
            if (fn != AggregateFn.COUNT) {
                throw new VisualQueryCompilationException(
                        "INVALID_AGGREGATE_COLUMN",
                        fn.name() + " requires a specific column name (only COUNT supports *).");
            }
            expr = "COUNT(*)";
            defaultAlias = "count_all";
        } else {
            AllowedColumn col = requireColumn(rawCol, columnMap, viewName);
            if ((fn == AggregateFn.SUM || fn == AggregateFn.AVG) && col.kind() != ColumnKind.NUMBER) {
                throw new VisualQueryCompilationException(
                        "NON_NUMERIC_AGGREGATE",
                        fn.name() + " requires a numeric column; '" + col.name() + "' is " + col.kind().name() + ".");
            }
            expr = fn.name() + "(" + quoteIdentifier(col.name()) + ")";
            defaultAlias = fn.name().toLowerCase(Locale.ROOT) + "_" + col.name();
        }

        String alias = agg.alias().isBlank() ? defaultAlias : agg.alias();
        if (!SAFE_ALIAS.matcher(alias).matches()) {
            throw new VisualQueryCompilationException(
                    "INVALID_ALIAS",
                    "Aggregate alias '" + alias + "' must start with a letter or underscore and use only letters, digits, and underscores.");
        }
        String uniqueAlias = alias;
        int suffix = 2;
        while (!usedAliasesLower.add(uniqueAlias.toLowerCase(Locale.ROOT))) {
            uniqueAlias = alias + "_" + suffix++;
        }
        return new CompiledAggregate(expr + " AS " + quoteIdentifier(uniqueAlias), uniqueAlias);
    }

    private static String compileFilter(
            FilterSpec filter, Map<String, AllowedColumn> columnMap, String viewName) {
        AllowedColumn col = requireColumn(filter.column(), columnMap, viewName);
        String colIdent = quoteIdentifier(col.name());
        FilterOp op = filter.operator();

        return switch (op) {
            case EQ -> colIdent + " = " + formatTypedLiteral(col, filter.value());
            case NE -> colIdent + " <> " + formatTypedLiteral(col, filter.value());
            case GT, GTE, LT, LTE -> {
                if (col.kind() == ColumnKind.BOOLEAN) {
                    throw new VisualQueryCompilationException(
                            "UNSUPPORTED_FILTER_OP",
                            "Operator '" + op.symbol() + "' is not supported on boolean column '" + col.name() + "'.");
                }
                yield colIdent + " " + op.symbol() + " " + formatTypedLiteral(col, filter.value());
            }
            case CONTAINS -> {
                if (col.kind() != ColumnKind.TEXT) {
                    throw new VisualQueryCompilationException(
                            "UNSUPPORTED_FILTER_OP",
                            "CONTAINS filter is only supported on text columns; '" + col.name() + "' is "
                                    + col.kind().name() + ".");
                }
                String raw = validateTextLiteral(filter.value(), col.name());
                if (raw.isEmpty()) {
                    throw new VisualQueryCompilationException(
                            "EMPTY_FILTER_VALUE", "CONTAINS filter on '" + col.name() + "' requires a non-empty value.");
                }
                String escapedPattern = escapeLikePattern(raw);
                yield colIdent + " LIKE N'%" + escapeSqlString(escapedPattern) + "%' ESCAPE N'\\'";
            }
            case IN -> {
                List<String> items = resolveInValues(filter);
                if (items.isEmpty()) {
                    throw new VisualQueryCompilationException(
                            "EMPTY_FILTER_VALUE", "IN filter on '" + col.name() + "' requires at least one value.");
                }
                if (items.size() > MAX_IN_VALUES) {
                    throw new VisualQueryCompilationException(
                            "TOO_MANY_IN_VALUES",
                            "IN filter on '" + col.name() + "' cannot exceed " + MAX_IN_VALUES + " values.");
                }
                List<String> literals = new ArrayList<>(items.size());
                for (String item : items) {
                    literals.add(formatTypedLiteral(col, item));
                }
                yield colIdent + " IN (" + String.join(", ", literals) + ")";
            }
        };
    }

    private static List<String> resolveInValues(FilterSpec filter) {
        if (!filter.values().isEmpty()) {
            List<String> cleaned = new ArrayList<>();
            for (String v : filter.values()) {
                if (v != null && !v.trim().isEmpty()) {
                    cleaned.add(v.trim());
                }
            }
            return cleaned;
        }
        if (filter.value() == null || filter.value().isBlank()) {
            return List.of();
        }
        String[] parts = filter.value().split(",");
        List<String> cleaned = new ArrayList<>();
        for (String part : parts) {
            String trimmed = part.trim();
            if (!trimmed.isEmpty()) {
                cleaned.add(trimmed);
            }
        }
        return cleaned;
    }

    private static String formatTypedLiteral(AllowedColumn col, String rawValue) {
        if (rawValue == null) {
            throw new VisualQueryCompilationException(
                    "EMPTY_FILTER_VALUE", "Filter value for '" + col.name() + "' is required.");
        }
        String trimmed = rawValue.trim();
        if (trimmed.isEmpty()) {
            throw new VisualQueryCompilationException(
                    "EMPTY_FILTER_VALUE", "Filter value for '" + col.name() + "' cannot be blank.");
        }
        return switch (col.kind()) {
            case NUMBER -> {
                try {
                    BigDecimal bd = new BigDecimal(trimmed);
                    yield bd.toPlainString();
                } catch (NumberFormatException e) {
                    throw new VisualQueryCompilationException(
                            "INVALID_NUMERIC_LITERAL",
                            "Filter value '" + trimmed + "' for numeric column '" + col.name()
                                    + "' is not a valid decimal number.");
                }
            }
            case BOOLEAN -> switch (trimmed.toLowerCase(Locale.ROOT)) {
                case "1", "true", "yes" -> "1";
                case "0", "false", "no" -> "0";
                default -> throw new VisualQueryCompilationException(
                        "INVALID_BOOLEAN_LITERAL",
                        "Filter value '" + trimmed + "' for boolean column '" + col.name()
                                + "' must be true/false or 1/0.");
            };
            case DATE -> {
                if (!ISO_DATE_OR_DATETIME.matcher(trimmed).matches()) {
                    throw new VisualQueryCompilationException(
                            "INVALID_DATE_LITERAL",
                            "Filter value '" + trimmed + "' for date column '" + col.name()
                                    + "' must use ISO format YYYY-MM-DD.");
                }
                yield "'" + trimmed + "'";
            }
            case TEXT -> "N'" + escapeSqlString(validateTextLiteral(rawValue, col.name())) + "'";
        };
    }

    private static String validateTextLiteral(String rawValue, String columnName) {
        if (rawValue.indexOf('\0') >= 0) {
            throw new VisualQueryCompilationException(
                    "INVALID_TEXT_LITERAL", "Filter value for '" + columnName + "' contains a NUL byte.");
        }
        if (rawValue.length() > MAX_TEXT_LITERAL_LENGTH) {
            throw new VisualQueryCompilationException(
                    "FILTER_VALUE_TOO_LONG",
                    "Filter value for '" + columnName + "' exceeds " + MAX_TEXT_LITERAL_LENGTH + " characters.");
        }
        return rawValue;
    }

    private static String resolveSortIdentifier(
            String rawField,
            Map<String, AllowedColumn> columnMap,
            Set<String> plainColumns,
            Map<String, String> aggregateAliasMap,
            boolean grouped,
            String viewName) {
        String key = rawField.trim().toLowerCase(Locale.ROOT);
        if (aggregateAliasMap.containsKey(key)) {
            return aggregateAliasMap.get(key);
        }
        AllowedColumn col = columnMap.get(key);
        if (col == null) {
            throw new VisualQueryCompilationException(
                    "UNKNOWN_SORT_FIELD",
                    "Sort field '" + rawField + "' is not a column on '" + viewName + "' or an aggregate alias.");
        }
        if (grouped && !plainColumns.contains(col.name())) {
            throw new VisualQueryCompilationException(
                    "UNGROUPED_SORT_FIELD",
                    "Sort column '" + col.name() + "' must be included in GROUP BY or be an aggregate alias.");
        }
        return col.name();
    }

    private static String quoteQualifiedView(String qualifiedName) {
        int dot = qualifiedName.indexOf('.');
        String schema = qualifiedName.substring(0, dot);
        String object = qualifiedName.substring(dot + 1);
        if (!SAFE_IDENTIFIER.matcher(schema).matches() || !SAFE_IDENTIFIER.matcher(object).matches()) {
            throw new VisualQueryCompilationException(
                    "UNSAFE_CATALOG_VIEW", "View name '" + qualifiedName + "' has invalid identifier characters.");
        }
        return schema + "." + object;
    }

    static String quoteIdentifier(String ident) {
        return "[" + ident.replace("]", "]]") + "]";
    }

    static String escapeSqlString(String text) {
        return text.replace("'", "''");
    }

    static String escapeLikePattern(String text) {
        return text
                .replace("\\", "\\\\")
                .replace("%", "\\%")
                .replace("_", "\\_")
                .replace("[", "\\[");
    }
}
