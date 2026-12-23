package org.hydrogen.worker.registrar;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.github.kagkarlsson.scheduler.Scheduler;
import com.zaxxer.hikari.HikariDataSource;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.awaitility.Awaitility;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.lock.AppLockService;
import org.hydrogen.db.migration.HydrogenMigrator;
import org.hydrogen.db.ops.OpsDataSourceProvider;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.db.tenancy.TenantRegistry;
import org.hydrogen.db.test.SharedSqlServer;
import org.hydrogen.domain.registrar.RegistrarAccessDeniedException;
import org.hydrogen.domain.registrar.RegistrarLifecycleModels.RolloverRunSummary;
import org.hydrogen.domain.registrar.RegistrarLifecycleService;
import org.hydrogen.domain.registrar.RolloverAsyncDispatcher;
import org.hydrogen.domain.registrar.RolloverAsyncDispatcher.RolloverJobStatus;
import org.hydrogen.domain.roles.StudentScopeService;
import org.hydrogen.worker.WorkerSchedulerConfig;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Live SQL Server + {@code db-scheduler} integration tests for asynchronous Year-End Rollover
 * execution and rollback ({@link RolloverWorkerConfig} &amp; {@link DbSchedulerRolloverDispatcher}):
 * <ul>
 *   <li>Only loads under {@code hydrogen.roles=worker};</li>
 *   <li>Enforces RBAC, school scope, and run status pre-validation before enqueueing;</li>
 *   <li>Ignores duplicate schedule requests idempotently and exposes queued job status;</li>
 *   <li>Executes and rolls back atomically with the right tenant bound via {@code DistrictTaskRunner},
 *       preserving {@code dbo.record_changes.actor_user_id} and emitting zero student PII in logs.</li>
 * </ul>
 */
class RolloverWorkerIntegrationTest {

    private static final String DISTRICT_A = "district-ra";
    private static final String DISTRICT_B = "district-rb";

    private static String opsDb;
    private static String districtADb;
    private static String districtBDb;

    private static HikariDataSource opsDs;
    private static HikariDataSource dsA;
    private static HikariDataSource dsB;
    private static TenantDescriptor tenantA;
    private static TenantDescriptor tenantB;

    private static long elemSchoolA;
    private static long middleSchoolA;
    private static long sourceYearA;
    private static long targetYearA;
    private static long registrarUserA;
    private static long teacherUserA;
    private static long studentFifthA;
    private static long studentTwelfthA;
    private static long studentB;
    private static long schoolB;

    @BeforeAll
    static void migrateAndSeed() {
        opsDb = SharedSqlServer.createDatabase("t105_rollover_ops");
        districtADb = SharedSqlServer.createDatabase("t105_rollover_a");
        districtBDb = SharedSqlServer.createDatabase("t105_rollover_b");

        opsDs = pool(opsDb);
        dsA = pool(districtADb);
        dsB = pool(districtBDb);

        tenantA = descriptor(DISTRICT_A, districtADb);
        tenantB = descriptor(DISTRICT_B, districtBDb);

        HydrogenMigrator migrator = new HydrogenMigrator();
        migrator.migrateOps(opsDs);
        migrator.migrateDistrict(tenantA, dsA);
        migrator.migrateDistrict(tenantB, dsB);

        // Seed District A with feeder rule (Elem Gr 05 -> Middle Gr 06), registrar & teacher users, and 2 students.
        JdbcClient jdbcA = JdbcClient.create(dsA);
        long distAId = insert(
                jdbcA,
                "INSERT INTO dbo.districts (slug, name, state_district_code) VALUES (N'district-ra', N'Rollover District A', N'82111')");
        elemSchoolA = insert(
                jdbcA,
                "INSERT INTO dbo.schools (district_id, name, state_school_code) VALUES ("
                        + distAId + ", N'North Elementary', N'01001')");
        middleSchoolA = insert(
                jdbcA,
                "INSERT INTO dbo.schools (district_id, name, state_school_code) VALUES ("
                        + distAId + ", N'North Middle', N'01002')");
        sourceYearA = insert(
                jdbcA,
                "INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) VALUES (N'2026-27', '2026-08-25', '2027-06-11', 1)");
        targetYearA = insert(
                jdbcA,
                "INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) VALUES (N'2027-28', '2027-08-24', '2028-06-10', 0)");

        registrarUserA = seedUser(jdbcA, "registrar.secret@ra.test", "Elena Registrar", "registrar", null);
        teacherUserA = seedUser(jdbcA, "teacher.secret@ra.test", "Devon Teacher", "teacher", elemSchoolA);

        studentFifthA = seedStudent(
                jdbcA, elemSchoolA, sourceYearA, "RA-PII-501", "SentinelFirstAlpha", "SentinelLastOmega", "05");
        studentTwelfthA = seedStudent(
                jdbcA, middleSchoolA, sourceYearA, "RA-PII-1201", "SentinelFirstBeta", "SentinelLastSigma", "12");

        RegistrarLifecycleService seedService = new RegistrarLifecycleService();
        seedService.saveFeederRule(dsA, registrarUserA, elemSchoolA, "05", middleSchoolA, "06");

        // Seed District B to verify tenant isolation (District B remains untouched when District A runs).
        JdbcClient jdbcB = JdbcClient.create(dsB);
        long distBId = insert(
                jdbcB,
                "INSERT INTO dbo.districts (slug, name, state_district_code) VALUES (N'district-rb', N'Rollover District B', N'82222')");
        schoolB = insert(
                jdbcB,
                "INSERT INTO dbo.schools (district_id, name, state_school_code) VALUES ("
                        + distBId + ", N'South Elementary', N'02001')");
        long sourceYearB = insert(
                jdbcB,
                "INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) VALUES (N'2026-27', '2026-08-25', '2027-06-11', 1)");
        studentB = seedStudent(jdbcB, schoolB, sourceYearB, "RB-501", "Jordan", "Isolated", "05");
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
        SharedSqlServer.dropDatabaseQuietly(districtADb);
        SharedSqlServer.dropDatabaseQuietly(districtBDb);
        SharedSqlServer.dropDatabaseQuietly(opsDb);
    }

    @Test
    void doesNotRegisterWithoutWorkerRole() {
        new ApplicationContextRunner()
                .withUserConfiguration(
                        WorkerSchedulerConfig.class,
                        RolloverWorkerConfig.class,
                        AppLockService.class,
                        StudentScopeService.class,
                        RegistrarLifecycleService.class,
                        TestInfrastructure.class)
                .withPropertyValues("hydrogen.roles=web")
                .run(ctx -> {
                    assertThat(ctx).hasNotFailed();
                    assertThat(ctx).doesNotHaveBean(RolloverAsyncDispatcher.class);
                    assertThat(ctx).doesNotHaveBean(Scheduler.class);
                });
    }

    @Test
    void duplicateScheduleIsIgnoredIdempotentlyAndPersistsUtf8JsonPayload() {
        RegistrarLifecycleService service = new RegistrarLifecycleService();
        RolloverRunSummary preview = service.createRolloverPreview(dsA, registrarUserA, sourceYearA, targetYearA);

        // Pre-validation enforces RBAC and expected status before enqueue.
        assertThatThrownBy(() -> service.validateRolloverActionAllowed(
                        dsA, teacherUserA, preview.id(), RolloverAsyncDispatcher.OPERATION_EXECUTE))
                .isInstanceOf(RegistrarAccessDeniedException.class);
        assertThatThrownBy(() -> service.validateRolloverActionAllowed(
                        dsA, registrarUserA, preview.id(), RolloverAsyncDispatcher.OPERATION_ROLLBACK))
                .isInstanceOf(IllegalStateException.class);
        assertThat(service.validateRolloverActionAllowed(
                        dsA, registrarUserA, preview.id(), RolloverAsyncDispatcher.OPERATION_EXECUTE).id())
                .isEqualTo(preview.id());

        Instant futureTime = Instant.now().plus(Duration.ofHours(1));
        String expectedInstanceId = RolloverWorkerConfig.executeInstanceId(DISTRICT_A, preview.id());

        try {
            new ApplicationContextRunner()
                    .withUserConfiguration(
                            WorkerSchedulerConfig.class,
                            RolloverWorkerConfig.class,
                            AppLockService.class,
                            StudentScopeService.class,
                            RegistrarLifecycleService.class,
                            TestInfrastructure.class)
                    .withBean(Clock.class, () -> Clock.fixed(futureTime, ZoneOffset.UTC))
                    .withPropertyValues(
                            "hydrogen.roles=worker",
                            "hydrogen.worker.scheduler.polling-interval-ms=600000")
                    .run(ctx -> {
                        assertThat(ctx).hasNotFailed();
                        RolloverAsyncDispatcher dispatcher = ctx.getBean(RolloverAsyncDispatcher.class);
                        assertThat(dispatcher.isAvailable()).isTrue();

                        assertThat(dispatcher.enqueueExecute(DISTRICT_A, preview.id(), registrarUserA)).isTrue();
                        assertThat(dispatcher.enqueueExecute(DISTRICT_A, preview.id(), registrarUserA)).isFalse();

                        Optional<RolloverJobStatus> pending = dispatcher.findPendingJob(DISTRICT_A, preview.id());
                        assertThat(pending).isPresent();
                        assertThat(pending.get().operation()).isEqualTo(RolloverAsyncDispatcher.OPERATION_EXECUTE);
                        assertThat(pending.get().state()).isEqualTo(RolloverAsyncDispatcher.STATE_QUEUED);
                        assertThat(pending.get().consecutiveFailures()).isZero();

                        byte[] taskData = JdbcClient.create(opsDs)
                                .sql("SELECT task_data FROM dbo.scheduled_tasks WHERE task_name = ? AND task_instance = ?")
                                .params(RolloverWorkerConfig.EXECUTE_TASK_NAME, expectedInstanceId)
                                .query((rs, n) -> rs.getBytes(1))
                                .single();
                        assertThat(taskData).isNotEmpty();
                        assertThat(taskData[0]).isEqualTo((byte) '{');
                        String jsonText = new String(taskData, StandardCharsets.UTF_8);
                        assertThat(jsonText)
                                .contains("\"districtSlug\":\"district-ra\"")
                                .contains("\\\"runId\\\":" + preview.id())
                                .contains("\\\"actorUserId\\\":" + registrarUserA);
                    });
        } finally {
            JdbcClient.create(opsDs)
                    .sql("DELETE FROM dbo.scheduled_tasks WHERE task_instance = ?")
                    .param(expectedInstanceId)
                    .update();
        }
    }

    @Test
    void asyncExecuteAndRollbackCompleteAtomicallyPreserveActorAuditAndLogZeroPii() {
        Logger serviceLog = (Logger) LoggerFactory.getLogger(RegistrarLifecycleService.class);
        Logger configLog = (Logger) LoggerFactory.getLogger(RolloverWorkerConfig.class);
        Logger dispatcherLog = (Logger) LoggerFactory.getLogger(DbSchedulerRolloverDispatcher.class);
        ListAppender<ILoggingEvent> logCapture = new ListAppender<>();
        logCapture.start();
        serviceLog.addAppender(logCapture);
        configLog.addAppender(logCapture);
        dispatcherLog.addAppender(logCapture);

        try {
            RegistrarLifecycleService service = new RegistrarLifecycleService();
            RolloverRunSummary preview = service.createRolloverPreview(dsA, registrarUserA, sourceYearA, targetYearA);
            long runId = preview.id();
            JdbcClient jdbcA = JdbcClient.create(dsA);
            JdbcClient jdbcB = JdbcClient.create(dsB);

            new ApplicationContextRunner()
                    .withUserConfiguration(
                            WorkerSchedulerConfig.class,
                            RolloverWorkerConfig.class,
                            AppLockService.class,
                            StudentScopeService.class,
                            RegistrarLifecycleService.class,
                            TestInfrastructure.class)
                    .withPropertyValues(
                            "hydrogen.roles=worker",
                            "hydrogen.worker.scheduler.polling-interval-ms=200",
                            "hydrogen.worker.scheduler.threads=4",
                            "hydrogen.registrar.rollover.lock-seconds=120")
                    .run(ctx -> {
                        assertThat(ctx).hasNotFailed();
                        RolloverAsyncDispatcher dispatcher = ctx.getBean(RolloverAsyncDispatcher.class);

                        // 1. Enqueue async execute and wait for atomic completion on District A.
                        assertThat(dispatcher.enqueueExecute(DISTRICT_A, runId, registrarUserA)).isTrue();

                        Awaitility.await().atMost(Duration.ofSeconds(20)).untilAsserted(() -> {
                            String status = jdbcA.sql("SELECT status FROM dbo.rollover_runs WHERE id = ?")
                                    .param(runId)
                                    .query(String.class)
                                    .single();
                            assertThat(status).isEqualTo("executed");
                            assertThat(dispatcher.findPendingJob(DISTRICT_A, runId)).isEmpty();
                        });

                        // Verify District A student updates & target enrollments.
                        assertThat(studentState(jdbcA, studentFifthA)).isEqualTo(middleSchoolA + "|06|active");
                        assertThat(studentState(jdbcA, studentTwelfthA)).isEqualTo(middleSchoolA + "|12|graduated");
                        long targetOpen = jdbcA.sql("""
                                SELECT COUNT(*)
                                FROM dbo.enrollments
                                WHERE school_year_id = ? AND status = N'active' AND end_date IS NULL
                                """)
                                .param(targetYearA)
                                .query(Long.class)
                                .single();
                        assertThat(targetOpen).isEqualTo(1L);

                        // Verify District B was never touched.
                        assertThat(studentState(jdbcB, studentB)).isEqualTo(schoolB + "|05|active");

                        // Verify dbo.record_changes preserved actor_user_id for execute.
                        Long execActor = jdbcA.sql("""
                                SELECT TOP (1) actor_user_id
                                FROM dbo.record_changes
                                WHERE table_name = N'rollover_runs'
                                  AND record_id = ?
                                  AND column_name = N'status'
                                  AND new_value = N'executed'
                                ORDER BY id DESC
                                """)
                                .param(runId)
                                .query(Long.class)
                                .single();
                        assertThat(execActor).isEqualTo(registrarUserA);

                        // 2. Enqueue async rollback and wait for exact atomic restoration.
                        assertThat(dispatcher.enqueueRollback(DISTRICT_A, runId, registrarUserA)).isTrue();

                        Awaitility.await().atMost(Duration.ofSeconds(20)).untilAsserted(() -> {
                            String status = jdbcA.sql("SELECT status FROM dbo.rollover_runs WHERE id = ?")
                                    .param(runId)
                                    .query(String.class)
                                    .single();
                            assertThat(status).isEqualTo("rolled_back");
                            assertThat(dispatcher.findPendingJob(DISTRICT_A, runId)).isEmpty();
                        });

                        assertThat(studentState(jdbcA, studentFifthA)).isEqualTo(elemSchoolA + "|05|active");
                        assertThat(studentState(jdbcA, studentTwelfthA)).isEqualTo(middleSchoolA + "|12|active");
                        long cancelledTarget = jdbcA.sql("""
                                SELECT COUNT(*)
                                FROM dbo.enrollments
                                WHERE school_year_id = ? AND status = N'cancelled' AND end_date IS NOT NULL
                                """)
                                .param(targetYearA)
                                .query(Long.class)
                                .single();
                        assertThat(cancelledTarget).isEqualTo(1L);

                        // Verify dbo.record_changes preserved actor_user_id for rollback.
                        Long rollbackActor = jdbcA.sql("""
                                SELECT TOP (1) actor_user_id
                                FROM dbo.record_changes
                                WHERE table_name = N'rollover_runs'
                                  AND record_id = ?
                                  AND column_name = N'status'
                                  AND new_value = N'rolled_back'
                                ORDER BY id DESC
                                """)
                                .param(runId)
                                .query(Long.class)
                                .single();
                        assertThat(rollbackActor).isEqualTo(registrarUserA);
                    });

            // 3. Zero PII in logs (no student names, SIS IDs, or user emails).
            assertThat(logCapture.list).isNotEmpty();
            for (ILoggingEvent event : logCapture.list) {
                String formatted = event.getFormattedMessage();
                assertThat(formatted)
                        .doesNotContain("SentinelFirstAlpha")
                        .doesNotContain("SentinelLastOmega")
                        .doesNotContain("SentinelFirstBeta")
                        .doesNotContain("SentinelLastSigma")
                        .doesNotContain("RA-PII-501")
                        .doesNotContain("RA-PII-1201")
                        .doesNotContain("registrar.secret@ra.test");
            }
        } finally {
            serviceLog.detachAppender(logCapture);
            configLog.detachAppender(logCapture);
            dispatcherLog.detachAppender(logCapture);
        }
    }

    // ---- Test Infrastructure & Helpers ------------------------------------------------------------------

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
                    return tenants.stream()
                            .filter(t -> t.hostnames().contains(normalizedHost))
                            .findFirst();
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

    private static String studentState(JdbcClient jdbc, long studentId) {
        return jdbc.sql("SELECT school_id, grade_level, status FROM dbo.students WHERE id = ?")
                .param(studentId)
                .query((rs, n) -> rs.getLong("school_id") + "|" + rs.getString("grade_level") + "|" + rs.getString("status"))
                .single();
    }

    private static long seedUser(JdbcClient jdbc, String email, String displayName, String roleKey, Long schoolId) {
        long userId = jdbc.sql(
                        "INSERT INTO dbo.users (email, display_name) VALUES (?, ?); SELECT CAST(SCOPE_IDENTITY() AS BIGINT)")
                .params(email, displayName)
                .query(Long.class)
                .single();
        if (schoolId == null) {
            jdbc.sql("INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id) SELECT ?, id, NULL FROM dbo.roles WHERE role_key = ?")
                    .params(userId, roleKey)
                    .update();
        } else {
            jdbc.sql("INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id) SELECT ?, id, ? FROM dbo.roles WHERE role_key = ?")
                    .params(userId, schoolId, roleKey)
                    .update();
        }
        return userId;
    }

    private static long seedStudent(
            JdbcClient jdbc,
            long schoolId,
            long yearId,
            String sisId,
            String firstName,
            String lastName,
            String gradeLevel) {
        long studentId = jdbc.sql("""
                        INSERT INTO dbo.students (school_id, sis_id, first_name, last_name, grade_level, status)
                        VALUES (?, ?, ?, ?, ?, N'active');
                        SELECT CAST(SCOPE_IDENTITY() AS BIGINT)""")
                .params(schoolId, sisId, firstName, lastName, gradeLevel)
                .query(Long.class)
                .single();
        jdbc.sql("""
                        INSERT INTO dbo.enrollments
                            (student_id, school_id, school_year_id, grade_level, start_date, end_date, status, is_primary, enrollment_role, fte)
                        VALUES (?, ?, ?, ?, '2026-08-25', NULL, N'active', 1, N'home', 1.00)""")
                .params(studentId, schoolId, yearId, gradeLevel)
                .update();
        return studentId;
    }

    private static long insert(JdbcClient jdbc, String sql) {
        return jdbc.sql(sql + "; SELECT CAST(SCOPE_IDENTITY() AS BIGINT)")
                .query(Long.class)
                .single();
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
