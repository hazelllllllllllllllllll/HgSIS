package org.hydrogen.worker.athletics;

import com.github.kagkarlsson.scheduler.task.helper.OneTimeTask;
import com.github.kagkarlsson.scheduler.task.helper.RecurringTask;
import com.github.kagkarlsson.scheduler.task.helper.Tasks;
import com.github.kagkarlsson.scheduler.task.schedule.Schedules;
import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import org.hydrogen.core.role.ConditionalOnHydrogenRole;
import org.hydrogen.core.role.HydrogenRole;
import org.hydrogen.core.tenant.TenantContext;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.db.tenancy.TenantRegistry;
import org.hydrogen.domain.athletics.MhsaaEligibilityAuditService;
import org.hydrogen.worker.DistrictTaskPayload;
import org.hydrogen.worker.DistrictTaskRunner;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Worker-role {@code db-scheduler} wiring for Weekly MHSAA Eligibility Audits ({@code V092}).
 *
 * <p>Registers two tasks strictly when {@code hydrogen.roles} includes {@code worker}:
 * <ol>
 *   <li>{@code weekly-mhsaa-eligibility-audit} — recurring Monday {@code 06:00} district-time sweep
 *       across all active districts and schools;</li>
 *   <li>{@code weekly-mhsaa-eligibility-audit-district} — district-bound {@link OneTimeTask} for
 *       targeted single-district or single-school audit execution via {@code db-scheduler}.</li>
 * </ol>
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnHydrogenRole(HydrogenRole.WORKER)
public class EligibilityWorkerConfig {

    public static final String WEEKLY_AUDIT_TASK_NAME = "weekly-mhsaa-eligibility-audit";
    public static final String WEEKLY_AUDIT_DISTRICT_TASK_NAME = "weekly-mhsaa-eligibility-audit-district";

    public static final String AUDIT_CRON_PROPERTY = "hydrogen.worker.athletics.eligibility-audit.cron";
    public static final String DEFAULT_AUDIT_CRON = "0 0 6 * * MON";
    public static final String DEFAULT_TIME_ZONE = "America/Detroit";

    private static final JsonMapper JSON = JsonMapper.builder().build();

    public record EligibilityDistrictTaskArgs(LocalDate auditWeekOf, Long schoolId) {}

    public static String districtInstanceId(String districtSlug, LocalDate auditWeekOf) {
        Objects.requireNonNull(auditWeekOf, "auditWeekOf");
        return DistrictTaskRunner.instanceId(districtSlug, "mhsaa-eligibility-" + auditWeekOf);
    }

    public static DistrictTaskPayload districtPayload(
            String districtSlug, LocalDate auditWeekOf, Long schoolId) {
        Map<String, Object> body = new LinkedHashMap<>();
        if (auditWeekOf != null) {
            body.put("auditWeekOf", auditWeekOf.toString());
        }
        if (schoolId != null) {
            body.put("schoolId", schoolId);
        }
        return new DistrictTaskPayload(districtSlug, body.isEmpty() ? "{}" : JSON.writeValueAsString(body));
    }

    static EligibilityDistrictTaskArgs parseDistrictArgs(String dataJson) {
        if (dataJson == null || dataJson.isBlank()) {
            return new EligibilityDistrictTaskArgs(null, null);
        }
        JsonNode root = JSON.readTree(dataJson);
        if (root == null || !root.isObject()) {
            throw new IllegalArgumentException("Weekly eligibility audit task payload must be a JSON object");
        }
        LocalDate auditWeekOf = null;
        JsonNode weekNode = root.get("auditWeekOf");
        if (weekNode != null && !weekNode.isNull()) {
            String raw = weekNode.isString() ? weekNode.asString().trim() : "";
            if (!raw.isEmpty()) {
                auditWeekOf = LocalDate.parse(raw);
            }
        }
        Long schoolId = null;
        JsonNode schoolNode = root.get("schoolId");
        if (schoolNode != null && !schoolNode.isNull()) {
            if (!schoolNode.canConvertToLong() || schoolNode.longValue() <= 0) {
                throw new IllegalArgumentException("Weekly eligibility audit task schoolId must be a positive integer");
            }
            schoolId = schoolNode.longValue();
        }
        return new EligibilityDistrictTaskArgs(auditWeekOf, schoolId);
    }

    @Bean
    public WeeklyEligibilityAuditWorker weeklyEligibilityAuditWorker(
            MhsaaEligibilityAuditService auditService,
            ObjectProvider<Clock> clockProvider,
            @Value("${hydrogen.district-time-zone:" + DEFAULT_TIME_ZONE + "}") String timeZone) {
        ZoneId zone = ZoneId.of(timeZone == null || timeZone.isBlank() ? DEFAULT_TIME_ZONE : timeZone.trim());
        Clock clock = clockProvider.getIfAvailable(() -> Clock.system(zone));
        return new WeeklyEligibilityAuditWorker(auditService, clock);
    }

    @Bean(name = "weeklyMhsaaEligibilityAuditTask")
    public RecurringTask<Void> weeklyMhsaaEligibilityAuditTask(
            DistrictTaskRunner runner,
            TenantRegistry registry,
            TenantPoolManager pools,
            WeeklyEligibilityAuditWorker worker,
            Environment environment,
            @Value("${hydrogen.district-time-zone:" + DEFAULT_TIME_ZONE + "}") String timeZone) {
        Objects.requireNonNull(runner, "runner");
        Objects.requireNonNull(registry, "registry");
        Objects.requireNonNull(pools, "pools");
        Objects.requireNonNull(worker, "worker");
        String rawCron = environment.getProperty(AUDIT_CRON_PROPERTY);
        String cron = (rawCron == null || rawCron.isBlank()) ? DEFAULT_AUDIT_CRON : rawCron.trim();
        ZoneId zone = ZoneId.of(timeZone == null || timeZone.isBlank() ? DEFAULT_TIME_ZONE : timeZone.trim());
        return Tasks.recurring(WEEKLY_AUDIT_TASK_NAME, Schedules.cron(cron, zone))
                .execute((instance, context) -> worker.sweepActiveDistricts(runner, registry, pools, null));
    }

    @Bean(name = "weeklyMhsaaEligibilityAuditDistrictTask")
    public OneTimeTask<DistrictTaskPayload> weeklyMhsaaEligibilityAuditDistrictTask(
            DistrictTaskRunner runner,
            TenantPoolManager pools,
            WeeklyEligibilityAuditWorker worker) {
        Objects.requireNonNull(runner, "runner");
        Objects.requireNonNull(pools, "pools");
        Objects.requireNonNull(worker, "worker");
        return runner.oneTimeTask(WEEKLY_AUDIT_DISTRICT_TASK_NAME, payload -> {
            EligibilityDistrictTaskArgs args = parseDistrictArgs(payload.dataJson());
            TenantDescriptor tenant = TenantContext.requireCurrent();
            worker.runForDistrict(pools.primaryFor(tenant), args.auditWeekOf(), args.schoolId());
        });
    }
}
