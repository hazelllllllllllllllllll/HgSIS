package org.hydrogen.worker.webhooks;

import com.github.kagkarlsson.scheduler.task.helper.OneTimeTask;
import com.github.kagkarlsson.scheduler.task.helper.RecurringTask;
import com.github.kagkarlsson.scheduler.task.helper.Tasks;
import com.github.kagkarlsson.scheduler.task.schedule.Schedules;
import java.time.Clock;
import java.time.Duration;
import org.hydrogen.core.role.ConditionalOnHydrogenRole;
import org.hydrogen.core.role.HydrogenRole;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.db.tenancy.TenantRegistry;
import org.hydrogen.domain.api.WebhookService;
import org.hydrogen.worker.DistrictTaskPayload;
import org.hydrogen.worker.DistrictTaskRunner;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.convert.DurationStyle;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;

/**
 * Registers the {@code db-scheduler} one-time and recurring tasks for outbound webhook delivery on
 * processes with the {@code worker} role.
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnHydrogenRole(HydrogenRole.WORKER)
public class WebhookWorkerConfig {

    public static final String DISPATCH_TASK_NAME = "webhook-delivery-dispatch";
    public static final String SWEEP_TASK_NAME = "webhook-delivery-sweep";
    static final String SWEEP_INTERVAL_PROP = "hydrogen.worker.webhooks.sweep-interval";
    static final Duration DEFAULT_SWEEP_INTERVAL = Duration.ofSeconds(15);

    public static String instanceId(String districtSlug, long deliveryId) {
        return DistrictTaskRunner.instanceId(districtSlug, "webhook-" + deliveryId);
    }

    @Bean(destroyMethod = "close")
    public WebhookDeliveryWorker webhookDeliveryWorker(
            TenantPoolManager pools,
            TenantRegistry registry,
            WebhookService webhookService,
            ObjectProvider<Clock> clockProvider) {
        return new WebhookDeliveryWorker(
                pools,
                registry,
                webhookService,
                clockProvider.getIfAvailable(Clock::systemUTC));
    }

    @Bean
    public OneTimeTask<DistrictTaskPayload> webhookDeliveryDispatchTask(
            DistrictTaskRunner runner,
            WebhookDeliveryWorker worker) {
        return runner.oneTimeTask(DISPATCH_TASK_NAME, payload -> worker.processBoundDistrict());
    }

    @Bean
    public RecurringTask<Void> webhookDeliverySweepTask(
            DistrictTaskRunner runner,
            WebhookDeliveryWorker worker,
            Environment environment) {
        String raw = environment.getProperty(SWEEP_INTERVAL_PROP);
        Duration interval = raw == null || raw.isBlank()
                ? DEFAULT_SWEEP_INTERVAL
                : DurationStyle.detectAndParse(raw.trim());
        return Tasks.recurring(SWEEP_TASK_NAME, Schedules.fixedDelay(interval))
                .execute((instance, context) -> worker.sweepAllActiveDistricts(runner));
    }
}
