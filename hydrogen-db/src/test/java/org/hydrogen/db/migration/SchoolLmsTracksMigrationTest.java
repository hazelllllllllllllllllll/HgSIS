package org.hydrogen.db.migration;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.audit.ActorContextConnection;
import org.hydrogen.db.test.SharedSqlServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

/**
 * Live SQL Server verification for {@code V078__school_lms_tracks.sql}:
 * <ul>
 *   <li>Adds {@code dbo.schools.lms_enabled} ({@code BIT NOT NULL DEFAULT (1)}) and
 *       {@code dbo.schools.track_label} ({@code NVARCHAR(80) NULL});</li>
 *   <li>Defaults newly created schools to {@code lms_enabled = 1} and {@code track_label IS NULL};</li>
 *   <li>Supports toggling {@code lms_enabled} to {@code 0} and persisting {@code track_label} cleanly;</li>
 *   <li>Preserves {@code dbo.trg_schools_record_changes} and audits changes to {@code lms_enabled} and
 *       {@code track_label} with {@code actor_user_id}.</li>
 * </ul>
 */
class SchoolLmsTracksMigrationTest {

    private static final HydrogenMigrator MIGRATOR = new HydrogenMigrator();

    private static String db;
    private static long districtId;
    private static long adminUserId;

    @BeforeAll
    static void migrateAndSeed() throws SQLException {
        db = SharedSqlServer.createDatabase("school_lms_tracks_v078");
        MIGRATOR.migrateDistrict(district(), dataSource());

        districtId = insert(
                "INSERT INTO dbo.districts (slug, name) VALUES (N'v078-dist', N'V078 School Tracks District')");
        adminUserId = insert(
                "INSERT INTO dbo.users (email, display_name) VALUES (N'admin@v078.test', N'District Admin')");
    }

    @AfterAll
    static void tearDown() {
        SharedSqlServer.dropDatabaseQuietly(db);
    }

    @Test
    void columnsExistWithExpectedSqlTypesAndDefaults() throws SQLException {
        try (Connection c = connect();
                PreparedStatement ps = c.prepareStatement("""
                        SELECT col.name AS col_name,
                               t.name AS type_name,
                               col.max_length,
                               col.is_nullable
                        FROM sys.columns AS col
                        JOIN sys.types AS t ON t.user_type_id = col.user_type_id
                        WHERE col.object_id = OBJECT_ID(N'dbo.schools')
                          AND col.name IN (N'lms_enabled', N'track_label')
                        ORDER BY col.name
                        """);
                ResultSet rs = ps.executeQuery()) {
            assertThat(rs.next()).isTrue();
            assertThat(rs.getString("col_name")).isEqualTo("lms_enabled");
            assertThat(rs.getString("type_name")).isEqualTo("bit");
            assertThat(rs.getBoolean("is_nullable")).isFalse();

            assertThat(rs.next()).isTrue();
            assertThat(rs.getString("col_name")).isEqualTo("track_label");
            assertThat(rs.getString("type_name")).isEqualTo("nvarchar");
            assertThat(rs.getInt("max_length")).isEqualTo(160); // NVARCHAR(80) = 160 bytes
            assertThat(rs.getBoolean("is_nullable")).isTrue();

            assertThat(rs.next()).isFalse();
        }
    }

    @Test
    void schoolDefaultsToLmsEnabledAndPersistsToggleTrackLabelAndAuditTrail() throws Exception {
        long schoolId = insert(
                "INSERT INTO dbo.schools (district_id, name, state_school_code) VALUES ("
                        + districtId + ", N'Northview Academy', N'07801')");

        // Verify default values: lms_enabled = 1, track_label = NULL.
        try (Connection c = connect();
                PreparedStatement ps = c.prepareStatement(
                        "SELECT lms_enabled, track_label FROM dbo.schools WHERE id = ?")) {
            ps.setLong(1, schoolId);
            try (ResultSet rs = ps.executeQuery()) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getBoolean("lms_enabled")).isTrue();
                assertThat(rs.getString("track_label")).isNull();
            }
        }

        // Toggle lms_enabled to 0 and set a custom track_label under ActorContextConnection.
        new ActorContextConnection(dataSource()).runAs(adminUserId, conn -> {
            try (PreparedStatement ps = conn.prepareStatement("""
                    UPDATE dbo.schools
                    SET lms_enabled = 0,
                        track_label = N'Traditional Campus',
                        updated_at = SYSUTCDATETIME()
                    WHERE id = ?
                    """)) {
                ps.setLong(1, schoolId);
                assertThat(ps.executeUpdate()).isEqualTo(1);
            }
        });

        try (Connection c = connect();
                PreparedStatement ps = c.prepareStatement(
                        "SELECT lms_enabled, track_label FROM dbo.schools WHERE id = ?")) {
            ps.setLong(1, schoolId);
            try (ResultSet rs = ps.executeQuery()) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getBoolean("lms_enabled")).isFalse();
                assertThat(rs.getString("track_label")).isEqualTo("Traditional Campus");
            }
        }

        // Verify dbo.trg_schools_record_changes recorded both updates with actor attribution.
        Map<String, String> audited = new LinkedHashMap<>();
        try (Connection c = connect();
                PreparedStatement ps = c.prepareStatement("""
                        SELECT column_name, new_value
                        FROM dbo.record_changes
                        WHERE table_name = N'schools'
                          AND record_id = ?
                          AND operation = 'UPDATE'
                          AND actor_user_id = ?
                        ORDER BY id ASC
                        """)) {
            ps.setLong(1, schoolId);
            ps.setLong(2, adminUserId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    audited.put(rs.getString("column_name"), rs.getString("new_value"));
                }
            }
        }
        assertThat(audited)
                .containsEntry("lms_enabled", "0")
                .containsEntry("track_label", "Traditional Campus");

        // Toggle back to 1 and clear track_label to NULL.
        new ActorContextConnection(dataSource()).runAs(adminUserId, conn -> {
            try (PreparedStatement ps = conn.prepareStatement("""
                    UPDATE dbo.schools
                    SET lms_enabled = 1,
                        track_label = NULL,
                        updated_at = SYSUTCDATETIME()
                    WHERE id = ?
                    """)) {
                ps.setLong(1, schoolId);
                assertThat(ps.executeUpdate()).isEqualTo(1);
            }
        });

        try (Connection c = connect();
                PreparedStatement ps = c.prepareStatement(
                        "SELECT lms_enabled, track_label FROM dbo.schools WHERE id = ?")) {
            ps.setLong(1, schoolId);
            try (ResultSet rs = ps.executeQuery()) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getBoolean("lms_enabled")).isTrue();
                assertThat(rs.getString("track_label")).isNull();
            }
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
                "v078-dist",
                "V078 School Tracks District",
                Set.of("v078.test"),
                SharedSqlServer.jdbcUrl(db),
                null,
                SharedSqlServer.username(),
                SharedSqlServer.password(),
                null,
                null,
                TenantDescriptor.STATUS_ACTIVE);
    }
}
