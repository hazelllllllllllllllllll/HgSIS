package org.hydrogen.domain.reports;

import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.antlr.v4.runtime.BailErrorStrategy;
import org.antlr.v4.runtime.CharStreams;
import org.antlr.v4.runtime.CommonTokenStream;
import org.antlr.v4.runtime.ParserRuleContext;
import org.antlr.v4.runtime.tree.ParseTree;
import org.hydrogen.db.query.SisQueryResult;
import org.hydrogen.reporting.tsql.TsqlAllowlistValidator;
import org.hydrogen.reporting.tsql.ValidationPolicy;
import org.hydrogen.reporting.tsql.ValidationResult;
import org.hydrogen.reporting.tsql.grammar.TsqlSelectLexer;
import org.hydrogen.reporting.tsql.grammar.TsqlSelectParser;
import org.hydrogen.reporting.tsql.grammar.TsqlSelectParserBaseVisitor;

/**
 * Enforces {@code dbo.report_schedules.count_only_verified = 1}: scheduled report emails may ONLY project
 * aggregate counts/percentages (optionally grouped by allowlisted non-PII categorical dimensions such as
 * {@code school_name} or {@code grade_level}) and NEVER student PII columns.
 */
final class CountOnlyQueryVerifier {

    static final Set<String> PII_COLUMNS = Set.of(
            "first_name",
            "last_name",
            "middle_name",
            "preferred_first_name",
            "legal_first_name",
            "legal_last_name",
            "full_name",
            "student_name",
            "display_name",
            "guardian_name",
            "sis_id",
            "uic",
            "state_student_id",
            "email",
            "phone",
            "phone_number",
            "mobile_phone",
            "birth_date",
            "dob",
            "date_of_birth",
            "address",
            "street",
            "street_line1",
            "street_line2",
            "city",
            "postal_code",
            "zip",
            "ssn",
            "field_value",
            "custom_fields_json",
            "goals_json",
            "service_minutes_json",
            "clinical_notes_meta_json",
            "description",
            "goal_text",
            "notes",
            "comment");

    static final Set<String> SAFE_GROUP_DIMENSIONS = Set.of(
            "school_id",
            "school_name",
            "grade_level",
            "status",
            "attendance_date",
            "calendar_date",
            "day_type",
            "course_code",
            "course_level",
            "term_label",
            "plan_type",
            "field_key",
            "field_label",
            "field_type",
            "enrollment_role",
            "is_primary");

    private static final Set<String> NUMERIC_AGGREGATES = Set.of("count", "count_big", "sum", "avg");

    private final TsqlAllowlistValidator validator = new TsqlAllowlistValidator();

    String verifyCountOnlySql(String rawSql) {
        ValidationResult validated = validator.validate(rawSql, ValidationPolicy.DEFAULT);
        if (!validated.valid()) {
            throw new ReportException(
                    ReportException.Kind.INVALID,
                    "Report SQL rejected (" + validated.errorCode().name() + "): " + validated.reason());
        }

        TsqlSelectLexer lexer = new TsqlSelectLexer(CharStreams.fromString(validated.sql()));
        lexer.removeErrorListeners();
        CommonTokenStream tokens = new CommonTokenStream(lexer);
        TsqlSelectParser parser = new TsqlSelectParser(tokens);
        parser.removeErrorListeners();
        parser.setErrorHandler(new BailErrorStrategy());
        TsqlSelectParser.SelectStatementContext statement = parser.batch().selectStatement(0);

        // 1. Scan the entire AST (including CTEs and derived tables) for forbidden PII columns in
        //    projections/groupings/orderings and for STRING_AGG concatenation.
        new GlobalPiiLeakScanner().visit(statement);

        // 2. Verify every branch of the outer query projects ONLY count/sum/avg aggregates and allowlisted
        //    GROUP BY categorical dimensions.
        for (TsqlSelectParser.QueryTermContext term : statement.queryExpression().queryTerm()) {
            verifyOuterQueryTerm(term);
        }

        return validated.sql();
    }

    void verifyRuntimeRows(SisQueryResult result) {
        for (int colIdx = 0; colIdx < result.columns().size(); colIdx++) {
            String colName = result.columns().get(colIdx);
            String normalized = colName.toLowerCase(Locale.ROOT);
            if (PII_COLUMNS.contains(normalized)) {
                throw new ReportException(
                        ReportException.Kind.PII_REJECTED,
                        "Scheduled email result column '" + colName + "' is prohibited student PII.");
            }
            if (SAFE_GROUP_DIMENSIONS.contains(normalized)) {
                continue;
            }
            for (Map<String, Object> row : result.rows()) {
                Object val = row.get(colName);
                if (val != null && !(val instanceof Number)) {
                    throw new ReportException(
                            ReportException.Kind.PII_REJECTED,
                            "Scheduled email column '" + colName
                                    + "' returned a non-numeric value; only aggregate counts and percentages may be emailed.");
                }
            }
        }
    }

    private static void verifyOuterQueryTerm(TsqlSelectParser.QueryTermContext term) {
        if (term.querySpecification() == null) {
            for (TsqlSelectParser.QueryTermContext inner : term.subquery().queryExpression().queryTerm()) {
                verifyOuterQueryTerm(inner);
            }
            return;
        }
        TsqlSelectParser.QuerySpecificationContext spec = term.querySpecification();

        Set<String> groupedDimensions = new HashSet<>();
        if (spec.groupByClause() != null) {
            for (TsqlSelectParser.ExpressionContext expr : spec.groupByClause().expressionList().expression()) {
                String col = singleColumnName(expr);
                if (col == null || !SAFE_GROUP_DIMENSIONS.contains(col)) {
                    throw new ReportException(
                            ReportException.Kind.PII_REJECTED,
                            "Scheduled report emails may only GROUP BY safe summary dimensions, not '"
                                    + expr.getText() + "'.");
                }
                groupedDimensions.add(col);
            }
        }

        boolean hasAggregateMetric = false;
        for (TsqlSelectParser.SelectItemContext item : spec.selectList().selectItem()) {
            if (item instanceof TsqlSelectParser.SelectStarContext
                    || item instanceof TsqlSelectParser.SelectQualifiedStarContext) {
                throw new ReportException(
                        ReportException.Kind.PII_REJECTED,
                        "Scheduled report emails cannot use SELECT *; only explicit aggregate counts and percentages are permitted.");
            }
            TsqlSelectParser.ExpressionContext expr;
            String alias = null;
            if (item instanceof TsqlSelectParser.SelectAliasAssignmentContext assign) {
                expr = assign.expression();
                alias = normalizeAlias(assign.columnAlias());
            } else if (item instanceof TsqlSelectParser.SelectExpressionContext selExpr) {
                expr = selExpr.expression();
                if (selExpr.columnAlias() != null) {
                    alias = normalizeAlias(selExpr.columnAlias());
                }
            } else {
                throw new ReportException(ReportException.Kind.PII_REJECTED, "Unsupported projection in scheduled report.");
            }

            if (alias != null && PII_COLUMNS.contains(alias)) {
                throw new ReportException(
                        ReportException.Kind.PII_REJECTED,
                        "Scheduled report email cannot project PII column alias '" + alias + "'.");
            }

            String directCol = singleColumnName(expr);
            if (directCol != null && groupedDimensions.contains(directCol)) {
                continue;
            }

            AggregateCheck agg = inspectMetricExpression(expr);
            if (!agg.hasNumericAggregate || agg.hasUngroupedColumn) {
                throw new ReportException(
                        ReportException.Kind.PII_REJECTED,
                        "Scheduled report email projection '" + item.getText()
                                + "' is not an aggregate count or percentage.");
            }
            hasAggregateMetric = true;
        }

        if (!hasAggregateMetric) {
            throw new ReportException(
                    ReportException.Kind.PII_REJECTED,
                    "Scheduled report emails must select at least one aggregate count or percentage.");
        }
    }

    private record AggregateCheck(boolean hasNumericAggregate, boolean hasUngroupedColumn) {}

    private static AggregateCheck inspectMetricExpression(ParseTree tree) {
        final boolean[] foundAgg = {false};
        final boolean[] foundBareCol = {false};

        new TsqlSelectParserBaseVisitor<Void>() {
            private int insideAggregateDepth = 0;

            @Override
            public Void visitFunctionCall(TsqlSelectParser.FunctionCallContext ctx) {
                String fn = functionName(ctx);
                if ("string_agg".equals(fn) || "min".equals(fn) || "max".equals(fn)) {
                    // Disallow string/value-extracting aggregates in scheduled count-only metrics.
                    foundBareCol[0] = true;
                    return null;
                }
                if (NUMERIC_AGGREGATES.contains(fn)) {
                    foundAgg[0] = true;
                    insideAggregateDepth++;
                    try {
                        return super.visitFunctionCall(ctx);
                    } finally {
                        insideAggregateDepth--;
                    }
                }
                return super.visitFunctionCall(ctx);
            }

            @Override
            public Void visitColumnReference(TsqlSelectParser.ColumnReferenceContext ctx) {
                String col = lastIdentifier(ctx.multiPartName());
                if (PII_COLUMNS.contains(col)) {
                    throw new ReportException(
                            ReportException.Kind.PII_REJECTED,
                            "Scheduled report emails cannot reference student PII column '" + col + "'.");
                }
                if (insideAggregateDepth == 0) {
                    foundBareCol[0] = true;
                }
                return null;
            }

            @Override
            public Void visitScalarSubquery(TsqlSelectParser.ScalarSubqueryContext ctx) {
                // Scalar subqueries inside projections could smuggle row values; require direct aggregates.
                foundBareCol[0] = true;
                return null;
            }
        }.visit(tree);

        return new AggregateCheck(foundAgg[0], foundBareCol[0]);
    }

    /**
     * Walks all SELECT lists, GROUP BYs, HAVINGs, and ORDER BYs across CTEs, subqueries, and outer queries to
     * forbid student PII columns and {@code STRING_AGG}.
     */
    private static final class GlobalPiiLeakScanner extends TsqlSelectParserBaseVisitor<Void> {

        private int projectionOrGroupDepth = 0;

        @Override
        public Void visitSelectList(TsqlSelectParser.SelectListContext ctx) {
            return enterGuarded(ctx, () -> super.visitSelectList(ctx));
        }

        @Override
        public Void visitGroupByClause(TsqlSelectParser.GroupByClauseContext ctx) {
            return enterGuarded(ctx, () -> super.visitGroupByClause(ctx));
        }

        @Override
        public Void visitHavingClause(TsqlSelectParser.HavingClauseContext ctx) {
            return enterGuarded(ctx, () -> super.visitHavingClause(ctx));
        }

        @Override
        public Void visitOrderByClause(TsqlSelectParser.OrderByClauseContext ctx) {
            return enterGuarded(ctx, () -> super.visitOrderByClause(ctx));
        }

        @Override
        public Void visitFunctionCall(TsqlSelectParser.FunctionCallContext ctx) {
            if ("string_agg".equals(functionName(ctx))) {
                throw new ReportException(
                        ReportException.Kind.PII_REJECTED,
                        "STRING_AGG is not permitted in count-only scheduled report emails.");
            }
            return super.visitFunctionCall(ctx);
        }

        @Override
        public Void visitColumnReference(TsqlSelectParser.ColumnReferenceContext ctx) {
            if (projectionOrGroupDepth > 0) {
                String col = lastIdentifier(ctx.multiPartName());
                if (PII_COLUMNS.contains(col)) {
                    throw new ReportException(
                            ReportException.Kind.PII_REJECTED,
                            "Scheduled report emails cannot select or group by student PII column '" + col + "'.");
                }
            }
            return null;
        }

        private Void enterGuarded(ParserRuleContext ignored, java.util.function.Supplier<Void> action) {
            projectionOrGroupDepth++;
            try {
                return action.get();
            } finally {
                projectionOrGroupDepth--;
            }
        }
    }

    private static String singleColumnName(TsqlSelectParser.ExpressionContext expr) {
        String text = expr.getText();
        if (text == null || text.isEmpty()) {
            return null;
        }
        final List<TsqlSelectParser.ColumnReferenceContext> cols = new java.util.ArrayList<>();
        final boolean[] complex = {false};
        new TsqlSelectParserBaseVisitor<Void>() {
            @Override
            public Void visitFunctionCall(TsqlSelectParser.FunctionCallContext ctx) {
                complex[0] = true;
                return null;
            }

            @Override
            public Void visitLiteral(TsqlSelectParser.LiteralContext ctx) {
                complex[0] = true;
                return null;
            }

            @Override
            public Void visitColumnReference(TsqlSelectParser.ColumnReferenceContext ctx) {
                cols.add(ctx);
                return null;
            }
        }.visit(expr);
        if (complex[0] || cols.size() != 1) {
            return null;
        }
        TsqlSelectParser.ColumnReferenceContext only = cols.getFirst();
        if (!only.getText().equals(text)) {
            return null;
        }
        return lastIdentifier(only.multiPartName());
    }

    private static String functionName(TsqlSelectParser.FunctionCallContext ctx) {
        if (ctx.functionName().LEFT() != null) {
            return "left";
        }
        if (ctx.functionName().RIGHT() != null) {
            return "right";
        }
        return lastIdentifier(ctx.functionName().multiPartName());
    }

    private static String lastIdentifier(TsqlSelectParser.MultiPartNameContext name) {
        List<TsqlSelectParser.IdentifierContext> parts = name.identifier();
        return normalizeIdentifier(parts.getLast());
    }

    private static String normalizeAlias(TsqlSelectParser.ColumnAliasContext alias) {
        if (alias.identifier() != null) {
            return normalizeIdentifier(alias.identifier());
        }
        String raw = alias.STRING().getText();
        if (raw.startsWith("N'") || raw.startsWith("n'")) {
            raw = raw.substring(2, raw.length() - 1);
        } else if (raw.startsWith("'")) {
            raw = raw.substring(1, raw.length() - 1);
        }
        return raw.replace("''", "'").toLowerCase(Locale.ROOT);
    }

    private static String normalizeIdentifier(TsqlSelectParser.IdentifierContext id) {
        String text = id.getText();
        int type = id.getStart().getType();
        if (type == TsqlSelectLexer.BRACKET_ID) {
            text = text.substring(1, text.length() - 1).replace("]]", "]");
        } else if (type == TsqlSelectLexer.DQUOTE_ID) {
            text = text.substring(1, text.length() - 1).replace("\"\"", "\"");
        }
        return text.toLowerCase(Locale.ROOT);
    }
}
