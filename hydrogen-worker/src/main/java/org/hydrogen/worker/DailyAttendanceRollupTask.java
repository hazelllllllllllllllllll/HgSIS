package org.hydrogen.worker;

import com.github.kagkarlsson.scheduler.task.helper.OneTimeTask;
import com.github.kagkarlsson.scheduler.task.helper.RecurringTask;
import com.github.kagkarlsson.scheduler.task.helper.Tasks;
import com.github.kagkarlsson.scheduler.task.schedule.Schedules;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import javax.sql.DataSource;
import org.hydrogen.core.role.ConditionalOnHydrogenRole;
import org.hydrogen.core.role.HydrogenRole;
import org.hydrogen.core.tenant.TenantContext;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.db.tenancy.TenantRegistry;
import org.hydrogen.domain.attendance.AttendanceSettings;
import org.hydrogen.domain.attendance.DailyAttendanceRollupService;
import org.hydrogen.domain.attendance.ReviewAbsenceExcuseService;
import org.hydrogen.domain.calendar.CalendarSetupService;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/**
 * Worker-role {@code db-scheduler} tasks for daily attendance.
 *
 * <ul>
 *   <li>{@value #TASK_NAME}: a one-time, district-bound reconciliation of one date
 *       (payload {@code {"date":"2026-09-14"}}, or {@code {}} for today).</li>
 *   <li>{@value #RECURRING_TASK_NAME}: the nightly sweep. Its task data ({@link SweepState}) keeps, per district, the
 *       last date that reconciled successfully; each run reconciles every date after that one up to today (at most
 *       {@value #MAX_CATCH_UP_DAYS} days back), so a night the worker was down is caught up. A district that fails
 *       keeps its old mark and is retried the next night; the others still advance. Days that are not school days
 *       anywhere in the district are skipped. Each date also re-applies approved excuses (idempotent), so a morning
 *       the excuse step missed is caught up.</li>
 *   <li>{@value #EXCUSE_TASK_NAME}: each morning before school, writes approved excuses that cover today as
 *       unlocked desk marks (approval itself writes only up to the day it is approved).</li>
 * </ul>
 *
 * <p>Times and "today" are in the district time zone ({@code hydrogen.district-time-zone}, default
 * {@code America/Detroit}).
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnHydrogenRole(HydrogenRole.WORKER)
public class DailyAttendanceRollupTask {

    /** db-scheduler one-time task name for a district's daily attendance rollup reconciliation. */
    public static final String TASK_NAME = "daily-attendance-rollup";

    /** db-scheduler recurring task name for sweeping all active districts. */
    public static final String RECURRING_TASK_NAME = "daily-attendance-rollup-sweep";

    /** db-scheduler recurring task name for the morning excuse step. */
    public static final String EXCUSE_TASK_NAME = "daily-attendance-excuse-apply";

    /** The furthest back a sweep catches up after missed nights. */
    static final int MAX_CATCH_UP_DAYS = 14;

    /** The nightly sweep's task data: district slug to the last date reconciled successfully (ISO dates). */
    public record SweepState(Map<String, String> lastReconciled) {
        public SweepState {
            lastReconciled = lastReconciled == null ? Map.of() : Map.copyOf(lastReconciled);
        }

        static SweepState empty() {
            return new SweepState(Map.of());
        }
    }

    /** What one sweep did. */
    public record SweepOutcome(SweepState state, int rowsWritten, List<String> failedDistricts) {}

    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(DailyAttendanceRollupTask.class);
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {};

    private final TenantPoolManager pools;
    private final TenantRegistry registry;
    private final DailyAttendanceRollupService rollupService;
    private final ReviewAbsenceExcuseService excuseService;
    private final CalendarSetupService calendarSetupService;
    private final AttendanceSettings settings;

    public DailyAttendanceRollupTask(
            TenantPoolManager pools,
            TenantRegistry registry,
            DailyAttendanceRollupService rollupService,
            ReviewAbsenceExcuseService excuseService) {
        this(pools, registry, rollupService, excuseService, null);
    }

    @Autowired
    public DailyAttendanceRollupTask(
            TenantPoolManager pools,
            TenantRegistry registry,
            DailyAttendanceRollupService rollupService,
            ReviewAbsenceExcuseService excuseService,
            ObjectProvider<CalendarSetupService> calendarSetupServiceProvider) {
        this.pools = Objects.requireNonNull(pools, "pools");
        this.registry = Objects.requireNonNull(registry, "registry");
        this.rollupService = Objects.requireNonNull(rollupService, "rollupService");
        this.excuseService = Objects.requireNonNull(excuseService, "excuseService");
        this.calendarSetupService = calendarSetupServiceProvider != null
                ? calendarSetupServiceProvider.getIfAvailable()
                : null;
        this.settings = rollupService.settings();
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
        int written = rollupService.recomputeDistrictForDate(ds, null, targetDate);
        if (calendarSetupService != null) {
            calendarSetupService.refreshDistrictAttendanceSnapshots(ds, targetDate);
        } else {
            CalendarSetupService.refreshDistrictAttendanceSnapshotsForDate(ds, targetDate);
        }
        return written;
    }

    /**
     * One nightly sweep: for every active district, reconciles each date after its last successful one (or just
     * today, the first time) up to today. A district's mark advances only when all its dates succeed; a failing
     * district is logged and left behind, never stopping the others.
     */
    public SweepOutcome sweep(DistrictTaskRunner runner, SweepState previous) {
        Objects.requireNonNull(runner, "runner");
        SweepState prior = previous == null ? SweepState.empty() : previous;
        LocalDate today = settings.today();
        Map<String, String> marks = new TreeMap<>(prior.lastReconciled());
        List<String> failed = new ArrayList<>();
        int total = 0;
        for (TenantDescriptor tenant : registry.listActive()) {
            if (!tenant.isActive()) {
                continue;
            }
            LocalDate from = firstDateToReconcile(marks.get(tenant.slug()), today);
            int[] count = {0};
            try {
                for (LocalDate d = from; !d.isAfter(today); d = d.plusDays(1)) {
                    LocalDate day = d;
                    runner.runUnchecked(payload(tenant.slug(), day), p -> {
                        // Re-applying approved excuses is idempotent; it catches a day the 05:00 step missed or failed.
                        excuseService.applyApprovedExcusesForDate(pools.primaryFor(TenantContext.requireCurrent()), day);
                        count[0] += reconcileBoundDistrict(p);
                    });
                }
                runner.runUnchecked(payload(tenant.slug(), today), p ->
                        excuseService.lockPastExcuseMarks(pools.primaryFor(TenantContext.requireCurrent()), today));
                marks.put(tenant.slug(), today.toString());
                total += count[0];
            } catch (RuntimeException e) {
                log.error("Daily attendance rollup failed for district {} ({} to {}); it will be retried next run",
                        tenant.slug(), from, today, e);
                failed.add(tenant.slug());
            }
        }
        return new SweepOutcome(new SweepState(marks), total, List.copyOf(failed));
    }

    /**
     * Sweeps every active district for {@code targetDate} only (or today). One district's failure does not stop
     * the others; the call throws at the end, naming the failed districts.
     */
    public int reconcileAllActiveDistricts(DistrictTaskRunner runner, LocalDate targetDate) {
        Objects.requireNonNull(runner, "runner");
        LocalDate date = targetDate != null ? targetDate : settings.today();
        int total = 0;
        List<String> failed = new ArrayList<>();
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

    /**
     * The morning step for every active district: applies approved excuses covering today. A failing district is
     * logged and skipped. Returns the marks written.
     */
    public int applyTodaysExcuses(DistrictTaskRunner runner) {
        Objects.requireNonNull(runner, "runner");
        LocalDate today = settings.today();
        int total = 0;
        for (TenantDescriptor tenant : registry.listActive()) {
            if (!tenant.isActive()) {
                continue;
            }
            int[] count = {0};
            try {
                runner.runUnchecked(payload(tenant.slug(), today), p ->
                        count[0] = excuseService.applyApprovedExcusesForDate(pools.primaryFor(TenantContext.requireCurrent()), today));
                total += count[0];
            } catch (RuntimeException e) {
                log.error("Applying approved excuses failed for district {} on {}", tenant.slug(), today, e);
            }
        }
        return total;
    }

    static LocalDate firstDateToReconcile(String lastReconciled, LocalDate today) {
        if (lastReconciled == null || lastReconciled.isBlank()) {
            return today;
        }
        LocalDate next = LocalDate.parse(lastReconciled.trim()).plusDays(1);
        LocalDate floor = today.minusDays(MAX_CATCH_UP_DAYS);
        if (next.isAfter(today)) {
            return today; // already done today: run today again
        }
        return next.isBefore(floor) ? floor : next;
    }

    /** When the nightly sweep runs (district time), unless {@code hydrogen.worker.attendance-rollup.daily-at} says otherwise. */
    static final String DAILY_AT = "hydrogen.worker.attendance-rollup.daily-at";
    static final LocalTime DEFAULT_DAILY_AT = LocalTime.of(23, 30);

    /** When the morning excuse step runs (district time), unless {@code hydrogen.worker.attendance-excuses.daily-at} says otherwise. */
    static final String EXCUSES_AT = "hydrogen.worker.attendance-excuses.daily-at";
    static final LocalTime DEFAULT_EXCUSES_AT = LocalTime.of(5, 0);

    /**
     * The nightly district-wide reconciliation, carrying its per-district watermark as task data. It never throws
     * for a district failure, so db-scheduler saves the new state for the districts that did succeed.
     */
    @Bean
    RecurringTask<SweepState> dailyAttendanceRollupSweepTask(DistrictTaskRunner runner, Environment environment) {
        return Tasks.recurring(RECURRING_TASK_NAME,
                        Schedules.daily(settings.zone(), time(environment, DAILY_AT, DEFAULT_DAILY_AT)), SweepState.class)
                .initialData(SweepState.empty())
                .executeStateful((instance, context) -> {
                    SweepOutcome outcome = sweep(runner, instance.getData());
                    if (!outcome.failedDistricts().isEmpty()) {
                        log.warn("Nightly attendance sweep: {} district(s) failed and keep their old date: {}",
                                outcome.failedDistricts().size(), outcome.failedDistricts());
                    }
                    return outcome.state();
                });
    }

    /** The morning step that writes approved excuses for today, before school starts. */
    @Bean
    RecurringTask<Void> dailyAttendanceExcuseTask(DistrictTaskRunner runner, Environment environment) {
        return Tasks.recurring(EXCUSE_TASK_NAME,
                        Schedules.daily(settings.zone(), time(environment, EXCUSES_AT, DEFAULT_EXCUSES_AT)))
                .execute((instance, context) -> applyTodaysExcuses(runner));
    }

    private static LocalTime time(Environment environment, String key, LocalTime fallback) {
        String raw = environment.getProperty(key);
        return raw == null || raw.isBlank() ? fallback : LocalTime.parse(raw.trim());
    }

    private LocalDate resolveDate(String dataJson) {
        if (dataJson == null || dataJson.isBlank()) {
            return settings.today();
        }
        Map<String, Object> parsed = JSON.readValue(dataJson, MAP_TYPE);
        Object rawDate = parsed.get("date");
        if (rawDate instanceof String s && !s.isBlank()) {
            return LocalDate.parse(s.trim());
        }
        return settings.today();
    }
}
