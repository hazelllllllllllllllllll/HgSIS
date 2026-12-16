package org.hydrogen.db.migration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import java.nio.charset.StandardCharsets;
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
 * Live SQL Server verification for {@code V051__student_photos_and_unified_search.sql}:
 * <ul>
 *   <li>Dual-synced {@code students.photos_manage} permission ({@code sort_order = 2300},
 *       default {@code district_admin,registrar,school_admin,attendance_clerk}) in both
 *       {@code dbo.permissions} and {@code dbo.role_permissions};</li>
 *   <li>{@code dbo.student_photos} schema invariants: exact numeric types only, {@code ON DELETE NO ACTION}
 *       on all foreign keys, CHECK constraints (MIME allowlist, 512 KiB size cap, {@code source_kind}),
 *       and filtered unique index {@code ux_student_photos_current} ({@code WHERE is_current = 1});</li>
 *   <li>Set-based {@code dbo.trg_student_photos_record_changes} trigger capturing {@code actor_user_id}
 *       while strictly excluding binary {@code photo_bytes};</li>
 *   <li>Explicit {@code DENY SELECT, INSERT, UPDATE, DELETE} on {@code dbo.student_photos} to {@code sis_query}.</li>
 * </ul>
 */
class StudentPhotosMigrationTest {

    private static final int PERMISSION_DENIED = 229;
    private static final Duration TIMEOUT = Duration.ofSeconds(30);
    private static final String SAMPLE_SHA256 =
            "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";
    private static final String SECOND_SHA256 =
            "fedcba9876543210fedcba9876543210fedcba9876543210fedcba9876543210";

    private static final HydrogenMigrator MIGRATOR = new HydrogenMigrator();
    private static final SisQueryRunner RUNNER = new SisQueryRunner();

    private static String db;
    private static long adminId;
    private static long studentAId;
    private static long studentBId;

    @BeforeAll
    static void migrateAndSeed() throws SQLException {
        db = SharedSqlServer.createDatabase("student_photos_v051");
        MIGRATOR.migrateDistrict(district(), dataSource());

        long districtId = insert("INSERT INTO dbo.districts (slug, name) VALUES (N'photos-v051', N'Photos Test District')");
        long schoolId = insert("INSERT INTO dbo.schools (district_id, name) VALUES (" + districtId + ", N'Alder Ridge High')");
        adminId = insert("INSERT INTO dbo.users (email, display_name, status) "
                + "VALUES (N'admin@v051.test', N'Morgan Admin', N'active')");
        assignRole(adminId, "district_admin", null);

        studentAId = insert("INSERT INTO dbo.students (school_id, sis_id, first_name, last_name, grade_level, status) "
                + "VALUES (" + schoolId + ", N'P-5101', N'Maya', N'Lin', N'10', N'active')");
        studentBId = insert("INSERT INTO dbo.students (school_id, sis_id, first_name, last_name, grade_level, status) "
                + "VALUES (" + schoolId + ", N'P-5102', N'Noah', N'Patel', N'11', N'active')");
    }

    @AfterAll
    static void tearDown() {
        SharedSqlServer.dropDatabaseQuietly(db);
    }

    @Test
    void permissionIsDualSyncedIntoPermissionsAndRolePermissions() throws SQLException {
        try (Connection c = connect();
                PreparedStatement ps = c.prepareStatement("""
                        SELECT permission_key, area, label, description, sort_order, default_role_keys
                        FROM dbo.permissions
                        WHERE permission_key = N'students.photos_manage'
                        """);
                ResultSet rs = ps.executeQuery()) {
            assertThat(rs.next()).isTrue();
            assertThat(rs.getString("area")).isEqualTo("students");
            assertThat(rs.getString("label")).isEqualTo("Manage student photos");
            assertThat(rs.getInt("sort_order")).isEqualTo(2300);
            assertThat(rs.getString("default_role_keys"))
                    .isEqualTo("district_admin,registrar,school_admin,attendance_clerk");
        }

        List<String> assignedRoles = new ArrayList<>();
        try (Connection c = connect();
                PreparedStatement ps = c.prepareStatement("""
                        SELECT r.role_key
                        FROM dbo.role_permissions AS rp
                        JOIN dbo.roles AS r ON r.id = rp.role_id
                        WHERE rp.permission_key = N'students.photos_manage'
                        ORDER BY r.role_key
                        """);
                ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                assignedRoles.add(rs.getString(1));
            }
        }
        assertThat(assignedRoles).containsExactlyInAnyOrder(
                "district_admin", "registrar", "school_admin", "attendance_clerk");
    }

    @Test
    void schemaUsesExactNumericTypesNoDeleteCascadeAndExpectedIndexes() throws SQLException {
        try (Connection c = connect(); Statement s = c.createStatement()) {
            try (ResultSet rs = s.executeQuery("""
                    SELECT COUNT(*)
                    FROM sys.columns AS col
                    JOIN sys.types AS t ON t.user_type_id = col.user_type_id
                    WHERE col.object_id = OBJECT_ID(N'dbo.student_photos')
                      AND t.name IN (N'float', N'real')
                    """)) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getInt(1)).isZero();
            }

            try (ResultSet rs = s.executeQuery("""
                    SELECT COUNT(*)
                    FROM sys.foreign_keys
                    WHERE parent_object_id = OBJECT_ID(N'dbo.student_photos')
                      AND delete_referential_action <> 0
                    """)) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getInt(1)).isZero();
            }

            try (ResultSet rs = s.executeQuery("""
                    SELECT COUNT(*)
                    FROM sys.foreign_keys
                    WHERE parent_object_id = OBJECT_ID(N'dbo.student_photos')
                    """)) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getInt(1)).isEqualTo(2);
            }

            try (ResultSet rs = s.executeQuery("""
                    SELECT name, is_unique, has_filter
                    FROM sys.indexes
                    WHERE object_id = OBJECT_ID(N'dbo.student_photos')
                      AND name IN (N'ux_student_photos_current', N'ix_student_photos_student')
                    ORDER BY name
                    """)) {
                List<String> idx = new ArrayList<>();
                while (rs.next()) {
                    idx.add(rs.getString("name") + "|" + rs.getBoolean("is_unique") + "|" + rs.getBoolean("has_filter"));
                }
                assertThat(idx).containsExactly(
                        "ix_student_photos_student|false|false",
                        "ux_student_photos_current|true|true");
            }
        }
    }

    @Test
    void constraintsEnforceMimeAllowlistSizeCapSourceKindAndFilteredCurrentUniqueness() throws SQLException {
        byte[] samplePng = new byte[] {(byte) 0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 0x01, 0x02};

        // Invalid content_type (SVG) rejected
        assertThatThrownBy(() -> insertPhoto(studentAId, "image/svg+xml", samplePng, samplePng.length, SAMPLE_SHA256, "upload", true))
                .isInstanceOf(SQLException.class);

        // Invalid source_kind rejected
        assertThatThrownBy(() -> insertPhoto(studentAId, "image/png", samplePng, samplePng.length, SAMPLE_SHA256, "web_scrape", true))
                .isInstanceOf(SQLException.class);

        // Oversized (> 524,288 bytes) rejected
        byte[] oversized = new byte[524_289];
        oversized[0] = (byte) 0xFF;
        oversized[1] = (byte) 0xD8;
        oversized[2] = (byte) 0xFF;
        assertThatThrownBy(() -> insertPhoto(studentAId, "image/jpeg", oversized, oversized.length, SAMPLE_SHA256, "upload", true))
                .isInstanceOf(SQLException.class);

        // Empty payload rejected
        assertThatThrownBy(() -> insertPhoto(studentAId, "image/png", new byte[0], 0, SAMPLE_SHA256, "upload", true))
                .isInstanceOf(SQLException.class);

        // Valid current photo succeeds
        long currentId = insertPhoto(studentAId, "image/png", samplePng, samplePng.length, SAMPLE_SHA256, "upload", true);
        assertThat(currentId).isPositive();

        // Second is_current = 1 for the same student is rejected by ux_student_photos_current
        assertThatThrownBy(() -> insertPhoto(studentAId, "image/png", samplePng, samplePng.length, SECOND_SHA256, "upload", true))
                .isInstanceOf(SQLException.class);

        // Multiple historical rows with is_current = 0 for the same student are permitted
        long hist1 = insertPhoto(studentAId, "image/png", samplePng, samplePng.length, SECOND_SHA256, "pspa_import", false);
        long hist2 = insertPhoto(studentAId, "image/webp", samplePng, samplePng.length, SECOND_SHA256, "demo_avatar", false);
        assertThat(hist1).isPositive();
        assertThat(hist2).isPositive();
    }

    @Test
    void auditTriggerRecordsMetadataWithActorAndStrictlyExcludesPhotoBytes() throws Exception {
        byte[] payload = "BINARY-PORTRAIT-MARKER-V051-NEVER-LOG".getBytes(StandardCharsets.UTF_8);

        long photoId = new ActorContextConnection(dataSource()).callAs(adminId, conn -> {
            long insertedId;
            try (PreparedStatement ps = conn.prepareStatement("""
                    INSERT INTO dbo.student_photos
                        (student_id, content_type, photo_bytes, byte_size, sha256_hex,
                         source_kind, is_current, uploaded_by_user_id)
                    VALUES (?, N'image/jpeg', ?, ?, ?, N'upload', 1, ?)
                    """, Statement.RETURN_GENERATED_KEYS)) {
                ps.setLong(1, studentBId);
                ps.setBytes(2, payload);
                ps.setInt(3, payload.length);
                ps.setString(4, SAMPLE_SHA256);
                ps.setLong(5, adminId);
                ps.executeUpdate();
                try (ResultSet keys = ps.getGeneratedKeys()) {
                    assertThat(keys.next()).isTrue();
                    insertedId = keys.getLong(1);
                }
            }

            try (PreparedStatement ps = conn.prepareStatement(
                    "UPDATE dbo.student_photos SET is_current = 0 WHERE id = ?")) {
                ps.setLong(1, insertedId);
                ps.executeUpdate();
            }
            return insertedId;
        });

        List<String> auditedColumns = new ArrayList<>();
        boolean sawIsCurrentUpdate = false;
        try (Connection c = connect();
                PreparedStatement ps = c.prepareStatement("""
                        SELECT operation, column_name, old_value, new_value, actor_user_id
                        FROM dbo.record_changes
                        WHERE table_name = N'student_photos'
                          AND record_id = ?
                        """)) {
            ps.setLong(1, photoId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String col = rs.getString("column_name");
                    String op = rs.getString("operation");
                    String oldVal = rs.getString("old_value");
                    String newVal = rs.getString("new_value");
                    auditedColumns.add(col);
                    assertThat(rs.getLong("actor_user_id")).isEqualTo(adminId);
                    if (oldVal != null) {
                        assertThat(oldVal).doesNotContain("BINARY-PORTRAIT-MARKER");
                    }
                    if (newVal != null) {
                        assertThat(newVal).doesNotContain("BINARY-PORTRAIT-MARKER");
                    }
                    if ("UPDATE".equals(op) && "is_current".equals(col)) {
                        sawIsCurrentUpdate = true;
                        assertThat(oldVal).isEqualTo("1");
                        assertThat(newVal).isEqualTo("0");
                    }
                }
            }
        }

        assertThat(auditedColumns).contains(
                "id", "student_id", "content_type", "byte_size", "sha256_hex", "source_kind", "is_current");
        assertThat(auditedColumns).doesNotContain("photo_bytes");
        assertThat(sawIsCurrentUpdate).isTrue();
    }

    @Test
    void sisQueryIsDeniedStudentPhotosTable() {
        SisQueryException denied = catchThrowableOfType(
                () -> RUNNER.queryAsUser(district(), adminId, "SELECT TOP (1) * FROM dbo.student_photos", TIMEOUT),
                SisQueryException.class);
        assertThat(denied).as("sis_query denied on dbo.student_photos").isNotNull();
        assertThat(sqlErrorCode(denied)).as("SQL error 229 on dbo.student_photos").isEqualTo(PERMISSION_DENIED);
    }

    private static long insertPhoto(
            long studentId,
            String contentType,
            byte[] bytes,
            int byteSize,
            String sha256Hex,
            String sourceKind,
            boolean isCurrent) throws SQLException {
        try (Connection c = connect();
                PreparedStatement ps = c.prepareStatement("""
                        INSERT INTO dbo.student_photos
                            (student_id, content_type, photo_bytes, byte_size, sha256_hex,
                             source_kind, is_current, uploaded_by_user_id)
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                        """, Statement.RETURN_GENERATED_KEYS)) {
            ps.setLong(1, studentId);
            ps.setString(2, contentType);
            ps.setBytes(3, bytes);
            ps.setInt(4, byteSize);
            ps.setString(5, sha256Hex);
            ps.setString(6, sourceKind);
            ps.setBoolean(7, isCurrent);
            ps.setLong(8, adminId);
            ps.executeUpdate();
            try (ResultSet keys = ps.getGeneratedKeys()) {
                assertThat(keys.next()).isTrue();
                return keys.getLong(1);
            }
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
                "photos-v051", "Photos Test District", Set.of("photos-v051.test"),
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
