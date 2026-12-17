package org.hydrogen.db.migration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import java.nio.charset.StandardCharsets;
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
 * Live SQL Server verification for {@code V077__k12_sso_providers_rapididentity_classlink_clever.sql}:
 * <ul>
 *   <li>Permission dual-sync for {@code security.sso_providers_manage} ({@code area = 'district'},
 *       {@code sort_order = 2810}, {@code sensitive = 1}, {@code default_role_keys = 'district_admin'})
 *       into both {@code dbo.permissions} and {@code dbo.role_permissions};</li>
 *   <li>Widened {@code ck_district_oidc_configs_provider} accepting {@code rapididentity}, {@code classlink},
 *       and {@code clever} while rejecting invalid provider keys;</li>
 *   <li>New K-12 SSO columns ({@code external_district_id}, {@code authorization_uri}, {@code token_uri},
 *       {@code userinfo_uri}, {@code sis_id_claim}, {@code allow_student_portal_sso}) with exact numeric types;</li>
 *   <li>Set-based {@code dbo.trg_district_oidc_configs_record_changes} auditing {@code client_secret_sha256}
 *       only and never raw secret bytes;</li>
 *   <li>Explicit {@code sis_query} SQL error {@code 229} denial on {@code dbo.district_oidc_configs}.</li>
 * </ul>
 */
class K12SsoProvidersMigrationTest {

    private static final int PERMISSION_DENIED = 229;
    private static final Duration TIMEOUT = Duration.ofSeconds(30);

    private static final HydrogenMigrator MIGRATOR = new HydrogenMigrator();
    private static final SisQueryRunner RUNNER = new SisQueryRunner();

    private static String db;
    private static long adminUserId;

    @BeforeAll
    static void migrateAndSeed() throws SQLException {
        db = SharedSqlServer.createDatabase("k12_sso_v077");
        MIGRATOR.migrateDistrict(district(), dataSource());

        insert("INSERT INTO dbo.districts (slug, name) VALUES (N'v077-dist', N'V077 K-12 SSO District')");
        adminUserId = insert(
                "INSERT INTO dbo.users (email, display_name) VALUES (N'admin@v077.test', N'District Admin')");
        assignRole(adminUserId, "district_admin", null);
    }

    @AfterAll
    static void tearDown() {
        SharedSqlServer.dropDatabaseQuietly(db);
    }

    @Test
    void permissionDualSyncSeedsSsoProvidersManageAndGrantsDistrictAdmin() throws SQLException {
        try (Connection c = connect();
                PreparedStatement ps = c.prepareStatement("""
                        SELECT area, default_role_keys, sort_order, sensitive
                        FROM dbo.permissions
                        WHERE permission_key COLLATE DATABASE_DEFAULT = N'security.sso_providers_manage'
                        """)) {
            try (ResultSet rs = ps.executeQuery()) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getString("area")).isEqualTo("district");
                assertThat(rs.getString("default_role_keys")).isEqualTo("district_admin");
                assertThat(rs.getInt("sort_order")).isEqualTo(2810);
                assertThat(rs.getBoolean("sensitive")).isTrue();
            }
        }

        try (Connection c = connect();
                PreparedStatement ps = c.prepareStatement("""
                        SELECT COUNT(*)
                        FROM dbo.role_permissions rp
                        JOIN dbo.roles r ON r.id = rp.role_id
                        WHERE r.role_key COLLATE DATABASE_DEFAULT = N'district_admin'
                          AND rp.permission_key COLLATE DATABASE_DEFAULT = N'security.sso_providers_manage'
                        """)) {
            try (ResultSet rs = ps.executeQuery()) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getInt(1)).isEqualTo(1);
            }
        }
    }

    @Test
    void widenedProviderConstraintAcceptsK12ProvidersAndRejectsInvalidOnes() throws SQLException {
        long rapidId = insert("""
                INSERT INTO dbo.district_oidc_configs
                    (provider, display_name, issuer_uri, client_id, scopes, sis_id_claim)
                VALUES (N'rapididentity', N'RapidIdentity', N'https://demo.rapididentity.com/idp/oidc',
                        N'rapid-client-1', N'openid profile email', N'sis_id')
                """);
        long classLinkId = insert("""
                INSERT INTO dbo.district_oidc_configs
                    (provider, display_name, issuer_uri, client_id, scopes,
                     external_district_id, authorization_uri, token_uri, userinfo_uri, sis_id_claim, allow_student_portal_sso)
                VALUES (N'classlink', N'ClassLink LaunchPad', N'https://launchpad.classlink.com',
                        N'cl-client-1', N'profile full',
                        N'tenant-9901', N'https://launchpad.classlink.com/oauth2/v2/auth',
                        N'https://launchpad.classlink.com/oauth2/v2/token',
                        N'https://nodeapi.classlink.com/v2/my/info', N'SourcedId', 1)
                """);
        long cleverId = insert("""
                INSERT INTO dbo.district_oidc_configs
                    (provider, display_name, issuer_uri, client_id, scopes,
                     external_district_id, authorization_uri, token_uri, userinfo_uri, sis_id_claim, allow_student_portal_sso)
                VALUES (N'clever', N'Clever Instant Login', N'https://clever.com',
                        N'clever-client-1', N'read:user_id',
                        N'5f1234567890abcdef', N'https://clever.com/oauth/authorize',
                        N'https://clever.com/oauth/tokens',
                        N'https://api.clever.com/v3.0/me', N'sis_id', 0)
                """);

        assertThat(List.of(rapidId, classLinkId, cleverId)).allSatisfy(id -> assertThat(id).isPositive());

        try (Connection c = connect();
                PreparedStatement ps = c.prepareStatement(
                        "SELECT allow_student_portal_sso, sis_id_claim FROM dbo.district_oidc_configs WHERE id = ?")) {
            ps.setLong(1, rapidId);
            try (ResultSet rs = ps.executeQuery()) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getBoolean("allow_student_portal_sso")).isTrue();
                assertThat(rs.getString("sis_id_claim")).isEqualTo("sis_id");
            }
        }

        SQLException invalidProvider = catchThrowableOfType(() -> insert("""
                INSERT INTO dbo.district_oidc_configs
                    (provider, display_name, issuer_uri, client_id)
                VALUES (N'unknown_idp', N'Bogus Provider', N'https://bogus.example.org', N'bogus-1')
                """), SQLException.class);
        assertThat((Throwable) invalidProvider).isNotNull();

        // Zero FLOAT/REAL columns on dbo.district_oidc_configs.
        try (Connection c = connect(); Statement s = c.createStatement();
                ResultSet rs = s.executeQuery("""
                        SELECT COUNT(*)
                        FROM sys.columns col
                        JOIN sys.types t ON t.user_type_id = col.user_type_id
                        WHERE col.object_id = OBJECT_ID(N'dbo.district_oidc_configs')
                          AND t.name IN (N'float', N'real')
                        """)) {
            assertThat(rs.next()).isTrue();
            assertThat(rs.getInt(1)).isZero();
        }
    }

    @Test
    void auditTriggerLogsClientSecretSha256AndNeverRawCiphertext() throws Exception {
        byte[] sentinelBytes = "RAW_K12_SSO_CIPHERTEXT_SENTINEL".getBytes(StandardCharsets.UTF_8);

        long rowId = new ActorContextConnection(dataSource()).callAs(adminUserId, conn -> {
            try (PreparedStatement ps = conn.prepareStatement("""
                    INSERT INTO dbo.district_oidc_configs
                        (provider, display_name, issuer_uri, client_id, client_secret_ciphertext,
                         scopes, external_district_id, authorization_uri, token_uri, userinfo_uri,
                         sis_id_claim, allow_student_portal_sso, enabled)
                    VALUES (N'clever', N'Audited Clever', N'https://clever.com', N'clever-audit-client', ?,
                            N'read:user_id', N'dist-audit-42', N'https://clever.com/oauth/authorize',
                            N'https://clever.com/oauth/tokens', N'https://api.clever.com/v3.0/me',
                            N'sis_id', 1, 1)
                    """, Statement.RETURN_GENERATED_KEYS)) {
                ps.setBytes(1, sentinelBytes);
                ps.executeUpdate();
                try (ResultSet keys = ps.getGeneratedKeys()) {
                    assertThat(keys.next()).isTrue();
                    return keys.getLong(1);
                }
            }
        });

        Map<String, String> changes = auditedNewValues("district_oidc_configs", rowId, adminUserId);
        assertThat(changes)
                .containsEntry("provider", "clever")
                .containsEntry("display_name", "Audited Clever")
                .containsEntry("external_district_id", "dist-audit-42")
                .containsEntry("sis_id_claim", "sis_id")
                .containsEntry("allow_student_portal_sso", "1")
                .containsEntry("enabled", "1")
                .containsKey("client_secret_sha256")
                .doesNotContainKey("client_secret_ciphertext");
        assertThat(changes.get("client_secret_sha256"))
                .matches("^[0-9A-Fa-f]{64}$")
                .doesNotContain("RAW_K12_SSO_CIPHERTEXT_SENTINEL");
    }

    @Test
    void sisQueryIsDeniedDirectAccessToDistrictOidcConfigs() {
        SisQueryException denied = catchThrowableOfType(
                () -> RUNNER.queryAsUser(district(), adminUserId,
                        "SELECT TOP 1 * FROM dbo.district_oidc_configs", TIMEOUT),
                SisQueryException.class);
        assertThat(denied).as("sis_query denied on dbo.district_oidc_configs").isNotNull();
        assertThat(denied.getCause()).isInstanceOf(SQLException.class);
        assertThat(((SQLException) denied.getCause()).getErrorCode()).isEqualTo(PERMISSION_DENIED);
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
                "v077-dist",
                "V077 K-12 SSO District",
                Set.of("v077.test"),
                SharedSqlServer.jdbcUrl(db),
                null,
                SharedSqlServer.username(),
                SharedSqlServer.password(),
                null,
                null,
                TenantDescriptor.STATUS_ACTIVE);
    }
}
