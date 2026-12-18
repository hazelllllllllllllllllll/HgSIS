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
 * Live SQL Server verification for {@code V079__student_action_center_and_groups.sql}:
 * <ul>
 *   <li>Permission dual-sync for {@code students.action_center} ({@code area = 'enrollment'},
 *       {@code sort_order = 2820}, {@code sensitive = 1},
 *       {@code default_role_keys = 'district_admin,school_admin,counselor,registrar'}) into both
 *       {@code dbo.permissions} and {@code dbo.role_permissions};</li>
 *   <li>Tables {@code dbo.student_groups}, {@code dbo.student_group_members}, and
 *       {@code dbo.student_action_center_runs} with exact numeric types (zero FLOAT/REAL),
 *       {@code ON DELETE NO ACTION} on every FK, unique indexes, and CHECK constraints;</li>
 *   <li>Set-based {@code dbo.record_changes} audit triggers on {@code dbo.student_groups} and
 *       {@code dbo.student_group_members};</li>
 *   <li>Append-only immutability trigger {@code dbo.trg_student_action_center_runs_immutable}
 *       blocking UPDATE and DELETE with SQL error {@code 52079};</li>
 *   <li>Explicit {@code sis_query} SQL error {@code 229} denial on {@code dbo.student_action_center_runs}.</li>
 * </ul>
 */
class StudentActionCenterMigrationTest {

    private static final int PERMISSION_DENIED = 229;
    private static final int APPEND_ONLY_ERROR = 52079;
    private static final Duration TIMEOUT = Duration.ofSeconds(30);

    private static final HydrogenMigrator MIGRATOR = new HydrogenMigrator();
    private static final SisQueryRunner RUNNER = new SisQueryRunner();

    private static String db;
    private static long districtId;
    private static long schoolId;
    private static long adminUserId;
    private static long studentId;

    @BeforeAll
    static void migrateAndSeed() throws SQLException {
        db = SharedSqlServer.createDatabase("action_center_v079");
        MIGRATOR.migrateDistrict(district(), dataSource());

        districtId = insert(
                "INSERT INTO dbo.districts (slug, name) VALUES (N'v079-dist', N'V079 Action Center District')");
        schoolId = insert(
                "INSERT INTO dbo.schools (district_id, name) VALUES (" + districtId + ", N'Oakridge High')");
        adminUserId = insert(
                "INSERT INTO dbo.users (email, display_name) VALUES (N'admin@v079.test', N'District Admin')");
        assignRole(adminUserId, "district_admin", null);
        studentId = insert(
                "INSERT INTO dbo.students (school_id, sis_id, first_name, last_name, grade_level, status) "
                        + "VALUES (" + schoolId + ", N'S-79001', N'Maya', N'Alvarez', N'10', N'active')");
    }

    @AfterAll
    static void tearDown() {
        SharedSqlServer.dropDatabaseQuietly(db);
    }

    @Test
    void permissionDualSyncSeedsActionCenterAndGrantsDefaultRoles() throws SQLException {
        try (Connection c = connect();
                PreparedStatement ps = c.prepareStatement("""
                        SELECT area, default_role_keys, sort_order, sensitive
                        FROM dbo.permissions
                        WHERE permission_key COLLATE DATABASE_DEFAULT = N'students.action_center'
                        """);
                ResultSet rs = ps.executeQuery()) {
            assertThat(rs.next()).isTrue();
            assertThat(rs.getString("area")).isEqualTo("enrollment");
            assertThat(rs.getString("default_role_keys"))
                    .isEqualTo("district_admin,school_admin,counselor,registrar");
            assertThat(rs.getInt("sort_order")).isEqualTo(2820);
            assertThat(rs.getBoolean("sensitive")).isTrue();
        }

        for (String roleKey : List.of("district_admin", "school_admin", "counselor", "registrar")) {
            try (Connection c = connect();
                    PreparedStatement ps = c.prepareStatement("""
                            SELECT COUNT(*)
                            FROM dbo.role_permissions rp
                            JOIN dbo.roles r ON r.id = rp.role_id
                            WHERE r.role_key COLLATE DATABASE_DEFAULT = ?
                              AND rp.permission_key COLLATE DATABASE_DEFAULT = N'students.action_center'
                            """)) {
                ps.setString(1, roleKey);
                try (ResultSet rs = ps.executeQuery()) {
                    assertThat(rs.next()).isTrue();
                    assertThat(rs.getInt(1)).as("role %s should hold students.action_center", roleKey).isEqualTo(1);
                }
            }
        }
    }

    @Test
    void schemaEnforcesNoFloatNoCascadeAndCheckConstraints() throws SQLException {
        try (Connection c = connect(); Statement s = c.createStatement();
                ResultSet rs = s.executeQuery("""
                        SELECT COUNT(*)
                        FROM sys.columns col
                        JOIN sys.types t ON t.user_type_id = col.user_type_id
                        WHERE col.object_id IN (
                            OBJECT_ID(N'dbo.student_groups'),
                            OBJECT_ID(N'dbo.student_group_members'),
                            OBJECT_ID(N'dbo.student_action_center_runs')
                        )
                          AND t.name IN (N'float', N'real')
                        """)) {
            assertThat(rs.next()).isTrue();
            assertThat(rs.getInt(1)).isZero();
        }

        // Every FK on all three tables must be ON DELETE NO ACTION (delete_referential_action = 0).
        try (Connection c = connect(); Statement s = c.createStatement();
                ResultSet rs = s.executeQuery("""
                        SELECT COUNT(*)
                        FROM sys.foreign_keys
                        WHERE parent_object_id IN (
                            OBJECT_ID(N'dbo.student_groups'),
                            OBJECT_ID(N'dbo.student_group_members'),
                            OBJECT_ID(N'dbo.student_action_center_runs')
                        )
                          AND delete_referential_action <> 0
                        """)) {
            assertThat(rs.next()).isTrue();
            assertThat(rs.getInt(1)).isZero();
        }

        // Invalid planner_mode rejected.
        SQLException badMode = catchThrowableOfType(() -> insert("""
                INSERT INTO dbo.student_action_center_runs
                    (actor_user_id, actor_display_name, prompt_text, planner_mode, plan_json,
                     status, target_count, succeeded_count, skipped_count, failed_count, outcomes_json)
                VALUES (%d, N'District Admin', N'Add to group A', N'unknown_mode', N'{}',
                        N'completed', 1, 1, 0, 0, N'[]')
                """.formatted(adminUserId)), SQLException.class);
        assertThat((Throwable) badMode).isNotNull();

        // Invalid JSON rejected.
        SQLException badJson = catchThrowableOfType(() -> insert("""
                INSERT INTO dbo.student_action_center_runs
                    (actor_user_id, actor_display_name, prompt_text, planner_mode, plan_json,
                     status, target_count, succeeded_count, skipped_count, failed_count, outcomes_json)
                VALUES (%d, N'District Admin', N'Add to group A', N'deterministic', N'not-json',
                        N'completed', 1, 1, 0, 0, N'[]')
                """.formatted(adminUserId)), SQLException.class);
        assertThat((Throwable) badJson).isNotNull();
    }

    @Test
    void groupsAndMembersAuditTriggersAndUniqueIndexesWork() throws Exception {
        long groupId = new ActorContextConnection(dataSource()).callAs(adminUserId, conn -> {
            try (PreparedStatement ps = conn.prepareStatement("""
                    INSERT INTO dbo.student_groups (name, description, created_by_user_id)
                    VALUES (N'Credit Recovery', N'Spring cohort', ?)
                    """, Statement.RETURN_GENERATED_KEYS)) {
                ps.setLong(1, adminUserId);
                ps.executeUpdate();
                try (ResultSet keys = ps.getGeneratedKeys()) {
                    assertThat(keys.next()).isTrue();
                    return keys.getLong(1);
                }
            }
        });

        Map<String, String> groupAudit = auditedNewValues("student_groups", groupId, adminUserId);
        assertThat(groupAudit)
                .containsEntry("name", "Credit Recovery")
                .containsEntry("description", "Spring cohort")
                .containsEntry("created_by_user_id", String.valueOf(adminUserId));

        // Duplicate group name rejected by ux_student_groups_name.
        SQLException dupGroup = catchThrowableOfType(() -> insert(
                "INSERT INTO dbo.student_groups (name, created_by_user_id) VALUES (N'Credit Recovery', "
                        + adminUserId + ")"),
                SQLException.class);
        assertThat((Throwable) dupGroup).isNotNull();

        long memberId = new ActorContextConnection(dataSource()).callAs(adminUserId, conn -> {
            try (PreparedStatement ps = conn.prepareStatement("""
                    INSERT INTO dbo.student_group_members (group_id, student_id, added_by_user_id)
                    VALUES (?, ?, ?)
                    """, Statement.RETURN_GENERATED_KEYS)) {
                ps.setLong(1, groupId);
                ps.setLong(2, studentId);
                ps.setLong(3, adminUserId);
                ps.executeUpdate();
                try (ResultSet keys = ps.getGeneratedKeys()) {
                    assertThat(keys.next()).isTrue();
                    return keys.getLong(1);
                }
            }
        });

        Map<String, String> memberAudit = auditedNewValues("student_group_members", memberId, adminUserId);
        assertThat(memberAudit)
                .containsEntry("group_id", String.valueOf(groupId))
                .containsEntry("student_id", String.valueOf(studentId));

        // Duplicate membership rejected by ux_student_group_members_pair.
        SQLException dupMember = catchThrowableOfType(() -> insert(
                "INSERT INTO dbo.student_group_members (group_id, student_id, added_by_user_id) VALUES ("
                        + groupId + ", " + studentId + ", " + adminUserId + ")"),
                SQLException.class);
        assertThat((Throwable) dupMember).isNotNull();
    }

    @Test
    void runsTableIsStrictlyAppendOnlyAndDeniedToSisQuery() throws SQLException {
        long runId = insert("""
                INSERT INTO dbo.student_action_center_runs
                    (actor_user_id, actor_display_name, prompt_text, planner_mode, plan_json,
                     status, target_count, succeeded_count, skipped_count, failed_count, outcomes_json)
                VALUES (%d, N'District Admin', N'Add to group Credit Recovery', N'deterministic',
                        N'{"steps":[]}', N'completed', 1, 1, 0, 0, N'[]')
                """.formatted(adminUserId));
        assertThat(runId).isPositive();

        SQLException updateBlocked = catchThrowableOfType(() -> {
            try (Connection c = connect(); Statement s = c.createStatement()) {
                s.executeUpdate("UPDATE dbo.student_action_center_runs SET status = N'failed' WHERE id = " + runId);
            }
        }, SQLException.class);
        assertThat((Throwable) updateBlocked).isNotNull();
        assertThat(updateBlocked.getErrorCode()).isEqualTo(APPEND_ONLY_ERROR);

        SQLException deleteBlocked = catchThrowableOfType(() -> {
            try (Connection c = connect(); Statement s = c.createStatement()) {
                s.executeUpdate("DELETE FROM dbo.student_action_center_runs WHERE id = " + runId);
            }
        }, SQLException.class);
        assertThat((Throwable) deleteBlocked).isNotNull();
        assertThat(deleteBlocked.getErrorCode()).isEqualTo(APPEND_ONLY_ERROR);

        SisQueryException denied = catchThrowableOfType(
                () -> RUNNER.queryAsUser(district(), adminUserId,
                        "SELECT TOP 1 * FROM dbo.student_action_center_runs", TIMEOUT),
                SisQueryException.class);
        assertThat(denied).as("sis_query denied on dbo.student_action_center_runs").isNotNull();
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
                "v079-dist",
                "V079 Action Center District",
                Set.of("v079.test"),
                SharedSqlServer.jdbcUrl(db),
                null,
                SharedSqlServer.username(),
                SharedSqlServer.password(),
                null,
                null,
                TenantDescriptor.STATUS_ACTIVE);
    }
}
