package org.hydrogen.domain.reports;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.antlr.v4.runtime.BailErrorStrategy;
import org.antlr.v4.runtime.CharStreams;
import org.antlr.v4.runtime.CommonTokenStream;
import org.antlr.v4.runtime.tree.ParseTree;
import org.antlr.v4.runtime.tree.TerminalNode;
import org.hydrogen.db.query.SisQueryResult;
import org.hydrogen.reporting.tsql.TsqlAllowlistValidator;
import org.hydrogen.reporting.tsql.ValidationPolicy;
import org.hydrogen.reporting.tsql.ValidationResult;
import org.hydrogen.reporting.tsql.grammar.TsqlSelectLexer;
import org.hydrogen.reporting.tsql.grammar.TsqlSelectParser;

/**
 * Enforces {@code dbo.report_schedules.count_only_verified = 1}: a scheduled report email may carry ONLY
 * aggregate counts, sums and averages of numeric measures, grouped by non-identifying categorical
 * dimensions. It is a STRUCTURAL ALLOWLIST, default-deny: anything the checks below do not name is refused.
 *
 * <p>The accepted query shape is exactly:
 *
 * <pre>
 * SELECT [DISTINCT] [TOP n] &lt;dimension | metric&gt;, ...        (at most {@value #MAX_COLUMNS} columns, at least one COUNT)
 * FROM &lt;named view&gt; [alias] [JOIN &lt;named view&gt; [alias] ON &lt;row filter&gt;]*
 * [WHERE &lt;row filter&gt;] [GROUP BY &lt;dimension&gt;, ...] [HAVING &lt;aggregate filter&gt;] [ORDER BY ...]
 * </pre>
 *
 * <ul>
 *   <li>NO common table expression, derived table, scalar/{@code EXISTS}/{@code IN} subquery, set operator,
 *       {@code OVER (...)} window, {@code WITHIN GROUP}, {@code APPLY}, table function or {@code VALUES} source;
 *       so no column can be renamed, repositioned or re-projected on the way to the outer query.</li>
 *   <li>EVERY column reference, in every clause (SELECT, WHERE, JOIN ON, GROUP BY, HAVING, ORDER BY), must be on
 *       an explicit allowlist: {@link #DIMENSIONS} (categorical), {@link #MEASURES} (numeric), or, only directly
 *       inside {@code COUNT(DISTINCT ...)}, an internal key from {@link #COUNT_DISTINCT_KEYS}. Identifying columns
 *       ({@code id}, {@code student_id}, {@code sis_id}, names, dates of birth, free text) are therefore refused
 *       wherever they appear, even in a WHERE clause that merely narrows a count to one student.</li>
 *   <li>A projected value is either a bare grouped dimension, or an expression whose every column sits inside a
 *       {@code COUNT(*)}, {@code COUNT(1)}, {@code COUNT(DISTINCT key)}, {@code SUM(measure)} or
 *       {@code AVG(measure)}; a {@code CASE} may pick between measures or the literals {@code 0}/{@code 1} by a
 *       row filter over allowlisted columns.</li>
 * </ul>
 *
 * <p>{@link #analyze} also reports each output column's {@link Role}, so the runtime row check and the
 * small-cell suppression in {@link ScheduledReportEmailService} work from the verified structure, never from
 * aliases or value types.
 */
final class CountOnlyQueryVerifier {

    /** The most columns a scheduled email table carries. */
    static final int MAX_COLUMNS = 6;

    /** What an output column is, as established by the structure of the query. */
    enum Role {
        /** A grouped categorical dimension; shown as is. */
        DIMENSION,
        /** A {@code COUNT} aggregate: the size of the group; drives small-cell suppression. */
        COUNT,
        /** Any other aggregate expression (sums, averages, percentages); blanked together with a small count. */
        METRIC
    }

    /** The accepted SQL (the validator's normalized text) and one {@link Role} per output column, in order. */
    record Verified(String sql, List<Role> roles) {
        Verified {
            roles = List.copyOf(roles);
        }
    }

    /** Categorical, non-identifying columns that may be projected (grouped) or filtered on. */
    static final Set<String> DIMENSIONS = Set.of(
            "school_id",
            "home_school_id",
            "school_name",
            "grade_level",
            "status",
            "plan_type",
            "attendance_code",
            "attendance_category",
            "attendance_date",
            "calendar_date",
            "daily_status",
            "term_name",
            "term_label",
            "school_year",
            "school_year_name",
            "grading_period_code",
            "grading_period_name",
            "enrollment_role",
            "day_type",
            "subject_area",
            "letter_grade",
            "course_code",
            "course_level",
            "is_primary",
            "is_transfer");

    /** Numeric measure columns that {@code SUM}/{@code AVG} may aggregate. Never keys. */
    static final Set<String> MEASURES = Set.of(
            "fte",
            "credits_attempted",
            "credits_earned",
            "unweighted_gpa",
            "weighted_gpa",
            "gpa_points",
            "weighted_gpa_points",
            "percentage",
            "minutes_present",
            "minutes_scheduled",
            "minutes_possible",
            "service_minutes",
            "total_service_minutes",
            "attendance_ratio",
            "entry_count",
            "active_accommodation_count",
            "active_goal_count",
            "active_service_count");

    /** Internal keys, legal ONLY directly inside {@code COUNT(DISTINCT key)}. */
    static final Set<String> COUNT_DISTINCT_KEYS =
            Set.of("id", "student_id", "support_plan_id", "accommodation_id", "section_id", "enrollment_id");

    /** Columns whose name an output alias may never take (the result must not look like a student's data). */
    static final Set<String> PII_COLUMNS = Set.of(
            "id",
            "student_id",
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
            "comment",
            "transfer_school_name");

    private static final Set<String> SCALAR_FUNCTIONS = Set.of("nullif", "coalesce", "isnull", "round", "abs", "floor", "ceiling");

    private final TsqlAllowlistValidator validator = new TsqlAllowlistValidator();

    /** @return the validator's normalized SQL, once it passes every structural check */
    String verifyCountOnlySql(String rawSql) {
        return analyze(rawSql).sql();
    }

    Verified analyze(String rawSql) {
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

        List<Role> roles = verifyStatement(statement);
        return new Verified(validated.sql(), roles);
    }

    /**
     * Checks the values of one result against the roles the structure established: dimensions may be anything,
     * but every count and metric cell must be a number (or null).
     */
    void verifyRuntimeRows(SisQueryResult result, List<Role> roles) {
        if (result.columns().size() != roles.size()) {
            throw reject("The result has " + result.columns().size() + " columns but the verified query projects "
                    + roles.size() + ".");
        }
        for (int i = 0; i < roles.size(); i++) {
            if (roles.get(i) == Role.DIMENSION) {
                continue;
            }
            String column = result.columns().get(i);
            for (Map<String, Object> row : result.rows()) {
                Object value = row.get(column);
                if (value != null && !(value instanceof Number)) {
                    throw reject("Scheduled email column '" + column
                            + "' returned a non-numeric value; only aggregate counts and measures may be emailed.");
                }
            }
        }
    }

    // ---- Structure ---------------------------------------------------------------------------------------

    private static List<Role> verifyStatement(TsqlSelectParser.SelectStatementContext statement) {
        if (statement.withClause() != null) {
            throw reject("Scheduled report emails cannot use WITH (common table expressions).");
        }
        TsqlSelectParser.QueryExpressionContext expression = statement.queryExpression();
        if (expression.queryTerm().size() != 1 || !expression.setOperator().isEmpty()) {
            throw reject("Scheduled report emails cannot combine queries with UNION, EXCEPT or INTERSECT.");
        }
        TsqlSelectParser.QuerySpecificationContext spec = expression.queryTerm(0).querySpecification();
        if (spec == null) {
            throw reject("Scheduled report emails cannot nest the query in parentheses or a subquery.");
        }
        if (spec.topClause() != null && spec.topClause().INTEGER() == null) {
            throw reject("Scheduled report emails may only use TOP with a plain number.");
        }
        if (spec.fromClause() == null) {
            throw reject("Scheduled report emails must select FROM a reporting view.");
        }
        if (statement.orderByClause() != null && statement.orderByClause().offsetClause() != null) {
            throw reject("Scheduled report emails cannot use OFFSET.");
        }

        verifyFrom(spec.fromClause());

        if (spec.whereClause() != null) {
            checkExpression(spec.whereClause().expression(), Scope.ROW, new Analysis());
        }

        Set<String> grouped = new HashSet<>();
        if (spec.groupByClause() != null) {
            for (TsqlSelectParser.ExpressionContext group : spec.groupByClause().expressionList().expression()) {
                String column = soleColumn(group);
                if (column == null || !DIMENSIONS.contains(column)) {
                    throw reject("Scheduled report emails may only GROUP BY allowlisted summary dimensions, not '"
                            + group.getText() + "'.");
                }
                grouped.add(column);
            }
        }

        // Output columns: a grouped dimension, or an aggregate expression.
        List<TsqlSelectParser.SelectItemContext> items = spec.selectList().selectItem();
        if (items.size() > MAX_COLUMNS) {
            throw new ReportException(
                    ReportException.Kind.INVALID,
                    "A scheduled report email table can have at most " + MAX_COLUMNS + " columns.");
        }
        List<Role> roles = new ArrayList<>(items.size());
        Set<String> outputNames = new HashSet<>();
        boolean anyCount = false;
        for (TsqlSelectParser.SelectItemContext item : items) {
            TsqlSelectParser.ExpressionContext projected;
            String alias = null;
            if (item instanceof TsqlSelectParser.SelectAliasAssignmentContext assign) {
                projected = assign.expression();
                alias = aliasName(assign.columnAlias());
            } else if (item instanceof TsqlSelectParser.SelectExpressionContext selected) {
                projected = selected.expression();
                if (selected.columnAlias() != null) {
                    alias = aliasName(selected.columnAlias());
                }
            } else {
                throw reject("Scheduled report emails cannot use SELECT *; only explicit aggregates and "
                        + "allowlisted dimensions are permitted.");
            }

            String direct = soleColumn(projected);
            if (direct != null) {
                if (!DIMENSIONS.contains(direct) || !grouped.contains(direct)) {
                    throw reject("Scheduled report email column '" + direct
                            + "' is not an allowlisted summary dimension that the query groups by "
                            + "(student PII and other non-summary columns are never emailed).");
                }
                if (alias != null && !alias.equals(direct)) {
                    throw reject("A dimension column cannot be renamed ('" + direct + "' AS '" + alias + "').");
                }
                outputNames.add(direct);
                roles.add(Role.DIMENSION);
                continue;
            }

            Analysis analysis = new Analysis();
            checkExpression(projected, Scope.METRIC, analysis);
            if (analysis.aggregates == 0) {
                throw reject("Scheduled report email projection '" + projected.getText()
                        + "' is not an aggregate count or measure.");
            }
            if (alias != null
                    && (PII_COLUMNS.contains(alias) || DIMENSIONS.contains(alias) || COUNT_DISTINCT_KEYS.contains(alias))) {
                throw reject("Scheduled report email cannot name an aggregate after the column '" + alias + "'.");
            }
            if (alias != null) {
                outputNames.add(alias);
            }
            Role role = isCountAggregate(projected) ? Role.COUNT : Role.METRIC;
            anyCount |= role == Role.COUNT;
            roles.add(role);
        }
        if (!anyCount) {
            throw reject("Scheduled report emails must include a COUNT column so small groups can be suppressed.");
        }

        if (spec.havingClause() != null) {
            checkExpression(spec.havingClause().expression(), Scope.bare(grouped), new Analysis());
        }
        if (statement.orderByClause() != null) {
            Set<String> orderable = new HashSet<>(grouped);
            orderable.addAll(outputNames);
            for (TsqlSelectParser.OrderItemContext order : statement.orderByClause().orderItem()) {
                checkExpression(order.expression(), Scope.bare(orderable), new Analysis());
            }
        }
        return roles;
    }

    private static void verifyFrom(TsqlSelectParser.FromClauseContext from) {
        if (from.tableSource().size() != 1) {
            throw reject("Scheduled report emails may select from one named view, not a comma list of sources.");
        }
        TsqlSelectParser.TableSourceContext source = from.tableSource(0);
        requireNamedTable(source.tableSourceItem());
        for (TsqlSelectParser.JoinPartContext join : source.joinPart()) {
            if (!(join instanceof TsqlSelectParser.JoinOnContext joinOn)) {
                throw reject("Scheduled report emails cannot use CROSS JOIN or APPLY.");
            }
            requireNamedTable(joinOn.tableSourceItem());
            checkExpression(joinOn.expression(), Scope.ROW, new Analysis());
        }
    }

    private static void requireNamedTable(TsqlSelectParser.TableSourceItemContext item) {
        if (!(item instanceof TsqlSelectParser.NamedTableContext)) {
            throw reject("Scheduled report emails can only read named reporting views: no derived table, VALUES, "
                    + "table function, table variable or nested source.");
        }
    }

    // ---- Expressions: default-deny walk ------------------------------------------------------------------

    /** Which columns a position may reference, and whether aggregates are legal there. */
    private record Scope(Kind kind, Set<String> bare) {

        enum Kind {
            /** WHERE and JOIN ON: allowlisted dimension/measure columns, no aggregates. */
            ROW,
            /** SELECT metric: columns only inside an aggregate. */
            METRIC,
            /** HAVING / ORDER BY: aggregates, plus the listed bare names. */
            BARE,
            /** Directly inside SUM/AVG: measure columns only. */
            MEASURE_ARG,
            /** Directly inside COUNT(DISTINCT ...): dimensions, measures and keys. */
            COUNT_DISTINCT_ARG
        }

        static final Scope ROW = new Scope(Kind.ROW, Set.of());
        static final Scope METRIC = new Scope(Kind.METRIC, Set.of());
        static final Scope MEASURE_ARG = new Scope(Kind.MEASURE_ARG, Set.of());
        static final Scope COUNT_DISTINCT_ARG = new Scope(Kind.COUNT_DISTINCT_ARG, Set.of());

        static Scope bare(Set<String> names) {
            return new Scope(Kind.BARE, Set.copyOf(names));
        }

        boolean insideAggregate() {
            return kind == Kind.MEASURE_ARG || kind == Kind.COUNT_DISTINCT_ARG;
        }
    }

    private static final class Analysis {
        int aggregates;
    }

    private static void checkExpression(ParseTree node, Scope scope, Analysis analysis) {
        if (node instanceof TerminalNode) {
            return;
        }
        if (node instanceof TsqlSelectParser.ExistsPredicateContext
                || node instanceof TsqlSelectParser.QuantifiedPredicateContext
                || node instanceof TsqlSelectParser.ScalarSubqueryContext) {
            throw reject("Scheduled report emails cannot use subqueries (EXISTS, ANY/ALL, scalar).");
        }
        if (node instanceof TsqlSelectParser.InPredicateContext in && in.subquery() != null) {
            throw reject("Scheduled report emails cannot use IN (subquery).");
        }
        if (node instanceof TsqlSelectParser.VariableReferenceContext) {
            throw reject("Scheduled report emails cannot use variables.");
        }
        if (node instanceof TsqlSelectParser.ColumnReferenceContext column) {
            checkColumn(column, scope);
            return;
        }
        if (node instanceof TsqlSelectParser.FunctionCallContext call) {
            checkFunction(call, scope, analysis);
            return;
        }
        if (node instanceof TsqlSelectParser.CastExpressionContext cast) {
            // The target data type is a type name, not data.
            checkExpression(cast.expression(), scope, analysis);
            return;
        }
        if (node instanceof TsqlSelectParser.SearchedCaseExpressionContext searched) {
            checkCase(searched.children, scope, analysis);
            return;
        }
        if (node instanceof TsqlSelectParser.SimpleCaseExpressionContext simpleCase) {
            checkCase(simpleCase.children, scope, analysis);
            return;
        }
        for (int i = 0; i < node.getChildCount(); i++) {
            checkExpression(node.getChild(i), scope, analysis);
        }
    }

    /**
     * A CASE chooses a value by a row filter: its WHEN conditions (and a simple CASE's operand) are row filters
     * over allowlisted columns, whatever the surrounding position; its THEN/ELSE results keep the position's scope.
     */
    private static void checkCase(List<ParseTree> children, Scope scope, Analysis analysis) {
        Scope condition = scope.insideAggregate() || scope.kind() == Scope.Kind.ROW ? Scope.ROW : scope;
        // Position in CASE [operand] (WHEN condition THEN result)+ [ELSE result] END.
        final int operandOrCondition = 0;
        final int result = 1;
        int position = operandOrCondition;
        for (ParseTree child : children) {
            if (child instanceof TerminalNode terminal) {
                int type = terminal.getSymbol().getType();
                if (type == TsqlSelectLexer.WHEN) {
                    position = operandOrCondition;
                } else if (type == TsqlSelectLexer.THEN || type == TsqlSelectLexer.ELSE) {
                    position = result;
                }
                continue;
            }
            checkExpression(child, position == result ? scope : condition, analysis);
        }
    }

    private static void checkColumn(TsqlSelectParser.ColumnReferenceContext reference, Scope scope) {
        String column = lastIdentifier(reference.multiPartName());
        boolean allowed =
                switch (scope.kind()) {
                    case ROW -> DIMENSIONS.contains(column) || MEASURES.contains(column);
                    case MEASURE_ARG -> MEASURES.contains(column);
                    case COUNT_DISTINCT_ARG ->
                            DIMENSIONS.contains(column) || MEASURES.contains(column) || COUNT_DISTINCT_KEYS.contains(column);
                    case BARE -> scope.bare().contains(column);
                    case METRIC -> false;
                };
        if (!allowed) {
            throw reject("Scheduled report emails cannot reference column '" + column + "' here: student PII and "
                    + "other non-summary columns are refused; only allowlisted summary dimensions and measures may "
                    + "appear, and measures only inside SUM/AVG.");
        }
    }

    private static void checkFunction(TsqlSelectParser.FunctionCallContext call, Scope scope, Analysis analysis) {
        if (call.overClause() != null) {
            throw reject("Scheduled report emails cannot use window functions (OVER).");
        }
        if (call.withinGroup() != null) {
            throw reject("Scheduled report emails cannot use WITHIN GROUP.");
        }
        if (call.functionName().LEFT() != null
                || call.functionName().RIGHT() != null
                || call.functionName().multiPartName().identifier().size() != 1) {
            throw reject("Scheduled report emails cannot call that function.");
        }
        String name = lastIdentifier(call.functionName().multiPartName());
        boolean count = name.equals("count") || name.equals("count_big");
        boolean sumAvg = name.equals("sum") || name.equals("avg");

        if (count || sumAvg) {
            if (scope.kind() == Scope.Kind.ROW) {
                throw reject("Aggregates cannot be used in a WHERE or JOIN condition.");
            }
            if (scope.insideAggregate()) {
                throw reject("Aggregates cannot be nested.");
            }
            analysis.aggregates++;
            if (count) {
                checkCount(call);
            } else {
                if (call.DISTINCT() != null || call.ALL() != null || call.STAR() != null
                        || call.expressionList() == null || call.expressionList().expression().size() != 1) {
                    throw reject("SUM and AVG take exactly one measure expression.");
                }
                checkExpression(call.expressionList().expression(0), Scope.MEASURE_ARG, analysis);
            }
            return;
        }
        if (!SCALAR_FUNCTIONS.contains(name)) {
            throw reject("Scheduled report emails cannot call function '" + name + "'.");
        }
        if (call.DISTINCT() != null || call.ALL() != null || call.STAR() != null) {
            throw reject("Scheduled report emails cannot call function '" + name + "' that way.");
        }
        if (call.expressionList() != null) {
            checkExpression(call.expressionList(), scope, analysis);
        }
    }

    /** COUNT(*), COUNT(1), COUNT(DISTINCT dimension | measure | key). */
    private static void checkCount(TsqlSelectParser.FunctionCallContext call) {
        if (call.STAR() != null) {
            return;
        }
        if (call.ALL() != null || call.expressionList() == null || call.expressionList().expression().size() != 1) {
            throw reject("COUNT takes *, 1 or DISTINCT <column>.");
        }
        TsqlSelectParser.ExpressionContext argument = call.expressionList().expression(0);
        if (call.DISTINCT() == null) {
            if (!argument.getText().equals("1")) {
                throw reject("COUNT takes *, 1 or DISTINCT <column>.");
            }
            return;
        }
        String column = soleColumn(argument);
        if (column == null) {
            throw reject("COUNT(DISTINCT ...) takes a single column.");
        }
        checkExpression(argument, Scope.COUNT_DISTINCT_ARG, new Analysis());
    }

    /** Whether the expression is, once parentheses and CASTs are peeled, one COUNT aggregate. */
    private static boolean isCountAggregate(ParseTree expression) {
        ParseTree node = expression;
        while (true) {
            if (node instanceof TsqlSelectParser.ParenthesizedPrimaryContext paren) {
                node = paren.expression();
            } else if (node instanceof TsqlSelectParser.CastExpressionContext cast) {
                node = cast.expression();
            } else if (node instanceof TsqlSelectParser.FunctionCallContext call) {
                String name = lastIdentifier(call.functionName().multiPartName());
                return name.equals("count") || name.equals("count_big");
            } else if (node.getChildCount() == 1) {
                node = node.getChild(0);
            } else {
                return false;
            }
        }
    }

    // ---- Names ---------------------------------------------------------------------------------------------

    /** The normalized column name when {@code expression} is exactly one bare column reference. */
    private static String soleColumn(ParseTree expression) {
        ParseTree node = expression;
        while (node.getChildCount() == 1 && !(node instanceof TsqlSelectParser.ColumnReferenceContext)) {
            node = node.getChild(0);
        }
        if (node instanceof TsqlSelectParser.ColumnReferenceContext column) {
            return lastIdentifier(column.multiPartName());
        }
        return null;
    }

    private static String lastIdentifier(TsqlSelectParser.MultiPartNameContext name) {
        List<TsqlSelectParser.IdentifierContext> parts = name.identifier();
        return normalizeIdentifier(parts.getLast());
    }

    private static String aliasName(TsqlSelectParser.ColumnAliasContext alias) {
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

    private static ReportException reject(String message) {
        return new ReportException(ReportException.Kind.PII_REJECTED, message);
    }
}
