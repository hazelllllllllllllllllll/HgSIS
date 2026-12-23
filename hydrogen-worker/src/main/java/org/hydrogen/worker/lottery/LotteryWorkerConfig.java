package org.hydrogen.worker.lottery;

import com.github.kagkarlsson.scheduler.task.helper.OneTimeTask;
import com.github.kagkarlsson.scheduler.task.helper.RecurringTask;
import com.github.kagkarlsson.scheduler.task.helper.Tasks;
import com.github.kagkarlsson.scheduler.task.schedule.Schedules;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import org.hydrogen.core.role.ConditionalOnHydrogenRole;
import org.hydrogen.core.role.HydrogenRole;
import org.hydrogen.core.tenant.TenantContext;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.lock.AppLockService;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.db.tenancy.TenantRegistry;
import org.hydrogen.domain.lottery.LotteryWaitlistService;
import org.hydrogen.worker.DistrictTaskPayload;
import org.hydrogen.worker.DistrictTaskRunner;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Worker-role {@code db-scheduler} wiring for Charter &amp; School-of-Choice Lottery Waitlist Offer
 * Expiry Sweeps ({@code V095}).
 *
 * <p>Registers two tasks strictly when {@code hydrogen.roles} includes {@code worker}:
 * <ol>
 *   <li>{@code lottery-offer-expiry-sweep} — recurring 15-minute sweep across all active districts;</li>
 *   <li>{@code lottery-offer-expiry-district} — district-bound {@link OneTimeTask} for targeted
 *       single-district offer expiration and promotion via {@code db-scheduler}.</li>
 * </ol>
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnHydrogenRole(HydrogenRole.WORKER)
public class LotteryWorkerConfig {

    public static final String EXPIRY_SWEEP_TASK_NAME = "lottery-offer-expiry-sweep";
    public static final String EXPIRY_DISTRICT_TASK_NAME = "lottery-offer-expiry-district";

    public static final String SWEEP_INTERVAL_MINUTES_PROPERTY =
            "hydrogen.worker.lottery.offer-expiry.interval-minutes";
    public static final long DEFAULT_SWEEP_INTERVAL_MINUTES = 15L;

    private static final JsonMapper JSON = JsonMapper.builder().build();

    public record LotteryExpiryDistrictTaskArgs(Instant evaluatedAt) {}

    public static String districtInstanceId(String districtSlug, Instant evaluatedAt) {
        Objects.requireNonNull(evaluatedAt, "evaluatedAt");
        return DistrictTaskRunner.instanceId(districtSlug, "lottery-offer-expiry-" + evaluatedAt.toEpochMilli());
    }

    public static DistrictTaskPayload districtPayload(String districtSlug, Instant evaluatedAt) {
        Map<String, Object> body = new LinkedHashMap<>();
        if (evaluatedAt != null) {
            body.put("evaluatedAt", evaluatedAt.toString());
        }
        return new DistrictTaskPayload(districtSlug, body.isEmpty() ? "{}" : JSON.writeValueAsString(body));
    }

    static LotteryExpiryDistrictTaskArgs parseDistrictArgs(String dataJson) {
        if (dataJson == null || dataJson.isBlank()) {
            return new LotteryExpiryDistrictTaskArgs(null);
        }
        JsonNode root = JSON.readTree(dataJson);
        if (root == null || !root.isObject()) {
            throw new IllegalArgumentException("Lottery offer expiry task payload must be a JSON object.");
        }
        Instant evaluatedAt = null;
        JsonNode atNode = root.get("evaluatedAt");
        if (atNode != null && !atNode.isNull()) {
            String raw = atNode.isString() ? atNode.asString().trim() : "";
            if (!raw.isEmpty()) {
                evaluatedAt = Instant.parse(raw);
            }
        }
        return new LotteryExpiryDistrictTaskArgs(evaluatedAt);
    }

    @Bean
    public LotteryOfferExpiryWorker lotteryOfferExpiryWorker(
            LotteryWaitlistService waitlistService,
            ObjectProvider<AppLockService> locksProvider,
            ObjectProvider<Clock> clockProvider) {
        return new LotteryOfferExpiryWorker(
                waitlistService,
                locksProvider.getIfAvailable(AppLockService::new),
                clockProvider.getIfAvailable(Clock::systemUTC));
    }

    @Bean(name = "lotteryOfferExpirySweepTask")
    public RecurringTask<Void> lotteryOfferExpirySweepTask(
            DistrictTaskRunner runner,
            TenantRegistry registry,
            TenantPoolManager pools,
            LotteryOfferExpiryWorker worker,
            Environment environment) {
        Objects.requireNonNull(runner, "runner");
        Objects.requireNonNull(registry, "registry");
        Objects.requireNonNull(pools, "pools");
        Objects.requireNonNull(worker, "worker");
        long intervalMinutes = Math.max(1L, environment.getProperty(
                SWEEP_INTERVAL_MINUTES_PROPERTY, Long.class, DEFAULT_SWEEP_INTERVAL_MINUTES));
        return Tasks.recurring(
                        EXPIRY_SWEEP_TASK_NAME,
                        Schedules.fixedDelay(Duration.ofMinutes(intervalMinutes)))
                .execute((instance, context) -> worker.sweepActiveDistricts(runner, registry, pools, null));
    }

    @Bean(name = "lotteryOfferExpiryDistrictTask")
    public OneTimeTask<DistrictTaskPayload> lotteryOfferExpiryDistrictTask(
            DistrictTaskRunner runner,
            TenantPoolManager pools,
            LotteryOfferExpiryWorker worker) {
        Objects.requireNonNull(runner, "runner");
        Objects.requireNonNull(pools, "pools");
        Objects.requireNonNull(worker, "worker");
        return runner.oneTimeTask(EXPIRY_DISTRICT_TASK_NAME, payload -> {
            LotteryExpiryDistrictTaskArgs args = parseDistrictArgs(payload.dataJson());
            TenantDescriptor tenant = TenantContext.requireCurrent();
            worker.runForDistrict(pools.primaryFor(tenant), args.evaluatedAt());
        });
    }
}
