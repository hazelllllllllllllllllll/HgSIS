package org.hydrogen.db.migration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import java.nio.charset.StandardCharsets;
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
 * Live SQL Server verification for {@code V046__gradebook_power_tools_and_seating.sql}:
 * dual permission sync ({@code sort_order} 2230-2240), exact numeric columns and {@code ON DELETE NO ACTION} FKs,
 * CHECK constraints (including 2 MiB attachment cap and {@code file_kind} allowlist), explicit {@code DENY} to
 * {@code sis_query} on all 4 tables, and set-based {@code dbo.record_changes} triggers (verifying binary
 * {@code content_bytes} is never written to {@code dbo.record_changes}).
 */
class GradebookPowerToolsSeatingMigrationTest {

    private static final int PERMISSION_DENIED = 229;
    private static final Duration TIMEOUT = Duration.ofSeconds(30);
    private static final String SAMPLE_SHA256 =
            "a1b2c3d4e5f60718293a4b5c6d7e8f90a1b2c3d4e5f60718293a4b5c6d7e8f90";

    private static final HydrogenMigrator MIGRATOR = new HydrogenMigrator();
    private static final SisQueryRunner RUNNER = new SisQueryRunner();

    private static String db;
    private static long teacherId;
    private static long adminId;
    private static long sectionId;
    private static long assignmentId;
    private static long studentId;

    @BeforeAll
    static void migrateAndSeed() throws SQLException {
        db = SharedSqlServer.createDatabase("gb_seating_v046");
        MIGRATOR.migrateDistrict(district(), dataSource());

        long districtId = insert("INSERT INTO dbo.districts (slug, name) VALUES (N'gb-v046', N'Wave 2C Test District')");
        long schoolId = insert("INSERT INTO dbo.schools (district_id, name) VALUES (" + districtId + ", N'Oakridge High')");
        long yearId = insert("INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) "
                + "VALUES (N'2026-27', '2026-08-25', '2027-06-12', 1)");
        long termId = insert("INSERT INTO dbo.terms (school_year_id, name, starts_on, ends_on, code, is_current) "
                + "VALUES (" + yearId + ", N'Semester 1', '2026-09-01', '2027-01-20', N'S1', 1)");
        long periodId = insert("INSERT INTO dbo.grading_periods (school_year_id, term_id, code, name, starts_on, ends_on) "
                + "VALUES (" + yearId + ", " + termId + ", N'Q1', N'Quarter 1', '2026-09-01', '2026-11-06')");
        long courseId = insert("INSERT INTO dbo.courses (district_id, school_id, course_code, title, credits) "
                + "VALUES (" + districtId + ", " + schoolId + ", N'ENG101', N'English 9', 1.00)");
        sectionId = insert("INSERT INTO dbo.sections (school_year_id, term_id, school_id, course_id, section_number, active) "
                + "VALUES (" + yearId + ", " + termId + ", " + schoolId + ", " + courseId + ", N'01', 1)");
        assignmentId = insert("INSERT INTO dbo.assignments (section_id, grading_period_id, title, points_possible) "
                + "VALUES (" + sectionId + ", " + periodId + ", N'Unit 1 Essay', 100.00)");

        teacherId = insert("INSERT INTO dbo.users (email, display_name) VALUES (N'teacher@v046.test', N'Ms. Teacher')");
        adminId = insert("INSERT INTO dbo.users (email, display_name) VALUES (N'admin@v046.test', N'District Admin')");
        assignRole(teacherId, "teacher", schoolId);
        assignRole(adminId, "district_admin", null);

        studentId = insert("INSERT INTO dbo.students (school_id, sis_id, first_name, last_name, grade_level, status) "
                + "VALUES (" + schoolId + ", N'S-4601', N'Maya', N'Quillfeather', N'09', N'active')");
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
                        WHERE sort_order BETWEEN 2230 AND 2250
                        ORDER BY sort_order
                        """)) {
            while (rs.next()) {
                keys.add(rs.getString("permission_key") + "|" + rs.getString("area") + "|"
                        + rs.getString("default_role_keys") + "|" + rs.getInt("sort_order"));
            }
        }
        assertThat(keys).containsExactly(
                "gradebook.power_tools|Classes|teacher,school_admin,district_admin|2230",
                "attendance.seating_charts|Attendance|teacher,school_admin,district_admin|2240");

        for (String role : List.of("teacher", "school_admin", "district_admin")) {
            assertThat(roleHasPermission(role, "gradebook.power_tools")).as(role + " power_tools").isTrue();
            assertThat(roleHasPermission(role, "attendance.seating_charts")).as(role + " seating_charts").isTrue();
        }
        assertThat(roleHasPermission("attendance_clerk", "gradebook.power_tools")).isFalse();
        assertThat(roleHasPermission("attendance_clerk", "attendance.seating_charts")).isFalse();
        assertThat(roleHasPermission("counselor", "gradebook.power_tools")).isFalse();
    }

    @Test
    void schemaUsesExactNumericTypesAndNoDeleteCascade() throws SQLException {
        String tables = """
                OBJECT_ID(N'dbo.section_seating_charts'),
                OBJECT_ID(N'dbo.section_seat_assignments'),
                OBJECT_ID(N'dbo.section_late_policies'),
                OBJECT_ID(N'dbo.assignment_attachments')
                """;
        try (Connection c = connect(); Statement s = c.createStatement()) {
            try (ResultSet rs = s.executeQuery("""
                    SELECT COUNT(*)
                    FROM sys.columns col
                    JOIN sys.types t ON t.user_type_id = col.user_type_id
                    WHERE col.object_id IN (""" + tables + ") AND t.name IN (N'float', N'real')")) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getInt(1)).isZero();
            }
            try (ResultSet rs = s.executeQuery("""
                    SELECT COUNT(*)
                    FROM sys.foreign_keys
                    WHERE parent_object_id IN (""" + tables + ") AND delete_referential_action <> 0")) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getInt(1)).isZero();
            }
        }
    }

    @Test
    void checkConstraintsEnforceGridBoundsLatePolicyRangesAndAttachmentLimits() throws SQLException {
        // Grid rows out of range (1..12)
        assertThatThrownBy(() -> execute(
                "INSERT INTO dbo.section_seating_charts (section_id, rows_count, cols_count) VALUES ("
                        + sectionId + ", 13, 6)"))
                .isInstanceOf(SQLException.class);

        // Late policy penalty > 100
        assertThatThrownBy(() -> execute(
                "INSERT INTO dbo.section_late_policies (section_id, enabled, penalty_pct_per_day) VALUES ("
                        + sectionId + ", 1, 105.00)"))
                .isInstanceOf(SQLException.class);

        // Disallowed file_kind (svg) rejected
        assertThatThrownBy(() -> {
            try (Connection c = connect();
                    PreparedStatement ps = c.prepareStatement("""
                            INSERT INTO dbo.assignment_attachments
                                (assignment_id, file_name, file_kind, content_type, byte_size,
                                 sha256_hex, storage_key, content_bytes, uploaded_by_user_id)
                            VALUES (?, N'bad.svg', N'svg', N'image/svg+xml', 5, ?, N'key-bad-svg', ?, ?)
                            """)) {
                ps.setLong(1, assignmentId);
                ps.setString(2, SAMPLE_SHA256);
                ps.setBytes(3, "<svg>".getBytes(StandardCharsets.UTF_8));
                ps.setLong(4, teacherId);
                ps.executeUpdate();
            }
        }).isInstanceOf(SQLException.class);

        // Oversized attachment (> 2,097,152 bytes) rejected by ck_aa_size
        byte[] tooBig = new byte[2_097_153];
        assertThatThrownBy(() -> {
            try (Connection c = connect();
                    PreparedStatement ps = c.prepareStatement("""
                            INSERT INTO dbo.assignment_attachments
                                (assignment_id, file_name, file_kind, content_type, byte_size,
                                 sha256_hex, storage_key, content_bytes, uploaded_by_user_id)
                            VALUES (?, N'huge.pdf', N'pdf', N'application/pdf', ?, ?, N'key-too-big', ?, ?)
                            """)) {
                ps.setLong(1, assignmentId);
                ps.setLong(2, tooBig.length);
                ps.setString(3, SAMPLE_SHA256);
                ps.setBytes(4, tooBig);
                ps.setLong(5, teacherId);
                ps.executeUpdate();
            }
        }).isInstanceOf(SQLException.class);
    }

    @Test
    void auditTriggersRecordChangesAndStrictlyExcludeBinaryContentBytes() throws Exception {
        byte[] pdfBytes = "%PDF-1.4\nBINARY-PAYLOAD-SECRET-MARKER-998877\n".getBytes(StandardCharsets.UTF_8);

        long[] ids = new ActorContextConnection(dataSource()).callAs(teacherId, conn -> {
            long chartId;
            try (PreparedStatement ps = conn.prepareStatement("""
                    INSERT INTO dbo.section_seating_charts (section_id, rows_count, cols_count, layout_label, updated_by_user_id)
                    VALUES (?, 5, 6, N'Room 204', ?)
                    """, Statement.RETURN_GENERATED_KEYS)) {
                ps.setLong(1, sectionId);
                ps.setLong(2, teacherId);
                ps.executeUpdate();
                try (ResultSet keys = ps.getGeneratedKeys()) {
                    assertThat(keys.next()).isTrue();
                    chartId = keys.getLong(1);
                }
            }

            long seatId;
            try (PreparedStatement ps = conn.prepareStatement("""
                    INSERT INTO dbo.section_seat_assignments (chart_id, student_id, seat_row, seat_col)
                    VALUES (?, ?, 1, 2)
                    """, Statement.RETURN_GENERATED_KEYS)) {
                ps.setLong(1, chartId);
                ps.setLong(2, studentId);
                ps.executeUpdate();
                try (ResultSet keys = ps.getGeneratedKeys()) {
                    assertThat(keys.next()).isTrue();
                    seatId = keys.getLong(1);
                }
            }

            try (PreparedStatement ps = conn.prepareStatement("""
                    INSERT INTO dbo.section_late_policies
                        (section_id, enabled, penalty_pct_per_day, max_penalty_pct, grace_days, missing_floor_pct, updated_by_user_id)
                    VALUES (?, 1, 10.00, 50.00, 1, 40.00, ?)
                    """)) {
                ps.setLong(1, sectionId);
                ps.setLong(2, teacherId);
                ps.executeUpdate();
            }

            long attachmentId;
            try (PreparedStatement ps = conn.prepareStatement("""
                    INSERT INTO dbo.assignment_attachments
                        (assignment_id, file_name, file_kind, content_type, byte_size,
                         sha256_hex, storage_key, content_bytes, visible_to_portal, uploaded_by_user_id)
                    VALUES (?, N'rubric.pdf', N'pdf', N'application/pdf', ?, ?, N'key-v046-1', ?, 1, ?)
                    """, Statement.RETURN_GENERATED_KEYS)) {
                ps.setLong(1, assignmentId);
                ps.setLong(2, pdfBytes.length);
                ps.setString(3, SAMPLE_SHA256);
                ps.setBytes(4, pdfBytes);
                ps.setLong(5, teacherId);
                ps.executeUpdate();
                try (ResultSet keys = ps.getGeneratedKeys()) {
                    assertThat(keys.next()).isTrue();
                    attachmentId = keys.getLong(1);
                }
            }
            return new long[] {chartId, seatId, attachmentId};
        });

        assertThat(auditColumns("section_seating_charts", ids[0])).contains("rows_count", "cols_count", "layout_label");
        assertThat(auditColumns("section_seat_assignments", ids[1])).contains("student_id", "seat_row", "seat_col");
        assertThat(auditColumns("section_late_policies", sectionId))
                .contains("enabled", "penalty_pct_per_day", "max_penalty_pct", "grace_days", "missing_floor_pct");

        List<String> attCols = new ArrayList<>();
        try (Connection c = connect();
                PreparedStatement ps = c.prepareStatement("""
                        SELECT column_name, new_value, actor_user_id
                        FROM dbo.record_changes
                        WHERE table_name = N'assignment_attachments' AND record_id = ?
                        """)) {
            ps.setLong(1, ids[2]);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    attCols.add(rs.getString("column_name"));
                    assertThat(rs.getLong("actor_user_id")).isEqualTo(teacherId);
                    assertThat(rs.getString("new_value")).doesNotContain("BINARY-PAYLOAD-SECRET-MARKER");
                }
            }
        }
        assertThat(attCols).contains("file_name", "file_kind", "byte_size", "sha256_hex", "visible_to_portal");
        assertThat(attCols).doesNotContain("content_bytes");
    }

    @Test
    void sisQueryIsDeniedAllFourNewTables() {
        for (String table : List.of(
                "dbo.section_seating_charts",
                "dbo.section_seat_assignments",
                "dbo.section_late_policies",
                "dbo.assignment_attachments")) {
            SisQueryException denied = catchThrowableOfType(
                    () -> RUNNER.queryAsUser(district(), adminId, "SELECT TOP 1 * FROM " + table, TIMEOUT),
                    SisQueryException.class);
            assertThat(denied).as("sis_query denied on " + table).isNotNull();
            assertThat(denied.getCause()).isInstanceOf(SQLException.class);
            assertThat(((SQLException) denied.getCause()).getErrorCode()).isEqualTo(PERMISSION_DENIED);
        }
    }

    private static List<String> auditColumns(String tableName, long recordId) throws SQLException {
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
                    cols.add(rs.getString("column_name"));
                    assertThat(rs.getLong("actor_user_id")).isEqualTo(teacherId);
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
                "gb-v046", "Wave 2C Test District", Set.of("gb-v046.test"),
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
