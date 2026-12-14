package org.hydrogen.worker.reports;

import static org.assertj.core.api.Assertions.assertThat;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.github.kagkarlsson.scheduler.Scheduler;
import com.github.kagkarlsson.scheduler.task.helper.OneTimeTask;
import com.zaxxer.hikari.HikariDataSource;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import org.awaitility.Awaitility;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.migration.HydrogenMigrator;
import org.hydrogen.db.ops.OpsDataSourceProvider;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.db.tenancy.TenantRegistry;
import org.hydrogen.db.test.SharedSqlServer;
import org.hydrogen.domain.reports.BlockReport;
import org.hydrogen.domain.reports.BlockReportService;
import org.hydrogen.domain.reports.CountOnlyReportEmail;
import org.hydrogen.domain.reports.ReportBlock;
import org.hydrogen.domain.reports.ReportEmailSender;
import org.hydrogen.domain.reports.ScheduledReportEmailService;
import org.hydrogen.domain.roles.RoleRepository;
import org.hydrogen.domain.roles.RoleService;
import org.hydrogen.worker.DistrictTaskPayload;
import org.hydrogen.worker.DistrictTaskRunner;
import org.hydrogen.worker.WorkerSchedulerConfig;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.ResolvableType;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Real SQL Server tests for {@link ScheduledReportEmailWorker} and {@code db-scheduler}:
 * <ul>
 *   <li>Only loads when {@code hydrogen.roles} includes {@code worker};</li>
 *   <li>Evaluates due schedules across multiple districts via {@link DistrictTaskRunner} and dispatches
 *       strictly count-only summaries through a pluggable {@link ReportEmailSender};</li>
 *   <li>Blocks and deactivates any schedule whose underlying report SQL was tampered with to select PII;</li>
 *   <li>Logs zero PII (no recipient email addresses, no student names/IDs).</li>
 * </ul>
 */
class ScheduledReportEmailWorkerTest {

    private static String opsDb;
    private static String districtADb;
    private static String districtBDb;

    private static HikariDataSource opsDs;
    private static HikariDataSource dsA;
    private static HikariDataSource dsB;
    private static TenantDescriptor tenantA;
    private static TenantDescriptor tenantB;
    private static long adminA;
    private static long adminB;

    @BeforeAll
    static void migrateAndSeed() {
        opsDb = SharedSqlServer.createDatabase("m4_rep_worker_ops");
        districtADb = SharedSqlServer.createDatabase("m4_rep_worker_a");
        districtBDb = SharedSqlServer.createDatabase("m4_rep_worker_b");

        opsDs = pool(opsDb);
        dsA = pool(districtADb);
        dsB = pool(districtBDb);

        tenantA = descriptor("district-wa", districtADb);
        tenantB = descriptor("district-wb", districtBDb);

        HydrogenMigrator migrator = new HydrogenMigrator();
        migrator.migrateOps(opsDs);
        migrator.migrateDistrict(tenantA, dsA);
        migrator.migrateDistrict(tenantB, dsB);

        adminA = seedDistrict(dsA, "district-wa", "District WA", "confidential.admin.a@wa.test", 12);
        adminB = seedDistrict(dsB, "district-wb", "District WB", "confidential.admin.b@wb.test", 3);
    }

    @AfterAll
    static void cleanup() {
        if (dsA != null) {
            dsA.close();
        }
        if (dsB != null) {
            dsB.close();
        }
        if (opsDs != null) {
            opsDs.close();
        }
        SharedSqlServer.dropDatabaseQuietly(opsDb);
        SharedSqlServer.dropDatabaseQuietly(districtADb);
        SharedSqlServer.dropDatabaseQuietly(districtBDb);
    }

    @Test
    void theFallbackSenderUsedWithoutAMailTransportSaysItDeliversNothing() {
        ReportEmailSender fallback = new ScheduledReportEmailWorker.UnconfiguredEmailSender();
        assertThat(fallback.delivers()).isFalse();
        assertThat(((ReportEmailSender) email -> {}).delivers()).isTrue();
    }

    @Test
    void doesNotRegisterWithoutWorkerRole() {
        new ApplicationContextRunner()
                .withUserConfiguration(
                        WorkerSchedulerConfig.class,
                        RoleRepository.class,
                        RoleService.class,
                        BlockReportService.class,
                        ScheduledReportEmailService.class,
                        ScheduledReportEmailWorker.class,
                        TestInfrastructure.class)
                .withPropertyValues("hydrogen.roles=web")
                .run(ctx -> {
                    assertThat(ctx).doesNotHaveBean(ScheduledReportEmailWorker.class);
                    assertThat(ctx).doesNotHaveBean(Scheduler.class);
                });
    }

    @Test
    void dispatchesDueCountOnlySummariesViaDbSchedulerBlocksTamperedPiiAndLogsZeroPii() {
        Logger serviceLog = (Logger) LoggerFactory.getLogger(ScheduledReportEmailService.class);
        Logger workerLog = (Logger) LoggerFactory.getLogger(ScheduledReportEmailWorker.class);
        ListAppender<ILoggingEvent> logCapture = new ListAppender<>();
        logCapture.start();
        serviceLog.addAppender(logCapture);
        workerLog.addAppender(logCapture);

        try {
            RoleService roles = new RoleService(new RoleRepository());
            BlockReportService reportService = new BlockReportService(roles);
            ScheduledReportEmailService scheduleService = new ScheduledReportEmailService(reportService, roles);

            // District A: valid due count-only schedule + a tampered PII schedule that must be blocked & deactivated!
            BlockReport validA = reportService.createReport(
                    dsA,
                    adminA,
                    new BlockReportService.CreateReportRequest(
                            "WA Enrollment Count",
                            null,
                            List.of(new ReportBlock("m1", ReportBlock.Kind.METRIC, "Students",
                                    "SELECT COUNT(*) AS student_count FROM reporting.students_v")),
                            true));
            var schedA = scheduleService.createSchedule(
                    dsA,
                    adminA,
                    validA.id(),
                    new ScheduledReportEmailService.CreateScheduleRequest("0 * * * *", List.of("district_admin")));
            JdbcClient.create(dsA)
                    .sql("UPDATE dbo.report_schedules SET next_run_at = ? WHERE id = ?")
                    .params(Timestamp.from(Instant.now().minusSeconds(60)), schedA.id())
                    .update();

            // Insert a report & due schedule in District A, then tamper blocks_json directly in SQL to reference first_name!
            BlockReport tampered = reportService.createReport(
                    dsA,
                    adminA,
                    new BlockReportService.CreateReportRequest(
                            "Tamper Target",
                            null,
                            List.of(new ReportBlock("m1", ReportBlock.Kind.METRIC, "Safe Initially",
                                    "SELECT COUNT(*) AS n FROM reporting.students_v")),
                            false));
            var tamperedSched = scheduleService.createSchedule(
                    dsA,
                    adminA,
                    tampered.id(),
                    new ScheduledReportEmailService.CreateScheduleRequest("0 * * * *", List.of("district_admin")));
            JdbcClient.create(dsA)
                    .sql("""
                            UPDATE dbo.custom_reports
                            SET blocks_json = N'[{"id":"m1","kind":"table","title":"Tampered","sql":"SELECT first_name FROM reporting.students_v"}]'
                            WHERE id = ?;
                            UPDATE dbo.report_schedules
                            SET next_run_at = ?
                            WHERE id = ?;""")
                    .params(tampered.id(), Timestamp.from(Instant.now().minusSeconds(60)), tamperedSched.id())
                    .update();

            // District B: valid due count-only schedule.
            BlockReport validB = reportService.createReport(
                    dsB,
                    adminB,
                    new BlockReportService.CreateReportRequest(
                            "WB Enrollment Count",
                            null,
                            List.of(new ReportBlock("m1", ReportBlock.Kind.METRIC, "Students",
                                    "SELECT COUNT(*) AS student_count FROM reporting.students_v")),
                            true));
            var schedB = scheduleService.createSchedule(
                    dsB,
                    adminB,
                    validB.id(),
                    new ScheduledReportEmailService.CreateScheduleRequest("0 * * * *", List.of("district_admin")));
            JdbcClient.create(dsB)
                    .sql("UPDATE dbo.report_schedules SET next_run_at = ? WHERE id = ?")
                    .params(Timestamp.from(Instant.now().minusSeconds(60)), schedB.id())
                    .update();

            RecordingEmailSender sender = new RecordingEmailSender();

            new ApplicationContextRunner()
                    .withUserConfiguration(
                            WorkerSchedulerConfig.class,
                            RoleRepository.class,
                            RoleService.class,
                            BlockReportService.class,
                            ScheduledReportEmailService.class,
                            ScheduledReportEmailWorker.class,
                            TestInfrastructure.class)
                    .withBean(ReportEmailSender.class, () -> sender)
                    .withPropertyValues(
                            "hydrogen.roles=worker",
                            "hydrogen.worker.scheduler.polling-interval-ms=200",
                            "hydrogen.worker.report-schedules.interval=PT10M")
                    .run(ctx -> {
                        assertThat(ctx).hasSingleBean(ScheduledReportEmailWorker.class);
                        Scheduler scheduler = ctx.getBean(Scheduler.class);
                        @SuppressWarnings("unchecked")
                        OneTimeTask<DistrictTaskPayload> oneTime =
                                ctx.getBean("scheduledReportEmailOneTimeTask", OneTimeTask.class);

                        scheduler.schedule(
                                oneTime.instance(
                                        ScheduledReportEmailWorker.instanceId("district-wa", "run1"),
                                        ScheduledReportEmailWorker.payload("district-wa")),
                                Instant.now());
                        scheduler.schedule(
                                oneTime.instance(
                                        ScheduledReportEmailWorker.instanceId("district-wb", "run1"),
                                        ScheduledReportEmailWorker.payload("district-wb")),
                                Instant.now());

                        Awaitility.await()
                                .atMost(Duration.ofSeconds(15))
                                .until(() -> sender.sent.size() == 2);
                    });

            // District A (12 students) gets its real count; District B (3 students) is a small cell and gets none.
            // The tampered schedule was deactivated without sending!
            CountOnlyReportEmail emailA = sender.sent.stream()
                    .filter(e -> "district-wa".equals(e.districtSlug()))
                    .findFirst()
                    .orElseThrow();
            assertThat(emailA.blockSummaries().getFirst().rows()).containsExactly(Map.of("student_count", 12));

            CountOnlyReportEmail emailB = sender.sent.stream()
                    .filter(e -> "district-wb".equals(e.districtSlug()))
                    .findFirst()
                    .orElseThrow();
            assertThat(emailB.blockSummaries().getFirst().rows())
                    .containsExactly(Map.of("student_count", CountOnlyReportEmail.SUPPRESSED_CELL));

            Boolean tamperedStillActive = JdbcClient.create(dsA)
                    .sql("SELECT active FROM dbo.report_schedules WHERE id = ?")
                    .param(tamperedSched.id())
                    .query(Boolean.class)
                    .single();
            assertThat(tamperedStillActive).isFalse();

            // Zero PII in logs: no recipient email address and no student name/SIS ID ever logged!
            for (ILoggingEvent event : logCapture.list) {
                String formatted = event.getFormattedMessage();
                assertThat(formatted)
                        .doesNotContain("confidential.admin")
                        .doesNotContain("SecretFirstName")
                        .doesNotContain("WA-1");
            }
        } finally {
            serviceLog.detachAppender(logCapture);
            workerLog.detachAppender(logCapture);
        }
    }

    // ---- Helpers ----------------------------------------------------------------------------------------

    static final class RecordingEmailSender implements ReportEmailSender {
        final List<CountOnlyReportEmail> sent = new CopyOnWriteArrayList<>();

        @Override
        public void send(CountOnlyReportEmail email) {
            sent.add(email);
        }
    }

    @Configuration(proxyBeanMethods = false)
    static class TestInfrastructure {

        @Bean
        OpsDataSourceProvider opsDataSourceProvider() {
            return OpsDataSourceProvider.multi(opsDs);
        }

        @Bean(destroyMethod = "close")
        TenantPoolManager tenantPoolManager() {
            return new TenantPoolManager(8, 4);
        }

        @Bean
        TenantRegistry tenantRegistry() {
            List<TenantDescriptor> tenants = List.of(tenantA, tenantB);
            return new TenantRegistry() {
                @Override
                public Optional<TenantDescriptor> findByHost(String normalizedHost) {
                    return tenants.stream().filter(t -> t.hostnames().contains(normalizedHost)).findFirst();
                }

                @Override
                public Optional<TenantDescriptor> findBySlug(String slug) {
                    return tenants.stream().filter(t -> t.slug().equals(slug)).findFirst();
                }

                @Override
                public List<TenantDescriptor> listActive() {
                    return tenants;
                }
            };
        }
    }

    private static long seedDistrict(
            HikariDataSource ds, String slug, String name, String adminEmail, int studentCount) {
        JdbcClient jdbc = JdbcClient.create(ds);
        long distId = jdbc.sql("INSERT INTO dbo.districts (slug, name) VALUES (?, ?); SELECT CAST(SCOPE_IDENTITY() AS BIGINT)")
                .params(slug, name)
                .query(Long.class)
                .single();
        long schoolId = jdbc.sql("INSERT INTO dbo.schools (district_id, name) VALUES (?, N'Main High'); SELECT CAST(SCOPE_IDENTITY() AS BIGINT)")
                .param(distId)
                .query(Long.class)
                .single();
        long yearId = jdbc.sql("INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) VALUES (N'2026-27', '2026-08-25', '2027-06-12', 1); SELECT CAST(SCOPE_IDENTITY() AS BIGINT)")
                .query(Long.class)
                .single();
        long adminId = jdbc.sql("INSERT INTO dbo.users (email, display_name) VALUES (?, N'Admin'); SELECT CAST(SCOPE_IDENTITY() AS BIGINT)")
                .param(adminEmail)
                .query(Long.class)
                .single();
        jdbc.sql("INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id) SELECT ?, id, NULL FROM dbo.roles WHERE role_key = N'district_admin'")
                .param(adminId)
                .update();

        for (int i = 1; i <= studentCount; i++) {
            long studentId = jdbc.sql("""
                            INSERT INTO dbo.students (school_id, sis_id, first_name, last_name, grade_level, status)
                            VALUES (?, ?, N'SecretFirstName', N'Student', N'10', N'active');
                            SELECT CAST(SCOPE_IDENTITY() AS BIGINT)""")
                    .params(schoolId, slug.toUpperCase() + "-" + i)
                    .query(Long.class)
                    .single();
            jdbc.sql("""
                            INSERT INTO dbo.enrollments
                                (student_id, school_id, school_year_id, start_date, is_primary, enrollment_role, fte)
                            VALUES (?, ?, ?, '2026-09-01', 1, N'home', 1.00)""")
                    .params(studentId, schoolId, yearId)
                    .update();
        }
        return adminId;
    }

    private static HikariDataSource pool(String dbName) {
        HikariDataSource ds = new HikariDataSource();
        ds.setJdbcUrl(SharedSqlServer.jdbcUrl(dbName));
        ds.setUsername(SharedSqlServer.username());
        ds.setPassword(SharedSqlServer.password());
        ds.setMaximumPoolSize(4);
        return ds;
    }

    private static TenantDescriptor descriptor(String slug, String dbName) {
        return new TenantDescriptor(
                slug,
                "District " + slug,
                Set.of(slug + ".test"),
                SharedSqlServer.jdbcUrl(dbName),
                null,
                SharedSqlServer.username(),
                SharedSqlServer.password(),
                null,
                null,
                TenantDescriptor.STATUS_ACTIVE);
    }
}
