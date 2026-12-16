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
 * Live SQL Server verification for {@code V074__lms_federation.sql}:
 * <ul>
 *   <li>Permission dual-seed {@code integrations.lms_federation_manage} ({@code area = 'district'},
 *       {@code sort_order = 2770}, {@code default_role_keys = 'district_admin'}) in both {@code dbo.permissions}
 *       and {@code dbo.role_permissions};</li>
 *   <li>Singleton row {@code id = 1} in {@code dbo.lms_federation_settings} with {@code CHECK (id = 1)};</li>
 *   <li>Unique {@code idempotency_key} and {@code status} CHECK constraints on {@code dbo.lms_grade_passbacks};</li>
 *   <li>Zero FLOAT/REAL columns and zero cascading deletes on all FKs;</li>
 *   <li>Set-based {@code dbo.record_changes} audit triggers logging {@code shared_secret_sha256} hash only
 *       (never raw ciphertext/plaintext);</li>
 *   <li>Explicit {@code sis_query} SQL error {@code 229} denials on both new base tables.</li>
 * </ul>
 */
class LmsFederationMigrationTest {

    private static final int PERMISSION_DENIED = 229;
    private static final Duration TIMEOUT = Duration.ofSeconds(30);

    private static final HydrogenMigrator MIGRATOR = new HydrogenMigrator();
    private static final SisQueryRunner RUNNER = new SisQueryRunner();

    private static String db;
    private static long districtId;
    private static long schoolId;
    private static long schoolYearId;
    private static long courseId;
    private static long sectionId;
    private static long studentId;
    private static long adminUserId;

    @BeforeAll
    static void migrateAndSeed() throws SQLException {
        db = SharedSqlServer.createDatabase("lms_federation_v074");
        MIGRATOR.migrateDistrict(district(), dataSource());

        districtId = insert(
                "INSERT INTO dbo.districts (slug, name) VALUES (N'v074-dist', N'V074 Federation District')");
        schoolId = insert(
                "INSERT INTO dbo.schools (district_id, name, state_school_code) VALUES ("
                        + districtId + ", N'Cedar High School', N'07401')");
        schoolYearId = insert(
                "INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) "
                        + "VALUES (N'2026-27', '2026-08-25', '2027-06-15', 1)");
        courseId = insert(
                "INSERT INTO dbo.courses (district_id, school_id, course_code, title, credits) VALUES ("
                        + districtId + ", " + schoolId + ", N'BIO101', N'Biology 1', 1.00)");
        sectionId = insert(
                "INSERT INTO dbo.sections (school_year_id, school_id, course_id, section_number, room, active) VALUES ("
                        + schoolYearId + ", " + schoolId + ", " + courseId + ", N'01', N'302', 1)");
        studentId = insert(
                "INSERT INTO dbo.students (school_id, sis_id, first_name, last_name, grade_level, status) VALUES ("
                        + schoolId + ", N'V74-1001', N'Elena', N'Rivera', N'10', N'active')");
        adminUserId = insert(
                "INSERT INTO dbo.users (email, display_name) VALUES (N'admin@v074.test', N'District Admin')");
        assignRole(adminUserId, "district_admin", null);
    }

    @AfterAll
    static void tearDown() {
        SharedSqlServer.dropDatabaseQuietly(db);
    }

    @Test
    void permissionDualSeedExistsInPermissionsAndRolePermissions() throws SQLException {
        try (Connection c = connect();
                PreparedStatement ps = c.prepareStatement("""
                        SELECT area, default_role_keys, sort_order
                        FROM dbo.permissions
                        WHERE permission_key COLLATE DATABASE_DEFAULT = N'integrations.lms_federation_manage'
                        """)) {
            try (ResultSet rs = ps.executeQuery()) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getString("area")).isEqualTo("district");
                assertThat(rs.getString("default_role_keys")).isEqualTo("district_admin");
                assertThat(rs.getInt("sort_order")).isEqualTo(2770);
            }
        }

        try (Connection c = connect();
                PreparedStatement ps = c.prepareStatement("""
                        SELECT COUNT(*)
                        FROM dbo.role_permissions rp
                        JOIN dbo.roles r ON r.id = rp.role_id
                        WHERE r.role_key COLLATE DATABASE_DEFAULT = N'district_admin'
                          AND rp.permission_key COLLATE DATABASE_DEFAULT = N'integrations.lms_federation_manage'
                        """)) {
            try (ResultSet rs = ps.executeQuery()) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getInt(1)).isEqualTo(1);
            }
        }
    }

    @Test
    void schemaInvariantsSingletonRowExactNumericTypesAndNoDeleteCascade() throws SQLException {
        try (Connection c = connect(); Statement s = c.createStatement()) {
            // Singleton row id = 1 seeded with enabled = 0, coursework_tab_enabled = 1, grade_passback_enabled = 1.
            try (ResultSet rs = s.executeQuery("""
                    SELECT id, enabled, lms_base_url, shared_secret_ciphertext,
                           coursework_tab_enabled, grade_passback_enabled
                    FROM dbo.lms_federation_settings
                    """)) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getInt("id")).isEqualTo(1);
                assertThat(rs.getBoolean("enabled")).isFalse();
                assertThat(rs.getString("lms_base_url")).isNull();
                assertThat(rs.getString("shared_secret_ciphertext")).isNull();
                assertThat(rs.getBoolean("coursework_tab_enabled")).isTrue();
                assertThat(rs.getBoolean("grade_passback_enabled")).isTrue();
                assertThat(rs.next()).isFalse();
            }

            // Second row id = 2 rejected by CHECK (id = 1).
            SQLException secondRow = catchThrowableOfType(
                    () -> s.executeUpdate("INSERT INTO dbo.lms_federation_settings (id, enabled) VALUES (2, 0)"),
                    SQLException.class);
            assertThat((Throwable) secondRow).isNotNull();

            // Zero FLOAT/REAL columns on both new tables.
            try (ResultSet rs = s.executeQuery("""
                    SELECT COUNT(*)
                    FROM sys.columns col
                    JOIN sys.types t ON t.user_type_id = col.user_type_id
                    WHERE col.object_id IN (
                        OBJECT_ID(N'dbo.lms_federation_settings'),
                        OBJECT_ID(N'dbo.lms_grade_passbacks')
                    )
                      AND t.name IN (N'float', N'real')
                    """)) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getInt(1)).isZero();
            }

            // Zero cascading deletes on any FK on both new tables.
            try (ResultSet rs = s.executeQuery("""
                    SELECT COUNT(*)
                    FROM sys.foreign_keys
                    WHERE parent_object_id IN (
                        OBJECT_ID(N'dbo.lms_federation_settings'),
                        OBJECT_ID(N'dbo.lms_grade_passbacks')
                    )
                      AND delete_referential_action <> 0
                    """)) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getInt(1)).isZero();
            }
        }
    }

    @Test
    void gradePassbackUniqueIdempotencyKeyAndStatusConstraintsEnforced() throws SQLException {
        long id1 = insert("""
                INSERT INTO dbo.lms_grade_passbacks
                    (idempotency_key, section_id, student_id, external_assignment_key,
                     assignment_title, category_name, points_earned, points_possible,
                     status, is_final_grade, letter_grade, graded_at)
                VALUES (N'idem-v074-001', %d, %d, N'lms-asgn-1',
                        N'Cell Structure Lab', N'Labs', 47.50, 50.00,
                        N'scored', 0, N'A', '2026-10-01T14:30:00.000')
                """.formatted(sectionId, studentId));
        assertThat(id1).isPositive();

        // Duplicate idempotency_key rejected.
        SQLException dupKey = catchThrowableOfType(() -> insert("""
                INSERT INTO dbo.lms_grade_passbacks
                    (idempotency_key, section_id, student_id, external_assignment_key,
                     assignment_title, points_possible, status, graded_at)
                VALUES (N'idem-v074-001', %d, %d, N'lms-asgn-1',
                        N'Cell Structure Lab', 50.00, N'scored', '2026-10-01T14:30:00.000')
                """.formatted(sectionId, studentId)), SQLException.class);
        assertThat((Throwable) dupKey).isNotNull();

        // Invalid status rejected.
        SQLException badStatus = catchThrowableOfType(() -> insert("""
                INSERT INTO dbo.lms_grade_passbacks
                    (idempotency_key, section_id, student_id, external_assignment_key,
                     assignment_title, points_possible, status, graded_at)
                VALUES (N'idem-v074-bad-status', %d, %d, N'lms-asgn-2',
                        N'Mitosis Quiz', 20.00, N'bogus_status', '2026-10-02T10:00:00.000')
                """.formatted(sectionId, studentId)), SQLException.class);
        assertThat((Throwable) badStatus).isNotNull();
    }

    @Test
    void auditTriggersCaptureChangesAndHashSharedSecretOnly() throws Exception {
        String sentinelCiphertext = "{\"v\":2,\"dek\":\"sentinel-dek\",\"ct\":\"SUPER_SECRET_CIPHERTEXT_MARKER\"}";

        try {
            new ActorContextConnection(dataSource()).runAs(adminUserId, conn -> {
                try (PreparedStatement ps = conn.prepareStatement("""
                        UPDATE dbo.lms_federation_settings
                        SET enabled = 1,
                            lms_base_url = N'https://lms.v074.test',
                            shared_secret_ciphertext = ?,
                            updated_by_user_id = ?,
                            updated_at = SYSUTCDATETIME()
                        WHERE id = 1
                        """)) {
                    ps.setString(1, sentinelCiphertext);
                    ps.setLong(2, adminUserId);
                    ps.executeUpdate();
                }
            });

            Map<String, String> settingsChanges = auditedNewValues("lms_federation_settings", 1L, adminUserId);
            assertThat(settingsChanges)
                    .containsEntry("enabled", "1")
                    .containsEntry("lms_base_url", "https://lms.v074.test")
                    .containsKey("shared_secret_sha256")
                    .doesNotContainKey("shared_secret_ciphertext");
            assertThat(settingsChanges.get("shared_secret_sha256"))
                    .matches("^[0-9A-Fa-f]{64}$")
                    .doesNotContain("SUPER_SECRET_CIPHERTEXT_MARKER");
        } finally {
            try (Connection c = connect(); Statement s = c.createStatement()) {
                s.executeUpdate("""
                        UPDATE dbo.lms_federation_settings
                        SET enabled = 0,
                            lms_base_url = NULL,
                            shared_secret_ciphertext = NULL,
                            coursework_tab_enabled = 1,
                            grade_passback_enabled = 1,
                            updated_by_user_id = NULL
                        WHERE id = 1
                        """);
            }
        }

        long passbackId = new ActorContextConnection(dataSource()).callAs(adminUserId, conn -> {
            try (PreparedStatement ps = conn.prepareStatement("""
                    INSERT INTO dbo.lms_grade_passbacks
                        (idempotency_key, section_id, student_id, external_assignment_key,
                         assignment_title, points_earned, points_possible, status, graded_at)
                    VALUES (N'idem-v074-audit-1', ?, ?, N'lms-asgn-audit',
                            N'DNA Extraction', 18.00, 20.00, N'scored', '2026-10-03T12:00:00.000')
                    """, Statement.RETURN_GENERATED_KEYS)) {
                ps.setLong(1, sectionId);
                ps.setLong(2, studentId);
                ps.executeUpdate();
                try (ResultSet keys = ps.getGeneratedKeys()) {
                    assertThat(keys.next()).isTrue();
                    return keys.getLong(1);
                }
            }
        });

        Map<String, String> passbackChanges = auditedNewValues("lms_grade_passbacks", passbackId, adminUserId);
        assertThat(passbackChanges)
                .containsEntry("idempotency_key", "idem-v074-audit-1")
                .containsEntry("assignment_title", "DNA Extraction")
                .containsEntry("status", "scored");
    }

    @Test
    void sisQueryIsDeniedDirectAccessOnBothV074Tables() {
        for (String table : List.of("dbo.lms_federation_settings", "dbo.lms_grade_passbacks")) {
            SisQueryException denied = catchThrowableOfType(
                    () -> RUNNER.queryAsUser(district(), adminUserId, "SELECT TOP 1 * FROM " + table, TIMEOUT),
                    SisQueryException.class);
            assertThat(denied).as("sis_query denied on %s", table).isNotNull();
            assertThat(denied.getCause()).isInstanceOf(SQLException.class);
            assertThat(((SQLException) denied.getCause()).getErrorCode()).isEqualTo(PERMISSION_DENIED);
        }
    }

    // ---- Helpers ---------------------------------------------------------------------------------------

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
                "v074-dist",
                "V074 Federation District",
                Set.of("v074.test"),
                SharedSqlServer.jdbcUrl(db),
                null,
                SharedSqlServer.username(),
                SharedSqlServer.password(),
                null,
                null,
                TenantDescriptor.STATUS_ACTIVE);
    }
}
