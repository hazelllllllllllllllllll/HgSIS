package org.hydrogen.domain.ops;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Set;

/**
 * Domain models, permission constants, and immutable DTOs for Self-Hosted SQL Server Backup &amp;
 * DR Rehearsal Operations ({@code V059}, hardened by {@code V063}).
 */
public final class BackupDrModels {

    public static final String PERM_BACKUPS_MANAGE = "district.backups_manage";
    public static final String PERM_DISTRICT_SETTINGS = "district.settings";

    public static final String RUN_KIND_FULL_BACKUP = "full_backup";
    public static final String RUN_KIND_DIFF_BACKUP = "diff_backup";
    public static final String RUN_KIND_LOG_BACKUP = "log_backup";
    public static final String RUN_KIND_VERIFY_ONLY = "verify_only";
    public static final String RUN_KIND_DR_REHEARSAL = "dr_rehearsal";

    public static final Set<String> VALID_RUN_KINDS = Set.of(
            RUN_KIND_FULL_BACKUP,
            RUN_KIND_DIFF_BACKUP,
            RUN_KIND_LOG_BACKUP,
            RUN_KIND_VERIFY_ONLY,
            RUN_KIND_DR_REHEARSAL);

    public static final String TRIGGER_MANUAL = "manual";
    public static final String TRIGGER_SCHEDULED = "scheduled";

    public static final String STATUS_RUNNING = "running";
    public static final String STATUS_SUCCEEDED = "succeeded";
    public static final String STATUS_FAILED = "failed";
    public static final String STATUS_SIMULATED = "simulated";

    public static final String REHEARSAL_STATUS_PASSED = "passed";
    public static final String REHEARSAL_STATUS_FAILED = "failed";
    public static final String REHEARSAL_STATUS_SIMULATED = "simulated";

    public static final String HEALTH_HEALTHY = "healthy";
    public static final String HEALTH_ATTENTION = "attention";
    public static final String HEALTH_OVERDUE = "overdue";
    public static final String HEALTH_CRITICAL = "critical";

    public static final int DEFAULT_RPO_TARGET_MINUTES = 1440;
    public static final int DEFAULT_RTO_TARGET_MINUTES = 240;

    private BackupDrModels() {}

    public record BackupPolicyView(
            boolean enabled,
            String backupDirectory,
            String scheduleCron,
            int retentionDays,
            boolean verifyChecksum,
            boolean compressBackup,
            int rehearsalCadenceDays,
            String encryptionCertificate,
            boolean requireEncryption,
            String offsiteTargetUri,
            boolean offsiteImmutableLock,
            int rpoTargetMinutes,
            int rtoTargetMinutes,
            Instant lastBackupAt,
            String lastBackupStatus,
            Instant lastRehearsalAt,
            String lastRehearsalStatus) {}

    public record SaveBackupPolicyCommand(
            boolean enabled,
            String backupDirectory,
            String scheduleCron,
            int retentionDays,
            boolean verifyChecksum,
            boolean compressBackup,
            int rehearsalCadenceDays,
            String encryptionCertificate,
            boolean requireEncryption,
            String offsiteTargetUri,
            boolean offsiteImmutableLock,
            int rpoTargetMinutes,
            int rtoTargetMinutes) {

        /** Backward-compatible constructor defaulting to AES-256 encryption required and 24h RPO / 4h RTO. */
        public SaveBackupPolicyCommand(
                boolean enabled,
                String backupDirectory,
                String scheduleCron,
                int retentionDays,
                boolean verifyChecksum,
                boolean compressBackup,
                int rehearsalCadenceDays) {
            this(
                    enabled,
                    backupDirectory,
                    scheduleCron,
                    retentionDays,
                    verifyChecksum,
                    compressBackup,
                    rehearsalCadenceDays,
                    null,
                    true,
                    null,
                    false,
                    DEFAULT_RPO_TARGET_MINUTES,
                    DEFAULT_RTO_TARGET_MINUTES);
        }
    }

    public record DatabaseHealthSnapshot(
            String databaseName,
            String productVersion,
            String edition,
            String recoveryModel,
            BigDecimal totalSizeMb,
            boolean compressionSupported,
            int latestMigrationVersion) {}

    public record BackupRunRow(
            long id,
            String runKind,
            String triggerSource,
            String status,
            String databaseName,
            String backupPath,
            Long fileSizeBytes,
            String sha256Hex,
            Long durationMs,
            String rehearsalRowCountsJson,
            String summaryMessage,
            String triggeredByName,
            Instant startedAt,
            Instant finishedAt,
            boolean encrypted,
            String offsiteManifestSha256,
            Instant offsiteSyncedAt,
            Boolean rpoCompliant,
            Boolean rtoCompliant) {}

    public record BackupDrDashboard(
            BackupPolicyView policy,
            DatabaseHealthSnapshot dbHealth,
            List<BackupRunRow> recentRuns,
            String overallHealthStatus,
            String overallHealthLabel,
            Long daysSinceBackup,
            Long daysSinceRehearsal,
            boolean canManage) {

        public BackupDrDashboard {
            recentRuns = recentRuns == null ? List.of() : List.copyOf(recentRuns);
        }
    }
}
