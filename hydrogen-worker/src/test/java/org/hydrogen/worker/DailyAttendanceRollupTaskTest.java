package org.hydrogen.worker;

import static org.assertj.core.api.Assertions.assertThat;

import com.github.kagkarlsson.scheduler.Scheduler;
import com.github.kagkarlsson.scheduler.task.helper.OneTimeTask;
import com.github.kagkarlsson.scheduler.task.helper.RecurringTask;
import com.zaxxer.hikari.HikariDataSource;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.awaitility.Awaitility;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.migration.HydrogenMigrator;
import org.hydrogen.db.ops.OpsDataSourceProvider;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.db.tenancy.TenantRegistry;
import org.hydrogen.domain.attendance.AttendanceDomainConfig;
import org.hydrogen.domain.attendance.DailyAttendanceRollupService;
import org.hydrogen.domain.roles.StudentScopeService;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.ResolvableType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.testcontainers.mssqlserver.MSSQLServerContainer;

/**
 * Verifies {@link DailyAttendanceRollupTask} on real SQL Server 2022:
 * <ul>
 *   <li>Only loads when {@code hydrogen.roles} includes {@code worker};</li>
 *   <li>Serializes its {@link DistrictTaskPayload} as UTF-8 JSON in {@code dbo.scheduled_tasks};</li>
 *   <li>Binds the district via {@link DistrictTaskRunner} and reconciles cross-campus daily rollups.</li>
 * </ul>
 */
class DailyAttendanceRollupTaskTest {

    /** Unique per run: the shared container outlives the run; both are dropped in {@link #closePools()}. */
    private static final String RUN = String.format("%08x", new java.security.SecureRandom().nextInt());
    private static final String OPS_DB = "rollup_ops_" + RUN;
    private static final String DISTRICT_DB = "rollup_district_a_" + RUN;
    private static final LocalDate TARGET_DATE = LocalDate.of(2026, 9, 14);

    /**
     * The same definition as main's {@code SharedSqlServer} fixture: with reuse enabled every module and build shares
     * one warm container. Started here, never stopped (no {@code @Container}, which would stop it after the class).
     */
    static final MSSQLServerContainer SQL_SERVER =
            new MSSQLServerContainer("mcr.microsoft.com/mssql/server:2022-latest").acceptLicense().withReuse(true);

    static {
        SQL_SERVER.start();
    }

    private static HikariDataSource opsDs;
    private static HikariDataSource districtDs;
    private static TenantDescriptor districtA;
    private static long studentId;
    private static long homeSchoolId;

    @BeforeAll
    static void migrateDatabasesAndSeed() throws SQLException {
        for (String db : List.of(OPS_DB, DISTRICT_DB)) {
            try (Connection c = DriverManager.getConnection(
                            SQL_SERVER.getJdbcUrl(), SQL_SERVER.getUsername(), SQL_SERVER.getPassword());
                    Statement st = c.createStatement()) {
                st.execute("CREATE DATABASE " + db);
            }
        }
        opsDs = pool(OPS_DB);
        districtDs = pool(DISTRICT_DB);
        districtA = new TenantDescriptor(
                "district-a", "District A", Set.of("district-a.test"),
                jdbcUrl(DISTRICT_DB), null, SQL_SERVER.getUsername(), SQL_SERVER.getPassword(),
                null, null, TenantDescriptor.STATUS_ACTIVE);

        HydrogenMigrator migrator = new HydrogenMigrator();
        migrator.migrateOps(opsDs);
        migrator.migrateDistrict(districtA, districtDs);

        JdbcClient jdbc = JdbcClient.create(districtDs);
        long distId = insert(jdbc, "INSERT INTO dbo.districts (slug, name) VALUES (N'district-a', N'District A')");
        homeSchoolId = insert(jdbc, "INSERT INTO dbo.schools (district_id, name) VALUES (" + distId + ", N'Canton High')");
        long hostSchoolId = insert(jdbc, "INSERT INTO dbo.schools (district_id, name, entity_type) VALUES ("
                + distId + ", N'Ford Career Center', N'unique_education_provider')");
        long yearId = insert(jdbc, "INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) "
                + "VALUES (N'2026-27', '2026-08-25', '2027-06-12', 1)");
        long bellHome = insert(jdbc, "INSERT INTO dbo.bell_schedules (school_id, school_year_id, name, is_default) "
                + "VALUES (" + homeSchoolId + ", " + yearId + ", N'Home Regular', 1)");
        long bellHost = insert(jdbc, "INSERT INTO dbo.bell_schedules (school_id, school_year_id, name, is_default) "
                + "VALUES (" + hostSchoolId + ", " + yearId + ", N'CTE Block', 1)");
        long p1 = insert(jdbc, "INSERT INTO dbo.bell_periods (bell_schedule_id, period_number, code, name, starts_at, ends_at, instructional_minutes, is_attendance_period, sort_order) "
                + "VALUES (" + bellHome + ", 1, N'P1', N'Period 1', '08:00:00', '08:50:00', 50, 1, 10)");
        long pCte = insert(jdbc, "INSERT INTO dbo.bell_periods (bell_schedule_id, period_number, code, name, starts_at, ends_at, instructional_minutes, is_attendance_period, sort_order) "
                + "VALUES (" + bellHost + ", 2, N'CTE', N'CTE Block', '12:00:00', '14:30:00', 150, 1, 20)");
        long c1 = insert(jdbc, "INSERT INTO dbo.courses (district_id, school_id, course_code, title) VALUES ("
                + distId + ", " + homeSchoolId + ", N'ENG1', N'English 1')");
        long c2 = insert(jdbc, "INSERT INTO dbo.courses (district_id, school_id, course_code, title) VALUES ("
                + distId + ", " + homeSchoolId + ", N'AUTO1', N'Auto Tech')");
        long secHome = insert(jdbc, "INSERT INTO dbo.sections (school_year_id, school_id, host_school_id, course_id, section_number, bell_period_id, takes_attendance, active) "
                + "VALUES (" + yearId + ", " + homeSchoolId + ", NULL, " + c1 + ", N'01', " + p1 + ", 1, 1)");
        long secHost = insert(jdbc, "INSERT INTO dbo.sections (school_year_id, school_id, host_school_id, course_id, section_number, bell_period_id, takes_attendance, active) "
                + "VALUES (" + yearId + ", " + homeSchoolId + ", " + hostSchoolId + ", " + c2 + ", N'01', " + pCte + ", 1, 1)");

        studentId = insert(jdbc, "INSERT INTO dbo.students (school_id, sis_id, first_name, last_name, grade_level, status) "
                + "VALUES (" + homeSchoolId + ", N'WRK-101', N'Devon', N'Worker', N'11', N'active')");
        jdbc.sql("INSERT INTO dbo.enrollments (student_id, school_id, school_year_id, grade_level, is_primary, enrollment_role, fte, start_date, status) "
                + "VALUES (?, ?, ?, N'11', 1, N'home', 1.00, '2026-08-25', N'active')")
                .params(studentId, homeSchoolId, yearId).update();
        jdbc.sql("INSERT INTO dbo.student_schedules (student_id, section_id, start_date, status) VALUES (?, ?, '2026-08-25', N'active')")
                .params(studentId, secHome).update();
        jdbc.sql("INSERT INTO dbo.student_schedules (student_id, section_id, start_date, status) VALUES (?, ?, '2026-08-25', N'active')")
                .params(studentId, secHost).update();

        // Mark student Present at Host CTE (150 min) and Absent at Home (50 min) -> 150/200 = 0.7500 -> present!
        long pCodeId = jdbc.sql("SELECT id FROM dbo.attendance_codes WHERE code = N'P'").query(Long.class).single();
        long aCodeId = jdbc.sql("SELECT id FROM dbo.attendance_codes WHERE code = N'A'").query(Long.class).single();
        jdbc.sql("INSERT INTO dbo.attendance_records (student_id, section_id, school_id, attendance_date, attendance_code_id, minutes_present, minutes_possible, source) "
                + "VALUES (?, ?, ?, ?, ?, 0, 50, N'teacher')")
                .params(studentId, secHome, homeSchoolId, java.sql.Date.valueOf(TARGET_DATE), aCodeId).update();
        jdbc.sql("INSERT INTO dbo.attendance_records (student_id, section_id, school_id, attendance_date, attendance_code_id, minutes_present, minutes_possible, source) "
                + "VALUES (?, ?, ?, ?, ?, 150, 150, N'teacher')")
                .params(studentId, secHost, hostSchoolId, java.sql.Date.valueOf(TARGET_DATE), pCodeId).update();
    }

    @AfterAll
    static void closePools() {
        if (districtDs != null) {
            districtDs.close();
        }
        if (opsDs != null) {
            opsDs.close();
        }
        for (String db : List.of(OPS_DB, DISTRICT_DB)) {
            try (Connection c = DriverManager.getConnection(
                            SQL_SERVER.getJdbcUrl(), SQL_SERVER.getUsername(), SQL_SERVER.getPassword());
                    Statement st = c.createStatement()) {
                st.execute("IF DB_ID(N'" + db + "') IS NOT NULL BEGIN ALTER DATABASE [" + db
                        + "] SET SINGLE_USER WITH ROLLBACK IMMEDIATE; DROP DATABASE [" + db + "]; END");
            } catch (SQLException e) {
                System.err.println("Could not drop test database " + db + ": " + e.getMessage());
            }
        }
    }

    @Test
    void doesNotRegisterWithoutWorkerRole() {
        new ApplicationContextRunner()
                .withUserConfiguration(
                        WorkerSchedulerConfig.class,
                        AttendanceDomainConfig.class,
                        StudentScopeService.class,
                        DailyAttendanceRollupTask.class,
                        TestInfra.class)
                .withPropertyValues("hydrogen.roles=web")
                .run(context -> assertThat(context).doesNotHaveBean(DailyAttendanceRollupTask.class));
    }

    @Test
    void scheduledJsonTaskReconcilesDistrictDailyRollupOnSqlServer() {
        new ApplicationContextRunner()
                .withUserConfiguration(
                        WorkerSchedulerConfig.class,
                        AttendanceDomainConfig.class,
                        StudentScopeService.class,
                        DailyAttendanceRollupTask.class,
                        TestInfra.class)
                .withPropertyValues(
                        "hydrogen.roles=worker",
                        "hydrogen.worker.scheduler.polling-interval-ms=200",
                        "hydrogen.worker.scheduler.threads=2")
                .run(context -> {
                    // The nightly district-wide sweep is registered as a recurring start task.
                    assertThat(context).hasBean("dailyAttendanceRollupSweepTask");
                    assertThat(context.getBean("dailyAttendanceRollupSweepTask", RecurringTask.class).getName())
                            .isEqualTo(DailyAttendanceRollupTask.RECURRING_TASK_NAME);
                    Scheduler scheduler = context.getBean(Scheduler.class);
                    @SuppressWarnings("unchecked")
                    OneTimeTask<DistrictTaskPayload> rollupTask = (OneTimeTask<DistrictTaskPayload>) context
                            .getBeanProvider(ResolvableType.forClassWithGenerics(
                                    OneTimeTask.class, DistrictTaskPayload.class))
                            .getObject();
                    DailyAttendanceRollupService rollupService = context.getBean(DailyAttendanceRollupService.class);

                    // 1. Verify JSON payload stored in dbo.scheduled_tasks for a future instance.
                    String futureId = DailyAttendanceRollupTask.instanceId("district-a", TARGET_DATE.plusDays(1));
                    scheduler.schedule(
                            rollupTask.instance(futureId, DailyAttendanceRollupTask.payload("district-a", TARGET_DATE.plusDays(1))),
                            Instant.now().plus(Duration.ofHours(1)));
                    byte[] rawJson = readTaskData(futureId);
                    assertThat(rawJson).isNotEmpty();
                    assertThat(new String(rawJson, StandardCharsets.UTF_8))
                            .contains("\"districtSlug\":\"district-a\"")
                            .contains(TARGET_DATE.plusDays(1).toString());

                    // 2. Schedule immediate reconciliation for TARGET_DATE and verify dbo.daily_attendances is computed!
                    String nowId = DailyAttendanceRollupTask.instanceId("district-a", TARGET_DATE);
                    scheduler.schedule(
                            rollupTask.instance(nowId, DailyAttendanceRollupTask.payload("district-a", TARGET_DATE)),
                            Instant.now());

                    Awaitility.await().atMost(Duration.ofSeconds(30)).untilAsserted(() -> {
                        var summary = rollupService.findDailyAttendance(districtDs, studentId, TARGET_DATE);
                        assertThat(summary).isPresent();
                        assertThat(summary.get().homeSchoolId()).isEqualTo(homeSchoolId);
                        assertThat(summary.get().minutesScheduled()).isEqualTo(200);
                        assertThat(summary.get().minutesPresent()).isEqualTo(150);
                        assertThat(summary.get().attendanceRatio()).isEqualByComparingTo(new BigDecimal("0.7500"));
                        assertThat(summary.get().dailyStatus()).isEqualTo("present");
                    });

                    // 3. The nightly sweep's body reconciles every active district for the date.
                    int swept = context.getBean(DailyAttendanceRollupTask.class)
                            .reconcileAllActiveDistricts(context.getBean(DistrictTaskRunner.class), TARGET_DATE);
                    assertThat(swept).isGreaterThanOrEqualTo(1);
                });
    }

    @Test
    void theSweepCatchesUpFromItsWatermarkSkipsDaysOffAndAFailingDistrictDoesNotStopTheOthers() {
        TenantDescriptor broken = new TenantDescriptor(
                "district-broken", "Broken District", Set.of("broken.test"),
                jdbcUrl("rollup_district_missing"), null, SQL_SERVER.getUsername(), SQL_SERVER.getPassword(),
                null, null, TenantDescriptor.STATUS_ACTIVE);
        ACTIVE = List.of(broken, districtA);
        try {
            new ApplicationContextRunner()
                    .withUserConfiguration(
                            WorkerSchedulerConfig.class,
                            AttendanceDomainConfig.class,
                            StudentScopeService.class,
                            DailyAttendanceRollupTask.class,
                            TestInfra.class)
                    .withPropertyValues("hydrogen.roles=worker", "hydrogen.worker.scheduler.polling-interval-ms=60000")
                    .run(context -> {
                        assertThat(context).hasBean("dailyAttendanceExcuseTask");
                        DailyAttendanceRollupTask task = context.getBean(DailyAttendanceRollupTask.class);
                        JdbcClient jdbc = JdbcClient.create(districtDs);
                        jdbc.sql("DELETE FROM dbo.daily_attendances").update();
                        // An excuse mark the morning step left unlocked on Saturday 9/12, a past day by tonight.
                        jdbc.sql("""
                                        INSERT INTO dbo.attendance_records (student_id, section_id, school_id, attendance_date,
                                            attendance_code_id, minutes_present, minutes_possible, source, clerk_locked)
                                        SELECT TOP (1) ar.student_id, ar.section_id, ar.school_id, '2026-09-12',
                                               (SELECT id FROM dbo.attendance_codes WHERE code = N'E'), 0, 50, N'excuse', 0
                                        FROM dbo.attendance_records ar WHERE ar.attendance_date = ?
                                        """)
                                .param(java.sql.Date.valueOf(TARGET_DATE))
                                .update();

                        // District A last reconciled Thursday 9/10; the broken district has never run.
                        var outcome = task.sweep(context.getBean(DistrictTaskRunner.class),
                                new DailyAttendanceRollupTask.SweepState(Map.of("district-a", "2026-09-10")));

                        assertThat(outcome.failedDistricts()).containsExactly("district-broken");
                        assertThat(outcome.state().lastReconciled())
                                .containsEntry("district-a", TARGET_DATE.toString())
                                .doesNotContainKey("district-broken");
                        // Friday 9/11 had no marks, Saturday and Sunday are skipped, Monday 9/14 has the student's row.
                        assertThat(outcome.rowsWritten()).isEqualTo(1);
                        Long weekendOrEmptyRows = JdbcClient.create(districtDs).sql("""
                                        SELECT COUNT(*) FROM dbo.daily_attendances
                                        WHERE attendance_date <> ? OR daily_status = N'not_in_session'
                                        """)
                                .param(java.sql.Date.valueOf(TARGET_DATE))
                                .query(Long.class)
                                .single();
                        assertThat(weekendOrEmptyRows).isZero();
                        // Past days end up locked: the sweep locked Saturday's excuse mark.
                        assertThat(jdbc.sql("SELECT clerk_locked FROM dbo.attendance_records "
                                        + "WHERE attendance_date = '2026-09-12' AND source = N'excuse'")
                                .query(Boolean.class).single()).isTrue();

                        // The state db-scheduler stores between runs survives its JSON serializer, empty or populated.
                        JsonTaskSerializer serializer = new JsonTaskSerializer();
                        assertThat(serializer.deserialize(DailyAttendanceRollupTask.SweepState.class,
                                serializer.serialize(outcome.state()))).isEqualTo(outcome.state());
                        assertThat(serializer.deserialize(DailyAttendanceRollupTask.SweepState.class,
                                serializer.serialize(DailyAttendanceRollupTask.SweepState.empty())).lastReconciled()).isEmpty();
                        assertThat(new String(serializer.serialize(outcome.state()), StandardCharsets.UTF_8))
                                .contains("\"district-a\":\"" + TARGET_DATE + "\"");

                        // A district that failed keeps no mark; one that is up to date runs today again.
                        assertThat(DailyAttendanceRollupTask.firstDateToReconcile(null, TARGET_DATE)).isEqualTo(TARGET_DATE);
                        assertThat(DailyAttendanceRollupTask.firstDateToReconcile("2026-09-14", TARGET_DATE))
                                .isEqualTo(TARGET_DATE);
                        assertThat(DailyAttendanceRollupTask.firstDateToReconcile("2026-01-01", TARGET_DATE))
                                .isEqualTo(TARGET_DATE.minusDays(DailyAttendanceRollupTask.MAX_CATCH_UP_DAYS));
                    });
        } finally {
            ACTIVE = null;
        }
    }

    /** The districts the test registry lists; null means just district A. */
    private static volatile List<TenantDescriptor> ACTIVE;

    @Configuration(proxyBeanMethods = false)
    static class TestInfra {

        /** "Now" is 23:30 on TARGET_DATE in the district's zone, when the nightly sweep runs. */
        @Bean
        java.time.Clock attendanceClock() {
            java.time.ZoneId zone = java.time.ZoneId.of("America/Detroit");
            return java.time.Clock.fixed(TARGET_DATE.atTime(23, 30).atZone(zone).toInstant(), zone);
        }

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
            return new TenantRegistry() {
                @Override
                public Optional<TenantDescriptor> findByHost(String normalizedHost) {
                    return districtA.hostnames().contains(normalizedHost) ? Optional.of(districtA) : Optional.empty();
                }

                @Override
                public Optional<TenantDescriptor> findBySlug(String slug) {
                    return listActive().stream().filter(t -> t.slug().equals(slug)).findFirst();
                }

                @Override
                public List<TenantDescriptor> listActive() {
                    List<TenantDescriptor> active = ACTIVE;
                    return active == null ? List.of(districtA) : active;
                }
            };
        }
    }

    private static byte[] readTaskData(String instanceId) throws SQLException {
        try (Connection c = opsDs.getConnection();
                PreparedStatement ps = c.prepareStatement(
                        "SELECT task_data FROM dbo.scheduled_tasks WHERE task_name = ? AND task_instance = ?")) {
            ps.setString(1, DailyAttendanceRollupTask.TASK_NAME);
            ps.setString(2, instanceId);
            try (ResultSet rs = ps.executeQuery()) {
                assertThat(rs.next()).isTrue();
                return rs.getBytes(1);
            }
        }
    }

    private static HikariDataSource pool(String db) {
        HikariDataSource ds = new HikariDataSource();
        ds.setJdbcUrl(jdbcUrl(db));
        ds.setUsername(SQL_SERVER.getUsername());
        ds.setPassword(SQL_SERVER.getPassword());
        ds.setMaximumPoolSize(4);
        return ds;
    }

    private static String jdbcUrl(String db) {
        return "jdbc:sqlserver://" + SQL_SERVER.getHost() + ":" + SQL_SERVER.getMappedPort(1433)
                + ";databaseName=" + db + ";encrypt=true;trustServerCertificate=true";
    }

    private static long insert(JdbcClient jdbc, String sql) {
        return jdbc.sql(sql + "; SELECT CAST(SCOPE_IDENTITY() AS BIGINT)").query(Long.class).single();
    }
}
