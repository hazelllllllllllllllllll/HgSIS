package org.hydrogen.worker.outreach;

import com.github.kagkarlsson.scheduler.task.helper.OneTimeTask;
import com.github.kagkarlsson.scheduler.task.helper.RecurringTask;
import com.github.kagkarlsson.scheduler.task.helper.Tasks;
import com.github.kagkarlsson.scheduler.task.schedule.Schedules;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import org.hydrogen.core.role.ConditionalOnHydrogenRole;
import org.hydrogen.core.role.HydrogenRole;
import org.hydrogen.core.tenant.TenantContext;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.db.tenancy.TenantRegistry;
import org.hydrogen.domain.outreach.EmailOutreachSender;
import org.hydrogen.domain.outreach.OutreachComplianceGuard;
import org.hydrogen.domain.outreach.SmsOutreachSender;
import org.hydrogen.domain.outreach.VoiceCallProvider;
import org.hydrogen.spi.OutreachProvider;
import org.hydrogen.worker.DistrictTaskPayload;
import org.hydrogen.worker.DistrictTaskRunner;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.convert.DurationStyle;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;

/**
 * Worker-role {@code db-scheduler} wiring for family outreach delivery dispatch.
 *
 * <p>Discovers {@link EmailOutreachSender}, {@link SmsOutreachSender}, {@link VoiceCallProvider}, and
 * {@link OutreachProvider} strictly via {@link ObjectProvider} and {@link java.util.ServiceLoader} so
 * external provider JARs (such as {@code hydrogen-voice-twilio}) remain optional and physically removable.
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnHydrogenRole(HydrogenRole.WORKER)
public class OutreachWorkerConfig {

    public static final String DISPATCH_TASK_NAME = "outreach-delivery-dispatch";
    public static final String SWEEP_TASK_NAME = "outreach-delivery-sweep";

    static final String MAX_ATTEMPTS_PROP = "hydrogen.worker.outreach.max-attempts";
    static final String BATCH_SIZE_PROP = "hydrogen.worker.outreach.batch-size";
    static final String SWEEP_INTERVAL_PROP = "hydrogen.worker.outreach.sweep-interval";

    private static final Logger log = LoggerFactory.getLogger(OutreachWorkerConfig.class);

    @Bean
    public OutreachDeliveryWorker outreachDeliveryWorker(
            OutreachComplianceGuard complianceGuard,
            ObjectProvider<EmailOutreachSender> emailSender,
            ObjectProvider<SmsOutreachSender> smsSender,
            ObjectProvider<VoiceCallProvider> voiceProvider,
            ObjectProvider<OutreachProvider> spiProviders,
            Environment environment) {
        int maxAttempts = environment.getProperty(MAX_ATTEMPTS_PROP, Integer.class,
                OutreachDeliveryWorker.DEFAULT_MAX_ATTEMPTS);
        int batchSize = environment.getProperty(BATCH_SIZE_PROP, Integer.class,
                OutreachDeliveryWorker.DEFAULT_BATCH_SIZE);
        List<OutreachProvider> spiList = spiProviders.orderedStream().toList();
        return new OutreachDeliveryWorker(
                complianceGuard,
                emailSender.getIfAvailable(),
                smsSender.getIfAvailable(),
                voiceProvider.getIfAvailable(),
                spiList,
                OutreachDeliveryWorker.class.getClassLoader(),
                maxAttempts,
                batchSize);
    }

    @Bean
    public OneTimeTask<DistrictTaskPayload> outreachDeliveryDispatchTask(
            DistrictTaskRunner runner,
            TenantPoolManager pools,
            OutreachDeliveryWorker worker) {
        Objects.requireNonNull(runner, "runner");
        Objects.requireNonNull(pools, "pools");
        Objects.requireNonNull(worker, "worker");
        return runner.oneTimeTask(DISPATCH_TASK_NAME, payload -> {
            TenantDescriptor tenant = TenantContext.requireCurrent();
            worker.dispatchPending(pools.primaryFor(tenant));
        });
    }

    @Bean
    public RecurringTask<Void> outreachDeliverySweepTask(
            DistrictTaskRunner runner,
            TenantRegistry registry,
            TenantPoolManager pools,
            OutreachDeliveryWorker worker,
            Environment environment) {
        Duration interval = duration(environment, SWEEP_INTERVAL_PROP, Duration.ofSeconds(30));
        return Tasks.recurring(SWEEP_TASK_NAME, Schedules.fixedDelay(interval))
                .execute((instance, context) -> {
                    for (TenantDescriptor tenant : registry.listActive()) {
                        if (!tenant.isActive()) {
                            continue;
                        }
                        try {
                            runner.runUnchecked(
                                    new DistrictTaskPayload(tenant.slug(), "{}"),
                                    p -> worker.dispatchPending(pools.primaryFor(TenantContext.requireCurrent())));
                        } catch (RuntimeException ex) {
                            log.error("Outreach delivery sweep failed for district {}", tenant.slug(), ex);
                        }
                    }
                });
    }

    private static Duration duration(Environment environment, String key, Duration fallback) {
        String raw = environment.getProperty(key);
        return raw == null || raw.isBlank() ? fallback : DurationStyle.detectAndParse(raw.trim());
    }
}
