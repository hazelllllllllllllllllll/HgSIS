package org.hydrogen.dr.sqlserver;

/**
 * @param backupDirectory   directory <em>on the SQL Server host</em> (as that server sees it) for the
 *                          .bak, or null for the instance default backup path
 * @param compression       use {@code WITH COMPRESSION}; turn off on editions that cannot compress
 * @param reportingProbeUserId when non-null, the restored {@code reporting.students_v} is read as this
 *                          {@code sis_user_id} and the visible row count is reported
 * @param commandTimeoutSeconds per-statement timeout; backup and restore of a big district can be slow
 * @param keepBackupFile    leave the rehearsal .bak on the server afterwards (reported as a WARN with
 *                          {@link DrRehearsalReport#backupFileLeftAt()}). Default false: the service deletes the
 *                          plaintext .bak it made, pass or fail
 * @param backupEncryptionCertificate when non-null, the rehearsal backup is taken {@code WITH ENCRYPTION
 *                          (ALGORITHM = AES_256, SERVER CERTIFICATE = [name])}; the certificate must exist in
 *                          master. Name: letters, digits and underscores, 1..128
 * @param allowUncPaths     accept a {@code \\server\share} backup directory. Off by default: a UNC path sends
 *                          district PII across the network under the SQL Server service account
 */
public record RehearsalOptions(
        String backupDirectory, boolean compression, Long reportingProbeUserId, int commandTimeoutSeconds,
        boolean keepBackupFile, String backupEncryptionCertificate, boolean allowUncPaths) {

    public RehearsalOptions {
        if (commandTimeoutSeconds < 1) {
            throw new IllegalArgumentException("commandTimeoutSeconds must be positive");
        }
        if (backupEncryptionCertificate != null && !backupEncryptionCertificate.matches("[A-Za-z0-9_]{1,128}")) {
            throw new IllegalArgumentException("backupEncryptionCertificate must be letters, digits and underscores");
        }
    }

    public static RehearsalOptions defaults() {
        return new RehearsalOptions(null, true, null, 1800, false, null, false);
    }

    public RehearsalOptions withBackupDirectory(String dir) {
        return new RehearsalOptions(dir, compression, reportingProbeUserId, commandTimeoutSeconds, keepBackupFile,
                backupEncryptionCertificate, allowUncPaths);
    }

    public RehearsalOptions withCompression(boolean enabled) {
        return new RehearsalOptions(backupDirectory, enabled, reportingProbeUserId, commandTimeoutSeconds,
                keepBackupFile, backupEncryptionCertificate, allowUncPaths);
    }

    public RehearsalOptions withReportingProbeUserId(Long userId) {
        return new RehearsalOptions(backupDirectory, compression, userId, commandTimeoutSeconds, keepBackupFile,
                backupEncryptionCertificate, allowUncPaths);
    }

    public RehearsalOptions withKeepBackupFile(boolean keep) {
        return new RehearsalOptions(backupDirectory, compression, reportingProbeUserId, commandTimeoutSeconds, keep,
                backupEncryptionCertificate, allowUncPaths);
    }

    public RehearsalOptions withBackupEncryptionCertificate(String certificate) {
        return new RehearsalOptions(backupDirectory, compression, reportingProbeUserId, commandTimeoutSeconds,
                keepBackupFile, certificate, allowUncPaths);
    }

    public RehearsalOptions withAllowUncPaths(boolean allow) {
        return new RehearsalOptions(backupDirectory, compression, reportingProbeUserId, commandTimeoutSeconds,
                keepBackupFile, backupEncryptionCertificate, allow);
    }
}
