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
 * Live SQL Server verification for {@code V048__home_live_tiles.sql}:
 * exact numeric columns and {@code ON DELETE NO ACTION} FK, CHECK and UNIQUE constraints on
 * {@code dbo.user_home_tiles}, set-based {@code dbo.record_changes} audit trigger across INSERT/UPDATE/DELETE,
 * and explicit {@code DENY} to {@code sis_query}.
 */
class HomeLiveTilesMigrationTest {

    private static final int PERMISSION_DENIED = 229;
    private static final Duration TIMEOUT = Duration.ofSeconds(30);

    private static final HydrogenMigrator MIGRATOR = new HydrogenMigrator();
    private static final SisQueryRunner RUNNER = new SisQueryRunner();

    private static String db;
    private static long adminId;
    private static long staffId;

    @BeforeAll
    static void migrateAndSeed() throws SQLException {
        db = SharedSqlServer.createDatabase("home_tiles_v048");
        MIGRATOR.migrateDistrict(district(), dataSource());

        long districtId = insert("INSERT INTO dbo.districts (slug, name) VALUES (N'ht-v048', N'Home Tiles Test District')");
        long schoolId = insert("INSERT INTO dbo.schools (district_id, name) VALUES (" + districtId + ", N'Cedar High')");

        adminId = insert("INSERT INTO dbo.users (email, display_name) VALUES (N'admin@v048.test', N'District Admin')");
        staffId = insert("INSERT INTO dbo.users (email, display_name) VALUES (N'staff@v048.test', N'School Staff')");
        assignRole(adminId, "district_admin", null);
        assignRole(staffId, "school_admin", schoolId);
    }

    @AfterAll
    static void tearDown() {
        SharedSqlServer.dropDatabaseQuietly(db);
    }

    @Test
    void schemaUsesExactNumericTypesAndNoDeleteCascade() throws SQLException {
        try (Connection c = connect(); Statement s = c.createStatement()) {
            try (ResultSet rs = s.executeQuery("""
                    SELECT COUNT(*)
                    FROM sys.columns col
                    JOIN sys.types t ON t.user_type_id = col.user_type_id
                    WHERE col.object_id = OBJECT_ID(N'dbo.user_home_tiles')
                      AND t.name IN (N'float', N'real')
                    """)) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getInt(1)).isZero();
            }
            try (ResultSet rs = s.executeQuery("""
                    SELECT COUNT(*)
                    FROM sys.foreign_keys
                    WHERE parent_object_id = OBJECT_ID(N'dbo.user_home_tiles')
                      AND delete_referential_action <> 0
                    """)) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getInt(1)).isZero();
            }
            try (ResultSet rs = s.executeQuery("""
                    SELECT COUNT(*)
                    FROM sys.foreign_keys
                    WHERE parent_object_id = OBJECT_ID(N'dbo.user_home_tiles')
                    """)) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getInt(1)).isEqualTo(1);
            }
        }
    }

    @Test
    void checkAndUniqueConstraintsEnforceAllowedKindsSpanAndUniqueness() throws SQLException {
        long tileId = insert("INSERT INTO dbo.user_home_tiles (user_id, tile_kind, tile_key) VALUES ("
                + adminId + ", N'system_status', N'default')");
        assertThat(tileId).isPositive();

        // Defaults: size_span = 1, sort_order = 100
        try (Connection c = connect();
                PreparedStatement ps = c.prepareStatement(
                        "SELECT size_span, sort_order FROM dbo.user_home_tiles WHERE id = ?")) {
            ps.setLong(1, tileId);
            try (ResultSet rs = ps.executeQuery()) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getInt("size_span")).isEqualTo(1);
                assertThat(rs.getInt("sort_order")).isEqualTo(100);
            }
        }

        // Duplicate (user_id, tile_kind, tile_key) rejected
        assertThatThrownBy(() -> execute(
                "INSERT INTO dbo.user_home_tiles (user_id, tile_kind, tile_key) VALUES ("
                        + adminId + ", N'system_status', N'default')"))
                .isInstanceOf(SQLException.class);

        // Disallowed tile_kind rejected
        assertThatThrownBy(() -> execute(
                "INSERT INTO dbo.user_home_tiles (user_id, tile_kind, tile_key) VALUES ("
                        + adminId + ", N'unknown_tile', N'default')"))
                .isInstanceOf(SQLException.class);

        // Disallowed size_span (0 or 3) rejected
        assertThatThrownBy(() -> execute(
                "INSERT INTO dbo.user_home_tiles (user_id, tile_kind, tile_key, size_span) VALUES ("
                        + adminId + ", N'calendar_progress', N'default', 3)"))
                .isInstanceOf(SQLException.class);
        assertThatThrownBy(() -> execute(
                "INSERT INTO dbo.user_home_tiles (user_id, tile_kind, tile_key, size_span) VALUES ("
                        + adminId + ", N'calendar_progress', N'default', 0)"))
                .isInstanceOf(SQLException.class);

        // Blank tile_key rejected
        assertThatThrownBy(() -> execute(
                "INSERT INTO dbo.user_home_tiles (user_id, tile_kind, tile_key) VALUES ("
                        + adminId + ", N'comms_health', N'   ')"))
                .isInstanceOf(SQLException.class);
    }

    @Test
    void auditTriggerRecordsInsertUpdateAndDeleteWithActor() throws Exception {
        long tileId = new ActorContextConnection(dataSource()).callAs(staffId, conn -> {
            long id;
            try (PreparedStatement ps = conn.prepareStatement("""
                    INSERT INTO dbo.user_home_tiles (user_id, tile_kind, tile_key, size_span, sort_order)
                    VALUES (?, N'coverage_today', N'default', 1, 20)
                    """, Statement.RETURN_GENERATED_KEYS)) {
                ps.setLong(1, staffId);
                ps.executeUpdate();
                try (ResultSet keys = ps.getGeneratedKeys()) {
                    assertThat(keys.next()).isTrue();
                    id = keys.getLong(1);
                }
            }
            try (PreparedStatement ps = conn.prepareStatement("""
                    UPDATE dbo.user_home_tiles
                       SET size_span = 2,
                           sort_order = 10,
                           title_override = N'Daily Coverage',
                           updated_at = SYSUTCDATETIME()
                     WHERE id = ?
                    """)) {
                ps.setLong(1, id);
                ps.executeUpdate();
            }
            try (PreparedStatement ps = conn.prepareStatement(
                    "DELETE FROM dbo.user_home_tiles WHERE id = ?")) {
                ps.setLong(1, id);
                ps.executeUpdate();
            }
            return id;
        });

        List<String> events = new ArrayList<>();
        try (Connection c = connect();
                PreparedStatement ps = c.prepareStatement("""
                        SELECT operation, column_name, old_value, new_value, actor_user_id
                        FROM dbo.record_changes
                        WHERE table_name = N'user_home_tiles' AND record_id = ?
                        ORDER BY id ASC
                        """)) {
            ps.setLong(1, tileId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    assertThat(rs.getLong("actor_user_id")).isEqualTo(staffId);
                    events.add(rs.getString("operation") + "|" + rs.getString("column_name")
                            + "|" + rs.getString("old_value") + "->" + rs.getString("new_value"));
                }
            }
        }

        assertThat(events).contains(
                "INSERT|tile_kind|null->coverage_today",
                "UPDATE|size_span|1->2",
                "UPDATE|sort_order|20->10",
                "UPDATE|title_override|null->Daily Coverage",
                "DELETE|tile_kind|coverage_today->null");
    }

    @Test
    void sisQueryIsDeniedUserHomeTiles() {
        SisQueryException denied = catchThrowableOfType(
                () -> RUNNER.queryAsUser(district(), adminId, "SELECT TOP 1 * FROM dbo.user_home_tiles", TIMEOUT),
                SisQueryException.class);
        assertThat(denied).as("sis_query denied on dbo.user_home_tiles").isNotNull();
        assertThat(denied.getCause()).isInstanceOf(SQLException.class);
        assertThat(((SQLException) denied.getCause()).getErrorCode()).isEqualTo(PERMISSION_DENIED);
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
                "ht-v048", "Home Tiles Test District", Set.of("ht-v048.test"),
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
