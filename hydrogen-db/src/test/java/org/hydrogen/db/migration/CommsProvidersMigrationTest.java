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
import org.hydrogen.db.query.SisQueryResult;
import org.hydrogen.db.query.SisQueryRunner;
import org.hydrogen.db.query.SisQueryRunner.SisQueryException;
import org.hydrogen.db.test.SharedSqlServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

/**
 * Live SQL Server verification for {@code V042__comms_providers_and_monitoring.sql}:
 * clean migration, permission dual-sync (sort_order 2100-2140), append-only {@code THROW 51025}
 * immutability trigger on {@code dbo.comms_delivery_events}, SHA-256-only {@code record_changes}
 * audit trigger on {@code dbo.comms_provider_configs}, explicit {@code DENY} to {@code sis_query}
 * on both base tables, and ownership-chained {@code reporting_comms.delivery_summary_v}.
 */
class CommsProvidersMigrationTest {

    private static final int PERMISSION_DENIED = 229;
    private static final int APPEND_ONLY_COMMS_VIOLATION = 51025;
    private static final Duration TIMEOUT = Duration.ofSeconds(30);
    private static final String SAMPLE_HASH =
            "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";

    private static final HydrogenMigrator MIGRATOR = new HydrogenMigrator();
    private static final SisQueryRunner RUNNER = new SisQueryRunner();

    private static String db;
    private static long districtAdminId;
    private static long itTechId;
    private static long teacherId;

    @BeforeAll
    static void migrateAndSeed() throws SQLException {
        db = SharedSqlServer.createDatabase("comms_providers_v042");
        MIGRATOR.migrateDistrict(district(), dataSource());

        long districtId = insert("INSERT INTO dbo.districts (slug, name) VALUES (N'comms-v042', N'Comms Test District')");
        long schoolId = insert("INSERT INTO dbo.schools (district_id, name) VALUES (" + districtId + ", N'Central High')");

        districtAdminId = insert("INSERT INTO dbo.users (email, display_name) VALUES (N'dadmin@comms.test', N'District Admin')");
        itTechId = insert("INSERT INTO dbo.users (email, display_name) VALUES (N'ittech@comms.test', N'IT Tech')");
        teacherId = insert("INSERT INTO dbo.users (email, display_name) VALUES (N'teacher@comms.test', N'Classroom Teacher')");

        assignRole(districtAdminId, "district_admin", null);
        assignRole(itTechId, "it_technician", null);
        assignRole(teacherId, "teacher", schoolId);
    }

    @AfterAll
    static void tearDown() {
        SharedSqlServer.dropDatabaseQuietly(db);
    }

    @Test
    void permissionsAreDualSyncedInPermissionsAndRolePermissions() throws SQLException {
        List<String> keys = new ArrayList<>();
        try (Connection c = connect();
                Statement s = c.createStatement();
                ResultSet rs = s.executeQuery("""
                        SELECT permission_key, default_role_keys, sort_order
                        FROM dbo.permissions
                        WHERE sort_order BETWEEN 2100 AND 2140
                        ORDER BY sort_order
                        """)) {
            while (rs.next()) {
                keys.add(rs.getString("permission_key") + "|" + rs.getString("default_role_keys")
                        + "|" + rs.getInt("sort_order"));
            }
        }
        assertThat(keys).containsExactly(
                "comms.view|district_admin,school_admin,it_technician|2100",
                "comms.manage|district_admin|2110",
                "comms.test_send|district_admin,it_technician|2120");

        // Verify role_permissions matches default_role_keys for built-in roles.
        assertThat(roleHasPermission("district_admin", "comms.view")).isTrue();
        assertThat(roleHasPermission("district_admin", "comms.manage")).isTrue();
        assertThat(roleHasPermission("district_admin", "comms.test_send")).isTrue();
        assertThat(roleHasPermission("school_admin", "comms.view")).isTrue();
        assertThat(roleHasPermission("school_admin", "comms.manage")).isFalse();
        assertThat(roleHasPermission("it_technician", "comms.view")).isTrue();
        assertThat(roleHasPermission("it_technician", "comms.test_send")).isTrue();
        assertThat(roleHasPermission("it_technician", "comms.manage")).isFalse();
        assertThat(roleHasPermission("teacher", "comms.view")).isFalse();
    }

    @Test
    void deliveryEventsTableIsStrictlyAppendOnlyWithThrow51025() throws SQLException {
        long eventId = insert("""
                INSERT INTO dbo.comms_delivery_events
                    (channel, provider_type, status, external_message_id, recipient_hash_sha256, http_status)
                VALUES (N'email_otp', N'smtp', N'sent', N'msg-v042-1', N'%s', 250)
                """.formatted(SAMPLE_HASH));

        SQLException updateErr = catchThrowableOfType(
                () -> execute("UPDATE dbo.comms_delivery_events SET status = N'failed' WHERE id = " + eventId),
                SQLException.class);
        assertThat((Throwable) updateErr).isNotNull();
        assertThat(updateErr.getErrorCode()).isEqualTo(APPEND_ONLY_COMMS_VIOLATION);

        SQLException deleteErr = catchThrowableOfType(
                () -> execute("DELETE FROM dbo.comms_delivery_events WHERE id = " + eventId),
                SQLException.class);
        assertThat((Throwable) deleteErr).isNotNull();
        assertThat(deleteErr.getErrorCode()).isEqualTo(APPEND_ONLY_COMMS_VIOLATION);
    }

    @Test
    void providerConfigAuditTriggerLogsOnlySha256OfSecretCiphertextNeverRawValue() throws Exception {
        String fakeCiphertext = "{\"v\":2,\"dek\":\"opaque-secret-dek\",\"ct\":\"SUPER-RAW-CIPHER-TOKEN-XYZ\"}";
        long configId = new ActorContextConnection(dataSource()).callAs(districtAdminId, conn -> {
            try (PreparedStatement ps = conn.prepareStatement("""
                    INSERT INTO dbo.comms_provider_configs
                        (provider_type, enabled, host, port, tls_mode, username, from_address,
                         secret_ciphertext, kek_version, updated_by_user_id)
                    VALUES (N'smtp', 1, N'smtp.district.test', 587, N'starttls', N'mailer',
                            N'noreply@district.test', ?, N'kek-v1', ?)
                    """, Statement.RETURN_GENERATED_KEYS)) {
                ps.setString(1, fakeCiphertext);
                ps.setLong(2, districtAdminId);
                ps.executeUpdate();
                try (ResultSet keys = ps.getGeneratedKeys()) {
                    assertThat(keys.next()).isTrue();
                    return keys.getLong(1);
                }
            }
        });

        List<String> auditedColumns = new ArrayList<>();
        String loggedHash = null;
        try (Connection c = connect();
                PreparedStatement ps = c.prepareStatement("""
                        SELECT column_name, new_value, actor_user_id
                        FROM dbo.record_changes
                        WHERE table_name = N'comms_provider_configs' AND record_id = ?
                        """)) {
            ps.setLong(1, configId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String col = rs.getString("column_name");
                    String val = rs.getString("new_value");
                    auditedColumns.add(col);
                    assertThat(rs.getLong("actor_user_id")).isEqualTo(districtAdminId);
                    assertThat(val).doesNotContain("SUPER-RAW-CIPHER-TOKEN-XYZ");
                    assertThat(val).doesNotContain("opaque-secret-dek");
                    if ("secret_ciphertext_sha256".equals(col)) {
                        loggedHash = val;
                    }
                }
            }
        }
        assertThat(auditedColumns).contains("provider_type", "host", "secret_ciphertext_sha256");
        assertThat(auditedColumns).doesNotContain("secret_ciphertext");
        assertThat(loggedHash).isNotNull().matches("^[0-9A-F]{64}$");
    }

    @Test
    void sisQueryIsDeniedBaseTablesAndAllowedReportingViewByPermission() throws SQLException {
        execute("""
                INSERT INTO dbo.comms_delivery_events
                    (channel, provider_type, status, recipient_hash_sha256, http_status)
                VALUES (N'sms', N'twilio', N'delivered', N'%s', 201)
                """.formatted(SAMPLE_HASH));

        for (String table : List.of("dbo.comms_provider_configs", "dbo.comms_delivery_events")) {
            SisQueryException denied = catchThrowableOfType(
                    () -> RUNNER.queryAsUser(district(), districtAdminId, "SELECT TOP 1 * FROM " + table, TIMEOUT),
                    SisQueryException.class);
            assertThat(denied).isNotNull();
            assertThat(denied.getCause()).isInstanceOf(SQLException.class);
            assertThat(((SQLException) denied.getCause()).getErrorCode()).isEqualTo(PERMISSION_DENIED);
        }

        // District admin and IT technician hold comms.view -> see aggregate counts (no hashes/secrets).
        SisQueryResult adminResult = RUNNER.queryAsUser(
                district(), districtAdminId,
                "SELECT channel, provider_type, status, event_count FROM reporting_comms.delivery_summary_v",
                TIMEOUT);
        assertThat(adminResult.rows()).isNotEmpty();

        SisQueryResult techResult = RUNNER.queryAsUser(
                district(), itTechId,
                "SELECT channel, provider_type, status, event_count FROM reporting_comms.delivery_summary_v",
                TIMEOUT);
        assertThat(techResult.rows()).isNotEmpty();

        // Classroom teacher lacks comms.view -> 0 rows fail-closed.
        SisQueryResult teacherResult = RUNNER.queryAsUser(
                district(), teacherId,
                "SELECT channel, provider_type, status, event_count FROM reporting_comms.delivery_summary_v",
                TIMEOUT);
        assertThat(teacherResult.rows()).isEmpty();
    }

    @Test
    void schemaUsesExactNumericTypesAndNoDeleteCascade() throws SQLException {
        try (Connection c = connect(); Statement s = c.createStatement()) {
            try (ResultSet rs = s.executeQuery("""
                    SELECT COUNT(*)
                    FROM sys.columns col
                    JOIN sys.types t ON t.user_type_id = col.user_type_id
                    WHERE col.object_id IN (OBJECT_ID(N'dbo.comms_provider_configs'), OBJECT_ID(N'dbo.comms_delivery_events'))
                      AND t.name IN (N'float', N'real')
                    """)) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getInt(1)).isZero();
            }
            try (ResultSet rs = s.executeQuery("""
                    SELECT COUNT(*)
                    FROM sys.foreign_keys
                    WHERE parent_object_id IN (OBJECT_ID(N'dbo.comms_provider_configs'), OBJECT_ID(N'dbo.comms_delivery_events'))
                      AND delete_referential_action <> 0
                    """)) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getInt(1)).isZero();
            }
        }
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
                "comms-v042", "Comms Test District", Set.of("comms-v042.test"),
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
