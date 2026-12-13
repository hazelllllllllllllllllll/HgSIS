package org.hydrogen.worker;

import static org.assertj.core.api.Assertions.assertThat;

import com.github.kagkarlsson.scheduler.Scheduler;
import java.util.List;
import java.util.Optional;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.ops.OpsDataSourceProvider;
import org.hydrogen.db.tenancy.TenantRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** When the job scheduler starts. No SQL Server: the ops database here refuses every connection. */
class WorkerSchedulerConfigTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withUserConfiguration(NoDatabase.class, WorkerSchedulerConfig.class)
            .withPropertyValues("hydrogen.roles=all", "hydrogen.worker.scheduler.polling-interval-ms=600000");

    @Configuration(proxyBeanMethods = false)
    static class NoDatabase {
        @Bean
        OpsDataSourceProvider opsDataSourceProvider() {
            return OpsDataSourceProvider.unavailable("no database in this test");
        }

        @Bean
        TenantRegistry tenantRegistry() {
            return new TenantRegistry() {
                @Override
                public Optional<TenantDescriptor> findByHost(String normalizedHost) {
                    return Optional.empty();
                }

                @Override
                public Optional<TenantDescriptor> findBySlug(String slug) {
                    return Optional.empty();
                }

                @Override
                public List<TenantDescriptor> listActive() {
                    return List.of();
                }
            };
        }
    }

    @Test
    void firstRunSetupWithNoDatabaseLeavesTheSchedulerOut() {
        // Otherwise it would log a connection failure every polling interval until setup is finished.
        runner.withPropertyValues("hydrogen.setup.enabled=true").run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context).doesNotHaveBean(Scheduler.class);
        });
    }

    @Test
    void aConfiguredDatabaseGetsTheScheduler() {
        runner.withPropertyValues("hydrogen.setup.enabled=true", "hydrogen.tenancy.mode=single").run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context).hasSingleBean(Scheduler.class);
        });
    }

    @Test
    void setupOffGetsTheSchedulerAsBefore() {
        // The conformance profile sets no mode and no setup, and has always had a scheduler.
        runner.run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context).hasSingleBean(Scheduler.class);
        });
    }
}
