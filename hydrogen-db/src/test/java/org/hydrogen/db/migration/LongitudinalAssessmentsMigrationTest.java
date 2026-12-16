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
 * Live SQL Server verification for {@code V058__longitudinal_assessments.sql}:
 * permission dual-sync (sort_order 2510-2520), exact numeric types, zero cascading deletes,
 * check and unique constraints, set-based {@code dbo.record_changes} triggers with
 * {@link ActorContextConnection}, explicit {@code sis_query} denials on both base tables and
 * {@code sis_internal.has_assessments_view_access()}, and count-only
 * {@code reporting_grading.assessment_proficiency_v}.
 */
class LongitudinalAssessmentsMigrationTest {

    private static final int PERMISSION_DENIED = 229;
    private static final Duration TIMEOUT = Duration.ofSeconds(30);

    private static final HydrogenMigrator MIGRATOR = new HydrogenMigrator();
    private static final SisQueryRunner RUNNER = new SisQueryRunner();

    private static String db;
    private static long schoolAId;
    private static long schoolYearId;
    private static long studentAId;
    private static long districtAdminId;
    private static long teacherId;
    private static long attendanceClerkId;

    @BeforeAll
    static void migrateAndSeed() throws SQLException {
        db = SharedSqlServer.createDatabase("longitudinal_assessments_v058");
        MIGRATOR.migrateDistrict(district(), dataSource());

        long districtId = insert(
                "INSERT INTO dbo.districts (slug, name) VALUES (N'assess-v058', N'Assessments V058 District')");
        schoolAId = insert(
                "INSERT INTO dbo.schools (district_id, name) VALUES (" + districtId + ", N'Maple Leaf Elementary')");
        schoolYearId = insert(
                "INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) "
                        + "VALUES (N'2026-27', '2026-08-25', '2027-06-15', 1)");
        studentAId = insert(
                "INSERT INTO dbo.students (school_id, sis_id, first_name, last_name, grade_level, status) "
                        + "VALUES (" + schoolAId + ", N'AS-1001', N'Noah', N'Patel', N'03', N'active')");

        districtAdminId = insert(
                "INSERT INTO dbo.users (email, display_name) VALUES (N'dadmin@v058.test', N'District Admin')");
        teacherId = insert(
                "INSERT INTO dbo.users (email, display_name) VALUES (N'teacher@v058.test', N'Third Grade Teacher')");
        attendanceClerkId = insert(
                "INSERT INTO dbo.users (email, display_name) VALUES (N'clerk@v058.test', N'Attendance Clerk')");

        assignRole(districtAdminId, "district_admin", null);
        assignRole(teacherId, "teacher", schoolAId);
        assignRole(attendanceClerkId, "attendance_clerk", schoolAId);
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
                        SELECT permission_key, area, default_role_keys, sort_order
                        FROM dbo.permissions
                        WHERE sort_order BETWEEN 2510 AND 2520
                        ORDER BY sort_order
                        """)) {
            while (rs.next()) {
                keys.add(rs.getString("permission_key") + "|" + rs.getString("area")
                        + "|" + rs.getString("default_role_keys") + "|" + rs.getInt("sort_order"));
            }
        }
        assertThat(keys).containsExactly(
                "assessments.view|grading|district_admin,school_admin,counselor,teacher,registrar|2510",
                "assessments.manage|grading|district_admin,school_admin,counselor,registrar|2520");

        assertThat(roleHasPermission("district_admin", "assessments.view")).isTrue();
        assertThat(roleHasPermission("school_admin", "assessments.view")).isTrue();
        assertThat(roleHasPermission("counselor", "assessments.view")).isTrue();
        assertThat(roleHasPermission("teacher", "assessments.view")).isTrue();
        assertThat(roleHasPermission("registrar", "assessments.view")).isTrue();
        assertThat(roleHasPermission("attendance_clerk", "assessments.view")).isFalse();

        assertThat(roleHasPermission("district_admin", "assessments.manage")).isTrue();
        assertThat(roleHasPermission("school_admin", "assessments.manage")).isTrue();
        assertThat(roleHasPermission("counselor", "assessments.manage")).isTrue();
        assertThat(roleHasPermission("registrar", "assessments.manage")).isTrue();
        assertThat(roleHasPermission("teacher", "assessments.manage")).isFalse();
        assertThat(roleHasPermission("attendance_clerk", "assessments.manage")).isFalse();
    }

    @Test
    void schemaUsesExactNumericTypesAndZeroDeleteCascade() throws SQLException {
        try (Connection c = connect(); Statement s = c.createStatement()) {
            try (ResultSet rs = s.executeQuery("""
                    SELECT COUNT(*)
                    FROM sys.columns col
                    JOIN sys.types t ON t.user_type_id = col.user_type_id
                    WHERE col.object_id IN (
                        OBJECT_ID(N'dbo.assessment_import_batches'),
                        OBJECT_ID(N'dbo.student_assessments')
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
                        OBJECT_ID(N'dbo.assessment_import_batches'),
                        OBJECT_ID(N'dbo.student_assessments')
                    )
                      AND delete_referential_action <> 0
                    """)) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getInt(1)).isZero();
            }
        }
    }

    @Test
    void checkAndUniqueConstraintsEnforceDataIntegrity() throws SQLException {
        // Invalid family on batch rejected.
        SQLException badBatchFamily = catchThrowableOfType(() -> insert("""
                INSERT INTO dbo.assessment_import_batches
                    (assessment_family, file_name, status, uploaded_by_user_id)
                VALUES (N'unknown_test', N'bad.csv', N'dry_run', %d)
                """.formatted(districtAdminId)), SQLException.class);
        assertThat((Throwable) badBatchFamily).isNotNull();

        // Invalid status on batch rejected.
        SQLException badBatchStatus = catchThrowableOfType(() -> insert("""
                INSERT INTO dbo.assessment_import_batches
                    (assessment_family, file_name, status, uploaded_by_user_id)
                VALUES (N'm_step', N'bad.csv', N'pending', %d)
                """.formatted(districtAdminId)), SQLException.class);
        assertThat((Throwable) badBatchStatus).isNotNull();

        long batchId = insert("""
                INSERT INTO dbo.assessment_import_batches
                    (assessment_family, file_name, status, total_rows, imported_rows, skipped_rows,
                     rbg3_alerts_triggered, uploaded_by_user_id)
                VALUES (N'm_step', N'mstep_spring_2027.csv', N'committed', 1, 1, 0, 1, %d)
                """.formatted(districtAdminId));
        assertThat(batchId).isPositive();

        // Out-of-range percentile rejected (0 and 100).
        SQLException badPctZero = catchThrowableOfType(() -> insert("""
                INSERT INTO dbo.student_assessments
                    (student_id, school_id, school_year_id, assessment_family, subject_area,
                     administration_window, administered_on, grade_tested, scale_score, percentile,
                     proficiency_level, rbg3_flagged)
                VALUES (%d, %d, %d, N'm_step', N'ELA', N'summative', '2027-04-20', N'03', 1245.50, 0,
                        N'not_proficient', 1)
                """.formatted(studentAId, schoolAId, schoolYearId)), SQLException.class);
        assertThat((Throwable) badPctZero).isNotNull();

        SQLException badPctHundred = catchThrowableOfType(() -> insert("""
                INSERT INTO dbo.student_assessments
                    (student_id, school_id, school_year_id, assessment_family, subject_area,
                     administration_window, administered_on, grade_tested, scale_score, percentile,
                     proficiency_level, rbg3_flagged)
                VALUES (%d, %d, %d, N'm_step', N'ELA', N'summative', '2027-04-20', N'03', 1245.50, 100,
                        N'advanced', 0)
                """.formatted(studentAId, schoolAId, schoolYearId)), SQLException.class);
        assertThat((Throwable) badPctHundred).isNotNull();

        // Invalid proficiency level rejected.
        SQLException badProf = catchThrowableOfType(() -> insert("""
                INSERT INTO dbo.student_assessments
                    (student_id, school_id, school_year_id, assessment_family, subject_area,
                     administration_window, administered_on, grade_tested, proficiency_level)
                VALUES (%d, %d, %d, N'm_step', N'ELA', N'summative', '2027-04-20', N'03', N'mastery')
                """.formatted(studentAId, schoolAId, schoolYearId)), SQLException.class);
        assertThat((Throwable) badProf).isNotNull();

        long assessmentId = insert("""
                INSERT INTO dbo.student_assessments
                    (student_id, school_id, school_year_id, assessment_family, subject_area,
                     administration_window, administered_on, grade_tested, scale_score, percentile,
                     proficiency_level, growth_percentile, lexile_score, rbg3_flagged, import_batch_id,
                     created_by_user_id)
                VALUES (%d, %d, %d, N'm_step', N'ELA', N'summative', '2027-04-20', N'03', 1245.50, 18,
                        N'not_proficient', 34, 420, 1, %d, %d)
                """.formatted(studentAId, schoolAId, schoolYearId, batchId, districtAdminId));
        assertThat(assessmentId).isPositive();

        // Duplicate natural key (student_id, assessment_family, subject_area, administration_window, administered_on) rejected.
        SQLException dupKey = catchThrowableOfType(() -> insert("""
                INSERT INTO dbo.student_assessments
                    (student_id, school_id, school_year_id, assessment_family, subject_area,
                     administration_window, administered_on, grade_tested, proficiency_level)
                VALUES (%d, %d, %d, N'm_step', N'ELA', N'summative', '2027-04-20', N'03', N'proficient')
                """.formatted(studentAId, schoolAId, schoolYearId)), SQLException.class);
        assertThat((Throwable) dupKey).isNotNull();
    }

    @Test
    void auditTriggersLogRecordChangesWithActorContext() throws Exception {
        long batchId = new ActorContextConnection(dataSource()).callAs(districtAdminId, conn -> {
            try (PreparedStatement ps = conn.prepareStatement("""
                    INSERT INTO dbo.assessment_import_batches
                        (assessment_family, file_name, status, total_rows, imported_rows, skipped_rows,
                         rbg3_alerts_triggered, uploaded_by_user_id)
                    VALUES (N'nwea_map', N'nwea_fall_2026.csv', N'committed', 12, 11, 1, 2, ?)
                    """, Statement.RETURN_GENERATED_KEYS)) {
                ps.setLong(1, districtAdminId);
                ps.executeUpdate();
                try (ResultSet keys = ps.getGeneratedKeys()) {
                    assertThat(keys.next()).isTrue();
                    return keys.getLong(1);
                }
            }
        });

        long assessmentId = new ActorContextConnection(dataSource()).callAs(districtAdminId, conn -> {
            try (PreparedStatement ps = conn.prepareStatement("""
                    INSERT INTO dbo.student_assessments
                        (student_id, school_id, school_year_id, assessment_family, subject_area,
                         administration_window, administered_on, grade_tested, scale_score, percentile,
                         proficiency_level, growth_percentile, lexile_score, rbg3_flagged, import_batch_id,
                         notes, created_by_user_id)
                    VALUES (?, ?, ?, N'nwea_map', N'Reading', N'fall', '2026-09-18', N'03', 182.00, 21,
                            N'not_proficient', 40, 480, 1, ?, N'Fall benchmark screener', ?)
                    """, Statement.RETURN_GENERATED_KEYS)) {
                ps.setLong(1, studentAId);
                ps.setLong(2, schoolAId);
                ps.setLong(3, schoolYearId);
                ps.setLong(4, batchId);
                ps.setLong(5, districtAdminId);
                ps.executeUpdate();
                try (ResultSet keys = ps.getGeneratedKeys()) {
                    assertThat(keys.next()).isTrue();
                    return keys.getLong(1);
                }
            }
        });

        new ActorContextConnection(dataSource()).runAs(districtAdminId, conn -> {
            try (PreparedStatement ps = conn.prepareStatement("""
                    UPDATE dbo.student_assessments
                    SET notes = N'Reviewed by literacy coach', updated_at = SYSUTCDATETIME()
                    WHERE id = ?
                    """)) {
                ps.setLong(1, assessmentId);
                ps.executeUpdate();
            }
        });

        assertThat(auditColumns("assessment_import_batches", batchId, districtAdminId))
                .contains("assessment_family", "file_name", "status", "imported_rows", "rbg3_alerts_triggered");
        assertThat(auditColumns("student_assessments", assessmentId, districtAdminId))
                .contains("assessment_family", "subject_area", "scale_score", "proficiency_level", "rbg3_flagged", "notes");
    }

    @Test
    void sisQueryIsDeniedBaseTablesAndFunctionAndScopedOnReportingView() throws SQLException {
        execute("""
                IF NOT EXISTS (
                    SELECT 1 FROM dbo.student_assessments
                    WHERE student_id = %d AND assessment_family = N'dibels' AND administered_on = '2026-09-15'
                )
                    INSERT INTO dbo.student_assessments
                        (student_id, school_id, school_year_id, assessment_family, subject_area,
                         administration_window, administered_on, grade_tested, scale_score, percentile,
                         proficiency_level, rbg3_flagged, created_by_user_id)
                    VALUES (%d, %d, %d, N'dibels', N'Reading', N'fall', '2026-09-15', N'03', 285.00, 15,
                            N'not_proficient', 1, %d);
                """.formatted(studentAId, studentAId, schoolAId, schoolYearId, districtAdminId));

        for (String objectName : List.of(
                "dbo.assessment_import_batches",
                "dbo.student_assessments",
                "sis_internal.has_assessments_view_access()")) {
            SisQueryException denied = catchThrowableOfType(
                    () -> RUNNER.queryAsUser(district(), districtAdminId, "SELECT TOP 1 * FROM " + objectName, TIMEOUT),
                    SisQueryException.class);
            assertThat(denied).as("sis_query must be denied on " + objectName).isNotNull();
            assertThat(denied.getCause()).isInstanceOf(SQLException.class);
            assertThat(((SQLException) denied.getCause()).getErrorCode()).isEqualTo(PERMISSION_DENIED);
        }

        // District admin and teacher hold assessments.view -> receive aggregate counts with zero student PII.
        SisQueryResult adminRes = RUNNER.queryAsUser(
                district(), districtAdminId,
                "SELECT * FROM reporting_grading.assessment_proficiency_v",
                TIMEOUT);
        assertThat(adminRes.rows()).isNotEmpty();
        assertThat(adminRes.columns()).contains(
                "school_id", "school_name", "assessment_family", "subject_area",
                "proficiency_level", "assessment_count", "rbg3_flagged_count");
        assertThat(adminRes.columns()).doesNotContain(
                "student_id", "first_name", "last_name", "sis_id", "uic", "notes");

        SisQueryResult teacherRes = RUNNER.queryAsUser(
                district(), teacherId,
                "SELECT school_id, assessment_family, assessment_count FROM reporting_grading.assessment_proficiency_v",
                TIMEOUT);
        assertThat(teacherRes.rows()).isNotEmpty();

        // Attendance clerk lacks assessments.view/manage -> fail-closed 0 rows.
        SisQueryResult clerkRes = RUNNER.queryAsUser(
                district(), attendanceClerkId,
                "SELECT school_id, assessment_family, assessment_count FROM reporting_grading.assessment_proficiency_v",
                TIMEOUT);
        assertThat(clerkRes.rows()).isEmpty();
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
                "assess-v058", "Assessments V058 District", Set.of("assess-v058.test"),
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
