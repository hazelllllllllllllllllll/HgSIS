package org.hydrogen.domain.dataworkspace;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.HexFormat;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import javax.sql.DataSource;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.audit.ActorContextConnection;
import org.hydrogen.domain.dataworkspace.SisQueryReportingExecutor.SisQueryExecutionException;
import org.hydrogen.domain.dataworkspace.SisQueryReportingExecutor.SisQueryTimeoutException;
import org.hydrogen.reporting.engine.ReportingOutcome;
import org.hydrogen.reporting.engine.ReportingQueryExecutor;
import org.hydrogen.reporting.engine.SqlEngineShapeVerifier;
import org.hydrogen.reporting.engine.ValidatedReportingRunner;
import org.hydrogen.reporting.tsql.TsqlAllowlistValidator;
import org.hydrogen.reporting.tsql.ValidationPolicy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Orchestrates safe Data Workspace SQL execution:
 * <ol>
 *   <li>Per-user sliding-window rate limit checked against {@code dbo.query_log_entries};
 *   <li>Layer 1: {@link TsqlAllowlistValidator} (ANTLR4 allowlist: {@code reporting.*} and
 *       {@code reporting_plans.*} read-only {@code SELECT} only);
 *   <li>Layer 2: {@link SqlEngineShapeVerifier} ({@code sys.dm_exec_describe_first_result_set} as
 *       {@code sis_query});
 *   <li>Layer 3: ownership-chained execution strictly as {@code sis_query} with read-only
 *       {@code SESSION_CONTEXT(N'sis_user_id')}, {@code OPTION (MAXDOP 1)}, query timeout, and row cap;
 *   <li>Immutable audit logging of EVERY attempt (succeeded, rejected, timed out, rate-limited, failed)
 *       into {@code dbo.query_log_entries} without leaking student PII in error messages.
 * </ol>
 */
public class DataWorkspaceService {

    public static final String SOURCE_WORKSPACE = "workspace";
    public static final String ERROR_RATE_LIMITED = "RATE_LIMITED";
    public static final String ERROR_QUERY_TIMEOUT = "QUERY_TIMEOUT";
    public static final String ERROR_EXECUTION_FAILED = "EXECUTION_FAILED";
    public static final String ERROR_SQL_TOO_LONG = "SQL_TOO_LONG";

    /** Longest SQL text (in characters) accepted for execution or saving; longer input is rejected up front. */
    public static final int MAX_SQL_LENGTH = 20_000;

    /** Most queries one user may have in flight at once within a district. */
    public static final int MAX_CONCURRENT_PER_USER = 2;

    private static final int MAX_ERROR_CODE_LENGTH = 64;
    private static final Logger log = LoggerFactory.getLogger(DataWorkspaceService.class);

    @FunctionalInterface
    interface ExecutorFactory {
        ExecutorHandle create(TenantDescriptor tenant, long userId, DataWorkspaceSettings settings, int rowCap);
    }

    interface ExecutorHandle {
        ReportingQueryExecutor executor();

        boolean wasTruncated();
    }

    private final DataWorkspaceSettings defaultSettings;
    private final Clock clock;
    private final TsqlAllowlistValidator validator;
    private final ExecutorFactory executorFactory;
    private final ConcurrentHashMap<String, Semaphore> inFlight = new ConcurrentHashMap<>();

    public DataWorkspaceService() {
        this(DataWorkspaceSettings.DEFAULT, Clock.systemUTC());
    }

    public DataWorkspaceService(DataWorkspaceSettings defaultSettings, Clock clock) {
        this(defaultSettings, clock, new TsqlAllowlistValidator(), (tenant, userId, settings, rowCap) -> {
            SisQueryReportingExecutor exec =
                    new SisQueryReportingExecutor(tenant, userId, settings.queryTimeout(), rowCap);
            return new ExecutorHandle() {
                @Override
                public ReportingQueryExecutor executor() {
                    return exec;
                }

                @Override
                public boolean wasTruncated() {
                    return exec.wasTruncated();
                }
            };
        });
    }

    DataWorkspaceService(
            DataWorkspaceSettings defaultSettings,
            Clock clock,
            TsqlAllowlistValidator validator,
            ExecutorFactory executorFactory) {
        this.defaultSettings = Objects.requireNonNull(defaultSettings, "defaultSettings");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.validator = Objects.requireNonNull(validator, "validator");
        this.executorFactory = Objects.requireNonNull(executorFactory, "executorFactory");
    }

    public DataWorkspaceSettings settings() {
        return defaultSettings;
    }

    /** Executes an interactive Data Workspace query capped at {@link DataWorkspaceSettings#previewRowCap()}. */
    public QueryExecutionResult executePreview(DataSource ds, TenantDescriptor tenant, long userId, String rawSql) {
        return execute(ds, tenant, userId, rawSql, defaultSettings, defaultSettings.previewRowCap());
    }

    /** Executes a Data Workspace CSV export query capped at {@link DataWorkspaceSettings#exportRowCap()}. */
    public QueryExecutionResult executeExport(DataSource ds, TenantDescriptor tenant, long userId, String rawSql) {
        return execute(ds, tenant, userId, rawSql, defaultSettings, defaultSettings.exportRowCap());
    }

    /** Executes a preview query with explicit limits (used by tests verifying custom caps, timeouts, or rate limits). */
    public QueryExecutionResult executePreview(
            DataSource ds, TenantDescriptor tenant, long userId, String rawSql, DataWorkspaceSettings settings) {
        Objects.requireNonNull(settings, "settings");
        return execute(ds, tenant, userId, rawSql, settings, settings.previewRowCap());
    }

    /** Executes an export query with explicit limits. */
    public QueryExecutionResult executeExport(
            DataSource ds, TenantDescriptor tenant, long userId, String rawSql, DataWorkspaceSettings settings) {
        Objects.requireNonNull(settings, "settings");
        return execute(ds, tenant, userId, rawSql, settings, settings.exportRowCap());
    }

    private QueryExecutionResult execute(
            DataSource ds,
            TenantDescriptor tenant,
            long userId,
            String rawSql,
            DataWorkspaceSettings settings,
            int rowCap) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(tenant, "tenant");
        if (userId <= 0) {
            throw new IllegalArgumentException("userId must be positive");
        }

        String sqlText = rawSql == null ? "" : rawSql;
        String sqlHash = sha256Hex(sqlText);
        long startedNanos = System.nanoTime();

        // 0. Oversized SQL is refused before any rate-limit read, parsing, or audit write.
        if (sqlText.length() > MAX_SQL_LENGTH) {
            return QueryExecutionResult.failure(
                    QueryExecutionStatus.REJECTED,
                    rowCap,
                    elapsedMs(startedNanos),
                    null,
                    sqlHash,
                    ERROR_SQL_TOO_LONG,
                    "The query is too long. Queries are limited to " + MAX_SQL_LENGTH + " characters.");
        }

        // 0b. Per-user in-flight cap: throttled attempts never reach the database or the parser.
        Semaphore permits = inFlight.computeIfAbsent(
                tenant.slug() + ":" + userId, k -> new Semaphore(MAX_CONCURRENT_PER_USER));
        if (!permits.tryAcquire()) {
            return rateLimited(ds, userId, sqlHash, settings, rowCap, startedNanos);
        }
        try {
            return executeGuarded(ds, tenant, userId, rawSql, sqlText, sqlHash, settings, rowCap, startedNanos);
        } finally {
            permits.release();
        }
    }

    private QueryExecutionResult rateLimited(
            DataSource ds,
            long userId,
            String sqlHash,
            DataWorkspaceSettings settings,
            int rowCap,
            long startedNanos) {
        long elapsedMs = elapsedMs(startedNanos);
        // Throttled retries keep only the hash: storing their text would let a blocked client bloat the log.
        Long logId = logAttempt(
                ds, userId, sqlHash, "", QueryExecutionStatus.RATE_LIMITED, null, elapsedMs, ERROR_RATE_LIMITED);
        long windowMinutes = Math.max(1L, settings.rateLimitWindow().toMinutes());
        String message = "Rate limit reached (" + settings.rateLimitMaxQueries()
                + " queries per " + windowMinutes + " minutes, " + MAX_CONCURRENT_PER_USER
                + " at a time). Please wait before running another query.";
        return QueryExecutionResult.failure(
                QueryExecutionStatus.RATE_LIMITED, rowCap, elapsedMs, logId, sqlHash, ERROR_RATE_LIMITED, message);
    }

    private QueryExecutionResult executeGuarded(
            DataSource ds,
            TenantDescriptor tenant,
            long userId,
            String rawSql,
            String sqlText,
            String sqlHash,
            DataWorkspaceSettings settings,
            int rowCap,
            long startedNanos) {
        // 1. Per-user sliding-window rate limit check against dbo.query_log_entries.
        int recentCount = countRecentQueries(ds, userId, settings);
        if (recentCount >= settings.rateLimitMaxQueries()) {
            return rateLimited(ds, userId, sqlHash, settings, rowCap, startedNanos);
        }
        return executeValidated(ds, tenant, userId, rawSql, sqlText, sqlHash, settings, rowCap, startedNanos);
    }

    private QueryExecutionResult executeValidated(
            DataSource ds,
            TenantDescriptor tenant,
            long userId,
            String rawSql,
            String sqlText,
            String sqlHash,
            DataWorkspaceSettings settings,
            int rowCap,
            long startedNanos) {
        // 2. Layers 1 (ANTLR4 allowlist), 2 (sys.dm_exec_describe_first_result_set), and 3 (sis_query).
        ExecutorHandle handle = executorFactory.create(tenant, userId, settings, rowCap);
        ValidatedReportingRunner runner = new ValidatedReportingRunner(
                validator, new SqlEngineShapeVerifier(handle.executor()), handle.executor());

        try {
            ReportingOutcome outcome = runner.run(rawSql, ValidationPolicy.DEFAULT);
            long elapsedMs = elapsedMs(startedNanos);

            if (outcome instanceof ReportingOutcome.Rejected rejected) {
                String code = truncateCode(rejected.code());
                Long logId = logAttempt(
                        ds, userId, sqlHash, sqlText, QueryExecutionStatus.REJECTED, null, elapsedMs, code);
                String safeMessage = sanitizeRejectionMessage(rejected);
                return QueryExecutionResult.failure(
                        QueryExecutionStatus.REJECTED, rowCap, elapsedMs, logId, sqlHash, code, safeMessage);
            }

            ReportingOutcome.Executed executed = (ReportingOutcome.Executed) outcome;
            int rowCount = executed.rows().rows().size();
            Long logId = logAttempt(
                    ds, userId, sqlHash, sqlText, QueryExecutionStatus.SUCCEEDED, rowCount, elapsedMs, null);
            return QueryExecutionResult.succeeded(
                    executed.rows().columns(),
                    executed.rows().rows(),
                    handle.wasTruncated(),
                    rowCap,
                    elapsedMs,
                    logId,
                    sqlHash,
                    executed.referencedViews());
        } catch (SisQueryTimeoutException e) {
            long elapsedMs = elapsedMs(startedNanos);
            Long logId = logAttempt(
                    ds, userId, sqlHash, sqlText, QueryExecutionStatus.TIMED_OUT, null, elapsedMs, ERROR_QUERY_TIMEOUT);
            String message = "Query timed out after " + Math.max(1L, settings.queryTimeout().toSeconds())
                    + " seconds. Add a narrower WHERE filter or TOP clause and try again.";
            return QueryExecutionResult.failure(
                    QueryExecutionStatus.TIMED_OUT, rowCap, elapsedMs, logId, sqlHash, ERROR_QUERY_TIMEOUT, message);
        } catch (SisQueryExecutionException e) {
            long elapsedMs = elapsedMs(startedNanos);
            String code = e.sqlErrorCode() > 0
                    ? truncateCode("SQL_ERROR_" + e.sqlErrorCode())
                    : ERROR_EXECUTION_FAILED;
            log.warn("Data Workspace query failed for district={} user={} code={}", tenant.slug(), userId, code);
            Long logId = logAttempt(ds, userId, sqlHash, sqlText, QueryExecutionStatus.FAILED, null, elapsedMs, code);
            // Never echo raw SQL Server exception messages: conversion/data errors can contain student PII values.
            String safeMessage = "The query could not be completed (" + code
                    + "). Check column names, data types, and expressions.";
            return QueryExecutionResult.failure(
                    QueryExecutionStatus.FAILED, rowCap, elapsedMs, logId, sqlHash, code, safeMessage);
        } catch (RuntimeException e) {
            long elapsedMs = elapsedMs(startedNanos);
            log.warn("Data Workspace unexpected execution failure for district={} user={}", tenant.slug(), userId, e);
            Long logId = logAttempt(
                    ds, userId, sqlHash, sqlText, QueryExecutionStatus.FAILED, null, elapsedMs, ERROR_EXECUTION_FAILED);
            String safeMessage = "The query could not be completed (" + ERROR_EXECUTION_FAILED
                    + "). Check the SQL syntax and try again.";
            return QueryExecutionResult.failure(
                    QueryExecutionStatus.FAILED, rowCap, elapsedMs, logId, sqlHash, ERROR_EXECUTION_FAILED, safeMessage);
        }
    }

    private int countRecentQueries(DataSource ds, long userId, DataWorkspaceSettings settings) {
        Instant cutoff = clock.instant().minus(settings.rateLimitWindow());
        LocalDateTime cutoffUtc = LocalDateTime.ofInstant(cutoff, ZoneOffset.UTC);
        Integer count = JdbcClient.create(ds).sql("""
                        SELECT COUNT(*)
                        FROM dbo.query_log_entries
                        WHERE user_id = ?
                          AND source = N'workspace'
                          AND created_at >= ?
                          AND (error_code IS NULL OR error_code <> N'RATE_LIMITED')""")
                .params(userId, cutoffUtc)
                .query(Integer.class)
                .single();
        return count == null ? 0 : count;
    }

    private Long logAttempt(
            DataSource ds,
            long userId,
            String sqlHash,
            String sqlText,
            QueryExecutionStatus status,
            Integer rowCount,
            long durationMs,
            String errorCode) {
        int clampedDuration = (int) Math.max(0L, Math.min(Integer.MAX_VALUE, durationMs));
        LocalDateTime nowUtc = LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
        try {
            return new ActorContextConnection(ds).callAs(userId, conn -> {
                try (PreparedStatement ps = conn.prepareStatement("""
                        INSERT INTO dbo.query_log_entries
                            (user_id, sql_hash, sql_text, status, row_count, duration_ms, error_code, source, created_at)
                        OUTPUT INSERTED.id
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)""")) {
                    ps.setLong(1, userId);
                    ps.setNString(2, sqlHash);
                    ps.setNString(3, sqlText);
                    ps.setNString(4, status.dbStatus());
                    if (rowCount == null) {
                        ps.setNull(5, Types.INTEGER);
                    } else {
                        ps.setInt(5, rowCount);
                    }
                    ps.setInt(6, clampedDuration);
                    if (errorCode == null) {
                        ps.setNull(7, Types.NVARCHAR);
                    } else {
                        ps.setNString(7, truncateCode(errorCode));
                    }
                    ps.setNString(8, SOURCE_WORKSPACE);
                    ps.setObject(9, nowUtc);
                    try (ResultSet rs = ps.executeQuery()) {
                        return rs.next() ? rs.getLong(1) : null;
                    }
                }
            });
        } catch (SQLException e) {
            throw new IllegalStateException("Could not write Data Workspace audit log entry", e);
        }
    }

    /**
     * Layer 1 messages come purely from the allowlist parser (never touching DB rows). Layer 2 messages are
     * replaced with safe, PII-free descriptions keyed by {@code ShapeFailure} code.
     */
    private static String sanitizeRejectionMessage(ReportingOutcome.Rejected rejected) {
        if (rejected.layer() == ReportingOutcome.Layer.ALLOWLIST_VALIDATOR) {
            return rejected.reason();
        }
        return switch (rejected.code()) {
            case "ENGINE_ERROR" ->
                "SQL Server rejected the query before execution. Verify that every view and column name exists in the reporting schema and is valid T-SQL.";
            case "NO_RESULT_SET" -> "The query must return at least one visible column.";
            case "PARSER_DIFFERENTIAL" ->
                "The query's projected columns could not be verified consistently. Simplify the SELECT list and try again.";
            case "VERIFIER_UNAVAILABLE" ->
                "Query verification is temporarily unavailable. Please try again.";
            default -> "The query could not be verified (" + rejected.code() + ").";
        };
    }

    static String sha256Hex(String text) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(text.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 algorithm unavailable", e);
        }
    }

    private static long elapsedMs(long startedNanos) {
        return Math.max(0L, (System.nanoTime() - startedNanos) / 1_000_000L);
    }

    private static String truncateCode(String code) {
        if (code == null || code.isBlank()) {
            return ERROR_EXECUTION_FAILED;
        }
        return code.length() <= MAX_ERROR_CODE_LENGTH ? code : code.substring(0, MAX_ERROR_CODE_LENGTH);
    }
}
