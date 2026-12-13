package org.hydrogen.dr.sqlserver;

/**
 * @param backupDirectory   directory <em>on the SQL Server host</em> (as that server sees it) for the
 *                          .bak, or null for the instance default backup path
 * @param compression       use {@code WITH COMPRESSION}; turn off on editions that cannot compress
 * @param reportingProbeUserId when non-null, the restored {@code reporting.students_v} is read as this
 *                          {@code sis_user_id} and the visible row count is reported
 * @param commandTimeoutSeconds per-statement timeout; backup and restore of a big district can be slow
 */
public record RehearsalOptions(
        String backupDirectory, boolean compression, Long reportingProbeUserId, int commandTimeoutSeconds) {

    public RehearsalOptions {
        if (commandTimeoutSeconds < 1) {
            throw new IllegalArgumentException("commandTimeoutSeconds must be positive");
        }
    }

    public static RehearsalOptions defaults() {
        return new RehearsalOptions(null, true, null, 1800);
    }

    public RehearsalOptions withBackupDirectory(String dir) {
        return new RehearsalOptions(dir, compression, reportingProbeUserId, commandTimeoutSeconds);
    }

    public RehearsalOptions withReportingProbeUserId(Long userId) {
        return new RehearsalOptions(backupDirectory, compression, userId, commandTimeoutSeconds);
    }
}
