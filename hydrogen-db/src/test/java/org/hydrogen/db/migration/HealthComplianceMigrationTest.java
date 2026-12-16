package org.hydrogen.db.migration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import java.sql.Connection;
import java.sql.Date;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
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
 * Live SQL Server verification for {@code V070__health_mcir_waivers_and_emergency_stock_epinephrine.sql}:
 * permission dual-sync ({@code health.emergency_stock_manage} / {@code health.trained_staff_manage}),
 * {@code lhd_certificate_number} column and audit trigger on {@code dbo.health_immunization_waivers},
 * {@code dbo.health_emergency_stock_inventory}, {@code dbo.health_emergency_stock_administrations}
 * (nullable {@code student_id} and {@code THROW 51032} append-only immutability except
 * {@code reported_to_mde_on}), {@code dbo.health_trained_staff}, exact numeric types, zero
 * {@code ON DELETE CASCADE}, and explicit {@code sis_query} SQL error 229 denials.
 */
class HealthComplianceMigrationTest {

    private static final int PERMISSION_DENIED = 229;
    private static final int IMMUTABLE_STOCK_ADMIN = 51032;
    private static final Duration TIMEOUT = Duration.ofSeconds(30);

    private static final HydrogenMigrator MIGRATOR = new HydrogenMigrator();
    private static final SisQueryRunner RUNNER = new SisQueryRunner();

    private static String db;
    private static long schoolId;
    private static long schoolYearId;
    private static long studentId;
    private static long nurseUserId;

    @BeforeAll
    static void migrateAndSeed() throws SQLException {
        db = SharedSqlServer.createDatabase("health_compliance_v070");
        MIGRATOR.migrateDistrict(district(), dataSource());

        long districtId = insert(
                "INSERT INTO dbo.districts (slug, name) VALUES (N'hlth-v070', N'Health Compliance V070 District')");
        schoolId = insert(
                "INSERT INTO dbo.schools (district_id, name) VALUES (" + districtId + ", N'Oakridge Elementary')");
        schoolYearId = insert(
                "INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) "
                        + "VALUES (N'2026-27', '2026-08-25', '2027-06-12', 1)");
        studentId = insert(
                "INSERT INTO dbo.students (school_id, sis_id, first_name, last_name, grade_level, status) "
                        + "VALUES (" + schoolId + ", N'HC-1001', N'Maya', N'Solis', N'K', N'active')");

        nurseUserId = insert(
                "INSERT INTO dbo.users (email, display_name) VALUES (N'nurse@v070.test', N'Pat Nurse')");
        assignRole(nurseUserId, "school_nurse", null);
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
                        SELECT permission_key, area, sensitive, default_role_keys, sort_order
                        FROM dbo.permissions
                        WHERE sort_order IN (2700, 2710)
                        ORDER BY sort_order
                        """)) {
            while (rs.next()) {
                rows.add(rs.getString("permission_key") + "|" + rs.getString("area")
                        + "|" + rs.getBoolean("sensitive")
                        + "|" + rs.getString("default_role_keys")
                        + "|" + rs.getInt("sort_order"));
            }
        }
        assertThat(rows).containsExactly(
                "health.emergency_stock_manage|support|true|district_admin,school_admin,school_nurse|2700",
                "health.trained_staff_manage|support|true|district_admin,school_admin,school_nurse|2710");

        for (String perm : List.of("health.emergency_stock_manage", "health.trained_staff_manage")) {
            assertThat(roleHasPermission("district_admin", perm)).isTrue();
            assertThat(roleHasPermission("school_admin", perm)).isTrue();
            assertThat(roleHasPermission("school_nurse", perm)).isTrue();
            assertThat(roleHasPermission("teacher", perm)).isFalse();
            assertThat(roleHasPermission("registrar", perm)).isFalse();
        }
    }

    @Test
    void lhdCertificateNumberColumnAndWaiverAuditTriggerWork() throws Exception {
        try (Connection c = connect();
                Statement s = c.createStatement();
                ResultSet rs = s.executeQuery(
                        "SELECT COL_LENGTH(N'dbo.health_immunization_waivers', N'lhd_certificate_number')")) {
            assertThat(rs.next()).isTrue();
            assertThat(rs.getInt(1)).isEqualTo(160); // NVARCHAR(80) = 160 bytes
        }

        long waiverId = new ActorContextConnection(dataSource()).callAs(nurseUserId, conn -> {
            try (PreparedStatement ps = conn.prepareStatement("""
                    INSERT INTO dbo.health_immunization_waivers (
                        student_id, school_year_id, waiver_type, exempted_vaccine_groups_json,
                        lhd_certified, lhd_jurisdiction_code, lhd_certified_on, lhd_certificate_number,
                        effective_on, cohort_milestone, recorded_by_user_id
                    )
                    VALUES (?, ?, N'nonmedical_religious', N'["ALL"]', 1, N'MI-82', ?, N'MCIR-W-2026-00912', ?, N'kindergarten', ?)
                    """, Statement.RETURN_GENERATED_KEYS)) {
                ps.setLong(1, studentId);
                ps.setLong(2, schoolYearId);
                ps.setDate(3, Date.valueOf(LocalDate.of(2026, 8, 20)));
                ps.setDate(4, Date.valueOf(LocalDate.of(2026, 8, 20)));
                ps.setLong(5, nurseUserId);
                ps.executeUpdate();
                try (ResultSet keys = ps.getGeneratedKeys()) {
                    assertThat(keys.next()).isTrue();
                    return keys.getLong(1);
                }
            }
        });

        assertThat(auditColumns("health_immunization_waivers", waiverId, nurseUserId))
                .contains("lhd_certificate_number", "lhd_certified", "cohort_milestone");
    }

    @Test
    void stockAdministrationsAllowNullStudentIdAndEnforce51032Immutability() throws Exception {
        long invId = new ActorContextConnection(dataSource()).callAs(nurseUserId, conn -> {
            try (PreparedStatement ps = conn.prepareStatement("""
                    INSERT INTO dbo.health_emergency_stock_inventory (
                        school_id, agent_kind, lot_number, expires_on, location_label, quantity_on_hand, status, recorded_by_user_id
                    )
                    VALUES (?, N'epinephrine_adult', N'EPI-LOT-2026A', ?, N'Clinic Emergency Cabinet', 2, N'active', ?)
                    """, Statement.RETURN_GENERATED_KEYS)) {
                ps.setLong(1, schoolId);
                ps.setDate(2, Date.valueOf(LocalDate.of(2027, 9, 30)));
                ps.setLong(3, nurseUserId);
                ps.executeUpdate();
                try (ResultSet keys = ps.getGeneratedKeys()) {
                    assertThat(keys.next()).isTrue();
                    return keys.getLong(1);
                }
            }
        });

        long trainedId = new ActorContextConnection(dataSource()).callAs(nurseUserId, conn -> {
            try (PreparedStatement ps = conn.prepareStatement("""
                    INSERT INTO dbo.health_trained_staff (
                        school_id, user_id, training_kind, certified_on, expires_on, instructor_or_org, status
                    )
                    VALUES (?, ?, N'epinephrine_auto_injector', ?, ?, N'Wayne RESA Health Training', N'active')
                    """, Statement.RETURN_GENERATED_KEYS)) {
                ps.setLong(1, schoolId);
                ps.setLong(2, nurseUserId);
                ps.setDate(3, Date.valueOf(LocalDate.of(2026, 8, 1)));
                ps.setDate(4, Date.valueOf(LocalDate.of(2027, 8, 1)));
                ps.executeUpdate();
                try (ResultSet keys = ps.getGeneratedKeys()) {
                    assertThat(keys.next()).isTrue();
                    return keys.getLong(1);
                }
            }
        });

        // Insert with student_id = NULL (unknown student or campus visitor per MCL 380.1179a).
        long adminId = new ActorContextConnection(dataSource()).callAs(nurseUserId, conn -> {
            try (PreparedStatement ps = conn.prepareStatement("""
                    INSERT INTO dbo.health_emergency_stock_administrations (
                        school_id, student_id, stock_inventory_id, agent_kind, administered_at,
                        administered_by_user_id, known_prior_allergy, used_school_stock, dose_count,
                        ems_called_at, outcome_notes
                    )
                    VALUES (?, ?, ?, N'epinephrine_adult', ?, ?, 0, 1, 1, ?, N'Visitor anaphylaxis; EMS transported.')
                    """, Statement.RETURN_GENERATED_KEYS)) {
                ps.setLong(1, schoolId);
                ps.setNull(2, Types.BIGINT);
                ps.setLong(3, invId);
                ps.setTimestamp(4, Timestamp.valueOf(LocalDateTime.of(2026, 10, 12, 14, 15, 0)));
                ps.setLong(5, nurseUserId);
                ps.setTimestamp(6, Timestamp.valueOf(LocalDateTime.of(2026, 10, 12, 14, 16, 0)));
                ps.executeUpdate();
                try (ResultSet keys = ps.getGeneratedKeys()) {
                    assertThat(keys.next()).isTrue();
                    return keys.getLong(1);
                }
            }
        });
        assertThat(adminId).isPositive();

        // Setting reported_to_mde_on alone is allowed.
        execute("UPDATE dbo.health_emergency_stock_administrations SET reported_to_mde_on = '2026-10-15' WHERE id = " + adminId);

        // Mutating any other column fails with SQL Server error 51032.
        SQLException badUpdate = catchThrowableOfType(() -> execute(
                "UPDATE dbo.health_emergency_stock_administrations SET outcome_notes = N'Tampered' WHERE id = " + adminId),
                SQLException.class);
        assertThat((Throwable) badUpdate).isNotNull();
        assertThat(badUpdate.getErrorCode()).isEqualTo(IMMUTABLE_STOCK_ADMIN);

        // DELETE fails with SQL Server error 51032.
        SQLException badDelete = catchThrowableOfType(() -> execute(
                "DELETE FROM dbo.health_emergency_stock_administrations WHERE id = " + adminId),
                SQLException.class);
        assertThat((Throwable) badDelete).isNotNull();
        assertThat(badDelete.getErrorCode()).isEqualTo(IMMUTABLE_STOCK_ADMIN);

        assertThat(auditColumns("health_emergency_stock_inventory", invId, nurseUserId))
                .contains("agent_kind", "lot_number", "quantity_on_hand");
        assertThat(auditColumns("health_emergency_stock_administrations", adminId, nurseUserId))
                .contains("agent_kind", "used_school_stock", "dose_count");
        assertThat(auditColumns("health_trained_staff", trainedId, nurseUserId))
                .contains("training_kind", "certified_on", "expires_on");
    }

    @Test
    void sisQueryIsDeniedAllThreeV070BaseTables() {
        for (String tableName : List.of(
                "dbo.health_emergency_stock_inventory",
                "dbo.health_emergency_stock_administrations",
                "dbo.health_trained_staff")) {
            SisQueryException denied = catchThrowableOfType(
                    () -> RUNNER.queryAsUser(district(), nurseUserId, "SELECT TOP 1 * FROM " + tableName, TIMEOUT),
                    SisQueryException.class);
            assertThat(denied).as("sis_query must be denied on " + tableName).isNotNull();
            assertThat(denied.getCause()).isInstanceOf(SQLException.class);
            assertThat(((SQLException) denied.getCause()).getErrorCode()).isEqualTo(PERMISSION_DENIED);
        }
    }

    @Test
    void schemaUsesExactNumericTypesAndZeroDeleteCascade() throws SQLException {
        try (Connection c = connect(); Statement s = c.createStatement()) {
            try (ResultSet rs = s.executeQuery("""
                    SELECT COUNT(*)
                    FROM sys.columns col
                    JOIN sys.types t ON t.user_type_id = col.user_type_id
                    WHERE col.object_id IN (
                        OBJECT_ID(N'dbo.health_emergency_stock_inventory'),
                        OBJECT_ID(N'dbo.health_emergency_stock_administrations'),
                        OBJECT_ID(N'dbo.health_trained_staff')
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
                        OBJECT_ID(N'dbo.health_emergency_stock_inventory'),
                        OBJECT_ID(N'dbo.health_emergency_stock_administrations'),
                        OBJECT_ID(N'dbo.health_trained_staff')
                    )
                      AND delete_referential_action <> 0
                    """)) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getInt(1)).isZero();
            }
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
                        FROM dbo.role_permissions AS rp
                        JOIN dbo.roles AS r ON r.id = rp.role_id
                        WHERE r.role_key = ? AND rp.permission_key = ?
                        """)) {
            ps.setString(1, roleKey);
            ps.setString(2, permKey);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() && rs.getInt(1) > 0;
            }
        }
    }

    private static void assignRole(long userId, String roleKey, Long schoolIdVal) throws SQLException {
        try (Connection c = connect();
                PreparedStatement ps = c.prepareStatement("""
                        INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id, active)
                        SELECT ?, r.id, ?, 1 FROM dbo.roles AS r WHERE r.role_key = ?
                        """)) {
            ps.setLong(1, userId);
            if (schoolIdVal == null) {
                ps.setNull(2, Types.BIGINT);
            } else {
                ps.setLong(2, schoolIdVal);
            }
            ps.setString(3, roleKey);
            ps.executeUpdate();
        }
    }

    private static long insert(String sql) throws SQLException {
        try (Connection c = connect();
                Statement s = c.createStatement()) {
            s.executeUpdate(sql, Statement.RETURN_GENERATED_KEYS);
            try (ResultSet keys = s.getGeneratedKeys()) {
                assertThat(keys.next()).isTrue();
                return keys.getLong(1);
            }
        }
    }

    private static void execute(String sql) throws SQLException {
        try (Connection c = connect();
                Statement s = c.createStatement()) {
            s.executeUpdate(sql);
        }
    }

    private static Connection connect() throws SQLException {
        return DriverManager.getConnection(
                SharedSqlServer.jdbcUrl(db), SharedSqlServer.username(), SharedSqlServer.password());
    }

    private static DriverManagerDataSource dataSource() {
        return new DriverManagerDataSource(
                SharedSqlServer.jdbcUrl(db), SharedSqlServer.username(), SharedSqlServer.password());
    }

    private static TenantDescriptor district() {
        return new TenantDescriptor(
                "hlth-v070", "Health Compliance V070 District", Set.of("hlth-v070.test"),
                SharedSqlServer.jdbcUrl(db), null,
                SharedSqlServer.username(), SharedSqlServer.password(),
                null, null, TenantDescriptor.STATUS_ACTIVE);
    }
}
