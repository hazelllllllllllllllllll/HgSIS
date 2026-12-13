package org.hydrogen.domain.ai;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.sql.DataSource;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.query.SisQueryResult;
import org.hydrogen.reporting.tsql.TsqlAllowlistValidator;
import org.hydrogen.reporting.tsql.ValidationPolicy;
import org.hydrogen.reporting.tsql.ValidationResult;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Executes read-only reporting queries on behalf of Ask AI under the strict three-layer boundary:
 * <ol>
 *   <li>{@link TsqlAllowlistValidator} rejects any non-SELECT, multi-statement, raw {@code dbo.*} table,
 *       system function, or variable query before opening a connection;</li>
 *   <li>A dedicated, never-pooled JDBC connection sets both {@code sis_user_id} AND {@code sis_ai_mode = 1}
 *       with {@code @read_only = 1}, so {@code V013}'s {@code restricted.plan_details_v} returns 0 rows even
 *       for Special Ed directors or explicit clinical-notes grantees;</li>
 *   <li>Impersonates {@code sis_query} with {@code WITH NO REVERT}, enforces {@code OPTION (MAXDOP 1)} and a
 *       query timeout, discards the connection immediately afterwards, and logs the attempt in
 *       {@code dbo.query_log_entries} ({@code source = N'ai'}).</li>
 * </ol>
 */
final class AiQueryRunner {

    private static final String SET_SESSION_USER =
            "EXEC sys.sp_set_session_context @key = N'sis_user_id', @value = ?, @read_only = 1";
    private static final String SET_AI_MODE =
            "EXEC sys.sp_set_session_context @key = N'sis_ai_mode', @value = 1, @read_only = 1";
    private static final String BECOME_SIS_QUERY = "EXECUTE AS USER = 'sis_query' WITH NO REVERT";
    private static final String MAXDOP_ONE = "OPTION (MAXDOP 1)";

    private static final Pattern TRAILING_OPTION =
            Pattern.compile("\\bOPTION\\s*\\(([^()]*)\\)$", Pattern.CASE_INSENSITIVE);
    private static final Pattern MAXDOP = Pattern.compile("\\bMAXDOP\\s+(\\d+)\\b", Pattern.CASE_INSENSITIVE);

    record ExecutedAiQuery(String normalizedSql, List<String> referencedViews, SisQueryResult result) {}

    private final TsqlAllowlistValidator validator = new TsqlAllowlistValidator();

    ExecutedAiQuery execute(
            TenantDescriptor tenant, DataSource auditDs, long userId, String rawSql, Duration timeout) {
        Objects.requireNonNull(tenant, "tenant");
        Objects.requireNonNull(auditDs, "auditDs");
        Objects.requireNonNull(timeout, "timeout");
        String sqlText = rawSql == null ? "" : rawSql;

        // Allow reporting.*, reporting_plans.*, and restricted.* through the syntax allowlist so that
        // V013's restricted.plan_details_v enforces SESSION_CONTEXT(N'sis_ai_mode') = 1 -> 0 rows at the engine,
        // while raw dbo.* tables, DDL/DML, EXEC, and forbidden functions are rejected before SQL Server.
        ValidationResult validated = validator.validate(sqlText, ValidationPolicy.allowingRestricted());
        if (!validated.valid()) {
            recordQueryLog(auditDs, userId, sqlText, "rejected", null, 0, validated.errorCode().name());
            throw new AiException(
                    AiException.Kind.INVALID,
                    "AI query rejected (" + validated.errorCode().name() + "): " + validated.reason());
        }

        String sqlToRun;
        try {
            sqlToRun = withMaxdopOne(validated.sql());
        } catch (IllegalArgumentException badHint) {
            recordQueryLog(auditDs, userId, validated.sql(), "rejected", null, 0, "MAXDOP_VIOLATION");
            throw new AiException(AiException.Kind.INVALID, badHint.getMessage(), badHint);
        }

        int timeoutSeconds = timeoutSeconds(timeout);
        long started = System.nanoTime();
        Connection connection = null;
        try {
            connection = DriverManager.getConnection(tenant.jdbcUrl(), tenant.username(), tenant.password());
            try (PreparedStatement setUser = connection.prepareStatement(SET_SESSION_USER)) {
                setUser.setQueryTimeout(timeoutSeconds);
                setUser.setLong(1, userId);
                setUser.execute();
            }
            try (PreparedStatement setAi = connection.prepareStatement(SET_AI_MODE)) {
                setAi.setQueryTimeout(timeoutSeconds);
                setAi.execute();
            }
            try (Statement statement = connection.createStatement()) {
                statement.setQueryTimeout(timeoutSeconds);
                statement.execute(BECOME_SIS_QUERY);
                SisQueryResult result = firstResultSet(statement, sqlToRun, tenant.slug(), started);
                recordQueryLog(
                        auditDs,
                        userId,
                        validated.sql(),
                        "succeeded",
                        result.rows().size(),
                        (int) Math.min(Integer.MAX_VALUE, Math.max(0L, result.elapsedMs())),
                        null);
                return new ExecutedAiQuery(validated.sql(), validated.referencedViews(), result);
            }
        } catch (SQLException e) {
            int elapsedMs = (int) Math.min(Integer.MAX_VALUE, Math.max(0L, (System.nanoTime() - started) / 1_000_000));
            String status = isTimeout(e) ? "timed_out" : "failed";
            recordQueryLog(auditDs, userId, validated.sql(), status, null, elapsedMs, "SQL_" + e.getErrorCode());
            throw new AiException(
                    AiException.Kind.INVALID,
                    "AI reporting query failed for district '" + tenant.slug() + "' (SQL Server error "
                            + e.getErrorCode() + ")",
                    e);
        } finally {
            discard(connection);
        }
    }

    private static SisQueryResult firstResultSet(
            Statement statement, String sql, String districtSlug, long started) throws SQLException {
        boolean isResultSet = statement.execute(sql);
        while (!isResultSet && statement.getUpdateCount() != -1) {
            isResultSet = statement.getMoreResults();
        }
        if (!isResultSet) {
            throw new SQLException("The AI query returned no result set for district '" + districtSlug + "'");
        }
        List<String> columns;
        List<Map<String, Object>> rows = new ArrayList<>();
        try (ResultSet rs = statement.getResultSet()) {
            columns = columnNames(rs.getMetaData());
            while (rs.next()) {
                Map<String, Object> row = new LinkedHashMap<>();
                for (int i = 0; i < columns.size(); i++) {
                    row.put(columns.get(i), rs.getObject(i + 1));
                }
                rows.add(row);
            }
        }
        while (statement.getMoreResults() || statement.getUpdateCount() != -1) {
            // Drain trailing batch counts so any deferred engine error still surfaces.
        }
        return new SisQueryResult(columns, rows, (System.nanoTime() - started) / 1_000_000);
    }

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
                            "AI queries run as sis_query are limited to MAXDOP 1, not MAXDOP " + maxdop.group(1));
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
                || (e.getMessage() != null && e.getMessage().toLowerCase().contains("timed out"));
    }

    private static void recordQueryLog(
            DataSource ds,
            long userId,
            String sqlText,
            String status,
            Integer rowCount,
            Integer durationMs,
            String errorCode) {
        String safeText = sqlText == null || sqlText.isEmpty() ? "(empty)" : sqlText;
        JdbcClient.create(ds)
                .sql("""
                        INSERT INTO dbo.query_log_entries
                            (user_id, sql_hash, sql_text, status, row_count, duration_ms, error_code, source)
                        VALUES (?, ?, ?, ?, ?, ?, ?, N'ai')""")
                .params(
                        userId,
                        sha256Hex(safeText),
                        safeText,
                        status,
                        nullableInt(rowCount),
                        nullableInt(durationMs),
                        nullableVarchar(errorCode))
                .update();
    }

    private static Object nullableInt(Integer value) {
        return value == null ? new org.springframework.jdbc.core.SqlParameterValue(java.sql.Types.INTEGER, null) : value;
    }

    private static Object nullableVarchar(String value) {
        return value == null ? new org.springframework.jdbc.core.SqlParameterValue(java.sql.Types.NVARCHAR, null) : value;
    }

    static String sha256Hex(String text) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    private static void discard(Connection connection) {
        if (connection != null) {
            try {
                connection.close();
            } catch (SQLException ignored) {
                // Discarded dedicated session.
            }
        }
    }
}
