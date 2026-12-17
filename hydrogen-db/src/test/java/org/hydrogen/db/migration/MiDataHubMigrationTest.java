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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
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
 * Live SQL Server verification for {@code V076__midatahub_edfi_ods.sql}:
 * <ul>
 *   <li>Permission dual-sync for {@code integrations.midatahub_manage} ({@code sort_order = 2790}) and
 *       {@code integrations.midatahub_snackpack_view} ({@code sort_order = 2800}) into both
 *       {@code dbo.permissions} and {@code dbo.role_permissions};</li>
 *   <li>Singleton row {@code id = 1} in {@code dbo.midatahub_settings} with {@code CHECK (id = 1)},
 *       {@code api_mode} check, and {@code school_year} range check;</li>
 *   <li>Zero FLOAT/REAL columns and zero cascading deletes on all foreign keys across all 3 new tables;</li>
 *   <li>Set-based {@code dbo.record_changes} audit triggers logging {@code client_secret_sha256} only
 *       (never raw {@code client_secret_enc}) and auditing Snack-Pack imports;</li>
 *   <li>Explicit {@code sis_query} SQL error {@code 229} denials on all 3 new base tables.</li>
 * </ul>
 */
class MiDataHubMigrationTest {

    private static final int PERMISSION_DENIED = 229;
    private static final Duration TIMEOUT = Duration.ofSeconds(30);

    private static final HydrogenMigrator MIGRATOR = new HydrogenMigrator();
    private static final SisQueryRunner RUNNER = new SisQueryRunner();

    private static String db;
    private static long districtId;
    private static long schoolId;
    private static long studentId;
    private static long adminUserId;

    @BeforeAll
    static void migrateAndSeed() throws SQLException {
        db = SharedSqlServer.createDatabase("midatahub_v076");
        MIGRATOR.migrateDistrict(district(), dataSource());

        districtId = insert(
                "INSERT INTO dbo.districts (slug, name) VALUES (N'v076-dist', N'V076 MiDataHub District')");
        schoolId = insert(
                "INSERT INTO dbo.schools (district_id, name, state_school_code) VALUES ("
                        + districtId + ", N'Huron High School', N'07601')");
        studentId = insert(
                "INSERT INTO dbo.students (school_id, sis_id, state_student_id, first_name, last_name, grade_level, status) "
                        + "VALUES (" + schoolId + ", N'V76-1001', N'1029384756', N'Maya', N'Chen', N'10', N'active')");
        adminUserId = insert(
                "INSERT INTO dbo.users (email, display_name) VALUES (N'admin@v076.test', N'District Admin')");
        assignRole(adminUserId, "district_admin", null);
    }

    @AfterAll
    static void tearDown() {
        SharedSqlServer.dropDatabaseQuietly(db);
    }

    @Test
    void permissionDualSyncSeedsPermissionsAndRolePermissions() throws SQLException {
        assertPermissionRow(
                "integrations.midatahub_manage",
                "district",
                2790,
                true,
                "district_admin",
                List.of("district_admin"));

        assertPermissionRow(
                "integrations.midatahub_snackpack_view",
                "district",
                2800,
                true,
                "district_admin,school_admin,counselor,registrar",
                List.of("district_admin", "school_admin", "counselor", "registrar"));
    }

    @Test
    void schemaInvariantsSingletonRowConstraintsExactNumericsAndNoDeleteCascade() throws SQLException {
        try (Connection c = connect(); Statement s = c.createStatement()) {
            // Singleton row id = 1 seeded disabled with edfi_v7 defaults.
            try (ResultSet rs = s.executeQuery("""
                    SELECT id, enabled, api_mode, school_year,
                           publish_demographics, publish_rosters, publish_attendance,
                           publish_grades, snackpack_enabled, client_secret_enc
                    FROM dbo.midatahub_settings
                    """)) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getInt("id")).isEqualTo(1);
                assertThat(rs.getBoolean("enabled")).isFalse();
                assertThat(rs.getString("api_mode")).isEqualTo("edfi_v7");
                assertThat(rs.getInt("school_year")).isEqualTo(2026);
                assertThat(rs.getBoolean("publish_demographics")).isTrue();
                assertThat(rs.getBoolean("publish_rosters")).isTrue();
                assertThat(rs.getBoolean("publish_attendance")).isTrue();
                assertThat(rs.getBoolean("publish_grades")).isFalse();
                assertThat(rs.getBoolean("snackpack_enabled")).isTrue();
                assertThat(rs.getString("client_secret_enc")).isNull();
                assertThat(rs.next()).isFalse();
            }

            // Second singleton row id = 2 rejected by CHECK (id = 1).
            SQLException secondRow = catchThrowableOfType(
                    () -> s.executeUpdate("INSERT INTO dbo.midatahub_settings (id, enabled) VALUES (2, 0)"),
                    SQLException.class);
            assertThat((Throwable) secondRow).isNotNull();

            // Invalid api_mode rejected.
            SQLException badMode = catchThrowableOfType(
                    () -> s.executeUpdate("UPDATE dbo.midatahub_settings SET api_mode = N'bogus_mode' WHERE id = 1"),
                    SQLException.class);
            assertThat((Throwable) badMode).isNotNull();

            // Out-of-range school_year rejected.
            SQLException badYear = catchThrowableOfType(
                    () -> s.executeUpdate("UPDATE dbo.midatahub_settings SET school_year = 1999 WHERE id = 1"),
                    SQLException.class);
            assertThat((Throwable) badYear).isNotNull();

            // Invalid run_kind / status rejected on dbo.midatahub_publish_runs.
            SQLException badRunKind = catchThrowableOfType(
                    () -> s.executeUpdate("""
                            INSERT INTO dbo.midatahub_publish_runs (run_kind, api_mode, status)
                            VALUES (N'bogus', N'edfi_v7', N'ok')
                            """),
                    SQLException.class);
            assertThat((Throwable) badRunKind).isNotNull();

            SQLException badRunStatus = catchThrowableOfType(
                    () -> s.executeUpdate("""
                            INSERT INTO dbo.midatahub_publish_runs (run_kind, api_mode, status)
                            VALUES (N'publish', N'edfi_v7', N'bogus')
                            """),
                    SQLException.class);
            assertThat((Throwable) badRunStatus).isNotNull();

            // Zero FLOAT/REAL columns across all 3 new tables.
            try (ResultSet rs = s.executeQuery("""
                    SELECT COUNT(*)
                    FROM sys.columns col
                    JOIN sys.types t ON t.user_type_id = col.user_type_id
                    WHERE col.object_id IN (
                        OBJECT_ID(N'dbo.midatahub_settings'),
                        OBJECT_ID(N'dbo.midatahub_publish_runs'),
                        OBJECT_ID(N'dbo.midatahub_snackpack_imports')
                    )
                      AND t.name IN (N'float', N'real')
                    """)) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getInt(1)).isZero();
            }

            // Zero cascading deletes on any FK across all 3 new tables.
            try (ResultSet rs = s.executeQuery("""
                    SELECT COUNT(*)
                    FROM sys.foreign_keys
                    WHERE parent_object_id IN (
                        OBJECT_ID(N'dbo.midatahub_settings'),
                        OBJECT_ID(N'dbo.midatahub_publish_runs'),
                        OBJECT_ID(N'dbo.midatahub_snackpack_imports')
                    )
                      AND delete_referential_action <> 0
                    """)) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getInt(1)).isZero();
            }
        }
    }

    @Test
    void auditTriggersHashClientSecretOnlyAndAuditSnackPackImports() throws Exception {
        String sentinelCiphertext = "{\"v\":2,\"dek\":\"v076-dek\",\"ct\":\"RAW_MIDATAHUB_SECRET_MARKER\"}";

        try {
            new ActorContextConnection(dataSource()).runAs(adminUserId, conn -> {
                try (PreparedStatement ps = conn.prepareStatement("""
                        UPDATE dbo.midatahub_settings
                        SET enabled = 1,
                            api_mode = N'edfi_v7',
                            api_base_url = N'https://api.michigandatahub.org/v7',
                            lea_code = N'81010',
                            client_id = N'midatahub-client-01',
                            client_secret_enc = ?,
                            updated_at = SYSUTCDATETIME()
                        WHERE id = 1
                        """)) {
                    ps.setString(1, sentinelCiphertext);
                    ps.executeUpdate();
                }
            });

            Map<String, String> settingsChanges = auditedNewValues("midatahub_settings", 1L, adminUserId);
            assertThat(settingsChanges)
                    .containsEntry("enabled", "1")
                    .containsEntry("lea_code", "81010")
                    .containsEntry("client_id", "midatahub-client-01")
                    .containsKey("client_secret_sha256")
                    .doesNotContainKey("client_secret_enc");
            assertThat(settingsChanges.get("client_secret_sha256"))
                    .matches("^[0-9A-Fa-f]{64}$")
                    .doesNotContain("RAW_MIDATAHUB_SECRET_MARKER");
        } finally {
            try (Connection c = connect(); Statement s = c.createStatement()) {
                s.executeUpdate("""
                        UPDATE dbo.midatahub_settings
                        SET enabled = 0,
                            api_mode = N'edfi_v7',
                            api_base_url = NULL,
                            oauth_token_url = NULL,
                            lea_code = NULL,
                            client_id = NULL,
                            client_secret_enc = NULL
                        WHERE id = 1
                        """);
            }
        }

        long importId = new ActorContextConnection(dataSource()).callAs(adminUserId, conn -> {
            try (PreparedStatement ps = conn.prepareStatement("""
                    INSERT INTO dbo.midatahub_snackpack_imports
                        (uic, student_id, source_lea_code, source_district_name, source_school_name,
                         api_mode, payload_summary_json, imported_by_user_id)
                    VALUES (N'1029384756', ?, N'33020', N'Lansing Public School District', N'Eastern High School',
                            N'sandbox', N'{"gradeLevel":"10"}', ?)
                    """, Statement.RETURN_GENERATED_KEYS)) {
                ps.setLong(1, studentId);
                ps.setLong(2, adminUserId);
                ps.executeUpdate();
                try (ResultSet keys = ps.getGeneratedKeys()) {
                    assertThat(keys.next()).isTrue();
                    return keys.getLong(1);
                }
            }
        });

        Map<String, String> importChanges = auditedNewValues("midatahub_snackpack_imports", importId, adminUserId);
        assertThat(importChanges)
                .containsEntry("uic", "1029384756")
                .containsEntry("source_lea_code", "33020")
                .containsEntry("api_mode", "sandbox")
                .containsEntry("imported_by_user_id", String.valueOf(adminUserId));
    }

    @Test
    void sisQueryIsDeniedDirectAccessOnAllThreeV076Tables() {
        for (String table : List.of(
                "dbo.midatahub_settings",
                "dbo.midatahub_publish_runs",
                "dbo.midatahub_snackpack_imports")) {
            SisQueryException denied = catchThrowableOfType(
                    () -> RUNNER.queryAsUser(district(), adminUserId, "SELECT TOP 1 * FROM " + table, TIMEOUT),
                    SisQueryException.class);
            assertThat(denied).as("sis_query denied on %s", table).isNotNull();
            assertThat(denied.getCause()).isInstanceOf(SQLException.class);
            assertThat(((SQLException) denied.getCause()).getErrorCode()).isEqualTo(PERMISSION_DENIED);
        }
    }

    // ---- Helpers ---------------------------------------------------------------------------------------

    private static void assertPermissionRow(
            String permissionKey,
            String expectedArea,
            int expectedSortOrder,
            boolean expectedSensitive,
            String expectedDefaultRoleKeys,
            List<String> expectedRoles) throws SQLException {
        try (Connection c = connect();
                PreparedStatement ps = c.prepareStatement("""
                        SELECT area, default_role_keys, sort_order, sensitive
                        FROM dbo.permissions
                        WHERE permission_key COLLATE DATABASE_DEFAULT = ?
                        """)) {
            ps.setString(1, permissionKey);
            try (ResultSet rs = ps.executeQuery()) {
                assertThat(rs.next()).as("permission %s exists", permissionKey).isTrue();
                assertThat(rs.getString("area")).isEqualTo(expectedArea);
                assertThat(rs.getString("default_role_keys")).isEqualTo(expectedDefaultRoleKeys);
                assertThat(rs.getInt("sort_order")).isEqualTo(expectedSortOrder);
                assertThat(rs.getBoolean("sensitive")).isEqualTo(expectedSensitive);
            }
        }

        for (String roleKey : expectedRoles) {
            try (Connection c = connect();
                    PreparedStatement ps = c.prepareStatement("""
                            SELECT COUNT(*)
                            FROM dbo.role_permissions rp
                            JOIN dbo.roles r ON r.id = rp.role_id
                            WHERE r.role_key COLLATE DATABASE_DEFAULT = ?
                              AND rp.permission_key COLLATE DATABASE_DEFAULT = ?
                            """)) {
                ps.setString(1, roleKey);
                ps.setString(2, permissionKey);
                try (ResultSet rs = ps.executeQuery()) {
                    assertThat(rs.next()).isTrue();
                    assertThat(rs.getInt(1))
                            .as("role %s granted %s", roleKey, permissionKey)
                            .isEqualTo(1);
                }
            }
        }
    }

    private static Map<String, String> auditedNewValues(String tableName, long recordId, long actorId)
            throws SQLException {
        Map<String, String> out = new LinkedHashMap<>();
        try (Connection c = connect();
                PreparedStatement ps = c.prepareStatement("""
                        SELECT column_name, new_value
                        FROM dbo.record_changes
                        WHERE table_name = ?
                          AND record_id = ?
                          AND actor_user_id = ?
                        ORDER BY id ASC
                        """)) {
            ps.setString(1, tableName);
            ps.setLong(2, recordId);
            ps.setLong(3, actorId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.put(rs.getString("column_name"), rs.getString("new_value"));
                }
            }
        }
        return out;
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

    private static long insert(String sql) throws SQLException {
        try (Connection c = connect(); Statement s = c.createStatement()) {
            s.execute(sql, Statement.RETURN_GENERATED_KEYS);
            try (ResultSet keys = s.getGeneratedKeys()) {
                assertThat(keys.next()).isTrue();
                return keys.getLong(1);
            }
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
                "v076-dist",
                "V076 MiDataHub District",
                Set.of("v076.test"),
                SharedSqlServer.jdbcUrl(db),
                null,
                SharedSqlServer.username(),
                SharedSqlServer.password(),
                null,
                null,
                TenantDescriptor.STATUS_ACTIVE);
    }
}
