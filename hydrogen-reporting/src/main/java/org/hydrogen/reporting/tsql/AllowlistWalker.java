package org.hydrogen.reporting.tsql;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import org.antlr.v4.runtime.ParserRuleContext;
import org.antlr.v4.runtime.Token;
import org.antlr.v4.runtime.tree.TerminalNode;
import org.hydrogen.reporting.tsql.TsqlAllowlistValidator.Rejection;
import org.hydrogen.reporting.tsql.grammar.TsqlSelectLexer;
import org.hydrogen.reporting.tsql.grammar.TsqlSelectParser;
import org.hydrogen.reporting.tsql.grammar.TsqlSelectParserBaseVisitor;

/**
 * Walks one parsed statement in source order and throws a {@link Rejection} at the first table,
 * function, variable or hint the allowlist does not permit. Collects the views it names. Single use.
 */
final class AllowlistWalker extends TsqlSelectParserBaseVisitor<Void> {

    static final Set<String> ALLOWED_SCHEMAS = Set.of(
            "reporting",
            "reporting_plans",
            "reporting_health",
            "reporting_transportation",
            "reporting_cafeteria",
            "reporting_fees",
            "reporting_counseling",
            "reporting_assets",
            "reporting_integrations");
    static final Set<String> AI_ALLOWED_SCHEMAS = Set.of("reporting");
    static final String RESTRICTED_SCHEMA = "restricted";

    /** Read-only isolation hints. Locking hints (TABLOCKX, UPDLOCK, HOLDLOCK ...) could block writers. */
    static final Set<String> ALLOWED_TABLE_HINTS = Set.of("nolock", "readuncommitted", "readcommitted");

    /** Called without parentheses, so they parse as a column name. */
    static final Set<String> NILADIC_FUNCTIONS = Set.of("system_user", "session_user", "current_user", "user");

    /** Functions that reveal the login, server, database, metadata, permissions or session. */
    static final Set<String> FORBIDDEN_FUNCTIONS = Set.of(
            "suser_name", "suser_sname", "suser_id", "suser_sid", "original_login", "user_name", "user_id",
            "system_user", "session_user", "current_user", "user",
            "host_name", "host_id", "app_name", "db_name", "db_id", "original_db_name", "database_principal_id",
            "serverproperty", "publishingservername", "is_objectsigned",
            "has_perms_by_name", "has_dbaccess", "permissions", "session_context", "context_info",
            "is_member", "is_rolemember", "is_srvrolemember", "pwdcompare", "pwdencrypt",
            "object_id", "object_name", "object_schema_name", "object_definition", "schema_id", "schema_name",
            "col_name", "col_length", "index_col", "stats_date", "type_id", "type_name",
            "file_id", "file_idex", "file_name",
            "filegroup_id", "filegroup_name", "ident_current", "ident_incr", "ident_seed",
            "certencoded", "certprivatekey", "cert_id", "asymkey_id", "symkey_id", "key_id", "key_guid", "key_name",
            "current_request_id", "current_transaction_id", "xact_state", "min_active_rowversion",
            "eventdata", "applock_mode", "applock_test", "get_filestream_transaction_context",
            "openrowset", "openquery", "opendatasource", "openxml",
            "freetexttable", "containstable", "changetable");

    private static final List<String> FORBIDDEN_FUNCTION_PREFIXES =
            List.of("sp_", "xp_", "fn_", "dm_", "encryptby", "decryptby", "signby", "verifysignedby");

    private final ValidationPolicy policy;
    private final Set<String> views = new LinkedHashSet<>();
    private Set<String> cteScope = Set.of();

    AllowlistWalker(ValidationPolicy policy) {
        this.policy = policy;
    }

    List<String> referencedViews() {
        return List.copyOf(views);
    }

    // ---- Scope -------------------------------------------------------------------------------

    /**
     * T-SQL allows WITH only at the top of a statement. A CTE is in scope in its own body (that is
     * what makes it recursive) and in every CTE after it; the main query sees them all.
     */
    @Override
    public Void visitSelectStatement(TsqlSelectParser.SelectStatementContext ctx) {
        if (ctx.withClause() != null) {
            Set<String> scope = new HashSet<>();
            for (TsqlSelectParser.CommonTableExpressionContext cte : ctx.withClause().commonTableExpression()) {
                scope.add(Identifiers.normalize(cte.identifier()));
                cteScope = Set.copyOf(scope);
                visit(cte.subquery());
            }
            cteScope = Set.copyOf(scope);
        }
        visit(ctx.queryExpression());
        if (ctx.orderByClause() != null) {
            visit(ctx.orderByClause());
        }
        if (ctx.optionClause() != null) {
            visit(ctx.optionClause());
        }
        return null;
    }

    // ---- Tables ------------------------------------------------------------------------------

    @Override
    public Void visitNamedTable(TsqlSelectParser.NamedTableContext ctx) {
        TsqlSelectParser.TableNameContext name = ctx.tableName();
        List<TsqlSelectParser.TableNamePartContext> parts = name.tableNamePart();
        int partCount = name.DOT().size() + 1;
        String written = name.getText();

        if (partCount >= 3) {
            throw reject(ErrorCode.CROSS_DATABASE_REFERENCE, ctx,
                    "Cross-database reference '" + written + "' is not allowed. Use a two-part reporting.view name.");
        }
        if (parts.size() != partCount) {
            // ".object": two parts, the schema left empty, which SQL Server resolves to the default (dbo).
            throw reject(ErrorCode.SCHEMA_NOT_ALLOWED, ctx, "'" + written
                    + "' has no schema. Queries may read only reporting and reporting_plans views.");
        }
        if (partCount == 1) {
            TsqlSelectParser.TableNamePartContext only = parts.getFirst();
            if (only.TEMP_ID() != null) {
                throw reject(ErrorCode.TEMP_TABLE, ctx, "Temporary table '" + written + "' is not allowed.");
            }
            if (!cteScope.contains(Identifiers.normalize(only.identifier()))) {
                throw reject(ErrorCode.UNQUALIFIED_TABLE, ctx, "Table '" + written
                        + "' must be written as a two-part reporting view name, such as reporting.students.");
            }
        } else {
            String schema = Identifiers.normalize(parts.get(0));
            String object = Identifiers.normalize(parts.get(1));
            if (schema.equals(RESTRICTED_SCHEMA)) {
                if (!policy.allowRestricted() || policy.reportingSchemaOnly()) {
                    throw reject(ErrorCode.RESTRICTED_SCHEMA_DENIED, ctx,
                            "Restricted special education records are available only to case managers and the "
                                    + "special education director.");
                }
            } else if (policy.reportingSchemaOnly()) {
                if (!AI_ALLOWED_SCHEMAS.contains(schema)) {
                    throw reject(ErrorCode.SCHEMA_NOT_ALLOWED, ctx, "'" + written
                            + "' is not available to the AI assistant. AI queries may read only reporting.* views.");
                }
            } else if (!ALLOWED_SCHEMAS.contains(schema)) {
                throw reject(ErrorCode.SCHEMA_NOT_ALLOWED, ctx, "'" + written
                        + "' is not available. Queries may read only reporting and reporting_plans views.");
            }
            if (parts.get(1).TEMP_ID() != null) {
                throw reject(ErrorCode.TEMP_TABLE, ctx, "Temporary table '" + written + "' is not allowed.");
            }
            views.add(schema + "." + object);
        }

        if (ctx.tableHints() != null) {
            for (TsqlSelectParser.IdentifierContext hint : ctx.tableHints().identifier()) {
                if (!ALLOWED_TABLE_HINTS.contains(Identifiers.normalize(hint))) {
                    throw reject(ErrorCode.TABLE_HINT_NOT_ALLOWED, hint,
                            "Table hint " + hint.getText() + " is not allowed; only NOLOCK, READUNCOMMITTED and "
                                    + "READCOMMITTED are.");
                }
            }
        }
        return null;
    }

    @Override
    public Void visitTableFunction(TsqlSelectParser.TableFunctionContext ctx) {
        throw reject(ErrorCode.TABLE_FUNCTION_NOT_ALLOWED, ctx,
                "Table-valued function '" + ctx.tableName().getText() + "' is not allowed; read reporting views.");
    }

    @Override
    public Void visitTableVariable(TsqlSelectParser.TableVariableContext ctx) {
        throw reject(ErrorCode.TABLE_VARIABLE, ctx, "Table variable '" + ctx.LOCAL_ID().getText() + "' is not allowed.");
    }

    // ---- Expressions -------------------------------------------------------------------------

    @Override
    public Void visitFunctionCall(TsqlSelectParser.FunctionCallContext ctx) {
        TsqlSelectParser.MultiPartNameContext qualified = ctx.functionName().multiPartName();
        if (qualified != null) {
            if (qualified.identifier().size() > 1) {
                throw reject(ErrorCode.FORBIDDEN_FUNCTION, ctx, "Function '" + qualified.getText()
                        + "' is not allowed: only built-in functions may be called, without a schema.");
            }
            String name = Identifiers.normalize(qualified.identifier(0));
            if (isForbiddenFunction(name)) {
                throw reject(ErrorCode.FORBIDDEN_FUNCTION, ctx, "Function '" + qualified.getText() + "' is not allowed.");
            }
        }
        // The name is checked; walk only the arguments, WITHIN GROUP and OVER.
        for (int i = 1; i < ctx.getChildCount(); i++) {
            ctx.getChild(i).accept(this);
        }
        return null;
    }

    @Override
    public Void visitColumnReference(TsqlSelectParser.ColumnReferenceContext ctx) {
        List<TsqlSelectParser.IdentifierContext> parts = ctx.multiPartName().identifier();
        if (parts.size() == 1 && parts.getFirst().ID() != null
                && NILADIC_FUNCTIONS.contains(parts.getFirst().getText().toLowerCase(Locale.ROOT))) {
            throw reject(ErrorCode.FORBIDDEN_FUNCTION, ctx, "Function '" + ctx.getText() + "' is not allowed.");
        }
        return null;
    }

    @Override
    public Void visitVariableReference(TsqlSelectParser.VariableReferenceContext ctx) {
        throw reject(ErrorCode.VARIABLE_NOT_ALLOWED, ctx, "Variable '" + ctx.getText() + "' is not allowed.");
    }

    // ---- OPTION (...) ------------------------------------------------------------------------

    @Override
    public Void visitQueryHint(TsqlSelectParser.QueryHintContext ctx) {
        List<String> words = new ArrayList<>();
        for (TsqlSelectParser.IdentifierContext word : ctx.identifier()) {
            words.add(Identifiers.normalize(word));
        }
        String hint = String.join(" ", words);
        Long value = ctx.INTEGER() == null ? null : parseOrNull(ctx.INTEGER());
        boolean allowed = switch (hint) {
            case "maxdop" -> value != null && value == 1;
            case "recompile" -> value == null && ctx.INTEGER() == null;
            case "maxrecursion" -> value != null && value >= 1 && value <= 32_767;
            default -> false;
        };
        if (!allowed) {
            throw reject(ErrorCode.QUERY_HINT_NOT_ALLOWED, ctx, "Query hint '" + spaced(ctx)
                    + "' is not allowed; only MAXDOP 1, RECOMPILE and MAXRECURSION 1-32767 are.");
        }
        return null;
    }

    // ---- Helpers -----------------------------------------------------------------------------

    static boolean isForbiddenFunction(String name) {
        if (FORBIDDEN_FUNCTIONS.contains(name) || name.contains("property")) {
            return true;
        }
        for (String prefix : FORBIDDEN_FUNCTION_PREFIXES) {
            if (name.startsWith(prefix)) {
                return true;
            }
        }
        return false;
    }

    private static Long parseOrNull(TerminalNode integer) {
        try {
            return Long.parseLong(integer.getText());
        } catch (NumberFormatException tooLarge) {
            return null;
        }
    }

    private static String spaced(ParserRuleContext ctx) {
        StringBuilder text = new StringBuilder();
        for (int i = 0; i < ctx.getChildCount(); i++) {
            if (i > 0) {
                text.append(' ');
            }
            text.append(ctx.getChild(i).getText());
        }
        return text.toString();
    }

    private static Rejection reject(ErrorCode code, ParserRuleContext where, String reason) {
        Token start = where.getStart();
        return new Rejection(code, reason + " (" + TsqlAllowlistValidator.at(start) + ")");
    }

    /** Identifier text as SQL Server compares it under a case-insensitive collation. */
    static final class Identifiers {

        private Identifiers() {}

        static String normalize(TsqlSelectParser.TableNamePartContext part) {
            return part.TEMP_ID() != null
                    ? part.TEMP_ID().getText().toLowerCase(Locale.ROOT)
                    : normalize(part.identifier());
        }

        /** Strips {@code []} or {@code ""} (undoing {@code ]]} / {@code ""} escapes) and lowercases. */
        static String normalize(TsqlSelectParser.IdentifierContext identifier) {
            String text = identifier.getText();
            int type = identifier.getStart().getType();
            if (type == TsqlSelectLexer.BRACKET_ID) {
                text = text.substring(1, text.length() - 1).replace("]]", "]");
            } else if (type == TsqlSelectLexer.DQUOTE_ID) {
                text = text.substring(1, text.length() - 1).replace("\"\"", "\"");
            }
            return text.toLowerCase(Locale.ROOT);
        }
    }
}
