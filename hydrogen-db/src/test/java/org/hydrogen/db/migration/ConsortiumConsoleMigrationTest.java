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
 * Live SQL Server verification for {@code V050__consortium_console.sql}:
 * <ul>
 *   <li>Dual-synced {@code consortium.manage} permission ({@code sort_order = 2280},
 *       default {@code district_admin}) in both {@code dbo.permissions} and {@code dbo.role_permissions};</li>
 *   <li>All 5 tables with exact numeric types, {@code ON DELETE NO ACTION} on every FK, singleton seed row,
 *       and CHECK / UNIQUE constraints;</li>
 *   <li>Set-based {@code dbo.record_changes} audit triggers capturing {@code actor_user_id} on all 5 tables;</li>
 *   <li>Explicit {@code DENY SELECT, INSERT, UPDATE, DELETE} to {@code sis_query} on all 5 tables.</li>
 * </ul>
 */
class ConsortiumConsoleMigrationTest {

    private static final int PERMISSION_DENIED = 229;
    private static final Duration TIMEOUT = Duration.ofSeconds(30);
    private static final List<String> NEW_TABLES = List.of(
            "consortium_settings",
            "consortium_blueprints",
            "consortium_districts",
            "consortium_program_links",
            "consortium_provisioning_runs");

    private static final HydrogenMigrator MIGRATOR = new HydrogenMigrator();
    private static final SisQueryRunner RUNNER = new SisQueryRunner();

    private static String db;
    private static long adminId;

    @BeforeAll
    static void migrateAndSeed() throws SQLException {
        db = SharedSqlServer.createDatabase("consortium_v050");
        MIGRATOR.migrateDistrict(district(), dataSource());

        insert("INSERT INTO dbo.districts (slug, name) VALUES (N'cons-v050', N'Regional Service ISD')");
        adminId = insert("INSERT INTO dbo.users (email, display_name, status) "
                + "VALUES (N'admin@v050.test', N'Morgan Director', N'active')");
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
                        WHERE permission_key = N'consortium.manage'
                        """);
                ResultSet rs = ps.executeQuery()) {
            assertThat(rs.next()).isTrue();
            assertThat(rs.getInt("sort_order")).isEqualTo(2280);
            assertThat(rs.getString("default_role_keys")).isEqualTo("district_admin");
        }

        List<String> assignedRoles = new ArrayList<>();
        try (Connection c = connect();
                PreparedStatement ps = c.prepareStatement("""
                        SELECT r.role_key
                        FROM dbo.role_permissions AS rp
                        JOIN dbo.roles AS r ON r.id = rp.role_id
                        WHERE rp.permission_key = N'consortium.manage'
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
                        OBJECT_ID(N'dbo.consortium_settings'),
                        OBJECT_ID(N'dbo.consortium_blueprints'),
                        OBJECT_ID(N'dbo.consortium_districts'),
                        OBJECT_ID(N'dbo.consortium_program_links'),
                        OBJECT_ID(N'dbo.consortium_provisioning_runs')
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
                        OBJECT_ID(N'dbo.consortium_settings'),
                        OBJECT_ID(N'dbo.consortium_blueprints'),
                        OBJECT_ID(N'dbo.consortium_districts'),
                        OBJECT_ID(N'dbo.consortium_program_links'),
                        OBJECT_ID(N'dbo.consortium_provisioning_runs')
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
                        OBJECT_ID(N'dbo.consortium_settings'),
                        OBJECT_ID(N'dbo.consortium_blueprints'),
                        OBJECT_ID(N'dbo.consortium_districts'),
                        OBJECT_ID(N'dbo.consortium_program_links'),
                        OBJECT_ID(N'dbo.consortium_provisioning_runs')
                    )
                    """)) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getInt(1)).isEqualTo(9);
            }

            try (ResultSet rs = s.executeQuery("""
                    SELECT id, consortium_name, base_domain, sql_server_host, db_name_prefix,
                           default_sso_provider, default_midatahub_enabled,
                           default_terminology_json, default_modules_json
                    FROM dbo.consortium_settings
                    """)) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getInt("id")).isEqualTo(1);
                assertThat(rs.getString("consortium_name")).isEqualTo("Regional Education Service Consortium");
                assertThat(rs.getString("base_domain")).isEqualTo("sis.consortium.local");
                assertThat(rs.getString("sql_server_host")).isEqualTo("127.0.0.1:1433");
                assertThat(rs.getString("db_name_prefix")).isEqualTo("hydrogen_lea_");
                assertThat(rs.getString("default_sso_provider")).isEqualTo("oidc_entra");
                assertThat(rs.getBoolean("default_midatahub_enabled")).isTrue();
                assertThat(rs.getString("default_terminology_json")).isEqualTo("{}");
                assertThat(rs.getString("default_modules_json")).isEqualTo("{}");
                assertThat(rs.next()).isFalse();
            }
        }
    }

    @Test
    void constraintsEnforceSingletonSlugsKindsStatusesProgramLinksAndUniqueness() throws SQLException {
        // Singleton id = 2 rejected
        assertThatThrownBy(() -> execute(
                "INSERT INTO dbo.consortium_settings (id) VALUES (2)"))
                .isInstanceOf(SQLException.class);

        // Invalid default_sso_provider rejected
        assertThatThrownBy(() -> execute(
                "UPDATE dbo.consortium_settings SET default_sso_provider = N'saml_legacy' WHERE id = 1"))
                .isInstanceOf(SQLException.class);

        // Blueprints: valid insert, case-insensitive duplicate key rejected, invalid entity_kind / sso rejected
        long blueprintId = insert(
                "INSERT INTO dbo.consortium_blueprints (blueprint_key, display_name, entity_kind, sso_provider, created_by_user_id) "
                        + "VALUES (N'standard-lea', N'Standard K-12 LEA', N'lea', N'oidc_entra', " + adminId + ")");
        assertThat(blueprintId).isPositive();

        assertThatThrownBy(() -> execute(
                "INSERT INTO dbo.consortium_blueprints (blueprint_key, display_name, created_by_user_id) "
                        + "VALUES (N'STANDARD-LEA', N'Duplicate Key', " + adminId + ")"))
                .isInstanceOf(SQLException.class);

        assertThatThrownBy(() -> execute(
                "INSERT INTO dbo.consortium_blueprints (blueprint_key, display_name, entity_kind) "
                        + "VALUES (N'bad-kind', N'Bad Kind', N'private_school')"))
                .isInstanceOf(SQLException.class);

        assertThatThrownBy(() -> execute(
                "INSERT INTO dbo.consortium_blueprints (blueprint_key, display_name, sso_provider) "
                        + "VALUES (N'bad-sso', N'Bad SSO', N'ldap_bind')"))
                .isInstanceOf(SQLException.class);

        // Hosted districts: valid inserts, slug format, uniqueness, status, health status, onboarding_pct
        long sendingId = insert(
                "INSERT INTO dbo.consortium_districts "
                        + "(slug, display_name, state_district_code, entity_kind, hostname, database_name, jdbc_url, status, blueprint_id, created_by_user_id) "
                        + "VALUES (N'oak-ridge', N'Oak Ridge Public Schools', N'33010', N'lea', "
                        + "N'oak-ridge.sis.consortium.local', N'hydrogen_lea_oak_ridge', "
                        + "N'jdbc:sqlserver://127.0.0.1:1433;databaseName=hydrogen_lea_oak_ridge', "
                        + "N'live', " + blueprintId + ", " + adminId + ")");
        assertThat(sendingId).isPositive();

        long hostId = insert(
                "INSERT INTO dbo.consortium_districts "
                        + "(slug, display_name, state_district_code, entity_kind, hostname, database_name, jdbc_url, status, created_by_user_id) "
                        + "VALUES (N'regional-cte', N'Regional Career Technical Center', N'33000', N'cte_consortium', "
                        + "N'cte.sis.consortium.local', N'hydrogen_lea_regional_cte', "
                        + "N'jdbc:sqlserver://127.0.0.1:1433;databaseName=hydrogen_lea_regional_cte', "
                        + "N'live', " + adminId + ")");
        assertThat(hostId).isPositive();

        // Invalid slugs (uppercase, leading hyphen, trailing hyphen, underscore)
        for (String badSlug : List.of("Upper-Slug", "-leading", "trailing-", "has_underscore")) {
            assertThatThrownBy(() -> execute(
                    "INSERT INTO dbo.consortium_districts (slug, display_name, hostname, database_name, jdbc_url) "
                            + "VALUES (N'" + badSlug + "', N'Bad Slug District', N'" + badSlug + ".test', "
                            + "N'db_" + badSlug + "', N'jdbc:sqlserver://127.0.0.1:1433;databaseName=x')"))
                    .as("slug rejected: " + badSlug)
                    .isInstanceOf(SQLException.class);
        }

        // Duplicate slug / hostname / database_name rejected
        assertThatThrownBy(() -> execute(
                "INSERT INTO dbo.consortium_districts (slug, display_name, hostname, database_name, jdbc_url) "
                        + "VALUES (N'oak-ridge', N'Dup Slug', N'dup1.test', N'db_dup1', N'jdbc:sqlserver://127.0.0.1:1433;databaseName=db_dup1')"))
                .isInstanceOf(SQLException.class);

        assertThatThrownBy(() -> execute(
                "INSERT INTO dbo.consortium_districts (slug, display_name, hostname, database_name, jdbc_url) "
                        + "VALUES (N'dup-host', N'Dup Host', N'OAK-RIDGE.SIS.CONSORTIUM.LOCAL', N'db_dup2', N'jdbc:sqlserver://127.0.0.1:1433;databaseName=db_dup2')"))
                .isInstanceOf(SQLException.class);

        assertThatThrownBy(() -> execute(
                "INSERT INTO dbo.consortium_districts (slug, display_name, hostname, database_name, jdbc_url) "
                        + "VALUES (N'dup-db', N'Dup DB', N'dup3.test', N'HYDROGEN_LEA_OAK_RIDGE', N'jdbc:sqlserver://127.0.0.1:1433;databaseName=db_dup3')"))
                .isInstanceOf(SQLException.class);

        // Invalid status, health status, and onboarding_pct > 100 rejected
        assertThatThrownBy(() -> execute(
                "UPDATE dbo.consortium_districts SET status = N'archived' WHERE id = " + sendingId))
                .isInstanceOf(SQLException.class);

        assertThatThrownBy(() -> execute(
                "UPDATE dbo.consortium_districts SET last_health_status = N'unknown' WHERE id = " + sendingId))
                .isInstanceOf(SQLException.class);

        assertThatThrownBy(() -> execute(
                "UPDATE dbo.consortium_districts SET onboarding_pct = 101 WHERE id = " + sendingId))
                .isInstanceOf(SQLException.class);

        // Program links: valid link succeeds, self-link rejected, invalid program_kind rejected
        long linkId = insert(
                "INSERT INTO dbo.consortium_program_links "
                        + "(sending_district_id, host_district_id, program_kind, program_name, host_building_code, created_by_user_id) "
                        + "VALUES (" + sendingId + ", " + hostId + ", N'cte', N'Welding & Manufacturing', N'04512', " + adminId + ")");
        assertThat(linkId).isPositive();

        assertThatThrownBy(() -> execute(
                "INSERT INTO dbo.consortium_program_links "
                        + "(sending_district_id, host_district_id, program_kind, program_name) "
                        + "VALUES (" + sendingId + ", " + sendingId + ", N'cte', N'Self Link')"))
                .isInstanceOf(SQLException.class);

        assertThatThrownBy(() -> execute(
                "INSERT INTO dbo.consortium_program_links "
                        + "(sending_district_id, host_district_id, program_kind, program_name) "
                        + "VALUES (" + sendingId + ", " + hostId + ", N'athletics', N'Bad Kind')"))
                .isInstanceOf(SQLException.class);

        // Provisioning runs: valid insert, invalid run_kind / status rejected
        long runId = insert(
                "INSERT INTO dbo.consortium_provisioning_runs "
                        + "(consortium_district_id, run_kind, status, schema_version_after, summary_text, executed_by_user_id) "
                        + "VALUES (" + sendingId + ", N'migrate_flyway', N'succeeded', N'V050', N'Migrated to V050', " + adminId + ")");
        assertThat(runId).isPositive();

        assertThatThrownBy(() -> execute(
                "INSERT INTO dbo.consortium_provisioning_runs (consortium_district_id, run_kind, status, summary_text) "
                        + "VALUES (" + sendingId + ", N'drop_db', N'succeeded', N'Invalid run kind')"))
                .isInstanceOf(SQLException.class);

        assertThatThrownBy(() -> execute(
                "INSERT INTO dbo.consortium_provisioning_runs (consortium_district_id, run_kind, status, summary_text) "
                        + "VALUES (" + sendingId + ", N'health_check', N'cancelled', N'Invalid status')"))
                .isInstanceOf(SQLException.class);
    }

    @Test
    void auditTriggersRecordChangesWithActorAcrossAllFiveTables() throws Exception {
        try {
            new ActorContextConnection(dataSource()).runAs(adminId, conn -> {
            try (PreparedStatement ps = conn.prepareStatement("""
                    UPDATE dbo.consortium_settings
                       SET consortium_name = N'Ingham Regional Education Consortium',
                           isd_code = N'33000',
                           updated_by_user_id = ?,
                           updated_at = SYSUTCDATETIME()
                     WHERE id = 1
                    """)) {
                ps.setLong(1, adminId);
                ps.executeUpdate();
            }

            long blueprintId;
            try (PreparedStatement ps = conn.prepareStatement("""
                    INSERT INTO dbo.consortium_blueprints
                        (blueprint_key, display_name, entity_kind, sso_provider, created_by_user_id)
                    VALUES (N'audit-psa', N'Audit Charter Blueprint', N'psa', N'oidc_google', ?)
                    """, Statement.RETURN_GENERATED_KEYS)) {
                ps.setLong(1, adminId);
                ps.executeUpdate();
                try (ResultSet rs = ps.getGeneratedKeys()) {
                    assertThat(rs.next()).isTrue();
                    blueprintId = rs.getLong(1);
                }
            }

            long sendingDistrictId;
            try (PreparedStatement ps = conn.prepareStatement("""
                    INSERT INTO dbo.consortium_districts
                        (slug, display_name, entity_kind, hostname, database_name, jdbc_url, status, blueprint_id, created_by_user_id)
                    VALUES (N'audit-lea', N'Audit Sending LEA', N'lea', N'audit-lea.sis.consortium.local',
                            N'hydrogen_lea_audit_lea', N'jdbc:sqlserver://127.0.0.1:1433;databaseName=hydrogen_lea_audit_lea',
                            N'onboarding', ?, ?)
                    """, Statement.RETURN_GENERATED_KEYS)) {
                ps.setLong(1, blueprintId);
                ps.setLong(2, adminId);
                ps.executeUpdate();
                try (ResultSet rs = ps.getGeneratedKeys()) {
                    assertThat(rs.next()).isTrue();
                    sendingDistrictId = rs.getLong(1);
                }
            }

            long hostDistrictId;
            try (PreparedStatement ps = conn.prepareStatement("""
                    INSERT INTO dbo.consortium_districts
                        (slug, display_name, entity_kind, hostname, database_name, jdbc_url, status, created_by_user_id)
                    VALUES (N'audit-center', N'Audit ISD Center', N'isd_center', N'audit-center.sis.consortium.local',
                            N'hydrogen_lea_audit_center', N'jdbc:sqlserver://127.0.0.1:1433;databaseName=hydrogen_lea_audit_center',
                            N'live', ?)
                    """, Statement.RETURN_GENERATED_KEYS)) {
                ps.setLong(1, adminId);
                ps.executeUpdate();
                try (ResultSet rs = ps.getGeneratedKeys()) {
                    assertThat(rs.next()).isTrue();
                    hostDistrictId = rs.getLong(1);
                }
            }

            try (PreparedStatement ps = conn.prepareStatement("""
                    INSERT INTO dbo.consortium_program_links
                        (sending_district_id, host_district_id, program_kind, program_name, created_by_user_id)
                    VALUES (?, ?, N'center_based_sped', N'Center Transition Program', ?)
                    """)) {
                ps.setLong(1, sendingDistrictId);
                ps.setLong(2, hostDistrictId);
                ps.setLong(3, adminId);
                ps.executeUpdate();
            }

            try (PreparedStatement ps = conn.prepareStatement("""
                    INSERT INTO dbo.consortium_provisioning_runs
                        (consortium_district_id, run_kind, status, summary_text, executed_by_user_id)
                    VALUES (?, N'export_scripts', N'dry_run', N'Generated district deployment scripts', ?)
                    """)) {
                ps.setLong(1, sendingDistrictId);
                ps.setLong(2, adminId);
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
        } finally {
            execute("UPDATE dbo.consortium_settings SET consortium_name = N'Regional Education Service Consortium', isd_code = NULL, updated_by_user_id = NULL WHERE id = 1");
        }
    }

    @Test
    void sisQueryIsDeniedAllFiveConsortiumTables() {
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
                "cons-v050", "Regional Service ISD", Set.of("cons-v050.test"),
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
