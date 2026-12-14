package org.hydrogen.domain.reports;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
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
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

/**
 * Real SQL Server tests for {@link BlockReportService} and {@link ScheduledReportEmailService}:
 * <ul>
 *   <li>CRUD and execution of JSON-defined metric/table/chart {@code dbo.custom_reports} run as
 *       {@code sis_query} scoped per user;</li>
 *   <li>Strict {@code count_only_verified = 1} PII rejection on {@code dbo.report_schedules} across
 *       direct PII projections, wildcards, {@code STRING_AGG}, and CTE alias smuggling;</li>
 *   <li>Count-only aggregate & percentage schedule dispatch through {@link ReportEmailSender} with
 *       per-recipient school scoping.</li>
 * </ul>
 */
class BlockReportAndScheduleServiceTest {

    private static final Instant FIXED_NOW = Instant.parse("2026-10-05T11:30:00Z");

    private static String db;
    private static DataSource ds;
    private static TenantDescriptor tenant;
    private static BlockReportService reportService;
    private static ScheduledReportEmailService scheduleService;

    private static long schoolNorth;
    private static long schoolSouth;
    private static long districtAdmin;
    private static long schoolAdminNorth;
    private static long schoolAdminSouth;

    @BeforeAll
    static void migrateAndSeed() throws SQLException {
        db = SharedSqlServer.createDatabase("m4_reports_domain");
        tenant = new TenantDescriptor(
                "district-rep",
                "District Reports",
                Set.of("district-rep.test"),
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

        RoleService roles = new RoleService(new RoleRepository());
        reportService = new BlockReportService(roles);
        scheduleService = new ScheduledReportEmailService(
                reportService, roles, Clock.fixed(FIXED_NOW, ZoneOffset.UTC));

        long districtId = insert("INSERT INTO dbo.districts (slug, name) VALUES (N'district-rep', N'District Reports')");
        long yearId = insert("INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) "
                + "VALUES (N'2026-27', '2026-08-25', '2027-06-12', 1)");
        schoolNorth = insert("INSERT INTO dbo.schools (district_id, name) VALUES (" + districtId + ", N'North High')");
        schoolSouth = insert("INSERT INTO dbo.schools (district_id, name) VALUES (" + districtId + ", N'South High')");

        districtAdmin = insert("INSERT INTO dbo.users (email, display_name) VALUES (N'd.admin@rep.test', N'District Admin')");
        schoolAdminNorth = insert("INSERT INTO dbo.users (email, display_name) VALUES (N'n.admin@rep.test', N'North Principal')");
        schoolAdminSouth = insert("INSERT INTO dbo.users (email, display_name) VALUES (N's.admin@rep.test', N'South Principal')");

        assign(districtAdmin, "district_admin", null);
        assign(schoolAdminNorth, "school_admin", schoolNorth);
        assign(schoolAdminSouth, "school_admin", schoolSouth);

        long s1 = insert("INSERT INTO dbo.students (school_id, sis_id, first_name, last_name, grade_level, status) "
                + "VALUES (" + schoolNorth + ", N'N-101', N'Liam', N'North', N'09', N'active')");
        long s2 = insert("INSERT INTO dbo.students (school_id, sis_id, first_name, last_name, grade_level, status) "
                + "VALUES (" + schoolNorth + ", N'N-102', N'Noah', N'North', N'10', N'active')");
        long s3 = insert("INSERT INTO dbo.students (school_id, sis_id, first_name, last_name, grade_level, status) "
                + "VALUES (" + schoolSouth + ", N'S-201', N'Emma', N'South', N'11', N'active')");

        execute("INSERT INTO dbo.enrollments (student_id, school_id, school_year_id, start_date, is_primary, enrollment_role, fte) VALUES "
                + "(" + s1 + ", " + schoolNorth + ", " + yearId + ", '2026-09-01', 1, N'home', 1.00), "
                + "(" + s2 + ", " + schoolNorth + ", " + yearId + ", '2026-09-01', 1, N'home', 1.00), "
                + "(" + s3 + ", " + schoolSouth + ", " + yearId + ", '2026-09-01', 1, N'home', 1.00)");
    }

    @AfterAll
    static void cleanup() {
        SharedSqlServer.dropDatabaseQuietly(db);
    }

    @BeforeEach
    void clearReports() throws SQLException {
        execute("""
                DELETE FROM dbo.report_schedules;
                DELETE FROM dbo.custom_reports;
                DELETE FROM dbo.query_log_entries WHERE source = N'report';
                """);
    }

    @Test
    void blockReportCrudValidatesAllowlistSqlEnforcesSharingAndScopesExecutionPerUser() {
        // Reject raw dbo.* query at save time via TsqlAllowlistValidator.
        assertThatThrownBy(() -> reportService.createReport(
                        ds,
                        districtAdmin,
                        new BlockReportService.CreateReportRequest(
                                "Illegal Raw Report",
                                null,
                                List.of(new ReportBlock("b1", ReportBlock.Kind.TABLE, "Raw", "SELECT * FROM dbo.students")),
                                false)))
                .isInstanceOf(ReportException.class)
                .extracting(e -> ((ReportException) e).kind())
                .isEqualTo(ReportException.Kind.INVALID);

        // School admin lacks data.share_district -> cannot create a district-shared report.
        assertThatThrownBy(() -> reportService.createReport(
                        ds,
                        schoolAdminNorth,
                        new BlockReportService.CreateReportRequest(
                                "Unauthorized Shared",
                                null,
                                List.of(new ReportBlock("b1", ReportBlock.Kind.METRIC, "Total",
                                        "SELECT COUNT(*) AS total FROM reporting.students_v")),
                                true)))
                .isInstanceOf(ReportException.class)
                .extracting(e -> ((ReportException) e).kind())
                .isEqualTo(ReportException.Kind.FORBIDDEN);

        // Private report created by North Principal is NOT visible to South Principal.
        BlockReport privateNorth = reportService.createReport(
                ds,
                schoolAdminNorth,
                new BlockReportService.CreateReportRequest(
                        "North Private Roster",
                        "Private to North Principal",
                        List.of(new ReportBlock("b1", ReportBlock.Kind.TABLE, "Students",
                                "SELECT sis_id, first_name FROM reporting.students_v ORDER BY sis_id")),
                        false));
        assertThatThrownBy(() -> reportService.getReport(ds, schoolAdminSouth, privateNorth.id()))
                .isInstanceOf(ReportException.class)
                .extracting(e -> ((ReportException) e).kind())
                .isEqualTo(ReportException.Kind.NOT_FOUND);

        // District-shared multi-block report executes under each viewer's own sis_query RBAC scope!
        BlockReport shared = reportService.createReport(
                ds,
                districtAdmin,
                new BlockReportService.CreateReportRequest(
                        "Enrollment Overview",
                        "Metric + table + chart blocks",
                        List.of(
                                new ReportBlock("m1", ReportBlock.Kind.METRIC, "Headcount",
                                        "SELECT COUNT(*) AS headcount FROM reporting.students_v"),
                                new ReportBlock("t1", ReportBlock.Kind.TABLE, "Roster",
                                        "SELECT sis_id, school_name FROM reporting.students_v ORDER BY sis_id"),
                                new ReportBlock("c1", ReportBlock.Kind.CHART, "By Grade",
                                        "SELECT grade_level, COUNT(*) AS n FROM reporting.students_v GROUP BY grade_level ORDER BY grade_level")),
                        true));

        ExecutedBlockReport asDistrictAdmin = reportService.executeReport(tenant, ds, districtAdmin, shared.id());
        assertThat(asDistrictAdmin.executedBlocks()).hasSize(3);
        assertThat(asDistrictAdmin.executedBlocks().get(0).rows()).containsExactly(Map.of("headcount", 3));
        assertThat(asDistrictAdmin.executedBlocks().get(1).rows()).hasSize(3);

        ExecutedBlockReport asNorthPrincipal = reportService.executeReport(tenant, ds, schoolAdminNorth, shared.id());
        assertThat(asNorthPrincipal.executedBlocks().get(0).rows()).containsExactly(Map.of("headcount", 2));
        assertThat(asNorthPrincipal.executedBlocks().get(1).rows())
                .extracting(r -> r.get("sis_id"))
                .containsExactly("N-101", "N-102");
    }

    @Test
    void scheduledEmailsRejectEveryStudentPiiProjectionWildcardAndCteSmuggling() throws SQLException {
        List<String> piiQueries = List.of(
                "SELECT first_name, last_name FROM reporting.students_v",
                "SELECT sis_id FROM reporting.students_v",
                "SELECT uic AS state_student_id FROM reporting.students_v",
                "SELECT first_name AS email, last_name AS birth_date FROM reporting.students_v",
                "SELECT * FROM reporting.students_v",
                "SELECT STRING_AGG(first_name, N',') AS names FROM reporting.students_v",
                "WITH c AS (SELECT first_name AS grade_level FROM reporting.students_v) "
                        + "SELECT grade_level, COUNT(*) AS n FROM c GROUP BY grade_level",
                "SELECT id, COUNT(*) AS n FROM reporting.students_v GROUP BY id");

        int idx = 0;
        for (String piiSql : piiQueries) {
            BlockReport report = reportService.createReport(
                    ds,
                    districtAdmin,
                    new BlockReportService.CreateReportRequest(
                            "PII Report " + (++idx),
                            null,
                            List.of(new ReportBlock("b1", ReportBlock.Kind.TABLE, "PII Block", piiSql)),
                            false));

            assertThatThrownBy(() -> scheduleService.createSchedule(
                            ds,
                            districtAdmin,
                            report.id(),
                            new ScheduledReportEmailService.CreateScheduleRequest(
                                    "0 7 * * 1-5", List.of("district_admin"))))
                    .as("Must reject PII scheduled email query: " + piiSql)
                    .isInstanceOf(ReportException.class)
                    .extracting(e -> ((ReportException) e).kind())
                    .isEqualTo(ReportException.Kind.PII_REJECTED);
        }

        assertThat(JdbcClient.create(ds)
                .sql("SELECT COUNT(*) FROM dbo.report_schedules")
                .query(Integer.class)
                .single()).isZero();
    }

    @Test
    void countOnlyAggregateAndPercentageSchedulesDispatchScopedSummariesWithZeroPii() {
        BlockReport countOnlyReport = reportService.createReport(
                ds,
                districtAdmin,
                new BlockReportService.CreateReportRequest(
                        "Daily Enrollment Summary",
                        "Counts and active percentage by school",
                        List.of(
                                new ReportBlock(
                                        "m1",
                                        ReportBlock.Kind.METRIC,
                                        "Total Students",
                                        "SELECT COUNT(*) AS student_count FROM reporting.students_v"),
                                new ReportBlock(
                                        "c1",
                                        ReportBlock.Kind.CHART,
                                        "Active Share by School",
                                        "SELECT school_name, COUNT(*) AS total_count, "
                                                + "CAST(100.0 * SUM(CASE WHEN status = N'active' THEN 1 ELSE 0 END) "
                                                + "/ NULLIF(COUNT(*), 0) AS DECIMAL(5,2)) AS active_pct "
                                                + "FROM reporting.students_v GROUP BY school_name ORDER BY school_name")),
                        true));

        ReportSchedule created = scheduleService.createSchedule(
                ds,
                districtAdmin,
                countOnlyReport.id(),
                new ScheduledReportEmailService.CreateScheduleRequest(
                        "0 12 * * *", List.of("district_admin", "school_admin")));
        assertThat(created.countOnlyVerified()).isTrue();
        assertThat(created.nextRunAt()).isEqualTo(Instant.parse("2026-10-05T12:00:00Z"));

        // Before 12:00Z, 0 schedules are due.
        List<CountOnlyReportEmail> captured = new ArrayList<>();
        assertThat(scheduleService.dispatchDueSchedules(
                tenant, ds, Instant.parse("2026-10-05T11:59:00Z"), captured::add)).isZero();
        assertThat(captured).isEmpty();

        // At 12:00Z, dispatches to 3 recipients (districtAdmin, schoolAdminNorth, schoolAdminSouth), each scoped!
        int dispatched = scheduleService.dispatchDueSchedules(
                tenant, ds, Instant.parse("2026-10-05T12:00:00Z"), captured::add);
        assertThat(dispatched).isEqualTo(3);
        assertThat(captured).hasSize(3);

        // Every group here has fewer than 10 students, so every count and percentage is suppressed before the
        // sender sees it; only the (non-identifying) school label survives.
        String hidden = CountOnlyReportEmail.SUPPRESSED_CELL;
        CountOnlyReportEmail toDistrictAdmin = captured.stream()
                .filter(e -> e.recipientUserId() == districtAdmin)
                .findFirst()
                .orElseThrow();
        assertThat(toDistrictAdmin.blockSummaries().get(0).rows())
                .containsExactly(Map.of("student_count", hidden));
        assertThat(toDistrictAdmin.blockSummaries().get(1).rows()).hasSize(2);
        assertThat(toDistrictAdmin.blockSummaries().get(1).rows())
                .allSatisfy(row -> {
                    assertThat(row.get("total_count")).isEqualTo(hidden);
                    assertThat(row.get("active_pct")).isEqualTo(hidden);
                });
        assertThat(toDistrictAdmin.blockSummaries().get(1).rows())
                .extracting(r -> r.get("school_name"))
                .containsExactly("North High", "South High");

        CountOnlyReportEmail toNorthAdmin = captured.stream()
                .filter(e -> e.recipientUserId() == schoolAdminNorth)
                .findFirst()
                .orElseThrow();
        assertThat(toNorthAdmin.blockSummaries().get(0).rows())
                .containsExactly(Map.of("student_count", hidden));
        assertThat(toNorthAdmin.blockSummaries().get(1).rows())
                .extracting(r -> r.get("school_name"))
                .containsExactly("North High");

        CountOnlyReportEmail toSouthAdmin = captured.stream()
                .filter(e -> e.recipientUserId() == schoolAdminSouth)
                .findFirst()
                .orElseThrow();
        assertThat(toSouthAdmin.blockSummaries().get(0).rows())
                .containsExactly(Map.of("student_count", hidden));
    }

    // ---- Helpers ----------------------------------------------------------------------------------------

    private static void assign(long userId, String roleKey, Long schoolId) throws SQLException {
        String schoolSql = schoolId == null ? "NULL" : schoolId.toString();
        execute("INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id) "
                + "SELECT " + userId + ", id, " + schoolSql + " FROM dbo.roles WHERE role_key = N'" + roleKey + "'");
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
