package org.hydrogen.db.migration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import java.math.BigDecimal;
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
 * Live SQL Server verification for {@code V080__outbound_rostering_oneroster_and_clever.sql}:
 * <ul>
 *   <li>Permission dual-sync for {@code rostering.manage} ({@code area = 'Integrations'},
 *       {@code sort_order = 2830}, {@code sensitive = 1},
 *       {@code default_role_keys = 'district_admin,it_technician'}) into both
 *       {@code dbo.permissions} and {@code dbo.role_permissions};</li>
 *   <li>All 4 new tables ({@code dbo.rostering_oauth_clients}, {@code dbo.rostering_access_tokens},
 *       {@code dbo.oneroster_line_item_links}, {@code dbo.rostering_export_runs}) with exact numeric types
 *       (zero FLOAT/REAL), {@code ON DELETE NO ACTION} on every FK, and CHECK constraints;</li>
 *   <li>Explicit {@code sis_query} SQL error {@code 229} denial on all 4 tables;</li>
 *   <li>Append-only immutability trigger {@code dbo.trg_rostering_export_runs_immutable}
 *       blocking UPDATE and DELETE with SQL error {@code 52080};</li>
 *   <li>Set-based {@code dbo.record_changes} audit triggers on {@code dbo.rostering_oauth_clients}
 *       (recording {@code secret_hash_sha256}, never plaintext) and {@code dbo.oneroster_line_item_links}.</li>
 * </ul>
 */
class OutboundRosteringMigrationTest {

    private static final int PERMISSION_DENIED = 229;
    private static final int APPEND_ONLY_ERROR = 52080;
    private static final Duration TIMEOUT = Duration.ofSeconds(30);
    private static final String SAMPLE_SHA256 =
            "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";

    private static final HydrogenMigrator MIGRATOR = new HydrogenMigrator();
    private static final SisQueryRunner RUNNER = new SisQueryRunner();

    private static String db;
    private static long districtId;
    private static long schoolId;
    private static long adminUserId;
    private static long assignmentId;

    @BeforeAll
    static void migrateAndSeed() throws SQLException {
        db = SharedSqlServer.createDatabase("rostering_v080");
        MIGRATOR.migrateDistrict(district(), dataSource());

        districtId = insert(
                "INSERT INTO dbo.districts (slug, name) VALUES (N'v080-dist', N'V080 Rostering District')");
        schoolId = insert(
                "INSERT INTO dbo.schools (district_id, name) VALUES (" + districtId + ", N'Riverview High')");
        adminUserId = insert(
                "INSERT INTO dbo.users (email, display_name) VALUES (N'admin@v080.test', N'District Admin')");
        assignRole(adminUserId, "district_admin", null);

        long syId = insert(
                "INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) "
                        + "VALUES (N'2026-27', '2026-08-25', '2027-06-15', 1)");
        long gpId = insert(
                "INSERT INTO dbo.grading_periods (school_year_id, school_id, code, name, starts_on, ends_on, status) "
                        + "VALUES (" + syId + ", " + schoolId + ", N'Q1', N'Quarter 1', '2026-08-25', '2026-11-01', N'open')");
        long courseId = insert(
                "INSERT INTO dbo.courses (district_id, course_code, title) "
                        + "VALUES (" + districtId + ", N'MATH101', N'Algebra I')");
        long sectionId = insert(
                "INSERT INTO dbo.sections (school_year_id, school_id, course_id, section_number, room, active) "
                        + "VALUES (" + syId + ", " + schoolId + ", " + courseId + ", N'01', N'204', 1)");
        assignmentId = insert(
                "INSERT INTO dbo.assignments (section_id, grading_period_id, title, points_possible, published, active) "
                        + "VALUES (" + sectionId + ", " + gpId + ", N'Quiz 1', 100.00, 1, 1)");
    }

    @AfterAll
    static void tearDown() {
        SharedSqlServer.dropDatabaseQuietly(db);
    }

    @Test
    void permissionDualSyncSeedsRosteringManageAndGrantsDefaultRoles() throws SQLException {
        try (Connection c = connect();
                PreparedStatement ps = c.prepareStatement("""
                        SELECT area, label, default_role_keys, sort_order, sensitive
                        FROM dbo.permissions
                        WHERE permission_key COLLATE DATABASE_DEFAULT = N'rostering.manage'
                        """);
                ResultSet rs = ps.executeQuery()) {
            assertThat(rs.next()).isTrue();
            assertThat(rs.getString("area")).isEqualTo("Integrations");
            assertThat(rs.getString("label")).isEqualTo("OneRoster + Clever rostering");
            assertThat(rs.getString("default_role_keys")).isEqualTo("district_admin,it_technician");
            assertThat(rs.getInt("sort_order")).isEqualTo(2830);
            assertThat(rs.getBoolean("sensitive")).isTrue();
        }

        for (String roleKey : List.of("district_admin", "it_technician")) {
            try (Connection c = connect();
                    PreparedStatement ps = c.prepareStatement("""
                            SELECT COUNT(*)
                            FROM dbo.role_permissions rp
                            JOIN dbo.roles r ON r.id = rp.role_id
                            WHERE r.role_key COLLATE DATABASE_DEFAULT = ?
                              AND rp.permission_key COLLATE DATABASE_DEFAULT = N'rostering.manage'
                            """)) {
                ps.setString(1, roleKey);
                try (ResultSet rs = ps.executeQuery()) {
                    assertThat(rs.next()).isTrue();
                    assertThat(rs.getInt(1)).as("role %s should hold rostering.manage", roleKey).isEqualTo(1);
                }
            }
        }
    }

    @Test
    void schemaHasAllFourTablesZeroFloatZeroCascadeAndStrictChecks() throws SQLException {
        try (Connection c = connect(); Statement s = c.createStatement();
                ResultSet rs = s.executeQuery("""
                        SELECT COUNT(*)
                        FROM sys.tables
                        WHERE schema_id = SCHEMA_ID(N'dbo')
                          AND name IN (
                              N'rostering_oauth_clients',
                              N'rostering_access_tokens',
                              N'oneroster_line_item_links',
                              N'rostering_export_runs'
                          )
                        """)) {
            assertThat(rs.next()).isTrue();
            assertThat(rs.getInt(1)).isEqualTo(4);
        }

        try (Connection c = connect(); Statement s = c.createStatement();
                ResultSet rs = s.executeQuery("""
                        SELECT COUNT(*)
                        FROM sys.columns col
                        JOIN sys.types t ON t.user_type_id = col.user_type_id
                        WHERE col.object_id IN (
                            OBJECT_ID(N'dbo.rostering_oauth_clients'),
                            OBJECT_ID(N'dbo.rostering_access_tokens'),
                            OBJECT_ID(N'dbo.oneroster_line_item_links'),
                            OBJECT_ID(N'dbo.rostering_export_runs')
                        )
                          AND t.name IN (N'float', N'real')
                        """)) {
            assertThat(rs.next()).isTrue();
            assertThat(rs.getInt(1)).isZero();
        }

        // Every FK on all four tables must use ON DELETE NO ACTION (delete_referential_action = 0).
        try (Connection c = connect(); Statement s = c.createStatement();
                ResultSet rs = s.executeQuery("""
                        SELECT COUNT(*)
                        FROM sys.foreign_keys
                        WHERE parent_object_id IN (
                            OBJECT_ID(N'dbo.rostering_oauth_clients'),
                            OBJECT_ID(N'dbo.rostering_access_tokens'),
                            OBJECT_ID(N'dbo.oneroster_line_item_links'),
                            OBJECT_ID(N'dbo.rostering_export_runs')
                        )
                          AND delete_referential_action <> 0
                        """)) {
            assertThat(rs.next()).isTrue();
            assertThat(rs.getInt(1)).isZero();
        }

        // Invalid oneroster_version rejected.
        SQLException badVersion = catchThrowableOfType(() -> insert("""
                INSERT INTO dbo.rostering_oauth_clients
                    (client_id, name, secret_hash_sha256, allowed_scopes, oneroster_version, school_scope_ids_json)
                VALUES (N'bad-ver', N'Bad Ver', N'%s', N'roster.readonly', N'2.0', N'[]')
                """.formatted(SAMPLE_SHA256)), SQLException.class);
        assertThat((Throwable) badVersion).isNotNull();

        // Invalid JSON rejected.
        SQLException badJson = catchThrowableOfType(() -> insert("""
                INSERT INTO dbo.rostering_oauth_clients
                    (client_id, name, secret_hash_sha256, allowed_scopes, oneroster_version, school_scope_ids_json)
                VALUES (N'bad-json', N'Bad JSON', N'%s', N'roster.readonly', N'both', N'not-json')
                """.formatted(SAMPLE_SHA256)), SQLException.class);
        assertThat((Throwable) badJson).isNotNull();

        // Invalid export_format rejected.
        SQLException badFormat = catchThrowableOfType(() -> insert("""
                INSERT INTO dbo.rostering_export_runs
                    (export_format, trigger_source, actor_user_id, school_count, row_count, sha256_hex, byte_size, status, summary)
                VALUES (N'unknown_csv', N'manual', %d, 1, 10, N'%s', 512, N'succeeded', N'bad format')
                """.formatted(adminUserId, SAMPLE_SHA256)), SQLException.class);
        assertThat((Throwable) badFormat).isNotNull();
    }

    @Test
    void oauthClientAndLineItemLinksAuditTriggersRecordChanges() throws Exception {
        long clientPkId = new ActorContextConnection(dataSource()).callAs(adminUserId, conn -> {
            try (PreparedStatement ps = conn.prepareStatement("""
                    INSERT INTO dbo.rostering_oauth_clients
                        (client_id, name, secret_hash_sha256, allowed_scopes, oneroster_version, school_scope_ids_json, created_by_user_id)
                    VALUES (N'or_mig_client', N'Clever Sync Client', ?, N'roster.readonly gradebook.createput', N'both', N'[]', ?)
                    """, Statement.RETURN_GENERATED_KEYS)) {
                ps.setString(1, SAMPLE_SHA256);
                ps.setLong(2, adminUserId);
                ps.executeUpdate();
                try (ResultSet keys = ps.getGeneratedKeys()) {
                    assertThat(keys.next()).isTrue();
                    return keys.getLong(1);
                }
            }
        });

        Map<String, String> clientAudit = auditedNewValues("rostering_oauth_clients", clientPkId, adminUserId);
        assertThat(clientAudit)
                .containsEntry("client_id", "or_mig_client")
                .containsEntry("name", "Clever Sync Client")
                .containsEntry("secret_hash_sha256", SAMPLE_SHA256)
                .containsEntry("oneroster_version", "both");

        long linkId = new ActorContextConnection(dataSource()).callAs(adminUserId, conn -> {
            try (PreparedStatement ps = conn.prepareStatement("""
                    INSERT INTO dbo.oneroster_line_item_links
                        (sourced_id, assignment_id, client_pk_id, result_value_min, result_value_max)
                    VALUES (N'ext-li-v080', ?, ?, ?, ?)
                    """, Statement.RETURN_GENERATED_KEYS)) {
                ps.setLong(1, assignmentId);
                ps.setLong(2, clientPkId);
                ps.setBigDecimal(3, BigDecimal.ZERO);
                ps.setBigDecimal(4, new BigDecimal("100.00"));
                ps.executeUpdate();
                try (ResultSet keys = ps.getGeneratedKeys()) {
                    assertThat(keys.next()).isTrue();
                    return keys.getLong(1);
                }
            }
        });

        Map<String, String> linkAudit = auditedNewValues("oneroster_line_item_links", linkId, adminUserId);
        assertThat(linkAudit)
                .containsEntry("sourced_id", "ext-li-v080")
                .containsEntry("assignment_id", String.valueOf(assignmentId));
    }

    @Test
    void exportRunsIsStrictlyAppendOnlyAndAllFourTablesDeniedToSisQuery() throws SQLException {
        long runId = insert("""
                INSERT INTO dbo.rostering_export_runs
                    (export_format, trigger_source, actor_user_id, school_count, row_count,
                     sha256_hex, byte_size, status, summary)
                VALUES (N'oneroster_1_2_csv', N'manual', %d, 1, 25, N'%s', 2048, N'succeeded', N'Test export')
                """.formatted(adminUserId, SAMPLE_SHA256));
        assertThat(runId).isPositive();

        SQLException updateBlocked = catchThrowableOfType(() -> {
            try (Connection c = connect(); Statement s = c.createStatement()) {
                s.executeUpdate("UPDATE dbo.rostering_export_runs SET status = N'failed' WHERE id = " + runId);
            }
        }, SQLException.class);
        assertThat((Throwable) updateBlocked).isNotNull();
        assertThat(updateBlocked.getErrorCode()).isEqualTo(APPEND_ONLY_ERROR);

        SQLException deleteBlocked = catchThrowableOfType(() -> {
            try (Connection c = connect(); Statement s = c.createStatement()) {
                s.executeUpdate("DELETE FROM dbo.rostering_export_runs WHERE id = " + runId);
            }
        }, SQLException.class);
        assertThat((Throwable) deleteBlocked).isNotNull();
        assertThat(deleteBlocked.getErrorCode()).isEqualTo(APPEND_ONLY_ERROR);

        for (String table : List.of(
                "dbo.rostering_oauth_clients",
                "dbo.rostering_access_tokens",
                "dbo.oneroster_line_item_links",
                "dbo.rostering_export_runs")) {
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
                "v080-dist",
                "V080 Rostering District",
                Set.of("v080.test"),
                SharedSqlServer.jdbcUrl(db),
                null,
                SharedSqlServer.username(),
                SharedSqlServer.password(),
                null,
                null,
                TenantDescriptor.STATUS_ACTIVE);
    }
}
