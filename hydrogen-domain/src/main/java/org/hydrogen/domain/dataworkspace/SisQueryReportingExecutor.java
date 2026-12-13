package org.hydrogen.domain.dataworkspace;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.SQLTimeoutException;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.reporting.engine.ReportingQueryExecutor;
import org.hydrogen.reporting.engine.ReportingRows;

/**
 * Production {@link ReportingQueryExecutor} backed by SQL Server's {@code sis_query} ownership-chained
 * execution boundary.
 *
 * <p>Every call opens a fresh unpooled JDBC connection (preferring the tenant's read replica when configured),
 * sets {@code SESSION_CONTEXT(N'sis_user_id')} read-only, impersonates {@code sis_query WITH NO REVERT} on a
 * plain {@link Statement}, enforces the query timeout, {@code OPTION (MAXDOP 1)}, and row cap, and discards
 * the connection in {@code finally}.
 */
final class SisQueryReportingExecutor implements ReportingQueryExecutor {

    private static final String SET_SESSION_USER =
            "EXEC sys.sp_set_session_context @key = N'sis_user_id', @value = ?, @read_only = 1";
    private static final String BECOME_SIS_QUERY = "EXECUTE AS USER = 'sis_query' WITH NO REVERT";
    private static final String MAXDOP_ONE = "OPTION (MAXDOP 1)";

    private static final Pattern TRAILING_OPTION =
            Pattern.compile("\\bOPTION\\s*\\(([^()]*)\\)$", Pattern.CASE_INSENSITIVE);
    private static final Pattern MAXDOP = Pattern.compile("\\bMAXDOP\\s+(\\d+)\\b", Pattern.CASE_INSENSITIVE);

    private final TenantDescriptor tenant;
    private final long userId;
    private final Duration timeout;
    private final int maxRows;
    private boolean truncated;

    SisQueryReportingExecutor(TenantDescriptor tenant, long userId, Duration timeout, int maxRows) {
        this.tenant = Objects.requireNonNull(tenant, "tenant");
        this.userId = userId;
        this.timeout = Objects.requireNonNull(timeout, "timeout");
        if (timeout.isZero() || timeout.isNegative()) {
            throw new IllegalArgumentException("timeout must be positive");
        }
        if (maxRows < 1) {
            throw new IllegalArgumentException("maxRows must be at least 1");
        }
        this.maxRows = maxRows;
    }

    boolean wasTruncated() {
        return truncated;
    }

    @Override
    public ReportingRows query(String sql, List<Object> parameters) {
        Objects.requireNonNull(sql, "sql");
        List<Object> params = parameters == null ? List.of() : parameters;
        int timeoutSeconds = timeoutSeconds(timeout);
        String jdbcUrl = tenant.hasReplica() ? tenant.replicaJdbcUrl() : tenant.jdbcUrl();

        Connection connection = null;
        try {
            // Never pooled: SESSION_CONTEXT is read-only and EXECUTE AS WITH NO REVERT cannot be undone.
            connection = DriverManager.getConnection(jdbcUrl, tenant.username(), tenant.password());
            try (PreparedStatement setUser = connection.prepareStatement(SET_SESSION_USER)) {
                setUser.setQueryTimeout(timeoutSeconds);
                setUser.setLong(1, userId);
                setUser.execute();
            }
            // Plain Statement so EXECUTE AS persists on the session (sp_executesql reverts on return).
            try (Statement impersonate = connection.createStatement()) {
                impersonate.setQueryTimeout(timeoutSeconds);
                impersonate.execute(BECOME_SIS_QUERY);
            }

            if (!params.isEmpty()) {
                return executeParameterized(connection, sql, params, timeoutSeconds);
            }
            return executeCappedUserQuery(connection, sql, timeoutSeconds);
        } catch (SQLException e) {
            if (isTimeout(e)) {
                throw new SisQueryTimeoutException(timeout, e);
            }
            throw new SisQueryExecutionException(e.getErrorCode(), e);
        } finally {
            discard(connection);
        }
    }

    /** Used by {@code SqlEngineShapeVerifier} to call {@code sys.dm_exec_describe_first_result_set(?, NULL, 0)}. */
    private ReportingRows executeParameterized(
            Connection connection, String sql, List<Object> params, int timeoutSeconds) throws SQLException {
        try (PreparedStatement ps = connection.prepareStatement(sql)) {
            ps.setQueryTimeout(timeoutSeconds);
            for (int i = 0; i < params.size(); i++) {
                Object val = params.get(i);
                if (val instanceof String s) {
                    ps.setNString(i + 1, s);
                } else {
                    ps.setObject(i + 1, val);
                }
            }
            try (ResultSet rs = ps.executeQuery()) {
                return readRows(rs, Integer.MAX_VALUE, false);
            }
        }
    }

    /** Executes the validated user SELECT with {@code OPTION (MAXDOP 1)}, timeout, and {@code maxRows + 1} cap. */
    private ReportingRows executeCappedUserQuery(Connection connection, String sql, int timeoutSeconds)
            throws SQLException {
        String hinted = withMaxdopOne(sql);
        try (Statement stmt = connection.createStatement()) {
            stmt.setEscapeProcessing(false);
            stmt.setQueryTimeout(timeoutSeconds);
            // Fetch at most maxRows + 1 so we can detect truncation without pulling unbounded rows.
            stmt.setMaxRows(maxRows == Integer.MAX_VALUE ? Integer.MAX_VALUE : maxRows + 1);
            boolean isResultSet = stmt.execute(hinted);
            while (!isResultSet && stmt.getUpdateCount() != -1) {
                isResultSet = stmt.getMoreResults();
            }
            if (!isResultSet) {
                throw new SisQueryExecutionException(0, "The query returned no result set.");
            }
            try (ResultSet rs = stmt.getResultSet()) {
                return readRows(rs, maxRows, true);
            }
        }
    }

    private ReportingRows readRows(ResultSet rs, int cap, boolean trackTruncation) throws SQLException {
        List<String> columns = columnNames(rs.getMetaData());
        List<Map<String, Object>> rows = new ArrayList<>();
        while (rs.next()) {
            if (trackTruncation && rows.size() >= cap) {
                this.truncated = true;
                break;
            }
            Map<String, Object> row = new LinkedHashMap<>(columns.size() * 2);
            for (int i = 0; i < columns.size(); i++) {
                row.put(columns.get(i), rs.getObject(i + 1));
            }
            rows.add(row);
        }
        return new ReportingRows(columns, rows);
    }

    private static List<String> columnNames(ResultSetMetaData metaData) throws SQLException {
        List<String> names = new ArrayList<>(metaData.getColumnCount());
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

    static String withMaxdopOne(String sql) {
        int end = sql.length();
        while (end > 0 && (sql.charAt(end - 1) == ';' || Character.isWhitespace(sql.charAt(end - 1)))) {
            end--;
        }
        String body = sql.substring(0, end).stripLeading();
        if (body.isEmpty()) {
            throw new IllegalArgumentException("SQL is blank");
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
                    throw new IllegalArgumentException("Queries run as sis_query are limited to MAXDOP 1");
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
        long seconds = timeout.getSeconds() + (timeout.getNano() > 0 ? 1 : 0);
        return (int) Math.min(Math.max(1L, seconds), Integer.MAX_VALUE);
    }

    private static boolean isTimeout(SQLException e) {
        if (e instanceof SQLTimeoutException) {
            return true;
        }
        if ("HY008".equalsIgnoreCase(e.getSQLState())) {
            return true;
        }
        String message = e.getMessage();
        if (message != null) {
            String lower = message.toLowerCase(Locale.ROOT);
            return lower.contains("timed out") || lower.contains("timeout");
        }
        return false;
    }

    private static void discard(Connection connection) {
        if (connection == null) {
            return;
        }
        try {
            connection.close();
        } catch (SQLException ignored) {
            // Connection is being discarded regardless.
        }
    }

    static final class SisQueryTimeoutException extends RuntimeException {
        private static final long serialVersionUID = 1L;

        SisQueryTimeoutException(Duration timeout, Throwable cause) {
            super("Query timed out after " + timeout.toSeconds() + "s", cause);
        }
    }

    static final class SisQueryExecutionException extends RuntimeException {
        private static final long serialVersionUID = 1L;
        private final int sqlErrorCode;

        SisQueryExecutionException(int sqlErrorCode, Throwable cause) {
            super("SQL execution failed (error " + sqlErrorCode + ")", cause);
            this.sqlErrorCode = sqlErrorCode;
        }

        SisQueryExecutionException(int sqlErrorCode, String message) {
            super(message);
            this.sqlErrorCode = sqlErrorCode;
        }

        int sqlErrorCode() {
            return sqlErrorCode;
        }
    }
}
