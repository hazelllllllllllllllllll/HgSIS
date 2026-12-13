package org.hydrogen.reporting.tsql;

/**
 * Why {@link TsqlAllowlistValidator} rejected a query. Part of the language-agnostic contract in
 * {@code conformance/vectors/tsql-validator.json}: every implementation must give the same code.
 *
 * <p>When a query breaks several rules, the code comes from the first check that fails, in this order:
 *
 * <ol>
 *   <li>{@link #QUERY_TOO_COMPLEX} for input longer than {@value TsqlAllowlistValidator#MAX_SQL_LENGTH}
 *       characters;
 *   <li>{@link #SYNTAX_ERROR} when the lexer fails (an unterminated string, comment or bracket, or a
 *       character no token accepts);
 *   <li>{@link #EMPTY_QUERY} when nothing but comments, whitespace and one {@code ;} is left;
 *   <li>{@link #SYNTAX_ERROR} for an unterminated block comment the lexer split into {@code /} {@code *};
 *   <li>{@link #QUERY_TOO_COMPLEX} for parentheses nested deeper than
 *       {@value TsqlAllowlistValidator#MAX_NESTING};
 *   <li>a scan of the tokens in source order, where the first offending token decides:
 *       {@link #MULTIPLE_STATEMENTS}, {@link #FORBIDDEN_STATEMENT}, {@link #SELECT_INTO},
 *       {@link #ROWSET_FUNCTION};
 *   <li>the parser: {@link #SYNTAX_ERROR}, or {@link #MULTIPLE_STATEMENTS} for statements run together
 *       without a {@code ;};
 *   <li>a walk of the parse tree in source order, where the first violation decides any of the rest.
 * </ol>
 */
public enum ErrorCode {
    /** Null, blank, comments only, or a lone semicolon. */
    EMPTY_QUERY,
    /** Too long, or nested too deeply to parse safely. */
    QUERY_TOO_COMPLEX,
    /** Not a query the read-only T-SQL grammar describes. */
    SYNTAX_ERROR,
    /** More than one statement. */
    MULTIPLE_STATEMENTS,
    /** A data-changing, schema-changing, procedural or session statement keyword. */
    FORBIDDEN_STATEMENT,
    /** {@code SELECT ... INTO}. */
    SELECT_INTO,
    /** {@code OPENROWSET}, {@code OPENQUERY}, {@code OPENDATASOURCE} and other rowset functions. */
    ROWSET_FUNCTION,
    /** A one-part table name that is not a CTE declared in the query. */
    UNQUALIFIED_TABLE,
    /** A three- or four-part name, which reaches another database or server. */
    CROSS_DATABASE_REFERENCE,
    /** A two-part name whose schema is not on the allowlist ({@code dbo}, {@code sys}, ...). */
    SCHEMA_NOT_ALLOWED,
    /** A {@code restricted.*} view when the caller's policy does not allow them. */
    RESTRICTED_SCHEMA_DENIED,
    /** A {@code #temp} or {@code ##global} temporary table. */
    TEMP_TABLE,
    /** A {@code @table} variable used as a table. */
    TABLE_VARIABLE,
    /** A table-valued function in {@code FROM}. */
    TABLE_FUNCTION_NOT_ALLOWED,
    /** A table hint other than a read-only isolation hint such as {@code NOLOCK}. */
    TABLE_HINT_NOT_ALLOWED,
    /** A function that reveals the server, session or permissions, or a schema-qualified function. */
    FORBIDDEN_FUNCTION,
    /** A {@code @variable} or {@code @@global} in an expression. */
    VARIABLE_NOT_ALLOWED,
    /** An {@code OPTION (...)} hint other than {@code MAXDOP 1}, {@code RECOMPILE} or a bounded {@code MAXRECURSION}. */
    QUERY_HINT_NOT_ALLOWED
}
