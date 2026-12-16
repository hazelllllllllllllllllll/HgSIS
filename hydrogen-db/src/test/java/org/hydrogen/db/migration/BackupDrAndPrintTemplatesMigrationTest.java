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
 * Live SQL Server verification for {@code V059__backup_dr_and_print_templates.sql}:
 * permission dual-sync (sort_order 2540-2550), singleton {@code dbo.district_backup_policies} seed and
 * CHECK constraints, {@code dbo.district_backup_runs} and {@code dbo.print_letter_templates} seeded
 * templates + CHECK constraints, exact numeric types, zero {@code ON DELETE CASCADE}, set-based
 * {@code dbo.record_changes} audit triggers with {@link ActorContextConnection}, and explicit
 * {@code sis_query} SQL error 229 denials.
 */
class BackupDrAndPrintTemplatesMigrationTest {

    private static final int PERMISSION_DENIED = 229;
    private static final Duration TIMEOUT = Duration.ofSeconds(30);

    private static final HydrogenMigrator MIGRATOR = new HydrogenMigrator();
    private static final SisQueryRunner RUNNER = new SisQueryRunner();

    private static String db;
    private static long adminUserId;

    @BeforeAll
    static void migrateAndSeed() throws SQLException {
        db = SharedSqlServer.createDatabase("backup_dr_print_v059");
        MIGRATOR.migrateDistrict(district(), dataSource());

        insert("INSERT INTO dbo.districts (slug, name) VALUES (N'ops-v059', N'Operations V059 District')");
        adminUserId = insert("INSERT INTO dbo.users (email, display_name) VALUES (N'admin@v059.test', N'Alex OpsAdmin')");
        assignRole(adminUserId, "district_admin", null);
    }

    @AfterAll
    static void tearDown() {
        SharedSqlServer.dropDatabaseQuietly(db);
    }

    @Test
    void permissionsAreDualSyncedInPermissionsAndRolePermissions() throws SQLException {
        List<String> rows = new ArrayList<>();
        try (Connection c = connect();
                Statement s = c.createStatement();
                ResultSet rs = s.executeQuery("""
                        SELECT permission_key, area, label, default_role_keys, sort_order
                        FROM dbo.permissions
                        WHERE sort_order BETWEEN 2540 AND 2550
                        ORDER BY sort_order
                        """)) {
            while (rs.next()) {
                rows.add(rs.getString("permission_key") + "|" + rs.getString("area")
                        + "|" + rs.getString("label")
                        + "|" + rs.getString("default_role_keys")
                        + "|" + rs.getInt("sort_order"));
            }
        }
        assertThat(rows).containsExactly(
                "district.backups_manage|district|Backups & DR Rehearsals|district_admin|2540",
                "printing.mail_merge|enrollment|Print Studio (Badges, Labels & Letters)|district_admin,registrar,school_admin,attendance_clerk|2550");

        assertThat(roleHasPermission("district_admin", "district.backups_manage")).isTrue();
        assertThat(roleHasPermission("registrar", "district.backups_manage")).isFalse();
        assertThat(roleHasPermission("school_admin", "district.backups_manage")).isFalse();
        assertThat(roleHasPermission("teacher", "district.backups_manage")).isFalse();

        assertThat(roleHasPermission("district_admin", "printing.mail_merge")).isTrue();
        assertThat(roleHasPermission("registrar", "printing.mail_merge")).isTrue();
        assertThat(roleHasPermission("school_admin", "printing.mail_merge")).isTrue();
        assertThat(roleHasPermission("attendance_clerk", "printing.mail_merge")).isTrue();
        assertThat(roleHasPermission("teacher", "printing.mail_merge")).isFalse();
    }

    @Test
    void backupPolicySingletonSeedAndChecksAreEnforced() throws SQLException {
        try (Connection c = connect();
                Statement s = c.createStatement();
                ResultSet rs = s.executeQuery("""
                        SELECT id, enabled, backup_directory, schedule_cron, retention_days,
                               verify_checksum, compress_backup, rehearsal_cadence_days
                        FROM dbo.district_backup_policies
                        """)) {
            assertThat(rs.next()).isTrue();
            assertThat(rs.getInt("id")).isEqualTo(1);
            assertThat(rs.getBoolean("enabled")).isTrue();
            assertThat(rs.getString("backup_directory")).isEqualTo("C:\\ProgramData\\HydrogenSIS\\backups");
            assertThat(rs.getString("schedule_cron")).isEqualTo("0 2 * * *");
            assertThat(rs.getInt("retention_days")).isEqualTo(30);
            assertThat(rs.getBoolean("verify_checksum")).isTrue();
            assertThat(rs.getBoolean("compress_backup")).isTrue();
            assertThat(rs.getInt("rehearsal_cadence_days")).isEqualTo(30);
            assertThat(rs.next()).isFalse();
        }

        // Singleton CHECK (id = 1) rejects second row.
        SQLException secondPolicy = catchThrowableOfType(
                () -> execute("INSERT INTO dbo.district_backup_policies (id) VALUES (2)"),
                SQLException.class);
        assertThat((Throwable) secondPolicy).isNotNull();

        // Retention days CHECK (7..365).
        SQLException lowRetention = catchThrowableOfType(
                () -> execute("UPDATE dbo.district_backup_policies SET retention_days = 3 WHERE id = 1"),
                SQLException.class);
        assertThat((Throwable) lowRetention).isNotNull();

        SQLException highRetention = catchThrowableOfType(
                () -> execute("UPDATE dbo.district_backup_policies SET retention_days = 400 WHERE id = 1"),
                SQLException.class);
        assertThat((Throwable) highRetention).isNotNull();

        // Rehearsal cadence CHECK (1..180).
        SQLException zeroCadence = catchThrowableOfType(
                () -> execute("UPDATE dbo.district_backup_policies SET rehearsal_cadence_days = 0 WHERE id = 1"),
                SQLException.class);
        assertThat((Throwable) zeroCadence).isNotNull();

        SQLException highCadence = catchThrowableOfType(
                () -> execute("UPDATE dbo.district_backup_policies SET rehearsal_cadence_days = 200 WHERE id = 1"),
                SQLException.class);
        assertThat((Throwable) highCadence).isNotNull();

        // Status CHECKs on last_backup_status and last_rehearsal_status.
        SQLException badBackupStatus = catchThrowableOfType(
                () -> execute("UPDATE dbo.district_backup_policies SET last_backup_status = N'unknown' WHERE id = 1"),
                SQLException.class);
        assertThat((Throwable) badBackupStatus).isNotNull();

        SQLException badRehearsalStatus = catchThrowableOfType(
                () -> execute("UPDATE dbo.district_backup_policies SET last_rehearsal_status = N'ok' WHERE id = 1"),
                SQLException.class);
        assertThat((Throwable) badRehearsalStatus).isNotNull();
    }

    @Test
    void backupRunsAndSeededPrintLetterTemplatesEnforceChecks() throws SQLException {
        // Seeded letter templates exist with expected keys and categories.
        Map<String, String> templates = new LinkedHashMap<>();
        try (Connection c = connect();
                Statement s = c.createStatement();
                ResultSet rs = s.executeQuery("""
                        SELECT template_key, name, category, subject_line, body_template
                        FROM dbo.print_letter_templates
                        ORDER BY template_key
                        """)) {
            while (rs.next()) {
                templates.put(
                        rs.getString("template_key"),
                        rs.getString("category") + "|" + rs.getString("name") + "|" + rs.getString("subject_line"));
                assertThat(rs.getString("body_template")).contains("{{student_name}}");
            }
        }
        assertThat(templates.keySet()).containsExactly(
                "attendance-partner-letter",
                "records-verification-letter",
                "welcome-back-letter");
        assertThat(templates.get("welcome-back-letter"))
                .isEqualTo("welcome|Welcome Back Family Letter|Welcome to the New School Year at {{school_name}}");
        assertThat(templates.get("attendance-partner-letter"))
                .isEqualTo("attendance|Attendance Partnership Notice|Supporting {{student_name}}'s Daily Attendance at {{school_name}}");
        assertThat(templates.get("records-verification-letter"))
                .isEqualTo("enrollment|Enrollment & Records Verification|Student Enrollment Confirmation \u2014 {{student_name}}");

        // Invalid template category rejected.
        SQLException badCategory = catchThrowableOfType(() -> insert("""
                INSERT INTO dbo.print_letter_templates
                    (template_key, name, category, subject_line, body_template)
                VALUES (N'invalid-cat', N'Invalid', N'marketing', N'Subject', N'Body')
                """), SQLException.class);
        assertThat((Throwable) badCategory).isNotNull();

        // Duplicate template_key rejected.
        SQLException dupKey = catchThrowableOfType(() -> insert("""
                INSERT INTO dbo.print_letter_templates
                    (template_key, name, category, subject_line, body_template)
                VALUES (N'welcome-back-letter', N'Duplicate', N'welcome', N'Subject', N'Body')
                """), SQLException.class);
        assertThat((Throwable) dupKey).isNotNull();

        // Invalid backup run_kind rejected.
        SQLException badKind = catchThrowableOfType(() -> insert("""
                INSERT INTO dbo.district_backup_runs
                    (run_kind, trigger_source, status, database_name)
                VALUES (N'snapshot', N'manual', N'running', N'test_db')
                """), SQLException.class);
        assertThat((Throwable) badKind).isNotNull();

        // Invalid trigger_source rejected.
        SQLException badSource = catchThrowableOfType(() -> insert("""
                INSERT INTO dbo.district_backup_runs
                    (run_kind, trigger_source, status, database_name)
                VALUES (N'verify_only', N'api', N'running', N'test_db')
                """), SQLException.class);
        assertThat((Throwable) badSource).isNotNull();

        // Invalid status rejected.
        SQLException badStatus = catchThrowableOfType(() -> insert("""
                INSERT INTO dbo.district_backup_runs
                    (run_kind, trigger_source, status, database_name)
                VALUES (N'verify_only', N'manual', N'pending', N'test_db')
                """), SQLException.class);
        assertThat((Throwable) badStatus).isNotNull();

        // Invalid JSON in rehearsal_row_counts_json rejected.
        SQLException badJson = catchThrowableOfType(() -> insert("""
                INSERT INTO dbo.district_backup_runs
                    (run_kind, trigger_source, status, database_name, rehearsal_row_counts_json)
                VALUES (N'dr_rehearsal', N'manual', N'succeeded', N'test_db', N'{not-valid-json')
                """), SQLException.class);
        assertThat((Throwable) badJson).isNotNull();
    }

    @Test
    void auditTriggersLogRecordChangesWithActorContext() throws Exception {
        long templateId = -1L;
        try {
            new ActorContextConnection(dataSource()).runAs(adminUserId, conn -> {
                try (PreparedStatement ps = conn.prepareStatement("""
                        UPDATE dbo.district_backup_policies
                        SET retention_days = 45, updated_by_user_id = ?, updated_at = SYSUTCDATETIME()
                        WHERE id = 1
                        """)) {
                    ps.setLong(1, adminUserId);
                    ps.executeUpdate();
                }
            });

            long runId = new ActorContextConnection(dataSource()).callAs(adminUserId, conn -> {
                try (PreparedStatement ps = conn.prepareStatement("""
                        INSERT INTO dbo.district_backup_runs
                            (run_kind, trigger_source, status, database_name, rehearsal_row_counts_json,
                             summary_message, triggered_by_user_id)
                        VALUES (N'dr_rehearsal', N'manual', N'succeeded', N'ops_v059', N'{"students":0}',
                                N'DR rehearsal verified', ?)
                        """, Statement.RETURN_GENERATED_KEYS)) {
                    ps.setLong(1, adminUserId);
                    ps.executeUpdate();
                    try (ResultSet keys = ps.getGeneratedKeys()) {
                        assertThat(keys.next()).isTrue();
                        return keys.getLong(1);
                    }
                }
            });

            templateId = new ActorContextConnection(dataSource()).callAs(adminUserId, conn -> {
                try (PreparedStatement ps = conn.prepareStatement("""
                        INSERT INTO dbo.print_letter_templates
                            (template_key, name, category, subject_line, body_template, updated_by_user_id)
                        VALUES (N'honor-roll-notice', N'Honor Roll Notice', N'academic',
                                N'Congratulations {{student_name}}', N'Well done {{student_name}}.', ?)
                        """, Statement.RETURN_GENERATED_KEYS)) {
                    ps.setLong(1, adminUserId);
                    ps.executeUpdate();
                    try (ResultSet keys = ps.getGeneratedKeys()) {
                        assertThat(keys.next()).isTrue();
                        return keys.getLong(1);
                    }
                }
            });

            assertThat(auditColumns("district_backup_policies", 1L, adminUserId))
                    .contains("retention_days", "updated_by_user_id");
            assertThat(auditColumns("district_backup_runs", runId, adminUserId))
                    .contains("run_kind", "trigger_source", "status", "database_name", "rehearsal_row_counts_json");
            assertThat(auditColumns("print_letter_templates", templateId, adminUserId))
                    .contains("template_key", "name", "category", "subject_line");
        } finally {
            execute("UPDATE dbo.district_backup_policies SET retention_days = 30, updated_by_user_id = NULL WHERE id = 1");
            if (templateId > 0) {
                execute("DELETE FROM dbo.print_letter_templates WHERE id = " + templateId);
            }
        }
    }

    @Test
    void sisQueryIsDeniedAllThreeNewTables() {
        for (String tableName : List.of(
                "dbo.district_backup_policies",
                "dbo.district_backup_runs",
                "dbo.print_letter_templates")) {
            SisQueryException denied = catchThrowableOfType(
                    () -> RUNNER.queryAsUser(district(), adminUserId, "SELECT TOP 1 * FROM " + tableName, TIMEOUT),
                    SisQueryException.class);
            assertThat(denied).as("sis_query must be denied on " + tableName).isNotNull();
            assertThat(denied.getCause()).isInstanceOf(SQLException.class);
            assertThat(((SQLException) denied.getCause()).getErrorCode()).isEqualTo(PERMISSION_DENIED);
        }
    }

    @Test
    void schemaUsesExactNumericTypesAndZeroDeleteCascade() throws SQLException {
        try (Connection c = connect(); Statement s = c.createStatement()) {
            try (ResultSet rs = s.executeQuery("""
                    SELECT COUNT(*)
                    FROM sys.columns col
                    JOIN sys.types t ON t.user_type_id = col.user_type_id
                    WHERE col.object_id IN (
                        OBJECT_ID(N'dbo.district_backup_policies'),
                        OBJECT_ID(N'dbo.district_backup_runs'),
                        OBJECT_ID(N'dbo.print_letter_templates')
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
                        OBJECT_ID(N'dbo.district_backup_policies'),
                        OBJECT_ID(N'dbo.district_backup_runs'),
                        OBJECT_ID(N'dbo.print_letter_templates')
                    )
                      AND delete_referential_action <> 0
                    """)) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getInt(1)).isZero();
            }
        }
    }

    private static List<String> auditColumns(String tableName, long recordId, long expectedActorId) throws SQLException {
        List<String> cols = new ArrayList<>();
        try (Connection c = connect();
                PreparedStatement ps = c.prepareStatement("""
                        SELECT column_name, actor_user_id
                        FROM dbo.record_changes
                        WHERE table_name = ? AND record_id = ?
                        """)) {
            ps.setString(1, tableName);
            ps.setLong(2, recordId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    if (rs.getLong("actor_user_id") == expectedActorId) {
                        cols.add(rs.getString("column_name"));
                    }
                }
            }
        }
        return cols;
    }

    private static boolean roleHasPermission(String roleKey, String permKey) throws SQLException {
        try (Connection c = connect();
                PreparedStatement ps = c.prepareStatement("""
                        SELECT COUNT(*)
                        FROM dbo.role_permissions rp
                        JOIN dbo.roles r ON r.id = rp.role_id
                        WHERE r.role_key COLLATE DATABASE_DEFAULT = ?
                          AND rp.permission_key COLLATE DATABASE_DEFAULT = ?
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

    private static DriverManagerDataSource dataSource() {
        return new DriverManagerDataSource(
                SharedSqlServer.jdbcUrl(db), SharedSqlServer.username(), SharedSqlServer.password());
    }

    private static TenantDescriptor district() {
        return new TenantDescriptor(
                "ops-v059", "Operations V059 District", Set.of("ops-v059.test"),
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
