package org.hydrogen.domain.ai;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.HexFormat;
import java.util.Objects;
import javax.sql.DataSource;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.query.SisQueryResult;
import org.hydrogen.domain.reports.ScopedReportingQuery;
import org.hydrogen.reporting.tsql.ValidationPolicy;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Executes read-only reporting queries on behalf of Ask AI under the strict layered boundary, all through
 * {@link ScopedReportingQuery}:
 * <ol>
 *   <li>the T-SQL allowlist validator under {@link ValidationPolicy#AI_ASSISTANT}: strictly
 *       {@code reporting.*} views only — no {@code reporting_health.*}, {@code reporting_plans.*},
 *       {@code reporting_counseling.*}, {@code restricted.*} view, raw {@code dbo.*} table, DDL/DML,
 *       {@code EXEC}, system function or variable ever reaches SQL Server;</li>
 *   <li>SQL Server's own description of the query ({@code sys.dm_exec_describe_first_result_set}), run as
 *       {@code sis_query} on the same session the query then uses;</li>
 *   <li>a dedicated, never-pooled connection with {@code sis_user_id} AND {@code sis_ai_mode = 1} set
 *       read-only, {@code EXECUTE AS USER = 'sis_query' WITH NO REVERT}, {@code OPTION (MAXDOP 1)}, a timeout and
 *       {@code setMaxRows}, discarded immediately afterwards and logged in {@code dbo.query_log_entries}
 *       ({@code source = N'ai'}).</li>
 * </ol>
 */
final class AiQueryRunner {

    /** The most rows an AI tool call ever returns; one more is fetched only to learn the result was cut. */
    static final int ROW_CAP = AiAssistantService.AI_QUERY_ROW_CAP;

    record ExecutedAiQuery(
            String normalizedSql, java.util.List<String> referencedViews, SisQueryResult result, boolean truncated) {}

    private final ScopedReportingQuery scoped = new ScopedReportingQuery();

    ExecutedAiQuery execute(
            TenantDescriptor tenant, DataSource auditDs, long userId, String rawSql, Duration timeout) {
        Objects.requireNonNull(tenant, "tenant");
        Objects.requireNonNull(auditDs, "auditDs");
        Objects.requireNonNull(timeout, "timeout");
        String sqlText = rawSql == null ? "" : rawSql;

        try {
            // Always enforce AI_ASSISTANT schema allowlist (reporting.* only) AND sis_ai_mode = 1 (aiMode = true).
            ScopedReportingQuery.Result result =
                    scoped.run(tenant, userId, true, ValidationPolicy.AI_ASSISTANT, sqlText, timeout, ROW_CAP);
            recordQueryLog(
                    auditDs,
                    userId,
                    result.normalizedSql(),
                    "succeeded",
                    result.rows().size(),
                    (int) Math.min(Integer.MAX_VALUE, Math.max(0L, result.elapsedMs())),
                    result.truncated() ? "ROW_CAP" : null);
            return new ExecutedAiQuery(
                    result.normalizedSql(),
                    result.referencedViews(),
                    new SisQueryResult(result.columns(), result.rows(), result.elapsedMs()),
                    result.truncated());
        } catch (ScopedReportingQuery.Rejected rejected) {
            recordQueryLog(auditDs, userId, sqlText, "rejected", null, 0, rejected.code());
            throw new AiException(
                    AiException.Kind.INVALID,
                    "AI query rejected (" + rejected.code() + "): " + rejected.reason(),
                    rejected);
        } catch (IllegalArgumentException badHint) {
            recordQueryLog(auditDs, userId, sqlText, "rejected", null, 0, "MAXDOP_VIOLATION");
            throw new AiException(AiException.Kind.INVALID, badHint.getMessage(), badHint);
        } catch (ScopedReportingQuery.Failed failed) {
            recordQueryLog(
                    auditDs,
                    userId,
                    sqlText,
                    failed.timedOut() ? "timed_out" : "failed",
                    null,
                    0,
                    "SQL_" + failed.sqlErrorCode());
            throw new AiException(
                    AiException.Kind.INVALID,
                    "AI reporting query failed for district '" + tenant.slug() + "' (SQL Server error "
                            + failed.sqlErrorCode() + ")",
                    failed);
        }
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
}
