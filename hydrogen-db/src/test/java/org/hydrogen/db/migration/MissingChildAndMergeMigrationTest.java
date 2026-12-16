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
import java.time.Duration;
import java.time.LocalDate;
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
 * Live SQL Server verification for {@code V067__missing_child_flags_and_identity_verification.sql}:
 * permission dual-sync ({@code registrar.missing_child_manage}, sort_order 2650),
 * {@code dbo.student_missing_child_flags} filtered unique active index ({@code ux_missing_child_active_student}),
 * {@code dbo.missing_child_request_alerts}, {@code dbo.student_identity_verifications}, exact numeric types,
 * zero {@code ON DELETE CASCADE}, set-based {@code dbo.record_changes} triggers with
 * {@link ActorContextConnection}, and explicit {@code sis_query} SQL error 229 denials.
 */
class MissingChildAndMergeMigrationTest {

    private static final int PERMISSION_DENIED = 229;
    private static final Duration TIMEOUT = Duration.ofSeconds(30);

    private static final HydrogenMigrator MIGRATOR = new HydrogenMigrator();
    private static final SisQueryRunner RUNNER = new SisQueryRunner();

    private static String db;
    private static long schoolId;
    private static long studentOneId;
    private static long studentTwoId;
    private static long registrarUserId;

    @BeforeAll
    static void migrateAndSeed() throws SQLException {
        db = SharedSqlServer.createDatabase("missing_child_v067");
        MIGRATOR.migrateDistrict(district(), dataSource());

        long districtId = insert(
                "INSERT INTO dbo.districts (slug, name) VALUES (N'mc-v067', N'Missing Child V067 District')");
        schoolId = insert(
                "INSERT INTO dbo.schools (district_id, name) VALUES (" + districtId + ", N'Riverview Elementary')");
        studentOneId = insert(
                "INSERT INTO dbo.students (school_id, sis_id, first_name, last_name, grade_level, status) "
                        + "VALUES (" + schoolId + ", N'MC-1001', N'Ava', N'Morris', N'04', N'active')");
        studentTwoId = insert(
                "INSERT INTO dbo.students (school_id, sis_id, first_name, last_name, grade_level, status) "
                        + "VALUES (" + schoolId + ", N'MC-1002', N'Eli', N'Sanders', N'05', N'active')");

        registrarUserId = insert(
                "INSERT INTO dbo.users (email, display_name) VALUES (N'registrar@v067.test', N'Jamie Registrar')");
        assignRole(registrarUserId, "registrar", null);
    }

    @AfterAll
    static void tearDown() {
        SharedSqlServer.dropDatabaseQuietly(db);
    }

    @Test
    void permissionIsDualSyncedInPermissionsAndRolePermissions() throws SQLException {
        List<String> rows = new ArrayList<>();
        try (Connection c = connect();
                Statement s = c.createStatement();
                ResultSet rs = s.executeQuery("""
                        SELECT permission_key, area, label, sensitive, default_role_keys, sort_order
                        FROM dbo.permissions
                        WHERE sort_order = 2650
                        """)) {
            while (rs.next()) {
                rows.add(rs.getString("permission_key") + "|" + rs.getString("area")
                        + "|" + rs.getBoolean("sensitive")
                        + "|" + rs.getString("default_role_keys")
                        + "|" + rs.getInt("sort_order"));
            }
        }
        assertThat(rows).containsExactly(
                "registrar.missing_child_manage|enrollment|true|district_admin,registrar,school_admin|2650");

        assertThat(roleHasPermission("district_admin", "registrar.missing_child_manage")).isTrue();
        assertThat(roleHasPermission("registrar", "registrar.missing_child_manage")).isTrue();
        assertThat(roleHasPermission("school_admin", "registrar.missing_child_manage")).isTrue();
        assertThat(roleHasPermission("teacher", "registrar.missing_child_manage")).isFalse();
        assertThat(roleHasPermission("attendance_clerk", "registrar.missing_child_manage")).isFalse();
    }

    @Test
    void missingChildUniqueActiveIndexAndCheckConstraintsAreEnforced() throws SQLException {
        // Verify filtered unique index exists.
        try (Connection c = connect();
                Statement s = c.createStatement();
                ResultSet rs = s.executeQuery("""
                        SELECT is_unique, has_filter
                        FROM sys.indexes
                        WHERE object_id = OBJECT_ID(N'dbo.student_missing_child_flags')
                          AND name = N'ux_missing_child_active_student'
                        """)) {
            assertThat(rs.next()).isTrue();
            assertThat(rs.getBoolean("is_unique")).isTrue();
            assertThat(rs.getBoolean("has_filter")).isTrue();
        }

        // First active missing-child hold succeeds.
        long flagId = insert("""
                INSERT INTO dbo.student_missing_child_flags
                    (student_id, law_enforcement_agency, agency_phone, case_reference, flagged_on, status, recorded_by_user_id)
                VALUES (%d, N'Michigan State Police', N'517-555-0199', N'MSP-2026-8841', '2026-10-01', N'active', %d)
                """.formatted(studentOneId, registrarUserId));
        assertThat(flagId).isPositive();

        // Second concurrent active hold for the same student is rejected by ux_missing_child_active_student.
        SQLException duplicateActive = catchThrowableOfType(() -> insert("""
                INSERT INTO dbo.student_missing_child_flags
                    (student_id, law_enforcement_agency, agency_phone, case_reference, flagged_on, status, recorded_by_user_id)
                VALUES (%d, N'County Sheriff Department', N'313-555-0144', N'CSD-2026-9910', '2026-10-02', N'active', %d)
                """.formatted(studentOneId, registrarUserId)), SQLException.class);
        assertThat((Throwable) duplicateActive).isNotNull();

        // Invalid status rejected by ck_smcf_status.
        SQLException invalidStatus = catchThrowableOfType(() -> insert("""
                INSERT INTO dbo.student_missing_child_flags
                    (student_id, law_enforcement_agency, agency_phone, case_reference, flagged_on, status)
                VALUES (%d, N'Michigan State Police', N'517-555-0199', N'MSP-2026-9999', '2026-10-02', N'paused')
                """.formatted(studentTwoId)), SQLException.class);
        assertThat((Throwable) invalidStatus).isNotNull();

        // Transitioning first hold to cancelled_pending_removal allows a subsequent active hold if re-issued.
        execute("""
                UPDATE dbo.student_missing_child_flags
                SET status = N'cancelled_pending_removal',
                    cancellation_received_on = '2026-10-05',
                    removal_due_on = '2026-10-12'
                WHERE id = %d
                """.formatted(flagId));

        long secondFlagId = insert("""
                INSERT INTO dbo.student_missing_child_flags
                    (student_id, law_enforcement_agency, agency_phone, case_reference, flagged_on, status, recorded_by_user_id)
                VALUES (%d, N'Michigan State Police', N'517-555-0199', N'MSP-2026-8842', '2026-10-06', N'active', %d)
                """.formatted(studentOneId, registrarUserId));
        assertThat(secondFlagId).isGreaterThan(flagId);

        // Invalid proof_kind rejected by ck_siv_proof_kind.
        SQLException invalidProof = catchThrowableOfType(() -> insert("""
                INSERT INTO dbo.student_identity_verifications
                    (student_id, enrollment_date, proof_kind, thirty_day_due_on)
                VALUES (%d, '2026-09-01', N'utility_bill', '2026-10-01')
                """.formatted(studentTwoId)), SQLException.class);
        assertThat((Throwable) invalidProof).isNotNull();
    }

    @Test
    void auditTriggersLogRecordChangesWithActorContextAcrossAllThreeTables() throws Exception {
        long flagId = new ActorContextConnection(dataSource()).callAs(registrarUserId, conn -> {
            try (PreparedStatement ps = conn.prepareStatement("""
                    INSERT INTO dbo.student_missing_child_flags
                        (student_id, law_enforcement_agency, agency_phone, case_reference, flagged_on, status, recorded_by_user_id)
                    VALUES (?, N'Detroit Police Department', N'313-555-0111', N'DPD-2026-4412', ?, N'active', ?)
                    """, Statement.RETURN_GENERATED_KEYS)) {
                ps.setLong(1, studentTwoId);
                ps.setDate(2, Date.valueOf(LocalDate.of(2026, 10, 10)));
                ps.setLong(3, registrarUserId);
                ps.executeUpdate();
                try (ResultSet keys = ps.getGeneratedKeys()) {
                    assertThat(keys.next()).isTrue();
                    return keys.getLong(1);
                }
            }
        });

        long alertId = new ActorContextConnection(dataSource()).callAs(registrarUserId, conn -> {
            try (PreparedStatement ps = conn.prepareStatement("""
                    INSERT INTO dbo.missing_child_request_alerts
                        (flag_id, student_id, requester_name, requester_school, requester_contact, notes)
                    VALUES (?, ?, N'Northview Schools', N'Northview Elementary', N'records@northview.test', N'Blocked outbound request')
                    """, Statement.RETURN_GENERATED_KEYS)) {
                ps.setLong(1, flagId);
                ps.setLong(2, studentTwoId);
                ps.executeUpdate();
                try (ResultSet keys = ps.getGeneratedKeys()) {
                    assertThat(keys.next()).isTrue();
                    return keys.getLong(1);
                }
            }
        });

        long verifyId = new ActorContextConnection(dataSource()).callAs(registrarUserId, conn -> {
            try (PreparedStatement ps = conn.prepareStatement("""
                    INSERT INTO dbo.student_identity_verifications
                        (student_id, enrollment_date, proof_kind, thirty_day_due_on, suspicious_affidavit_flagged, notes)
                    VALUES (?, ?, N'pending', ?, 0, N'Awaiting certified birth certificate')
                    """, Statement.RETURN_GENERATED_KEYS)) {
                ps.setLong(1, studentTwoId);
                ps.setDate(2, Date.valueOf(LocalDate.of(2026, 9, 1)));
                ps.setDate(3, Date.valueOf(LocalDate.of(2026, 10, 1)));
                ps.executeUpdate();
                try (ResultSet keys = ps.getGeneratedKeys()) {
                    assertThat(keys.next()).isTrue();
                    return keys.getLong(1);
                }
            }
        });

        assertThat(auditColumns("student_missing_child_flags", flagId, registrarUserId))
                .contains("student_id", "law_enforcement_agency", "case_reference", "status");
        assertThat(auditColumns("missing_child_request_alerts", alertId, registrarUserId))
                .contains("flag_id", "student_id", "requester_name", "requester_school");
        assertThat(auditColumns("student_identity_verifications", verifyId, registrarUserId))
                .contains("student_id", "enrollment_date", "proof_kind", "thirty_day_due_on");
    }

    @Test
    void sisQueryIsDeniedAllThreeV067BaseTables() {
        for (String tableName : List.of(
                "dbo.student_missing_child_flags",
                "dbo.missing_child_request_alerts",
                "dbo.student_identity_verifications")) {
            SisQueryException denied = catchThrowableOfType(
                    () -> RUNNER.queryAsUser(district(), registrarUserId, "SELECT TOP 1 * FROM " + tableName, TIMEOUT),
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
                        OBJECT_ID(N'dbo.student_missing_child_flags'),
                        OBJECT_ID(N'dbo.missing_child_request_alerts'),
                        OBJECT_ID(N'dbo.student_identity_verifications')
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
                        OBJECT_ID(N'dbo.student_missing_child_flags'),
                        OBJECT_ID(N'dbo.missing_child_request_alerts'),
                        OBJECT_ID(N'dbo.student_identity_verifications')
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
                        FROM dbo.role_permissions rp
                        JOIN dbo.roles r ON r.id = rp.role_id
                        WHERE r.role_key COLLATE DATABASE_DEFAULT = ?
                          AND rp.permission_key COLLATE DATABASE_DEFAULT = ?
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
                        SELECT ?, id, ?, 1 FROM dbo.roles WHERE role_key COLLATE DATABASE_DEFAULT = ?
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
                "mc-v067", "Missing Child V067 District", Set.of("mc-v067.test"),
                SharedSqlServer.jdbcUrl(db), null,
                SharedSqlServer.username(), SharedSqlServer.password(),
                null, null, TenantDescriptor.STATUS_ACTIVE);
    }

    private static Connection connect() throws SQLException {
        return DriverManager.getConnection(
                SharedSqlServer.jdbcUrl(db), SharedSqlServer.username(), SharedSqlServer.password());
    }

    private static void execute(String sql) throws SQLException {
        try (Connection c = connect(); Statement s = c.createStatement()) {
            s.execute(sql);
        }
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
