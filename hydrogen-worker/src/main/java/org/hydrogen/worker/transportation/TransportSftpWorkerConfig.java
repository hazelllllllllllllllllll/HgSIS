package org.hydrogen.worker.transportation;

import com.github.kagkarlsson.scheduler.task.helper.OneTimeTask;
import com.github.kagkarlsson.scheduler.task.helper.RecurringTask;
import com.github.kagkarlsson.scheduler.task.helper.Tasks;
import com.github.kagkarlsson.scheduler.task.schedule.Schedules;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.Objects;
import org.hydrogen.core.role.ConditionalOnHydrogenRole;
import org.hydrogen.core.role.HydrogenRole;
import org.hydrogen.core.tenant.TenantContext;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.db.tenancy.TenantRegistry;
import org.hydrogen.domain.transportation.TransportSftpSyncService;
import org.hydrogen.worker.DistrictTaskPayload;
import org.hydrogen.worker.DistrictTaskRunner;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;

/**
 * Worker-role {@code db-scheduler} wiring for nightly contractor SFTP routing synchronization ({@code V052}).
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnHydrogenRole(HydrogenRole.WORKER)
public class TransportSftpWorkerConfig {

    public static final String RUN_NOW_TASK_NAME = "transport-sftp-sync-run";
    public static final String NIGHTLY_SWEEP_TASK_NAME = "transport-sftp-nightly-sweep";

    static final String DAILY_AT_PROP = "hydrogen.worker.transportation.sftp-daily-at";
    static final LocalTime DEFAULT_DAILY_AT = LocalTime.of(2, 0);

    private static final Logger log = LoggerFactory.getLogger(TransportSftpWorkerConfig.class);

    @Bean
    public TransportSftpSyncWorker transportSftpSyncWorker(TransportSftpSyncService sftpSyncService) {
        return new TransportSftpSyncWorker(sftpSyncService);
    }

    @Bean
    public OneTimeTask<DistrictTaskPayload> transportSftpSyncRunTask(
            DistrictTaskRunner runner,
            TenantPoolManager pools,
            TransportSftpSyncWorker worker) {
        Objects.requireNonNull(runner, "runner");
        Objects.requireNonNull(pools, "pools");
        Objects.requireNonNull(worker, "worker");
        return runner.oneTimeTask(RUN_NOW_TASK_NAME, payload -> {
            TenantDescriptor tenant = TenantContext.requireCurrent();
            worker.runDistrictNightlySync(pools.primaryFor(tenant));
        });
    }

    @Bean
    public RecurringTask<Void> transportSftpNightlySweepTask(
            DistrictTaskRunner runner,
            TenantRegistry registry,
            TenantPoolManager pools,
            TransportSftpSyncWorker worker,
            Environment environment) {
        ZoneId zone = ZoneId.of(environment.getProperty("hydrogen.district-time-zone", "America/Detroit").trim());
        LocalTime dailyAt = parseTime(environment.getProperty(DAILY_AT_PROP), DEFAULT_DAILY_AT);
        return Tasks.recurring(NIGHTLY_SWEEP_TASK_NAME, Schedules.daily(zone, dailyAt))
                .execute((instance, context) -> {
                    for (TenantDescriptor tenant : registry.listActive()) {
                        if (!tenant.isActive()) {
                            continue;
                        }
                        try {
                            runner.runUnchecked(
                                    new DistrictTaskPayload(tenant.slug(), "{}"),
                                    p -> worker.runDistrictNightlySync(pools.primaryFor(TenantContext.requireCurrent())));
                        } catch (RuntimeException ex) {
                            log.error("Nightly transportation SFTP sync failed for district {}", tenant.slug(), ex);
                        }
                    }
                });
    }

    private static LocalTime parseTime(String raw, LocalTime fallback) {
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        return LocalTime.parse(raw.trim());
    }
}
