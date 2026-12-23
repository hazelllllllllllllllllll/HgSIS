package org.hydrogen.worker.integrations;

import java.util.Objects;
import javax.sql.DataSource;
import org.hydrogen.core.tenant.TenantContext;
import org.hydrogen.db.lock.AppLockService;
import org.hydrogen.domain.integrations.IntegrationSyncService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Worker-role executor for cadence-aware scheduled integration sync sweeps ({@code V034}).
 *
 * <p>Serializes per-district sweeps behind SQL Server application lock
 * {@code integrations:scheduled-sync:<slug>} so overlapping scheduled ticks or on-demand runs never
 * double-execute a district's integration providers.
 */
public class ScheduledIntegrationSyncWorker {

    public static final String SYNC_LOCK_PREFIX = "integrations:scheduled-sync:";

    public record SyncSweepSummary(
            int attempted,
            int succeeded,
            int exceptions,
            int failed,
            int skippedNotDue,
            boolean skippedBusy) {
        public static final SyncSweepSummary NOT_RUN = new SyncSweepSummary(0, 0, 0, 0, 0, true);
    }

    private static final Logger log = LoggerFactory.getLogger(ScheduledIntegrationSyncWorker.class);

    private final IntegrationSyncService integrationSyncService;
    private final AppLockService locks = new AppLockService();

    public ScheduledIntegrationSyncWorker(IntegrationSyncService integrationSyncService) {
        this.integrationSyncService = Objects.requireNonNull(integrationSyncService, "integrationSyncService");
    }

    /**
     * Executes one cadence-aware scheduled sync sweep for the bound district database.
     * Returns {@link SyncSweepSummary#NOT_RUN} immediately if another worker holds the district lock.
     */
    public SyncSweepSummary runDistrictScheduledSync(DataSource ds) {
        Objects.requireNonNull(ds, "ds");
        String slug = TenantContext.current().map(t -> t.slug()).orElse("default");
        String lockKey = SYNC_LOCK_PREFIX + slug;
        try {
            IntegrationSyncService.ScheduledSweepResult result = locks.withTransactionLock(ds, lockKey, 0, lockJdbc -> {
                IntegrationSyncService.ScheduledSweepResult swept = outsideTransaction(ds)
                        .execute(status -> integrationSyncService.runScheduledSyncSweep(ds, slug));
                return swept != null ? swept : new IntegrationSyncService.ScheduledSweepResult(0, 0, 0, 0, 0);
            });
            return new SyncSweepSummary(
                    result.attempted(),
                    result.succeeded(),
                    result.exceptions(),
                    result.failed(),
                    result.skippedNotDue(),
                    false);
        } catch (AppLockService.LockNotAcquiredException busy) {
            log.debug("Scheduled integration sync skipped: another worker holds {}", lockKey);
            return SyncSweepSummary.NOT_RUN;
        }
    }

    private static TransactionTemplate outsideTransaction(DataSource ds) {
        TransactionTemplate template = new TransactionTemplate(new DataSourceTransactionManager(ds));
        template.setPropagationBehavior(TransactionDefinition.PROPAGATION_NOT_SUPPORTED);
        return template;
    }
}
