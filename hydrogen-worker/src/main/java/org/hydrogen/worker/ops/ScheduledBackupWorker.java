package org.hydrogen.worker.ops;

import com.github.kagkarlsson.scheduler.task.helper.OneTimeTask;
import com.github.kagkarlsson.scheduler.task.helper.RecurringTask;
import com.github.kagkarlsson.scheduler.task.helper.Tasks;
import com.github.kagkarlsson.scheduler.task.schedule.Schedules;
import java.time.Duration;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import javax.sql.DataSource;
import org.hydrogen.core.role.ConditionalOnHydrogenRole;
import org.hydrogen.core.role.HydrogenRole;
import org.hydrogen.core.tenant.TenantContext;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.lock.AppLockService;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.db.tenancy.TenantRegistry;
import org.hydrogen.domain.ops.BackupDrModels;
import org.hydrogen.domain.ops.BackupDrModels.BackupRunRow;
import org.hydrogen.domain.ops.BackupDrService;
import org.hydrogen.worker.DistrictTaskPayload;
import org.hydrogen.worker.DistrictTaskRunner;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.convert.DurationStyle;
import org.springframework.context.annotation.Bean;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.stereotype.Component;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Worker-role executor for scheduled SQL Server backups &amp; integrity verification ({@code V059}/{@code V063}).
 *
 * <p>Iterates active districts where {@code dbo.district_backup_policies.enabled = 1} and the last
 * real backup is missing or exceeds {@code rpo_target_minutes}, executing {@code full_backup} (default),
 * {@code diff_backup}, {@code log_backup}, or {@code verify_only} behind SQL Server application lock
 * {@code ops:scheduled-backup:<slug>} without letting one district's failure disrupt the sweep.
 * Note that {@code verify_only} never updates {@code last_backup_at}.
 */
@Component
@ConditionalOnHydrogenRole(HydrogenRole.WORKER)
public class ScheduledBackupWorker {

    public static final String BACKUP_SWEEP_LOCK_PREFIX = "ops:scheduled-backup:";
    public static final String RUN_NOW_TASK_NAME = "ops-scheduled-backup-run";
    public static final String RECURRING_SWEEP_TASK_NAME = "ops-scheduled-backup-sweep";

    public static final String PROP_SWEEP_INTERVAL = "hydrogen.worker.backup.sweep-interval";
    public static final String PROP_RUN_KIND = "hydrogen.worker.backup.run-kind";
    public static final Duration DEFAULT_SWEEP_INTERVAL = Duration.ofHours(1);

    public record DistrictBackupOutcome(boolean executed, boolean skippedBusy, String status) {
        public static final DistrictBackupOutcome SKIPPED_BUSY = new DistrictBackupOutcome(false, true, "busy");
        public static final DistrictBackupOutcome NOT_DUE = new DistrictBackupOutcome(false, false, "not_due");
        public static final DistrictBackupOutcome FAILED = new DistrictBackupOutcome(false, false, "failed");
    }

    public record BackupSweepSummary(int evaluated, int executed, int skippedBusy, int failed) {}

    private static final Logger log = LoggerFactory.getLogger(ScheduledBackupWorker.class);

    private final BackupDrService backupDrService;
    private final TenantRegistry registry;
    private final TenantPoolManager pools;
    private final AppLockService locks;
    private final String configuredRunKind;

    @Autowired
    public ScheduledBackupWorker(
            BackupDrService backupDrService,
            TenantRegistry registry,
            TenantPoolManager pools,
            ObjectProvider<AppLockService> locksProvider,
            Environment environment) {
        this(
                backupDrService,
                registry,
                pools,
                locksProvider == null ? new AppLockService() : locksProvider.getIfAvailable(AppLockService::new),
                resolveRunKind(environment));
    }

    public ScheduledBackupWorker(
            BackupDrService backupDrService,
            TenantRegistry registry,
            TenantPoolManager pools) {
        this(backupDrService, registry, pools, new AppLockService(), BackupDrModels.RUN_KIND_FULL_BACKUP);
    }

    public ScheduledBackupWorker(
            BackupDrService backupDrService,
            TenantRegistry registry,
            TenantPoolManager pools,
            AppLockService locks,
            String configuredRunKind) {
        this.backupDrService = Objects.requireNonNull(backupDrService, "backupDrService");
        this.registry = Objects.requireNonNull(registry, "registry");
        this.pools = Objects.requireNonNull(pools, "pools");
        this.locks = locks != null ? locks : new AppLockService();
        this.configuredRunKind = sanitizeRunKind(configuredRunKind);
    }

    @Bean
    public OneTimeTask<DistrictTaskPayload> opsScheduledBackupRunTask(DistrictTaskRunner runner) {
        Objects.requireNonNull(runner, "runner");
        return runner.oneTimeTask(RUN_NOW_TASK_NAME, payload -> {
            TenantDescriptor tenant = TenantContext.requireCurrent();
            runDistrictScheduledBackup(pools.primaryFor(tenant));
        });
    }

    @Bean
    public RecurringTask<Void> opsScheduledBackupSweepTask(DistrictTaskRunner runner, Environment environment) {
        Objects.requireNonNull(runner, "runner");
        Duration interval = parseDuration(environment, PROP_SWEEP_INTERVAL, DEFAULT_SWEEP_INTERVAL);
        return Tasks.recurring(RECURRING_SWEEP_TASK_NAME, Schedules.fixedDelay(interval))
                .execute((instance, context) -> sweepActiveDistricts(runner));
    }

    /**
     * Sweeps every active district tenant and runs a scheduled backup or integrity check when enabled
     * and overdue by at least 24 hours. Never throws: failures are isolated per tenant and logged.
     */
    public BackupSweepSummary sweepActiveDistricts(DistrictTaskRunner runner) {
        Objects.requireNonNull(runner, "runner");
        int evaluated = 0;
        int executed = 0;
        int skippedBusy = 0;
        int failed = 0;

        for (TenantDescriptor tenant : registry.listActive()) {
            if (!tenant.isActive()) {
                continue;
            }
            evaluated++;
            DistrictBackupOutcome[] holder = {DistrictBackupOutcome.NOT_DUE};
            try {
                runner.runUnchecked(
                        new DistrictTaskPayload(tenant.slug(), "{}"),
                        p -> holder[0] = runDistrictScheduledBackup(pools.primaryFor(TenantContext.requireCurrent())));
                DistrictBackupOutcome outcome = holder[0];
                if (outcome.executed()) {
                    executed++;
                } else if (outcome.skippedBusy()) {
                    skippedBusy++;
                } else if ("failed".equals(outcome.status())) {
                    failed++;
                }
            } catch (RuntimeException ex) {
                failed++;
                log.error("Scheduled backup sweep failed for district {}", tenant.slug(), ex);
            }
        }
        return new BackupSweepSummary(evaluated, executed, skippedBusy, failed);
    }

    /**
     * Evaluates and executes a scheduled backup or verification for the bound district database if its
     * policy is enabled and overdue by at least 24 hours. Returns {@link DistrictBackupOutcome#SKIPPED_BUSY}
     * immediately if another worker holds the district lock, and never throws.
     */
    public DistrictBackupOutcome runDistrictScheduledBackup(DataSource ds) {
        Objects.requireNonNull(ds, "ds");
        String slug = TenantContext.current().map(TenantDescriptor::slug).orElse("default");
        String lockKey = BACKUP_SWEEP_LOCK_PREFIX + slug;
        boolean dryRun = BackupDrModels.RUN_KIND_VERIFY_ONLY.equals(configuredRunKind);
        try {
            Optional<BackupRunRow> maybeRun = locks.withTransactionLock(ds, lockKey, 0, lockJdbc ->
                    outsideTransaction(ds).execute(status ->
                            backupDrService.runScheduledBackupIfDue(ds, configuredRunKind, dryRun)));
            if (maybeRun == null || maybeRun.isEmpty()) {
                return DistrictBackupOutcome.NOT_DUE;
            }
            BackupRunRow row = maybeRun.get();
            return new DistrictBackupOutcome(true, false, row.status());
        } catch (AppLockService.LockNotAcquiredException busy) {
            log.debug("Scheduled backup skipped for {}: another worker holds {}", slug, lockKey);
            return DistrictBackupOutcome.SKIPPED_BUSY;
        } catch (RuntimeException ex) {
            log.error("Scheduled backup execution failed for district {}", slug, ex);
            return DistrictBackupOutcome.FAILED;
        }
    }

    private static TransactionTemplate outsideTransaction(DataSource ds) {
        TransactionTemplate template = new TransactionTemplate(new DataSourceTransactionManager(ds));
        template.setPropagationBehavior(TransactionDefinition.PROPAGATION_NOT_SUPPORTED);
        return template;
    }

    private static String resolveRunKind(Environment environment) {
        if (environment == null) {
            return BackupDrModels.RUN_KIND_FULL_BACKUP;
        }
        return sanitizeRunKind(environment.getProperty(PROP_RUN_KIND));
    }

    private static String sanitizeRunKind(String raw) {
        if (raw == null || raw.isBlank()) {
            return BackupDrModels.RUN_KIND_FULL_BACKUP;
        }
        String normalized = raw.trim().toLowerCase(Locale.ROOT);
        if (BackupDrModels.RUN_KIND_FULL_BACKUP.equals(normalized)
                || BackupDrModels.RUN_KIND_DIFF_BACKUP.equals(normalized)
                || BackupDrModels.RUN_KIND_LOG_BACKUP.equals(normalized)
                || BackupDrModels.RUN_KIND_VERIFY_ONLY.equals(normalized)) {
            return normalized;
        }
        return BackupDrModels.RUN_KIND_FULL_BACKUP;
    }

    private static Duration parseDuration(Environment env, String key, Duration fallback) {
        if (env == null) {
            return fallback;
        }
        String raw = env.getProperty(key);
        return raw == null || raw.isBlank() ? fallback : DurationStyle.detectAndParse(raw.trim());
    }
}
