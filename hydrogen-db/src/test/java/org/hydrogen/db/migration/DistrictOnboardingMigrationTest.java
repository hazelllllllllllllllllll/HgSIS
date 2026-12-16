package org.hydrogen.db.migration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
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
 * Live SQL Server verification for {@code V049__district_onboarding.sql}:
 * <ul>
 *   <li>Dual-synced {@code district.onboarding_manage} permission ({@code sort_order = 2260},
 *       default {@code district_admin}) in both {@code dbo.permissions} and {@code dbo.role_permissions};</li>
 *   <li>All 5 tables with exact numeric types, {@code ON DELETE NO ACTION} on every FK, singleton seed row,
 *       and CHECK / UNIQUE constraints;</li>
 *   <li>Set-based {@code dbo.record_changes} audit triggers capturing {@code actor_user_id} on all 5 tables;</li>
 *   <li>Explicit {@code DENY SELECT, INSERT, UPDATE, DELETE} to {@code sis_query} on all 5 tables.</li>
 * </ul>
 */
class DistrictOnboardingMigrationTest {

    private static final int PERMISSION_DENIED = 229;
    private static final Duration TIMEOUT = Duration.ofSeconds(30);
    private static final List<String> NEW_TABLES = List.of(
            "district_onboarding_state",
            "onboarding_mapping_profiles",
            "onboarding_import_jobs",
            "onboarding_import_errors",
            "onboarding_external_ids");

    private static final HydrogenMigrator MIGRATOR = new HydrogenMigrator();
    private static final SisQueryRunner RUNNER = new SisQueryRunner();

    private static String db;
    private static long adminId;

    @BeforeAll
    static void migrateAndSeed() throws SQLException {
        db = SharedSqlServer.createDatabase("onboarding_v049");
        MIGRATOR.migrateDistrict(district(), dataSource());

        insert("INSERT INTO dbo.districts (slug, name) VALUES (N'onb-v049', N'Birchwood Public Schools')");
        adminId = insert("INSERT INTO dbo.users (email, display_name, status) "
                + "VALUES (N'admin@v049.test', N'Dana Admin', N'active')");
        assignRole(adminId, "district_admin", null);
    }

    @AfterAll
    static void tearDown() {
        SharedSqlServer.dropDatabaseQuietly(db);
    }

    @Test
    void permissionIsDualSyncedIntoPermissionsAndRolePermissions() throws SQLException {
        try (Connection c = connect();
                PreparedStatement ps = c.prepareStatement("""
                        SELECT permission_key, sort_order, default_role_keys
                        FROM dbo.permissions
                        WHERE permission_key = N'district.onboarding_manage'
                        """);
                ResultSet rs = ps.executeQuery()) {
            assertThat(rs.next()).isTrue();
            assertThat(rs.getInt("sort_order")).isEqualTo(2260);
            assertThat(rs.getString("default_role_keys")).isEqualTo("district_admin");
        }

        List<String> assignedRoles = new ArrayList<>();
        try (Connection c = connect();
                PreparedStatement ps = c.prepareStatement("""
                        SELECT r.role_key
                        FROM dbo.role_permissions AS rp
                        JOIN dbo.roles AS r ON r.id = rp.role_id
                        WHERE rp.permission_key = N'district.onboarding_manage'
                        """);
                ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                assignedRoles.add(rs.getString(1));
            }
        }
        assertThat(assignedRoles).containsExactly("district_admin");
    }

    @Test
    void schemaUsesExactNumericTypesNoDeleteCascadeAndSeedsSingleton() throws SQLException {
        try (Connection c = connect(); Statement s = c.createStatement()) {
            try (ResultSet rs = s.executeQuery("""
                    SELECT COUNT(*)
                    FROM sys.columns AS col
                    JOIN sys.types AS t ON t.user_type_id = col.user_type_id
                    WHERE col.object_id IN (
                        OBJECT_ID(N'dbo.district_onboarding_state'),
                        OBJECT_ID(N'dbo.onboarding_mapping_profiles'),
                        OBJECT_ID(N'dbo.onboarding_import_jobs'),
                        OBJECT_ID(N'dbo.onboarding_import_errors'),
                        OBJECT_ID(N'dbo.onboarding_external_ids')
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
                        OBJECT_ID(N'dbo.district_onboarding_state'),
                        OBJECT_ID(N'dbo.onboarding_mapping_profiles'),
                        OBJECT_ID(N'dbo.onboarding_import_jobs'),
                        OBJECT_ID(N'dbo.onboarding_import_errors'),
                        OBJECT_ID(N'dbo.onboarding_external_ids')
                    )
                      AND delete_referential_action <> 0
                    """)) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getInt(1)).isZero();
            }

            try (ResultSet rs = s.executeQuery("""
                    SELECT COUNT(*)
                    FROM sys.foreign_keys
                    WHERE parent_object_id IN (
                        OBJECT_ID(N'dbo.district_onboarding_state'),
                        OBJECT_ID(N'dbo.onboarding_mapping_profiles'),
                        OBJECT_ID(N'dbo.onboarding_import_jobs'),
                        OBJECT_ID(N'dbo.onboarding_import_errors'),
                        OBJECT_ID(N'dbo.onboarding_external_ids')
                    )
                    """)) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getInt(1)).isEqualTo(7);
            }

            try (ResultSet rs = s.executeQuery("""
                    SELECT id, status, sandbox_mode, stage_overrides_json
                    FROM dbo.district_onboarding_state
                    """)) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getInt("id")).isEqualTo(1);
                assertThat(rs.getString("status")).isEqualTo("in_setup");
                assertThat(rs.getBoolean("sandbox_mode")).isFalse();
                assertThat(rs.getString("stage_overrides_json")).isEqualTo("{}");
                assertThat(rs.next()).isFalse();
            }
        }
    }

    @Test
    void constraintsEnforceSingletonStatusesKindsAndUniqueness() throws SQLException {
        // Singleton id = 2 rejected
        assertThatThrownBy(() -> execute(
                "INSERT INTO dbo.district_onboarding_state (id) VALUES (2)"))
                .isInstanceOf(SQLException.class);

        // Invalid status rejected
        assertThatThrownBy(() -> execute(
                "UPDATE dbo.district_onboarding_state SET status = N'archived' WHERE id = 1"))
                .isInstanceOf(SQLException.class);

        // Mapping profile valid insert + duplicate (import_kind, profile_name) rejected + invalid kind rejected
        long profileId = insert(
                "INSERT INTO dbo.onboarding_mapping_profiles (profile_name, import_kind, created_by_user_id) "
                        + "VALUES (N'Standard Students', N'csv_students', " + adminId + ")");
        assertThat(profileId).isPositive();

        assertThatThrownBy(() -> execute(
                "INSERT INTO dbo.onboarding_mapping_profiles (profile_name, import_kind, created_by_user_id) "
                        + "VALUES (N'Standard Students', N'csv_students', " + adminId + ")"))
                .isInstanceOf(SQLException.class);

        assertThatThrownBy(() -> execute(
                "INSERT INTO dbo.onboarding_mapping_profiles (profile_name, import_kind, created_by_user_id) "
                        + "VALUES (N'Bad Kind', N'unknown_format', " + adminId + ")"))
                .isInstanceOf(SQLException.class);

        // Import job constraints
        String sha = "a".repeat(64);
        long jobId = insert(
                "INSERT INTO dbo.onboarding_import_jobs "
                        + "(import_kind, mapping_profile_id, file_name, file_sha256, created_by_user_id) "
                        + "VALUES (N'csv_students', " + profileId + ", N'students.csv', '" + sha + "', " + adminId + ")");
        assertThat(jobId).isPositive();

        assertThatThrownBy(() -> execute(
                "UPDATE dbo.onboarding_import_jobs SET status = N'bogus' WHERE id = " + jobId))
                .isInstanceOf(SQLException.class);

        // Import error severity constraint
        long errId = insert(
                "INSERT INTO dbo.onboarding_import_errors (job_id, source_file, row_number, severity, field_name, message) "
                        + "VALUES (" + jobId + ", N'students.csv', 4, N'error', N'sis_id', N'Missing student ID')");
        assertThat(errId).isPositive();

        assertThatThrownBy(() -> execute(
                "INSERT INTO dbo.onboarding_import_errors (job_id, source_file, row_number, severity, message) "
                        + "VALUES (" + jobId + ", N'students.csv', 5, N'fatal', N'Bad severity')"))
                .isInstanceOf(SQLException.class);

        // External ID unique (entity_type, external_id) constraint
        long extId = insert(
                "INSERT INTO dbo.onboarding_external_ids (entity_type, external_id, internal_id) "
                        + "VALUES (N'student', N'ext-stu-100', 1001)");
        assertThat(extId).isPositive();

        assertThatThrownBy(() -> execute(
                "INSERT INTO dbo.onboarding_external_ids (entity_type, external_id, internal_id) "
                        + "VALUES (N'student', N'ext-stu-100', 1002)"))
                .isInstanceOf(SQLException.class);
    }

    @Test
    void auditTriggersRecordChangesWithActorAcrossAllFiveTables() throws Exception {
        String sha = "b".repeat(64);
        new ActorContextConnection(dataSource()).runAs(adminId, conn -> {
            try (PreparedStatement ps = conn.prepareStatement("""
                    UPDATE dbo.district_onboarding_state
                       SET implementation_lead = N'Alex Rivera',
                           updated_by_user_id = ?,
                           updated_at = SYSUTCDATETIME()
                     WHERE id = 1
                    """)) {
                ps.setLong(1, adminId);
                ps.executeUpdate();
            }

            long profileId;
            try (PreparedStatement ps = conn.prepareStatement("""
                    INSERT INTO dbo.onboarding_mapping_profiles (profile_name, import_kind, created_by_user_id)
                    VALUES (N'Audit Profile', N'csv_staff', ?)
                    """, Statement.RETURN_GENERATED_KEYS)) {
                ps.setLong(1, adminId);
                ps.executeUpdate();
                try (ResultSet rs = ps.getGeneratedKeys()) {
                    assertThat(rs.next()).isTrue();
                    profileId = rs.getLong(1);
                }
            }

            long jobId;
            try (PreparedStatement ps = conn.prepareStatement("""
                    INSERT INTO dbo.onboarding_import_jobs
                        (import_kind, mapping_profile_id, file_name, file_sha256, status, created_by_user_id)
                    VALUES (N'csv_staff', ?, N'staff.csv', ?, N'staged', ?)
                    """, Statement.RETURN_GENERATED_KEYS)) {
                ps.setLong(1, profileId);
                ps.setString(2, sha);
                ps.setLong(3, adminId);
                ps.executeUpdate();
                try (ResultSet rs = ps.getGeneratedKeys()) {
                    assertThat(rs.next()).isTrue();
                    jobId = rs.getLong(1);
                }
            }

            try (PreparedStatement ps = conn.prepareStatement("""
                    INSERT INTO dbo.onboarding_import_errors
                        (job_id, source_file, row_number, severity, field_name, message)
                    VALUES (?, N'staff.csv', 2, N'warning', N'email', N'Blank email')
                    """)) {
                ps.setLong(1, jobId);
                ps.executeUpdate();
            }

            try (PreparedStatement ps = conn.prepareStatement("""
                    INSERT INTO dbo.onboarding_external_ids (entity_type, external_id, internal_id)
                    VALUES (N'staff', N'audit-staff-1', 9001)
                    """)) {
                ps.executeUpdate();
            }
        });

        for (String table : NEW_TABLES) {
            try (Connection c = connect();
                    PreparedStatement ps = c.prepareStatement("""
                            SELECT COUNT(*)
                            FROM dbo.record_changes
                            WHERE table_name = ?
                              AND actor_user_id = ?
                            """)) {
                ps.setString(1, table);
                ps.setLong(2, adminId);
                try (ResultSet rs = ps.executeQuery()) {
                    assertThat(rs.next()).isTrue();
                    assertThat(rs.getInt(1))
                            .as("audit trigger rows for dbo." + table)
                            .isGreaterThanOrEqualTo(1);
                }
            }
        }
    }

    @Test
    void sisQueryIsDeniedAllFiveOnboardingTables() {
        TenantDescriptor tenant = district();
        for (String table : NEW_TABLES) {
            SisQueryException denied = catchThrowableOfType(
                    () -> RUNNER.queryAsUser(tenant, adminId, "SELECT TOP (1) * FROM dbo." + table, TIMEOUT),
                    SisQueryException.class);
            assertThat(denied).as("sis_query denied on dbo." + table).isNotNull();
            assertThat(sqlErrorCode(denied)).as("SQL error 229 on dbo." + table).isEqualTo(PERMISSION_DENIED);
        }
    }

    private static int sqlErrorCode(Throwable t) {
        Throwable cur = t;
        while (cur != null) {
            if (cur instanceof SQLException sqlEx) {
                return sqlEx.getErrorCode();
            }
            cur = cur.getCause();
        }
        return -1;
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
                "onb-v049", "Birchwood Public Schools", Set.of("onb-v049.test"),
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
