package org.hydrogen.worker.messaging;

import com.github.kagkarlsson.scheduler.task.helper.OneTimeTask;
import com.github.kagkarlsson.scheduler.task.helper.RecurringTask;
import com.github.kagkarlsson.scheduler.task.helper.Tasks;
import com.github.kagkarlsson.scheduler.task.schedule.Schedules;
import java.time.Duration;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.hydrogen.core.role.ConditionalOnHydrogenRole;
import org.hydrogen.core.role.HydrogenRole;
import org.hydrogen.core.tenant.TenantContext;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.db.tenancy.TenantRegistry;
import org.hydrogen.domain.messaging.FamilyDigestPreferenceService;
import org.hydrogen.domain.messaging.FamilyMessagingService;
import org.hydrogen.domain.messaging.WeeklyFamilyDigestService;
import org.hydrogen.domain.outreach.EmailOutreachSender;
import org.hydrogen.domain.outreach.OutreachComplianceGuard;
import org.hydrogen.domain.outreach.SmsOutreachSender;
import org.hydrogen.domain.outreach.provider.CommsDeliveryEventService;
import org.hydrogen.domain.outreach.provider.SmtpCommsSender;
import org.hydrogen.domain.outreach.provider.TwilioCommsSender;
import org.hydrogen.worker.DistrictTaskPayload;
import org.hydrogen.worker.DistrictTaskRunner;
import org.springframework.beans.factory.NoUniqueBeanDefinitionException;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.convert.DurationStyle;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Worker-role {@code db-scheduler} wiring for Two-Way Family Messaging and Friday Weekly Family Digests
 * ({@code V089}).
 *
 * <p>Registers three tasks:
 * <ol>
 *   <li>{@code weekly-family-digest-sweep} — recurring Friday {@code 16:00} district-time sweep across all
 *       active districts;</li>
 *   <li>{@code weekly-family-digest-district} — district-bound {@link OneTimeTask} for targeted preview/retry
 *       or single-district weekly digest dispatch;</li>
 *   <li>{@code family-message-quiet-flush} — recurring sweep flushing due {@code deferred_quiet_hours}
 *       {@code dbo.family_messages} notifications once quiet hours end.</li>
 * </ol>
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnHydrogenRole(HydrogenRole.WORKER)
public class MessagingWorkerConfig {

    public static final String WEEKLY_DIGEST_SWEEP_TASK_NAME = "weekly-family-digest-sweep";
    public static final String WEEKLY_DIGEST_DISTRICT_TASK_NAME = "weekly-family-digest-district";
    public static final String QUIET_FLUSH_TASK_NAME = "family-message-quiet-flush";

    public static final String DIGEST_CRON_PROPERTY = "hydrogen.worker.messaging.digest.cron";
    public static final String DEFAULT_DIGEST_CRON = "0 0 16 * * FRI";

    public static final String QUIET_FLUSH_INTERVAL_PROPERTY = "hydrogen.worker.messaging.quiet-flush.interval";
    public static final Duration DEFAULT_QUIET_FLUSH_INTERVAL = Duration.ofMinutes(2);

    public static final String QUIET_FLUSH_BATCH_SIZE_PROPERTY = "hydrogen.worker.messaging.quiet-flush.batch-size";

    private static final JsonMapper JSON = JsonMapper.builder().build();

    public record DigestDistrictTaskArgs(LocalDate weekEndingDate, Long schoolId) {}

    public static String districtInstanceId(String districtSlug, LocalDate weekEndingDate) {
        Objects.requireNonNull(weekEndingDate, "weekEndingDate");
        return DistrictTaskRunner.instanceId(districtSlug, "weekly-digest-" + weekEndingDate);
    }

    public static DistrictTaskPayload districtPayload(
            String districtSlug, LocalDate weekEndingDate, Long schoolId) {
        Map<String, Object> body = new LinkedHashMap<>();
        if (weekEndingDate != null) {
            body.put("weekEndingDate", weekEndingDate.toString());
        }
        if (schoolId != null) {
            body.put("schoolId", schoolId);
        }
        return new DistrictTaskPayload(districtSlug, body.isEmpty() ? "{}" : JSON.writeValueAsString(body));
    }

    static DigestDistrictTaskArgs parseDistrictArgs(String dataJson) {
        if (dataJson == null || dataJson.isBlank()) {
            return new DigestDistrictTaskArgs(null, null);
        }
        JsonNode root = JSON.readTree(dataJson);
        if (root == null || !root.isObject()) {
            throw new IllegalArgumentException("Weekly digest task payload must be a JSON object");
        }
        LocalDate weekEndingDate = null;
        JsonNode dateNode = root.get("weekEndingDate");
        if (dateNode != null && !dateNode.isNull()) {
            String raw = dateNode.isString() ? dateNode.asString().trim() : "";
            if (!raw.isEmpty()) {
                weekEndingDate = LocalDate.parse(raw);
            }
        }
        Long schoolId = null;
        JsonNode schoolNode = root.get("schoolId");
        if (schoolNode != null && !schoolNode.isNull()) {
            if (!schoolNode.canConvertToLong() || schoolNode.longValue() <= 0) {
                throw new IllegalArgumentException("Weekly digest task schoolId must be a positive integer");
            }
            schoolId = schoolNode.longValue();
        }
        return new DigestDistrictTaskArgs(weekEndingDate, schoolId);
    }

    @Bean
    public WeeklyFamilyDigestWorker weeklyFamilyDigestWorker(
            WeeklyFamilyDigestService digestService,
            FamilyMessagingService messagingService,
            FamilyDigestPreferenceService preferenceService,
            OutreachComplianceGuard complianceGuard,
            ObjectProvider<EmailOutreachSender> emailSenderProvider,
            ObjectProvider<SmsOutreachSender> smsSenderProvider,
            ObjectProvider<CommsDeliveryEventService> deliveryEventServiceProvider,
            Environment environment) {
        int batchSize = environment.getProperty(
                QUIET_FLUSH_BATCH_SIZE_PROPERTY,
                Integer.class,
                WeeklyFamilyDigestWorker.DEFAULT_QUIET_FLUSH_BATCH_SIZE);
        return new WeeklyFamilyDigestWorker(
                digestService,
                messagingService,
                preferenceService,
                complianceGuard,
                selectEmailSender(emailSenderProvider),
                selectSmsSender(smsSenderProvider),
                deliveryEventServiceProvider.getIfAvailable(),
                batchSize);
    }

    @Bean(name = "weeklyFamilyDigestDistrictTask")
    public OneTimeTask<DistrictTaskPayload> weeklyFamilyDigestDistrictTask(
            DistrictTaskRunner runner,
            TenantPoolManager pools,
            WeeklyFamilyDigestWorker worker) {
        Objects.requireNonNull(runner, "runner");
        Objects.requireNonNull(pools, "pools");
        Objects.requireNonNull(worker, "worker");
        return runner.oneTimeTask(WEEKLY_DIGEST_DISTRICT_TASK_NAME, payload -> {
            DigestDistrictTaskArgs args = parseDistrictArgs(payload.dataJson());
            TenantDescriptor tenant = TenantContext.requireCurrent();
            worker.runWeeklyDigestForDistrict(
                    pools.primaryFor(tenant), args.weekEndingDate(), args.schoolId());
        });
    }

    @Bean(name = "weeklyFamilyDigestSweepTask")
    public RecurringTask<Void> weeklyFamilyDigestSweepTask(
            DistrictTaskRunner runner,
            TenantRegistry registry,
            TenantPoolManager pools,
            WeeklyFamilyDigestWorker worker,
            OutreachComplianceGuard complianceGuard,
            Environment environment) {
        Objects.requireNonNull(runner, "runner");
        Objects.requireNonNull(registry, "registry");
        Objects.requireNonNull(pools, "pools");
        Objects.requireNonNull(worker, "worker");
        Objects.requireNonNull(complianceGuard, "complianceGuard");
        String rawCron = environment.getProperty(DIGEST_CRON_PROPERTY);
        String cron = (rawCron == null || rawCron.isBlank()) ? DEFAULT_DIGEST_CRON : rawCron.trim();
        return Tasks.recurring(
                        WEEKLY_DIGEST_SWEEP_TASK_NAME,
                        Schedules.cron(cron, complianceGuard.settings().zone()))
                .execute((instance, context) -> worker.sweepWeeklyDigests(runner, registry, pools, null));
    }

    @Bean(name = "familyMessageQuietFlushTask")
    public RecurringTask<Void> familyMessageQuietFlushTask(
            DistrictTaskRunner runner,
            TenantRegistry registry,
            TenantPoolManager pools,
            WeeklyFamilyDigestWorker worker,
            Environment environment) {
        Objects.requireNonNull(runner, "runner");
        Objects.requireNonNull(registry, "registry");
        Objects.requireNonNull(pools, "pools");
        Objects.requireNonNull(worker, "worker");
        Duration interval = parseDuration(
                environment, QUIET_FLUSH_INTERVAL_PROPERTY, DEFAULT_QUIET_FLUSH_INTERVAL);
        return Tasks.recurring(QUIET_FLUSH_TASK_NAME, Schedules.fixedDelay(interval))
                .execute((instance, context) -> worker.sweepDeferredNotifications(runner, registry, pools));
    }

    static EmailOutreachSender selectEmailSender(ObjectProvider<EmailOutreachSender> provider) {
        if (provider == null) {
            return null;
        }
        try {
            return provider.getIfAvailable();
        } catch (NoUniqueBeanDefinitionException ambiguous) {
            List<EmailOutreachSender> candidates = provider.orderedStream().toList();
            for (EmailOutreachSender candidate : candidates) {
                if (!(candidate instanceof SmtpCommsSender)) {
                    return candidate;
                }
            }
            return candidates.isEmpty() ? null : candidates.getFirst();
        }
    }

    static SmsOutreachSender selectSmsSender(ObjectProvider<SmsOutreachSender> provider) {
        if (provider == null) {
            return null;
        }
        try {
            return provider.getIfAvailable();
        } catch (NoUniqueBeanDefinitionException ambiguous) {
            List<SmsOutreachSender> candidates = provider.orderedStream().toList();
            for (SmsOutreachSender candidate : candidates) {
                if (!(candidate instanceof TwilioCommsSender)) {
                    return candidate;
                }
            }
            return candidates.isEmpty() ? null : candidates.getFirst();
        }
    }

    private static Duration parseDuration(Environment environment, String key, Duration fallback) {
        if (environment == null) {
            return fallback;
        }
        String raw = environment.getProperty(key);
        return (raw == null || raw.isBlank()) ? fallback : DurationStyle.detectAndParse(raw.trim());
    }
}
