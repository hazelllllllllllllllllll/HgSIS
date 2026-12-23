package org.hydrogen.worker.reports;

import com.github.kagkarlsson.scheduler.task.helper.OneTimeTask;
import com.github.kagkarlsson.scheduler.task.helper.RecurringTask;
import com.github.kagkarlsson.scheduler.task.helper.Tasks;
import com.github.kagkarlsson.scheduler.task.schedule.Schedules;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import javax.sql.DataSource;
import org.hydrogen.core.role.ConditionalOnHydrogenRole;
import org.hydrogen.core.role.HydrogenRole;
import org.hydrogen.core.tenant.TenantContext;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.db.tenancy.TenantRegistry;
import org.hydrogen.domain.outreach.provider.SmtpCommsSender;
import org.hydrogen.domain.reports.CountOnlyReportEmail;
import org.hydrogen.domain.reports.ReportEmailSender;
import org.hydrogen.domain.reports.ScheduledReportEmailService;
import org.hydrogen.worker.DistrictTaskPayload;
import org.hydrogen.worker.DistrictTaskRunner;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.NoUniqueBeanDefinitionException;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.convert.DurationStyle;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;

/**
 * Worker-role {@code db-scheduler} tasks for evaluating due count-only report schedules across active
 * districts and dispatching summaries through a pluggable {@link ReportEmailSender}.
 *
 * <p>Logs zero PII: neither recipient email addresses nor query row values ever appear in logs.
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnHydrogenRole(HydrogenRole.WORKER)
public class ScheduledReportEmailWorker {

    public static final String ONE_TIME_TASK_NAME = "scheduled-report-email-district";
    public static final String RECURRING_TASK_NAME = "scheduled-report-email-sweep";
    public static final String SWEEP_INTERVAL_PROPERTY = "hydrogen.worker.report-schedules.interval";
    public static final Duration DEFAULT_SWEEP_INTERVAL = Duration.ofMinutes(1);

    private static final Logger log = LoggerFactory.getLogger(ScheduledReportEmailWorker.class);

    private final TenantPoolManager pools;
    private final TenantRegistry registry;
    private final ScheduledReportEmailService scheduleService;
    private final ReportEmailSender sender;
    private final Clock clock;

    @Autowired
    public ScheduledReportEmailWorker(
            TenantPoolManager pools,
            TenantRegistry registry,
            ScheduledReportEmailService scheduleService,
            ObjectProvider<ReportEmailSender> emailSenders) {
        this(
                pools,
                registry,
                scheduleService,
                selectSender(emailSenders),
                Clock.systemUTC());
    }

    public ScheduledReportEmailWorker(
            TenantPoolManager pools,
            TenantRegistry registry,
            ScheduledReportEmailService scheduleService,
            ReportEmailSender sender,
            Clock clock) {
        this.pools = Objects.requireNonNull(pools, "pools");
        this.registry = Objects.requireNonNull(registry, "registry");
        this.scheduleService = Objects.requireNonNull(scheduleService, "scheduleService");
        this.sender = Objects.requireNonNull(sender, "sender");
        this.clock = Objects.requireNonNull(clock, "clock");
        if (this.sender instanceof UnconfiguredEmailSender) {
            log.warn(
                    "ScheduledReportEmailWorker initialized with UnconfiguredEmailSender fallback; "
                            + "due report schedules will remain unclaimed until SMTP is configured");
        } else {
            log.info(
                    "ScheduledReportEmailWorker initialized with ReportEmailSender={}",
                    this.sender.getClass().getName());
        }
    }

    /**
     * Deterministically selects the active {@link ReportEmailSender} bean without silent stubbing:
     * uses a single or {@code @Primary} bean directly, prefers an explicit custom override over the
     * default {@link SmtpCommsSender} when both exist (e.g. in tests), and falls back to
     * {@link UnconfiguredEmailSender} only when no {@link ReportEmailSender} bean is registered.
     */
    static ReportEmailSender selectSender(ObjectProvider<ReportEmailSender> emailSenders) {
        if (emailSenders == null) {
            return new UnconfiguredEmailSender();
        }
        try {
            ReportEmailSender singleOrPrimary = emailSenders.getIfAvailable();
            return singleOrPrimary != null ? singleOrPrimary : new UnconfiguredEmailSender();
        } catch (NoUniqueBeanDefinitionException ambiguous) {
            List<ReportEmailSender> candidates = emailSenders.orderedStream().toList();
            for (ReportEmailSender candidate : candidates) {
                if (!(candidate instanceof SmtpCommsSender) && !(candidate instanceof UnconfiguredEmailSender)) {
                    return candidate;
                }
            }
            for (ReportEmailSender candidate : candidates) {
                if (candidate instanceof SmtpCommsSender) {
                    return candidate;
                }
            }
            return candidates.isEmpty() ? new UnconfiguredEmailSender() : candidates.getFirst();
        }
    }

    /** Returns the bound {@link ReportEmailSender} implementation for diagnostics and verification. */
    public ReportEmailSender activeSender() {
        return sender;
    }

    /**
     * Stands in when no {@link ReportEmailSender} bean exists. It delivers nothing, and says so, so the schedule
     * service leaves due schedules unclaimed instead of advancing them and silently discarding every run.
     */
    static final class UnconfiguredEmailSender implements ReportEmailSender {

        @Override
        public boolean delivers() {
            return false;
        }

        @Override
        public void send(CountOnlyReportEmail email) {
            log.warn(
                    "No ReportEmailSender configured; count-only report summary not transmitted: district={} scheduleId={} reportId={}",
                    email.districtSlug(),
                    email.scheduleId(),
                    email.reportId());
        }
    }

    public static DistrictTaskPayload payload(String districtSlug) {
        return new DistrictTaskPayload(districtSlug, "{}");
    }

    public static String instanceId(String districtSlug, String key) {
        return DistrictTaskRunner.instanceId(districtSlug, "report-email-" + key);
    }

    @Bean
    OneTimeTask<DistrictTaskPayload> scheduledReportEmailOneTimeTask(DistrictTaskRunner runner) {
        Objects.requireNonNull(runner, "runner");
        return runner.oneTimeTask(ONE_TIME_TASK_NAME, payload -> dispatchBoundDistrict(clock.instant()));
    }

    @Bean
    RecurringTask<Void> scheduledReportEmailSweepTask(DistrictTaskRunner runner, Environment environment) {
        Objects.requireNonNull(runner, "runner");
        Duration interval = parseDuration(environment, SWEEP_INTERVAL_PROPERTY, DEFAULT_SWEEP_INTERVAL);
        return Tasks.recurring(RECURRING_TASK_NAME, Schedules.fixedDelay(interval))
                .execute((instance, context) -> sweepDueSchedules(runner, clock.instant()));
    }

    /**
     * Evaluates and dispatches due count-only schedules for the district currently bound in {@link TenantContext}.
     */
    public int dispatchBoundDistrict(Instant asOf) {
        Objects.requireNonNull(asOf, "asOf");
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        return scheduleService.dispatchDueSchedules(tenant, ds, asOf, sender);
    }

    /**
     * Sweeps every active district for due count-only report schedules as of {@code asOf}. One district's
     * failure is logged (with zero PII) and does not block remaining districts.
     */
    public int sweepDueSchedules(DistrictTaskRunner runner, Instant asOf) {
        Objects.requireNonNull(runner, "runner");
        Objects.requireNonNull(asOf, "asOf");
        int totalDispatched = 0;
        for (TenantDescriptor tenant : registry.listActive()) {
            if (!tenant.isActive()) {
                continue;
            }
            int[] districtCount = {0};
            try {
                runner.runUnchecked(payload(tenant.slug()), p -> districtCount[0] = dispatchBoundDistrict(asOf));
                totalDispatched += districtCount[0];
            } catch (RuntimeException e) {
                log.error("Scheduled report email sweep failed for district {}", tenant.slug(), e);
            }
        }
        return totalDispatched;
    }

    private static Duration parseDuration(Environment env, String key, Duration fallback) {
        if (env == null) {
            return fallback;
        }
        String raw = env.getProperty(key);
        return raw == null || raw.isBlank() ? fallback : DurationStyle.detectAndParse(raw.trim());
    }
}
