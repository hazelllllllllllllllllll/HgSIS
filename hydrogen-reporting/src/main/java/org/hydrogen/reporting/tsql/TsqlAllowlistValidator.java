package org.hydrogen.reporting.tsql;

import static org.hydrogen.reporting.tsql.grammar.TsqlSelectLexer.*;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.OptionalInt;
import java.util.Set;
import org.antlr.v4.runtime.BailErrorStrategy;
import org.antlr.v4.runtime.BaseErrorListener;
import org.antlr.v4.runtime.CharStreams;
import org.antlr.v4.runtime.CodePointCharStream;
import org.antlr.v4.runtime.CommonTokenStream;
import org.antlr.v4.runtime.RecognitionException;
import org.antlr.v4.runtime.Recognizer;
import org.antlr.v4.runtime.Token;
import org.antlr.v4.runtime.atn.PredictionMode;
import org.antlr.v4.runtime.misc.Interval;
import org.antlr.v4.runtime.misc.ParseCancellationException;
import org.hydrogen.reporting.tsql.grammar.TsqlSelectLexer;
import org.hydrogen.reporting.tsql.grammar.TsqlSelectParser;

/**
 * Layer 1 of the reporting SQL boundary: decides whether SQL Hydrogen did not write (a {@code /data}
 * query, a custom report, SQL from the AI layer) is a single read-only {@code SELECT} over the
 * reporting views, before it goes anywhere near SQL Server.
 *
 * <p>It is an allowlist, and fails closed: the query is lexed and parsed with a grammar that describes
 * only plain queries (see {@code TsqlSelectParser.g4}), so anything that grammar does not describe is
 * rejected, and the parse tree is then walked so that every table, function and hint is checked
 * against what is allowed. A table must be a CTE declared in the same query or a two-part
 * {@code reporting.x} / {@code reporting_plans.x} view ({@code restricted.x} only when the
 * {@link ValidationPolicy} says so).
 *
 * <p>This is not the security boundary on its own. {@code SqlEngineShapeVerifier} asks SQL Server to
 * describe the query, to catch anything this parser and the engine read differently, and the query
 * then runs as {@code sis_query}, which can read nothing but the reporting views. See {@link ErrorCode}
 * for the order checks run in. Thread-safe and stateless.
 */
public final class TsqlAllowlistValidator {

    /** Longest query accepted, in characters. */
    public static final int MAX_SQL_LENGTH = 100_000;

    /** Deepest parenthesis nesting accepted; deeper queries could exhaust the parser's stack. */
    public static final int MAX_NESTING = 128;

    /** Deepest nested block comment accepted ({@code /* /* ... *\/ *\/}). */
    public static final int MAX_COMMENT_NESTING = 64;

    /** Deepest nested {@code CASE ... END} accepted without exhausting parser prediction. */
    public static final int MAX_CASE_NESTING = 32;

    /** Longest run of consecutive unary prefix operators ({@code +}, {@code -}, {@code ~}, {@code NOT}). */
    public static final int MAX_UNARY_CHAIN = 16;

    /** Maximum number of non-whitespace/non-comment tokens accepted in a single query. */
    public static final int MAX_TOKENS = 10_000;

    /** Statement keywords the grammar never accepts, reported by name. {@code INTO} is reported apart. */
    private static final Set<Integer> FORBIDDEN_KEYWORDS = Set.of(
            ALTER, BACKUP, BEGIN, BREAK, BULK, CHECKPOINT, CLOSE, COMMIT, CONTINUE, CREATE, CURSOR, DBCC,
            DEALLOCATE, DECLARE, DELETE, DENY, DROP, EXEC, EXECUTE, GOTO, GRANT, IF, INSERT, KILL, MERGE,
            OPEN, PRINT, RAISERROR, READTEXT, RECONFIGURE, RESTORE, RETURN, REVERT, REVOKE, ROLLBACK, SAVE,
            SET, SETUSER, SHUTDOWN, THROW, TRAN, TRANSACTION, TRUNCATE, TRY, UPDATE, UPDATETEXT, USE,
            WAITFOR, WHILE, WRITETEXT);

    /** Functions that read another server, database, file or change-tracking store as a table. */
    private static final Set<String> ROWSET_FUNCTIONS = Set.of(
            "OPENROWSET", "OPENQUERY", "OPENDATASOURCE", "OPENXML", "FREETEXTTABLE", "CONTAINSTABLE",
            "CHANGETABLE");

    public ValidationResult validate(String sql) {
        return validate(sql, ValidationPolicy.DEFAULT);
    }

    public ValidationResult validate(String sql, ValidationPolicy policy) {
        if (policy == null) {
            policy = ValidationPolicy.DEFAULT;
        }
        if (sql == null) {
            return ValidationResult.rejected(ErrorCode.EMPTY_QUERY, "Query cannot be blank.");
        }
        if (sql.length() > MAX_SQL_LENGTH) {
            return ValidationResult.rejected(ErrorCode.QUERY_TOO_COMPLEX,
                    "Query is longer than " + MAX_SQL_LENGTH + " characters.");
        }
        try {
            return check(sql, policy);
        } catch (Rejection rejection) {
            return ValidationResult.rejected(rejection.code, rejection.getMessage());
        } catch (StackOverflowError tooDeep) {
            return ValidationResult.rejected(ErrorCode.QUERY_TOO_COMPLEX, "Query is nested too deeply to check.");
        } catch (RuntimeException unexpected) {
            // Fail closed: a query this class cannot finish checking is never accepted.
            return ValidationResult.rejected(ErrorCode.SYNTAX_ERROR, "Query could not be checked: " + unexpected);
        }
    }

    private static ValidationResult check(String sql, ValidationPolicy policy) {
        checkBlockComments(sql);
        CodePointCharStream input = CharStreams.fromString(sql);
        TsqlSelectLexer lexer = new TsqlSelectLexer(input);
        lexer.removeErrorListeners();
        lexer.addErrorListener(ThrowingErrorListener.INSTANCE);
        CommonTokenStream tokens = new CommonTokenStream(lexer);
        tokens.fill();

        List<Token> code = new ArrayList<>();
        for (Token token : tokens.getTokens()) {
            if (token.getChannel() == Token.DEFAULT_CHANNEL && token.getType() != Token.EOF) {
                code.add(token);
            }
        }
        Token trailingSemicolon = null;
        if (!code.isEmpty() && code.getLast().getType() == SEMI) {
            trailingSemicolon = code.removeLast();
        }
        if (code.isEmpty()) {
            throw new Rejection(ErrorCode.EMPTY_QUERY, "Query cannot be blank.");
        }
        scanTokens(code);

        TsqlSelectParser.BatchContext batch = parse(tokens);
        if (batch.selectStatement().size() > 1) {
            throw new Rejection(ErrorCode.MULTIPLE_STATEMENTS, "Only a single SELECT statement is allowed.");
        }

        TsqlSelectParser.SelectStatementContext statement = batch.selectStatement(0);
        AllowlistWalker walker = new AllowlistWalker(policy);
        walker.visit(statement);

        return ValidationResult.accepted(
                normalizedSql(sql, input, trailingSemicolon),
                walker.referencedViews(),
                projectedColumnCount(statement.queryExpression()));
    }

    /**
     * Parses in ANTLR's fast SLL mode first and, only if that fails, again in full LL mode, which is
     * exact but slower. Either way the first error rejects: nothing is recovered from.
     */
    private static TsqlSelectParser.BatchContext parse(CommonTokenStream tokens) {
        TsqlSelectParser parser = new TsqlSelectParser(tokens);
        parser.removeErrorListeners();
        parser.setErrorHandler(new BailErrorStrategy());
        parser.getInterpreter().setPredictionMode(PredictionMode.SLL);
        try {
            return parser.batch();
        } catch (ParseCancellationException sllFailed) {
            tokens.seek(0);
            parser.reset();
            parser.addErrorListener(ThrowingErrorListener.INSTANCE);
            parser.getInterpreter().setPredictionMode(PredictionMode.LL);
            try {
                return parser.batch();
            } catch (ParseCancellationException e) {
                throw new Rejection(ErrorCode.SYNTAX_ERROR, "Invalid SQL syntax" + describe(e.getCause()) + ".");
            }
        }
    }

    /**
     * Linear {@code O(N)} pre-lex scan ensuring nested {@code /* ... *\/} block comments are bounded
     * in depth and properly terminated before ANTLR lexes the input.
     */
    private static void checkBlockComments(String sql) {
        int len = sql.length();
        int i = 0;
        int commentDepth = 0;
        while (i < len) {
            char c = sql.charAt(i);
            if (commentDepth > 0) {
                if (c == '/' && i + 1 < len && sql.charAt(i + 1) == '*') {
                    commentDepth++;
                    if (commentDepth > MAX_COMMENT_NESTING) {
                        throw new Rejection(ErrorCode.QUERY_TOO_COMPLEX,
                                "Query nests block comments deeper than " + MAX_COMMENT_NESTING + " levels.");
                    }
                    i += 2;
                } else if (c == '*' && i + 1 < len && sql.charAt(i + 1) == '/') {
                    commentDepth--;
                    i += 2;
                } else {
                    i++;
                }
                continue;
            }
            if (c == '/' && i + 1 < len && sql.charAt(i + 1) == '*') {
                commentDepth = 1;
                i += 2;
            } else if (c == '-' && i + 1 < len && sql.charAt(i + 1) == '-') {
                i += 2;
                while (i < len && sql.charAt(i) != '\n' && sql.charAt(i) != '\r') {
                    i++;
                }
            } else if (c == '\'') {
                i++;
                while (i < len) {
                    if (sql.charAt(i) == '\'') {
                        if (i + 1 < len && sql.charAt(i + 1) == '\'') {
                            i += 2;
                        } else {
                            i++;
                            break;
                        }
                    } else {
                        i++;
                    }
                }
            } else if (c == '[') {
                i++;
                while (i < len) {
                    if (sql.charAt(i) == ']') {
                        if (i + 1 < len && sql.charAt(i + 1) == ']') {
                            i += 2;
                        } else {
                            i++;
                            break;
                        }
                    } else {
                        i++;
                    }
                }
            } else if (c == '"') {
                i++;
                while (i < len) {
                    if (sql.charAt(i) == '"') {
                        if (i + 1 < len && sql.charAt(i + 1) == '"') {
                            i += 2;
                        } else {
                            i++;
                            break;
                        }
                    } else {
                        i++;
                    }
                }
            } else {
                i++;
            }
        }
        if (commentDepth > 0) {
            throw new Rejection(ErrorCode.SYNTAX_ERROR, "Invalid SQL syntax: unterminated /* comment.");
        }
    }

    /** Checks every code token in source order; the first offending one decides the error. */
    private static void scanTokens(List<Token> code) {
        if (code.size() > MAX_TOKENS) {
            throw new Rejection(ErrorCode.QUERY_TOO_COMPLEX,
                    "Query contains more than " + MAX_TOKENS + " tokens.");
        }
        int depth = 0;
        int caseDepth = 0;
        int unaryRun = 0;
        for (int i = 0; i < code.size(); i++) {
            Token token = code.get(i);
            int type = token.getType();
            if (type == LPAREN) {
                if (++depth > MAX_NESTING) {
                    throw new Rejection(ErrorCode.QUERY_TOO_COMPLEX,
                            "Query nests parentheses deeper than " + MAX_NESTING + " levels.");
                }
            } else if (type == RPAREN) {
                if (depth > 0) {
                    depth--;
                }
            } else if (type == CASE) {
                if (++caseDepth > MAX_CASE_NESTING) {
                    throw new Rejection(ErrorCode.QUERY_TOO_COMPLEX,
                            "Query nests CASE expressions deeper than " + MAX_CASE_NESTING + " levels.");
                }
            } else if (type == END) {
                if (caseDepth > 0) {
                    caseDepth--;
                }
            }
            if (type == PLUS || type == MINUS || type == TILDE || type == NOT) {
                if (++unaryRun > MAX_UNARY_CHAIN) {
                    throw new Rejection(ErrorCode.QUERY_TOO_COMPLEX,
                            "Query chains more than " + MAX_UNARY_CHAIN + " consecutive unary operators.");
                }
            } else {
                unaryRun = 0;
            }
        }
        for (Token token : code) {
            int type = token.getType();
            if (type == SEMI) {
                throw new Rejection(ErrorCode.MULTIPLE_STATEMENTS, "Only a single SELECT statement is allowed.");
            }
            if (type == INTO) {
                throw new Rejection(ErrorCode.SELECT_INTO, "SELECT INTO is not allowed.");
            }
            if (FORBIDDEN_KEYWORDS.contains(type)) {
                throw new Rejection(ErrorCode.FORBIDDEN_STATEMENT, "Only read-only SELECT queries are allowed ("
                        + token.getText().toUpperCase(Locale.ROOT) + " " + at(token) + ").");
            }
            if (type == ID && ROWSET_FUNCTIONS.contains(token.getText().toUpperCase(Locale.ROOT))) {
                throw new Rejection(ErrorCode.ROWSET_FUNCTION,
                        token.getText().toUpperCase(Locale.ROOT) + " is not allowed: queries may read reporting "
                                + "views only.");
            }
        }
    }

    private static int projectedColumnCountOrMinus(TsqlSelectParser.QueryExpressionContext query) {
        TsqlSelectParser.QueryTermContext first = query.queryTerm(0);
        if (first.querySpecification() == null) {
            return projectedColumnCountOrMinus(first.subquery().queryExpression());
        }
        List<TsqlSelectParser.SelectItemContext> items = first.querySpecification().selectList().selectItem();
        for (TsqlSelectParser.SelectItemContext item : items) {
            if (item instanceof TsqlSelectParser.SelectStarContext
                    || item instanceof TsqlSelectParser.SelectQualifiedStarContext) {
                return -1;
            }
        }
        return items.size();
    }

    private static OptionalInt projectedColumnCount(TsqlSelectParser.QueryExpressionContext query) {
        int count = projectedColumnCountOrMinus(query);
        return count < 0 ? OptionalInt.empty() : OptionalInt.of(count);
    }

    /** The SQL trimmed, without its trailing semicolon; comments around it are kept. */
    private static String normalizedSql(String sql, CodePointCharStream input, Token trailingSemicolon) {
        if (trailingSemicolon == null) {
            return sql.strip();
        }
        String before = trailingSemicolon.getStartIndex() == 0
                ? ""
                : input.getText(Interval.of(0, trailingSemicolon.getStartIndex() - 1));
        String after = trailingSemicolon.getStopIndex() + 1 >= input.size()
                ? ""
                : input.getText(Interval.of(trailingSemicolon.getStopIndex() + 1, input.size() - 1));
        return (before + after).strip();
    }

    static String at(Token token) {
        return "at line " + token.getLine() + ", column " + (token.getCharPositionInLine() + 1);
    }

    private static String describe(Throwable cause) {
        if (cause instanceof RecognitionException recognition && recognition.getOffendingToken() != null) {
            Token token = recognition.getOffendingToken();
            return token.getType() == Token.EOF
                    ? ": the query ends too soon"
                    : ": unexpected '" + token.getText() + "' " + at(token);
        }
        return "";
    }

    /** A rule the query broke. Carries no stack trace: it is control flow, not a fault. */
    static final class Rejection extends RuntimeException {

        private static final long serialVersionUID = 1L;

        final transient ErrorCode code;

        Rejection(ErrorCode code, String reason) {
            super(reason, null, false, false);
            this.code = code;
        }
    }

    /** Turns the first lexer or parser error into a rejection; ANTLR's default would recover and go on. */
    private static final class ThrowingErrorListener extends BaseErrorListener {

        static final ThrowingErrorListener INSTANCE = new ThrowingErrorListener();

        @Override
        public void syntaxError(Recognizer<?, ?> recognizer, Object offendingSymbol, int line, int position,
                String message, RecognitionException e) {
            throw new Rejection(ErrorCode.SYNTAX_ERROR,
                    "Invalid SQL syntax at line " + line + ", column " + (position + 1) + ": " + message + ".");
        }
    }
}
