package org.hydrogen.domain.ops;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.sql.DataSource;
import org.hydrogen.db.audit.ActorContextConnection;
import org.hydrogen.db.lock.AppLockService;
import org.hydrogen.domain.ops.BackupDrModels.BackupDrDashboard;
import org.hydrogen.domain.ops.BackupDrModels.BackupPolicyView;
import org.hydrogen.domain.ops.BackupDrModels.BackupRunRow;
import org.hydrogen.domain.ops.BackupDrModels.DatabaseHealthSnapshot;
import org.hydrogen.domain.ops.BackupDrModels.SaveBackupPolicyCommand;
import org.hydrogen.dr.crypto.DistrictEnvelopeCipher;
import org.hydrogen.dr.crypto.EnvelopeCryptoException;
import org.hydrogen.dr.crypto.KeyEncryptionKey;
import org.hydrogen.dr.crypto.KeyRing;
import org.hydrogen.dr.crypto.WrappedDek;
import org.hydrogen.dr.sqlserver.DistrictBackupRehearsalService;
import org.hydrogen.dr.sqlserver.DrRehearsalReport;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.stereotype.Service;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

/**
 * Self-hosted SQL Server Backup &amp; DR Rehearsal Operations service ({@code V059}, hardened by {@code V063}).
 *
 * <p>Provides:
 * <ul>
 *   <li>Live SQL Server health telemetry (edition, product version, recovery model, exact MB size,
 *       compression capability, and Flyway migration version);</li>
 *   <li>Singleton district backup policy management with strict path-traversal, encryption-certificate,
 *       offsite-URI, RPO/RTO bounds, and SQL metacharacter validation audited through
 *       {@link ActorContextConnection};</li>
 *   <li>Fail-closed AES-256 backup encryption ({@code ENCRYPTION (ALGORITHM = AES_256, SERVER CERTIFICATE = [...])})
 *       and PITR transaction log backups ({@code log_backup}) serialized behind SQL Server application lock
 *       {@code ops:backup:<dbName>};</li>
 *   <li>Live isolated {@code .bak} restore rehearsal wiring via {@link DistrictBackupRehearsalService}
 *       (never claiming DR rehearsal passed when running only in-database schema/cipher checks);</li>
 *   <li>Self-hosted PowerShell backup script generation enforcing {@code Encrypt=True}, AES-256 backup
 *       encryption, deterministic SHA-256/HMAC manifest generation, and optional immutable offsite sync.</li>
 * </ul>
 */
@Service
public class BackupDrService {

    public static final String BACKUP_LOCK_PREFIX = "ops:backup:";

    private static final int MIN_RETENTION_DAYS = 7;
    private static final int MAX_RETENTION_DAYS = 365;
    private static final int MIN_REHEARSAL_CADENCE_DAYS = 1;
    private static final int MAX_REHEARSAL_CADENCE_DAYS = 180;
    private static final int MIN_RPO_TARGET_MINUTES = 15;
    private static final int MAX_RPO_TARGET_MINUTES = 10_080;
    private static final int MIN_RTO_TARGET_MINUTES = 15;
    private static final int MAX_RTO_TARGET_MINUTES = 4_320;
    private static final int MAX_BACKUP_DIR_LENGTH = 400;
    private static final int MAX_OFFSITE_URI_LENGTH = 512;
    private static final int MAX_CRON_LENGTH = 64;
    private static final int MAX_SUMMARY_LENGTH = 1000;
    private static final int RECENT_RUNS_LIMIT = 25;
    private static final int LOCK_TIMEOUT_SECONDS = 5;
    private static final int BACKUP_TIMEOUT_SECONDS = 600;
    private static final int SQL_PERMISSION_DENIED = 229;

    private static final BigDecimal BYTES_PER_PAGE_KB = BigDecimal.valueOf(8L);
    private static final BigDecimal KB_PER_MB = BigDecimal.valueOf(1024L);

    private static final Pattern CRON_CHARS = Pattern.compile("^[0-9*/,\\-?LW#A-Za-z ]{5,64}$");
    private static final Pattern SAFE_DB_IDENTIFIER = Pattern.compile("^[A-Za-z0-9_.-]{1,128}$");
    private static final Pattern SAFE_CERT_IDENTIFIER = Pattern.compile("^[A-Za-z0-9_]{1,128}$");
    private static final Pattern LEADING_INT = Pattern.compile("^(\\d+)");
    private static final DateTimeFormatter FILE_STAMP =
            DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC);
    private static final HexFormat HEX = HexFormat.of();
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final Logger log = LoggerFactory.getLogger(BackupDrService.class);

    private static final List<String> CORE_COUNT_TABLES = List.of(
            "students",
            "enrollments",
            "attendance_records",
            "gradebook_scores",
            "transcript_entries");

    private final AppLockService locks;
    private final Clock clock;
    private final DistrictBackupRehearsalService rehearsalService;

    @Autowired
    BackupDrService(
            ObjectProvider<AppLockService> locksProvider,
            ObjectProvider<DistrictBackupRehearsalService> rehearsalServiceProvider) {
        this(
                locksProvider == null ? new AppLockService() : locksProvider.getIfAvailable(AppLockService::new),
                Clock.systemUTC(),
                rehearsalServiceProvider == null ? null : rehearsalServiceProvider.getIfAvailable());
    }

    public BackupDrService(ObjectProvider<AppLockService> locksProvider) {
        this(locksProvider, null);
    }

    public BackupDrService() {
        this(new AppLockService(), Clock.systemUTC(), null);
    }

    public BackupDrService(AppLockService locks) {
        this(locks, Clock.systemUTC(), null);
    }

    public BackupDrService(AppLockService locks, Clock clock) {
        this(locks, clock, null);
    }

    BackupDrService(
            AppLockService locks,
            Clock clock,
            DistrictBackupRehearsalService rehearsalService) {
        this.locks = locks != null ? locks : new AppLockService();
        this.clock = clock != null ? clock : Clock.systemUTC();
        this.rehearsalService = rehearsalService;
    }

    // ---- RBAC --------------------------------------------------------------------------------------------

    /**
     * Returns {@code true} when {@code actorUserId} is an active user with an active, non-ended
     * role assignment holding {@code district.backups_manage} or {@code district.settings}.
     */
    public boolean canManageBackups(DataSource ds, long actorUserId) {
        Objects.requireNonNull(ds, "ds");
        if (actorUserId <= 0) {
            return false;
        }
        Long count = JdbcClient.create(ds)
                .sql("""
                        SELECT COUNT(*)
                        FROM dbo.user_role_assignments AS ura
                        JOIN dbo.role_permissions AS rp ON rp.role_id = ura.role_id
                        JOIN dbo.users AS u ON u.id = ura.user_id
                        WHERE ura.user_id = ?
                          AND ura.active = 1
                          AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
                          AND u.status COLLATE DATABASE_DEFAULT = N'active'
                          AND rp.permission_key COLLATE DATABASE_DEFAULT IN (?, ?)
                        """)
                .params(actorUserId, BackupDrModels.PERM_BACKUPS_MANAGE, BackupDrModels.PERM_DISTRICT_SETTINGS)
                .query(Long.class)
                .single();
        return count != null && count > 0;
    }

    private void requireManageAccess(DataSource ds, long actorUserId) {
        if (!canManageBackups(ds, actorUserId)) {
            throw new BackupDrAccessDeniedException(
                    "Missing required permission: " + BackupDrModels.PERM_BACKUPS_MANAGE);
        }
    }

    // ---- Dashboard & Health Telemetry --------------------------------------------------------------------

    /**
     * Loads live SQL Server health telemetry, singleton backup policy, 25 most recent backup/DR runs,
     * and overall health classification ({@code healthy}, {@code attention}, or {@code critical}).
     */
    public BackupDrDashboard loadDashboard(DataSource ds, long actorUserId) {
        Objects.requireNonNull(ds, "ds");
        requireManageAccess(ds, actorUserId);

        JdbcClient jdbc = JdbcClient.create(ds);
        DatabaseHealthSnapshot dbHealth = queryDatabaseHealth(jdbc);
        BackupPolicyView policy = loadPolicyRow(jdbc);
        List<BackupRunRow> recentRuns = loadRecentRuns(jdbc, RECENT_RUNS_LIMIT);

        Instant now = clock.instant();
        Long minutesSinceBackup = policy.lastBackupAt() == null
                ? null
                : Math.max(0L, Duration.between(policy.lastBackupAt(), now).toMinutes());
        Long daysSinceBackup = policy.lastBackupAt() == null
                ? null
                : Math.max(0L, Duration.between(policy.lastBackupAt(), now).toDays());
        Long daysSinceRehearsal = policy.lastRehearsalAt() == null
                ? null
                : Math.max(0L, Duration.between(policy.lastRehearsalAt(), now).toDays());

        boolean hasRecentEncryptedBackup = hasRecentSucceededEncryptedBackup(jdbc, policy, now);
        boolean hasRecentOffsiteSync = hasRecentOffsiteSyncedBackup(jdbc, policy, now);

        HealthSummary health = computeOverallHealth(
                policy,
                minutesSinceBackup,
                daysSinceRehearsal,
                hasRecentEncryptedBackup,
                hasRecentOffsiteSync);

        return new BackupDrDashboard(
                policy,
                dbHealth,
                recentRuns,
                health.status(),
                health.label(),
                daysSinceBackup,
                daysSinceRehearsal,
                true);
    }

    // ---- Policy Configuration ----------------------------------------------------------------------------

    /**
     * Validates and updates the singleton district backup policy ({@code id = 1}) through
     * {@link ActorContextConnection}.
     */
    public BackupPolicyView savePolicy(DataSource ds, long actorUserId, SaveBackupPolicyCommand command) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(command, "command");
        requireManageAccess(ds, actorUserId);

        String normalizedDir = validateBackupDirectory(command.backupDirectory());
        String normalizedCron = validateScheduleCron(command.scheduleCron());
        String normalizedCert = validateEncryptionCertificate(command.encryptionCertificate());
        String normalizedOffsiteUri = validateOffsiteTargetUri(command.offsiteTargetUri());

        int retentionDays = command.retentionDays();
        if (retentionDays < MIN_RETENTION_DAYS || retentionDays > MAX_RETENTION_DAYS) {
            throw new IllegalArgumentException(
                    "Retention period must be between " + MIN_RETENTION_DAYS + " and " + MAX_RETENTION_DAYS + " days.");
        }
        int rehearsalCadenceDays = command.rehearsalCadenceDays();
        if (rehearsalCadenceDays < MIN_REHEARSAL_CADENCE_DAYS || rehearsalCadenceDays > MAX_REHEARSAL_CADENCE_DAYS) {
            throw new IllegalArgumentException(
                    "DR rehearsal cadence must be between " + MIN_REHEARSAL_CADENCE_DAYS + " and "
                            + MAX_REHEARSAL_CADENCE_DAYS + " days.");
        }
        int rpoTargetMinutes = command.rpoTargetMinutes();
        if (rpoTargetMinutes < MIN_RPO_TARGET_MINUTES || rpoTargetMinutes > MAX_RPO_TARGET_MINUTES) {
            throw new IllegalArgumentException(
                    "RPO target must be between " + MIN_RPO_TARGET_MINUTES + " and "
                            + MAX_RPO_TARGET_MINUTES + " minutes.");
        }
        int rtoTargetMinutes = command.rtoTargetMinutes();
        if (rtoTargetMinutes < MIN_RTO_TARGET_MINUTES || rtoTargetMinutes > MAX_RTO_TARGET_MINUTES) {
            throw new IllegalArgumentException(
                    "RTO target must be between " + MIN_RTO_TARGET_MINUTES + " and "
                            + MAX_RTO_TARGET_MINUTES + " minutes.");
        }
        boolean offsiteImmutableLock = command.offsiteImmutableLock() && normalizedOffsiteUri != null;

        try {
            new ActorContextConnection(ds).runAs(actorUserId, conn -> {
                int updated;
                try (PreparedStatement ps = conn.prepareStatement("""
                        UPDATE dbo.district_backup_policies
                        SET enabled = ?,
                            backup_directory = ?,
                            schedule_cron = ?,
                            retention_days = ?,
                            verify_checksum = ?,
                            compress_backup = ?,
                            rehearsal_cadence_days = ?,
                            encryption_certificate = ?,
                            require_encryption = ?,
                            offsite_target_uri = ?,
                            offsite_immutable_lock = ?,
                            rpo_target_minutes = ?,
                            rto_target_minutes = ?,
                            updated_by_user_id = ?,
                            updated_at = SYSUTCDATETIME()
                        WHERE id = 1
                        """)) {
                    ps.setBoolean(1, command.enabled());
                    ps.setString(2, normalizedDir);
                    ps.setString(3, normalizedCron);
                    ps.setInt(4, retentionDays);
                    ps.setBoolean(5, command.verifyChecksum());
                    ps.setBoolean(6, command.compressBackup());
                    ps.setInt(7, rehearsalCadenceDays);
                    setNullableString(ps, 8, normalizedCert);
                    ps.setBoolean(9, command.requireEncryption());
                    setNullableString(ps, 10, normalizedOffsiteUri);
                    ps.setBoolean(11, offsiteImmutableLock);
                    ps.setInt(12, rpoTargetMinutes);
                    ps.setInt(13, rtoTargetMinutes);
                    ps.setLong(14, actorUserId);
                    updated = ps.executeUpdate();
                }
                if (updated == 0) {
                    try (PreparedStatement ins = conn.prepareStatement("""
                            INSERT INTO dbo.district_backup_policies
                                (id, enabled, backup_directory, schedule_cron, retention_days,
                                 verify_checksum, compress_backup, rehearsal_cadence_days,
                                 encryption_certificate, require_encryption, offsite_target_uri,
                                 offsite_immutable_lock, rpo_target_minutes, rto_target_minutes,
                                 updated_by_user_id)
                            VALUES (1, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                            """)) {
                        ins.setBoolean(1, command.enabled());
                        ins.setString(2, normalizedDir);
                        ins.setString(3, normalizedCron);
                        ins.setInt(4, retentionDays);
                        ins.setBoolean(5, command.verifyChecksum());
                        ins.setBoolean(6, command.compressBackup());
                        ins.setInt(7, rehearsalCadenceDays);
                        setNullableString(ins, 8, normalizedCert);
                        ins.setBoolean(9, command.requireEncryption());
                        setNullableString(ins, 10, normalizedOffsiteUri);
                        ins.setBoolean(11, offsiteImmutableLock);
                        ins.setInt(12, rpoTargetMinutes);
                        ins.setInt(13, rtoTargetMinutes);
                        ins.setLong(14, actorUserId);
                        ins.executeUpdate();
                    }
                }
            });
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to save district backup policy", ex);
        }

        return loadPolicyRow(JdbcClient.create(ds));
    }

    // ---- Backup & DR Rehearsal Execution -----------------------------------------------------------------

    /**
     * Executes a manual backup, transaction log backup, verification, or DR rehearsal run serialized behind
     * {@link AppLockService} ({@code ops:backup:<dbName>}).
     */
    public BackupRunRow triggerBackupRun(DataSource ds, long actorUserId, String runKind, boolean dryRun) {
        Objects.requireNonNull(ds, "ds");
        requireManageAccess(ds, actorUserId);

        String normalizedKind = normalizeRunKind(runKind);
        return executeBackupRun(ds, actorUserId, BackupDrModels.TRIGGER_MANUAL, normalizedKind, dryRun);
    }

    /** Executes a PITR transaction log backup ({@code BACKUP LOG ... WITH ENCRYPTION}). */
    public BackupRunRow runLogBackup(DataSource ds, long actorUserId, boolean dryRun) {
        return triggerBackupRun(ds, actorUserId, BackupDrModels.RUN_KIND_LOG_BACKUP, dryRun);
    }

    /** Executes a DR rehearsal (live isolated {@code .bak} restore when wired, or schema/cipher check only). */
    public BackupRunRow runDrRehearsal(DataSource ds, long actorUserId, boolean dryRun) {
        return triggerBackupRun(ds, actorUserId, BackupDrModels.RUN_KIND_DR_REHEARSAL, dryRun);
    }

    /**
     * Worker entry point for scheduled runs: checks whether {@code dbo.district_backup_policies.enabled = 1}
     * and the district has exceeded its configured {@code rpo_target_minutes} since {@code last_backup_at}.
     * When due, runs the requested {@code runKind} serialized behind {@link AppLockService}.
     */
    public Optional<BackupRunRow> runScheduledBackupIfDue(DataSource ds, String runKind, boolean dryRun) {
        Objects.requireNonNull(ds, "ds");
        String normalizedKind = normalizeRunKind(runKind);
        JdbcClient jdbc = JdbcClient.create(ds);
        if (!hasBackupPolicyTable(jdbc)) {
            return Optional.empty();
        }
        BackupPolicyView policy = loadPolicyRow(jdbc);
        if (!policy.enabled()) {
            return Optional.empty();
        }
        Instant now = clock.instant();
        if (policy.lastBackupAt() != null
                && Duration.between(policy.lastBackupAt(), now).toMinutes() < policy.rpoTargetMinutes()) {
            return Optional.empty();
        }
        BackupRunRow row = executeBackupRun(ds, null, BackupDrModels.TRIGGER_SCHEDULED, normalizedKind, dryRun);
        return Optional.of(row);
    }

    private BackupRunRow executeBackupRun(
            DataSource ds,
            Long actorUserId,
            String triggerSource,
            String runKind,
            boolean dryRun) {
        JdbcClient jdbc = JdbcClient.create(ds);
        String dbName = queryCurrentDatabaseName(jdbc);
        String lockKey = BACKUP_LOCK_PREFIX + dbName;

        return locks.withTransactionLock(ds, lockKey, LOCK_TIMEOUT_SECONDS, lockJdbc ->
                outsideTransaction(ds).execute(status ->
                        runLockedBackup(ds, actorUserId, triggerSource, runKind, dryRun)));
    }

    private BackupRunRow runLockedBackup(
            DataSource ds,
            Long actorUserId,
            String triggerSource,
            String runKind,
            boolean dryRun) {
        long startNanos = System.nanoTime();
        JdbcClient jdbc = JdbcClient.create(ds);
        DatabaseHealthSnapshot dbHealth = queryDatabaseHealth(jdbc);
        BackupPolicyView policy = loadPolicyRow(jdbc);
        Instant runStartedAt = clock.instant();

        long runId = insertRunningRecord(ds, actorUserId, runKind, triggerSource, dbHealth.databaseName());

        Map<String, Object> verificationPayload = collectCoreRowCounts(jdbc);
        String finalStatus;
        String backupPath = null;
        Long fileSizeBytes = null;
        String sha256Hex = null;
        String summaryMessage;
        boolean encrypted = false;
        String offsiteManifestSha256 = null;
        Instant offsiteSyncedAt = null;
        Boolean rpoCompliant = null;
        Boolean rtoCompliant = null;
        boolean updateRehearsalPolicy = false;
        String policyRehearsalStatus = null;
        boolean updateBackupPolicyStatus = false;
        boolean updateBackupPolicyTimestamp = false;
        String policyBackupStatus = null;

        try {
            if (BackupDrModels.RUN_KIND_DR_REHEARSAL.equals(runKind)) {
                updateRehearsalPolicy = true;
                RehearsalOutcome outcome = executeDrRehearsal(
                        ds, jdbc, dbHealth, policy, verificationPayload, dryRun);
                finalStatus = outcome.runStatus();
                policyRehearsalStatus = outcome.policyStatus();
                backupPath = outcome.backupPath();
                sha256Hex = outcome.sha256Hex();
                encrypted = outcome.encrypted();
                rtoCompliant = outcome.rtoCompliant();
                rpoCompliant = computeCurrentRpoCompliance(policy, runStartedAt);
                summaryMessage = outcome.summaryMessage();
            } else if (BackupDrModels.RUN_KIND_VERIFY_ONLY.equals(runKind) || dryRun) {
                // P0-32: verify_only and dry-run checks MUST NEVER update last_backup_at or last_backup_status!
                backupPath = buildBackupFilePath(
                        validateBackupDirectory(policy.backupDirectory()),
                        dbHealth.databaseName(),
                        runKind,
                        runStartedAt);
                verificationPayload.put("flyway_latest_version", dbHealth.latestMigrationVersion());
                verificationPayload.put("recovery_model", dbHealth.recoveryModel());
                verificationPayload.put("compression_supported", dbHealth.compressionSupported());
                verificationPayload.put("planned_backup_path", backupPath);
                verificationPayload.put("require_encryption", policy.requireEncryption());
                verificationPayload.put("encryption_certificate_configured",
                        policy.encryptionCertificate() != null && !policy.encryptionCertificate().isBlank());
                verificationPayload.put("dry_run", true);
                String manifestJson = JSON.writeValueAsString(verificationPayload);
                sha256Hex = sha256Hex(manifestJson);
                rpoCompliant = computeCurrentRpoCompliance(policy, runStartedAt);
                finalStatus = BackupDrModels.STATUS_SIMULATED;
                summaryMessage = BackupDrModels.RUN_KIND_VERIFY_ONLY.equals(runKind)
                        ? "Non-destructive integrity verification passed (Flyway V"
                                + dbHealth.latestMigrationVersion() + ", database size "
                                + dbHealth.totalSizeMb() + " MB; does not replace an encrypted backup)."
                        : "Dry-run " + runKindLabel(runKind) + " verified target path " + backupPath
                                + " without writing disk media.";
            } else {
                updateBackupPolicyStatus = true;
                String validDir = validateBackupDirectory(policy.backupDirectory());
                backupPath = buildBackupFilePath(validDir, dbHealth.databaseName(), runKind, runStartedAt);
                LiveBackupOutcome outcome = executeLiveSqlBackup(ds, dbHealth, policy, runKind, backupPath);
                finalStatus = outcome.status();
                policyBackupStatus = outcome.status();
                updateBackupPolicyTimestamp = BackupDrModels.STATUS_SUCCEEDED.equals(outcome.status());
                fileSizeBytes = outcome.fileSizeBytes();
                sha256Hex = outcome.sha256Hex();
                encrypted = outcome.encrypted();
                offsiteManifestSha256 = outcome.offsiteManifestSha256();
                offsiteSyncedAt = outcome.offsiteSyncedAt();
                rpoCompliant = BackupDrModels.STATUS_SUCCEEDED.equals(outcome.status());
                verificationPayload.put("encrypted", encrypted);
                verificationPayload.put("require_encryption", policy.requireEncryption());
                if (policy.encryptionCertificate() != null) {
                    verificationPayload.put("encryption_certificate", policy.encryptionCertificate());
                }
                summaryMessage = outcome.summaryMessage();
            }
        } catch (RuntimeException ex) {
            log.warn("Backup/DR run {} ({}) failed for database {}", runId, runKind, dbHealth.databaseName(), ex);
            finalStatus = BackupDrModels.STATUS_FAILED;
            if (BackupDrModels.RUN_KIND_DR_REHEARSAL.equals(runKind)) {
                updateRehearsalPolicy = true;
                policyRehearsalStatus = BackupDrModels.REHEARSAL_STATUS_FAILED;
                rtoCompliant = Boolean.FALSE;
            } else if (!BackupDrModels.RUN_KIND_VERIFY_ONLY.equals(runKind) && !dryRun) {
                updateBackupPolicyStatus = true;
                policyBackupStatus = BackupDrModels.STATUS_FAILED;
                rpoCompliant = Boolean.FALSE;
            }
            summaryMessage = truncate("Run failed: " + safeErrorMessage(ex), MAX_SUMMARY_LENGTH);
        }

        long durationMs = Math.max(0L, (System.nanoTime() - startNanos) / 1_000_000L);
        String rowCountsJson = JSON.writeValueAsString(verificationPayload);

        finalizeRunAndPolicy(
                ds,
                actorUserId,
                runId,
                finalStatus,
                backupPath,
                fileSizeBytes,
                sha256Hex,
                durationMs,
                rowCountsJson,
                truncate(summaryMessage, MAX_SUMMARY_LENGTH),
                encrypted,
                offsiteManifestSha256,
                offsiteSyncedAt,
                rpoCompliant,
                rtoCompliant,
                updateBackupPolicyStatus,
                updateBackupPolicyTimestamp,
                policyBackupStatus,
                updateRehearsalPolicy,
                policyRehearsalStatus);

        return loadRunById(jdbc, runId);
    }

    private record RehearsalOutcome(
            String runStatus,
            String policyStatus,
            String backupPath,
            String sha256Hex,
            boolean encrypted,
            Boolean rtoCompliant,
            String summaryMessage) {}

    private RehearsalOutcome executeDrRehearsal(
            DataSource ds,
            JdbcClient jdbc,
            DatabaseHealthSnapshot dbHealth,
            BackupPolicyView policy,
            Map<String, Object> verificationPayload,
            boolean dryRun) {
        // Path 1: Real isolated .bak restore rehearsal when DistrictBackupRehearsalService is wired and !dryRun.
        if (rehearsalService != null
                && !dryRun
                && DistrictBackupRehearsalService.isAllowedDatabaseName(dbHealth.databaseName())) {
            DrRehearsalReport report = rehearsalService.rehearse(dbHealth.databaseName());
            boolean backupEncrypted = report.backup() != null && report.backup().encrypted();
            long rtoLimitMs = (long) policy.rtoTargetMinutes() * 60_000L;
            boolean withinRto = report.passed() && report.durationMillis() <= rtoLimitMs;

            verificationPayload.put("isolated_restore_rehearsal", true);
            verificationPayload.put("rehearsal_database", report.rehearsalDatabase());
            verificationPayload.put("rehearsal_status", report.status().name());
            verificationPayload.put("rehearsal_duration_ms", report.durationMillis());
            verificationPayload.put("backup_encrypted", backupEncrypted);
            verificationPayload.put("backup_file_deleted", report.backupFileDeleted());
            verificationPayload.put("rehearsal_database_dropped", report.rehearsalDatabaseDropped());
            verificationPayload.put("flyway_latest_version", dbHealth.latestMigrationVersion());
            verificationPayload.put("rto_target_minutes", policy.rtoTargetMinutes());
            verificationPayload.put("rto_compliant", withinRto);

            String canonicalJson = JSON.writeValueAsString(verificationPayload);
            String digest = sha256Hex(canonicalJson);

            if (!report.passed()) {
                List<String> failedChecks = report.checks().stream()
                        .filter(c -> c.outcome() == DrRehearsalReport.Outcome.FAIL)
                        .map(c -> c.name() + ": " + c.detail())
                        .toList();
                return new RehearsalOutcome(
                        BackupDrModels.STATUS_FAILED,
                        BackupDrModels.REHEARSAL_STATUS_FAILED,
                        report.backupPath(),
                        digest,
                        backupEncrypted,
                        Boolean.FALSE,
                        "Isolated .bak restore DR rehearsal failed: " + String.join("; ", failedChecks));
            }

            String rtoText = withinRto
                    ? "within RTO target (" + policy.rtoTargetMinutes() + " min)"
                    : "EXCEEDED RTO target (" + policy.rtoTargetMinutes() + " min)";
            String summary = "Isolated .bak restore DR rehearsal passed for " + dbHealth.databaseName()
                    + " (" + report.rehearsalDatabase() + ") in " + report.durationMillis() + " ms — "
                    + rtoText
                    + (backupEncrypted ? ", AES-256 encrypted." : ", unencrypted rehearsal media.");
            return new RehearsalOutcome(
                    BackupDrModels.STATUS_SUCCEEDED,
                    BackupDrModels.REHEARSAL_STATUS_PASSED,
                    report.backupPath(),
                    digest,
                    backupEncrypted,
                    withinRto,
                    summary);
        }

        // Path 2: No isolated .bak restore target / rehearsal service wired — run in-DB checks only and
        // NEVER claim "DR rehearsal passed" (P1-37).
        List<String> failures = new ArrayList<>();

        int failedMigrations = countFailedFlywayMigrations(jdbc);
        boolean flywayOk = dbHealth.latestMigrationVersion() > 0 && failedMigrations == 0;
        if (!flywayOk) {
            failures.add("Flyway schema history reported latest version V" + dbHealth.latestMigrationVersion()
                    + " with " + failedMigrations + " failed migration(s)");
        }

        boolean cryptoOk = verifyEnvelopeCipherRoundTrip(dbHealth.databaseName());
        if (!cryptoOk) {
            failures.add("AES-256-GCM envelope cipher round-trip self-test failed");
        }

        SisQueryIsolationResult isolation = verifySisQueryIsolation(ds);
        if (isolation.breached()) {
            failures.add("sis_query isolation breach: dbo.district_backup_policies was readable");
        }

        verificationPayload.put("isolated_restore_rehearsal", false);
        verificationPayload.put("flyway_latest_version", dbHealth.latestMigrationVersion());
        verificationPayload.put("flyway_failed_migrations", failedMigrations);
        verificationPayload.put("flyway_integrity_verified", flywayOk);
        verificationPayload.put("envelope_crypto_verified", cryptoOk);
        verificationPayload.put("sis_query_isolation_verified", isolation.verified());

        String canonicalJson = JSON.writeValueAsString(verificationPayload);
        String digest = sha256Hex(canonicalJson);

        if (!failures.isEmpty()) {
            return new RehearsalOutcome(
                    BackupDrModels.STATUS_FAILED,
                    BackupDrModels.REHEARSAL_STATUS_FAILED,
                    null,
                    digest,
                    false,
                    Boolean.FALSE,
                    "Schema & cipher check failed: " + String.join("; ", failures));
        }

        String isolationNote = isolation.verified()
                ? "sis_query SQL 229 denial confirmed"
                : "sis_query check skipped (principal impersonation unavailable)";
        String summary = "Schema & cipher check only — isolated .bak restore rehearsal required for DR compliance "
                + "(Flyway V" + dbHealth.latestMigrationVersion()
                + " clean, AES-256-GCM envelope round-trip passed, " + isolationNote + ").";

        return new RehearsalOutcome(
                BackupDrModels.STATUS_SIMULATED,
                BackupDrModels.REHEARSAL_STATUS_SIMULATED,
                null,
                digest,
                false,
                null,
                summary);
    }

    private record LiveBackupOutcome(
            String status,
            Long fileSizeBytes,
            String sha256Hex,
            boolean encrypted,
            String offsiteManifestSha256,
            Instant offsiteSyncedAt,
            String summaryMessage) {}

    private LiveBackupOutcome executeLiveSqlBackup(
            DataSource ds,
            DatabaseHealthSnapshot dbHealth,
            BackupPolicyView policy,
            String runKind,
            String backupPath) {
        String cert = validateEncryptionCertificate(policy.encryptionCertificate());
        if (policy.requireEncryption() && cert == null) {
            return new LiveBackupOutcome(
                    BackupDrModels.STATUS_FAILED,
                    null,
                    null,
                    false,
                    null,
                    null,
                    "Backup refused (fail-closed): AES-256 backup encryption is required by policy, but no SQL Server "
                            + "backup certificate is configured. Create a Database Master Key and backup certificate in "
                            + "master (CREATE CERTIFICATE HydrogenBackupCert WITH SUBJECT = 'Hydrogen SIS Backup Encryption'), "
                            + "export the certificate and private key offline, then configure its name in Backup Policy.");
        }

        boolean logBackup = BackupDrModels.RUN_KIND_LOG_BACKUP.equals(runKind);
        boolean differential = BackupDrModels.RUN_KIND_DIFF_BACKUP.equals(runKind);
        if (logBackup
                && !"FULL".equalsIgnoreCase(dbHealth.recoveryModel())
                && !"BULK_LOGGED".equalsIgnoreCase(dbHealth.recoveryModel())) {
            return new LiveBackupOutcome(
                    BackupDrModels.STATUS_FAILED,
                    null,
                    null,
                    false,
                    null,
                    null,
                    "Transaction log backup (PITR) requires FULL or BULK_LOGGED recovery model, but database '"
                            + dbHealth.databaseName() + "' is in " + dbHealth.recoveryModel()
                            + " recovery model. Switch to FULL recovery and complete a full backup baseline first.");
        }

        String quotedDb = quoteDatabaseIdentifier(dbHealth.databaseName());
        boolean useCompression = policy.compressBackup() && dbHealth.compressionSupported();

        StringBuilder sql = new StringBuilder(logBackup ? "BACKUP LOG " : "BACKUP DATABASE ")
                .append(quotedDb)
                .append(" TO DISK = ? WITH INIT");
        if (cert != null) {
            sql.append(", ENCRYPTION (ALGORITHM = AES_256, SERVER CERTIFICATE = [")
                    .append(cert)
                    .append("])");
        }
        if (policy.verifyChecksum()) {
            sql.append(", CHECKSUM");
        }
        sql.append(", STATS = 10");
        if (differential) {
            sql.append(", DIFFERENTIAL");
        }
        if (useCompression) {
            sql.append(", COMPRESSION");
        }

        try (Connection backupConn = ds.getConnection()) {
            backupConn.setAutoCommit(true);
            executeDrainedStatement(backupConn, sql.toString(), backupPath);

            boolean verified = false;
            if (policy.verifyChecksum()) {
                executeDrainedStatement(
                        backupConn,
                        "RESTORE VERIFYONLY FROM DISK = ? WITH CHECKSUM",
                        backupPath);
                verified = true;
            }

            Long sizeBytes = readBackupSizeBytes(backupConn, dbHealth.databaseName(), backupPath);
            String sha256 = computeLocalFileSha256Quietly(backupPath);
            boolean encrypted = cert != null;

            String kindPrefix = logBackup ? "Transaction log" : (differential ? "Differential" : "Full");
            String summary = kindPrefix + " backup completed for "
                    + dbHealth.databaseName() + " to " + backupPath
                    + (encrypted ? " (AES-256 encrypted with [" + cert + "])" : " (unencrypted)")
                    + (useCompression ? " (compressed)" : " (uncompressed)")
                    + (verified ? " and passed RESTORE VERIFYONLY WITH CHECKSUM." : ".");
            return new LiveBackupOutcome(
                    BackupDrModels.STATUS_SUCCEEDED,
                    sizeBytes,
                    sha256,
                    encrypted,
                    null,
                    null,
                    summary);
        } catch (SQLException ex) {
            String actionable = buildActionableBackupError(ex, backupPath, differential, logBackup);
            log.warn("SQL Server {} failed for database {} at {}: {}",
                    runKind, dbHealth.databaseName(), backupPath, actionable);
            return new LiveBackupOutcome(
                    BackupDrModels.STATUS_FAILED, null, null, false, null, null, actionable);
        }
    }

    // ---- PowerShell Backup Script Generator --------------------------------------------------------------

    /**
     * Generates a self-hosted PowerShell backup script preconfigured with {@code Encrypt=True},
     * AES-256 SQL Server backup encryption, DMK/certificate setup instructions, {@code RESTORE VERIFYONLY},
     * deterministic SHA-256/HMAC manifest creation, and optional immutable offsite upload.
     */
    public String generateBackupScript(DataSource ds, long actorUserId) {
        Objects.requireNonNull(ds, "ds");
        requireManageAccess(ds, actorUserId);

        JdbcClient jdbc = JdbcClient.create(ds);
        DatabaseHealthSnapshot dbHealth = queryDatabaseHealth(jdbc);
        BackupPolicyView policy = loadPolicyRow(jdbc);

        String dbName = escapePowerShellSingleQuoted(dbHealth.databaseName());
        String backupDir = escapePowerShellSingleQuoted(policy.backupDirectory());
        String scheduleCron = escapePowerShellSingleQuoted(policy.scheduleCron());
        String certName = escapePowerShellSingleQuoted(
                policy.encryptionCertificate() == null ? "" : policy.encryptionCertificate());
        String offsiteUri = escapePowerShellSingleQuoted(
                policy.offsiteTargetUri() == null ? "" : policy.offsiteTargetUri());
        boolean useCompression = policy.compressBackup() && dbHealth.compressionSupported();

        StringBuilder ps = new StringBuilder(4096);
        ps.append("#Requires -Version 5.1\n");
        ps.append("<#\n");
        ps.append(".SYNOPSIS\n");
        ps.append("    Self-hosted AES-256 encrypted SQL Server backup, manifest, and offsite sync script for Hydrogen SIS.\n");
        ps.append(".DESCRIPTION\n");
        ps.append("    Runs an AES-256 encrypted, checksum-verified SQL Server backup (Full or Log) over a TLS-encrypted\n");
        ps.append("    SqlClient connection (Encrypt=True), validates media integrity with RESTORE VERIFYONLY,\n");
        ps.append("    writes a deterministic SHA-256 (and optional HMAC-SHA256) manifest, optionally uploads to\n");
        ps.append("    immutable offsite storage (S3 Object Lock / Azure Immutable Blob), and prunes expired archives.\n");
        ps.append("    Recommended scheduled backup period (cron): ").append(policy.scheduleCron()).append('\n');
        ps.append("    Configured SLA targets: RPO <= ").append(policy.rpoTargetMinutes())
                .append(" min, RTO <= ").append(policy.rtoTargetMinutes()).append(" min.\n");
        ps.append("\n");
        ps.append("    ONE-TIME SQL SERVER ENCRYPTION PROVISIONING (run in master as sysadmin):\n");
        ps.append("      USE master;\n");
        ps.append("      CREATE MASTER KEY ENCRYPTION BY PASSWORD = '<strong-offline-escrowed-password>';\n");
        ps.append("      CREATE CERTIFICATE HydrogenBackupCert WITH SUBJECT = 'Hydrogen SIS AES-256 Backup Encryption';\n");
        ps.append("      -- Export and store BOTH files in an offline vault separate from backup storage:\n");
        ps.append("      BACKUP CERTIFICATE HydrogenBackupCert TO FILE = 'C:\\SecureVault\\HydrogenBackupCert.cer'\n");
        ps.append("          WITH PRIVATE KEY (FILE = 'C:\\SecureVault\\HydrogenBackupCert.pvk',\n");
        ps.append("                            ENCRYPTION BY PASSWORD = '<separate-private-key-password>');\n");
        ps.append("#>\n\n");
        ps.append("param(\n");
        ps.append("    [string]$SqlServerInstance      = 'localhost',\n");
        ps.append("    [string]$DatabaseName           = '").append(dbName).append("',\n");
        ps.append("    [string]$BackupDirectory        = '").append(backupDir).append("',\n");
        ps.append("    [ValidateSet('Full','Log')][string]$BackupKind = 'Full',\n");
        ps.append("    [int]$RetentionDays             = ").append(policy.retentionDays()).append(",\n");
        ps.append("    [bool]$VerifyChecksum           = ").append(policy.verifyChecksum() ? "$true" : "$false").append(",\n");
        ps.append("    [bool]$CompressBackup           = ").append(useCompression ? "$true" : "$false").append(",\n");
        ps.append("    [string]$EncryptionCertificate  = '").append(certName).append("',\n");
        ps.append("    [bool]$RequireEncryption        = ").append(policy.requireEncryption() ? "$true" : "$false").append(",\n");
        ps.append("    [string]$OffsiteTargetUri       = '").append(offsiteUri).append("',\n");
        ps.append("    [bool]$OffsiteImmutableLock     = ").append(policy.offsiteImmutableLock() ? "$true" : "$false").append(",\n");
        ps.append("    [string]$ScheduleCron           = '").append(scheduleCron).append("',\n");
        ps.append("    [switch]$TrustServerCertificate\n");
        ps.append(")\n\n");
        ps.append("Set-StrictMode -Version Latest\n");
        ps.append("$ErrorActionPreference = 'Stop'\n\n");
        ps.append("if ($RequireEncryption -and [string]::IsNullOrWhiteSpace($EncryptionCertificate)) {\n");
        ps.append("    throw 'Backup refused (fail-closed): AES-256 backup encryption is required. Provision a SQL Server backup certificate in master and pass -EncryptionCertificate.'\n");
        ps.append("}\n");
        ps.append("if (-not [string]::IsNullOrWhiteSpace($EncryptionCertificate) -and ($EncryptionCertificate -cnotmatch '^[A-Za-z0-9_]{1,128}\\z')) {\n");
        ps.append("    throw 'EncryptionCertificate must contain only letters, digits, and underscores (1..128 characters).'\n");
        ps.append("}\n\n");
        ps.append("if (-not (Test-Path -LiteralPath $BackupDirectory)) {\n");
        ps.append("    New-Item -ItemType Directory -Path $BackupDirectory -Force | Out-Null\n");
        ps.append("}\n\n");
        ps.append("$timestamp  = (Get-Date).ToUniversalTime().ToString('yyyyMMddTHHmmssZ')\n");
        ps.append("$safeDbName = ($DatabaseName -replace '[^A-Za-z0-9_-]', '_')\n");
        ps.append("$ext        = if ($BackupKind -eq 'Log') { 'trn' } else { 'bak' }\n");
        ps.append("$suffix     = if ($BackupKind -eq 'Log') { 'log' } else { 'full' }\n");
        ps.append("$backupFile = Join-Path -Path $BackupDirectory -ChildPath (\"{0}_{1}_{2}.{3}\" -f $safeDbName, $suffix, $timestamp, $ext)\n\n");
        ps.append("$options = @('INIT')\n");
        ps.append("if (-not [string]::IsNullOrWhiteSpace($EncryptionCertificate)) {\n");
        ps.append("    $options += \"ENCRYPTION (ALGORITHM = AES_256, SERVER CERTIFICATE = [$EncryptionCertificate])\"\n");
        ps.append("}\n");
        ps.append("if ($VerifyChecksum) { $options += 'CHECKSUM' }\n");
        ps.append("$options += 'STATS = 10'\n");
        ps.append("if ($CompressBackup) { $options += 'COMPRESSION' }\n");
        ps.append("$withClause = $options -join ', '\n\n");
        ps.append("$connString = \"Server=$SqlServerInstance;Database=master;Integrated Security=True;Encrypt=True\"\n");
        ps.append("if ($TrustServerCertificate) {\n");
        ps.append("    $connString += ';TrustServerCertificate=True'\n");
        ps.append("}\n");
        ps.append("$conn = New-Object System.Data.SqlClient.SqlConnection($connString)\n");
        ps.append("$conn.Open()\n");
        ps.append("try {\n");
        ps.append("    $quotedDb = \"[$($DatabaseName.Replace(']', ']]'))]\"\n");
        ps.append("    $backupVerb = if ($BackupKind -eq 'Log') { 'BACKUP LOG' } else { 'BACKUP DATABASE' }\n");
        ps.append("    $backupCmd = $conn.CreateCommand()\n");
        ps.append("    $backupCmd.CommandTimeout = 3600\n");
        ps.append("    $backupCmd.CommandText = \"$backupVerb $quotedDb TO DISK = @path WITH $withClause\"\n");
        ps.append("    [void]$backupCmd.Parameters.AddWithValue('@path', $backupFile)\n");
        ps.append("    Write-Host \"Starting SQL Server $BackupKind backup for $DatabaseName -> $backupFile\"\n");
        ps.append("    [void]$backupCmd.ExecuteNonQuery()\n\n");
        ps.append("    $verifyCmd = $conn.CreateCommand()\n");
        ps.append("    $verifyCmd.CommandTimeout = 1800\n");
        ps.append("    if ($VerifyChecksum) {\n");
        ps.append("        $verifyCmd.CommandText = 'RESTORE VERIFYONLY FROM DISK = @path WITH CHECKSUM'\n");
        ps.append("    } else {\n");
        ps.append("        $verifyCmd.CommandText = 'RESTORE VERIFYONLY FROM DISK = @path'\n");
        ps.append("    }\n");
        ps.append("    [void]$verifyCmd.Parameters.AddWithValue('@path', $backupFile)\n");
        ps.append("    Write-Host \"Verifying archive integrity via RESTORE VERIFYONLY...\"\n");
        ps.append("    [void]$verifyCmd.ExecuteNonQuery()\n");
        ps.append("} finally {\n");
        ps.append("    $conn.Close()\n");
        ps.append("    $conn.Dispose()\n");
        ps.append("}\n\n");
        ps.append("$hash = (Get-FileHash -LiteralPath $backupFile -Algorithm SHA256).Hash.ToLowerInvariant()\n");
        ps.append("$manifestPath = \"$backupFile.manifest.json\"\n");
        ps.append("$manifestShaPath = \"$manifestPath.sha256\"\n");
        ps.append("$manifest = [ordered]@{\n");
        ps.append("    formatVersion         = 3\n");
        ps.append("    database              = $DatabaseName\n");
        ps.append("    backupKind            = $BackupKind\n");
        ps.append("    createdUtc            = $timestamp\n");
        ps.append("    file                  = (Split-Path -Leaf $backupFile)\n");
        ps.append("    sizeBytes             = (Get-Item -LiteralPath $backupFile).Length\n");
        ps.append("    sha256                = $hash\n");
        ps.append("    encrypted             = (-not [string]::IsNullOrWhiteSpace($EncryptionCertificate))\n");
        ps.append("    encryptionAlgorithm   = if (-not [string]::IsNullOrWhiteSpace($EncryptionCertificate)) { 'AES_256' } else { 'NONE' }\n");
        ps.append("    encryptionCertificate = $EncryptionCertificate\n");
        ps.append("    offsiteTargetUri      = $OffsiteTargetUri\n");
        ps.append("    offsiteImmutableLock  = $OffsiteImmutableLock\n");
        ps.append("}\n");
        ps.append("$manifestJson = ($manifest | ConvertTo-Json -Depth 4)\n");
        ps.append("if (-not [string]::IsNullOrWhiteSpace($env:HYDROGEN_BACKUP_MANIFEST_HMAC_KEY)) {\n");
        ps.append("    $hmac = New-Object System.Security.Cryptography.HMACSHA256([System.Text.Encoding]::UTF8.GetBytes($env:HYDROGEN_BACKUP_MANIFEST_HMAC_KEY))\n");
        ps.append("    try {\n");
        ps.append("        $sigBytes = $hmac.ComputeHash([System.Text.Encoding]::UTF8.GetBytes($manifestJson))\n");
        ps.append("        $manifest['manifestHmacSha256'] = ([System.BitConverter]::ToString($sigBytes) -replace '-', '').ToLowerInvariant()\n");
        ps.append("        $manifestJson = ($manifest | ConvertTo-Json -Depth 4)\n");
        ps.append("    } finally { $hmac.Dispose() }\n");
        ps.append("}\n");
        ps.append("Set-Content -LiteralPath $manifestPath -Value $manifestJson -Encoding UTF8\n");
        ps.append("$manifestSha256 = (Get-FileHash -LiteralPath $manifestPath -Algorithm SHA256).Hash.ToLowerInvariant()\n");
        ps.append("Set-Content -LiteralPath $manifestShaPath -Value (\"{0}  {1}\" -f $manifestSha256, (Split-Path -Leaf $manifestPath)) -Encoding ASCII\n");
        ps.append("Write-Host \"Backup verified. Archive SHA-256: $hash | Manifest SHA-256: $manifestSha256\"\n\n");
        ps.append("if (-not [string]::IsNullOrWhiteSpace($OffsiteTargetUri)) {\n");
        ps.append("    $retainUntilUtc = (Get-Date).ToUniversalTime().AddDays($RetentionDays).ToString('yyyy-MM-ddTHH:mm:ssZ')\n");
        ps.append("    if ($OffsiteTargetUri.StartsWith('s3://', [System.StringComparison]::OrdinalIgnoreCase)) {\n");
        ps.append("        $targetPrefix = $OffsiteTargetUri.TrimEnd('/')\n");
        ps.append("        foreach ($artifact in @($backupFile, $manifestPath, $manifestShaPath)) {\n");
        ps.append("            $leaf = Split-Path -Leaf $artifact\n");
        ps.append("            $dest = \"$targetPrefix/$leaf\"\n");
        ps.append("            if ($OffsiteImmutableLock) {\n");
        ps.append("                $bucketAndKey = $dest.Substring(5)\n");
        ps.append("                $slash = $bucketAndKey.IndexOf('/')\n");
        ps.append("                $bucket = $bucketAndKey.Substring(0, $slash)\n");
        ps.append("                $key = $bucketAndKey.Substring($slash + 1)\n");
        ps.append("                & aws s3api put-object --bucket $bucket --key $key --body $artifact --object-lock-mode COMPLIANCE --object-lock-retain-until-date $retainUntilUtc | Out-Null\n");
        ps.append("            } else {\n");
        ps.append("                & aws s3 cp $artifact $dest --sse AES256 | Out-Null\n");
        ps.append("            }\n");
        ps.append("            if ($LASTEXITCODE -ne 0) { throw \"Offsite S3 upload failed for $artifact\" }\n");
        ps.append("        }\n");
        ps.append("        Write-Host \"Offsite S3 upload complete ($OffsiteTargetUri, immutableLock=$OffsiteImmutableLock).\"\n");
        ps.append("    } elseif ($OffsiteTargetUri.StartsWith('https://', [System.StringComparison]::OrdinalIgnoreCase) -or $OffsiteTargetUri.StartsWith('azblob://', [System.StringComparison]::OrdinalIgnoreCase)) {\n");
        ps.append("        $targetPrefix = $OffsiteTargetUri.TrimEnd('/')\n");
        ps.append("        foreach ($artifact in @($backupFile, $manifestPath, $manifestShaPath)) {\n");
        ps.append("            $leaf = Split-Path -Leaf $artifact\n");
        ps.append("            & azcopy copy $artifact \"$targetPrefix/$leaf\" --check-md5 FailIfDifferent | Out-Null\n");
        ps.append("            if ($LASTEXITCODE -ne 0) { throw \"Offsite Azure Blob upload failed for $artifact\" }\n");
        ps.append("        }\n");
        ps.append("        Write-Host \"Offsite Azure Blob upload complete ($OffsiteTargetUri, immutableLock=$OffsiteImmutableLock; enforce container immutability policy at storage account).\"\n");
        ps.append("    }\n");
        ps.append("}\n\n");
        ps.append("$cutoff = (Get-Date).ToUniversalTime().AddDays(-$RetentionDays)\n");
        ps.append("Get-ChildItem -LiteralPath $BackupDirectory -Filter \"${safeDbName}_*.*\" -File |\n");
        ps.append("    Where-Object { ($_.Extension -in '.bak','.trn','.json','.sha256') -and $_.LastWriteTimeUtc -lt $cutoff } |\n");
        ps.append("    ForEach-Object {\n");
        ps.append("        Write-Host \"Pruning expired archive: $($_.FullName)\"\n");
        ps.append("        Remove-Item -LiteralPath $_.FullName -Force\n");
        ps.append("    }\n");
        ps.append("Write-Host \"Hydrogen SIS backup run completed successfully (retention: $RetentionDays days).\"\n");
        return ps.toString();
    }

    // ---- Validation Helpers ------------------------------------------------------------------------------

    static String validateBackupDirectory(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException("Backup directory is required.");
        }
        String trimmed = raw.trim();
        if (trimmed.length() > MAX_BACKUP_DIR_LENGTH) {
            throw new IllegalArgumentException(
                    "Backup directory must be " + MAX_BACKUP_DIR_LENGTH + " characters or fewer.");
        }
        if (trimmed.contains("..")) {
            throw new IllegalArgumentException("Backup directory must not contain '..' path traversal segments.");
        }
        if (containsDisallowedTokens(trimmed)) {
            throw new IllegalArgumentException(
                    "Backup directory contains disallowed characters or SQL/shell tokens.");
        }
        for (int i = 0; i < trimmed.length(); i++) {
            char ch = trimmed.charAt(i);
            if (ch < 0x20 || ch == 0x7F) {
                throw new IllegalArgumentException("Backup directory must not contain control characters.");
            }
        }
        return trimmed;
    }

    static String validateEncryptionCertificate(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String trimmed = raw.trim();
        if (!SAFE_CERT_IDENTIFIER.matcher(trimmed).matches()) {
            throw new IllegalArgumentException(
                    "Encryption certificate name must match [A-Za-z0-9_]{1,128}.");
        }
        return trimmed;
    }

    static String validateOffsiteTargetUri(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String trimmed = raw.trim();
        if (trimmed.length() > MAX_OFFSITE_URI_LENGTH) {
            throw new IllegalArgumentException(
                    "Offsite target URI must be " + MAX_OFFSITE_URI_LENGTH + " characters or fewer.");
        }
        String lower = trimmed.toLowerCase(Locale.ROOT);
        if (!lower.startsWith("s3://")
                && !lower.startsWith("https://")
                && !lower.startsWith("azblob://")
                && !lower.startsWith("gs://")) {
            throw new IllegalArgumentException(
                    "Offsite target URI must start with s3://, https://, azblob://, or gs://.");
        }
        if (trimmed.contains("..") || containsDisallowedTokens(trimmed)) {
            throw new IllegalArgumentException("Offsite target URI contains disallowed characters.");
        }
        for (int i = 0; i < trimmed.length(); i++) {
            char ch = trimmed.charAt(i);
            if (ch <= 0x20 || ch == 0x7F) {
                throw new IllegalArgumentException("Offsite target URI must not contain whitespace or control characters.");
            }
        }
        return trimmed;
    }

    private static boolean containsDisallowedTokens(String value) {
        return value.contains("'")
                || value.contains(";")
                || value.contains("--")
                || value.contains("/*")
                || value.contains("*/")
                || value.contains("\"")
                || value.contains("|")
                || value.contains("&")
                || value.contains("<")
                || value.contains(">")
                || value.contains("`")
                || value.contains("$");
    }

    static String validateScheduleCron(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException("Schedule cron expression is required.");
        }
        String trimmed = raw.trim().replaceAll("\\s+", " ");
        if (trimmed.length() > MAX_CRON_LENGTH || !CRON_CHARS.matcher(trimmed).matches()) {
            throw new IllegalArgumentException("Schedule cron expression contains invalid characters.");
        }
        String[] fields = trimmed.split(" ");
        if (fields.length != 5 && fields.length != 6) {
            throw new IllegalArgumentException(
                    "Schedule cron expression must have 5 or 6 whitespace-separated fields (for example '0 2 * * *').");
        }
        return trimmed;
    }

    static String normalizeRunKind(String runKind) {
        if (runKind == null || runKind.isBlank()) {
            throw new IllegalArgumentException("Run kind is required.");
        }
        String normalized = runKind.trim().toLowerCase(Locale.ROOT);
        if (!BackupDrModels.VALID_RUN_KINDS.contains(normalized)) {
            throw new IllegalArgumentException(
                    "Unsupported run kind '" + runKind + "'. Expected one of: " + BackupDrModels.VALID_RUN_KINDS);
        }
        return normalized;
    }

    private static String quoteDatabaseIdentifier(String dbName) {
        if (dbName == null || dbName.isBlank() || !SAFE_DB_IDENTIFIER.matcher(dbName).matches()) {
            throw new IllegalArgumentException("Unsafe database identifier for SQL backup: " + dbName);
        }
        return "[" + dbName + "]";
    }

    private static String buildBackupFilePath(String directory, String dbName, String runKind, Instant timestamp) {
        String sep = directory.contains("\\") || (directory.length() >= 2 && directory.charAt(1) == ':')
                ? "\\"
                : "/";
        String base = directory;
        while (base.length() > 1 && (base.endsWith("\\") || base.endsWith("/"))) {
            if (base.length() == 3 && base.charAt(1) == ':') {
                break;
            }
            base = base.substring(0, base.length() - 1);
        }
        String safeDb = dbName.replaceAll("[^A-Za-z0-9_-]", "_");
        String suffix = switch (runKind) {
            case BackupDrModels.RUN_KIND_FULL_BACKUP -> "full";
            case BackupDrModels.RUN_KIND_DIFF_BACKUP -> "diff";
            case BackupDrModels.RUN_KIND_LOG_BACKUP -> "log";
            case BackupDrModels.RUN_KIND_VERIFY_ONLY -> "verify";
            default -> "rehearsal";
        };
        String ext = BackupDrModels.RUN_KIND_LOG_BACKUP.equals(runKind) ? ".trn" : ".bak";
        String fileName = safeDb + "_" + suffix + "_" + FILE_STAMP.format(timestamp) + ext;
        String fullPath = base.endsWith("\\") || base.endsWith("/") ? base + fileName : base + sep + fileName;
        if (fullPath.length() > 500) {
            throw new IllegalArgumentException("Computed backup file path exceeds 500 characters.");
        }
        return fullPath;
    }

    // ---- Database Queries & Persistence ------------------------------------------------------------------

    private DatabaseHealthSnapshot queryDatabaseHealth(JdbcClient jdbc) {
        record BaseInfo(String dbName, String productVersion, String edition, String recoveryModel) {}

        BaseInfo info = jdbc.sql("""
                        SELECT
                            DB_NAME() AS db_name,
                            CAST(SERVERPROPERTY('ProductVersion') AS NVARCHAR(128)) AS product_version,
                            CAST(SERVERPROPERTY('Edition') AS NVARCHAR(256)) AS edition,
                            d.recovery_model_desc
                        FROM sys.databases AS d
                        WHERE d.database_id = DB_ID()
                        """)
                .query((rs, rowNum) -> new BaseInfo(
                        rs.getString("db_name"),
                        nonNullOrDefault(rs.getString("product_version"), "unknown"),
                        nonNullOrDefault(rs.getString("edition"), "unknown"),
                        nonNullOrDefault(rs.getString("recovery_model_desc"), "UNKNOWN")))
                .single();

        Long totalPages = jdbc.sql("SELECT COALESCE(SUM(CAST(size AS BIGINT)), 0) FROM sys.database_files")
                .query(Long.class)
                .single();
        BigDecimal totalSizeMb = BigDecimal.valueOf(totalPages == null ? 0L : totalPages)
                .multiply(BYTES_PER_PAGE_KB)
                .divide(KB_PER_MB, 2, RoundingMode.HALF_UP);

        boolean compressionSupported = !info.edition().toLowerCase(Locale.ROOT).contains("express");
        int latestMigrationVersion = queryLatestMigrationVersion(jdbc);

        return new DatabaseHealthSnapshot(
                info.dbName(),
                info.productVersion(),
                info.edition(),
                info.recoveryModel(),
                totalSizeMb,
                compressionSupported,
                latestMigrationVersion);
    }

    private int queryLatestMigrationVersion(JdbcClient jdbc) {
        try {
            List<String> versions = jdbc.sql("""
                            SELECT version
                            FROM dbo.flyway_schema_history
                            WHERE success = 1 AND version IS NOT NULL
                            """)
                    .query(String.class)
                    .list();
            int max = 0;
            for (String version : versions) {
                Matcher matcher = LEADING_INT.matcher(version.trim());
                if (matcher.find()) {
                    int parsed = Integer.parseInt(matcher.group(1));
                    if (parsed > max) {
                        max = parsed;
                    }
                }
            }
            return max;
        } catch (RuntimeException ex) {
            log.debug("Could not query dbo.flyway_schema_history for latest version: {}", ex.getMessage());
            return 0;
        }
    }

    private int countFailedFlywayMigrations(JdbcClient jdbc) {
        try {
            Integer count = jdbc.sql("SELECT COUNT(*) FROM dbo.flyway_schema_history WHERE success = 0")
                    .query(Integer.class)
                    .single();
            return count == null ? 0 : count;
        } catch (RuntimeException ex) {
            log.debug("Could not query failed migrations from dbo.flyway_schema_history: {}", ex.getMessage());
            return -1;
        }
    }

    private boolean hasBackupPolicyTable(JdbcClient jdbc) {
        Integer exists = jdbc.sql("""
                        SELECT CASE WHEN OBJECT_ID(N'dbo.district_backup_policies', N'U') IS NOT NULL THEN 1 ELSE 0 END
                        """)
                .query(Integer.class)
                .single();
        return exists != null && exists == 1;
    }

    private String queryCurrentDatabaseName(JdbcClient jdbc) {
        return jdbc.sql("SELECT DB_NAME()").query(String.class).single();
    }

    private BackupPolicyView loadPolicyRow(JdbcClient jdbc) {
        return jdbc.sql("""
                        SELECT enabled, backup_directory, schedule_cron, retention_days,
                               verify_checksum, compress_backup, rehearsal_cadence_days,
                               encryption_certificate, require_encryption, offsite_target_uri,
                               offsite_immutable_lock, rpo_target_minutes, rto_target_minutes,
                               last_backup_at, last_backup_status, last_rehearsal_at, last_rehearsal_status
                        FROM dbo.district_backup_policies
                        WHERE id = 1
                        """)
                .query((rs, rowNum) -> new BackupPolicyView(
                        rs.getBoolean("enabled"),
                        rs.getString("backup_directory"),
                        rs.getString("schedule_cron"),
                        rs.getInt("retention_days"),
                        rs.getBoolean("verify_checksum"),
                        rs.getBoolean("compress_backup"),
                        rs.getInt("rehearsal_cadence_days"),
                        rs.getString("encryption_certificate"),
                        rs.getBoolean("require_encryption"),
                        rs.getString("offsite_target_uri"),
                        rs.getBoolean("offsite_immutable_lock"),
                        rs.getInt("rpo_target_minutes"),
                        rs.getInt("rto_target_minutes"),
                        readUtcInstant(rs, "last_backup_at"),
                        rs.getString("last_backup_status"),
                        readUtcInstant(rs, "last_rehearsal_at"),
                        rs.getString("last_rehearsal_status")))
                .optional()
                .orElseGet(() -> new BackupPolicyView(
                        true,
                        "C:\\ProgramData\\HydrogenSIS\\backups",
                        "0 2 * * *",
                        30,
                        true,
                        true,
                        30,
                        null,
                        true,
                        null,
                        false,
                        BackupDrModels.DEFAULT_RPO_TARGET_MINUTES,
                        BackupDrModels.DEFAULT_RTO_TARGET_MINUTES,
                        null,
                        null,
                        null,
                        null));
    }

    private boolean hasRecentSucceededEncryptedBackup(JdbcClient jdbc, BackupPolicyView policy, Instant now) {
        LocalDateTime cutoffUtc = LocalDateTime.ofInstant(
                now.minus(Duration.ofMinutes(policy.rpoTargetMinutes())), ZoneOffset.UTC);
        Long count = jdbc.sql("""
                        SELECT COUNT(*)
                        FROM dbo.district_backup_runs
                        WHERE run_kind IN (N'full_backup', N'diff_backup', N'log_backup')
                          AND status = N'succeeded'
                          AND encrypted = 1
                          AND finished_at IS NOT NULL
                          AND finished_at >= ?
                        """)
                .param(cutoffUtc)
                .query(Long.class)
                .single();
        return count != null && count > 0;
    }

    private boolean hasRecentOffsiteSyncedBackup(JdbcClient jdbc, BackupPolicyView policy, Instant now) {
        LocalDateTime cutoffUtc = LocalDateTime.ofInstant(
                now.minus(Duration.ofMinutes(policy.rpoTargetMinutes())), ZoneOffset.UTC);
        Long count = jdbc.sql("""
                        SELECT COUNT(*)
                        FROM dbo.district_backup_runs
                        WHERE run_kind IN (N'full_backup', N'diff_backup', N'log_backup')
                          AND status = N'succeeded'
                          AND offsite_synced_at IS NOT NULL
                          AND offsite_synced_at >= ?
                        """)
                .param(cutoffUtc)
                .query(Long.class)
                .single();
        return count != null && count > 0;
    }

    private List<BackupRunRow> loadRecentRuns(JdbcClient jdbc, int limit) {
        return jdbc.sql("""
                        SELECT TOP (?)
                               r.id,
                               r.run_kind,
                               r.trigger_source,
                               r.status,
                               r.database_name,
                               r.backup_path,
                               r.file_size_bytes,
                               r.sha256_hex,
                               r.duration_ms,
                               r.rehearsal_row_counts_json,
                               r.summary_message,
                               u.display_name AS triggered_by_name,
                               r.started_at,
                               r.finished_at,
                               r.encrypted,
                               r.offsite_manifest_sha256,
                               r.offsite_synced_at,
                               r.rpo_compliant,
                               r.rto_compliant
                        FROM dbo.district_backup_runs AS r
                        LEFT JOIN dbo.users AS u ON u.id = r.triggered_by_user_id
                        ORDER BY r.started_at DESC, r.id DESC
                        """)
                .param(limit)
                .query(BackupDrService::mapRunRow)
                .list();
    }

    private BackupRunRow loadRunById(JdbcClient jdbc, long runId) {
        return jdbc.sql("""
                        SELECT r.id,
                               r.run_kind,
                               r.trigger_source,
                               r.status,
                               r.database_name,
                               r.backup_path,
                               r.file_size_bytes,
                               r.sha256_hex,
                               r.duration_ms,
                               r.rehearsal_row_counts_json,
                               r.summary_message,
                               u.display_name AS triggered_by_name,
                               r.started_at,
                               r.finished_at,
                               r.encrypted,
                               r.offsite_manifest_sha256,
                               r.offsite_synced_at,
                               r.rpo_compliant,
                               r.rto_compliant
                        FROM dbo.district_backup_runs AS r
                        LEFT JOIN dbo.users AS u ON u.id = r.triggered_by_user_id
                        WHERE r.id = ?
                        """)
                .param(runId)
                .query(BackupDrService::mapRunRow)
                .single();
    }

    private static BackupRunRow mapRunRow(ResultSet rs, int rowNum) throws SQLException {
        return new BackupRunRow(
                rs.getLong("id"),
                rs.getString("run_kind"),
                rs.getString("trigger_source"),
                rs.getString("status"),
                rs.getString("database_name"),
                rs.getString("backup_path"),
                readNullableLong(rs, "file_size_bytes"),
                rs.getString("sha256_hex"),
                readNullableLong(rs, "duration_ms"),
                rs.getString("rehearsal_row_counts_json"),
                rs.getString("summary_message"),
                rs.getString("triggered_by_name"),
                readUtcInstant(rs, "started_at"),
                readUtcInstant(rs, "finished_at"),
                rs.getBoolean("encrypted"),
                rs.getString("offsite_manifest_sha256"),
                readUtcInstant(rs, "offsite_synced_at"),
                readNullableBoolean(rs, "rpo_compliant"),
                readNullableBoolean(rs, "rto_compliant"));
    }

    private Map<String, Object> collectCoreRowCounts(JdbcClient jdbc) {
        Map<String, Object> counts = new LinkedHashMap<>();
        for (String table : CORE_COUNT_TABLES) {
            Long rows = jdbc.sql("SELECT COUNT_BIG(*) FROM dbo." + table)
                    .query(Long.class)
                    .single();
            counts.put(table, rows == null ? 0L : rows);
        }
        return counts;
    }

    private long insertRunningRecord(
            DataSource ds,
            Long actorUserId,
            String runKind,
            String triggerSource,
            String databaseName) {
        try {
            return callWithOptionalActor(ds, actorUserId, conn -> {
                try (PreparedStatement ps = conn.prepareStatement("""
                        INSERT INTO dbo.district_backup_runs
                            (run_kind, trigger_source, status, database_name, triggered_by_user_id)
                        VALUES (?, ?, ?, ?, ?)
                        """, Statement.RETURN_GENERATED_KEYS)) {
                    ps.setString(1, runKind);
                    ps.setString(2, triggerSource);
                    ps.setString(3, BackupDrModels.STATUS_RUNNING);
                    ps.setString(4, databaseName);
                    if (actorUserId == null) {
                        ps.setNull(5, Types.BIGINT);
                    } else {
                        ps.setLong(5, actorUserId);
                    }
                    ps.executeUpdate();
                    try (ResultSet keys = ps.getGeneratedKeys()) {
                        if (!keys.next()) {
                            throw new SQLException("Failed to retrieve generated id for dbo.district_backup_runs");
                        }
                        return keys.getLong(1);
                    }
                }
            });
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to create backup run record", ex);
        }
    }

    private void finalizeRunAndPolicy(
            DataSource ds,
            Long actorUserId,
            long runId,
            String status,
            String backupPath,
            Long fileSizeBytes,
            String sha256Hex,
            long durationMs,
            String rehearsalRowCountsJson,
            String summaryMessage,
            boolean encrypted,
            String offsiteManifestSha256,
            Instant offsiteSyncedAt,
            Boolean rpoCompliant,
            Boolean rtoCompliant,
            boolean updateBackupPolicyStatus,
            boolean updateBackupPolicyTimestamp,
            String policyBackupStatus,
            boolean updateRehearsalPolicy,
            String policyRehearsalStatus) {
        try {
            callWithOptionalActor(ds, actorUserId, conn -> {
                try (PreparedStatement ps = conn.prepareStatement("""
                        UPDATE dbo.district_backup_runs
                        SET status = ?,
                            backup_path = ?,
                            file_size_bytes = ?,
                            sha256_hex = ?,
                            duration_ms = ?,
                            rehearsal_row_counts_json = ?,
                            summary_message = ?,
                            encrypted = ?,
                            offsite_manifest_sha256 = ?,
                            offsite_synced_at = ?,
                            rpo_compliant = ?,
                            rto_compliant = ?,
                            finished_at = SYSUTCDATETIME()
                        WHERE id = ?
                        """)) {
                    ps.setString(1, status);
                    setNullableString(ps, 2, backupPath);
                    setNullableLong(ps, 3, fileSizeBytes);
                    setNullableString(ps, 4, sha256Hex);
                    ps.setLong(5, durationMs);
                    setNullableString(ps, 6, rehearsalRowCountsJson);
                    setNullableString(ps, 7, summaryMessage);
                    ps.setBoolean(8, encrypted);
                    setNullableString(ps, 9, offsiteManifestSha256);
                    setNullableUtcInstant(ps, 10, offsiteSyncedAt);
                    setNullableBoolean(ps, 11, rpoCompliant);
                    setNullableBoolean(ps, 12, rtoCompliant);
                    ps.setLong(13, runId);
                    ps.executeUpdate();
                }

                if (updateBackupPolicyStatus && policyBackupStatus != null) {
                    String policySql = updateBackupPolicyTimestamp
                            ? """
                              UPDATE dbo.district_backup_policies
                              SET last_backup_at = SYSUTCDATETIME(),
                                  last_backup_status = ?,
                                  updated_by_user_id = COALESCE(?, updated_by_user_id),
                                  updated_at = SYSUTCDATETIME()
                              WHERE id = 1
                              """
                            : """
                              UPDATE dbo.district_backup_policies
                              SET last_backup_status = ?,
                                  updated_by_user_id = COALESCE(?, updated_by_user_id),
                                  updated_at = SYSUTCDATETIME()
                              WHERE id = 1
                              """;
                    try (PreparedStatement ps = conn.prepareStatement(policySql)) {
                        ps.setString(1, policyBackupStatus);
                        setNullableLong(ps, 2, actorUserId);
                        ps.executeUpdate();
                    }
                }

                if (updateRehearsalPolicy && policyRehearsalStatus != null) {
                    try (PreparedStatement ps = conn.prepareStatement("""
                            UPDATE dbo.district_backup_policies
                            SET last_rehearsal_at = SYSUTCDATETIME(),
                                last_rehearsal_status = ?,
                                updated_by_user_id = COALESCE(?, updated_by_user_id),
                                updated_at = SYSUTCDATETIME()
                            WHERE id = 1
                            """)) {
                        ps.setString(1, policyRehearsalStatus);
                        setNullableLong(ps, 2, actorUserId);
                        ps.executeUpdate();
                    }
                }
                return null;
            });
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to finalize backup run " + runId, ex);
        }
    }

    private static <T> T callWithOptionalActor(
            DataSource ds,
            Long actorUserId,
            ActorContextConnection.ConnectionCallback<T> callback) throws SQLException {
        if (actorUserId != null && actorUserId > 0) {
            return new ActorContextConnection(ds).callAs(actorUserId, callback);
        }
        try (Connection conn = ds.getConnection()) {
            return callback.doInConnection(conn);
        }
    }

    // ---- Verification Self-Tests -------------------------------------------------------------------------

    private boolean verifyEnvelopeCipherRoundTrip(String databaseName) {
        KeyEncryptionKey kek = KeyEncryptionKey.generate("kek-v1");
        try {
            DistrictEnvelopeCipher cipher = new DistrictEnvelopeCipher(KeyRing.of(kek));
            WrappedDek wrapped = cipher.generateDek("dr-rehearsal", "backup-verify");
            byte[] probe = ("hydrogen-dr-rehearsal:" + databaseName).getBytes(StandardCharsets.UTF_8);
            String context = "district_backup_runs:" + databaseName;
            byte[] sealed = cipher.encrypt(wrapped, probe, context);
            byte[] opened = cipher.decrypt(wrapped, sealed, context);
            if (!Arrays.equals(probe, opened)) {
                return false;
            }
            byte[] tampered = sealed.clone();
            tampered[tampered.length - 1] ^= 0x01;
            try {
                cipher.decrypt(wrapped, tampered, context);
                return false;
            } catch (EnvelopeCryptoException expected) {
                return true;
            }
        } catch (RuntimeException ex) {
            log.warn("Envelope cipher round-trip self-test failed: {}", ex.getMessage());
            return false;
        } finally {
            kek.destroy();
        }
    }

    private record SisQueryIsolationResult(boolean verified, boolean breached) {}

    private SisQueryIsolationResult verifySisQueryIsolation(DataSource ds) {
        try (Connection conn = ds.getConnection()) {
            conn.setAutoCommit(true);
            try (Statement s = conn.createStatement()) {
                try (ResultSet rs = s.executeQuery(
                        "SELECT COUNT(*) FROM sys.database_principals WHERE name = N'sis_query'")) {
                    if (!rs.next() || rs.getInt(1) == 0) {
                        return new SisQueryIsolationResult(false, false);
                    }
                }
                boolean impersonated = false;
                try {
                    s.execute("EXECUTE AS USER = N'sis_query'");
                    impersonated = true;
                    try (ResultSet ignored = s.executeQuery("SELECT TOP (1) id FROM dbo.district_backup_policies")) {
                        return new SisQueryIsolationResult(false, true);
                    } catch (SQLException denied) {
                        return new SisQueryIsolationResult(denied.getErrorCode() == SQL_PERMISSION_DENIED, false);
                    }
                } catch (SQLException ex) {
                    log.debug("Could not impersonate sis_query during DR rehearsal: {}", ex.getMessage());
                    return new SisQueryIsolationResult(false, false);
                } finally {
                    if (impersonated) {
                        try {
                            s.execute("REVERT");
                        } catch (SQLException revertEx) {
                            log.warn("Failed to REVERT sis_query impersonation; aborting connection", revertEx);
                            try {
                                conn.abort(Runnable::run);
                            } catch (SQLException ignored) {
                                // Best-effort abort so impersonated connection cannot return to pool.
                            }
                        }
                    }
                }
            }
        } catch (SQLException ex) {
            log.debug("Could not open connection for sis_query check: {}", ex.getMessage());
            return new SisQueryIsolationResult(false, false);
        }
    }

    // ---- Low-Level SQL & Utility Helpers -----------------------------------------------------------------

    private static Boolean computeCurrentRpoCompliance(BackupPolicyView policy, Instant now) {
        if (policy.lastBackupAt() == null) {
            return Boolean.FALSE;
        }
        long ageMinutes = Math.max(0L, Duration.between(policy.lastBackupAt(), now).toMinutes());
        return ageMinutes <= policy.rpoTargetMinutes();
    }

    private static void executeDrainedStatement(Connection conn, String sql, String param) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setQueryTimeout(BACKUP_TIMEOUT_SECONDS);
            ps.setString(1, param);
            boolean isResultSet = ps.execute();
            while (true) {
                if (isResultSet) {
                    try (ResultSet drained = ps.getResultSet()) {
                        while (drained.next()) {
                            // Drain progress result sets so late SQL errors surface.
                        }
                    }
                } else if (ps.getUpdateCount() == -1) {
                    break;
                }
                isResultSet = ps.getMoreResults();
            }
        }
    }

    private static Long readBackupSizeBytes(Connection conn, String dbName, String backupPath) {
        try (PreparedStatement ps = conn.prepareStatement("""
                        SELECT TOP (1)
                               COALESCE(NULLIF(bs.compressed_backup_size, 0), bs.backup_size) AS size_bytes
                        FROM msdb.dbo.backupset AS bs
                        JOIN msdb.dbo.backupmediafamily AS mf ON mf.media_set_id = bs.media_set_id
                        WHERE bs.database_name = ?
                          AND mf.physical_device_name = ?
                        ORDER BY bs.backup_set_id DESC
                        """)) {
            ps.setString(1, dbName);
            ps.setString(2, backupPath);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    long val = rs.getLong("size_bytes");
                    return rs.wasNull() ? null : val;
                }
            }
        } catch (SQLException ex) {
            log.debug("Could not read backup size from msdb for {}: {}", backupPath, ex.getMessage());
        }
        try {
            Path local = Path.of(backupPath);
            if (Files.isRegularFile(local)) {
                return Files.size(local);
            }
        } catch (Exception ignored) {
            // Backup file may reside on a remote SQL Server host.
        }
        return null;
    }

    private static String computeLocalFileSha256Quietly(String backupPath) {
        try {
            Path local = Path.of(backupPath);
            if (!Files.isRegularFile(local)) {
                return null;
            }
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            try (var in = Files.newInputStream(local)) {
                byte[] buf = new byte[8192];
                int read;
                while ((read = in.read(buf)) != -1) {
                    md.update(buf, 0, read);
                }
            }
            return HEX.formatHex(md.digest());
        } catch (Exception ignored) {
            // Backup file is on SQL Server host filesystem or inaccessible from app process.
            return null;
        }
    }

    private static String buildActionableBackupError(
            SQLException ex, String backupPath, boolean differential, boolean logBackup) {
        int code = ex.getErrorCode();
        String msg = ex.getMessage() == null ? ex.getClass().getSimpleName() : ex.getMessage();
        if (code == 262 || code == 229 || msg.toLowerCase(Locale.ROOT).contains("permission")) {
            return truncate(
                    "SQL Server login lacks backup privileges (grant db_backupoperator on this database or run the "
                            + "generated PowerShell script from a privileged scheduled server job). Detail: " + msg,
                    MAX_SUMMARY_LENGTH);
        }
        if (code == 3201 || msg.toLowerCase(Locale.ROOT).contains("cannot open backup device")) {
            return truncate(
                    "SQL Server could not write to backup path '" + backupPath
                            + "'. Ensure the directory exists on the database host and the SQL Server service account "
                            + "has write permission. Detail: " + msg,
                    MAX_SUMMARY_LENGTH);
        }
        if (code == 15151 || msg.toLowerCase(Locale.ROOT).contains("certificate")) {
            return truncate(
                    "SQL Server backup certificate was not found or is inaccessible in master. Provision the "
                            + "Database Master Key and backup certificate, then verify the certificate name in Backup Policy. "
                            + "Detail: " + msg,
                    MAX_SUMMARY_LENGTH);
        }
        if (logBackup && (code == 4208 || code == 4214)) {
            return truncate(
                    "Transaction log backup requires FULL recovery model and a prior full database backup baseline. "
                            + "Detail: " + msg,
                    MAX_SUMMARY_LENGTH);
        }
        if (differential && code == 3035) {
            return truncate(
                    "Differential backup requires a prior full database backup baseline. Run a full_backup first. "
                            + "Detail: " + msg,
                    MAX_SUMMARY_LENGTH);
        }
        return truncate("SQL Server backup failed (SQL error " + code + "): " + msg, MAX_SUMMARY_LENGTH);
    }

    private record HealthSummary(String status, String label) {}

    private static HealthSummary computeOverallHealth(
            BackupPolicyView policy,
            Long minutesSinceBackup,
            Long daysSinceRehearsal,
            boolean hasRecentEncryptedBackup,
            boolean hasRecentOffsiteSync) {
        if (BackupDrModels.STATUS_FAILED.equalsIgnoreCase(policy.lastBackupStatus())) {
            return new HealthSummary(
                    BackupDrModels.HEALTH_CRITICAL,
                    "Critical — last backup run failed");
        }
        if (BackupDrModels.REHEARSAL_STATUS_FAILED.equalsIgnoreCase(policy.lastRehearsalStatus())) {
            return new HealthSummary(
                    BackupDrModels.HEALTH_CRITICAL,
                    "Critical — last DR rehearsal failed");
        }
        if (policy.requireEncryption()
                && (policy.encryptionCertificate() == null || policy.encryptionCertificate().isBlank())) {
            return new HealthSummary(
                    BackupDrModels.HEALTH_CRITICAL,
                    "Critical — AES-256 backup certificate not configured (live backups fail closed)");
        }
        if (policy.lastBackupAt() == null) {
            return new HealthSummary(
                    BackupDrModels.HEALTH_CRITICAL,
                    "Critical — no real encrypted backup recorded yet");
        }
        if (minutesSinceBackup != null && minutesSinceBackup > policy.rpoTargetMinutes()) {
            return new HealthSummary(
                    BackupDrModels.HEALTH_CRITICAL,
                    "Critical — RPO breached (" + minutesSinceBackup + " min since last backup vs "
                            + policy.rpoTargetMinutes() + " min target)");
        }
        if (policy.requireEncryption() && !hasRecentEncryptedBackup) {
            return new HealthSummary(
                    BackupDrModels.HEALTH_CRITICAL,
                    "Critical — no AES-256 encrypted backup within RPO window ("
                            + policy.rpoTargetMinutes() + " min)");
        }
        if (!policy.enabled()) {
            return new HealthSummary(
                    BackupDrModels.HEALTH_ATTENTION,
                    "Attention — scheduled backups are currently paused");
        }
        if (policy.offsiteTargetUri() == null || policy.offsiteTargetUri().isBlank()) {
            return new HealthSummary(
                    BackupDrModels.HEALTH_ATTENTION,
                    "Attention — offsite immutable 3-2-1 backup target is not configured");
        }
        if (!policy.offsiteImmutableLock()) {
            return new HealthSummary(
                    BackupDrModels.HEALTH_ATTENTION,
                    "Attention — offsite storage lacks immutable object lock protection");
        }
        if (!hasRecentOffsiteSync) {
            return new HealthSummary(
                    BackupDrModels.HEALTH_ATTENTION,
                    "Attention — no offsite backup sync recorded within RPO window");
        }
        if (policy.lastRehearsalAt() == null) {
            return new HealthSummary(
                    BackupDrModels.HEALTH_ATTENTION,
                    "Attention — isolated .bak DR restore rehearsal has not been run yet");
        }
        if (BackupDrModels.REHEARSAL_STATUS_SIMULATED.equalsIgnoreCase(policy.lastRehearsalStatus())) {
            return new HealthSummary(
                    BackupDrModels.HEALTH_ATTENTION,
                    "Attention — schema & cipher check only; isolated .bak restore rehearsal required");
        }
        if (daysSinceRehearsal != null && daysSinceRehearsal > policy.rehearsalCadenceDays()) {
            return new HealthSummary(
                    BackupDrModels.HEALTH_ATTENTION,
                    "Attention — DR rehearsal overdue (" + daysSinceRehearsal + " days since last rehearsal)");
        }
        return new HealthSummary(
                BackupDrModels.HEALTH_HEALTHY,
                "Healthy — encrypted backups, immutable offsite sync, and isolated DR rehearsal are current");
    }

    private static TransactionTemplate outsideTransaction(DataSource ds) {
        TransactionTemplate template = new TransactionTemplate(new DataSourceTransactionManager(ds));
        template.setPropagationBehavior(TransactionDefinition.PROPAGATION_NOT_SUPPORTED);
        return template;
    }

    private static Instant readUtcInstant(ResultSet rs, String column) throws SQLException {
        LocalDateTime ldt = rs.getObject(column, LocalDateTime.class);
        return ldt == null ? null : ldt.toInstant(ZoneOffset.UTC);
    }

    private static Long readNullableLong(ResultSet rs, String column) throws SQLException {
        long val = rs.getLong(column);
        return rs.wasNull() ? null : val;
    }

    private static Boolean readNullableBoolean(ResultSet rs, String column) throws SQLException {
        boolean val = rs.getBoolean(column);
        return rs.wasNull() ? null : val;
    }

    private static void setNullableString(PreparedStatement ps, int index, String value) throws SQLException {
        if (value == null) {
            ps.setNull(index, Types.NVARCHAR);
        } else {
            ps.setString(index, value);
        }
    }

    private static void setNullableLong(PreparedStatement ps, int index, Long value) throws SQLException {
        if (value == null) {
            ps.setNull(index, Types.BIGINT);
        } else {
            ps.setLong(index, value);
        }
    }

    private static void setNullableBoolean(PreparedStatement ps, int index, Boolean value) throws SQLException {
        if (value == null) {
            ps.setNull(index, Types.BIT);
        } else {
            ps.setBoolean(index, value);
        }
    }

    private static void setNullableUtcInstant(PreparedStatement ps, int index, Instant value) throws SQLException {
        if (value == null) {
            ps.setNull(index, Types.TIMESTAMP);
        } else {
            ps.setObject(index, LocalDateTime.ofInstant(value, ZoneOffset.UTC));
        }
    }

    private static String sha256Hex(String text) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return HEX.formatHex(md.digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 algorithm unavailable", ex);
        }
    }

    private static String escapePowerShellSingleQuoted(String value) {
        return value == null ? "" : value.replace("'", "''");
    }

    private static String runKindLabel(String runKind) {
        return switch (runKind) {
            case BackupDrModels.RUN_KIND_FULL_BACKUP -> "full backup";
            case BackupDrModels.RUN_KIND_DIFF_BACKUP -> "differential backup";
            case BackupDrModels.RUN_KIND_LOG_BACKUP -> "transaction log backup";
            case BackupDrModels.RUN_KIND_VERIFY_ONLY -> "integrity verification";
            case BackupDrModels.RUN_KIND_DR_REHEARSAL -> "DR rehearsal";
            default -> runKind;
        };
    }

    private static String nonNullOrDefault(String value, String fallback) {
        return value == null || value.isBlank() ? fallback : value;
    }

    private static String safeErrorMessage(Throwable ex) {
        String msg = ex.getMessage();
        return msg == null || msg.isBlank() ? ex.getClass().getSimpleName() : msg;
    }

    private static String truncate(String value, int maxLength) {
        if (value == null || value.length() <= maxLength) {
            return value;
        }
        return value.substring(0, maxLength - 3) + "...";
    }
}
