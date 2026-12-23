package org.hydrogen.worker.athletics;

import static org.assertj.core.api.Assertions.assertThat;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.github.kagkarlsson.scheduler.Scheduler;
import com.github.kagkarlsson.scheduler.task.helper.OneTimeTask;
import com.github.kagkarlsson.scheduler.task.helper.RecurringTask;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import java.math.BigDecimal;
import java.sql.Date;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.awaitility.Awaitility;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.migration.HydrogenMigrator;
import org.hydrogen.db.ops.OpsDataSourceProvider;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.db.tenancy.TenantRegistry;
import org.hydrogen.db.test.SharedSqlServer;
import org.hydrogen.domain.athletics.AthleticsDomainConfig;
import org.hydrogen.domain.roles.StudentScopeService;
import org.hydrogen.worker.DistrictTaskPayload;
import org.hydrogen.worker.DistrictTaskRunner;
import org.hydrogen.worker.WorkerSchedulerConfig;
import org.hydrogen.worker.athletics.WeeklyEligibilityAuditWorker.SweepSummary;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.slf4j.LoggerFactory;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Live SQL Server + {@code db-scheduler} integration tests for {@link WeeklyEligibilityAuditWorker}
 * and {@link EligibilityWorkerConfig} ({@code V092}):
 * <ul>
 *   <li>Registers {@code weekly-mhsaa-eligibility-audit} and
 *       {@code weekly-mhsaa-eligibility-audit-district} strictly under {@code hydrogen.roles=worker};</li>
 *   <li>Sweeps all active districts and active schools via {@link DistrictTaskRunner}, creating
 *       immutable {@code scheduled} snapshots in {@code dbo.eligibility_audit_runs} /
 *       {@code dbo.eligibility_audit_rows} with zero PII in logs;</li>
 *   <li>Re-runs idempotently for the same {@code audit_week_of} with zero duplicate rows;</li>
 *   <li>Executes district-scoped {@link OneTimeTask} via live {@code db-scheduler}.</li>
 * </ul>
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class WeeklyEligibilityAuditWorkerTest {

    private static final String DISTRICT_SLUG = "ath-wrk";
    private static final ZoneId DETROIT = ZoneId.of("America/Detroit");
    private static final LocalDate WEEK_1 = LocalDate.of(2026, 10, 12);
    private static final LocalDate WEEK_2 = LocalDate.of(2026, 10, 19);
    private static final Clock FIXED_CLOCK =
            Clock.fixed(Instant.parse("2026-10-12T10:00:00Z"), DETROIT);

    private static final String SENTINEL_FIRST = "SentinelAthleteFirst";
    private static final String SENTINEL_LAST = "SentinelAthleteLast";
    private static final String SENTINEL_SIS_ID = "WRK-ATH-9901";

    private static String opsDb;
    private static String districtDb;
    private static HikariDataSource opsDs;
    private static HikariDataSource districtDs;
    private static JdbcClient jdbc;
    private static TenantDescriptor district;

    private static long schoolAId;
    private static long schoolBId;

    @BeforeAll
    static void migrateAndSeed() {
        opsDb = SharedSqlServer.createDatabase("t208_ath_wrk_ops");
        districtDb = SharedSqlServer.createDatabase("t208_ath_wrk_dist");
        opsDs = pool(opsDb);
        districtDs = pool(districtDb);
        jdbc = JdbcClient.create(districtDs);

        district = new TenantDescriptor(
                DISTRICT_SLUG,
                "Athletics Worker District",
                Set.of(DISTRICT_SLUG + ".test"),
                SharedSqlServer.jdbcUrl(districtDb),
                null,
                SharedSqlServer.username(),
                SharedSqlServer.password(),
                null,
                null,
                TenantDescriptor.STATUS_ACTIVE);

        HydrogenMigrator migrator = new HydrogenMigrator();
        migrator.migrateOps(opsDs);
        migrator.migrateDistrict(district, districtDs);

        long distId = insert(
                "INSERT INTO dbo.districts (slug, name) VALUES (N'ath-wrk', N'Athletics Worker District')");
        schoolAId = insert(
                "INSERT INTO dbo.schools (district_id, name, state_school_code) VALUES ("
                        + distId + ", N'North High', N'09211')");
        schoolBId = insert(
                "INSERT INTO dbo.schools (district_id, name, state_school_code) VALUES ("
                        + distId + ", N'South High', N'09212')");
        long yearId = insert(
                "INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) "
                        + "VALUES (N'2026-27', '2026-08-25', '2027-06-15', 1)");
        long termId = insert(
                "INSERT INTO dbo.terms (school_year_id, name, starts_on, ends_on) "
                        + "VALUES (" + yearId + ", N'Semester 1', '2026-08-25', '2027-01-22')");

        seedSchoolWithEligibleAndIneligibleAthletes(distId, schoolAId, yearId, termId, SENTINEL_SIS_ID, SENTINEL_FIRST, SENTINEL_LAST);
        seedSchoolWithEligibleAndIneligibleAthletes(distId, schoolBId, yearId, termId, "WRK-ATH-9902", "Jordan", "Miles");
    }

    @AfterAll
    static void tearDown() {
        if (districtDs != null) {
            districtDs.close();
        }
        if (opsDs != null) {
            opsDs.close();
        }
        SharedSqlServer.dropDatabaseQuietly(districtDb);
        SharedSqlServer.dropDatabaseQuietly(opsDb);
    }

    @Test
    @Order(1)
    void workerConfigRegistersTasksOnlyUnderWorkerRole() {
        contextRunner()
                .withPropertyValues("hydrogen.roles=web")
                .run(ctx -> {
                    assertThat(ctx).hasNotFailed();
                    assertThat(ctx).doesNotHaveBean(WeeklyEligibilityAuditWorker.class);
                    assertThat(ctx).doesNotHaveBean("weeklyMhsaaEligibilityAuditTask");
                    assertThat(ctx).doesNotHaveBean("weeklyMhsaaEligibilityAuditDistrictTask");
                });

        contextRunner()
                .withPropertyValues(
                        "hydrogen.roles=worker",
                        "hydrogen.setup.enabled=true")
                .run(ctx -> {
                    assertThat(ctx).hasNotFailed();
                    assertThat(ctx).hasSingleBean(WeeklyEligibilityAuditWorker.class);

                    @SuppressWarnings("unchecked")
                    RecurringTask<Void> recurring =
                            ctx.getBean("weeklyMhsaaEligibilityAuditTask", RecurringTask.class);
                    assertThat(recurring.getName()).isEqualTo(EligibilityWorkerConfig.WEEKLY_AUDIT_TASK_NAME);

                    @SuppressWarnings("unchecked")
                    OneTimeTask<DistrictTaskPayload> districtTask =
                            ctx.getBean("weeklyMhsaaEligibilityAuditDistrictTask", OneTimeTask.class);
                    assertThat(districtTask.getName())
                            .isEqualTo(EligibilityWorkerConfig.WEEKLY_AUDIT_DISTRICT_TASK_NAME);
                });
    }

    @Test
    @Order(2)
    void sweepActiveDistrictsCreatesSnapshotsForAllSchoolsIsIdempotentAndLogsZeroPii() {
        Logger workerLog = (Logger) LoggerFactory.getLogger(WeeklyEligibilityAuditWorker.class);
        ListAppender<ILoggingEvent> logCapture = new ListAppender<>();
        logCapture.start();
        workerLog.addAppender(logCapture);

        try {
            contextRunner()
                    .withPropertyValues(
                            "hydrogen.roles=worker",
                            "hydrogen.setup.enabled=true")
                    .run(ctx -> {
                        assertThat(ctx).hasNotFailed();
                        WeeklyEligibilityAuditWorker worker = ctx.getBean(WeeklyEligibilityAuditWorker.class);
                        DistrictTaskRunner taskRunner = ctx.getBean(DistrictTaskRunner.class);
                        TenantRegistry registry = ctx.getBean(TenantRegistry.class);
                        TenantPoolManager pools = ctx.getBean(TenantPoolManager.class);

                        // First sweep for WEEK_1 creates 2 scheduled runs (North High + South High).
                        SweepSummary first = worker.sweepActiveDistricts(taskRunner, registry, pools, WEEK_1);
                        assertThat(first.auditWeekOf()).isEqualTo(WEEK_1);
                        assertThat(first.districtsAttempted()).isEqualTo(1);
                        assertThat(first.districtsSucceeded()).isEqualTo(1);
                        assertThat(first.districtsFailed()).isZero();
                        assertThat(first.schoolsEvaluated()).isEqualTo(2);
                        assertThat(first.runsCreated()).isEqualTo(2);
                        assertThat(first.alreadyRecorded()).isZero();
                        assertThat(first.totalStudents()).isEqualTo(4);
                        assertThat(first.eligibleCount()).isEqualTo(2);
                        assertThat(first.ineligibleCount()).isEqualTo(2);

                        int runCountAfterFirst = countRunsForWeek(WEEK_1);
                        int rowCountAfterFirst = countRowsForWeek(WEEK_1);
                        assertThat(runCountAfterFirst).isEqualTo(2);
                        assertThat(rowCountAfterFirst).isEqualTo(4);

                        // Idempotent re-run for the SAME week (even passing Wednesday of WEEK_1 -> normalizes to Monday):
                        SweepSummary rerun = worker.sweepActiveDistricts(
                                taskRunner, registry, pools, WEEK_1.plusDays(2));
                        assertThat(rerun.auditWeekOf()).isEqualTo(WEEK_1);
                        assertThat(rerun.runsCreated()).isZero();
                        assertThat(rerun.alreadyRecorded()).isEqualTo(2);
                        assertThat(countRunsForWeek(WEEK_1)).isEqualTo(runCountAfterFirst);
                        assertThat(countRowsForWeek(WEEK_1)).isEqualTo(rowCountAfterFirst);
                    });

            assertThat(logCapture.list).isNotEmpty();
            for (ILoggingEvent event : logCapture.list) {
                String msg = event.getFormattedMessage();
                assertThat(msg)
                        .doesNotContain(SENTINEL_FIRST)
                        .doesNotContain(SENTINEL_LAST)
                        .doesNotContain(SENTINEL_SIS_ID);
            }
        } finally {
            workerLog.detachAppender(logCapture);
        }
    }

    @Test
    @Order(3)
    void oneTimeDistrictTaskExecutesViaLiveDbScheduler() {
        String instanceId = EligibilityWorkerConfig.districtInstanceId(DISTRICT_SLUG, WEEK_2);
        try {
            contextRunner()
                    .withPropertyValues(
                            "hydrogen.roles=worker",
                            "hydrogen.worker.scheduler.polling-interval-ms=200",
                            "hydrogen.worker.scheduler.threads=2")
                    .run(ctx -> {
                        assertThat(ctx).hasNotFailed();
                        Scheduler scheduler = ctx.getBean(Scheduler.class);
                        @SuppressWarnings("unchecked")
                        OneTimeTask<DistrictTaskPayload> districtTask =
                                ctx.getBean("weeklyMhsaaEligibilityAuditDistrictTask", OneTimeTask.class);

                        DistrictTaskPayload payload =
                                EligibilityWorkerConfig.districtPayload(DISTRICT_SLUG, WEEK_2, schoolAId);
                        scheduler.schedule(districtTask.instance(instanceId, payload), Instant.now());

                        Awaitility.await().atMost(Duration.ofSeconds(20)).untilAsserted(() -> {
                            assertThat(countRunsForWeek(WEEK_2)).isEqualTo(1);
                            assertThat(countRowsForWeek(WEEK_2)).isEqualTo(2);
                        });
                    });
        } finally {
            JdbcClient.create(opsDs)
                    .sql("DELETE FROM dbo.scheduled_tasks WHERE task_instance = ?")
                    .param(instanceId)
                    .update();
        }
    }

    // ---- Test Wiring & Helpers -------------------------------------------------------------------------

    private static ApplicationContextRunner contextRunner() {
        return new ApplicationContextRunner()
                .withUserConfiguration(
                        TestInfrastructure.class,
                        WorkerSchedulerConfig.class,
                        StudentScopeService.class,
                        AthleticsDomainConfig.class,
                        EligibilityWorkerConfig.class)
                .withBean(Clock.class, () -> FIXED_CLOCK);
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
            return new TenantRegistry() {
                @Override
                public Optional<TenantDescriptor> findByHost(String normalizedHost) {
                    return district.hostnames().contains(normalizedHost) ? Optional.of(district) : Optional.empty();
                }

                @Override
                public Optional<TenantDescriptor> findBySlug(String slug) {
                    return district.slug().equals(slug) ? Optional.of(district) : Optional.empty();
                }

                @Override
                public List<TenantDescriptor> listActive() {
                    return List.of(district);
                }
            };
        }
    }

    private static void seedSchoolWithEligibleAndIneligibleAthletes(
            long distId, long schoolId, long yearId, long termId,
            String eligibleSisId, String firstName, String lastName) {
        long gpId = insert("""
                INSERT INTO dbo.grading_periods (school_year_id, school_id, term_id, code, name, starts_on, ends_on, status)
                VALUES (%d, %d, %d, N'MP1', N'Marking Period 1', '2026-08-25', '2026-11-06', N'open')
                """.formatted(yearId, schoolId, termId));
        long teacherId = insert(
                "INSERT INTO dbo.users (email, display_name, status) VALUES (N'coach-" + schoolId + "@wrk.test', N'Coach', N'active')");
        long courseId = insert("""
                INSERT INTO dbo.courses (district_id, school_id, course_code, title, credits)
                VALUES (%d, %d, N'ENG-%d', N'English', 1.00)
                """.formatted(distId, schoolId, schoolId));
        long sectionId = insert("""
                INSERT INTO dbo.sections (school_year_id, term_id, school_id, course_id, section_number, room, active)
                VALUES (%d, %d, %d, %d, N'01', N'201', 1)
                """.formatted(yearId, termId, schoolId, courseId));
        jdbc.sql("INSERT INTO dbo.section_teachers (section_id, user_id, teacher_role, active) VALUES (?, ?, N'primary', 1)")
                .params(sectionId, teacherId).update();
        long assignId = insert("""
                INSERT INTO dbo.assignments
                    (section_id, grading_period_id, title, points_possible, due_date, counts_in_grade, extra_credit, published, active)
                VALUES (%d, %d, N'Essay 1', 100.00, '2026-10-01', 1, 0, 1, 1)
                """.formatted(sectionId, gpId));

        long teamId = insert("""
                INSERT INTO dbo.activity_teams
                    (school_id, school_year_id, team_type, season_code, name, level_code, mhsaa_credit_pct_min, min_gpa, requires_physical, active)
                VALUES (%d, %d, N'athletics', N'fall', N'Varsity Soccer', N'varsity', 66.00, 2.000, 1, 1)
                """.formatted(schoolId, yearId));

        // Eligible athlete (passing grade + valid April-15 physical).
        long stuEligible = insert("""
                INSERT INTO dbo.students (school_id, sis_id, first_name, last_name, grade_level, status)
                VALUES (%d, N'%s', N'%s', N'%s', N'11', N'active')
                """.formatted(schoolId, eligibleSisId, firstName, lastName));
        jdbc.sql("INSERT INTO dbo.student_schedules (student_id, section_id, start_date, status) VALUES (?, ?, '2026-08-25', N'active')")
                .params(stuEligible, sectionId).update();
        jdbc.sql("INSERT INTO dbo.gradebook_scores (assignment_id, student_id, raw_score, status_code) VALUES (?, ?, ?, N'scored')")
                .params(assignId, stuEligible, new BigDecimal("90.00")).update();
        insert("""
                INSERT INTO dbo.activity_roster_members (team_id, student_id, roster_status, joined_on)
                VALUES (%d, %d, N'active', '2026-09-01')
                """.formatted(teamId, stuEligible));
        insert("""
                INSERT INTO dbo.athletic_clearances
                    (student_id, school_year_id, physical_exam_date, physical_expires_on, concussion_ack_on, parent_consent_on, clearance_status)
                VALUES (%d, %d, '2026-05-01', '2027-06-30', '2026-08-20', '2026-08-20', N'cleared')
                """.formatted(stuEligible, yearId));

        // Ineligible athlete (missing physical + failing grade).
        long stuIneligible = insert("""
                INSERT INTO dbo.students (school_id, sis_id, first_name, last_name, grade_level, status)
                VALUES (%d, N'%s-B', N'Casey', N'Ineligible', N'10', N'active')
                """.formatted(schoolId, eligibleSisId));
        jdbc.sql("INSERT INTO dbo.student_schedules (student_id, section_id, start_date, status) VALUES (?, ?, '2026-08-25', N'active')")
                .params(stuIneligible, sectionId).update();
        jdbc.sql("INSERT INTO dbo.gradebook_scores (assignment_id, student_id, raw_score, status_code) VALUES (?, ?, ?, N'scored')")
                .params(assignId, stuIneligible, new BigDecimal("45.00")).update();
        insert("""
                INSERT INTO dbo.activity_roster_members (team_id, student_id, roster_status, joined_on)
                VALUES (%d, %d, N'active', '2026-09-01')
                """.formatted(teamId, stuIneligible));
    }

    private static int countRunsForWeek(LocalDate weekOf) {
        return jdbc.sql("SELECT COUNT(*) FROM dbo.eligibility_audit_runs WHERE audit_week_of = ?")
                .param(Date.valueOf(weekOf))
                .query(Integer.class)
                .single();
    }

    private static int countRowsForWeek(LocalDate weekOf) {
        return jdbc.sql("""
                        SELECT COUNT(*)
                        FROM dbo.eligibility_audit_rows AS r
                        JOIN dbo.eligibility_audit_runs AS run ON run.id = r.audit_run_id
                        WHERE run.audit_week_of = ?
                        """)
                .param(Date.valueOf(weekOf))
                .query(Integer.class)
                .single();
    }

    private static long insert(String sql) {
        return jdbc.sql("SET NOCOUNT ON; " + sql + "; SELECT CAST(SCOPE_IDENTITY() AS BIGINT);")
                .query(Long.class)
                .single();
    }

    private static HikariDataSource pool(String db) {
        HikariConfig cfg = new HikariConfig();
        cfg.setJdbcUrl(SharedSqlServer.jdbcUrl(db));
        cfg.setUsername(SharedSqlServer.username());
        cfg.setPassword(SharedSqlServer.password());
        cfg.setMaximumPoolSize(6);
        return new HikariDataSource(cfg);
    }
}
