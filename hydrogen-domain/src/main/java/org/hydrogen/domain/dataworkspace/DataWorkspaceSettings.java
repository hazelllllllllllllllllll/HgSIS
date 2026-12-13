package org.hydrogen.domain.dataworkspace;

import java.time.Duration;
import java.util.Objects;

/**
 * Execution limits for the Data Workspace: timeout, interactive preview row cap, CSV export row cap,
 * and per-user sliding-window rate limit.
 */
public record DataWorkspaceSettings(
        Duration queryTimeout,
        int previewRowCap,
        int exportRowCap,
        int rateLimitMaxQueries,
        Duration rateLimitWindow) {

    public static final Duration DEFAULT_QUERY_TIMEOUT = Duration.ofSeconds(10);
    public static final int DEFAULT_PREVIEW_ROW_CAP = 500;
    public static final int DEFAULT_EXPORT_ROW_CAP = 5_000;
    public static final int DEFAULT_RATE_LIMIT_MAX_QUERIES = 60;
    public static final Duration DEFAULT_RATE_LIMIT_WINDOW = Duration.ofMinutes(15);

    public static final DataWorkspaceSettings DEFAULT = new DataWorkspaceSettings(
            DEFAULT_QUERY_TIMEOUT,
            DEFAULT_PREVIEW_ROW_CAP,
            DEFAULT_EXPORT_ROW_CAP,
            DEFAULT_RATE_LIMIT_MAX_QUERIES,
            DEFAULT_RATE_LIMIT_WINDOW);

    public DataWorkspaceSettings {
        Objects.requireNonNull(queryTimeout, "queryTimeout");
        Objects.requireNonNull(rateLimitWindow, "rateLimitWindow");
        if (queryTimeout.isZero() || queryTimeout.isNegative()) {
            throw new IllegalArgumentException("queryTimeout must be positive");
        }
        if (previewRowCap < 1) {
            throw new IllegalArgumentException("previewRowCap must be at least 1");
        }
        if (exportRowCap < previewRowCap) {
            throw new IllegalArgumentException("exportRowCap must be >= previewRowCap");
        }
        if (rateLimitMaxQueries < 1) {
            throw new IllegalArgumentException("rateLimitMaxQueries must be at least 1");
        }
        if (rateLimitWindow.isZero() || rateLimitWindow.isNegative()) {
            throw new IllegalArgumentException("rateLimitWindow must be positive");
        }
    }
}
