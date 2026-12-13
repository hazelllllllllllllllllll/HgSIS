package org.hydrogen.domain.dataworkspace;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Immutable result of running a Data Workspace query (whether succeeded, rejected, timed out, rate-limited,
 * or failed). Contains zero {@code hydrogen-reporting} types in its public API.
 */
public record QueryExecutionResult(
        QueryExecutionStatus status,
        List<String> columns,
        List<Map<String, Object>> rows,
        int rowCount,
        boolean truncated,
        int rowCap,
        long durationMs,
        Long queryLogId,
        String sqlHash,
        String errorCode,
        String errorMessage,
        List<String> referencedViews) {

    public QueryExecutionResult {
        Objects.requireNonNull(status, "status");
        columns = List.copyOf(Objects.requireNonNull(columns, "columns"));
        List<Map<String, Object>> copied = new ArrayList<>(rows.size());
        for (Map<String, Object> row : rows) {
            copied.add(Collections.unmodifiableMap(new LinkedHashMap<>(row)));
        }
        rows = Collections.unmodifiableList(copied);
        referencedViews = List.copyOf(Objects.requireNonNull(referencedViews, "referencedViews"));
        Objects.requireNonNull(sqlHash, "sqlHash");
    }

    public boolean ok() {
        return status == QueryExecutionStatus.SUCCEEDED;
    }

    public boolean rateLimited() {
        return status == QueryExecutionStatus.RATE_LIMITED;
    }

    public static QueryExecutionResult succeeded(
            List<String> columns,
            List<Map<String, Object>> rows,
            boolean truncated,
            int rowCap,
            long durationMs,
            Long queryLogId,
            String sqlHash,
            List<String> referencedViews) {
        return new QueryExecutionResult(
                QueryExecutionStatus.SUCCEEDED,
                columns,
                rows,
                rows.size(),
                truncated,
                rowCap,
                durationMs,
                queryLogId,
                sqlHash,
                null,
                null,
                referencedViews);
    }

    public static QueryExecutionResult failure(
            QueryExecutionStatus status,
            int rowCap,
            long durationMs,
            Long queryLogId,
            String sqlHash,
            String errorCode,
            String errorMessage) {
        if (status == QueryExecutionStatus.SUCCEEDED) {
            throw new IllegalArgumentException("Use succeeded() for SUCCEEDED status");
        }
        return new QueryExecutionResult(
                status,
                List.of(),
                List.of(),
                0,
                false,
                rowCap,
                durationMs,
                queryLogId,
                sqlHash,
                errorCode,
                errorMessage,
                List.of());
    }
}
