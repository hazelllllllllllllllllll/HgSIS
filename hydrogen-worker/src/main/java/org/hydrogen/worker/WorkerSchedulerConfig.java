package org.hydrogen.worker;

import com.github.kagkarlsson.scheduler.Scheduler;
import com.github.kagkarlsson.scheduler.task.Task;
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
 * <p>Settings: {@code hydrogen.worker.scheduler.threads} (default 10) and
 * {@code hydrogen.worker.scheduler.polling-interval-ms} (default 10000).
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnHydrogenRole(HydrogenRole.WORKER)
public class WorkerSchedulerConfig {

    static final String THREADS = "hydrogen.worker.scheduler.threads";
    static final String POLLING_INTERVAL_MS = "hydrogen.worker.scheduler.polling-interval-ms";

    @Bean
    JsonTaskSerializer jsonTaskSerializer() {
        return new JsonTaskSerializer();
    }

    @Bean
    DistrictTaskRunner districtTaskRunner(TenantRegistry registry) {
        return new DistrictTaskRunner(registry);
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
        List<Task<?>> known = tasks.orderedStream().toList();
        return Scheduler.create(new CurrentOpsDataSource(ops), known)
                .serializer(serializer)
                .threads(environment.getProperty(THREADS, Integer.class, 10))
                .pollingInterval(Duration.ofMillis(environment.getProperty(POLLING_INTERVAL_MS, Long.class, 10_000L)))
                .enableImmediateExecution()
                .build();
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
