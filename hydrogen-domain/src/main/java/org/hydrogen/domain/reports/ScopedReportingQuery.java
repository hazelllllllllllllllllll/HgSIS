package org.hydrogen.domain.reports;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.reporting.engine.ReportingOutcome;
import org.hydrogen.reporting.engine.ReportingQueryExecutor;
import org.hydrogen.reporting.engine.ReportingRows;
import org.hydrogen.reporting.engine.SqlEngineShapeVerifier;
import org.hydrogen.reporting.engine.ValidatedReportingRunner;
import org.hydrogen.reporting.tsql.ValidationPolicy;

/**
 * Runs SQL Hydrogen did not write (a block report, an Ask AI tool call, a scheduled count-only email) as
 * {@code sis_query} on ONE dedicated, never-pooled connection, behind both reporting checks:
 *
 * <ol>
 *   <li>layer 1, the T-SQL allowlist validator, then layer 2, {@link SqlEngineShapeVerifier}
 *       ({@code sys.dm_exec_describe_first_result_set}), both through {@link ValidatedReportingRunner};
 *   <li>the describe call and the query itself share the same session: {@code sis_user_id} (and, for Ask AI,
 *       {@code sis_ai_mode = 1}) set read-only, then {@code EXECUTE AS USER = 'sis_query' WITH NO REVERT};
 *   <li>the query runs with {@code OPTION (MAXDOP 1)}, a timeout and {@link java.sql.Statement#setMaxRows}
 *       of {@code maxRows + 1}, so an oversized result set is never materialized in memory.
 * </ol>
 */
public final class ScopedReportingQuery {

    static final String SET_SESSION_USER =
            "EXEC sys.sp_set_session_context @key = N'sis_user_id', @value = ?, @read_only = 1";
    static final String SET_AI_MODE =
            "EXEC sys.sp_set_session_context @key = N'sis_ai_mode', @value = 1, @read_only = 1";
    static final String BECOME_SIS_QUERY = "EXECUTE AS USER = 'sis_query' WITH NO REVERT";
    private static final String MAXDOP_ONE = "OPTION (MAXDOP 1)";

    /** A describe result never has more rows than the query has columns; this only bounds a misbehaving server. */
    private static final int DESCRIBE_MAX_ROWS = 2_000;

    private static final Pattern TRAILING_OPTION =
            Pattern.compile("\\bOPTION\\s*\\(([^()]*)\\)$", Pattern.CASE_INSENSITIVE);
    private static final Pattern MAXDOP = Pattern.compile("\\bMAXDOP\\s+(\\d+)\\b", Pattern.CASE_INSENSITIVE);

    /**
     * @param truncated whether the query had more than {@code maxRows} rows; {@code rows} then holds the
     *     first {@code maxRows} of them
     */
    public record Result(
            String normalizedSql,
            List<String> referencedViews,
            List<String> columns,
            List<Map<String, Object>> rows,
            boolean truncated,
            long elapsedMs) {

        public Result {
            Objects.requireNonNull(normalizedSql, "normalizedSql");
            referencedViews = List.copyOf(referencedViews);
            columns = List.copyOf(columns);
            rows = List.copyOf(rows);
        }
    }

    /** Layer 1 or layer 2 refused the query; nothing ran. */
    public static final class Rejected extends RuntimeException {

        private static final long serialVersionUID = 1L;

        private final String layer;
        private final String code;
        private final String reason;

        Rejected(String layer, String code, String reason) {
            super("Query rejected by " + layer + " (" + code + "): " + reason);
            this.layer = layer;
            this.code = code;
            this.reason = reason;
        }

        public String layer() {
            return layer;
        }

        /** An {@code ErrorCode} or {@code ShapeFailure} name. */
        public String code() {
            return code;
        }

        public String reason() {
            return reason;
        }
    }

    /** SQL Server refused, cancelled or timed out the query, or no connection could be made. */
    public static final class Failed extends RuntimeException {

        private static final long serialVersionUID = 1L;

        private final int sqlErrorCode;
        private final boolean timedOut;

        Failed(String districtSlug, SQLException cause, boolean timedOut) {
            super("Query as sis_query failed for district '" + districtSlug + "' (SQL Server error "
                    + cause.getErrorCode() + ")", cause);
            this.sqlErrorCode = cause.getErrorCode();
            this.timedOut = timedOut;
        }

        Failed(String districtSlug, String problem) {
            super("Query as sis_query failed for district '" + districtSlug + "': " + problem);
            this.sqlErrorCode = 0;
            this.timedOut = false;
        }

        public int sqlErrorCode() {
            return sqlErrorCode;
        }

        public boolean timedOut() {
            return timedOut;
        }
    }

    /**
     * Validates, shape-verifies and runs {@code rawSql} for {@code userId}.
     *
     * @param aiMode also sets {@code sis_ai_mode = 1}, so views that hide clinical data from the AI layer do
     * @param maxRows the most rows to return; one more is fetched only to learn whether the result was cut
     * @throws Rejected if either check refuses the query
     * @throws Failed if SQL Server fails it
     * @throws IllegalArgumentException if the SQL asks for a MAXDOP other than 1
     */
    public Result run(
            TenantDescriptor tenant,
            long userId,
            boolean aiMode,
            ValidationPolicy policy,
            String rawSql,
            Duration timeout,
            int maxRows) {
        Objects.requireNonNull(tenant, "tenant");
        Objects.requireNonNull(policy, "policy");
        Objects.requireNonNull(timeout, "timeout");
        if (maxRows < 1) {
            throw new IllegalArgumentException("maxRows must be positive");
        }
        int timeoutSeconds = timeoutSeconds(timeout);
        String sqlText = rawSql == null ? "" : rawSql;

        long started = System.nanoTime();
        Connection connection = null;
        try {
            // Never pooled: this session is about to be changed in ways that cannot be undone.
            connection = DriverManager.getConnection(tenant.jdbcUrl(), tenant.username(), tenant.password());
            try (PreparedStatement setUser = connection.prepareStatement(SET_SESSION_USER)) {
                setUser.setQueryTimeout(timeoutSeconds);
                setUser.setLong(1, userId);
                setUser.execute();
            }
            if (aiMode) {
                try (PreparedStatement setAi = connection.prepareStatement(SET_AI_MODE)) {
                    setAi.setQueryTimeout(timeoutSeconds);
                    setAi.execute();
                }
            }
            try (Statement become = connection.createStatement()) {
                become.setQueryTimeout(timeoutSeconds);
                become.execute(BECOME_SIS_QUERY);
            }

            SessionExecutor executor = new SessionExecutor(connection, timeoutSeconds, maxRows);
            ReportingOutcome outcome = ValidatedReportingRunner.over(executor).run(sqlText, policy);
            if (outcome instanceof ReportingOutcome.Rejected rejected) {
                throw new Rejected(rejected.layer().name(), rejected.code(), rejected.reason());
            }
            ReportingOutcome.Executed executed = (ReportingOutcome.Executed) outcome;
            List<Map<String, Object>> rows = executed.rows().rows();
            boolean truncated = rows.size() > maxRows;
            List<Map<String, Object>> kept = truncated ? rows.subList(0, maxRows) : rows;
            return new Result(
                    executed.sql(),
                    executed.referencedViews(),
                    executed.rows().columns(),
                    kept,
                    truncated,
                    (System.nanoTime() - started) / 1_000_000);
        } catch (SessionFailure e) {
            throw new Failed(tenant.slug(), e.sql(), isTimeout(e.sql()));
        } catch (SQLException e) {
            throw new Failed(tenant.slug(), e, isTimeout(e));
        } finally {
            discard(connection);
        }
    }

    // ---- The one session both the describe call and the query run on ------------------------------------

    private static final class SessionFailure extends RuntimeException {

        private static final long serialVersionUID = 1L;

        private final transient SQLException sql;

        SessionFailure(SQLException sql) {
            super(sql.getMessage(), sql);
            this.sql = sql;
        }

        SQLException sql() {
            return sql;
        }
    }

    private static final class SessionExecutor implements ReportingQueryExecutor {

        private final Connection connection;
        private final int timeoutSeconds;
        private final int maxRows;

        SessionExecutor(Connection connection, int timeoutSeconds, int maxRows) {
            this.connection = connection;
            this.timeoutSeconds = timeoutSeconds;
            this.maxRows = maxRows;
        }

        @Override
        public ReportingRows query(String sql, List<Object> parameters) {
            try {
                if (SqlEngineShapeVerifier.DESCRIBE_FIRST_RESULT_SET.equals(sql)) {
                    return describe(parameters);
                }
                if (!parameters.isEmpty()) {
                    throw new IllegalArgumentException("Report queries take no bound parameters");
                }
                return run(withMaxdopOne(sql));
            } catch (SQLException e) {
                throw new SessionFailure(e);
            }
        }

        private ReportingRows describe(List<Object> parameters) throws SQLException {
            try (PreparedStatement statement = connection.prepareStatement(SqlEngineShapeVerifier.DESCRIBE_FIRST_RESULT_SET)) {
                statement.setQueryTimeout(timeoutSeconds);
                statement.setMaxRows(DESCRIBE_MAX_ROWS);
                for (int i = 0; i < parameters.size(); i++) {
                    statement.setObject(i + 1, parameters.get(i));
                }
                try (ResultSet resultSet = statement.executeQuery()) {
                    return read(resultSet, DESCRIBE_MAX_ROWS);
                }
            }
        }

        private ReportingRows run(String sql) throws SQLException {
            // A plain Statement: the driver may wrap a prepared statement in sp_executesql.
            try (Statement statement = connection.createStatement()) {
                statement.setQueryTimeout(timeoutSeconds);
                // One row more than the cap, so the caller can tell a cut result from an exact one.
                statement.setMaxRows(maxRows + 1);
                boolean isResultSet = statement.execute(sql);
                while (!isResultSet && statement.getUpdateCount() != -1) {
                    isResultSet = statement.getMoreResults();
                }
                if (!isResultSet) {
                    throw new SQLException("the SQL returned no result set");
                }
                ReportingRows rows;
                try (ResultSet resultSet = statement.getResultSet()) {
                    rows = read(resultSet, maxRows + 1);
                }
                // Read the batch to its end, so an error raised after the first result set is not lost.
                while (statement.getMoreResults() || statement.getUpdateCount() != -1) {
                    // Later results are not returned.
                }
                return rows;
            }
        }

        private static ReportingRows read(ResultSet resultSet, int limit) throws SQLException {
            List<String> columns = columnNames(resultSet.getMetaData());
            List<Map<String, Object>> rows = new ArrayList<>();
            while (rows.size() < limit && resultSet.next()) {
                Map<String, Object> row = new LinkedHashMap<>();
                for (int i = 0; i < columns.size(); i++) {
                    row.put(columns.get(i), resultSet.getObject(i + 1));
                }
                rows.add(row);
            }
            return new ReportingRows(columns, rows);
        }
    }

    /** Column labels made distinct: an unnamed column becomes {@code column_N}, a repeat {@code name_2}. */
    private static List<String> columnNames(ResultSetMetaData metaData) throws SQLException {
        List<String> names = new ArrayList<>();
        Set<String> taken = new HashSet<>();
        for (int i = 1; i <= metaData.getColumnCount(); i++) {
            String label = metaData.getColumnLabel(i);
            String base = label == null || label.isBlank() ? "column_" + i : label;
            String name = base;
            for (int repeat = 2; !taken.add(name); repeat++) {
                name = base + "_" + repeat;
            }
            names.add(name);
        }
        return names;
    }

    /**
     * {@code sql} without trailing semicolons and whitespace, ending in a hint that keeps it on one CPU.
     *
     * @throws IllegalArgumentException if the SQL is blank or its OPTION clause sets another MAXDOP
     */
    static String withMaxdopOne(String sql) {
        int end = sql.length();
        while (end > 0 && (sql.charAt(end - 1) == ';' || Character.isWhitespace(sql.charAt(end - 1)))) {
            end--;
        }
        String body = sql.substring(0, end).stripLeading();
        if (body.isEmpty()) {
            throw new IllegalArgumentException("SQL query cannot be blank.");
        }
        Matcher option = TRAILING_OPTION.matcher(body);
        if (option.find() && !startsInsideLineComment(body, option.start())) {
            String hints = option.group(1);
            if (!hints.contains("--") && !hints.contains("/*")) {
                Matcher maxdop = MAXDOP.matcher(hints);
                if (!maxdop.find()) {
                    return body.substring(0, option.end() - 1).stripTrailing() + ", MAXDOP 1)";
                }
                if (!maxdop.group(1).matches("0*1")) {
                    throw new IllegalArgumentException(
                            "Queries run as sis_query are limited to MAXDOP 1, not MAXDOP " + maxdop.group(1));
                }
                return body;
            }
        }
        return body + "\n" + MAXDOP_ONE;
    }

    private static boolean startsInsideLineComment(String sql, int index) {
        int lineStart = sql.lastIndexOf('\n', index - 1) + 1;
        return sql.substring(lineStart, index).contains("--");
    }

    private static int timeoutSeconds(Duration timeout) {
        if (timeout.isZero() || timeout.isNegative()) {
            throw new IllegalArgumentException("timeout must be positive");
        }
        long seconds = timeout.getSeconds() + (timeout.getNano() > 0 ? 1 : 0);
        return (int) Math.min(seconds, Integer.MAX_VALUE);
    }

    private static boolean isTimeout(SQLException e) {
        String state = e.getSQLState();
        return "HYT00".equals(state)
                || "HYT01".equals(state)
                || (e.getMessage() != null && e.getMessage().toLowerCase(java.util.Locale.ROOT).contains("timed out"));
    }

    private static void discard(Connection connection) {
        if (connection != null) {
            try {
                connection.close();
            } catch (SQLException ignored) {
                // The session is going away either way.
            }
        }
    }
}
