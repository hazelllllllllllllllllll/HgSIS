package org.hydrogen.db.migration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Set;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.test.SharedSqlServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

/**
 * Live SQL Server verification for {@code V075__admin_impersonation.sql}:
 * <ul>
 *   <li>Permission {@code district.impersonate_users} dual-seeded into {@code dbo.permissions} (area {@code district},
 *       {@code sort_order = 2780}) and {@code dbo.role_permissions} for {@code district_admin};</li>
 *   <li>{@code dbo.access_log_entries.impersonated_by_user_id} column + filtered index
 *       {@code ix_access_log_entries_impersonated_by} added without breaking append-only inserts;</li>
 *   <li>{@code dbo.impersonation_sessions} immutability trigger ({@code THROW 51034}): permits closing an open row
 *       once, blocks {@code DELETE}, blocks modifying immutable columns, and blocks re-editing closed rows;</li>
 *   <li>{@code sis_query} denied {@code SELECT, INSERT, UPDATE, DELETE} on {@code dbo.impersonation_sessions}.</li>
 * </ul>
 */
class AdminImpersonationMigrationTest {

    private static final int ERR_IMPERSONATION_IMMUTABLE = 51034;
    private static final HydrogenMigrator MIGRATOR = new HydrogenMigrator();

    private static String db;
    private static long adminUserId;
    private static long teacherUserId;

    @BeforeAll
    static void migrateAndSeed() throws SQLException {
        db = SharedSqlServer.createDatabase("admin_impersonation_v075");
        MIGRATOR.migrateDistrict(district(), dataSource());

        long districtId = insert("INSERT INTO dbo.districts (slug, name) VALUES (N'imp-v075', N'Impersonation V075 District')");
        insert("INSERT INTO dbo.schools (district_id, name) VALUES (" + districtId + ", N'Cedar High')");

        adminUserId = insert("INSERT INTO dbo.users (email, display_name) VALUES (N'admin@v075.test', N'District Admin')");
        teacherUserId = insert("INSERT INTO dbo.users (email, display_name) VALUES (N'teacher@v075.test', N'Taylor Teacher')");
    }

    @AfterAll
    static void tearDown() {
        SharedSqlServer.dropDatabaseQuietly(db);
    }

    @Test
    void permissionDistrictImpersonateUsersIsDualSeededForDistrictAdminOnly() throws SQLException {
        try (Connection c = connect();
                PreparedStatement ps = c.prepareStatement("""
                        SELECT area, sensitive, default_role_keys, sort_order
                        FROM dbo.permissions
                        WHERE permission_key COLLATE DATABASE_DEFAULT = N'district.impersonate_users'
                        """);
                ResultSet rs = ps.executeQuery()) {
            assertThat(rs.next()).isTrue();
            assertThat(rs.getString("area")).isEqualTo("district");
            assertThat(rs.getBoolean("sensitive")).isTrue();
            assertThat(rs.getString("default_role_keys")).isEqualTo("district_admin");
            assertThat(rs.getInt("sort_order")).isEqualTo(2780);
        }

        try (Connection c = connect();
                PreparedStatement ps = c.prepareStatement("""
                        SELECT r.role_key
                        FROM dbo.role_permissions AS rp
                        JOIN dbo.roles AS r ON r.id = rp.role_id
                        WHERE rp.permission_key COLLATE DATABASE_DEFAULT = N'district.impersonate_users'
                        """);
                ResultSet rs = ps.executeQuery()) {
            assertThat(rs.next()).isTrue();
            assertThat(rs.getString("role_key")).isEqualTo("district_admin");
            assertThat(rs.next()).isFalse();
        }
    }

    @Test
    void accessLogEntriesHasImpersonatedByUserIdColumnAndFilteredIndex() throws SQLException {
        try (Connection c = connect();
                PreparedStatement ps = c.prepareStatement("""
                        SELECT CASE WHEN COL_LENGTH(N'dbo.access_log_entries', N'impersonated_by_user_id') IS NOT NULL
                                    THEN 1 ELSE 0 END
                        """);
                ResultSet rs = ps.executeQuery()) {
            assertThat(rs.next()).isTrue();
            assertThat(rs.getInt(1)).isEqualTo(1);
        }

        try (Connection c = connect();
                PreparedStatement ps = c.prepareStatement("""
                        SELECT has_filter
                        FROM sys.indexes
                        WHERE name = N'ix_access_log_entries_impersonated_by'
                          AND object_id = OBJECT_ID(N'dbo.access_log_entries')
                        """);
                ResultSet rs = ps.executeQuery()) {
            assertThat(rs.next()).isTrue();
            assertThat(rs.getBoolean("has_filter")).isTrue();
        }

        // Append-only INSERT with dual-actor columns must succeed cleanly under trg_access_log_entries_immutable.
        long logId = insert("""
                INSERT INTO dbo.access_log_entries
                    (user_id, district_slug, action, path, http_status, impersonated_by_user_id)
                VALUES (%d, N'imp-v075', N'viewed_student', N'/students/42', 200, %d)
                """.formatted(teacherUserId, adminUserId));
        assertThat(logId).isPositive();

        try (Connection c = connect();
                PreparedStatement ps = c.prepareStatement(
                        "SELECT user_id, impersonated_by_user_id FROM dbo.access_log_entries WHERE id = ?")) {
            ps.setLong(1, logId);
            try (ResultSet rs = ps.executeQuery()) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getLong("user_id")).isEqualTo(teacherUserId);
                assertThat(rs.getLong("impersonated_by_user_id")).isEqualTo(adminUserId);
            }
        }
    }

    @Test
    void impersonationSessionsImmutabilityTriggerEnforcesThrow51034() throws SQLException {
        long sessionId = insert("""
                INSERT INTO dbo.impersonation_sessions
                    (actor_user_id, target_user_id, reason, expires_at, ip_address)
                VALUES (%d, %d, N'Troubleshooting gradebook visibility', DATEADD(MINUTE, 60, SYSUTCDATETIME()), N'198.51.100.20')
                """.formatted(adminUserId, teacherUserId));
        assertThat(sessionId).isPositive();

        // Zero-row UPDATE / DELETE must not falsely throw.
        execute("UPDATE dbo.impersonation_sessions SET end_reason = N'stopped' WHERE id = -1");
        execute("DELETE FROM dbo.impersonation_sessions WHERE id = -1");

        // Record-changes audit trigger must capture the insert.
        assertThat(queryLong("SELECT COUNT(*) FROM dbo.record_changes WHERE table_name = N'impersonation_sessions' AND record_id = " + sessionId))
                .isGreaterThan(0L);

        // Altering reason on an open row must throw 51034.
        SQLException reasonTamper = catchThrowableOfType(
                () -> execute("UPDATE dbo.impersonation_sessions SET reason = N'Rewritten reason' WHERE id = " + sessionId),
                SQLException.class);
        assertThat((Throwable) reasonTamper).isNotNull();
        assertThat(reasonTamper.getErrorCode()).isEqualTo(ERR_IMPERSONATION_IMMUTABLE);

        // Altering ip_address on an open row must throw 51034.
        SQLException ipTamper = catchThrowableOfType(
                () -> execute("UPDATE dbo.impersonation_sessions SET ip_address = N'203.0.113.9' WHERE id = " + sessionId),
                SQLException.class);
        assertThat((Throwable) ipTamper).isNotNull();
        assertThat(ipTamper.getErrorCode()).isEqualTo(ERR_IMPERSONATION_IMMUTABLE);

        // DELETE on an open row must throw 51034.
        SQLException openDelete = catchThrowableOfType(
                () -> execute("DELETE FROM dbo.impersonation_sessions WHERE id = " + sessionId),
                SQLException.class);
        assertThat((Throwable) openDelete).isNotNull();
        assertThat(openDelete.getErrorCode()).isEqualTo(ERR_IMPERSONATION_IMMUTABLE);

        // Closing an open session once (setting ended_at + end_reason) must succeed.
        execute("""
                UPDATE dbo.impersonation_sessions
                SET ended_at = SYSUTCDATETIME(), end_reason = N'stopped'
                WHERE id = %d
                """.formatted(sessionId));

        // Re-editing ended_at or end_reason on a closed session must throw 51034.
        SQLException reopenTamper = catchThrowableOfType(
                () -> execute("""
                        UPDATE dbo.impersonation_sessions
                        SET ended_at = DATEADD(MINUTE, 5, SYSUTCDATETIME()), end_reason = N'expired'
                        WHERE id = %d
                        """.formatted(sessionId)),
                SQLException.class);
        assertThat((Throwable) reopenTamper).isNotNull();
        assertThat(reopenTamper.getErrorCode()).isEqualTo(ERR_IMPERSONATION_IMMUTABLE);

        // DELETE on a closed row must throw 51034.
        SQLException closedDelete = catchThrowableOfType(
                () -> execute("DELETE FROM dbo.impersonation_sessions WHERE id = " + sessionId),
                SQLException.class);
        assertThat((Throwable) closedDelete).isNotNull();
        assertThat(closedDelete.getErrorCode()).isEqualTo(ERR_IMPERSONATION_IMMUTABLE);
    }

    @Test
    void sisQueryIsDeniedAllAccessToImpersonationSessions() {
        SQLException selectDenied = catchThrowableOfType(() -> {
            try (Connection c = connect(); Statement s = c.createStatement()) {
                s.execute("EXECUTE AS USER = 'sis_query' WITH NO REVERT");
                s.executeQuery("SELECT TOP (1) id FROM dbo.impersonation_sessions");
            }
        }, SQLException.class);
        assertThat((Throwable) selectDenied).isNotNull();
        assertThat(selectDenied.getErrorCode()).isEqualTo(229);

        SQLException insertDenied = catchThrowableOfType(() -> {
            try (Connection c = connect(); Statement s = c.createStatement()) {
                s.execute("EXECUTE AS USER = 'sis_query' WITH NO REVERT");
                s.execute("""
                        INSERT INTO dbo.impersonation_sessions (actor_user_id, target_user_id, reason, expires_at)
                        VALUES (%d, %d, N'Unauthorized insert', DATEADD(MINUTE, 10, SYSUTCDATETIME()))
                        """.formatted(adminUserId, teacherUserId));
            }
        }, SQLException.class);
        assertThat((Throwable) insertDenied).isNotNull();
        assertThat(insertDenied.getErrorCode()).isEqualTo(229);
    }

    private static DriverManagerDataSource dataSource() {
        return new DriverManagerDataSource(
                SharedSqlServer.jdbcUrl(db), SharedSqlServer.username(), SharedSqlServer.password());
    }

    private static TenantDescriptor district() {
        return new TenantDescriptor(
                "imp-v075", "Impersonation V075 District", Set.of("imp-v075.test"),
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

    private static long queryLong(String sql) throws SQLException {
        try (Connection c = connect(); Statement s = c.createStatement(); ResultSet rs = s.executeQuery(sql)) {
            assertThat(rs.next()).isTrue();
            return rs.getLong(1);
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
