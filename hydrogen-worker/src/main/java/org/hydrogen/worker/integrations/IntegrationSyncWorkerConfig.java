package org.hydrogen.worker.integrations;

import com.github.kagkarlsson.scheduler.task.helper.OneTimeTask;
import com.github.kagkarlsson.scheduler.task.helper.RecurringTask;
import com.github.kagkarlsson.scheduler.task.helper.Tasks;
import com.github.kagkarlsson.scheduler.task.schedule.Schedules;
import java.time.Duration;
import java.util.Objects;
import org.hydrogen.core.role.ConditionalOnHydrogenRole;
import org.hydrogen.core.role.HydrogenRole;
import org.hydrogen.core.tenant.TenantContext;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.db.tenancy.TenantRegistry;
import org.hydrogen.domain.integrations.IntegrationSyncService;
import org.hydrogen.worker.DistrictTaskPayload;
import org.hydrogen.worker.DistrictTaskRunner;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;

/**
 * Worker-role {@code db-scheduler} wiring for cadence-aware Integration Hub sync sweeps ({@code V034}).
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnHydrogenRole(HydrogenRole.WORKER)
public class IntegrationSyncWorkerConfig {

    public static final String RUN_NOW_TASK_NAME = "integrations-sync-run-now";
    public static final String SCHEDULED_SWEEP_TASK_NAME = "integrations-scheduled-sync-sweep";

    static final String SYNC_INTERVAL_MINUTES_PROP = "hydrogen.worker.integrations.sync-interval-minutes";
    static final long DEFAULT_SYNC_INTERVAL_MINUTES = 15L;

    private static final Logger log = LoggerFactory.getLogger(IntegrationSyncWorkerConfig.class);

    @Bean
    public ScheduledIntegrationSyncWorker scheduledIntegrationSyncWorker(
            IntegrationSyncService integrationSyncService) {
        return new ScheduledIntegrationSyncWorker(integrationSyncService);
    }

    @Bean
    public OneTimeTask<DistrictTaskPayload> integrationsSyncRunNowTask(
            DistrictTaskRunner runner,
            TenantPoolManager pools,
            ScheduledIntegrationSyncWorker worker) {
        Objects.requireNonNull(runner, "runner");
        Objects.requireNonNull(pools, "pools");
        Objects.requireNonNull(worker, "worker");
        return runner.oneTimeTask(RUN_NOW_TASK_NAME, payload -> {
            TenantDescriptor tenant = TenantContext.requireCurrent();
            worker.runDistrictScheduledSync(pools.primaryFor(tenant));
        });
    }

    @Bean
    public RecurringTask<Void> integrationsScheduledSyncSweepTask(
            DistrictTaskRunner runner,
            TenantRegistry registry,
            TenantPoolManager pools,
            ScheduledIntegrationSyncWorker worker,
            Environment environment) {
        long intervalMinutes = Math.max(1L, environment.getProperty(
                SYNC_INTERVAL_MINUTES_PROP, Long.class, DEFAULT_SYNC_INTERVAL_MINUTES));
        return Tasks.recurring(SCHEDULED_SWEEP_TASK_NAME, Schedules.fixedDelay(Duration.ofMinutes(intervalMinutes)))
                .execute((instance, context) -> {
                    for (TenantDescriptor tenant : registry.listActive()) {
                        if (!tenant.isActive()) {
                            continue;
                        }
                        try {
                            runner.runUnchecked(
                                    new DistrictTaskPayload(tenant.slug(), "{}"),
                                    p -> worker.runDistrictScheduledSync(
                                            pools.primaryFor(TenantContext.requireCurrent())));
                        } catch (RuntimeException ex) {
                            log.error("Scheduled integration sync sweep failed for district {}", tenant.slug(), ex);
                        }
                    }
                });
    }
}
