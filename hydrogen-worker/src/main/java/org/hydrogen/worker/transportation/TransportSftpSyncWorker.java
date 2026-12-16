package org.hydrogen.worker.transportation;

import java.util.Objects;
import javax.sql.DataSource;
import org.hydrogen.core.tenant.TenantContext;
import org.hydrogen.db.lock.AppLockService;
import org.hydrogen.domain.transportation.TransportSftpSyncService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Worker-role executor for scheduled nightly contractor SFTP synchronization ({@code V052}).
 *
 * <p>Serializes per-district runs behind SQL Server application lock {@code transport:sftp-sync:<slug>}
 * so overlapping scheduled sweeps or on-demand runs never double-sync a district's routing feeds.
 */
public class TransportSftpSyncWorker {

    public static final String SYNC_LOCK_PREFIX = "transport:sftp-sync:";

    public record SyncSweepSummary(int profilesSynced, boolean skippedBusy) {
        public static final SyncSweepSummary NOT_RUN = new SyncSweepSummary(0, true);
    }

    private static final Logger log = LoggerFactory.getLogger(TransportSftpSyncWorker.class);

    private final TransportSftpSyncService sftpSyncService;
    private final AppLockService locks = new AppLockService();

    public TransportSftpSyncWorker(TransportSftpSyncService sftpSyncService) {
        this.sftpSyncService = Objects.requireNonNull(sftpSyncService, "sftpSyncService");
    }

    /**
     * Runs all enabled contractor SFTP profiles for the bound district database.
     * Returns {@link SyncSweepSummary#NOT_RUN} immediately if another worker holds the district lock.
     */
    public SyncSweepSummary runDistrictNightlySync(DataSource ds) {
        Objects.requireNonNull(ds, "ds");
        String slug = TenantContext.current().map(t -> t.slug()).orElse("default");
        String lockKey = SYNC_LOCK_PREFIX + slug;
        try {
            int count = locks.withTransactionLock(ds, lockKey, 0, lockJdbc -> {
                Integer synced = outsideTransaction(ds)
                        .execute(status -> sftpSyncService.runScheduledNightlySyncs(ds));
                return synced != null ? synced : 0;
            });
            return new SyncSweepSummary(count, false);
        } catch (AppLockService.LockNotAcquiredException busy) {
            log.debug("Transportation SFTP sync skipped: another worker holds {}", lockKey);
            return SyncSweepSummary.NOT_RUN;
        }
    }

    private static TransactionTemplate outsideTransaction(DataSource ds) {
        TransactionTemplate template = new TransactionTemplate(new DataSourceTransactionManager(ds));
        template.setPropagationBehavior(TransactionDefinition.PROPAGATION_NOT_SUPPORTED);
        return template;
    }
}
