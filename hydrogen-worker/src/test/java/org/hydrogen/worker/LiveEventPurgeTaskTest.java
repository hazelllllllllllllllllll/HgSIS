package org.hydrogen.worker;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.zaxxer.hikari.HikariDataSource;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import org.awaitility.Awaitility;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.migration.HydrogenMigrator;
import org.hydrogen.db.ops.OpsDataSourceProvider;
import org.hydrogen.db.tenancy.TenantRegistry;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mssqlserver.MSSQLServerContainer;

/**
 * The live-event purge on a real SQL Server 2022: rows older than the retention go, newer rows stay, and on
 * a worker the scheduler runs the purge by itself on its interval.
 */
@Testcontainers
class LiveEventPurgeTaskTest {

    private static final String OPS_DB = "hydrogen_ops";

    @Container
    static final MSSQLServerContainer SQL_SERVER =
            new MSSQLServerContainer("mcr.microsoft.com/mssql/server:2022-latest");

    private static HikariDataSource opsDataSource;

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
        opsDataSource.setMaximumPoolSize(4);
        new HydrogenMigrator().migrateOps(opsDataSource);
    }

    @AfterAll
    static void closePool() {
        opsDataSource.close();
    }

    @BeforeEach
    void emptyTheTable() throws SQLException {
        execute("DELETE FROM dbo.live_events");
    }

    @Test
    void purgeDeletesOnlyRowsOlderThanTheDefaultTenMinutes() throws SQLException {
        insertEventAgedSeconds("old-1", 15 * 60);
        insertEventAgedSeconds("old-2", 11 * 60);
        insertEventAgedSeconds("fresh-1", 9 * 60);
        insertEventAgedSeconds("fresh-2", 0);

        LiveEventPurgeTask purge = new LiveEventPurgeTask(OpsDataSourceProvider.multi(opsDataSource));
        assertThat(purge.retention()).isEqualTo(Duration.ofMinutes(10));

        assertThat(purge.purgeExpired()).isEqualTo(2);
        assertThat(remainingEventNames()).containsExactlyInAnyOrder("fresh-1", "fresh-2");
        assertThat(purge.purgeExpired()).as("nothing left to purge").isZero();
    }

    @Test
    void retentionIsConfigurable() throws SQLException {
        insertEventAgedSeconds("two-minutes", 120);
        insertEventAgedSeconds("thirty-seconds", 30);

        LiveEventPurgeTask purge =
                new LiveEventPurgeTask(OpsDataSourceProvider.multi(opsDataSource), Duration.ofMinutes(1), 1000);

        assertThat(purge.purgeExpired()).isEqualTo(1);
        assertThat(remainingEventNames()).containsExactly("thirty-seconds");
    }

    @Test
    void largePurgesRunInBatchesUntilEverythingExpiredIsGone() throws SQLException {
        execute("INSERT INTO dbo.live_events (district_slug, channel_key, event_name, payload_html, created_at) "
                + "SELECT TOP (25) N'district-a', N'district-a:roster', N'old', N'<p>x</p>', "
                + "DATEADD(MINUTE, -30, SYSDATETIMEOFFSET()) FROM sys.all_objects");
        insertEventAgedSeconds("fresh", 0);

        LiveEventPurgeTask purge =
                new LiveEventPurgeTask(OpsDataSourceProvider.multi(opsDataSource), Duration.ofMinutes(10), 10);

        assertThat(purge.purgeExpired()).isEqualTo(25);
        assertThat(remainingEventNames()).containsExactly("fresh");
    }

    @Test
    void retentionAndBatchSizeMustBePositive() {
        OpsDataSourceProvider ops = OpsDataSourceProvider.multi(opsDataSource);
        assertThatThrownBy(() -> new LiveEventPurgeTask(ops, Duration.ZERO, 10))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new LiveEventPurgeTask(ops, Duration.ofMinutes(1), 0))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void onAWorkerTheSchedulerRunsThePurgeByItself() throws SQLException {
        insertEventAgedSeconds("stale", 20 * 60);
        insertEventAgedSeconds("live", 0);

        new ApplicationContextRunner()
                .withUserConfiguration(WorkerSchedulerConfig.class, InfrastructureBeans.class)
                .withPropertyValues(
                        "hydrogen.roles=worker",
                        "hydrogen.worker.scheduler.polling-interval-ms=200",
                        "hydrogen.worker.live-events.purge-interval=PT1S",
                        "hydrogen.worker.live-events.retention=PT10M")
                .run(context -> {
                    assertThat(context).hasSingleBean(LiveEventPurgeTask.class);
                    Awaitility.await().atMost(Duration.ofSeconds(30)).untilAsserted(() ->
                            assertThat(remainingEventNames()).containsExactly("live"));
                    // A recurring task keeps its one row in the schedule.
                    assertThat(count("SELECT COUNT(*) FROM dbo.scheduled_tasks WHERE task_name = N'"
                            + LiveEventPurgeTask.TASK_NAME + "'")).isEqualTo(1);
                });
    }

    @Test
    void noPurgeIsScheduledInAProcessWithoutTheWorkerRole() {
        new ApplicationContextRunner()
                .withUserConfiguration(WorkerSchedulerConfig.class, InfrastructureBeans.class)
                .withPropertyValues("hydrogen.roles=web")
                .run(context -> assertThat(context).doesNotHaveBean(LiveEventPurgeTask.class));
    }

    // ---- helpers -------------------------------------------------------------------------------

    @Configuration(proxyBeanMethods = false)
    static class InfrastructureBeans {

        @Bean
        OpsDataSourceProvider opsDataSourceProvider() {
            return OpsDataSourceProvider.multi(opsDataSource);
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

    private static void insertEventAgedSeconds(String name, int ageSeconds) throws SQLException {
        execute("INSERT INTO dbo.live_events (district_slug, channel_key, event_name, payload_html, created_at) "
                + "VALUES (N'district-a', N'district-a:roster', N'" + name + "', N'<p>x</p>', "
                + "DATEADD(SECOND, -" + ageSeconds + ", SYSDATETIMEOFFSET()))");
    }

    private static List<String> remainingEventNames() throws SQLException {
        try (Connection connection = opsDataSource.getConnection();
                Statement statement = connection.createStatement();
                ResultSet rows = statement.executeQuery("SELECT event_name FROM dbo.live_events ORDER BY id")) {
            List<String> names = new java.util.ArrayList<>();
            while (rows.next()) {
                names.add(rows.getString(1));
            }
            return names;
        }
    }

    private static int count(String sql) throws SQLException {
        try (Connection connection = opsDataSource.getConnection();
                Statement statement = connection.createStatement();
                ResultSet rows = statement.executeQuery(sql)) {
            rows.next();
            return rows.getInt(1);
        }
    }

    private static void execute(String sql) throws SQLException {
        try (Connection connection = opsDataSource.getConnection();
                Statement statement = connection.createStatement()) {
            statement.execute(sql);
        }
    }
}
