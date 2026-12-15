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
 * Live SQL Server verification for {@code V045__attendance_bulk_and_truancy.sql}:
 * clean migration, permission dual-sync (sort_order 2180-2190), singleton truancy policy defaults & checks,
 * filtered unique index on unresolved truancy notices, set-based {@code dbo.record_changes} audit triggers,
 * explicit {@code DENY} to {@code sis_query} on all three base tables, ownership-chained aggregate
 * {@code reporting_attendance.truancy_summary_v}, exact numeric types, and zero cascading deletes.
 */
class AttendanceBulkTruancyMigrationTest {

    private static final int PERMISSION_DENIED = 229;
    private static final Duration TIMEOUT = Duration.ofSeconds(30);

    private static final HydrogenMigrator MIGRATOR = new HydrogenMigrator();
    private static final SisQueryRunner RUNNER = new SisQueryRunner();

    private static String db;
    private static long schoolAId;
    private static long schoolBId;
    private static long schoolYearId;
    private static long studentAId;
    private static long studentBId;
    private static long districtAdminId;
    private static long clerkAId;
    private static long counselorAId;
    private static long teacherAId;
    private static long absentCodeId;

    @BeforeAll
    static void migrateAndSeed() throws SQLException {
        db = SharedSqlServer.createDatabase("att_bulk_truancy_v045");
        MIGRATOR.migrateDistrict(district(), dataSource());

        long districtId = insert("INSERT INTO dbo.districts (slug, name) VALUES (N'att-v045', N'Attendance V045 District')");
        schoolAId = insert("INSERT INTO dbo.schools (district_id, name) VALUES (" + districtId + ", N'Alder Ridge High')");
        schoolBId = insert("INSERT INTO dbo.schools (district_id, name) VALUES (" + districtId + ", N'Birchwood Middle')");
        schoolYearId = insert("INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) "
                + "VALUES (N'2026-27', '2026-08-25', '2027-06-15', 1)");

        studentAId = insert("INSERT INTO dbo.students (school_id, sis_id, first_name, last_name, grade_level, status) "
                + "VALUES (" + schoolAId + ", N'A-1001', N'Maya', N'Quillfeather', N'11', N'active')");
        studentBId = insert("INSERT INTO dbo.students (school_id, sis_id, first_name, last_name, grade_level, status) "
                + "VALUES (" + schoolBId + ", N'B-2001', N'Tobias', N'Marrowby', N'07', N'active')");

        districtAdminId = insert("INSERT INTO dbo.users (email, display_name) VALUES (N'dadmin@v045.test', N'District Admin')");
        clerkAId = insert("INSERT INTO dbo.users (email, display_name) VALUES (N'clerk.a@v045.test', N'Clerk A')");
        counselorAId = insert("INSERT INTO dbo.users (email, display_name) VALUES (N'counselor.a@v045.test', N'Counselor A')");
        teacherAId = insert("INSERT INTO dbo.users (email, display_name) VALUES (N'teacher.a@v045.test', N'Teacher A')");

        assignRole(districtAdminId, "district_admin", null);
        assignRole(clerkAId, "attendance_clerk", schoolAId);
        assignRole(counselorAId, "counselor", schoolAId);
        assignRole(teacherAId, "teacher", schoolAId);

        try (Connection c = connect();
                Statement s = c.createStatement();
                ResultSet rs = s.executeQuery("SELECT id FROM dbo.attendance_codes WHERE code = N'A'")) {
            assertThat(rs.next()).isTrue();
            absentCodeId = rs.getLong(1);
        }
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
                        SELECT permission_key, default_role_keys, sort_order
                        FROM dbo.permissions
                        WHERE sort_order BETWEEN 2180 AND 2200
                        ORDER BY sort_order
                        """)) {
            while (rs.next()) {
                keys.add(rs.getString("permission_key") + "|" + rs.getString("default_role_keys")
                        + "|" + rs.getInt("sort_order"));
            }
        }
        assertThat(keys).containsExactly(
                "attendance.bulk_entry|district_admin,school_admin,attendance_clerk|2180",
                "attendance.truancy_manage|district_admin,school_admin,attendance_clerk,counselor|2190");

        assertThat(roleHasPermission("district_admin", "attendance.bulk_entry")).isTrue();
        assertThat(roleHasPermission("school_admin", "attendance.bulk_entry")).isTrue();
        assertThat(roleHasPermission("attendance_clerk", "attendance.bulk_entry")).isTrue();
        assertThat(roleHasPermission("counselor", "attendance.bulk_entry")).isFalse();
        assertThat(roleHasPermission("teacher", "attendance.bulk_entry")).isFalse();

        assertThat(roleHasPermission("district_admin", "attendance.truancy_manage")).isTrue();
        assertThat(roleHasPermission("school_admin", "attendance.truancy_manage")).isTrue();
        assertThat(roleHasPermission("attendance_clerk", "attendance.truancy_manage")).isTrue();
        assertThat(roleHasPermission("counselor", "attendance.truancy_manage")).isTrue();
        assertThat(roleHasPermission("teacher", "attendance.truancy_manage")).isFalse();
    }

    @Test
    void singletonTruancyPolicyIsSeededWithExpectedDefaultsAndEnforcesChecks() throws SQLException {
        try (Connection c = connect();
                Statement s = c.createStatement();
                ResultSet rs = s.executeQuery("""
                        SELECT id, tier1_unexcused_days, tier2_unexcused_days, tier3_unexcused_days,
                               chronic_absenteeism_pct, min_enrolled_days, notice_language_fallback
                        FROM dbo.attendance_truancy_policies
                        """)) {
            assertThat(rs.next()).isTrue();
            assertThat(rs.getInt("id")).isEqualTo(1);
            assertThat(rs.getBigDecimal("tier1_unexcused_days")).isEqualByComparingTo(new BigDecimal("3.00"));
            assertThat(rs.getBigDecimal("tier2_unexcused_days")).isEqualByComparingTo(new BigDecimal("5.00"));
            assertThat(rs.getBigDecimal("tier3_unexcused_days")).isEqualByComparingTo(new BigDecimal("10.00"));
            assertThat(rs.getBigDecimal("chronic_absenteeism_pct")).isEqualByComparingTo(new BigDecimal("10.00"));
            assertThat(rs.getInt("min_enrolled_days")).isEqualTo(10);
            assertThat(rs.getString("notice_language_fallback")).isEqualTo("en");
            assertThat(rs.next()).isFalse();
        }

        // Singleton check refuses id = 2
        SQLException secondRowErr = catchThrowableOfType(
                () -> execute("INSERT INTO dbo.attendance_truancy_policies (id) VALUES (2)"),
                SQLException.class);
        assertThat((Throwable) secondRowErr).isNotNull();

        // Tier ordering check refuses tier2 <= tier1
        SQLException tierOrderErr = catchThrowableOfType(
                () -> execute("UPDATE dbo.attendance_truancy_policies SET tier1_unexcused_days = 6.00, tier2_unexcused_days = 5.00 WHERE id = 1"),
                SQLException.class);
        assertThat((Throwable) tierOrderErr).isNotNull();
    }

    @Test
    void filteredUniqueIndexPreventsDuplicateUnresolvedTierNoticeAndAllowsReissueAfterResolution() throws SQLException {
        long notice1 = insert("""
                INSERT INTO dbo.attendance_truancy_notices
                    (student_id, school_id, school_year_id, tier, unexcused_days_snapshot,
                     absence_rate_pct_snapshot, enrolled_days_snapshot, status, language_code, created_by_user_id)
                VALUES (%d, %d, %d, N'tier_1', 3.00, 12.50, 24, N'issued', N'en', %d)
                """.formatted(studentAId, schoolAId, schoolYearId, clerkAId));

        SQLException dupErr = catchThrowableOfType(() -> insert("""
                INSERT INTO dbo.attendance_truancy_notices
                    (student_id, school_id, school_year_id, tier, unexcused_days_snapshot,
                     absence_rate_pct_snapshot, enrolled_days_snapshot, status, language_code, created_by_user_id)
                VALUES (%d, %d, %d, N'tier_1', 4.00, 14.00, 28, N'issued', N'en', %d)
                """.formatted(studentAId, schoolAId, schoolYearId, clerkAId)), SQLException.class);
        assertThat((Throwable) dupErr).isNotNull();

        // Resolving the first notice allows issuing a subsequent notice for the same tier in the same year.
        execute("UPDATE dbo.attendance_truancy_notices SET status = N'resolved', updated_by_user_id = " + clerkAId
                + " WHERE id = " + notice1);

        long notice2 = insert("""
                INSERT INTO dbo.attendance_truancy_notices
                    (student_id, school_id, school_year_id, tier, unexcused_days_snapshot,
                     absence_rate_pct_snapshot, enrolled_days_snapshot, status, language_code, created_by_user_id)
                VALUES (%d, %d, %d, N'tier_1', 4.00, 14.00, 28, N'issued', N'es', %d)
                """.formatted(studentAId, schoolAId, schoolYearId, clerkAId));
        assertThat(notice2).isGreaterThan(notice1);
    }

    @Test
    void auditTriggersLogRecordChangesWithActorContext() throws Exception {
        long batchId = new ActorContextConnection(dataSource()).callAs(clerkAId, conn -> {
            try (PreparedStatement ps = conn.prepareStatement("""
                    INSERT INTO dbo.attendance_bulk_batches
                        (school_id, target_kind, target_label, start_date, end_date, period_scope, period_codes_json,
                         attendance_code_id, attendance_code, lock_marks, overwrite_locked,
                         target_student_count, applied_count, skipped_locked_count, skipped_unscheduled_count,
                         comment, actor_user_id)
                    VALUES (?, N'bus_route', N'Route 14', '2026-10-05', '2026-10-05', N'full_day', N'[]',
                            ?, N'A', 1, 0, 12, 10, 2, 0, N'Bus delay test', ?)
                    """, Statement.RETURN_GENERATED_KEYS)) {
                ps.setLong(1, schoolAId);
                ps.setLong(2, absentCodeId);
                ps.setLong(3, clerkAId);
                ps.executeUpdate();
                try (ResultSet keys = ps.getGeneratedKeys()) {
                    assertThat(keys.next()).isTrue();
                    return keys.getLong(1);
                }
            }
        });

        new ActorContextConnection(dataSource()).runAs(districtAdminId, conn -> {
            try (PreparedStatement ps = conn.prepareStatement(
                    "UPDATE dbo.attendance_truancy_policies SET tier1_unexcused_days = 4.00, updated_by_user_id = ? WHERE id = 1")) {
                ps.setLong(1, districtAdminId);
                ps.executeUpdate();
            }
            try (PreparedStatement ps = conn.prepareStatement(
                    "UPDATE dbo.attendance_truancy_policies SET tier1_unexcused_days = 3.00, updated_by_user_id = ? WHERE id = 1")) {
                ps.setLong(1, districtAdminId);
                ps.executeUpdate();
            }
        });

        assertThat(auditColumns("attendance_bulk_batches", batchId, clerkAId))
                .contains("school_id", "target_kind", "attendance_code", "applied_count");
        assertThat(auditColumns("attendance_truancy_policies", 1L, districtAdminId))
                .contains("tier1_unexcused_days", "updated_by_user_id");
    }

    @Test
    void sisQueryIsDeniedBaseTablesAndScopedOnReportingAttendanceView() throws SQLException {
        insert("""
                INSERT INTO dbo.attendance_truancy_notices
                    (student_id, school_id, school_year_id, tier, unexcused_days_snapshot,
                     absence_rate_pct_snapshot, enrolled_days_snapshot, status, language_code, created_by_user_id)
                VALUES (%d, %d, %d, N'tier_2', 6.00, 18.00, 33, N'issued', N'en', %d)
                """.formatted(studentAId, schoolAId, schoolYearId, clerkAId));
        insert("""
                INSERT INTO dbo.attendance_truancy_notices
                    (student_id, school_id, school_year_id, tier, unexcused_days_snapshot,
                     absence_rate_pct_snapshot, enrolled_days_snapshot, status, language_code, created_by_user_id)
                VALUES (%d, %d, %d, N'tier_2', 7.00, 21.00, 33, N'issued', N'en', %d)
                """.formatted(studentBId, schoolBId, schoolYearId, districtAdminId));

        for (String table : List.of(
                "dbo.attendance_bulk_batches",
                "dbo.attendance_truancy_policies",
                "dbo.attendance_truancy_notices")) {
            SisQueryException denied = catchThrowableOfType(
                    () -> RUNNER.queryAsUser(district(), districtAdminId, "SELECT TOP 1 * FROM " + table, TIMEOUT),
                    SisQueryException.class);
            assertThat(denied).isNotNull();
            assertThat(denied.getCause()).isInstanceOf(SQLException.class);
            assertThat(((SQLException) denied.getCause()).getErrorCode()).isEqualTo(PERMISSION_DENIED);
        }

        // District admin sees both schools.
        SisQueryResult adminRes = RUNNER.queryAsUser(
                district(), districtAdminId,
                "SELECT school_id, school_name, tier, status, notice_count FROM reporting_attendance.truancy_summary_v",
                TIMEOUT);
        assertThat(adminRes.rows()).extracting(r -> ((Number) r.get("school_id")).longValue())
                .contains(schoolAId, schoolBId);

        // School A clerk sees ONLY School A rows.
        SisQueryResult clerkARes = RUNNER.queryAsUser(
                district(), clerkAId,
                "SELECT school_id, tier, notice_count FROM reporting_attendance.truancy_summary_v",
                TIMEOUT);
        assertThat(clerkARes.rows()).isNotEmpty();
        assertThat(clerkARes.rows()).extracting(r -> ((Number) r.get("school_id")).longValue())
                .containsOnly(schoolAId);

        // School A counselor holds attendance.truancy_manage -> sees School A aggregate summary.
        SisQueryResult counselorRes = RUNNER.queryAsUser(
                district(), counselorAId,
                "SELECT school_id, tier, notice_count FROM reporting_attendance.truancy_summary_v",
                TIMEOUT);
        assertThat(counselorRes.rows()).isNotEmpty();
        assertThat(counselorRes.rows()).extracting(r -> ((Number) r.get("school_id")).longValue())
                .containsOnly(schoolAId);

        // Classroom teacher lacks truancy/bulk/desk_school_wide -> fail-closed 0 rows.
        SisQueryResult teacherRes = RUNNER.queryAsUser(
                district(), teacherAId,
                "SELECT school_id, tier, notice_count FROM reporting_attendance.truancy_summary_v",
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
                        OBJECT_ID(N'dbo.attendance_bulk_batches'),
                        OBJECT_ID(N'dbo.attendance_truancy_policies'),
                        OBJECT_ID(N'dbo.attendance_truancy_notices')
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
                        OBJECT_ID(N'dbo.attendance_bulk_batches'),
                        OBJECT_ID(N'dbo.attendance_truancy_policies'),
                        OBJECT_ID(N'dbo.attendance_truancy_notices')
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
                "att-v045", "Attendance V045 District", Set.of("att-v045.test"),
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
