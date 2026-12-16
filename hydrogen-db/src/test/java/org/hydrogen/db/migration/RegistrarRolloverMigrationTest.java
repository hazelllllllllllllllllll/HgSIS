package org.hydrogen.db.migration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.audit.ActorContextConnection;
import org.hydrogen.db.query.SisQueryRunner;
import org.hydrogen.db.query.SisQueryRunner.SisQueryException;
import org.hydrogen.db.test.SharedSqlServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

/**
 * Live SQL Server verification for {@code V055__registrar_rollover_and_records_transfer.sql}:
 * permission dual-sync (sort_order 2400-2420), exact numeric types, zero cascading deletes,
 * unique and check constraints, set-based {@code dbo.record_changes} audit triggers with
 * {@link ActorContextConnection}, and explicit {@code sis_query} SQL error {@code 229} denials
 * across all 4 base tables.
 */
class RegistrarRolloverMigrationTest {

    private static final int PERMISSION_DENIED = 229;
    private static final Duration TIMEOUT = Duration.ofSeconds(30);

    private static final HydrogenMigrator MIGRATOR = new HydrogenMigrator();
    private static final SisQueryRunner RUNNER = new SisQueryRunner();

    private static String db;
    private static long schoolElemId;
    private static long schoolMiddleId;
    private static long year2026Id;
    private static long year2027Id;
    private static long studentAId;
    private static long districtAdminId;
    private static long registrarId;

    @BeforeAll
    static void migrateAndSeed() throws SQLException {
        db = SharedSqlServer.createDatabase("registrar_v055");
        MIGRATOR.migrateDistrict(district(), dataSource());

        long districtId = insert("INSERT INTO dbo.districts (slug, name) VALUES (N'reg-v055', N'Registrar V055 District')");
        schoolElemId = insert("INSERT INTO dbo.schools (district_id, name, state_school_code) "
                + "VALUES (" + districtId + ", N'Oakridge Elementary', N'01010')");
        schoolMiddleId = insert("INSERT INTO dbo.schools (district_id, name, state_school_code) "
                + "VALUES (" + districtId + ", N'Oakridge Middle', N'01020')");
        year2026Id = insert("INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) "
                + "VALUES (N'2026-27', '2026-08-25', '2027-06-15', 1)");
        year2027Id = insert("INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) "
                + "VALUES (N'2027-28', '2027-08-24', '2028-06-14', 0)");
        studentAId = insert("INSERT INTO dbo.students (school_id, sis_id, first_name, last_name, grade_level, status) "
                + "VALUES (" + schoolElemId + ", N'REG-1001', N'Maya', N'Patel', N'05', N'active')");

        districtAdminId = insert("INSERT INTO dbo.users (email, display_name) VALUES (N'dadmin@v055.test', N'District Admin')");
        registrarId = insert("INSERT INTO dbo.users (email, display_name) VALUES (N'registrar@v055.test', N'Lead Registrar')");

        assignRole(districtAdminId, "district_admin", null);
        assignRole(registrarId, "registrar", null);
    }

    @AfterAll
    static void tearDown() {
        SharedSqlServer.dropDatabaseQuietly(db);
    }

    @Test
    void permissionsAreDualSyncedInPermissionsAndRolePermissions() throws SQLException {
        List<String> rows = new ArrayList<>();
        try (Connection c = connect();
                Statement s = c.createStatement();
                ResultSet rs = s.executeQuery("""
                        SELECT permission_key, area, default_role_keys, sort_order
                        FROM dbo.permissions
                        WHERE sort_order BETWEEN 2400 AND 2420
                        ORDER BY sort_order
                        """)) {
            while (rs.next()) {
                rows.add(rs.getString("permission_key") + "|" + rs.getString("area")
                        + "|" + rs.getString("default_role_keys") + "|" + rs.getInt("sort_order"));
            }
        }
        assertThat(rows).containsExactly(
                "registrar.rollover|enrollment|district_admin,registrar|2400",
                "registrar.records_transfer|enrollment|district_admin,registrar,school_admin,attendance_clerk|2410",
                "registrar.ca60_export|enrollment|district_admin,registrar,school_admin,counselor|2420");

        assertThat(roleHasPermission("district_admin", "registrar.rollover")).isTrue();
        assertThat(roleHasPermission("registrar", "registrar.rollover")).isTrue();
        assertThat(roleHasPermission("school_admin", "registrar.rollover")).isFalse();
        assertThat(roleHasPermission("teacher", "registrar.rollover")).isFalse();

        assertThat(roleHasPermission("district_admin", "registrar.records_transfer")).isTrue();
        assertThat(roleHasPermission("registrar", "registrar.records_transfer")).isTrue();
        assertThat(roleHasPermission("school_admin", "registrar.records_transfer")).isTrue();
        assertThat(roleHasPermission("attendance_clerk", "registrar.records_transfer")).isTrue();
        assertThat(roleHasPermission("counselor", "registrar.records_transfer")).isFalse();
        assertThat(roleHasPermission("teacher", "registrar.records_transfer")).isFalse();

        assertThat(roleHasPermission("district_admin", "registrar.ca60_export")).isTrue();
        assertThat(roleHasPermission("registrar", "registrar.ca60_export")).isTrue();
        assertThat(roleHasPermission("school_admin", "registrar.ca60_export")).isTrue();
        assertThat(roleHasPermission("counselor", "registrar.ca60_export")).isTrue();
        assertThat(roleHasPermission("attendance_clerk", "registrar.ca60_export")).isFalse();
        assertThat(roleHasPermission("teacher", "registrar.ca60_export")).isFalse();
    }

    @Test
    void schemaUsesExactNumericTypesAndZeroDeleteCascade() throws SQLException {
        try (Connection c = connect(); Statement s = c.createStatement()) {
            try (ResultSet rs = s.executeQuery("""
                    SELECT COUNT(*)
                    FROM sys.columns col
                    JOIN sys.types t ON t.user_type_id = col.user_type_id
                    WHERE col.object_id IN (
                        OBJECT_ID(N'dbo.school_feeder_rules'),
                        OBJECT_ID(N'dbo.rollover_runs'),
                        OBJECT_ID(N'dbo.rollover_student_decisions'),
                        OBJECT_ID(N'dbo.records_transfer_requests')
                    )
                      AND t.name IN (N'float', N'real')
                    """)) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getInt(1)).isZero();
            }
            try (ResultSet rs = s.executeQuery("""
                    SELECT COUNT(*)
                    FROM sys.foreign_keys
                    WHERE parent_object_id IN (
                        OBJECT_ID(N'dbo.school_feeder_rules'),
                        OBJECT_ID(N'dbo.rollover_runs'),
                        OBJECT_ID(N'dbo.rollover_student_decisions'),
                        OBJECT_ID(N'dbo.records_transfer_requests')
                    )
                      AND delete_referential_action <> 0
                    """)) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getInt(1)).isZero();
            }
        }
    }

    @Test
    void uniqueAndCheckConstraintsEnforceDataIntegrity() throws SQLException {
        long ruleId = insert("""
                INSERT INTO dbo.school_feeder_rules (from_school_id, from_grade, to_school_id, to_grade)
                VALUES (%d, N'05', %d, N'06')
                """.formatted(schoolElemId, schoolMiddleId));
        assertThat(ruleId).isPositive();

        // Duplicate (from_school_id, from_grade) rejected.
        SQLException dupRule = catchThrowableOfType(() -> insert("""
                INSERT INTO dbo.school_feeder_rules (from_school_id, from_grade, to_school_id, to_grade)
                VALUES (%d, N'05', %d, N'06')
                """.formatted(schoolElemId, schoolMiddleId)), SQLException.class);
        assertThat((Throwable) dupRule).isNotNull();

        // Same source and target school year rejected.
        SQLException sameYears = catchThrowableOfType(() -> insert("""
                INSERT INTO dbo.rollover_runs (source_school_year_id, target_school_year_id, status)
                VALUES (%d, %d, N'preview')
                """.formatted(year2026Id, year2026Id)), SQLException.class);
        assertThat((Throwable) sameYears).isNotNull();

        // Invalid rollover_runs status rejected.
        SQLException badRunStatus = catchThrowableOfType(() -> insert("""
                INSERT INTO dbo.rollover_runs (source_school_year_id, target_school_year_id, status)
                VALUES (%d, %d, N'archived')
                """.formatted(year2026Id, year2027Id)), SQLException.class);
        assertThat((Throwable) badRunStatus).isNotNull();

        long runId = insert("""
                INSERT INTO dbo.rollover_runs (source_school_year_id, target_school_year_id, status, total_students, created_by_user_id)
                VALUES (%d, %d, N'preview', 1, %d)
                """.formatted(year2026Id, year2027Id, registrarId));
        assertThat(runId).isPositive();

        // Invalid action in rollover_student_decisions rejected.
        SQLException badAction = catchThrowableOfType(() -> insert("""
                INSERT INTO dbo.rollover_student_decisions
                    (rollover_run_id, student_id, from_school_id, from_grade, action)
                VALUES (%d, %d, %d, N'05', N'expel')
                """.formatted(runId, studentAId, schoolElemId)), SQLException.class);
        assertThat((Throwable) badAction).isNotNull();

        long decId = insert("""
                INSERT INTO dbo.rollover_student_decisions
                    (rollover_run_id, student_id, from_school_id, from_grade, action, target_school_id, target_grade)
                VALUES (%d, %d, %d, N'05', N'promote', %d, N'06')
                """.formatted(runId, studentAId, schoolElemId, schoolMiddleId));
        assertThat(decId).isPositive();

        // Duplicate (rollover_run_id, student_id) rejected.
        SQLException dupDec = catchThrowableOfType(() -> insert("""
                INSERT INTO dbo.rollover_student_decisions
                    (rollover_run_id, student_id, from_school_id, from_grade, action)
                VALUES (%d, %d, %d, N'05', N'retain')
                """.formatted(runId, studentAId, schoolElemId)), SQLException.class);
        assertThat((Throwable) dupDec).isNotNull();

        // due_date < requested_date rejected in records_transfer_requests.
        SQLException badDates = catchThrowableOfType(() -> insert("""
                INSERT INTO dbo.records_transfer_requests
                    (student_id, school_id, direction, partner_district_name, requested_date, due_date, status)
                VALUES (%d, %d, N'outbound', N'Lakeshore Public Schools', '2026-10-15', '2026-10-10', N'requested')
                """.formatted(studentAId, schoolElemId)), SQLException.class);
        assertThat((Throwable) badDates).isNotNull();

        // Invalid direction rejected.
        SQLException badDirection = catchThrowableOfType(() -> insert("""
                INSERT INTO dbo.records_transfer_requests
                    (student_id, school_id, direction, partner_district_name, requested_date, due_date, status)
                VALUES (%d, %d, N'internal', N'Lakeshore Public Schools', '2026-10-15', '2026-10-29', N'requested')
                """.formatted(studentAId, schoolElemId)), SQLException.class);
        assertThat((Throwable) badDirection).isNotNull();
    }

    @Test
    void auditTriggersLogRecordChangesWithActorContextAcrossAllFourTables() throws Exception {
        long ruleId = new ActorContextConnection(dataSource()).callAs(registrarId, conn -> {
            try (PreparedStatement ps = conn.prepareStatement("""
                    INSERT INTO dbo.school_feeder_rules (from_school_id, from_grade, to_school_id, to_grade)
                    VALUES (?, N'04', ?, N'05')
                    """, Statement.RETURN_GENERATED_KEYS)) {
                ps.setLong(1, schoolElemId);
                ps.setLong(2, schoolElemId);
                ps.executeUpdate();
                try (ResultSet keys = ps.getGeneratedKeys()) {
                    assertThat(keys.next()).isTrue();
                    return keys.getLong(1);
                }
            }
        });

        long runId = new ActorContextConnection(dataSource()).callAs(registrarId, conn -> {
            try (PreparedStatement ps = conn.prepareStatement("""
                    INSERT INTO dbo.rollover_runs
                        (source_school_year_id, target_school_year_id, status, total_students, created_by_user_id)
                    VALUES (?, ?, N'preview', 1, ?)
                    """, Statement.RETURN_GENERATED_KEYS)) {
                ps.setLong(1, year2026Id);
                ps.setLong(2, year2027Id);
                ps.setLong(3, registrarId);
                ps.executeUpdate();
                try (ResultSet keys = ps.getGeneratedKeys()) {
                    assertThat(keys.next()).isTrue();
                    return keys.getLong(1);
                }
            }
        });

        long decId = new ActorContextConnection(dataSource()).callAs(registrarId, conn -> {
            try (PreparedStatement ps = conn.prepareStatement("""
                    INSERT INTO dbo.rollover_student_decisions
                        (rollover_run_id, student_id, from_school_id, from_grade, action, target_school_id, target_grade, note)
                    VALUES (?, ?, ?, N'05', N'promote', ?, N'06', N'Feeder match')
                    """, Statement.RETURN_GENERATED_KEYS)) {
                ps.setLong(1, runId);
                ps.setLong(2, studentAId);
                ps.setLong(3, schoolElemId);
                ps.setLong(4, schoolMiddleId);
                ps.executeUpdate();
                try (ResultSet keys = ps.getGeneratedKeys()) {
                    assertThat(keys.next()).isTrue();
                    return keys.getLong(1);
                }
            }
        });

        long reqId = new ActorContextConnection(dataSource()).callAs(registrarId, conn -> {
            try (PreparedStatement ps = conn.prepareStatement("""
                    INSERT INTO dbo.records_transfer_requests
                        (student_id, school_id, direction, partner_district_name, partner_district_code,
                         requested_date, due_date, status, tracking_note, created_by_user_id)
                    VALUES (?, ?, N'outbound', N'Grand Haven Area Public Schools', N'70010',
                            '2026-10-01', '2026-10-15', N'requested', N'Initial CA-60 request', ?)
                    """, Statement.RETURN_GENERATED_KEYS)) {
                ps.setLong(1, studentAId);
                ps.setLong(2, schoolElemId);
                ps.setLong(3, registrarId);
                ps.executeUpdate();
                try (ResultSet keys = ps.getGeneratedKeys()) {
                    assertThat(keys.next()).isTrue();
                    return keys.getLong(1);
                }
            }
        });

        assertThat(auditColumns("school_feeder_rules", ruleId, registrarId))
                .contains("from_school_id", "from_grade", "to_school_id", "to_grade");
        assertThat(auditColumns("rollover_runs", runId, registrarId))
                .contains("source_school_year_id", "target_school_year_id", "status");
        assertThat(auditColumns("rollover_student_decisions", decId, registrarId))
                .contains("action", "target_school_id", "target_grade", "note");
        assertThat(auditColumns("records_transfer_requests", reqId, registrarId))
                .contains("direction", "partner_district_name", "due_date", "status");
    }

    @Test
    void sisQueryIsDeniedAllFourBaseTablesWithError229() {
        for (String tableName : List.of(
                "dbo.school_feeder_rules",
                "dbo.rollover_runs",
                "dbo.rollover_student_decisions",
                "dbo.records_transfer_requests")) {
            SisQueryException denied = catchThrowableOfType(
                    () -> RUNNER.queryAsUser(district(), districtAdminId, "SELECT TOP 1 * FROM " + tableName, TIMEOUT),
                    SisQueryException.class);
            assertThat(denied).as("sis_query must be denied on " + tableName).isNotNull();
            assertThat(denied.getCause()).isInstanceOf(SQLException.class);
            assertThat(((SQLException) denied.getCause()).getErrorCode()).isEqualTo(PERMISSION_DENIED);
        }
    }

    private static List<String> auditColumns(String tableName, long recordId, long expectedActorId) throws SQLException {
        List<String> cols = new ArrayList<>();
        try (Connection c = connect();
                PreparedStatement ps = c.prepareStatement("""
                        SELECT column_name, actor_user_id
                        FROM dbo.record_changes
                        WHERE table_name = ? AND record_id = ?
                        """)) {
            ps.setString(1, tableName);
            ps.setLong(2, recordId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    if (rs.getLong("actor_user_id") == expectedActorId) {
                        cols.add(rs.getString("column_name"));
                    }
                }
            }
        }
        return cols;
    }

    private static boolean roleHasPermission(String roleKey, String permKey) throws SQLException {
        try (Connection c = connect();
                PreparedStatement ps = c.prepareStatement("""
                        SELECT COUNT(*)
                        FROM dbo.role_permissions rp
                        JOIN dbo.roles r ON r.id = rp.role_id
                        WHERE r.role_key = ? AND rp.permission_key = ?
                        """)) {
            ps.setString(1, roleKey);
            ps.setString(2, permKey);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() && rs.getInt(1) > 0;
            }
        }
    }

    private static void assignRole(long userId, String roleKey, Long schoolId) throws SQLException {
        try (Connection c = connect();
                PreparedStatement ps = c.prepareStatement("""
                        INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id, active)
                        SELECT ?, id, ?, 1 FROM dbo.roles WHERE role_key = ?
                        """)) {
            ps.setLong(1, userId);
            if (schoolId == null) {
                ps.setNull(2, java.sql.Types.BIGINT);
            } else {
                ps.setLong(2, schoolId);
            }
            ps.setString(3, roleKey);
            ps.executeUpdate();
        }
    }

    private static DriverManagerDataSource dataSource() {
        return new DriverManagerDataSource(
                SharedSqlServer.jdbcUrl(db), SharedSqlServer.username(), SharedSqlServer.password());
    }

    private static TenantDescriptor district() {
        return new TenantDescriptor(
                "reg-v055", "Registrar V055 District", Set.of("reg-v055.test"),
                SharedSqlServer.jdbcUrl(db), null,
                SharedSqlServer.username(), SharedSqlServer.password(),
                null, null, TenantDescriptor.STATUS_ACTIVE);
    }

    private static Connection connect() throws SQLException {
        return DriverManager.getConnection(
                SharedSqlServer.jdbcUrl(db), SharedSqlServer.username(), SharedSqlServer.password());
    }

    private static long insert(String sql) throws SQLException {
        try (Connection c = connect();
                PreparedStatement ps = c.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS)) {
            ps.executeUpdate();
            try (ResultSet keys = ps.getGeneratedKeys()) {
                assertThat(keys.next()).isTrue();
                return keys.getLong(1);
            }
        }
    }
}
