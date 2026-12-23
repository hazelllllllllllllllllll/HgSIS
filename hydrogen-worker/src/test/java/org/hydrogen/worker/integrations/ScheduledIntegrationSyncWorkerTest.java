package org.hydrogen.worker.integrations;

import static org.assertj.core.api.Assertions.assertThat;

import com.github.kagkarlsson.scheduler.task.helper.OneTimeTask;
import com.github.kagkarlsson.scheduler.task.helper.RecurringTask;
import com.zaxxer.hikari.HikariDataSource;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.hydrogen.core.tenant.TenantContext;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.lock.AppLockService;
import org.hydrogen.db.migration.HydrogenMigrator;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.db.tenancy.TenantRegistry;
import org.hydrogen.db.test.SharedSqlServer;
import org.hydrogen.domain.auth.AuthSecrets;
import org.hydrogen.domain.integrations.IntegrationAccessService;
import org.hydrogen.domain.integrations.IntegrationConnectionService;
import org.hydrogen.domain.integrations.IntegrationDomainConfig;
import org.hydrogen.domain.integrations.IntegrationModels.ConnectionConfigRequest;
import org.hydrogen.domain.integrations.IntegrationModels.IntegrationConnection;
import org.hydrogen.domain.integrations.IntegrationRegistryService;
import org.hydrogen.domain.integrations.IntegrationSyncService;
import org.hydrogen.domain.integrations.providers.BuiltInIntegrationProviders;
import org.hydrogen.worker.DistrictTaskRunner;
import org.hydrogen.worker.integrations.ScheduledIntegrationSyncWorker.SyncSweepSummary;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Live SQL Server tests for {@link ScheduledIntegrationSyncWorker} and {@link IntegrationSyncWorkerConfig}:
 * <ul>
 *   <li>Executes due live built-in integration providers across a district database and updates {@code last_sync_at};</li>
 *   <li>Does nothing on an immediate second run because cadence is not yet due;</li>
 *   <li>Skips cleanly ({@code skippedBusy = true}) when another session holds SQL Server app lock
 *       {@code integrations:scheduled-sync:<slug>};</li>
 *   <li>Registers {@code db-scheduler} task beans only when {@code hydrogen.roles} includes {@code worker}.</li>
 * </ul>
 */
class ScheduledIntegrationSyncWorkerTest {

    private static final ZoneId DETROIT = ZoneId.of("America/Detroit");

    private static String dbName;
    private static TenantDescriptor tenant;
    private static HikariDataSource ds;
    private static JdbcClient jdbc;

    private static MutableClock clock;
    private static IntegrationConnectionService connections;
    private static IntegrationSyncService syncService;
    private static ScheduledIntegrationSyncWorker worker;
    private static long adminUserId;

    @BeforeAll
    static void setUp() {
        dbName = SharedSqlServer.createDatabase("int_worker");
        tenant = new TenantDescriptor(
                "int-wrk", "Riverview Public Schools", Set.of("int-wrk.test"),
                SharedSqlServer.jdbcUrl(dbName), null,
                SharedSqlServer.username(), SharedSqlServer.password(),
                null, null, TenantDescriptor.STATUS_ACTIVE);
        new HydrogenMigrator().migrateAllDistricts(List.of(tenant), 1);

        ds = new HikariDataSource();
        ds.setJdbcUrl(SharedSqlServer.jdbcUrl(dbName));
        ds.setUsername(SharedSqlServer.username());
        ds.setPassword(SharedSqlServer.password());
        ds.setMaximumPoolSize(6);
        jdbc = JdbcClient.create(ds);

        clock = new MutableClock(Instant.parse("2026-10-16T09:00:00Z"));
        AuthSecrets secrets = new AuthSecrets("0123456789abcdef0123456789abcdef".getBytes(StandardCharsets.US_ASCII));
        IntegrationAccessService access = new IntegrationAccessService();
        IntegrationRegistryService registry = new IntegrationRegistryService(
                BuiltInIntegrationProviders.defaultHealthProbes(), null, null);
        connections = new IntegrationConnectionService(access, registry, secrets, clock);
        syncService = new IntegrationSyncService(
                access, registry, connections, clock, DETROIT, BuiltInIntegrationProviders.defaultSyncProviders());
        worker = new ScheduledIntegrationSyncWorker(syncService);

        long districtId = insert("INSERT INTO dbo.districts (slug, name) VALUES (N'int-wrk', N'Riverview Public Schools')", "districts");
        long schoolId = insert("INSERT INTO dbo.schools (district_id, name, state_school_code) VALUES ("
                + districtId + ", N'Riverview High', N'08101')", "schools");
        long yearId = insert("INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) "
                + "VALUES (N'2026-27', '2026-08-25', '2027-06-12', 1)", "school_years");

        adminUserId = insert("INSERT INTO dbo.users (email, display_name, status) VALUES (N'admin@int-wrk.test', N'Admin', N'active')", "users");
        jdbc.sql("INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id, active) "
                        + "SELECT ?, id, NULL, 1 FROM dbo.roles WHERE role_key = N'district_admin'")
                .param(adminUserId).update();

        long studentId = insert("""
                INSERT INTO dbo.students (school_id, sis_id, uic, state_student_id, first_name, last_name, grade_level, status)
                VALUES (%d, N'WRK-001', N'7900000001', N'7900000001', N'Maya', N'Patel', N'11', N'active')
                """.formatted(schoolId), "students");
        jdbc.sql("""
                        INSERT INTO dbo.enrollments (student_id, school_id, school_year_id, grade_level, is_primary, enrollment_role, fte, start_date, status)
                        VALUES (?, ?, ?, N'11', 1, N'home', 1.00, '2026-08-25', N'active')
                        """).params(studentId, schoolId, yearId).update();

        // Connect live Clever (every_15_min) and live CEPI (hourly).
        connections.connectService(
                ds, tenant.slug(), adminUserId, "clever",
                new ConnectionConfigRequest("https://api.clever.com", "live", Map.of("syncCadence", "every_15_min"), null, null, false),
                List.of(schoolId));
        connections.connectService(
                ds, tenant.slug(), adminUserId, "cepi",
                new ConnectionConfigRequest("https://cepi.state.mi.us", "live", Map.of("syncCadence", "hourly"), null, null, false),
                List.of(schoolId));
    }

    @AfterAll
    static void tearDown() {
        if (ds != null) {
            ds.close();
        }
        SharedSqlServer.dropDatabaseQuietly(dbName);
    }

    @Test
    void runsDueProvidersUpdatesLastSyncSkipsImmediateRerunAndSkipsWhenLocked() throws Exception {
        // 1. First run: both clever and cepi are due (last_sync_at is null).
        SyncSweepSummary first = TenantContext.runAs(tenant, () -> worker.runDistrictScheduledSync(ds));
        assertThat(first.skippedBusy()).isFalse();
        assertThat(first.attempted()).isEqualTo(2);
        assertThat(first.succeeded()).isEqualTo(2);
        assertThat(first.exceptions()).isZero();
        assertThat(first.failed()).isZero();
        assertThat(first.skippedNotDue()).isZero();

        IntegrationConnection clever = connections.findConnection(ds, adminUserId, "clever").orElseThrow();
        IntegrationConnection cepi = connections.findConnection(ds, adminUserId, "cepi").orElseThrow();
        assertThat(clever.lastSyncAt()).isEqualTo(clock.instant());
        assertThat(cepi.lastSyncAt()).isEqualTo(clock.instant());

        // 2. Immediate second run: neither is due yet -> attempted == 0, skippedNotDue == 2!
        SyncSweepSummary second = TenantContext.runAs(tenant, () -> worker.runDistrictScheduledSync(ds));
        assertThat(second.skippedBusy()).isFalse();
        assertThat(second.attempted()).isZero();
        assertThat(second.succeeded()).isZero();
        assertThat(second.skippedNotDue()).isEqualTo(2);

        // 3. Advance clock 20 minutes and hold the SQL Server app lock on another connection -> skippedBusy == true!
        clock.advance(Duration.ofMinutes(20));
        String lockKey = ScheduledIntegrationSyncWorker.SYNC_LOCK_PREFIX + tenant.slug();
        CountDownLatch lockHeld = new CountDownLatch(1);
        CountDownLatch releaseLock = new CountDownLatch(1);
        ExecutorService exec = Executors.newSingleThreadExecutor();
        try {
            Future<?> holder = exec.submit(() -> new AppLockService().withTransactionLock(ds, lockKey, 5, lockJdbc -> {
                lockHeld.countDown();
                try {
                    releaseLock.await(15, TimeUnit.SECONDS);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                }
                return null;
            }));
            assertThat(lockHeld.await(10, TimeUnit.SECONDS)).isTrue();

            SyncSweepSummary busy = TenantContext.runAs(tenant, () -> worker.runDistrictScheduledSync(ds));
            assertThat(busy).isEqualTo(SyncSweepSummary.NOT_RUN);
            assertThat(busy.skippedBusy()).isTrue();
            assertThat(busy.attempted()).isZero();

            releaseLock.countDown();
            holder.get(10, TimeUnit.SECONDS);
        } finally {
            releaseLock.countDown();
            exec.shutdownNow();
        }

        // 4. After lock releases, clever (every_15_min) runs while cepi (hourly) is still skippedNotDue!
        SyncSweepSummary afterRelease = TenantContext.runAs(tenant, () -> worker.runDistrictScheduledSync(ds));
        assertThat(afterRelease.skippedBusy()).isFalse();
        assertThat(afterRelease.attempted()).isEqualTo(1);
        assertThat(afterRelease.succeeded()).isEqualTo(1);
        assertThat(afterRelease.skippedNotDue()).isEqualTo(1);
    }

    @Test
    void workerConfigRegistersSchedulerTasksOnlyForWorkerRole() {
        String keyB64 = java.util.Base64.getEncoder()
                .encodeToString("0123456789abcdef0123456789abcdef".getBytes(StandardCharsets.US_ASCII));

        new ApplicationContextRunner()
                .withUserConfiguration(
                        StubInfra.class,
                        IntegrationDomainConfig.class,
                        IntegrationSyncWorkerConfig.class)
                .withPropertyValues(
                        "hydrogen.roles=web",
                        "hydrogen.auth.secret-key=" + keyB64)
                .run(ctx -> {
                    assertThat(ctx).hasNotFailed();
                    assertThat(ctx).doesNotHaveBean(ScheduledIntegrationSyncWorker.class);
                });

        new ApplicationContextRunner()
                .withUserConfiguration(
                        StubInfra.class,
                        IntegrationDomainConfig.class,
                        IntegrationSyncWorkerConfig.class)
                .withPropertyValues(
                        "hydrogen.roles=worker",
                        "hydrogen.auth.secret-key=" + keyB64,
                        "hydrogen.worker.integrations.sync-interval-minutes=10")
                .run(ctx -> {
                    assertThat(ctx).hasNotFailed();
                    assertThat(ctx).hasSingleBean(ScheduledIntegrationSyncWorker.class);
                    assertThat(ctx.getBean("integrationsSyncRunNowTask", OneTimeTask.class).getName())
                            .isEqualTo(IntegrationSyncWorkerConfig.RUN_NOW_TASK_NAME);
                    assertThat(ctx.getBean("integrationsScheduledSyncSweepTask", RecurringTask.class).getName())
                            .isEqualTo(IntegrationSyncWorkerConfig.SCHEDULED_SWEEP_TASK_NAME);
                });
    }

    @Configuration(proxyBeanMethods = false)
    static class StubInfra {
        @Bean
        TenantRegistry tenantRegistry() {
            return new TenantRegistry() {
                @Override public Optional<TenantDescriptor> findByHost(String h) { return Optional.empty(); }
                @Override public Optional<TenantDescriptor> findBySlug(String s) { return Optional.empty(); }
                @Override public List<TenantDescriptor> listActive() { return List.of(); }
            };
        }

        @Bean(destroyMethod = "close")
        TenantPoolManager tenantPoolManager() {
            return new TenantPoolManager(4, 2);
        }

        @Bean
        DistrictTaskRunner districtTaskRunner(TenantRegistry registry) {
            return new DistrictTaskRunner(registry);
        }
    }

    private static long insert(String sql, String table) {
        jdbc.sql(sql).update();
        return jdbc.sql("SELECT MAX(id) FROM dbo." + table).query(Long.class).single();
    }

    private static final class MutableClock extends Clock {
        private final AtomicReference<Instant> current;

        MutableClock(Instant initial) {
            this.current = new AtomicReference<>(initial);
        }

        void advance(Duration d) {
            current.updateAndGet(i -> i.plus(d));
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return current.get();
        }
    }
}
