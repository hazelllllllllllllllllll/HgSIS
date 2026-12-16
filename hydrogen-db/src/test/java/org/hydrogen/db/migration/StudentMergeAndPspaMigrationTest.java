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
import org.hydrogen.db.query.SisQueryRunner;
import org.hydrogen.db.query.SisQueryRunner.SisQueryException;
import org.hydrogen.db.test.SharedSqlServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

/**
 * Live SQL Server verification for {@code V056__student_merge_and_pspa_photos.sql}:
 * permission dual-sync (sort_order 2440-2450), {@code dbo.students.merged_into_student_id} self-merge
 * CHECK + FK ({@code ON DELETE NO ACTION}) + filtered index, exact numeric types, CHECK constraints on
 * {@code dbo.student_merge_log} and {@code dbo.pspa_photo_import_batches}, set-based
 * {@code dbo.record_changes} audit triggers with {@link ActorContextConnection}, and explicit
 * {@code sis_query} SQL error 229 denials.
 */
class StudentMergeAndPspaMigrationTest {

    private static final int PERMISSION_DENIED = 229;
    private static final Duration TIMEOUT = Duration.ofSeconds(30);

    private static final HydrogenMigrator MIGRATOR = new HydrogenMigrator();
    private static final SisQueryRunner RUNNER = new SisQueryRunner();

    private static String db;
    private static long schoolAId;
    private static long survivorStudentId;
    private static long retiredStudentId;
    private static long registrarUserId;

    @BeforeAll
    static void migrateAndSeed() throws SQLException {
        db = SharedSqlServer.createDatabase("student_merge_pspa_v056");
        MIGRATOR.migrateDistrict(district(), dataSource());

        long districtId = insert("INSERT INTO dbo.districts (slug, name) VALUES (N'reg-v056', N'Registrar V056 District')");
        schoolAId = insert("INSERT INTO dbo.schools (district_id, name) VALUES (" + districtId + ", N'Pinecrest High')");
        survivorStudentId = insert("INSERT INTO dbo.students (school_id, sis_id, first_name, last_name, grade_level, status) "
                + "VALUES (" + schoolAId + ", N'MG-1001', N'Jordan', N'Patel', N'10', N'active')");
        retiredStudentId = insert("INSERT INTO dbo.students (school_id, sis_id, first_name, last_name, grade_level, status) "
                + "VALUES (" + schoolAId + ", N'MG-1002', N'Jordan', N'Patel', N'10', N'active')");

        registrarUserId = insert("INSERT INTO dbo.users (email, display_name) VALUES (N'registrar@v056.test', N'Sam Registrar')");
        assignRole(registrarUserId, "registrar", null);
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
                        SELECT permission_key, area, label, default_role_keys, sort_order
                        FROM dbo.permissions
                        WHERE sort_order BETWEEN 2440 AND 2450
                        ORDER BY sort_order
                        """)) {
            while (rs.next()) {
                keys.add(rs.getString("permission_key") + "|" + rs.getString("area")
                        + "|" + rs.getString("label")
                        + "|" + rs.getString("default_role_keys")
                        + "|" + rs.getInt("sort_order"));
            }
        }
        assertThat(keys).containsExactly(
                "registrar.merge|enrollment|Student & Guardian Merge|district_admin,registrar|2440",
                "registrar.residency_review|enrollment|Address & Residency Review|district_admin,registrar,school_admin|2450");

        assertThat(roleHasPermission("district_admin", "registrar.merge")).isTrue();
        assertThat(roleHasPermission("registrar", "registrar.merge")).isTrue();
        assertThat(roleHasPermission("school_admin", "registrar.merge")).isFalse();
        assertThat(roleHasPermission("teacher", "registrar.merge")).isFalse();

        assertThat(roleHasPermission("district_admin", "registrar.residency_review")).isTrue();
        assertThat(roleHasPermission("registrar", "registrar.residency_review")).isTrue();
        assertThat(roleHasPermission("school_admin", "registrar.residency_review")).isTrue();
        assertThat(roleHasPermission("teacher", "registrar.residency_review")).isFalse();
    }

    @Test
    void studentsMergedIntoColumnCheckFkAndIndexAreEnforced() throws SQLException {
        // Self-merge rejected by ck_students_not_self_merged.
        SQLException selfMerge = catchThrowableOfType(() -> execute(
                "UPDATE dbo.students SET merged_into_student_id = " + survivorStudentId
                        + " WHERE id = " + survivorStudentId),
                SQLException.class);
        assertThat((Throwable) selfMerge).isNotNull();

        // Nonexistent target rejected by fk_students_merged_into.
        SQLException badFk = catchThrowableOfType(() -> execute(
                "UPDATE dbo.students SET merged_into_student_id = 999999999 WHERE id = " + retiredStudentId),
                SQLException.class);
        assertThat((Throwable) badFk).isNotNull();

        // Filtered index ix_students_merged_into exists.
        try (Connection c = connect();
                Statement s = c.createStatement();
                ResultSet rs = s.executeQuery("""
                        SELECT has_filter
                        FROM sys.indexes
                        WHERE object_id = OBJECT_ID(N'dbo.students')
                          AND name = N'ix_students_merged_into'
                        """)) {
            assertThat(rs.next()).isTrue();
            assertThat(rs.getBoolean("has_filter")).isTrue();
        }

        // Valid merge pointer + status='merged' succeeds and fires audit trigger.
        new ActorContextConnection(dataSource()).runAs(registrarUserId, conn -> {
            try (PreparedStatement ps = conn.prepareStatement(
                    "UPDATE dbo.students SET status = N'merged', merged_into_student_id = ? WHERE id = ?")) {
                ps.setLong(1, survivorStudentId);
                ps.setLong(2, retiredStudentId);
                ps.executeUpdate();
            }
        });
        assertThat(auditColumns("students", retiredStudentId, registrarUserId))
                .contains("status", "merged_into_student_id");

        // Reset retired student back to active for subsequent tests.
        execute("UPDATE dbo.students SET status = N'active', merged_into_student_id = NULL WHERE id = " + retiredStudentId);
    }

    @Test
    void checkConstraintsOnMergeLogAndPspaBatchesEnforceDataIntegrity() throws SQLException {
        // Self-merge log entry rejected.
        SQLException sameStudent = catchThrowableOfType(() -> insert("""
                INSERT INTO dbo.student_merge_log
                    (survivor_student_id, retired_student_id, retired_sis_id, reason, summary_json, merged_by_user_id)
                VALUES (%d, %d, N'MG-1001', N'Invalid self merge', N'{"totalRowsMoved":0}', %d)
                """.formatted(survivorStudentId, survivorStudentId, registrarUserId)), SQLException.class);
        assertThat((Throwable) sameStudent).isNotNull();

        // Invalid JSON summary rejected.
        SQLException badSummaryJson = catchThrowableOfType(() -> insert("""
                INSERT INTO dbo.student_merge_log
                    (survivor_student_id, retired_student_id, retired_sis_id, reason, summary_json, merged_by_user_id)
                VALUES (%d, %d, N'MG-1002', N'Bad json', N'not-json', %d)
                """.formatted(survivorStudentId, retiredStudentId, registrarUserId)), SQLException.class);
        assertThat((Throwable) badSummaryJson).isNotNull();

        // Invalid PSPA status rejected.
        SQLException badBatchStatus = catchThrowableOfType(() -> insert("""
                INSERT INTO dbo.pspa_photo_import_batches
                    (file_name, status, total_rows, matched_rows, imported_rows, unmatched_rows, report_json, uploaded_by_user_id)
                VALUES (N'photos.zip', N'unknown_state', 1, 1, 0, 0, N'[]', %d)
                """.formatted(registrarUserId)), SQLException.class);
        assertThat((Throwable) badBatchStatus).isNotNull();

        // Invalid PSPA report_json rejected.
        SQLException badReportJson = catchThrowableOfType(() -> insert("""
                INSERT INTO dbo.pspa_photo_import_batches
                    (file_name, status, total_rows, matched_rows, imported_rows, unmatched_rows, report_json, uploaded_by_user_id)
                VALUES (N'photos.zip', N'dry_run', 1, 1, 0, 0, N'{invalid', %d)
                """.formatted(registrarUserId)), SQLException.class);
        assertThat((Throwable) badReportJson).isNotNull();

        // Negative row counts rejected.
        SQLException negativeCounts = catchThrowableOfType(() -> insert("""
                INSERT INTO dbo.pspa_photo_import_batches
                    (file_name, status, total_rows, matched_rows, imported_rows, unmatched_rows, report_json, uploaded_by_user_id)
                VALUES (N'photos.zip', N'dry_run', -1, 0, 0, 0, N'[]', %d)
                """.formatted(registrarUserId)), SQLException.class);
        assertThat((Throwable) negativeCounts).isNotNull();
    }

    @Test
    void auditTriggersLogRecordChangesWithActorContext() throws Exception {
        long mergeLogId = new ActorContextConnection(dataSource()).callAs(registrarUserId, conn -> {
            try (PreparedStatement ps = conn.prepareStatement("""
                    INSERT INTO dbo.student_merge_log
                        (survivor_student_id, retired_student_id, retired_sis_id, reason, summary_json, merged_by_user_id)
                    VALUES (?, ?, N'MG-1002', N'Duplicate intake record', N'{"totalRowsMoved":3}', ?)
                    """, Statement.RETURN_GENERATED_KEYS)) {
                ps.setLong(1, survivorStudentId);
                ps.setLong(2, retiredStudentId);
                ps.setLong(3, registrarUserId);
                ps.executeUpdate();
                try (ResultSet keys = ps.getGeneratedKeys()) {
                    assertThat(keys.next()).isTrue();
                    return keys.getLong(1);
                }
            }
        });

        long batchId = new ActorContextConnection(dataSource()).callAs(registrarUserId, conn -> {
            try (PreparedStatement ps = conn.prepareStatement("""
                    INSERT INTO dbo.pspa_photo_import_batches
                        (file_name, status, total_rows, matched_rows, imported_rows, unmatched_rows, report_json, uploaded_by_user_id)
                    VALUES (N'fall_portraits.zip', N'dry_run', 12, 10, 0, 2, N'{"rows":[]}', ?)
                    """, Statement.RETURN_GENERATED_KEYS)) {
                ps.setLong(1, registrarUserId);
                ps.executeUpdate();
                try (ResultSet keys = ps.getGeneratedKeys()) {
                    assertThat(keys.next()).isTrue();
                    return keys.getLong(1);
                }
            }
        });

        assertThat(auditColumns("student_merge_log", mergeLogId, registrarUserId))
                .contains("survivor_student_id", "retired_student_id", "retired_sis_id", "summary_json");
        assertThat(auditColumns("pspa_photo_import_batches", batchId, registrarUserId))
                .contains("file_name", "status", "total_rows", "matched_rows", "unmatched_rows");
    }

    @Test
    void sisQueryIsDeniedBothNewTables() {
        for (String tableName : List.of("dbo.student_merge_log", "dbo.pspa_photo_import_batches")) {
            SisQueryException denied = catchThrowableOfType(
                    () -> RUNNER.queryAsUser(district(), registrarUserId, "SELECT TOP 1 * FROM " + tableName, TIMEOUT),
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
                        OBJECT_ID(N'dbo.student_merge_log'),
                        OBJECT_ID(N'dbo.pspa_photo_import_batches')
                    )
                      AND t.name IN (N'float', N'real')
                    """)) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getInt(1)).isZero();
            }

            try (ResultSet rs = s.executeQuery("""
                    SELECT COUNT(*)
                    FROM sys.foreign_keys
                    WHERE (parent_object_id IN (
                               OBJECT_ID(N'dbo.student_merge_log'),
                               OBJECT_ID(N'dbo.pspa_photo_import_batches')
                           )
                           OR name = N'fk_students_merged_into')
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
                "reg-v056", "Registrar V056 District", Set.of("reg-v056.test"),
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
