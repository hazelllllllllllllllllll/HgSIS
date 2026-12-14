package org.hydrogen.db.migration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.audit.ActorContextConnection;
import org.hydrogen.db.query.SisQueryResult;
import org.hydrogen.db.query.SisQueryRunner;
import org.hydrogen.db.query.SisQueryRunner.SisQueryException;
import org.hydrogen.db.test.SharedSqlServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

/**
 * Live SQL Server verification for {@code V040__calendar_and_academic_setup.sql}:
 * permissions dual-seeding ({@code 2000}–{@code 2030}), {@code dbo.calendar_days} widening + 10 day types +
 * waiver/attendance constraints, {@code dbo.attendance_codes.counts_toward_truancy} backfill,
 * {@code dbo.district_calendar_policies} singleton constraint, set-based {@code dbo.record_changes} audit triggers,
 * explicit {@code DENY} to {@code sis_query}, and ownership-chained {@code reporting_calendar.*} views.
 */
class CalendarAndAcademicSetupMigrationTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(30);
    private static final int PERMISSION_DENIED = 229;
    private static final int CHECK_OR_FK_VIOLATION = 547;

    private static final HydrogenMigrator MIGRATOR = new HydrogenMigrator();
    private static final SisQueryRunner RUNNER = new SisQueryRunner();

    private static String db;
    private static long districtId;
    private static long schoolId;
    private static long schoolYearId;
    private static long districtAdminId;
    private static long pupilAccountantId;
    private static long teacherId;
    private static int seq;

    @BeforeAll
    static void migrateAndSeed() throws SQLException {
        db = SharedSqlServer.createDatabase("v040_cal_setup");
        MIGRATOR.migrateDistrict(district(db), dataSource());

        districtId = insert("INSERT INTO dbo.districts (slug, name) VALUES (N'v040', N'V040 Test District')");
        schoolId = insert("INSERT INTO dbo.schools (district_id, name) VALUES (" + districtId + ", N'Pine Ridge High')");
        schoolYearId = insert("INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) "
                + "VALUES (N'2026-27', '2026-07-01', '2027-06-30', 1)");

        districtAdminId = createUser("admin", "district_admin", null);
        pupilAccountantId = createUser("pupil-acct", "pupil_accountant", null);
        teacherId = createUser("teacher", "teacher", schoolId);
    }

    @AfterAll
    static void dropDatabase() {
        SharedSqlServer.dropDatabaseQuietly(db);
    }

    @Test
    void permissionsAndRolePermissionsAreDualSeededInSortOrder2000To2030() throws SQLException {
        Map<String, List<String>> expected = Map.of(
                "calendar.view", List.of("attendance_clerk", "district_admin", "pupil_accountant", "registrar", "school_admin"),
                "calendar.manage", List.of("district_admin", "school_admin"),
                "academics.grading_setup", List.of("district_admin", "registrar", "school_admin"),
                "academics.attendance_codes", List.of("district_admin", "school_admin"));

        List<String> keys = strings("SELECT permission_key FROM dbo.permissions WHERE sort_order BETWEEN 2000 AND 2040 ORDER BY sort_order");
        assertThat(keys).containsExactly(
                "calendar.view", "calendar.manage", "academics.grading_setup", "academics.attendance_codes");

        for (Map.Entry<String, List<String>> entry : expected.entrySet()) {
            String permKey = entry.getKey();
            String defaultRolesCsv = String.valueOf(scalar(
                    "SELECT default_role_keys FROM dbo.permissions WHERE permission_key = N'" + permKey + "'"));
            List<String> csvRoles = List.of(defaultRolesCsv.split(",")).stream().map(String::trim).sorted().toList();
            assertThat(csvRoles).as("default_role_keys for %s", permKey).isEqualTo(entry.getValue());

            List<String> assignedRoles = strings("""
                    SELECT r.role_key
                    FROM dbo.role_permissions AS rp
                    JOIN dbo.roles AS r ON r.id = rp.role_id
                    WHERE rp.permission_key = N'%s'
                    ORDER BY r.role_key
                    """.formatted(permKey));
            assertThat(assignedRoles).as("role_permissions for %s", permKey).isEqualTo(entry.getValue());
        }
    }

    @Test
    void calendarDaysWideningAllTenDayTypesAndCheckConstraintsWork() throws SQLException {
        int maxLen = ((Number) scalar("""
                SELECT c.max_length / 2
                FROM sys.columns AS c
                WHERE c.object_id = OBJECT_ID(N'dbo.calendar_days') AND c.name = N'day_type'
                """)).intValue();
        assertThat(maxLen).isEqualTo(32);

        // 21-character 'early_release_weather' inserts cleanly along with all 10 allowed day types.
        List<String> allTypes = List.of(
                "instructional", "half_day", "no_school", "staff_only", "count_day",
                "forgiven_weather", "forgiven_waiver", "delayed_start",
                "early_release_weather", "pd_counted");

        int day = 1;
        for (String dayType : allTypes) {
            String waiverSql = "forgiven_waiver".equals(dayType) ? "'2027-02-15'" : "NULL";
            String dateStr = String.format("2027-01-%02d", day++);
            long id = insert("""
                    INSERT INTO dbo.calendar_days
                        (school_year_id, school_id, calendar_date, day_type, instructional_minutes,
                         forgiven_reason, waiver_approved_on, attendance_pct_snapshot)
                    VALUES (%d, %d, '%s', N'%s', 375, N'Test %s', %s, 94.25)
                    """.formatted(schoolYearId, schoolId, dateStr, dayType, dayType, waiverSql));
            assertThat(id).isPositive();
        }

        // Rejects waiver_approved_on when day_type is not forgiven_waiver.
        assertThat(errorCode("""
                INSERT INTO dbo.calendar_days
                    (school_year_id, school_id, calendar_date, day_type, waiver_approved_on)
                VALUES (%d, %d, '2027-02-01', N'forgiven_weather', '2027-02-02')
                """.formatted(schoolYearId, schoolId))).isEqualTo(CHECK_OR_FK_VIOLATION);

        // Rejects out-of-range attendance_pct_snapshot.
        assertThat(errorCode("""
                INSERT INTO dbo.calendar_days
                    (school_year_id, school_id, calendar_date, day_type, attendance_pct_snapshot)
                VALUES (%d, %d, '2027-02-02', N'instructional', 101.00)
                """.formatted(schoolYearId, schoolId))).isEqualTo(CHECK_OR_FK_VIOLATION);
    }

    @Test
    void districtCalendarPoliciesSingletonAndExactNumericTypesAreEnforced() throws SQLException {
        assertThat(((Number) scalar("SELECT required_instructional_days FROM dbo.district_calendar_policies WHERE id = 1")).intValue())
                .isEqualTo(180);
        assertThat((BigDecimal) scalar("SELECT required_instructional_hours FROM dbo.district_calendar_policies WHERE id = 1"))
                .isEqualByComparingTo("1098.00");
        assertThat(((Number) scalar("SELECT max_forgiven_days FROM dbo.district_calendar_policies WHERE id = 1")).intValue())
                .isEqualTo(6);
        assertThat(((Number) scalar("SELECT max_waiver_days FROM dbo.district_calendar_policies WHERE id = 1")).intValue())
                .isEqualTo(3);
        assertThat((BigDecimal) scalar("SELECT min_daily_attendance_pct FROM dbo.district_calendar_policies WHERE id = 1"))
                .isEqualByComparingTo("75.00");

        // Singleton CHECK (id = 1) rejects id = 2.
        assertThat(errorCode("INSERT INTO dbo.district_calendar_policies (id) VALUES (2)"))
                .isEqualTo(CHECK_OR_FK_VIOLATION);

        // Zero FLOAT or REAL columns on V040 tables/columns.
        int floatCols = ((Number) scalar("""
                SELECT COUNT(*)
                FROM sys.columns AS c
                JOIN sys.types AS t ON t.user_type_id = c.user_type_id
                WHERE c.object_id IN (OBJECT_ID(N'dbo.district_calendar_policies'), OBJECT_ID(N'dbo.calendar_days'))
                  AND t.name IN (N'float', N'real')
                """)).intValue();
        assertThat(floatCols).isZero();
    }

    @Test
    void attendanceCodesTruancyBackfillMarksUnexcusedOnly() throws SQLException {
        boolean unexcused = (Boolean) scalar(
                "SELECT counts_toward_truancy FROM dbo.attendance_codes WHERE code = N'A'");
        boolean present = (Boolean) scalar(
                "SELECT counts_toward_truancy FROM dbo.attendance_codes WHERE code = N'P'");
        boolean excused = (Boolean) scalar(
                "SELECT counts_toward_truancy FROM dbo.attendance_codes WHERE code = N'E'");
        assertThat(unexcused).isTrue();
        assertThat(present).isFalse();
        assertThat(excused).isFalse();
    }

    @Test
    void recordChangesTriggersAuditMutationsWithActorUserId() throws SQLException {
        ActorContextConnection actorConn = new ActorContextConnection(dataSource());
        actorConn.runAs(districtAdminId, conn -> {
            try (Statement s = conn.createStatement()) {
                s.executeUpdate("UPDATE dbo.district_calendar_policies SET default_full_day_minutes = 390, updated_by_user_id = "
                        + districtAdminId + " WHERE id = 1");
            }
        });

        List<String> policyAudit = strings("""
                SELECT CONCAT(operation, ':', column_name, ':', ISNULL(old_value, 'null'), '->', ISNULL(new_value, 'null'), ':', ISNULL(CAST(actor_user_id AS NVARCHAR(20)), 'null'))
                FROM dbo.record_changes
                WHERE table_name = N'district_calendar_policies' AND record_id = 1
                ORDER BY id
                """);
        assertThat(policyAudit).contains("UPDATE:default_full_day_minutes:375->390:" + districtAdminId);

        long dayId = actorConn.callAs(districtAdminId, conn -> insertWith(conn, """
                INSERT INTO dbo.calendar_days (school_year_id, school_id, calendar_date, day_type, instructional_minutes)
                VALUES (%d, NULL, '2027-03-10', N'forgiven_weather', 390)
                """.formatted(schoolYearId)));
        List<String> dayAudit = strings("""
                SELECT CONCAT(operation, ':', column_name, ':', ISNULL(new_value, 'null'), ':', ISNULL(CAST(actor_user_id AS NVARCHAR(20)), 'null'))
                FROM dbo.record_changes
                WHERE table_name = N'calendar_days' AND record_id = %d
                """.formatted(dayId));
        assertThat(dayAudit).contains("INSERT:day_type:forgiven_weather:" + districtAdminId);
    }

    @Test
    void sisQueryIsDeniedBaseTableAndScopedOnReportingCalendarViews() throws SQLException {
        // Direct read on base table dbo.district_calendar_policies must fail with SQL Server error 229.
        SisQueryException baseDenied = catchThrowableOfType(
                () -> RUNNER.queryAsUser(district(db), districtAdminId,
                        "SELECT * FROM dbo.district_calendar_policies", TIMEOUT),
                SisQueryException.class);
        assertThat(baseDenied).isNotNull();
        assertThat(baseDenied.sqlErrorCode()).isEqualTo(PERMISSION_DENIED);

        // Direct read on sis_internal.has_calendar_view_access must also be denied.
        SisQueryException tvfDenied = catchThrowableOfType(
                () -> RUNNER.queryAsUser(district(db), districtAdminId,
                        "SELECT * FROM sis_internal.has_calendar_view_access()", TIMEOUT),
                SisQueryException.class);
        assertThat(tvfDenied).isNotNull();
        assertThat(tvfDenied.sqlErrorCode()).isEqualTo(PERMISSION_DENIED);

        // Authorized user (pupil_accountant holds calendar.view) reads reporting_calendar views cleanly.
        SisQueryResult policyRes = RUNNER.queryAsUser(
                district(db), pupilAccountantId,
                "SELECT required_instructional_days, required_instructional_hours FROM reporting_calendar.district_calendar_policies_v",
                TIMEOUT);
        assertThat(policyRes.rows()).hasSize(1);
        assertThat(((Number) policyRes.rows().getFirst().get("required_instructional_days")).intValue()).isEqualTo(180);

        SisQueryResult daysRes = RUNNER.queryAsUser(
                district(db), districtAdminId,
                "SELECT day_type FROM reporting_calendar.calendar_days_v",
                TIMEOUT);
        assertThat(daysRes.rows()).isNotEmpty();

        // Teacher lacks calendar.view/calendar.manage/district.settings -> sees 0 rows (fail-closed).
        SisQueryResult teacherPolicy = RUNNER.queryAsUser(
                district(db), teacherId,
                "SELECT id FROM reporting_calendar.district_calendar_policies_v",
                TIMEOUT);
        assertThat(teacherPolicy.rows()).isEmpty();

        SisQueryResult teacherDays = RUNNER.queryAsUser(
                district(db), teacherId,
                "SELECT id FROM reporting_calendar.calendar_days_v",
                TIMEOUT);
        assertThat(teacherDays.rows()).isEmpty();
    }

    private static long createUser(String prefix, String roleKey, Long schoolId) throws SQLException {
        long userId = insert("INSERT INTO dbo.users (email, display_name, status) VALUES (N'"
                + prefix + "-" + (++seq) + "@v040.test', N'" + prefix + "', N'active')");
        String schoolSql = schoolId == null ? "NULL" : String.valueOf(schoolId);
        execute("INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id, active) "
                + "SELECT " + userId + ", id, " + schoolSql + ", 1 FROM dbo.roles WHERE role_key = N'" + roleKey + "'");
        return userId;
    }

    private static int errorCode(String sql) throws SQLException {
        try (Connection c = connect(); Statement s = c.createStatement()) {
            s.execute(sql);
        } catch (SQLException ex) {
            return ex.getErrorCode();
        }
        throw new AssertionError("Expected SQL Server to reject: " + sql);
    }

    private static List<String> strings(String sql) throws SQLException {
        List<String> values = new ArrayList<>();
        try (Connection c = connect(); Statement s = c.createStatement(); ResultSet rs = s.executeQuery(sql)) {
            while (rs.next()) {
                values.add(rs.getString(1));
            }
        }
        return values;
    }

    private static Object scalar(String sql) throws SQLException {
        try (Connection c = connect(); Statement s = c.createStatement(); ResultSet rs = s.executeQuery(sql)) {
            assertThat(rs.next()).as("row from: " + sql).isTrue();
            return rs.getObject(1);
        }
    }

    private static void execute(String sql) throws SQLException {
        try (Connection c = connect(); Statement s = c.createStatement()) {
            s.execute(sql);
        }
    }

    private static long insert(String sql) throws SQLException {
        try (Connection c = connect()) {
            return insertWith(c, sql);
        }
    }

    private static long insertWith(Connection c, String sql) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS)) {
            ps.executeUpdate();
            try (ResultSet keys = ps.getGeneratedKeys()) {
                assertThat(keys.next()).isTrue();
                return keys.getLong(1);
            }
        }
    }

    private static Connection connect() throws SQLException {
        return DriverManager.getConnection(SharedSqlServer.jdbcUrl(db), SharedSqlServer.username(), SharedSqlServer.password());
    }

    private static DriverManagerDataSource dataSource() {
        return new DriverManagerDataSource(
                SharedSqlServer.jdbcUrl(db), SharedSqlServer.username(), SharedSqlServer.password());
    }

    private static TenantDescriptor district(String database) {
        return new TenantDescriptor(
                "v040", "V040 Test District", Set.of("v040.test"), SharedSqlServer.jdbcUrl(database), null,
                SharedSqlServer.username(), SharedSqlServer.password(), null, null, TenantDescriptor.STATUS_ACTIVE);
    }
}
