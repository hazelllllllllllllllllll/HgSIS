package org.hydrogen.worker;

import com.github.kagkarlsson.scheduler.Scheduler;
import com.github.kagkarlsson.scheduler.task.Task;
import com.github.kagkarlsson.scheduler.task.helper.RecurringTask;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.util.List;
import javax.sql.DataSource;
import org.hydrogen.core.role.ConditionalOnHydrogenRole;
import org.hydrogen.core.role.HydrogenRole;
import org.hydrogen.db.ops.OpsDataSourceProvider;
import org.hydrogen.db.tenancy.TenantRegistry;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.convert.DurationStyle;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Condition;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.context.annotation.Conditional;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.core.type.AnnotatedTypeMetadata;
import org.springframework.jdbc.datasource.AbstractDataSource;

/**
 * The job scheduler, on a process that has the {@code worker} role. Every {@link Task} bean is registered
 * with it, its table is {@code dbo.scheduled_tasks} in the ops database, and task data is stored as JSON.
 *
 * <p>Settings: {@code hydrogen.worker.scheduler.threads} (default 10),
 * {@code hydrogen.worker.scheduler.polling-interval-ms} (default 10000),
 * {@code hydrogen.worker.live-events.retention} (default PT10M: how long {@code dbo.live_events} rows are kept)
 * and {@code hydrogen.worker.live-events.purge-interval} (default PT1M: how often they are purged).
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnHydrogenRole(HydrogenRole.WORKER)
public class WorkerSchedulerConfig {

    static final String THREADS = "hydrogen.worker.scheduler.threads";
    static final String POLLING_INTERVAL_MS = "hydrogen.worker.scheduler.polling-interval-ms";
    static final String LIVE_EVENTS_RETENTION = "hydrogen.worker.live-events.retention";
    static final String LIVE_EVENTS_PURGE_INTERVAL = "hydrogen.worker.live-events.purge-interval";

    @Bean
    JsonTaskSerializer jsonTaskSerializer() {
        return new JsonTaskSerializer();
    }

    @Bean
    DistrictTaskRunner districtTaskRunner(TenantRegistry registry) {
        return new DistrictTaskRunner(registry);
    }

    @Bean
    LiveEventPurgeTask liveEventPurge(OpsDataSourceProvider ops, Environment environment) {
        return new LiveEventPurgeTask(
                ops,
                duration(environment, LIVE_EVENTS_RETENTION, LiveEventPurgeTask.DEFAULT_RETENTION),
                LiveEventPurgeTask.DEFAULT_BATCH_SIZE);
    }

    @Bean
    RecurringTask<Void> liveEventPurgeTask(LiveEventPurgeTask purge, Environment environment) {
        return purge.recurringTask(
                duration(environment, LIVE_EVENTS_PURGE_INTERVAL, Duration.ofMinutes(1)));
    }

    /**
     * Left out during first-run setup ({@code hydrogen.setup.enabled=true} with no
     * {@code hydrogen.tenancy.mode} yet): there is no ops database to poll, and the scheduler would log a
     * connection failure every polling interval until setup is finished and the service restarted.
     */
    @Bean(initMethod = "start", destroyMethod = "stop")
    @Conditional(NotFirstRunSetupCondition.class)
    Scheduler hydrogenScheduler(
            OpsDataSourceProvider ops,
            JsonTaskSerializer serializer,
            ObjectProvider<Task<?>> tasks,
            Environment environment) {
        List<Task<?>> all = tasks.orderedStream().toList();
        // Recurring tasks must be passed as start tasks, or db-scheduler never schedules their first run.
        List<RecurringTask<?>> recurring = all.stream()
                .filter(RecurringTask.class::isInstance)
                .<RecurringTask<?>>map(task -> (RecurringTask<?>) task)
                .toList();
        List<Task<?>> known = all.stream().filter(task -> !(task instanceof RecurringTask)).toList();
        return Scheduler.create(new CurrentOpsDataSource(ops), known)
                .startTasks(recurring)
                .serializer(serializer)
                .threads(environment.getProperty(THREADS, Integer.class, 10))
                .pollingInterval(Duration.ofMillis(environment.getProperty(POLLING_INTERVAL_MS, Long.class, 10_000L)))
                .enableImmediateExecution()
                .build();
    }

    /** Reads a duration such as {@code PT10M} or {@code 10m}; a plain Environment cannot convert one itself. */
    private static Duration duration(Environment environment, String key, Duration fallback) {
        String value = environment.getProperty(key);
        return value == null || value.isBlank() ? fallback : DurationStyle.detectAndParse(value.trim());
    }

    /**
     * Asks {@link OpsDataSourceProvider} for the pool on every connection: in single mode the pool it
     * returns can be replaced, so the scheduler must never keep the one it saw first.
     */
    private static final class CurrentOpsDataSource extends AbstractDataSource {

        private final OpsDataSourceProvider ops;

        CurrentOpsDataSource(OpsDataSourceProvider ops) {
            this.ops = ops;
        }

        @Override
        public Connection getConnection() throws SQLException {
            DataSource current = ops.opsDataSource();
            return current.getConnection();
        }

        @Override
        public Connection getConnection(String username, String password) throws SQLException {
            return ops.opsDataSource().getConnection(username, password);
        }
    }

    /**
     * Matches whenever the process is NOT in first-run setup without a configured tenancy mode. Reads the
     * Spring {@link Environment} directly instead of interpolating properties into a SpEL string literal.
     */
    static final class NotFirstRunSetupCondition implements Condition {
        @Override
        public boolean matches(ConditionContext context, AnnotatedTypeMetadata metadata) {
            Environment env = context.getEnvironment();
            boolean setupEnabled = Boolean.parseBoolean(env.getProperty("hydrogen.setup.enabled", "false").trim());
            String mode = env.getProperty("hydrogen.tenancy.mode", "");
            boolean blankMode = mode == null || mode.trim().isEmpty();
            return !(setupEnabled && blankMode);
        }
    }
}
