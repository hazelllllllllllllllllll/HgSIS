package org.hydrogen.db.query;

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

/**
 * Runs SQL that Hydrogen did not write (a report definition, a query from the AI layer) as the
 * district's restricted {@code sis_query} user, scoped to one signed-in user.
 *
 * <p>SQL Server is the boundary, not this class: the SQL is not parsed or filtered. {@code sis_query}
 * may read the {@code reporting} views and nothing else, and those views show only the students in
 * schools the session's {@code sis_user_id} is scoped to.
 *
 * <p>Every call opens its own connection, straight from the driver and never from a pool, and does
 * three things on it in this order:
 *
 * <ol>
 *   <li>sets {@code sis_user_id} in the session context, read-only, so nothing run later can change it;
 *   <li>becomes {@code sis_query} with {@code EXECUTE AS USER ... WITH NO REVERT}, so nothing run later
 *       can become the service login again;
 *   <li>runs the SQL, with a query timeout and {@code OPTION (MAXDOP 1)}.
 * </ol>
 *
 * <p>Neither of the first two can be undone on that connection, so it is closed when the call ends,
 * however it ends, and can never serve another user. That is also why it must not come from a pool: a
 * pool would hand the same session to the next caller.
 *
 * <p>The connection is opened with the district's {@code username} and {@code password}; that login
 * needs {@code IMPERSONATE} on {@code sis_query}, which a database owner has. {@code sis_query} has no
 * login of its own, so the descriptor's {@code sisQueryUsername} is not used.
 *
 * <p>The timeout and the {@code MAXDOP} hint limit what one query can cost; they are not part of the
 * security boundary. The hint governs the batch's last statement only.
 */
public final class SisQueryRunner {

    static final String SET_SESSION_USER =
            "EXEC sys.sp_set_session_context @key = N'sis_user_id', @value = ?, @read_only = 1";

    static final String BECOME_SIS_QUERY = "EXECUTE AS USER = 'sis_query' WITH NO REVERT";

    private static final String MAXDOP_ONE = "OPTION (MAXDOP 1)";

    /** An OPTION clause, with no nested parentheses, that the SQL ends with. */
    private static final Pattern TRAILING_OPTION =
            Pattern.compile("\\bOPTION\\s*\\(([^()]*)\\)$", Pattern.CASE_INSENSITIVE);

    private static final Pattern MAXDOP = Pattern.compile("\\bMAXDOP\\s+(\\d+)\\b", Pattern.CASE_INSENSITIVE);

    /**
     * Runs {@code selectSql} in {@code tenant}'s database as {@code sis_query}, scoped to
     * {@code userId}, and returns the first result set it produces.
     *
     * @param timeout how long the query may run; rounded up to whole seconds, and must be positive
     * @throws SisQueryException if SQL Server refuses or cancels the query, or it returns no result set
     * @throws IllegalArgumentException if the SQL is blank, asks for a degree of parallelism other than
     *     1, or the timeout is not positive
     */
    public SisQueryResult queryAsUser(TenantDescriptor tenant, long userId, String selectSql, Duration timeout) {
        Objects.requireNonNull(tenant, "tenant");
        Objects.requireNonNull(selectSql, "selectSql");
        Objects.requireNonNull(timeout, "timeout");
        String sql = withMaxdopOne(selectSql);
        int timeoutSeconds = timeoutSeconds(timeout);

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
            // A plain Statement for the rest. The driver may wrap a prepared statement in
            // sp_executesql, and an EXECUTE AS made inside that ends when it returns.
            try (Statement statement = connection.createStatement()) {
                statement.setQueryTimeout(timeoutSeconds);
                statement.execute(BECOME_SIS_QUERY);
                return firstResultSet(statement, sql, tenant, started);
            }
        } catch (SQLException e) {
            throw new SisQueryException(tenant.slug(), e);
        } finally {
            discard(connection);
        }
    }

    private static SisQueryResult firstResultSet(Statement statement, String sql, TenantDescriptor tenant, long started)
            throws SQLException {
        boolean isResultSet = statement.execute(sql);
        while (!isResultSet && statement.getUpdateCount() != -1) {
            isResultSet = statement.getMoreResults();
        }
        if (!isResultSet) {
            throw new SisQueryException(tenant.slug(), "the SQL returned no result set");
        }

        List<String> columns;
        List<Map<String, Object>> rows = new ArrayList<>();
        try (ResultSet resultSet = statement.getResultSet()) {
            columns = columnNames(resultSet.getMetaData());
            while (resultSet.next()) {
                Map<String, Object> row = new LinkedHashMap<>();
                for (int i = 0; i < columns.size(); i++) {
                    row.put(columns.get(i), resultSet.getObject(i + 1));
                }
                rows.add(row);
            }
        }
        // Read the batch to its end, so an error raised after the first result set is not lost.
        while (statement.getMoreResults() || statement.getUpdateCount() != -1) {
            // Later results are not returned.
        }
        return new SisQueryResult(columns, rows, (System.nanoTime() - started) / 1_000_000);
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
     * {@code sql} without trailing semicolons and whitespace, and ending in a query hint that keeps it
     * on one CPU.
     *
     * <p>If the SQL already ends in {@code OPTION (...)}, {@code MAXDOP 1} is added to that clause, or
     * nothing is done when it is already there; a second OPTION clause would be a syntax error.
     * Otherwise the hint goes on a new line, where a trailing {@code --} comment cannot swallow it. An
     * OPTION clause this does not recognise (one holding parentheses or a comment) gets the hint
     * appended after it, and SQL Server then rejects the query as malformed.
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
            throw new IllegalArgumentException("selectSql is blank");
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
                            "Queries run as sis_query are limited to MAXDOP 1, but the SQL asks for MAXDOP "
                                    + maxdop.group(1));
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

    /** Whole seconds for {@code Statement.setQueryTimeout}, rounded up; there, 0 would mean no limit. */
    static int timeoutSeconds(Duration timeout) {
        if (timeout.isZero() || timeout.isNegative()) {
            throw new IllegalArgumentException("timeout must be positive, but was " + timeout);
        }
        long seconds = timeout.getSeconds() + (timeout.getNano() > 0 ? 1 : 0);
        return (int) Math.min(seconds, Integer.MAX_VALUE);
    }

    private static void discard(Connection connection) {
        if (connection == null) {
            return;
        }
        try {
            connection.close();
        } catch (SQLException ignored) {
            // The session is going away either way, and the caller's own result or error matters more.
        }
    }

    /** SQL Server refused or cancelled a query run as {@code sis_query}, or it returned no result set. */
    public static final class SisQueryException extends RuntimeException {

        private static final long serialVersionUID = 1L;

        private final int sqlErrorCode;

        SisQueryException(String districtSlug, SQLException cause) {
            super("Query as sis_query failed for district '" + districtSlug + "' (SQL Server error "
                    + cause.getErrorCode() + "): " + cause.getMessage(), cause);
            this.sqlErrorCode = cause.getErrorCode();
        }

        SisQueryException(String districtSlug, String problem) {
            super("Query as sis_query failed for district '" + districtSlug + "': " + problem);
            this.sqlErrorCode = 0;
        }

        /**
         * The SQL Server error number, such as 229 for a permission that was denied; 0 when the driver
         * gave none, as for a timeout or a failed connection.
         */
        public int sqlErrorCode() {
            return sqlErrorCode;
        }
    }
}
