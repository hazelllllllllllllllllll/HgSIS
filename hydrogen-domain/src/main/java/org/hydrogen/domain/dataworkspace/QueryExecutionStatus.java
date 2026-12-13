package org.hydrogen.domain.dataworkspace;

/** High-level outcome of one Data Workspace query attempt. */
public enum QueryExecutionStatus {
    SUCCEEDED("succeeded"),
    REJECTED("rejected"),
    RATE_LIMITED("rejected"),
    TIMED_OUT("timed_out"),
    FAILED("failed");

    private final String dbStatus;

    QueryExecutionStatus(String dbStatus) {
        this.dbStatus = dbStatus;
    }

    /** Status string written to {@code dbo.query_log_entries.status} (matches CHECK constraint). */
    public String dbStatus() {
        return dbStatus;
    }
}
