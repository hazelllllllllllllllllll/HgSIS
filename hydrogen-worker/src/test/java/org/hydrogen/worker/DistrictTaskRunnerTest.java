package org.hydrogen.worker;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.github.kagkarlsson.scheduler.Scheduler;
import com.github.kagkarlsson.scheduler.exceptions.SerializationException;
import com.github.kagkarlsson.scheduler.task.helper.OneTimeTask;
import com.zaxxer.hikari.HikariDataSource;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;
import org.awaitility.Awaitility;
import org.hydrogen.core.tenant.TenantContext;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.migration.HydrogenMigrator;
import org.hydrogen.db.ops.OpsDataSourceProvider;
import org.hydrogen.db.tenancy.TenantRegistry;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.ResolvableType;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mssqlserver.MSSQLServerContainer;

/**
 * Runs db-scheduler against a real SQL Server 2022 container: the ops migration creates the tables, task
 * data is stored as UTF-8 JSON, and each execution runs with the payload's district bound.
 */
@Testcontainers
class DistrictTaskRunnerTest {

    private static final String OPS_DB = "hydrogen_ops";
    private static final String TASK = "district-ping";

    private static final TenantDescriptor DISTRICT_A = district("district-a");
    private static final TenantDescriptor DISTRICT_B = district("district-b");

    @Container
    static final MSSQLServerContainer SQL_SERVER =
            new MSSQLServerContainer("mcr.microsoft.com/mssql/server:2022-latest");

    private static HikariDataSource opsDataSource;

    /** Which district each task execution saw bound, keyed by the payload's own districtSlug + key. */
    private static final Map<String, String> BOUND_DURING_RUN = new ConcurrentHashMap<>();

    @BeforeAll
    static void migrateOpsDatabase() throws SQLException {
        try (Connection connection = DriverManager.getConnection(
                        SQL_SERVER.getJdbcUrl(), SQL_SERVER.getUsername(), SQL_SERVER.getPassword());
                Statement statement = connection.createStatement()) {
            statement.execute("CREATE DATABASE " + OPS_DB);
        }
        opsDataSource = new HikariDataSource();
        opsDataSource.setJdbcUrl("jdbc:sqlserver://" + SQL_SERVER.getHost() + ":" + SQL_SERVER.getMappedPort(1433)
                + ";databaseName=" + OPS_DB + ";encrypt=true;trustServerCertificate=true");
        opsDataSource.setUsername(SQL_SERVER.getUsername());
        opsDataSource.setPassword(SQL_SERVER.getPassword());
        opsDataSource.setMaximumPoolSize(8);
        new HydrogenMigrator().migrateOps(opsDataSource);
    }

    @AfterAll
    static void closePool() {
        opsDataSource.close();
    }

    // ---- the serializer and the payload ------------------------------------------------------

    @Test
    void payloadIsStoredAsUtf8JsonNeverJavaSerialization() {
        JsonTaskSerializer serializer = new JsonTaskSerializer();
        DistrictTaskPayload payload = new DistrictTaskPayload("district-a", "{\"note\":\"Zoë ☃\"}");

        byte[] bytes = serializer.serialize(payload);

        assertThat(bytes[0]).isEqualTo((byte) '{');
        assertThat(bytes[0] & 0xFF).isNotEqualTo(0xAC);
        assertThat(bytes.length > 1 && (bytes[0] & 0xFF) == 0xAC && (bytes[1] & 0xFF) == 0xED).isFalse();
        String text = new String(bytes, StandardCharsets.UTF_8);
        assertThat(text).contains("\"districtSlug\":\"district-a\"");
        assertThat(text).contains("Zoë ☃");
    }

    @Test
    void payloadRoundTripsThroughTheSerializer() {
        JsonTaskSerializer serializer = new JsonTaskSerializer();
        DistrictTaskPayload payload = new DistrictTaskPayload("district-b", "{\"studentId\":42}");

        DistrictTaskPayload back =
                serializer.deserialize(DistrictTaskPayload.class, serializer.serialize(payload));

        assertThat(back).isEqualTo(payload);
    }

    @Test
    void aMissingDataJsonBecomesAnEmptyJsonObject() {
        assertThat(new DistrictTaskPayload("district-a", null).dataJson()).isEqualTo("{}");
    }

    @Test
    void blankDistrictSlugIsRejected() {
        assertThatThrownBy(() -> new DistrictTaskPayload("  ", "{}")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new DistrictTaskPayload("", "{}")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new DistrictTaskPayload(null, "{}")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void blankDistrictSlugIsAlsoRejectedWhenReadingStoredJson() {
        byte[] stored = "{\"districtSlug\":\" \",\"dataJson\":\"{}\"}".getBytes(StandardCharsets.UTF_8);

        assertThatThrownBy(() -> new JsonTaskSerializer().deserialize(DistrictTaskPayload.class, stored))
                .isInstanceOf(SerializationException.class)
                .hasRootCauseInstanceOf(IllegalArgumentException.class);
    }

    // ---- binding the district around a task --------------------------------------------------

    @Test
    void runnerBindsThePayloadsDistrictWhileTheHandlerRuns() throws Exception {
        DistrictTaskRunner runner = new DistrictTaskRunner(new FixedRegistry(List.of(DISTRICT_A, DISTRICT_B)));
        AtomicReference<String> seen = new AtomicReference<>();

        runner.run(new DistrictTaskPayload("district-b", "{}"),
                payload -> seen.set(TenantContext.requireCurrent().slug()));

        assertThat(seen.get()).isEqualTo("district-b");
        assertThat(TenantContext.current()).isEmpty();
    }

    @Test
    void runnerFailsAnUnknownOrSuspendedDistrictInsteadOfRunningUnbound() {
        TenantDescriptor suspended = new TenantDescriptor("district-s", "S", Set.of(), "jdbc:sqlserver://x", null,
                null, null, null, null, TenantDescriptor.STATUS_SUSPENDED);
        DistrictTaskRunner runner = new DistrictTaskRunner(new FixedRegistry(List.of(DISTRICT_A, suspended)));
        AtomicReference<String> ran = new AtomicReference<>();

        for (String slug : List.of("district-nope", "district-s")) {
            assertThatThrownBy(() -> runner.run(new DistrictTaskPayload(slug, "{}"), p -> ran.set("ran")))
                    .isInstanceOf(DistrictTaskRunner.UnknownDistrictException.class)
                    .hasMessageContaining(slug);
        }
        assertThat(ran.get()).isNull();
    }

    @Test
    void runnerReportsACheckedExceptionFromTheHandlerAsAnUnchecked() {
        DistrictTaskRunner runner = new DistrictTaskRunner(new FixedRegistry(List.of(DISTRICT_A)));

        assertThatThrownBy(() -> runner.runUnchecked(new DistrictTaskPayload("district-a", "{}"), p -> {
                    throw new java.io.IOException("disk is gone");
                }))
                .isInstanceOf(DistrictTaskRunner.DistrictTaskFailedException.class)
                .hasCauseInstanceOf(java.io.IOException.class);
    }

    @Test
    void instanceIdsStartWithTheDistrictSlugSoAnExitCanPurgeThem() {
        assertThat(DistrictTaskRunner.instanceId("district-a", "roster-sync-1")).isEqualTo("district-a:roster-sync-1");
    }

    // ---- db-scheduler on SQL Server ------------------------------------------------------------

    @Test
    void schedulerStoresJsonInSqlServerAndRunsEachTaskWithItsOwnDistrictBound() throws Exception {
        contextRunner("worker").run(context -> {
            Scheduler scheduler = context.getBean(Scheduler.class);
            @SuppressWarnings("unchecked")
            OneTimeTask<DistrictTaskPayload> task = (OneTimeTask<DistrictTaskPayload>) context.getBeanProvider(
                            ResolvableType.forClassWithGenerics(OneTimeTask.class, DistrictTaskPayload.class))
                    .getObject();

            // 1. A task for later is stored as UTF-8 JSON in dbo.scheduled_tasks.task_data.
            String laterId = DistrictTaskRunner.instanceId("district-a", "stored-" + System.nanoTime());
            scheduler.schedule(task.instance(laterId, new DistrictTaskPayload("district-a", "{\"k\":1}")),
                    Instant.now().plus(Duration.ofHours(1)));
            byte[] stored = taskData(laterId);
            assertThat(stored).isNotEmpty();
            assertThat(stored[0]).isEqualTo((byte) '{');
            assertThat(new String(stored, StandardCharsets.UTF_8)).contains("\"districtSlug\":\"district-a\"");

            // 2. Tasks due now run on a scheduler thread with the payload's district bound.
            String aId = DistrictTaskRunner.instanceId("district-a", "now-" + System.nanoTime());
            String bId = DistrictTaskRunner.instanceId("district-b", "now-" + System.nanoTime());
            scheduler.schedule(task.instance(aId, new DistrictTaskPayload("district-a", "{}")), Instant.now());
            scheduler.schedule(task.instance(bId, new DistrictTaskPayload("district-b", "{}")), Instant.now());

            Awaitility.await().atMost(Duration.ofSeconds(30)).untilAsserted(() -> {
                assertThat(BOUND_DURING_RUN).containsEntry("district-a", "district-a");
                assertThat(BOUND_DURING_RUN).containsEntry("district-b", "district-b");
            });
            // A finished one-time task deletes its row.
            Awaitility.await().atMost(Duration.ofSeconds(30)).untilAsserted(() -> {
                assertThat(taskRowExists(aId)).isFalse();
                assertThat(taskRowExists(bId)).isFalse();
            });
        });
    }

    @Test
    void noSchedulerStartsInAProcessWithoutTheWorkerRole() {
        new ApplicationContextRunner()
                .withUserConfiguration(WorkerSchedulerConfig.class, InfrastructureBeans.class)
                .withPropertyValues("hydrogen.roles=web")
                .run(context -> assertThat(context)
                        .doesNotHaveBean(Scheduler.class)
                        .doesNotHaveBean(DistrictTaskRunner.class));
    }

    // ---- helpers -------------------------------------------------------------------------------

    private ApplicationContextRunner contextRunner(String roles) {
        return new ApplicationContextRunner()
                .withUserConfiguration(WorkerSchedulerConfig.class, InfrastructureBeans.class, TaskBeans.class)
                .withPropertyValues(
                        "hydrogen.roles=" + roles,
                        "hydrogen.worker.scheduler.polling-interval-ms=200",
                        "hydrogen.worker.scheduler.threads=4");
    }

    @Configuration(proxyBeanMethods = false)
    static class InfrastructureBeans {

        @Bean
        OpsDataSourceProvider opsDataSourceProvider() {
            return OpsDataSourceProvider.multi(opsDataSource);
        }

        @Bean
        TenantRegistry tenantRegistry() {
            return new FixedRegistry(List.of(DISTRICT_A, DISTRICT_B));
        }
    }

    @Configuration(proxyBeanMethods = false)
    static class TaskBeans {

        @Bean
        OneTimeTask<DistrictTaskPayload> districtPing(DistrictTaskRunner runner) {
            return runner.oneTimeTask(TASK, payload ->
                    BOUND_DURING_RUN.put(payload.districtSlug(), TenantContext.requireCurrent().slug()));
        }
    }

    private static byte[] taskData(String instanceId) throws SQLException {
        try (Connection connection = opsDataSource.getConnection();
                PreparedStatement statement = connection.prepareStatement(
                        "SELECT task_data FROM dbo.scheduled_tasks WHERE task_name = ? AND task_instance = ?")) {
            statement.setString(1, TASK);
            statement.setString(2, instanceId);
            try (ResultSet row = statement.executeQuery()) {
                assertThat(row.next()).as("row for " + instanceId).isTrue();
                return row.getBytes(1);
            }
        }
    }

    private static boolean taskRowExists(String instanceId) throws SQLException {
        try (Connection connection = opsDataSource.getConnection();
                PreparedStatement statement = connection.prepareStatement(
                        "SELECT COUNT(*) FROM dbo.scheduled_tasks WHERE task_instance = ?")) {
            statement.setString(1, instanceId);
            try (ResultSet row = statement.executeQuery()) {
                row.next();
                return row.getInt(1) > 0;
            }
        }
    }

    private static TenantDescriptor district(String slug) {
        return new TenantDescriptor(slug, "District " + slug, Set.of(slug + ".test"), "jdbc:sqlserver://unused",
                null, null, null, null, null, TenantDescriptor.STATUS_ACTIVE);
    }

    private record FixedRegistry(List<TenantDescriptor> tenants) implements TenantRegistry {

        @Override
        public Optional<TenantDescriptor> findByHost(String normalizedHost) {
            return tenants.stream().filter(t -> t.hostnames().contains(normalizedHost)).findFirst();
        }

        @Override
        public Optional<TenantDescriptor> findBySlug(String slug) {
            return tenants.stream().filter(t -> t.isActive() && t.slug().equals(slug)).findFirst();
        }

        @Override
        public List<TenantDescriptor> listActive() {
            return tenants.stream().filter(TenantDescriptor::isActive).toList();
        }
    }
}
