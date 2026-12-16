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
 * Live SQL Server verification for
 * {@code V073__dyslexia_rbg3_dual_enrollment_and_cte_segments.sql}:
 * <ul>
 *   <li>PA 146/147 dyslexia screener, dyslexia risk flag, and JSON subskill columns on {@code dbo.student_assessments};</li>
 *   <li>RBG3 collaborative sign-off dates and structured literacy focus on {@code dbo.mtss_intervention_plans};</li>
 *   <li>Dual Enrollment {@code credit_designation} CHECK, {@code cte_segments_completed} 0..12 CHECK,
 *       EMC exemption, and tuition cents columns on {@code dbo.student_cte_dual_enrollments};</li>
 *   <li>Updated {@code dbo.record_changes} audit triggers on all three tables via {@link ActorContextConnection};</li>
 *   <li>Explicit {@code sis_query} SQL error {@code 229} denials on all modified base tables.</li>
 * </ul>
 */
class DyslexiaAndCteMigrationTest {

    private static final int PERMISSION_DENIED = 229;
    private static final Duration TIMEOUT = Duration.ofSeconds(30);

    private static final HydrogenMigrator MIGRATOR = new HydrogenMigrator();
    private static final SisQueryRunner RUNNER = new SisQueryRunner();

    private static String db;
    private static long districtId;
    private static long schoolId;
    private static long schoolYearId;
    private static long studentId;
    private static long adminUserId;

    @BeforeAll
    static void migrateAndSeed() throws SQLException {
        db = SharedSqlServer.createDatabase("dyslexia_cte_v073");
        MIGRATOR.migrateDistrict(district(), dataSource());

        districtId = insert(
                "INSERT INTO dbo.districts (slug, name) VALUES (N'v073-dist', N'V073 Compliance District')");
        schoolId = insert(
                "INSERT INTO dbo.schools (district_id, name, state_school_code) VALUES ("
                        + districtId + ", N'Birchwood Academy', N'07301')");
        schoolYearId = insert(
                "INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) "
                        + "VALUES (N'2026-27', '2026-08-25', '2027-06-15', 1)");
        studentId = insert(
                "INSERT INTO dbo.students (school_id, sis_id, first_name, last_name, grade_level, status) "
                        + "VALUES (" + schoolId + ", N'V73-1001', N'Amira', N'Hassan', N'03', N'active')");
        adminUserId = insert(
                "INSERT INTO dbo.users (email, display_name) VALUES (N'admin@v073.test', N'District Admin')");
        assignRole(adminUserId, "district_admin", null);
    }

    @AfterAll
    static void tearDown() {
        SharedSqlServer.dropDatabaseQuietly(db);
    }

    @Test
    void v073ColumnsExistWithExactNumericTypesAndZeroDeleteCascade() throws SQLException {
        assertThat(columnNames("dbo.student_assessments"))
                .contains("is_mde_approved_dyslexia_screener", "dyslexia_risk_flagged", "subskill_scores_json");
        assertThat(columnNames("dbo.mtss_intervention_plans"))
                .contains("irip_teacher_signed_on", "irip_principal_signed_on",
                        "irip_parent_signed_on", "structured_literacy_focus");
        assertThat(columnNames("dbo.student_cte_dual_enrollments"))
                .contains("credit_designation", "cte_segments_completed",
                        "early_middle_college_exempt", "tuition_billed_cents", "tuition_cap_cents");

        try (Connection c = connect(); Statement s = c.createStatement()) {
            try (ResultSet rs = s.executeQuery("""
                    SELECT COUNT(*)
                    FROM sys.columns col
                    JOIN sys.types t ON t.user_type_id = col.user_type_id
                    WHERE col.object_id IN (
                        OBJECT_ID(N'dbo.student_assessments'),
                        OBJECT_ID(N'dbo.mtss_intervention_plans'),
                        OBJECT_ID(N'dbo.student_cte_dual_enrollments')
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
                        OBJECT_ID(N'dbo.student_assessments'),
                        OBJECT_ID(N'dbo.mtss_intervention_plans'),
                        OBJECT_ID(N'dbo.student_cte_dual_enrollments')
                    )
                      AND delete_referential_action <> 0
                    """)) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getInt(1)).isZero();
            }
        }
    }

    @Test
    void checkConstraintsEnforceCreditDesignationCteSegmentsAndSubskillJson() throws SQLException {
        // Invalid credit_designation rejected.
        SQLException badDesignation = catchThrowableOfType(() -> insert("""
                INSERT INTO dbo.student_cte_dual_enrollments
                    (student_id, school_id, school_year_id, program_type, credit_designation)
                VALUES (%d, %d, %d, N'dual_enrollment', N'transfer_only')
                """.formatted(studentId, schoolId, schoolYearId)), SQLException.class);
        assertThat((Throwable) badDesignation).isNotNull();

        // cte_segments_completed > 12 rejected.
        SQLException badSegmentsHigh = catchThrowableOfType(() -> insert("""
                INSERT INTO dbo.student_cte_dual_enrollments
                    (student_id, school_id, school_year_id, program_type, cte_segments_completed)
                VALUES (%d, %d, %d, N'cte', 13)
                """.formatted(studentId, schoolId, schoolYearId)), SQLException.class);
        assertThat((Throwable) badSegmentsHigh).isNotNull();

        // Negative tuition rejected.
        SQLException badTuition = catchThrowableOfType(() -> insert("""
                INSERT INTO dbo.student_cte_dual_enrollments
                    (student_id, school_id, school_year_id, program_type, tuition_billed_cents)
                VALUES (%d, %d, %d, N'dual_enrollment', -100)
                """.formatted(studentId, schoolId, schoolYearId)), SQLException.class);
        assertThat((Throwable) badTuition).isNotNull();

        // Valid values accepted for college_only / high_school_only / both and 0..12 segments.
        long validDualId = insert("""
                INSERT INTO dbo.student_cte_dual_enrollments
                    (student_id, school_id, school_year_id, program_type, credit_designation,
                     cte_segments_completed, early_middle_college_exempt, tuition_billed_cents, tuition_cap_cents)
                VALUES (%d, %d, %d, N'dual_enrollment', N'college_only', 0, 1, 45000, 72500)
                """.formatted(studentId, schoolId, schoolYearId));
        assertThat(validDualId).isPositive();

        long validCteId = insert("""
                INSERT INTO dbo.student_cte_dual_enrollments
                    (student_id, school_id, school_year_id, program_type, credit_designation, cte_segments_completed)
                VALUES (%d, %d, %d, N'cte', N'high_school_only', 12)
                """.formatted(studentId, schoolId, schoolYearId));
        assertThat(validCteId).isPositive();

        // Malformed JSON in subskill_scores_json rejected.
        SQLException badJson = catchThrowableOfType(() -> insert("""
                INSERT INTO dbo.student_assessments
                    (student_id, school_id, school_year_id, assessment_family, subject_area,
                     administration_window, administered_on, grade_tested, proficiency_level,
                     is_mde_approved_dyslexia_screener, dyslexia_risk_flagged, subskill_scores_json)
                VALUES (%d, %d, %d, N'dibels', N'Reading', N'fall', '2026-09-10', N'03',
                        N'not_proficient', 1, 1, N'{not valid json')
                """.formatted(studentId, schoolId, schoolYearId)), SQLException.class);
        assertThat((Throwable) badJson).isNotNull();
    }

    @Test
    void auditTriggersCaptureNewColumnsWithActorContext() throws Exception {
        long assessmentId = new ActorContextConnection(dataSource()).callAs(adminUserId, conn -> {
            try (PreparedStatement ps = conn.prepareStatement("""
                    INSERT INTO dbo.student_assessments
                        (student_id, school_id, school_year_id, assessment_family, subject_area,
                         administration_window, administered_on, grade_tested, proficiency_level,
                         rbg3_flagged, is_mde_approved_dyslexia_screener, dyslexia_risk_flagged,
                         subskill_scores_json, created_by_user_id)
                    VALUES (?, ?, ?, N'dibels', N'Reading', N'fall', '2026-09-12', N'03',
                            N'not_proficient', 1, 1, 1, N'{"phonemic_awareness":14,"decoding":18}', ?)
                    """, Statement.RETURN_GENERATED_KEYS)) {
                ps.setLong(1, studentId);
                ps.setLong(2, schoolId);
                ps.setLong(3, schoolYearId);
                ps.setLong(4, adminUserId);
                ps.executeUpdate();
                try (ResultSet keys = ps.getGeneratedKeys()) {
                    assertThat(keys.next()).isTrue();
                    return keys.getLong(1);
                }
            }
        });

        List<String> assessmentAuditCols = auditedColumns("student_assessments", assessmentId, adminUserId);
        assertThat(assessmentAuditCols).contains(
                "is_mde_approved_dyslexia_screener",
                "dyslexia_risk_flagged",
                "subskill_scores_json");

        long cteId = new ActorContextConnection(dataSource()).callAs(adminUserId, conn -> {
            try (PreparedStatement ps = conn.prepareStatement("""
                    INSERT INTO dbo.student_cte_dual_enrollments
                        (student_id, school_id, school_year_id, program_type, cte_status,
                         credit_designation, cte_segments_completed, early_middle_college_exempt,
                         tuition_billed_cents, tuition_cap_cents, created_by_user_id)
                    VALUES (?, ?, ?, N'cte', N'concentrator', N'both', 6, 0, 12000, 65000, ?)
                    """, Statement.RETURN_GENERATED_KEYS)) {
                ps.setLong(1, studentId);
                ps.setLong(2, schoolId);
                ps.setLong(3, schoolYearId);
                ps.setLong(4, adminUserId);
                ps.executeUpdate();
                try (ResultSet keys = ps.getGeneratedKeys()) {
                    assertThat(keys.next()).isTrue();
                    return keys.getLong(1);
                }
            }
        });

        List<String> cteAuditCols = auditedColumns("student_cte_dual_enrollments", cteId, adminUserId);
        assertThat(cteAuditCols).contains(
                "credit_designation",
                "cte_segments_completed",
                "early_middle_college_exempt",
                "tuition_billed_cents",
                "tuition_cap_cents");

        long iripId = new ActorContextConnection(dataSource()).callAs(adminUserId, conn -> {
            try (PreparedStatement ps = conn.prepareStatement("""
                    INSERT INTO dbo.mtss_intervention_plans
                        (student_id, school_id, school_year_id, tier, domain, status,
                         goal_statement, strategy_summary, metric_name, metric_unit,
                         starts_on, irip_teacher_signed_on, irip_principal_signed_on,
                         irip_parent_signed_on, structured_literacy_focus, lead_user_id)
                    VALUES (?, ?, ?, N'tier_2', N'reading_irip', N'active',
                            N'Build decoding fluency', N'Explicit phonics intervention',
                            N'DIBELS ORF', N'WCPM', '2026-09-15',
                            '2026-09-16', '2026-09-17', '2026-09-18',
                            N'Phonemic awareness and orthographic mapping', ?)
                    """, Statement.RETURN_GENERATED_KEYS)) {
                ps.setLong(1, studentId);
                ps.setLong(2, schoolId);
                ps.setLong(3, schoolYearId);
                ps.setLong(4, adminUserId);
                ps.executeUpdate();
                try (ResultSet keys = ps.getGeneratedKeys()) {
                    assertThat(keys.next()).isTrue();
                    return keys.getLong(1);
                }
            }
        });

        List<String> iripAuditCols = auditedColumns("mtss_intervention_plans", iripId, adminUserId);
        assertThat(iripAuditCols).contains(
                "irip_teacher_signed_on",
                "irip_principal_signed_on",
                "irip_parent_signed_on",
                "structured_literacy_focus");
    }

    @Test
    void sisQueryIsDeniedDirectAccessOnAllV073Tables() {
        for (String table : List.of(
                "dbo.student_assessments",
                "dbo.mtss_intervention_plans",
                "dbo.student_cte_dual_enrollments",
                "dbo.integration_activity_logs")) {
            SisQueryException denied = catchThrowableOfType(
                    () -> RUNNER.queryAsUser(district(), adminUserId, "SELECT TOP 1 * FROM " + table, TIMEOUT),
                    SisQueryException.class);
            assertThat(denied).as("sis_query denied on %s", table).isNotNull();
            assertThat(denied.getCause()).isInstanceOf(SQLException.class);
            assertThat(((SQLException) denied.getCause()).getErrorCode()).isEqualTo(PERMISSION_DENIED);
        }
    }

    // ---- Helpers ---------------------------------------------------------------------------------------

    private static List<String> columnNames(String tableName) throws SQLException {
        List<String> cols = new ArrayList<>();
        try (Connection c = connect();
                PreparedStatement ps = c.prepareStatement(
                        "SELECT name FROM sys.columns WHERE object_id = OBJECT_ID(?)")) {
            ps.setString(1, tableName);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    cols.add(rs.getString(1));
                }
            }
        }
        return cols;
    }

    private static List<String> auditedColumns(String tableName, long recordId, long actorId) throws SQLException {
        List<String> cols = new ArrayList<>();
        try (Connection c = connect();
                PreparedStatement ps = c.prepareStatement("""
                        SELECT column_name
                        FROM dbo.record_changes
                        WHERE table_name = ?
                          AND record_id = ?
                          AND actor_user_id = ?
                        """)) {
            ps.setString(1, tableName);
            ps.setLong(2, recordId);
            ps.setLong(3, actorId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    cols.add(rs.getString(1));
                }
            }
        }
        return cols;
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
        try (Connection c = connect();
                Statement s = c.createStatement()) {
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
                "v073-dist",
                "V073 Compliance District",
                Set.of("v073.test"),
                SharedSqlServer.jdbcUrl(db),
                null,
                SharedSqlServer.username(),
                SharedSqlServer.password(),
                null,
                null,
                TenantDescriptor.STATUS_ACTIVE);
    }
}
