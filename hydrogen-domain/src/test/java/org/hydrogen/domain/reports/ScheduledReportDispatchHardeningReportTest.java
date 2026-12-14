package org.hydrogen.domain.reports;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import javax.sql.DataSource;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.migration.HydrogenMigrator;
import org.hydrogen.db.test.SharedSqlServer;
import org.hydrogen.domain.roles.RoleRepository;
import org.hydrogen.domain.roles.RoleService;
import org.hydrogen.reporting.tsql.ValidationPolicy;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

/**
 * Real SQL Server tests of what a scheduled count-only email may reach a recipient's inbox with: small-cell
 * suppression before {@link ReportEmailSender#send}, who may be emailed, who may keep a schedule alive, one
 * failing recipient not stopping the rest, an unconfigured transport not eating runs, and the shared
 * {@link ScopedReportingQuery} (layer-2 shape check plus {@code setMaxRows}) behind it.
 */
class ScheduledReportDispatchHardeningReportTest {

    private static final Instant NOW = Instant.parse("2026-10-05T11:30:00Z");
    private static final Instant DUE = Instant.parse("2026-10-05T12:00:00Z");
    private static final String BY_GRADE = "SELECT grade_level, COUNT(*) AS students FROM reporting.students_v "
            + "GROUP BY grade_level ORDER BY grade_level";

    private static String db;
    private static DataSource ds;
    private static TenantDescriptor tenant;
    private static RoleService roles;
    private static BlockReportService reportService;
    private static ScheduledReportEmailService scheduleService;

    private static long schoolNorth;
    private static long schoolSouth;
    private static long districtAdmin;
    private static long principalNorth;
    private static long principalSouth;
    private static long teacherNorth;

    @BeforeAll
    static void migrateAndSeed() throws SQLException {
        db = SharedSqlServer.createDatabase("m4_reports_dispatch");
        tenant = new TenantDescriptor(
                "district-dispatch",
                "District Dispatch",
                Set.of("district-dispatch.test"),
                SharedSqlServer.jdbcUrl(db),
                null,
                SharedSqlServer.username(),
                SharedSqlServer.password(),
                null,
                null,
                TenantDescriptor.STATUS_ACTIVE);
        ds = new DriverManagerDataSource(
                SharedSqlServer.jdbcUrl(db), SharedSqlServer.username(), SharedSqlServer.password());
        new HydrogenMigrator().migrateDistrict(tenant, ds);
        roles = new RoleService(new RoleRepository());
        reportService = new BlockReportService(roles);
        scheduleService = new ScheduledReportEmailService(reportService, roles, Clock.fixed(NOW, ZoneOffset.UTC));

        long districtId =
                insert("INSERT INTO dbo.districts (slug, name) VALUES (N'district-dispatch', N'District Dispatch')");
        long yearId = insert("INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) "
                + "VALUES (N'2026-27', '2026-08-25', '2027-06-12', 1)");
        schoolNorth = insert("INSERT INTO dbo.schools (district_id, name) VALUES (" + districtId + ", N'North High')");
        schoolSouth = insert("INSERT INTO dbo.schools (district_id, name) VALUES (" + districtId + ", N'South High')");

        districtAdmin = user("d.admin@dispatch.test");
        principalNorth = user("n.principal@dispatch.test");
        principalSouth = user("s.principal@dispatch.test");
        teacherNorth = user("n.teacher@dispatch.test");
        assign(districtAdmin, "district_admin", null);
        assign(principalNorth, "school_admin", schoolNorth);
        assign(principalSouth, "school_admin", schoolSouth);
        assign(teacherNorth, "teacher", schoolNorth);

        // North High: 12 ninth graders (a large group). South High: 3 eleventh graders (a small one).
        for (int i = 1; i <= 12; i++) {
            student(yearId, schoolNorth, "N-" + i, "09");
        }
        for (int i = 1; i <= 3; i++) {
            student(yearId, schoolSouth, "S-" + i, "11");
        }
    }

    @AfterAll
    static void cleanup() {
        SharedSqlServer.dropDatabaseQuietly(db);
    }

    @BeforeEach
    void clean() throws SQLException {
        execute("""
                DELETE FROM dbo.report_schedules;
                DELETE FROM dbo.custom_reports;
                DELETE FROM dbo.query_log_entries WHERE source = N'report';
                UPDATE dbo.users SET status = N'active';
                UPDATE dbo.user_role_assignments SET active = 1, ended_at = NULL;
                """);
    }

    // ---- C2: small-cell suppression before the sender -------------------------------------------------------

    @Test
    void aGroupOfThreeIsSuppressedBeforeTheSenderSeesItAndAGroupOfTwelveIsNot() {
        long scheduleId = scheduleFor(districtAdmin, BY_GRADE, List.of("district_admin"));
        List<CountOnlyReportEmail> sent = new ArrayList<>();

        assertThat(scheduleService.dispatchDueSchedules(tenant, ds, DUE, sent::add)).isEqualTo(1);

        assertThat(sent).hasSize(1);
        List<Map<String, Object>> rows = sent.getFirst().blockSummaries().getFirst().rows();
        assertThat(rows).hasSize(2);
        assertThat(rows.get(0)).containsEntry("grade_level", "09").containsEntry("students", 12);
        assertThat(rows.get(1))
                .containsEntry("grade_level", "11")
                .containsEntry("students", CountOnlyReportEmail.SUPPRESSED_CELL);
        assertThat(sent.getFirst().blockSummaries().getFirst().toString()).doesNotContain("students=3");
        assertThat(scheduleId).isPositive();
    }

    @Test
    void aSingleGroupUnderTenIsSuppressedToo() {
        // The only South High group has 3 students; a principal there must get no real number at all.
        scheduleFor(districtAdmin, BY_GRADE, List.of("school_admin"));
        List<CountOnlyReportEmail> sent = new ArrayList<>();

        scheduleService.dispatchDueSchedules(tenant, ds, DUE, sent::add);

        CountOnlyReportEmail toSouth = sent.stream()
                .filter(e -> e.recipientUserId() == principalSouth)
                .findFirst()
                .orElseThrow();
        assertThat(toSouth.blockSummaries().getFirst().rows())
                .containsExactly(Map.of("grade_level", "11", "students", CountOnlyReportEmail.SUPPRESSED_CELL));
        CountOnlyReportEmail toNorth = sent.stream()
                .filter(e -> e.recipientUserId() == principalNorth)
                .findFirst()
                .orElseThrow();
        assertThat(toNorth.blockSummaries().getFirst().rows())
                .containsExactly(Map.of("grade_level", "09", "students", 12));
    }

    // ---- I1: who may keep a schedule alive, who may be emailed -----------------------------------------------

    @Test
    void aScheduleWhoseCreatorIsInactiveOrLostDataQueryOrIsUnknownIsDeactivatedNotRun() throws SQLException {
        long scheduleId = scheduleFor(principalNorth, BY_GRADE, List.of("district_admin"));
        execute("UPDATE dbo.users SET status = N'inactive' WHERE id = " + principalNorth);
        List<CountOnlyReportEmail> sent = new ArrayList<>();

        assertThat(scheduleService.dispatchDueSchedules(tenant, ds, DUE, sent::add)).isZero();
        assertThat(sent).isEmpty();
        assertThat(scheduleActive(scheduleId)).isFalse();

        // Active user whose role assignment ended: no data.query any more.
        execute("UPDATE dbo.users SET status = N'active' WHERE id = " + principalNorth);
        long second = scheduleFor(principalNorth, BY_GRADE, List.of("district_admin"));
        execute("UPDATE dbo.user_role_assignments SET active = 0 WHERE user_id = " + principalNorth);
        assertThat(scheduleService.dispatchDueSchedules(tenant, ds, DUE, sent::add)).isZero();
        assertThat(scheduleActive(second)).isFalse();

        // A schedule with no creator at all (a hand-edited row) is switched off as well.
        execute("UPDATE dbo.user_role_assignments SET active = 1 WHERE user_id = " + principalNorth);
        long third = scheduleFor(districtAdmin, BY_GRADE, List.of("district_admin"));
        execute("UPDATE dbo.report_schedules SET created_by_user_id = NULL WHERE id = " + third);
        assertThat(scheduleService.dispatchDueSchedules(tenant, ds, DUE, sent::add)).isZero();
        assertThat(scheduleActive(third)).isFalse();
        assertThat(sent).isEmpty();
    }

    @Test
    void onlyActiveStaffHoldingDataQueryAreEverEmailed() throws SQLException {
        // A teacher holds no data.query, so naming the role on a schedule still never reaches them; neither
        // does an inactive principal.
        scheduleFor(districtAdmin, BY_GRADE, List.of("district_admin", "school_admin", "teacher"));
        execute("UPDATE dbo.users SET status = N'inactive' WHERE id = " + principalSouth);
        List<CountOnlyReportEmail> sent = new ArrayList<>();

        scheduleService.dispatchDueSchedules(tenant, ds, DUE, sent::add);

        assertThat(sent).extracting(CountOnlyReportEmail::recipientUserId)
                .containsExactlyInAnyOrder(districtAdmin, principalNorth)
                .doesNotContain(teacherNorth, principalSouth);
    }

    @Test
    void recipientsPerRunAreCappedAtOneHundred() throws SQLException {
        // One batch, one connection: the tunnel to the test server does not like hundreds of short sessions.
        int bulk = ScheduledReportEmailService.MAX_RECIPIENTS_PER_RUN + 5;
        execute("""
                INSERT INTO dbo.users (email, display_name)
                SELECT CONCAT(N'bulk', n.i, N'@dispatch.test'), CONCAT(N'bulk', n.i)
                FROM (SELECT TOP (%d) ROW_NUMBER() OVER (ORDER BY (SELECT NULL)) AS i
                      FROM sys.all_objects) AS n;
                INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id)
                SELECT u.id, r.id, %d
                FROM dbo.users u CROSS JOIN dbo.roles r
                WHERE u.email LIKE N'bulk%%@dispatch.test' AND r.role_key = N'school_admin';
                """.formatted(bulk, schoolNorth));
        try {
            long scheduleId = scheduleFor(districtAdmin, BY_GRADE, List.of("school_admin"));
            ReportSchedule schedule = scheduleService.listSchedulesForReport(
                            ds, districtAdmin, reportIdOf(scheduleId))
                    .getFirst();
            assertThat(schedule.recipientRoles()).containsExactly("school_admin");

            // Resolution only: running 100 sis_query sessions would prove nothing more about the cap.
            assertThat(ScheduledReportEmailService.resolveRecipients(
                            JdbcClient.create(ds), List.of("school_admin"), "district-dispatch", scheduleId))
                    .hasSize(ScheduledReportEmailService.MAX_RECIPIENTS_PER_RUN);
        } finally {
            execute("""
                    DELETE FROM dbo.user_role_assignments
                    WHERE user_id IN (SELECT id FROM dbo.users WHERE email LIKE N'bulk%@dispatch.test');
                    DELETE FROM dbo.users WHERE email LIKE N'bulk%@dispatch.test';
                    """);
        }
    }

    // ---- I3: isolation, unconfigured transport, cadence, block cap ---------------------------------------------

    @Test
    void oneFailingRecipientNeverStopsTheOthers() {
        long scheduleId = scheduleFor(districtAdmin, BY_GRADE, List.of("district_admin", "school_admin"));
        List<Long> delivered = new ArrayList<>();
        ReportEmailSender flaky = email -> {
            if (email.recipientUserId() == principalNorth) {
                throw new IllegalStateException("mailbox full");
            }
            delivered.add(email.recipientUserId());
        };

        int sent = scheduleService.dispatchDueSchedules(tenant, ds, DUE, flaky);

        assertThat(sent).isEqualTo(2);
        assertThat(delivered).containsExactlyInAnyOrder(districtAdmin, principalSouth);
        assertThat(scheduleActive(scheduleId)).isTrue();
    }

    @Test
    void oneSchedulesFailureNeverStopsTheNextSchedule() throws SQLException {
        long broken = scheduleFor(districtAdmin, BY_GRADE, List.of("district_admin"));
        // A corrupt cron makes this schedule throw when it is claimed; the next one must still run.
        execute("UPDATE dbo.report_schedules SET cron_expr = N'not a cron' WHERE id = " + broken);
        scheduleFor(districtAdmin, "SELECT COUNT(*) AS c FROM reporting.students_v", List.of("district_admin"));
        List<CountOnlyReportEmail> sent = new ArrayList<>();

        assertThat(scheduleService.dispatchDueSchedules(tenant, ds, DUE, sent::add)).isEqualTo(1);
        assertThat(sent).hasSize(1);
    }

    @Test
    void aSenderThatDoesNotDeliverLeavesSchedulesDueAndUnclaimed() {
        long scheduleId = scheduleFor(districtAdmin, BY_GRADE, List.of("district_admin"));
        ReportEmailSender unconfigured = new ReportEmailSender() {
            @Override
            public void send(CountOnlyReportEmail email) {
                throw new AssertionError("nothing may be sent");
            }

            @Override
            public boolean delivers() {
                return false;
            }
        };

        assertThat(scheduleService.dispatchDueSchedules(tenant, ds, DUE, unconfigured)).isZero();

        ReportSchedule schedule = scheduleService.listSchedulesForReport(ds, districtAdmin, reportIdOf(scheduleId)).getFirst();
        assertThat(schedule.lastRunAt()).isNull();
        assertThat(schedule.nextRunAt()).isEqualTo(Instant.parse("2026-10-05T12:00:00Z"));

        // Once a real transport exists, the very same run is delivered.
        List<CountOnlyReportEmail> sent = new ArrayList<>();
        assertThat(scheduleService.dispatchDueSchedules(tenant, ds, DUE, sent::add)).isEqualTo(1);
    }

    @Test
    void tooFrequentCronsAreRefusedAtCreation() {
        BlockReport report = createReport(districtAdmin, BY_GRADE);
        for (String cron : List.of("* * * * *", "*/15 * * * * *", "0 0/59 * * * *")) {
            assertThatThrownBy(() -> scheduleService.createSchedule(
                            ds,
                            districtAdmin,
                            report.id(),
                            new ScheduledReportEmailService.CreateScheduleRequest(cron, List.of("district_admin"))))
                    .as(cron)
                    .isInstanceOf(ReportException.class)
                    .extracting(e -> ((ReportException) e).kind())
                    .isEqualTo(ReportException.Kind.INVALID);
        }
        assertThat(count("SELECT COUNT(*) FROM dbo.report_schedules")).isZero();
    }

    @Test
    void aReportWithMoreThanTenBlocksCannotBeScheduled() {
        List<ReportBlock> blocks = new ArrayList<>();
        for (int i = 1; i <= ScheduledReportEmailService.MAX_SCHEDULED_BLOCKS + 1; i++) {
            blocks.add(new ReportBlock("b" + i, ReportBlock.Kind.METRIC, "Block " + i,
                    "SELECT COUNT(*) AS c FROM reporting.students_v"));
        }
        BlockReport report = reportService.createReport(
                ds, districtAdmin, new BlockReportService.CreateReportRequest("Too many", null, blocks, false));

        assertThatThrownBy(() -> scheduleService.createSchedule(
                        ds,
                        districtAdmin,
                        report.id(),
                        new ScheduledReportEmailService.CreateScheduleRequest("0 7 * * *", List.of("district_admin"))))
                .isInstanceOf(ReportException.class)
                .extracting(e -> ((ReportException) e).kind())
                .isEqualTo(ReportException.Kind.INVALID);
    }

    @Test
    void aScheduleCanBeDeactivatedByItsOwnerAndNotByAnOutsider() {
        long scheduleId = scheduleFor(districtAdmin, BY_GRADE, List.of("district_admin"));
        long reportId = reportIdOf(scheduleId);

        // A principal who cannot even see the (private) report finds nothing to deactivate.
        assertThatThrownBy(() -> scheduleService.deactivateSchedule(ds, principalNorth, reportId, scheduleId))
                .isInstanceOf(ReportException.class)
                .extracting(e -> ((ReportException) e).kind())
                .isEqualTo(ReportException.Kind.NOT_FOUND);
        assertThat(scheduleActive(scheduleId)).isTrue();

        // A schedule id from another report is not found either.
        assertThatThrownBy(() -> scheduleService.deactivateSchedule(ds, districtAdmin, reportId, scheduleId + 999))
                .isInstanceOf(ReportException.class);

        scheduleService.deactivateSchedule(ds, districtAdmin, reportId, scheduleId);
        assertThat(scheduleActive(scheduleId)).isFalse();
        assertThat(scheduleService.dispatchDueSchedules(tenant, ds, DUE, email -> {})).isZero();
        assertThatThrownBy(() -> scheduleService.deactivateSchedule(ds, districtAdmin, reportId, scheduleId))
                .isInstanceOf(ReportException.class)
                .extracting(e -> ((ReportException) e).kind())
                .isEqualTo(ReportException.Kind.NOT_FOUND);
    }

    // ---- C3 / I7: the shared validated, shape-verified, row-capped session ------------------------------------

    @Test
    void theScopedQueryStopsAtTheRowCapAndSaysSo() {
        ScopedReportingQuery scoped = new ScopedReportingQuery();

        ScopedReportingQuery.Result cut = scoped.run(
                tenant, districtAdmin, false, ValidationPolicy.DEFAULT,
                "SELECT sis_id FROM reporting.students_v ORDER BY sis_id", Duration.ofSeconds(15), 5);
        assertThat(cut.rows()).hasSize(5);
        assertThat(cut.truncated()).isTrue();

        ScopedReportingQuery.Result whole = scoped.run(
                tenant, districtAdmin, false, ValidationPolicy.DEFAULT,
                "SELECT sis_id FROM reporting.students_v ORDER BY sis_id", Duration.ofSeconds(15), 15);
        assertThat(whole.rows()).hasSize(15);
        assertThat(whole.truncated()).isFalse();

        ScopedReportingQuery.Result oneOver = scoped.run(
                tenant, districtAdmin, false, ValidationPolicy.DEFAULT,
                "SELECT sis_id FROM reporting.students_v ORDER BY sis_id", Duration.ofSeconds(15), 14);
        assertThat(oneOver.rows()).hasSize(14);
        assertThat(oneOver.truncated()).as("one row over the cap is the whole signal").isTrue();
    }

    @Test
    void theScopedQueryRefusesWhatEitherLayerRefusesBeforeAnythingRuns() {
        ScopedReportingQuery scoped = new ScopedReportingQuery();

        // Layer 1: a raw table, and the restricted clinical views under the default policy.
        assertThatThrownBy(() -> scoped.run(tenant, districtAdmin, true, ValidationPolicy.DEFAULT,
                        "SELECT * FROM dbo.students", Duration.ofSeconds(15), 10))
                .isInstanceOf(ScopedReportingQuery.Rejected.class)
                .extracting(e -> ((ScopedReportingQuery.Rejected) e).layer())
                .isEqualTo("ALLOWLIST_VALIDATOR");
        assertThatThrownBy(() -> scoped.run(tenant, districtAdmin, true, ValidationPolicy.DEFAULT,
                        "SELECT sis_id FROM restricted.plan_details_v", Duration.ofSeconds(15), 10))
                .isInstanceOf(ScopedReportingQuery.Rejected.class);

        // Layer 2: SQL Server itself describes the query, as sis_query, in the scoped session. A view the
        // validator's grammar accepts but the engine does not know is refused there, not run.
        assertThatThrownBy(() -> scoped.run(tenant, districtAdmin, false, ValidationPolicy.DEFAULT,
                        "SELECT sis_id FROM reporting.no_such_view_v", Duration.ofSeconds(15), 10))
                .isInstanceOf(ScopedReportingQuery.Rejected.class)
                .extracting(e -> ((ScopedReportingQuery.Rejected) e).layer())
                .isEqualTo("ENGINE_SHAPE_VERIFIER");
    }

    @Test
    void blockReportExecutionRunsThroughTheSharedSessionAndLogsTheRowCap() {
        BlockReport report = createReport(districtAdmin, "SELECT sis_id FROM reporting.students_v ORDER BY sis_id");

        ExecutedBlockReport executed = reportService.executeReport(tenant, ds, districtAdmin, report.id());

        assertThat(executed.executedBlocks().getFirst().rows()).hasSize(15);
        assertThat(executed.executedBlocks().getFirst().truncated()).isFalse();
        assertThat(count("SELECT COUNT(*) FROM dbo.query_log_entries WHERE source = N'report' AND status = N'succeeded'"))
                .isEqualTo(1);
    }

    // ---- Helpers ----------------------------------------------------------------------------------------------

    private static BlockReport createReport(long owner, String sql) {
        return reportService.createReport(
                ds,
                owner,
                new BlockReportService.CreateReportRequest(
                        "Report " + System.nanoTime(),
                        null,
                        List.of(new ReportBlock("b1", ReportBlock.Kind.TABLE, "Block", sql)),
                        false));
    }

    /** Creates a report and a due schedule (next run 12:00Z) created by {@code creator}. */
    private static long scheduleFor(long creator, String sql, List<String> recipientRoles) {
        BlockReport report = createReport(creator, sql);
        ReportSchedule schedule = scheduleService.createSchedule(
                ds,
                creator,
                report.id(),
                new ScheduledReportEmailService.CreateScheduleRequest("0 12 * * *", recipientRoles));
        assertThat(schedule.nextRunAt()).isEqualTo(Instant.parse("2026-10-05T12:00:00Z"));
        return schedule.id();
    }

    private static long reportIdOf(long scheduleId) {
        return JdbcClient.create(ds)
                .sql("SELECT custom_report_id FROM dbo.report_schedules WHERE id = ?")
                .param(scheduleId)
                .query(Long.class)
                .single();
    }

    private static boolean scheduleActive(long scheduleId) {
        return JdbcClient.create(ds)
                .sql("SELECT active FROM dbo.report_schedules WHERE id = ?")
                .param(scheduleId)
                .query(Boolean.class)
                .single();
    }

    private static long user(String email) throws SQLException {
        return insert("INSERT INTO dbo.users (email, display_name) VALUES (N'" + email + "', N'" + email + "')");
    }

    private static void student(long yearId, long schoolId, String sisId, String grade) throws SQLException {
        long id = insert("INSERT INTO dbo.students (school_id, sis_id, first_name, last_name, grade_level, status) "
                + "VALUES (" + schoolId + ", N'" + sisId + "', N'First" + sisId + "', N'Last" + sisId + "', N'" + grade
                + "', N'active')");
        execute("INSERT INTO dbo.enrollments (student_id, school_id, school_year_id, start_date, is_primary, enrollment_role, fte) "
                + "VALUES (" + id + ", " + schoolId + ", " + yearId + ", '2026-09-01', 1, N'home', 1.00)");
    }

    private static void assign(long userId, String roleKey, Long schoolId) throws SQLException {
        String schoolSql = schoolId == null ? "NULL" : schoolId.toString();
        execute("INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id) "
                + "SELECT " + userId + ", id, " + schoolSql + " FROM dbo.roles WHERE role_key = N'" + roleKey + "'");
    }

    private static int count(String sql) {
        return JdbcClient.create(ds).sql(sql).query(Integer.class).single();
    }

    private static void execute(String sql) throws SQLException {
        try (Connection c = ds.getConnection(); Statement s = c.createStatement()) {
            s.execute(sql);
        }
    }

    private static long insert(String sql) throws SQLException {
        try (Connection c = ds.getConnection();
                PreparedStatement ps = c.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS)) {
            ps.executeUpdate();
            try (ResultSet keys = ps.getGeneratedKeys()) {
                keys.next();
                return keys.getLong(1);
            }
        }
    }
}
