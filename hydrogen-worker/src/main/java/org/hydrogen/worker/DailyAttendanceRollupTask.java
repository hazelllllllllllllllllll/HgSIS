package org.hydrogen.worker;

import com.github.kagkarlsson.scheduler.task.helper.OneTimeTask;
import com.github.kagkarlsson.scheduler.task.helper.RecurringTask;
import com.github.kagkarlsson.scheduler.task.helper.Tasks;
import com.github.kagkarlsson.scheduler.task.schedule.Schedules;
import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import javax.sql.DataSource;
import org.hydrogen.core.role.ConditionalOnHydrogenRole;
import org.hydrogen.core.role.HydrogenRole;
import org.hydrogen.core.tenant.TenantContext;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.db.tenancy.TenantRegistry;
import org.hydrogen.domain.attendance.DailyAttendanceRollupService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Bean;
import org.springframework.core.env.Environment;
import org.springframework.context.annotation.Configuration;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/**
 * Worker-role {@code db-scheduler} task for district-wide daily attendance rollup reconciliation.
 *
 * <p>Registered only when {@link HydrogenRole#WORKER} is enabled. Uses {@link DistrictTaskRunner} and
 * {@link DistrictTaskPayload} (stored as UTF-8 JSON via {@link JsonTaskSerializer}) so every run executes
 * with its district bound in {@link TenantContext}.
 *
 * <p>Payload JSON shape: {@code {"date":"2026-09-14"}} (or {@code {}} to reconcile today's date).
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnHydrogenRole(HydrogenRole.WORKER)
public class DailyAttendanceRollupTask {

    /** db-scheduler one-time task name for a district's daily attendance rollup reconciliation. */
    public static final String TASK_NAME = "daily-attendance-rollup";

    /** db-scheduler recurring task name for sweeping all active districts. */
    public static final String RECURRING_TASK_NAME = "daily-attendance-rollup-sweep";

    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(DailyAttendanceRollupTask.class);
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {};

    private final TenantPoolManager pools;
    private final TenantRegistry registry;
    private final DailyAttendanceRollupService rollupService;
    private final Clock clock;

    @Autowired
    public DailyAttendanceRollupTask(
            TenantPoolManager pools,
            TenantRegistry registry,
            DailyAttendanceRollupService rollupService) {
        this(pools, registry, rollupService, Clock.systemDefaultZone());
    }

    DailyAttendanceRollupTask(
            TenantPoolManager pools,
            TenantRegistry registry,
            DailyAttendanceRollupService rollupService,
            Clock clock) {
        this.pools = Objects.requireNonNull(pools, "pools");
        this.registry = Objects.requireNonNull(registry, "registry");
        this.rollupService = Objects.requireNonNull(rollupService, "rollupService");
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    /** Builds a JSON {@link DistrictTaskPayload} targeting {@code date} (or today if {@code date == null}). */
    public static DistrictTaskPayload payload(String districtSlug, LocalDate date) {
        if (date == null) {
            return new DistrictTaskPayload(districtSlug, "{}");
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("date", date.toString());
        return new DistrictTaskPayload(districtSlug, JSON.writeValueAsString(body));
    }

    /** Builds a district-prefixed {@code db-scheduler} instance id for {@code date}. */
    public static String instanceId(String districtSlug, LocalDate date) {
        Objects.requireNonNull(date, "date");
        return DistrictTaskRunner.instanceId(districtSlug, "daily-rollup-" + date);
    }

    /** Registers the district-bound one-time task bean discovered automatically by {@link WorkerSchedulerConfig}. */
    @Bean
    OneTimeTask<DistrictTaskPayload> dailyAttendanceRollupOneTimeTask(DistrictTaskRunner runner) {
        Objects.requireNonNull(runner, "runner");
        return runner.oneTimeTask(TASK_NAME, this::reconcileBoundDistrict);
    }

    /**
     * Reconciles daily attendance rollups for the district currently bound in {@link TenantContext}.
     * Called inside {@link DistrictTaskRunner#run}.
     */
    public int reconcileBoundDistrict(DistrictTaskPayload payload) {
        Objects.requireNonNull(payload, "payload");
        TenantDescriptor tenant = TenantContext.requireCurrent();
        LocalDate targetDate = resolveDate(payload.dataJson());
        DataSource ds = pools.primaryFor(tenant);
        return rollupService.recomputeDistrictForDate(ds, null, targetDate);
    }

    /**
     * Sweeps every active district through {@link DistrictTaskRunner} for {@code targetDate}. One district's
     * failure does not stop the others: each failure is logged, and the sweep throws once at the end, naming the
     * failed districts, so db-scheduler records the run as failed.
     */
    public int reconcileAllActiveDistricts(DistrictTaskRunner runner, LocalDate targetDate) {
        Objects.requireNonNull(runner, "runner");
        LocalDate date = targetDate != null ? targetDate : LocalDate.now(clock);
        int total = 0;
        java.util.List<String> failed = new java.util.ArrayList<>();
        RuntimeException first = null;
        for (TenantDescriptor tenant : registry.listActive()) {
            if (!tenant.isActive()) {
                continue;
            }
            int[] count = {0};
            try {
                runner.runUnchecked(payload(tenant.slug(), date), p -> count[0] = reconcileBoundDistrict(p));
                total += count[0];
            } catch (RuntimeException e) {
                log.error("Daily attendance rollup failed for district {} on {}", tenant.slug(), date, e);
                failed.add(tenant.slug());
                if (first == null) {
                    first = e;
                }
            }
        }
        if (first != null) {
            throw new IllegalStateException("Daily attendance rollup failed for " + failed + " on " + date, first);
        }
        return total;
    }

    /** When the nightly sweep runs (local time), unless {@code hydrogen.worker.attendance-rollup.daily-at} says otherwise. */
    static final String DAILY_AT = "hydrogen.worker.attendance-rollup.daily-at";
    static final LocalTime DEFAULT_DAILY_AT = LocalTime.of(23, 30);

    /**
     * The nightly district-wide reconciliation: every active district's rollups for the day, recomputed once
     * the day's marks are in. Picked up by {@link WorkerSchedulerConfig} as a start task.
     */
    @Bean
    RecurringTask<Void> dailyAttendanceRollupSweepTask(DistrictTaskRunner runner, Environment environment) {
        String raw = environment.getProperty(DAILY_AT);
        LocalTime at = raw == null || raw.isBlank() ? DEFAULT_DAILY_AT : LocalTime.parse(raw.trim());
        return Tasks.recurring(RECURRING_TASK_NAME, Schedules.daily(at))
                .execute((instance, context) -> reconcileAllActiveDistricts(runner, null));
    }

    private LocalDate resolveDate(String dataJson) {
        if (dataJson == null || dataJson.isBlank()) {
            return LocalDate.now(clock);
        }
        Map<String, Object> parsed = JSON.readValue(dataJson, MAP_TYPE);
        Object rawDate = parsed.get("date");
        if (rawDate instanceof String s && !s.isBlank()) {
            return LocalDate.parse(s.trim());
        }
        return LocalDate.now(clock);
    }
}
