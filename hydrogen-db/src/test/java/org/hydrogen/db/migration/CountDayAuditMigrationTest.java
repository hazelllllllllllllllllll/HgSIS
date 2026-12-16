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
 * Live SQL Server verification for {@code V054__count_day_audit_and_attestation.sql}:
 * permission dual-sync (sort_order 2360-2380), exact numeric types, zero cascading deletes,
 * unique and check constraints, set-based {@code dbo.record_changes} audit triggers,
 * explicit {@code sis_query} denials on all 3 base tables and {@code sis_internal.has_count_day_audit_access()},
 * and count-only {@code reporting_attendance.count_day_audit_v}.
 */
class CountDayAuditMigrationTest {

    private static final int PERMISSION_DENIED = 229;
    private static final Duration TIMEOUT = Duration.ofSeconds(30);
    private static final String HASH_64_A = "a".repeat(64);
    private static final String HASH_64_B = "b".repeat(64);
    private static final String HASH_64_C = "c".repeat(64);

    private static final HydrogenMigrator MIGRATOR = new HydrogenMigrator();
    private static final SisQueryRunner RUNNER = new SisQueryRunner();

    private static String db;
    private static long schoolAId;
    private static long schoolYearId;
    private static long studentAId;
    private static long sectionAId;
    private static long districtAdminId;
    private static long pupilAccountantId;
    private static long teacherAId;

    @BeforeAll
    static void migrateAndSeed() throws SQLException {
        db = SharedSqlServer.createDatabase("count_day_audit_v054");
        MIGRATOR.migrateDistrict(district(), dataSource());

        long districtId = insert("INSERT INTO dbo.districts (slug, name) VALUES (N'cd-v054', N'Count Day V054 District')");
        schoolAId = insert("INSERT INTO dbo.schools (district_id, name) VALUES (" + districtId + ", N'Cedar Grove High')");
        schoolYearId = insert("INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) "
                + "VALUES (N'2026-27', '2026-08-25', '2027-06-15', 1)");
        long courseId = insert("INSERT INTO dbo.courses (district_id, school_id, course_code, title) "
                + "VALUES (" + districtId + ", " + schoolAId + ", N'ENG101', N'English 9')");
        sectionAId = insert("INSERT INTO dbo.sections (school_year_id, school_id, course_id, section_number, takes_attendance, active) "
                + "VALUES (" + schoolYearId + ", " + schoolAId + ", " + courseId + ", N'01', 1, 1)");
        studentAId = insert("INSERT INTO dbo.students (school_id, sis_id, first_name, last_name, grade_level, status) "
                + "VALUES (" + schoolAId + ", N'CD-1001', N'Elena', N'Marquez', N'09', N'active')");

        districtAdminId = insert("INSERT INTO dbo.users (email, display_name) VALUES (N'dadmin@v054.test', N'District Admin')");
        pupilAccountantId = insert("INSERT INTO dbo.users (email, display_name) VALUES (N'pa@v054.test', N'Pupil Accountant')");
        teacherAId = insert("INSERT INTO dbo.users (email, display_name) VALUES (N'teacher@v054.test', N'Teacher A')");

        assignRole(districtAdminId, "district_admin", null);
        assignRole(pupilAccountantId, "pupil_accountant", schoolAId);
        assignRole(teacherAId, "teacher", schoolAId);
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
                        WHERE sort_order BETWEEN 2360 AND 2380
                        ORDER BY sort_order
                        """)) {
            while (rs.next()) {
                keys.add(rs.getString("permission_key") + "|" + rs.getString("area")
                        + "|" + rs.getString("default_role_keys") + "|" + rs.getInt("sort_order"));
            }
        }
        assertThat(keys).containsExactly(
                "attendance.count_day_audit|Attendance|district_admin,pupil_accountant,school_admin,attendance_clerk,registrar|2360",
                "attendance.count_day_certify|Attendance|district_admin,pupil_accountant,school_admin|2370",
                "attendance.count_day_attest|Attendance|teacher,school_admin,district_admin|2380");

        assertThat(roleHasPermission("district_admin", "attendance.count_day_audit")).isTrue();
        assertThat(roleHasPermission("pupil_accountant", "attendance.count_day_audit")).isTrue();
        assertThat(roleHasPermission("school_admin", "attendance.count_day_audit")).isTrue();
        assertThat(roleHasPermission("attendance_clerk", "attendance.count_day_audit")).isTrue();
        assertThat(roleHasPermission("registrar", "attendance.count_day_audit")).isTrue();
        assertThat(roleHasPermission("teacher", "attendance.count_day_audit")).isFalse();

        assertThat(roleHasPermission("district_admin", "attendance.count_day_certify")).isTrue();
        assertThat(roleHasPermission("pupil_accountant", "attendance.count_day_certify")).isTrue();
        assertThat(roleHasPermission("school_admin", "attendance.count_day_certify")).isTrue();
        assertThat(roleHasPermission("attendance_clerk", "attendance.count_day_certify")).isFalse();
        assertThat(roleHasPermission("registrar", "attendance.count_day_certify")).isFalse();
        assertThat(roleHasPermission("teacher", "attendance.count_day_certify")).isFalse();

        assertThat(roleHasPermission("teacher", "attendance.count_day_attest")).isTrue();
        assertThat(roleHasPermission("school_admin", "attendance.count_day_attest")).isTrue();
        assertThat(roleHasPermission("district_admin", "attendance.count_day_attest")).isTrue();
        assertThat(roleHasPermission("attendance_clerk", "attendance.count_day_attest")).isFalse();
    }

    @Test
    void uniqueAndCheckConstraintsEnforceDataIntegrity() throws SQLException {
        long auditId = insert("""
                INSERT INTO dbo.count_day_audits
                    (school_year_id, cycle_kind, count_date, status, total_students, present_count,
                     returned_count, pending_return_count, ineligible_count, total_claimed_fte, created_by_user_id)
                VALUES (%d, N'fall_october', '2026-10-07', N'open', 1, 1, 0, 0, 0, 1.00, %d)
                """.formatted(schoolYearId, pupilAccountantId));

        // Duplicate (school_year_id, cycle_kind) rejected.
        SQLException dupAudit = catchThrowableOfType(() -> insert("""
                INSERT INTO dbo.count_day_audits (school_year_id, cycle_kind, count_date)
                VALUES (%d, N'fall_october', '2026-10-08')
                """.formatted(schoolYearId)), SQLException.class);
        assertThat((Throwable) dupAudit).isNotNull();

        // Invalid cycle_kind rejected.
        SQLException badCycle = catchThrowableOfType(() -> insert("""
                INSERT INTO dbo.count_day_audits (school_year_id, cycle_kind, count_date)
                VALUES (%d, N'summer_july', '2026-07-07')
                """.formatted(schoolYearId)), SQLException.class);
        assertThat((Throwable) badCycle).isNotNull();

        // Out-of-range claimed_fte > 1.00 rejected.
        SQLException badFte = catchThrowableOfType(() -> insert("""
                INSERT INTO dbo.count_day_student_determinations
                    (audit_id, student_id, school_id, grade_level, claimed_fte, audit_status)
                VALUES (%d, %d, %d, N'09', 1.25, N'present_on_count_day')
                """.formatted(auditId, studentAId, schoolAId)), SQLException.class);
        assertThat((Throwable) badFte).isNotNull();

        long detId = insert("""
                INSERT INTO dbo.count_day_student_determinations
                    (audit_id, student_id, school_id, grade_level, claimed_fte, audit_status, count_day_code)
                VALUES (%d, %d, %d, N'09', 1.00, N'present_on_count_day', N'P')
                """.formatted(auditId, studentAId, schoolAId));
        assertThat(detId).isPositive();

        // Duplicate (audit_id, student_id) rejected.
        SQLException dupDet = catchThrowableOfType(() -> insert("""
                INSERT INTO dbo.count_day_student_determinations
                    (audit_id, student_id, school_id, grade_level, claimed_fte, audit_status)
                VALUES (%d, %d, %d, N'09', 1.00, N'present_on_count_day')
                """.formatted(auditId, studentAId, schoolAId)), SQLException.class);
        assertThat((Throwable) dupDet).isNotNull();

        long attId = insert("""
                INSERT INTO dbo.count_day_teacher_attestations
                    (audit_id, section_id, school_id, teacher_user_id, actor_ip_hash, user_agent_hash,
                     attendance_snapshot_sha256, present_count, absent_count, tardy_count)
                VALUES (%d, %d, %d, %d, N'%s', N'%s', N'%s', 24, 1, 2)
                """.formatted(auditId, sectionAId, schoolAId, teacherAId, HASH_64_A, HASH_64_B, HASH_64_C));
        assertThat(attId).isPositive();

        // Duplicate (audit_id, section_id, teacher_user_id) rejected.
        SQLException dupAtt = catchThrowableOfType(() -> insert("""
                INSERT INTO dbo.count_day_teacher_attestations
                    (audit_id, section_id, school_id, teacher_user_id, actor_ip_hash, user_agent_hash,
                     attendance_snapshot_sha256, present_count, absent_count, tardy_count)
                VALUES (%d, %d, %d, %d, N'%s', N'%s', N'%s', 24, 1, 2)
                """.formatted(auditId, sectionAId, schoolAId, teacherAId, HASH_64_A, HASH_64_B, HASH_64_C)),
                SQLException.class);
        assertThat((Throwable) dupAtt).isNotNull();
    }

    @Test
    void auditTriggersLogRecordChangesWithActorContext() throws Exception {
        long springAuditId = new ActorContextConnection(dataSource()).callAs(pupilAccountantId, conn -> {
            try (PreparedStatement ps = conn.prepareStatement("""
                    INSERT INTO dbo.count_day_audits
                        (school_year_id, cycle_kind, count_date, status, total_students, present_count,
                         returned_count, pending_return_count, ineligible_count, total_claimed_fte, created_by_user_id)
                    VALUES (?, N'spring_february', '2027-02-10', N'open', 1, 0, 1, 0, 0, 1.00, ?)
                    """, Statement.RETURN_GENERATED_KEYS)) {
                ps.setLong(1, schoolYearId);
                ps.setLong(2, pupilAccountantId);
                ps.executeUpdate();
                try (ResultSet keys = ps.getGeneratedKeys()) {
                    assertThat(keys.next()).isTrue();
                    return keys.getLong(1);
                }
            }
        });

        long detId = new ActorContextConnection(dataSource()).callAs(pupilAccountantId, conn -> {
            try (PreparedStatement ps = conn.prepareStatement("""
                    INSERT INTO dbo.count_day_student_determinations
                        (audit_id, student_id, school_id, grade_level, claimed_fte, audit_status,
                         count_day_code, auditor_notes, updated_by_user_id)
                    VALUES (?, ?, ?, N'09', 1.00, N'unexcused_10_day_returned', N'A', N'Verified return log', ?)
                    """, Statement.RETURN_GENERATED_KEYS)) {
                ps.setLong(1, springAuditId);
                ps.setLong(2, studentAId);
                ps.setLong(3, schoolAId);
                ps.setLong(4, pupilAccountantId);
                ps.executeUpdate();
                try (ResultSet keys = ps.getGeneratedKeys()) {
                    assertThat(keys.next()).isTrue();
                    return keys.getLong(1);
                }
            }
        });

        long attId = new ActorContextConnection(dataSource()).callAs(teacherAId, conn -> {
            try (PreparedStatement ps = conn.prepareStatement("""
                    INSERT INTO dbo.count_day_teacher_attestations
                        (audit_id, section_id, school_id, teacher_user_id, actor_ip_hash, user_agent_hash,
                         attendance_snapshot_sha256, present_count, absent_count, tardy_count)
                    VALUES (?, ?, ?, ?, ?, ?, ?, 18, 2, 1)
                    """, Statement.RETURN_GENERATED_KEYS)) {
                ps.setLong(1, springAuditId);
                ps.setLong(2, sectionAId);
                ps.setLong(3, schoolAId);
                ps.setLong(4, teacherAId);
                ps.setString(5, HASH_64_A);
                ps.setString(6, HASH_64_B);
                ps.setString(7, HASH_64_C);
                ps.executeUpdate();
                try (ResultSet keys = ps.getGeneratedKeys()) {
                    assertThat(keys.next()).isTrue();
                    return keys.getLong(1);
                }
            }
        });

        assertThat(auditColumns("count_day_audits", springAuditId, pupilAccountantId))
                .contains("cycle_kind", "status", "total_claimed_fte");
        assertThat(auditColumns("count_day_student_determinations", detId, pupilAccountantId))
                .contains("audit_status", "claimed_fte", "auditor_notes");
        assertThat(auditColumns("count_day_teacher_attestations", attId, teacherAId))
                .contains("section_id", "attendance_snapshot_sha256", "present_count");
    }

    @Test
    void sisQueryIsDeniedBaseTablesAndFunctionAndScopedOnReportingView() throws SQLException {
        // Ensure at least one audit row exists for reporting view verification.
        execute("""
                IF NOT EXISTS (SELECT 1 FROM dbo.count_day_audits WHERE school_year_id = %d AND cycle_kind = N'fall_october')
                    INSERT INTO dbo.count_day_audits
                        (school_year_id, cycle_kind, count_date, status, total_students, present_count,
                         returned_count, pending_return_count, ineligible_count, total_claimed_fte, created_by_user_id)
                    VALUES (%d, N'fall_october', '2026-10-07', N'open', 10, 8, 1, 1, 0, 9.00, %d);
                """.formatted(schoolYearId, schoolYearId, districtAdminId));

        for (String objectName : List.of(
                "dbo.count_day_audits",
                "dbo.count_day_student_determinations",
                "dbo.count_day_teacher_attestations",
                "sis_internal.has_count_day_audit_access()")) {
            SisQueryException denied = catchThrowableOfType(
                    () -> RUNNER.queryAsUser(district(), districtAdminId, "SELECT TOP 1 * FROM " + objectName, TIMEOUT),
                    SisQueryException.class);
            assertThat(denied).as("sis_query must be denied on " + objectName).isNotNull();
            assertThat(denied.getCause()).isInstanceOf(SQLException.class);
            assertThat(((SQLException) denied.getCause()).getErrorCode()).isEqualTo(PERMISSION_DENIED);
        }

        // District admin and pupil accountant can read aggregate counts/FTE via reporting_attendance.count_day_audit_v.
        SisQueryResult adminRes = RUNNER.queryAsUser(
                district(), districtAdminId,
                "SELECT * FROM reporting_attendance.count_day_audit_v",
                TIMEOUT);
        assertThat(adminRes.rows()).isNotEmpty();
        assertThat(adminRes.columns()).contains(
                "audit_id", "school_year_name", "cycle_kind", "total_students",
                "total_claimed_fte", "attested_sections", "cosigned_sections");
        assertThat(adminRes.columns()).doesNotContain("student_id", "first_name", "last_name", "uic", "sis_id", "auditor_notes");
        assertThat(new BigDecimal(adminRes.rows().getFirst().get("total_claimed_fte").toString()))
                .isGreaterThanOrEqualTo(BigDecimal.ZERO);

        SisQueryResult paRes = RUNNER.queryAsUser(
                district(), pupilAccountantId,
                "SELECT audit_id, cycle_kind, total_students FROM reporting_attendance.count_day_audit_v",
                TIMEOUT);
        assertThat(paRes.rows()).isNotEmpty();

        // Classroom teacher lacks count_day_audit/certify -> fail-closed 0 rows.
        SisQueryResult teacherRes = RUNNER.queryAsUser(
                district(), teacherAId,
                "SELECT audit_id, cycle_kind, total_students FROM reporting_attendance.count_day_audit_v",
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
                        OBJECT_ID(N'dbo.count_day_audits'),
                        OBJECT_ID(N'dbo.count_day_student_determinations'),
                        OBJECT_ID(N'dbo.count_day_teacher_attestations')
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
                        OBJECT_ID(N'dbo.count_day_audits'),
                        OBJECT_ID(N'dbo.count_day_student_determinations'),
                        OBJECT_ID(N'dbo.count_day_teacher_attestations')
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
                "cd-v054", "Count Day V054 District", Set.of("cd-v054.test"),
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
