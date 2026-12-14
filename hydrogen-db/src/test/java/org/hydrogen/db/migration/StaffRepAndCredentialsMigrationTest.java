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
 * Real SQL Server migration verification for {@code V041__staff_rep_and_credentials.sql}:
 * <ul>
 *   <li>Clean V001-to-V041 migration with all 4 Track 1B permissions ({@code 2050}–{@code 2080}) synced in
 *       BOTH {@code dbo.permissions.default_role_keys} and {@code dbo.role_permissions};</li>
 *   <li>Schema constraints and unique indexes on {@code dbo.staff_profiles}, {@code dbo.staff_credentials},
 *       {@code dbo.staff_rep_assignments}, and expand-only {@code dbo.guardian_invitations};</li>
 *   <li>Set-based {@code dbo.record_changes} audit triggers capturing actor_user_id and strictly omitting
 *       {@code token_hash} on {@code dbo.guardian_invitations};</li>
 *   <li>Explicit {@code DENY} to {@code sis_query} on all 3 new base tables and ownership-chained
 *       {@code reporting_staff.*} views enforcing school scoping and omitting {@code birth_date}.</li>
 * </ul>
 */
class StaffRepAndCredentialsMigrationTest {

    private static final int PERMISSION_DENIED = 229;
    private static final Duration TIMEOUT = Duration.ofSeconds(30);
    private static final HydrogenMigrator MIGRATOR = new HydrogenMigrator();
    private static final SisQueryRunner RUNNER = new SisQueryRunner();

    private static String db;
    private static DriverManagerDataSource ds;

    private static long districtId;
    private static long schoolOne;
    private static long schoolTwo;
    private static long schoolYearId;

    private static long districtAdminId;
    private static long schoolOneAdminId;
    private static long teacherOneId;
    private static long teacherTwoId;
    private static long plainTeacherNoPermId;
    private static long studentOneId;
    private static long guardianOneId;

    @BeforeAll
    static void migrateAndSeed() throws SQLException {
        db = SharedSqlServer.createDatabase("v041_staff_rep");
        ds = new DriverManagerDataSource(
                SharedSqlServer.jdbcUrl(db), SharedSqlServer.username(), SharedSqlServer.password());
        MIGRATOR.migrateDistrict(district(db), ds);

        districtId = insert("INSERT INTO dbo.districts (slug, name) VALUES (N'staff-rep', N'Great Lakes Public Schools')");
        schoolOne = insert("INSERT INTO dbo.schools (district_id, name, state_school_code) VALUES ("
                + districtId + ", N'Huron High School', N'01101')");
        schoolTwo = insert("INSERT INTO dbo.schools (district_id, name, state_school_code) VALUES ("
                + districtId + ", N'Superior Middle School', N'01102')");
        schoolYearId = insert("INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) "
                + "VALUES (N'2026-27', '2026-07-01', '2027-06-30', 1)");

        districtAdminId = createUser("dist-admin@staff.test", "Jordan DistrictAdmin");
        schoolOneAdminId = createUser("sch1-admin@staff.test", "Avery Principal");
        teacherOneId = createUser("teacher1@staff.test", "Morgan Educator");
        teacherTwoId = createUser("teacher2@staff.test", "Casey Instructor");
        plainTeacherNoPermId = createUser("plain-teacher@staff.test", "Riley Teacher");

        assignRole(districtAdminId, "district_admin", null);
        assignRole(schoolOneAdminId, "school_admin", schoolOne);
        assignRole(teacherOneId, "teacher", schoolOne);
        assignRole(teacherTwoId, "teacher", schoolTwo);
        assignRole(plainTeacherNoPermId, "teacher", schoolOne);

        studentOneId = insert("INSERT INTO dbo.students (school_id, sis_id, first_name, last_name, grade_level, birth_date) "
                + "VALUES (" + schoolOne + ", N'STF-1001', N'Elena', N'Vargas', N'10', '2011-04-12')");
        guardianOneId = insert("INSERT INTO dbo.guardians (first_name, last_name, email) "
                + "VALUES (N'Rosa', N'Vargas', N'rosa.vargas@example.test')");

        ActorContextConnection audited = new ActorContextConnection(ds);
        audited.runAs(districtAdminId, conn -> {
            try (Statement st = conn.createStatement()) {
                st.execute("UPDATE dbo.users SET state_staff_id = N'123456' WHERE id = " + teacherOneId);
                st.execute("INSERT INTO dbo.staff_profiles (user_id, pic, employee_number, legal_first_name, legal_last_name, "
                        + "birth_date, hire_date, employment_status, primary_school_id, fte, job_title, room_number) "
                        + "VALUES (" + teacherOneId + ", N'123456', N'EMP-101', N'Morgan', N'Educator', "
                        + "'1985-06-15', '2020-08-20', N'active', " + schoolOne + ", 1.00, N'Mathematics Teacher', N'204')");
                st.execute("UPDATE dbo.users SET state_staff_id = N'654321' WHERE id = " + teacherTwoId);
                st.execute("INSERT INTO dbo.staff_profiles (user_id, pic, employee_number, legal_first_name, legal_last_name, "
                        + "birth_date, hire_date, employment_status, primary_school_id, fte, job_title, room_number) "
                        + "VALUES (" + teacherTwoId + ", N'654321', N'EMP-202', N'Casey', N'Instructor', "
                        + "'1988-09-03', '2022-08-22', N'active', " + schoolTwo + ", 0.80, N'Science Teacher', N'112')");
                st.execute("INSERT INTO dbo.staff_credentials (user_id, credential_number, credential_type, issued_on, expires_on, "
                        + "endorsements_json, status) VALUES (" + teacherOneId
                        + ", N'MI-PRO-88412', N'professional_teaching', '2022-07-01', DATEADD(DAY, 45, CAST(SYSUTCDATETIME() AS DATE)), "
                        + "N'[\"EX\",\"DX\"]', N'active')");
                st.execute("INSERT INTO dbo.staff_credentials (user_id, credential_number, credential_type, issued_on, expires_on, "
                        + "endorsements_json, status) VALUES (" + teacherTwoId
                        + ", N'MI-STD-99201', N'standard_teaching', '2023-07-01', DATEADD(DAY, 300, CAST(SYSUTCDATETIME() AS DATE)), "
                        + "N'[\"DI\"]', N'active')");
                st.execute("INSERT INTO dbo.staff_rep_assignments (user_id, school_year_id, school_id, rep_assignment_code, "
                        + "rep_field_code, grade_span, fte, active) VALUES ("
                        + teacherOneId + ", " + schoolYearId + ", " + schoolOne + ", N'00001', N'EX', N'9-12', 1.00, 1)");
                st.execute("INSERT INTO dbo.staff_rep_assignments (user_id, school_year_id, school_id, rep_assignment_code, "
                        + "rep_field_code, grade_span, fte, active) VALUES ("
                        + teacherTwoId + ", " + schoolYearId + ", " + schoolTwo + ", N'00001', N'DI', N'6-8', 0.80, 1)");
            }
        });
    }

    @AfterAll
    static void cleanup() {
        SharedSqlServer.dropDatabaseQuietly(db);
    }

    @Test
    void permissionsAreSeededAndSyncedBetweenPermissionsAndRolePermissions() throws SQLException {
        try (Connection conn = ds.getConnection();
                PreparedStatement ps = conn.prepareStatement("""
                        SELECT permission_key, sort_order, default_role_keys
                        FROM dbo.permissions
                        WHERE sort_order BETWEEN 2050 AND 2090
                        ORDER BY sort_order
                        """);
                ResultSet rs = ps.executeQuery()) {
            List<String> keys = new ArrayList<>();
            while (rs.next()) {
                String key = rs.getString("permission_key");
                keys.add(key);
                String defaults = rs.getString("default_role_keys");
                Set<String> expectedRoles = Set.of(defaults.split(","));
                Set<String> actualRoles = roleKeysForPermission(conn, key);
                assertThat(actualRoles).as("role_permissions for " + key).containsAll(expectedRoles);
            }
            assertThat(keys).containsExactly(
                    "staff.directory_view",
                    "staff.credentials_manage",
                    "portals.invitations_manage",
                    "todos.staff_credentials");
        }
    }

    @Test
    void uniqueIndexesRejectDuplicatePicAndDuplicateEmployeeNumber() {
        SQLException dupPic = catchThrowableOfType(() -> execute(
                "INSERT INTO dbo.staff_profiles (user_id, pic) VALUES (" + plainTeacherNoPermId + ", N'123456')"),
                SQLException.class);
        assertThat((Throwable) dupPic).isNotNull();
        assertThat(dupPic.getErrorCode()).isIn(2601, 2627);

        SQLException dupEmp = catchThrowableOfType(() -> execute(
                "INSERT INTO dbo.staff_profiles (user_id, employee_number) VALUES (" + plainTeacherNoPermId + ", N'EMP-101')"),
                SQLException.class);
        assertThat((Throwable) dupEmp).isNotNull();
        assertThat(dupEmp.getErrorCode()).isIn(2601, 2627);
    }

    @Test
    void auditTriggersRecordStaffChangesAndNeverLogGuardianInvitationTokenHash() throws SQLException {
        String secretHash = "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855";
        ActorContextConnection audited = new ActorContextConnection(ds);
        long invId = audited.callAs(districtAdminId, conn -> {
            try (PreparedStatement ps = conn.prepareStatement("""
                    INSERT INTO dbo.guardian_invitations
                        (student_id, guardian_id, school_id, email, token_hash, status, expires_at,
                         created_by_user_id, delivery_channel, batch_key)
                    VALUES (?, ?, ?, N'rosa.vargas@example.test', ?, N'pending',
                            DATEADD(DAY, 14, SYSUTCDATETIME()), ?, N'print_letter', N'batch-v041-test');
                    SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                    """)) {
                ps.setLong(1, studentOneId);
                ps.setLong(2, guardianOneId);
                ps.setLong(3, schoolOne);
                ps.setString(4, secretHash);
                ps.setLong(5, districtAdminId);
                try (ResultSet rs = ps.executeQuery()) {
                    rs.next();
                    return rs.getLong(1);
                }
            }
        });

        try (Connection conn = ds.getConnection()) {
            // Staff profile audit rows carry actor_user_id = districtAdminId
            try (PreparedStatement ps = conn.prepareStatement("""
                    SELECT COUNT(*) FROM dbo.record_changes
                    WHERE table_name = N'staff_profiles' AND column_name = N'pic' AND new_value = N'123456'
                      AND actor_user_id = ?
                    """)) {
                ps.setLong(1, districtAdminId);
                try (ResultSet rs = ps.executeQuery()) {
                    rs.next();
                    assertThat(rs.getInt(1)).isGreaterThanOrEqualTo(1);
                }
            }
            // Guardian invitation audit rows exist for status & batch_key, NEVER token_hash
            try (PreparedStatement ps = conn.prepareStatement("""
                    SELECT column_name, new_value FROM dbo.record_changes
                    WHERE table_name = N'guardian_invitations' AND record_id = ?
                    """)) {
                ps.setLong(1, invId);
                List<String> cols = new ArrayList<>();
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        cols.add(rs.getString("column_name"));
                        assertThat(rs.getString("new_value")).doesNotContain(secretHash);
                    }
                }
                assertThat(cols).contains("status", "delivery_channel", "batch_key");
                assertThat(cols).doesNotContain("token_hash");
            }
        }
    }

    @Test
    void sisQueryIsDeniedBaseTablesAndScopedOnReportingStaffViews() {
        TenantDescriptor tenant = district(db);
        for (String table : List.of("dbo.staff_profiles", "dbo.staff_credentials", "dbo.staff_rep_assignments")) {
            SisQueryException denied = catchThrowableOfType(
                    () -> RUNNER.queryAsUser(tenant, districtAdminId, "SELECT TOP (1) * FROM " + table, TIMEOUT),
                    SisQueryException.class);
            assertThat(denied).as("sis_query denied on " + table).isNotNull();
            assertThat(sqlErrorCode(denied)).isEqualTo(PERMISSION_DENIED);
        }

        SisQueryException tvfDenied = catchThrowableOfType(
                () -> RUNNER.queryAsUser(tenant, districtAdminId,
                        "SELECT * FROM sis_internal.has_staff_directory_access(" + schoolOne + ")", TIMEOUT),
                SisQueryException.class);
        assertThat(tvfDenied).as("sis_query denied on sis_internal.has_staff_directory_access").isNotNull();
        assertThat(sqlErrorCode(tvfDenied)).isEqualTo(PERMISSION_DENIED);

        // District admin sees both schools on reporting_staff.staff_directory_v, without birth_date column
        SisQueryResult distResult = RUNNER.queryAsUser(
                tenant, districtAdminId, "SELECT * FROM reporting_staff.staff_directory_v ORDER BY user_id", TIMEOUT);
        assertThat(distResult.rows()).hasSize(2);
        assertThat(distResult.columns()).doesNotContain("birth_date");

        // School 1 admin sees ONLY school 1 staff, credentials, and REP assignments
        SisQueryResult sch1Dir = RUNNER.queryAsUser(
                tenant, schoolOneAdminId, "SELECT pic FROM reporting_staff.staff_directory_v", TIMEOUT);
        assertThat(sch1Dir.rows()).hasSize(1);
        assertThat(sch1Dir.rows().getFirst().get("pic")).isEqualTo("123456");

        SisQueryResult sch1Creds = RUNNER.queryAsUser(
                tenant, schoolOneAdminId, "SELECT credential_number, days_until_expiry FROM reporting_staff.staff_credentials_v", TIMEOUT);
        assertThat(sch1Creds.rows()).hasSize(1);
        assertThat(sch1Creds.rows().getFirst().get("credential_number")).isEqualTo("MI-PRO-88412");

        SisQueryResult sch1Rep = RUNNER.queryAsUser(
                tenant, schoolOneAdminId, "SELECT rep_assignment_code, fte FROM reporting_staff.staff_rep_assignments_v", TIMEOUT);
        assertThat(sch1Rep.rows()).hasSize(1);
        assertThat((BigDecimal) sch1Rep.rows().getFirst().get("fte")).isEqualByComparingTo("1.00");

        // Plain teacher without staff.directory_view sees 0 rows
        SisQueryResult teacherDir = RUNNER.queryAsUser(
                tenant, plainTeacherNoPermId, "SELECT * FROM reporting_staff.staff_directory_v", TIMEOUT);
        assertThat(teacherDir.rows()).isEmpty();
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
                "staff-rep",
                "Great Lakes Public Schools",
                Set.of("staff-rep.test"),
                SharedSqlServer.jdbcUrl(dbName),
                null,
                SharedSqlServer.username(),
                SharedSqlServer.password(),
                null,
                null,
                TenantDescriptor.STATUS_ACTIVE);
    }
}
