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
 * Live SQL Server verification for {@code V057__academics_graduation_cte_and_requests.sql}:
 * permission dual-sync (sort_order 2470-2490), {@code dbo.courses} expanded CTE/delivery columns and
 * CHECK constraint, exact numeric types, zero cascading deletes, unique and check constraints on all
 * 3 new base tables, set-based {@code dbo.record_changes} triggers via {@link ActorContextConnection},
 * explicit {@code sis_query} SQL error 229 denials, and count-only
 * {@code reporting_grading.graduation_cohort_summary_v}.
 */
class AcademicsGraduationCteMigrationTest {

    private static final int PERMISSION_DENIED = 229;
    private static final Duration TIMEOUT = Duration.ofSeconds(30);

    private static final HydrogenMigrator MIGRATOR = new HydrogenMigrator();
    private static final SisQueryRunner RUNNER = new SisQueryRunner();

    private static String db;
    private static long districtId;
    private static long schoolAId;
    private static long schoolYearId;
    private static long nextSchoolYearId;
    private static long studentAId;
    private static long courseAId;
    private static long districtAdminId;
    private static long counselorId;
    private static long teacherId;

    @BeforeAll
    static void migrateAndSeed() throws SQLException {
        db = SharedSqlServer.createDatabase("academics_v057");
        MIGRATOR.migrateDistrict(district(), dataSource());

        districtId = insert("INSERT INTO dbo.districts (slug, name) VALUES (N'acad-v057', N'Academics V057 District')");
        schoolAId = insert("INSERT INTO dbo.schools (district_id, name) VALUES (" + districtId + ", N'Lakeshore High')");
        schoolYearId = insert("INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) "
                + "VALUES (N'2026-27', '2026-08-25', '2027-06-15', 1)");
        nextSchoolYearId = insert("INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) "
                + "VALUES (N'2027-28', '2027-08-24', '2028-06-14', 0)");
        courseAId = insert("INSERT INTO dbo.courses (district_id, school_id, course_code, title) "
                + "VALUES (" + districtId + ", " + schoolAId + ", N'CTE101', N'Cybersecurity I')");
        studentAId = insert("INSERT INTO dbo.students (school_id, sis_id, first_name, last_name, grade_level, status) "
                + "VALUES (" + schoolAId + ", N'AC-1001', N'Maya', N'Singh', N'12', N'active')");

        districtAdminId = insert("INSERT INTO dbo.users (email, display_name) VALUES (N'admin@v057.test', N'District Admin')");
        counselorId = insert("INSERT INTO dbo.users (email, display_name) VALUES (N'counselor@v057.test', N'Lead Counselor')");
        teacherId = insert("INSERT INTO dbo.users (email, display_name) VALUES (N'teacher@v057.test', N'Classroom Teacher')");

        assignRole(districtAdminId, "district_admin", null);
        assignRole(counselorId, "counselor", schoolAId);
        assignRole(teacherId, "teacher", schoolAId);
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
                        WHERE sort_order BETWEEN 2470 AND 2490
                        ORDER BY sort_order
                        """)) {
            while (rs.next()) {
                rows.add(rs.getString("permission_key")
                        + "|" + rs.getString("area")
                        + "|" + rs.getString("label")
                        + "|" + rs.getString("default_role_keys")
                        + "|" + rs.getInt("sort_order"));
            }
        }
        assertThat(rows).containsExactly(
                "academics.graduation_audit|grading|Graduation Audit & CTE|district_admin,school_admin,counselor,registrar|2470",
                "academics.honor_roll|grading|Honor Roll & Class Rank|district_admin,school_admin,counselor,registrar|2480",
                "academics.course_requests_portal|grading|Online Course Requests|district_admin,school_admin,counselor,registrar|2490");

        for (String permKey : List.of(
                "academics.graduation_audit",
                "academics.honor_roll",
                "academics.course_requests_portal")) {
            assertThat(roleHasPermission("district_admin", permKey)).isTrue();
            assertThat(roleHasPermission("school_admin", permKey)).isTrue();
            assertThat(roleHasPermission("counselor", permKey)).isTrue();
            assertThat(roleHasPermission("registrar", permKey)).isTrue();
            assertThat(roleHasPermission("teacher", permKey)).isFalse();
            assertThat(roleHasPermission("attendance_clerk", permKey)).isFalse();
        }
    }

    @Test
    void coursesExpandedColumnsDefaultAndCheckConstraintAreEnforced() throws SQLException {
        try (Connection c = connect();
                PreparedStatement ps = c.prepareStatement(
                        "SELECT delivery_mode, cte_cip_code, cte_psn, provider_name FROM dbo.courses WHERE id = ?")) {
            ps.setLong(1, courseAId);
            try (ResultSet rs = ps.executeQuery()) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getString("delivery_mode")).isEqualTo("in_person");
                assertThat(rs.getString("cte_cip_code")).isNull();
                assertThat(rs.getString("cte_psn")).isNull();
                assertThat(rs.getString("provider_name")).isNull();
            }
        }

        // Valid expanded metadata update succeeds.
        execute("""
                UPDATE dbo.courses
                SET cte_cip_code = N'11.0901',
                    cte_psn = N'PSN-88210',
                    delivery_mode = N'section_21f_virtual',
                    provider_name = N'Michigan Virtual'
                WHERE id = %d
                """.formatted(courseAId));

        // Invalid delivery_mode rejected by ck_courses_delivery_mode.
        SQLException badMode = catchThrowableOfType(() -> execute(
                "UPDATE dbo.courses SET delivery_mode = N'correspondence_mail' WHERE id = " + courseAId),
                SQLException.class);
        assertThat((Throwable) badMode).isNotNull();
    }

    @Test
    void uniqueAndCheckConstraintsEnforceDataIntegrity() throws SQLException {
        // Closing date before opening date rejected.
        SQLException badDates = catchThrowableOfType(() -> insert("""
                INSERT INTO dbo.course_request_windows
                    (school_id, target_school_year_id, opens_on, closes_on, min_requests, max_requests)
                VALUES (%d, %d, '2027-03-10', '2027-03-01', 6, 8)
                """.formatted(schoolAId, nextSchoolYearId)), SQLException.class);
        assertThat((Throwable) badDates).isNotNull();

        // max_requests > 20 rejected.
        SQLException badBounds = catchThrowableOfType(() -> insert("""
                INSERT INTO dbo.course_request_windows
                    (school_id, target_school_year_id, opens_on, closes_on, min_requests, max_requests)
                VALUES (%d, %d, '2027-03-01', '2027-03-15', 6, 25)
                """.formatted(schoolAId, nextSchoolYearId)), SQLException.class);
        assertThat((Throwable) badBounds).isNotNull();

        long winId = insert("""
                INSERT INTO dbo.course_request_windows
                    (school_id, target_school_year_id, opens_on, closes_on, min_requests, max_requests, portal_enabled)
                VALUES (%d, %d, '2027-03-01', '2027-03-20', 6, 8, 1)
                """.formatted(schoolAId, schoolYearId));
        assertThat(winId).isPositive();

        // Duplicate (school_id, target_school_year_id) rejected.
        SQLException dupWindow = catchThrowableOfType(() -> insert("""
                INSERT INTO dbo.course_request_windows
                    (school_id, target_school_year_id, opens_on, closes_on, min_requests, max_requests)
                VALUES (%d, %d, '2027-03-02', '2027-03-21', 6, 8)
                """.formatted(schoolAId, schoolYearId)), SQLException.class);
        assertThat((Throwable) dupWindow).isNotNull();

        // Invalid counselor_status rejected.
        SQLException badGradStatus = catchThrowableOfType(() -> insert("""
                INSERT INTO dbo.student_graduation_audits (student_id, cohort_year, counselor_status)
                VALUES (%d, 2027, N'maybe')
                """.formatted(studentAId)), SQLException.class);
        assertThat((Throwable) badGradStatus).isNotNull();

        long gradAuditId = insert("""
                INSERT INTO dbo.student_graduation_audits (student_id, cohort_year, counselor_status, counselor_note)
                VALUES (%d, 2027, N'on_track', N'Verified credits')
                """.formatted(studentAId));
        assertThat(gradAuditId).isPositive();

        // Duplicate (student_id, cohort_year) rejected.
        SQLException dupGradAudit = catchThrowableOfType(() -> insert("""
                INSERT INTO dbo.student_graduation_audits (student_id, cohort_year, counselor_status)
                VALUES (%d, 2027, N'at_risk')
                """.formatted(studentAId)), SQLException.class);
        assertThat((Throwable) dupGradAudit).isNotNull();

        // Invalid program_type rejected.
        SQLException badProgramType = catchThrowableOfType(() -> insert("""
                INSERT INTO dbo.student_cte_dual_enrollments
                    (student_id, school_id, school_year_id, program_type)
                VALUES (%d, %d, %d, N'athletics')
                """.formatted(studentAId, schoolAId, schoolYearId)), SQLException.class);
        assertThat((Throwable) badProgramType).isNotNull();

        // Invalid cte_status rejected.
        SQLException badCteStatus = catchThrowableOfType(() -> insert("""
                INSERT INTO dbo.student_cte_dual_enrollments
                    (student_id, school_id, school_year_id, program_type, cte_status)
                VALUES (%d, %d, %d, N'cte', N'graduate')
                """.formatted(studentAId, schoolAId, schoolYearId)), SQLException.class);
        assertThat((Throwable) badCteStatus).isNotNull();
    }

    @Test
    void auditTriggersLogRecordChangesWithActorContext() throws Exception {
        long windowId = new ActorContextConnection(dataSource()).callAs(districtAdminId, conn -> {
            try (PreparedStatement ps = conn.prepareStatement("""
                    INSERT INTO dbo.course_request_windows
                        (school_id, target_school_year_id, opens_on, closes_on, min_requests, max_requests,
                         portal_enabled, instructions, updated_by_user_id)
                    VALUES (?, ?, '2027-04-01', '2027-04-30', 5, 7, 1, N'Pick 5 to 7 courses', ?)
                    """, Statement.RETURN_GENERATED_KEYS)) {
                ps.setLong(1, schoolAId);
                ps.setLong(2, nextSchoolYearId);
                ps.setLong(3, districtAdminId);
                ps.executeUpdate();
                try (ResultSet keys = ps.getGeneratedKeys()) {
                    assertThat(keys.next()).isTrue();
                    return keys.getLong(1);
                }
            }
        });

        long auditId = new ActorContextConnection(dataSource()).callAs(counselorId, conn -> {
            try (PreparedStatement ps = conn.prepareStatement("""
                    INSERT INTO dbo.student_graduation_audits
                        (student_id, cohort_year, counselor_status, counselor_note, reviewed_by_user_id, reviewed_at)
                    VALUES (?, 2028, N'at_risk', N'Math credit recovery plan', ?, SYSUTCDATETIME())
                    """, Statement.RETURN_GENERATED_KEYS)) {
                ps.setLong(1, studentAId);
                ps.setLong(2, counselorId);
                ps.executeUpdate();
                try (ResultSet keys = ps.getGeneratedKeys()) {
                    assertThat(keys.next()).isTrue();
                    return keys.getLong(1);
                }
            }
        });

        long cteId = new ActorContextConnection(dataSource()).callAs(counselorId, conn -> {
            try (PreparedStatement ps = conn.prepareStatement("""
                    INSERT INTO dbo.student_cte_dual_enrollments
                        (student_id, school_id, school_year_id, course_id, program_type, cte_cip_code,
                         cte_psn, cte_status, provider_or_college_name, college_credits, mentor_name, created_by_user_id)
                    VALUES (?, ?, ?, ?, N'cte', N'11.0901', N'PSN-88210', N'concentrator', N'Kent Career Tech', 3.00, N'Dr. Patel', ?)
                    """, Statement.RETURN_GENERATED_KEYS)) {
                ps.setLong(1, studentAId);
                ps.setLong(2, schoolAId);
                ps.setLong(3, schoolYearId);
                ps.setLong(4, courseAId);
                ps.setLong(5, counselorId);
                ps.executeUpdate();
                try (ResultSet keys = ps.getGeneratedKeys()) {
                    assertThat(keys.next()).isTrue();
                    return keys.getLong(1);
                }
            }
        });

        new ActorContextConnection(dataSource()).runAs(districtAdminId, conn -> {
            try (PreparedStatement ps = conn.prepareStatement(
                    "UPDATE dbo.courses SET delivery_mode = N'dual_enrollment', provider_name = N'GRCC' WHERE id = ?")) {
                ps.setLong(1, courseAId);
                ps.executeUpdate();
            }
        });

        assertThat(auditColumns("course_request_windows", windowId, districtAdminId))
                .contains("opens_on", "closes_on", "min_requests", "max_requests", "portal_enabled");
        assertThat(auditColumns("student_graduation_audits", auditId, counselorId))
                .contains("cohort_year", "counselor_status", "counselor_note");
        assertThat(auditColumns("student_cte_dual_enrollments", cteId, counselorId))
                .contains("program_type", "cte_cip_code", "cte_psn", "cte_status", "college_credits");
        assertThat(auditColumns("courses", courseAId, districtAdminId))
                .contains("delivery_mode", "provider_name");
    }

    @Test
    void sisQueryIsDeniedBaseTablesAndFunctionAndScopedOnReportingView() throws SQLException {
        execute("""
                IF NOT EXISTS (SELECT 1 FROM dbo.student_graduation_audits WHERE student_id = %d AND cohort_year = 2029)
                    INSERT INTO dbo.student_graduation_audits (student_id, cohort_year, counselor_status, counselor_note)
                    VALUES (%d, 2029, N'on_track', N'Confidential counselor note');
                """.formatted(studentAId, studentAId));

        for (String objectName : List.of(
                "dbo.course_request_windows",
                "dbo.student_graduation_audits",
                "dbo.student_cte_dual_enrollments",
                "sis_internal.has_graduation_audit_access()")) {
            SisQueryException denied = catchThrowableOfType(
                    () -> RUNNER.queryAsUser(district(), districtAdminId, "SELECT TOP 1 * FROM " + objectName, TIMEOUT),
                    SisQueryException.class);
            assertThat(denied).as("sis_query must be denied on " + objectName).isNotNull();
            assertThat(denied.getCause()).isInstanceOf(SQLException.class);
            assertThat(((SQLException) denied.getCause()).getErrorCode()).isEqualTo(PERMISSION_DENIED);
        }

        // District admin and counselor can read aggregate counts via reporting_grading.graduation_cohort_summary_v.
        SisQueryResult adminRes = RUNNER.queryAsUser(
                district(), districtAdminId,
                "SELECT * FROM reporting_grading.graduation_cohort_summary_v",
                TIMEOUT);
        assertThat(adminRes.rows()).isNotEmpty();
        assertThat(adminRes.columns()).containsExactly("cohort_year", "counselor_status", "student_count");
        assertThat(adminRes.columns()).doesNotContain("student_id", "first_name", "last_name", "sis_id", "uic", "counselor_note");

        SisQueryResult counselorRes = RUNNER.queryAsUser(
                district(), counselorId,
                "SELECT cohort_year, counselor_status, student_count FROM reporting_grading.graduation_cohort_summary_v",
                TIMEOUT);
        assertThat(counselorRes.rows()).isNotEmpty();

        // Classroom teacher lacks academics.graduation_audit -> fail-closed 0 rows.
        SisQueryResult teacherRes = RUNNER.queryAsUser(
                district(), teacherId,
                "SELECT cohort_year, counselor_status, student_count FROM reporting_grading.graduation_cohort_summary_v",
                TIMEOUT);
        assertThat(teacherRes.rows()).isEmpty();
    }

    @Test
    void schemaUsesExactNumericTypesAndZeroDeleteCascade() throws SQLException {
        try (Connection c = connect(); Statement s = c.createStatement()) {
            try (ResultSet rs = s.executeQuery("""
                    SELECT COUNT(*)
                    FROM sys.columns col
                    JOIN sys.types t ON t.user_type_id = col.user_type_id
                    WHERE col.object_id IN (
                        OBJECT_ID(N'dbo.course_request_windows'),
                        OBJECT_ID(N'dbo.student_graduation_audits'),
                        OBJECT_ID(N'dbo.student_cte_dual_enrollments'),
                        OBJECT_ID(N'dbo.courses')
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
                        OBJECT_ID(N'dbo.course_request_windows'),
                        OBJECT_ID(N'dbo.student_graduation_audits'),
                        OBJECT_ID(N'dbo.student_cte_dual_enrollments')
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
                "acad-v057", "Academics V057 District", Set.of("acad-v057.test"),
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
