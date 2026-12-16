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
import java.time.LocalDate;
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
 * Live SQL Server verification for {@code V065__count_day_45_day_proration_and_calendar_floors.sql}:
 * <ul>
 *   <li>Expanded columns on {@code dbo.count_day_audits} ({@code forty_five_day_deadline},
 *       {@code statutory_date_verified}, {@code alternate_date_reason});</li>
 *   <li>Expanded columns and 45-day status CHECK values ({@code pending_45_day_return},
 *       {@code suspended_45_day_returned}) plus 4-decimal {@code claimed_fte} on
 *       {@code dbo.count_day_student_determinations};</li>
 *   <li>{@code dbo.count_day_student_section_determinations} unique, FK, CHECK, exact numeric, zero-cascade,
 *       and set-based {@code dbo.record_changes} trigger verification;</li>
 *   <li>Explicit {@code sis_query} denial (SQL Server error {@code 229}) on base tables.</li>
 * </ul>
 */
class CountDayComplianceMigrationTest {

    private static final int PERMISSION_DENIED = 229;
    private static final Duration TIMEOUT = Duration.ofSeconds(30);
    private static final HydrogenMigrator MIGRATOR = new HydrogenMigrator();
    private static final SisQueryRunner RUNNER = new SisQueryRunner();

    private static String db;
    private static long schoolId;
    private static long schoolYearId;
    private static long studentAId;
    private static long studentBId;
    private static long sectionAId;
    private static long sectionBId;
    private static long auditorUserId;

    @BeforeAll
    static void migrateAndSeed() throws SQLException {
        db = SharedSqlServer.createDatabase("count_day_v065");
        MIGRATOR.migrateDistrict(district(), dataSource());

        long districtId = insert("INSERT INTO dbo.districts (slug, name) VALUES (N'cd-v065', N'Count Day V065 District')");
        schoolId = insert("INSERT INTO dbo.schools (district_id, name) VALUES (" + districtId + ", N'Riverbend High')");
        schoolYearId = insert("INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) "
                + "VALUES (N'2026-27', '2026-08-25', '2027-06-15', 1)");
        long courseAId = insert("INSERT INTO dbo.courses (district_id, school_id, course_code, title) "
                + "VALUES (" + districtId + ", " + schoolId + ", N'MTH101', N'Algebra I')");
        long courseBId = insert("INSERT INTO dbo.courses (district_id, school_id, course_code, title) "
                + "VALUES (" + districtId + ", " + schoolId + ", N'ENG101', N'English I')");
        sectionAId = insert("INSERT INTO dbo.sections (school_year_id, school_id, course_id, section_number, takes_attendance, active) "
                + "VALUES (" + schoolYearId + ", " + schoolId + ", " + courseAId + ", N'01', 1, 1)");
        sectionBId = insert("INSERT INTO dbo.sections (school_year_id, school_id, course_id, section_number, takes_attendance, active) "
                + "VALUES (" + schoolYearId + ", " + schoolId + ", " + courseBId + ", N'02', 1, 1)");
        studentAId = insert("INSERT INTO dbo.students (school_id, sis_id, first_name, last_name, grade_level, status) "
                + "VALUES (" + schoolId + ", N'V65-1001', N'Nora', N'Patel', N'10', N'active')");
        studentBId = insert("INSERT INTO dbo.students (school_id, sis_id, first_name, last_name, grade_level, status) "
                + "VALUES (" + schoolId + ", N'V65-1002', N'Owen', N'Kim', N'10', N'active')");
        auditorUserId = insert("INSERT INTO dbo.users (email, display_name) VALUES (N'auditor@v065.test', N'Auditor V065')");
        assignRole(auditorUserId, "pupil_accountant", null);
    }

    @AfterAll
    static void tearDown() {
        SharedSqlServer.dropDatabaseQuietly(db);
    }

    @Test
    void countDayAuditAndDeterminationColumnsFortyFiveDayStatusesAndSectionDeterminationsWork() throws Exception {
        long auditId = new ActorContextConnection(dataSource()).callAs(auditorUserId, conn -> {
            try (PreparedStatement ps = conn.prepareStatement("""
                    INSERT INTO dbo.count_day_audits
                        (school_year_id, cycle_kind, count_date, forty_five_day_deadline,
                         statutory_date_verified, alternate_date_reason, status, created_by_user_id)
                    VALUES (?, N'fall_october', '2026-10-07', '2026-11-21', 1, NULL, N'open', ?)
                    """, Statement.RETURN_GENERATED_KEYS)) {
                ps.setLong(1, schoolYearId);
                ps.setLong(2, auditorUserId);
                ps.executeUpdate();
                try (ResultSet keys = ps.getGeneratedKeys()) {
                    assertThat(keys.next()).isTrue();
                    return keys.getLong(1);
                }
            }
        });

        try (Connection c = connect();
                PreparedStatement ps = c.prepareStatement(
                        "SELECT forty_five_day_deadline, statutory_date_verified, alternate_date_reason FROM dbo.count_day_audits WHERE id = ?")) {
            ps.setLong(1, auditId);
            try (ResultSet rs = ps.executeQuery()) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getDate("forty_five_day_deadline").toLocalDate()).isEqualTo(LocalDate.of(2026, 11, 21));
                assertThat(rs.getBoolean("statutory_date_verified")).isTrue();
                assertThat(rs.getString("alternate_date_reason")).isNull();
            }
        }

        // Verify 45-day statuses and 4-decimal prorated FTE persist accurately.
        long detPending45 = new ActorContextConnection(dataSource()).callAs(auditorUserId, conn -> {
            try (PreparedStatement ps = conn.prepareStatement("""
                    INSERT INTO dbo.count_day_student_determinations
                        (audit_id, student_id, school_id, grade_level, claimed_fte, audit_status,
                         count_day_code, prior_attendance_verified, prorated_sections_eligible, prorated_sections_total,
                         updated_by_user_id)
                    VALUES (?, ?, ?, N'10', 0.0000, N'pending_45_day_return', N'OSS', 1, 0, 6, ?)
                    """, Statement.RETURN_GENERATED_KEYS)) {
                ps.setLong(1, auditId);
                ps.setLong(2, studentAId);
                ps.setLong(3, schoolId);
                ps.setLong(4, auditorUserId);
                ps.executeUpdate();
                try (ResultSet keys = ps.getGeneratedKeys()) {
                    assertThat(keys.next()).isTrue();
                    return keys.getLong(1);
                }
            }
        });

        long detReturned45 = new ActorContextConnection(dataSource()).callAs(auditorUserId, conn -> {
            try (PreparedStatement ps = conn.prepareStatement("""
                    INSERT INTO dbo.count_day_student_determinations
                        (audit_id, student_id, school_id, grade_level, claimed_fte, audit_status,
                         count_day_code, prior_attendance_verified, prorated_sections_eligible, prorated_sections_total,
                         updated_by_user_id)
                    VALUES (?, ?, ?, N'10', 0.1667, N'suspended_45_day_returned', N'OSS', 1, 1, 6, ?)
                    """, Statement.RETURN_GENERATED_KEYS)) {
                ps.setLong(1, auditId);
                ps.setLong(2, studentBId);
                ps.setLong(3, schoolId);
                ps.setLong(4, auditorUserId);
                ps.executeUpdate();
                try (ResultSet keys = ps.getGeneratedKeys()) {
                    assertThat(keys.next()).isTrue();
                    return keys.getLong(1);
                }
            }
        });

        try (Connection c = connect();
                PreparedStatement ps = c.prepareStatement(
                        "SELECT claimed_fte, prior_attendance_verified, prorated_sections_eligible, prorated_sections_total "
                                + "FROM dbo.count_day_student_determinations WHERE id = ?")) {
            ps.setLong(1, detReturned45);
            try (ResultSet rs = ps.executeQuery()) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getBigDecimal("claimed_fte")).isEqualByComparingTo(new BigDecimal("0.1667"));
                assertThat(rs.getBoolean("prior_attendance_verified")).isTrue();
                assertThat(rs.getInt("prorated_sections_eligible")).isEqualTo(1);
                assertThat(rs.getInt("prorated_sections_total")).isEqualTo(6);
            }
        }

        // Invalid status is rejected by ck_cdsd_audit_status.
        SQLException badStatus = catchThrowableOfType(() -> insert("""
                INSERT INTO dbo.count_day_student_determinations
                    (audit_id, student_id, school_id, grade_level, claimed_fte, audit_status)
                VALUES (%d, %d, %d, N'10', 1.0000, N'not_a_real_status')
                """.formatted(auditId, studentAId, schoolId)), SQLException.class);
        assertThat((Throwable) badStatus).isNotNull();

        // Insert section determination and verify unique constraint, FK, CHECK, and trigger.
        long secDetId = new ActorContextConnection(dataSource()).callAs(auditorUserId, conn -> {
            try (PreparedStatement ps = conn.prepareStatement("""
                    INSERT INTO dbo.count_day_student_section_determinations
                        (audit_id, student_id, section_id, section_fte, eligible, reason_code, twi_weeks_completed)
                    VALUES (?, ?, ?, 0.1667, 1, N'present_on_count_day', 4)
                    """, Statement.RETURN_GENERATED_KEYS)) {
                ps.setLong(1, auditId);
                ps.setLong(2, studentBId);
                ps.setLong(3, sectionAId);
                ps.executeUpdate();
                try (ResultSet keys = ps.getGeneratedKeys()) {
                    assertThat(keys.next()).isTrue();
                    return keys.getLong(1);
                }
            }
        });
        assertThat(secDetId).isPositive();

        // Duplicate (audit_id, student_id, section_id) rejected.
        SQLException dupSec = catchThrowableOfType(() -> insert("""
                INSERT INTO dbo.count_day_student_section_determinations
                    (audit_id, student_id, section_id, section_fte, eligible, reason_code, twi_weeks_completed)
                VALUES (%d, %d, %d, 0.1667, 1, N'present_on_count_day', 0)
                """.formatted(auditId, studentBId, sectionAId)), SQLException.class);
        assertThat((Throwable) dupSec).isNotNull();

        // Invalid section FK rejected.
        SQLException badFk = catchThrowableOfType(() -> insert("""
                INSERT INTO dbo.count_day_student_section_determinations
                    (audit_id, student_id, section_id, section_fte, eligible, reason_code, twi_weeks_completed)
                VALUES (%d, %d, 999999999, 0.1667, 1, N'present_on_count_day', 0)
                """.formatted(auditId, studentBId)), SQLException.class);
        assertThat((Throwable) badFk).isNotNull();

        // Out-of-range twi_weeks_completed > 4 rejected.
        SQLException badTwi = catchThrowableOfType(() -> insert("""
                INSERT INTO dbo.count_day_student_section_determinations
                    (audit_id, student_id, section_id, section_fte, eligible, reason_code, twi_weeks_completed)
                VALUES (%d, %d, %d, 0.1667, 1, N'present_on_count_day', 5)
                """.formatted(auditId, studentBId, sectionBId)), SQLException.class);
        assertThat((Throwable) badTwi).isNotNull();

        // Verify triggers captured the new V065 columns in dbo.record_changes.
        assertThat(auditColumns("count_day_audits", auditId, auditorUserId))
                .contains("forty_five_day_deadline", "statutory_date_verified");
        assertThat(auditColumns("count_day_student_determinations", detPending45, auditorUserId))
                .contains("prior_attendance_verified", "prorated_sections_eligible", "prorated_sections_total");
        assertThat(auditColumns("count_day_student_section_determinations", secDetId, auditorUserId))
                .contains("section_id", "section_fte", "eligible", "reason_code", "twi_weeks_completed");
    }

    @Test
    void sisQueryIsDeniedBaseTablesAndSchemaEnforcesExactNumericsAndZeroCascade() throws SQLException {
        for (String table : List.of(
                "dbo.count_day_audits",
                "dbo.count_day_student_determinations",
                "dbo.count_day_student_section_determinations")) {
            SisQueryException denied = catchThrowableOfType(
                    () -> RUNNER.queryAsUser(district(), auditorUserId, "SELECT TOP 1 * FROM " + table, TIMEOUT),
                    SisQueryException.class);
            assertThat(denied).as("sis_query must be denied on " + table).isNotNull();
            assertThat(denied.getCause()).isInstanceOf(SQLException.class);
            assertThat(((SQLException) denied.getCause()).getErrorCode()).isEqualTo(PERMISSION_DENIED);
        }

        try (Connection c = connect(); Statement s = c.createStatement()) {
            try (ResultSet rs = s.executeQuery("""
                    SELECT COUNT(*)
                    FROM sys.columns col
                    JOIN sys.types t ON t.user_type_id = col.user_type_id
                    WHERE col.object_id IN (
                        OBJECT_ID(N'dbo.count_day_audits'),
                        OBJECT_ID(N'dbo.count_day_student_determinations'),
                        OBJECT_ID(N'dbo.count_day_student_section_determinations')
                    )
                      AND t.name IN (N'float', N'real')
                    """)) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getInt(1)).isZero();
            }
            try (ResultSet rs = s.executeQuery("""
                    SELECT COUNT(*)
                    FROM sys.foreign_keys
                    WHERE parent_object_id = OBJECT_ID(N'dbo.count_day_student_section_determinations')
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

    private static void assignRole(long userId, String roleKey, Long schoolIdVal) throws SQLException {
        try (Connection c = connect();
                PreparedStatement ps = c.prepareStatement("""
                        INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id, active)
                        SELECT ?, id, ?, 1 FROM dbo.roles WHERE role_key = ?
                        """)) {
            ps.setLong(1, userId);
            if (schoolIdVal == null) {
                ps.setNull(2, java.sql.Types.BIGINT);
            } else {
                ps.setLong(2, schoolIdVal);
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
                "cd-v065", "Count Day V065 District", Set.of("cd-v065.test"),
                SharedSqlServer.jdbcUrl(db), null,
                SharedSqlServer.username(), SharedSqlServer.password(),
                null, null, TenantDescriptor.STATUS_ACTIVE);
    }

    private static Connection connect() throws SQLException {
        return DriverManager.getConnection(
                SharedSqlServer.jdbcUrl(db), SharedSqlServer.username(), SharedSqlServer.password());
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
