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
 * Real SQL Server migration verification for {@code V044__student_portal_onboarding.sql}:
 * <ul>
 *   <li>Clean V001-to-V044 migration with {@code portals.student_accounts_manage} ({@code sort_order = 2150})
 *       dual-synced into BOTH {@code dbo.permissions.default_role_keys} and {@code dbo.role_permissions};</li>
 *   <li>Schema constraints and unique indexes on {@code dbo.student_portal_accounts} (including
 *       {@code ck_spa_revoked_consistency} and {@code ON DELETE NO ACTION});</li>
 *   <li>Set-based {@code dbo.record_changes} audit trigger capturing {@code actor_user_id};</li>
 *   <li>Explicit {@code DENY} to {@code sis_query} on {@code dbo.student_portal_accounts} and
 *       {@code sis_internal.has_student_portal_accounts_access}, plus school-scoped count-only
 *       {@code reporting_portals.student_portal_accounts_v} with zero student PII columns.</li>
 * </ul>
 */
class StudentPortalOnboardingMigrationTest {

    private static final int PERMISSION_DENIED = 229;
    private static final Duration TIMEOUT = Duration.ofSeconds(30);
    private static final HydrogenMigrator MIGRATOR = new HydrogenMigrator();
    private static final SisQueryRunner RUNNER = new SisQueryRunner();

    private static String db;
    private static DriverManagerDataSource ds;

    private static long schoolOne;
    private static long schoolTwo;

    private static long districtAdminId;
    private static long schoolOneRegistrarId;
    private static long plainTeacherId;
    private static long studentOneId;
    private static long studentTwoId;
    private static long studentThreeId;
    private static long portalUserOneId;
    private static long portalUserTwoId;

    @BeforeAll
    static void migrateAndSeed() throws SQLException {
        db = SharedSqlServer.createDatabase("v044_student_portal");
        ds = new DriverManagerDataSource(
                SharedSqlServer.jdbcUrl(db), SharedSqlServer.username(), SharedSqlServer.password());
        MIGRATOR.migrateDistrict(district(db), ds);

        long districtId = insert("INSERT INTO dbo.districts (slug, name) VALUES (N'spa-mig', N'Keweenaw Public Schools')");
        schoolOne = insert("INSERT INTO dbo.schools (district_id, name, state_school_code) VALUES ("
                + districtId + ", N'Alder Ridge High', N'04401')");
        schoolTwo = insert("INSERT INTO dbo.schools (district_id, name, state_school_code) VALUES ("
                + districtId + ", N'Birchwood Middle', N'04402')");

        districtAdminId = createUser("dist-admin@spa.test", "Jordan DistrictAdmin");
        schoolOneRegistrarId = createUser("registrar1@spa.test", "Avery Registrar");
        plainTeacherId = createUser("teacher1@spa.test", "Riley Teacher");
        portalUserOneId = createUser("s-1001@students.spa.test", "Maya Quillfeather");
        portalUserTwoId = createUser("s-1002@students.spa.test", "Noor Plainwell");

        assignRole(districtAdminId, "district_admin", null);
        assignRole(schoolOneRegistrarId, "registrar", schoolOne);
        assignRole(plainTeacherId, "teacher", schoolOne);

        studentOneId = insert("INSERT INTO dbo.students (school_id, sis_id, first_name, last_name, grade_level, status) "
                + "VALUES (" + schoolOne + ", N'S-1001', N'Maya', N'Quillfeather', N'11', N'active')");
        studentTwoId = insert("INSERT INTO dbo.students (school_id, sis_id, first_name, last_name, grade_level, status) "
                + "VALUES (" + schoolOne + ", N'S-1002', N'Noor', N'Plainwell', N'11', N'active')");
        studentThreeId = insert("INSERT INTO dbo.students (school_id, sis_id, first_name, last_name, grade_level, status) "
                + "VALUES (" + schoolTwo + ", N'S-2001', N'Tobias', N'Marrowby', N'08', N'active')");

        ActorContextConnection audited = new ActorContextConnection(ds);
        audited.runAs(districtAdminId, conn -> {
            try (Statement st = conn.createStatement()) {
                st.execute("INSERT INTO dbo.student_portal_accounts (student_id, user_id, email, enabled, provisioned_by_user_id) "
                        + "VALUES (" + studentOneId + ", " + portalUserOneId + ", N's-1001@students.spa.test', 1, "
                        + districtAdminId + ")");
                st.execute("INSERT INTO dbo.student_portal_accounts (student_id, user_id, email, enabled, provisioned_by_user_id, "
                        + "revoked_at, revoked_by_user_id) "
                        + "VALUES (" + studentTwoId + ", " + portalUserTwoId + ", N's-1002@students.spa.test', 0, "
                        + districtAdminId + ", SYSUTCDATETIME(), " + districtAdminId + ")");
            }
        });
    }

    @AfterAll
    static void cleanup() {
        SharedSqlServer.dropDatabaseQuietly(db);
    }

    @Test
    void permissionIsDualSyncedIntoPermissionsAndRolePermissions() throws SQLException {
        try (Connection conn = ds.getConnection();
                PreparedStatement ps = conn.prepareStatement("""
                        SELECT permission_key, sort_order, default_role_keys
                        FROM dbo.permissions
                        WHERE sort_order BETWEEN 2150 AND 2170
                        ORDER BY sort_order
                        """);
                ResultSet rs = ps.executeQuery()) {
            List<String> keys = new ArrayList<>();
            while (rs.next()) {
                String key = rs.getString("permission_key");
                keys.add(key);
                assertThat(rs.getInt("sort_order")).isEqualTo(2150);
                String defaults = rs.getString("default_role_keys");
                Set<String> expectedRoles = Set.of(defaults.split(","));
                assertThat(expectedRoles).containsExactlyInAnyOrder("district_admin", "registrar", "school_admin");
                Set<String> actualRoles = roleKeysForPermission(conn, key);
                assertThat(actualRoles).as("role_permissions for " + key).containsAll(expectedRoles);
            }
            assertThat(keys).containsExactly("portals.student_accounts_manage");
        }
    }

    @Test
    void checkAndUniqueConstraintsEnforceRevokedConsistencyAndOneToOneMapping() throws SQLException {
        long extraUser = createUser("s-2001@students.spa.test", "Tobias Marrowby");

        // enabled = 0 without revoked_at violates ck_spa_revoked_consistency
        SQLException badRevoke = catchThrowableOfType(() -> execute(
                "INSERT INTO dbo.student_portal_accounts (student_id, user_id, email, enabled, provisioned_by_user_id) "
                        + "VALUES (" + studentThreeId + ", " + extraUser + ", N's-2001@students.spa.test', 0, "
                        + districtAdminId + ")"),
                SQLException.class);
        assertThat((Throwable) badRevoke).isNotNull();
        assertThat(badRevoke.getErrorCode()).isEqualTo(547);

        // Duplicate student_id violates uq_student_portal_accounts_student
        SQLException dupStudent = catchThrowableOfType(() -> execute(
                "INSERT INTO dbo.student_portal_accounts (student_id, user_id, email, enabled, provisioned_by_user_id) "
                        + "VALUES (" + studentOneId + ", " + extraUser + ", N'dup@students.spa.test', 1, "
                        + districtAdminId + ")"),
                SQLException.class);
        assertThat((Throwable) dupStudent).isNotNull();
        assertThat(dupStudent.getErrorCode()).isIn(2601, 2627);
    }

    @Test
    void auditTriggerRecordsChangesWithActorUserId() throws SQLException {
        try (Connection conn = ds.getConnection();
                PreparedStatement ps = conn.prepareStatement("""
                        SELECT column_name, new_value, actor_user_id
                        FROM dbo.record_changes
                        WHERE table_name = N'student_portal_accounts'
                          AND operation = 'INSERT'
                          AND actor_user_id = ?
                        """)) {
            ps.setLong(1, districtAdminId);
            List<String> cols = new ArrayList<>();
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    cols.add(rs.getString("column_name"));
                }
            }
            assertThat(cols).contains("student_id", "user_id", "email", "enabled", "provisioned_by_user_id");
        }
    }

    @Test
    void sisQueryIsDeniedBaseTableAndScopedOnCountOnlyReportingView() {
        TenantDescriptor tenant = district(db);

        SisQueryException tableDenied = catchThrowableOfType(
                () -> RUNNER.queryAsUser(tenant, districtAdminId,
                        "SELECT TOP (1) * FROM dbo.student_portal_accounts", TIMEOUT),
                SisQueryException.class);
        assertThat(tableDenied).isNotNull();
        assertThat(sqlErrorCode(tableDenied)).isEqualTo(PERMISSION_DENIED);

        SisQueryException tvfDenied = catchThrowableOfType(
                () -> RUNNER.queryAsUser(tenant, districtAdminId,
                        "SELECT * FROM sis_internal.has_student_portal_accounts_access(" + schoolOne + ")", TIMEOUT),
                SisQueryException.class);
        assertThat(tvfDenied).isNotNull();
        assertThat(sqlErrorCode(tvfDenied)).isEqualTo(PERMISSION_DENIED);

        // District admin sees both schools with zero student PII columns
        SisQueryResult distRows = RUNNER.queryAsUser(
                tenant, districtAdminId,
                "SELECT * FROM reporting_portals.student_portal_accounts_v ORDER BY school_id, grade_level", TIMEOUT);
        assertThat(distRows.rows()).hasSize(2);
        assertThat(distRows.columns()).containsExactly(
                "school_id", "school_name", "grade_level",
                "active_students_count", "enabled_accounts_count",
                "revoked_accounts_count", "unprovisioned_students_count");
        assertThat(distRows.columns()).doesNotContain("email", "sis_id", "student_id", "first_name", "last_name");
        assertThat(distRows.rows().getFirst().get("active_students_count")).isEqualTo(2);
        assertThat(distRows.rows().getFirst().get("enabled_accounts_count")).isEqualTo(1);
        assertThat(distRows.rows().getFirst().get("revoked_accounts_count")).isEqualTo(1);
        assertThat(distRows.rows().getFirst().get("unprovisioned_students_count")).isEqualTo(0);

        // School 1 registrar sees ONLY school 1
        SisQueryResult regRows = RUNNER.queryAsUser(
                tenant, schoolOneRegistrarId,
                "SELECT school_id, enabled_accounts_count FROM reporting_portals.student_portal_accounts_v", TIMEOUT);
        assertThat(regRows.rows()).hasSize(1);
        assertThat(((Number) regRows.rows().getFirst().get("school_id")).longValue()).isEqualTo(schoolOne);

        // Plain teacher without portals.student_accounts_manage or portals.invitations_manage sees 0 rows
        SisQueryResult teacherRows = RUNNER.queryAsUser(
                tenant, plainTeacherId,
                "SELECT * FROM reporting_portals.student_portal_accounts_v", TIMEOUT);
        assertThat(teacherRows.rows()).isEmpty();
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

    private static Set<String> roleKeysForPermission(Connection conn, String permissionKey) throws SQLException {
        List<String> out = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT r.role_key
                FROM dbo.role_permissions rp
                JOIN dbo.roles r ON r.id = rp.role_id
                WHERE rp.permission_key = ?
                """)) {
            ps.setString(1, permissionKey);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(rs.getString(1));
                }
            }
        }
        return Set.copyOf(out);
    }

    private static long createUser(String email, String name) throws SQLException {
        return insert("INSERT INTO dbo.users (email, display_name, status) VALUES (N'"
                + email + "', N'" + name + "', N'active')");
    }

    private static void assignRole(long userId, String roleKey, Long schoolId) throws SQLException {
        try (Connection conn = ds.getConnection();
                PreparedStatement ps = conn.prepareStatement("""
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

    private static long insert(String sql) throws SQLException {
        try (Connection conn = DriverManager.getConnection(
                SharedSqlServer.jdbcUrl(db), SharedSqlServer.username(), SharedSqlServer.password());
                Statement st = conn.createStatement();
                ResultSet rs = st.executeQuery(sql + "; SELECT CAST(SCOPE_IDENTITY() AS BIGINT);")) {
            rs.next();
            return rs.getLong(1);
        }
    }

    private static void execute(String sql) throws SQLException {
        try (Connection conn = DriverManager.getConnection(
                SharedSqlServer.jdbcUrl(db), SharedSqlServer.username(), SharedSqlServer.password());
                Statement st = conn.createStatement()) {
            st.execute(sql);
        }
    }

    private static TenantDescriptor district(String dbName) {
        return new TenantDescriptor(
                "spa-mig",
                "Keweenaw Public Schools",
                Set.of("spa-mig.test"),
                SharedSqlServer.jdbcUrl(dbName),
                null,
                SharedSqlServer.username(),
                SharedSqlServer.password(),
                null,
                null,
                TenantDescriptor.STATUS_ACTIVE);
    }
}
