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
 * Live SQL Server verification for {@code V069__mmc_personal_finance_el_wida_and_mckinney_vento_disputes.sql}:
 * <ul>
 *   <li>Permission dual-sync ({@code sort_order} 2680–2690) with {@code stability.disputes_manage}
 *       restricted strictly to {@code student_stability_liaison} (NEVER {@code district_admin} or {@code registrar});</li>
 *   <li>MMC Personal Finance CHECK constraint expansion on {@code dbo.student_edp_planned_courses} &amp;
 *       {@code dbo.student_personal_curriculum_overrides}, {@code mmc_sub_requirement} on {@code dbo.courses}
 *       &amp; {@code dbo.transcript_entries}, and seeded {@code dbo.district_graduation_requirements};</li>
 *   <li>EL {@code wida_screener} &amp; {@code wida_alt_access} CHECK expansion on {@code dbo.student_assessments},
 *       longitudinal {@code dbo.student_el_wida_history}, {@code dbo.el_flep_monitoring_reviews}, and
 *       2-question HLS / immediate-enrollment / nullable {@code birth_date} on {@code dbo.pre_enrollment_packets};</li>
 *   <li>Tier-3B sealed {@code dbo.student_stability_disputes} and {@code dbo.student_stability_bids}
 *       with SHA-256-only {@code dbo.record_changes} audit triggers;</li>
 *   <li>Exact numeric types only, zero {@code ON DELETE CASCADE}, and {@code sis_query} SQL error {@code 229}
 *       denials on all 6 new base tables.</li>
 * </ul>
 */
class CurriculumAndStabilityMigrationTest {

    private static final int PERMISSION_DENIED = 229;
    private static final Duration TIMEOUT = Duration.ofSeconds(30);

    private static final HydrogenMigrator MIGRATOR = new HydrogenMigrator();
    private static final SisQueryRunner RUNNER = new SisQueryRunner();

    private static final List<String> NEW_BASE_TABLES = List.of(
            "dbo.district_graduation_requirements",
            "dbo.student_el_wida_history",
            "dbo.el_flep_monitoring_reviews",
            "dbo.stability_intake_referrals",
            "dbo.student_stability_disputes",
            "dbo.student_stability_bids");

    private static String db;
    private static long districtId;
    private static long schoolId;
    private static long schoolYearId;
    private static long adminUserId;
    private static long liaisonUserId;
    private static long studentId;
    private static long stabilityCaseId;

    @BeforeAll
    static void migrateAndSeed() throws SQLException {
        db = SharedSqlServer.createDatabase("curr_stab_v069");
        MIGRATOR.migrateDistrict(district(), dataSource());

        districtId = insert("INSERT INTO dbo.districts (slug, name) VALUES (N'v069-dist', N'V069 Compliance District')");
        schoolId = insert("INSERT INTO dbo.schools (district_id, name, state_school_code) VALUES ("
                + districtId + ", N'Cedar High School', N'06901')");
        schoolYearId = insert("INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) "
                + "VALUES (N'2026-27', '2026-08-25', '2027-06-15', 1)");

        adminUserId = createUser("admin@v069.test", "Jordan DistrictAdmin");
        liaisonUserId = createUser("liaison@v069.test", "Taylor StabilityLiaison");
        assignRole(adminUserId, "district_admin", null);
        assignRole(liaisonUserId, "student_stability_liaison", null);

        studentId = insert("""
                INSERT INTO dbo.students
                    (school_id, sis_id, state_student_id, uic, first_name, last_name, birth_date, grade_level, graduation_cohort_year, status)
                VALUES (%d, N'V69-1001', N'9690001001', N'9690001001', N'Amina', N'Farah', '2010-05-11', N'11', 2028, N'active')
                """.formatted(schoolId));
        execute("""
                INSERT INTO dbo.enrollments
                    (student_id, school_id, school_year_id, grade_level, start_date, status, is_primary)
                VALUES (%d, %d, %d, N'11', '2026-08-25', N'active', 1)
                """.formatted(studentId, schoolId, schoolYearId));

        stabilityCaseId = insert("""
                INSERT INTO dbo.student_stability_cases
                    (student_id, school_year_id, program_type, status, identified_on, school_of_origin_id, liaison_user_id)
                VALUES (%d, %d, N'mckinney_vento', N'active', '2026-09-01', %d, %d)
                """.formatted(studentId, schoolYearId, schoolId, liaisonUserId));
    }

    @AfterAll
    static void tearDown() {
        SharedSqlServer.dropDatabaseQuietly(db);
    }

    @Test
    void permissionsAreDualSyncedAndDisputesManageIsStrictlyStabilityLiaisonOnly() throws SQLException {
        List<String> rows = new ArrayList<>();
        try (Connection c = connect();
                Statement s = c.createStatement();
                ResultSet rs = s.executeQuery("""
                        SELECT permission_key, area, default_role_keys, sort_order
                        FROM dbo.permissions
                        WHERE sort_order BETWEEN 2680 AND 2690
                        ORDER BY sort_order
                        """)) {
            while (rs.next()) {
                rows.add(rs.getString("permission_key") + "|" + rs.getString("area")
                        + "|" + rs.getString("default_role_keys") + "|" + rs.getInt("sort_order"));
            }
        }
        assertThat(rows).containsExactly(
                "stability.disputes_manage|support|student_stability_liaison|2680",
                "academics.mmc_requirements_manage|grading|district_admin,school_admin,counselor|2690");

        assertThat(roleHasPermission("student_stability_liaison", "stability.disputes_manage")).isTrue();
        assertThat(roleHasPermission("district_admin", "stability.disputes_manage")).isFalse();
        assertThat(roleHasPermission("registrar", "stability.disputes_manage")).isFalse();
        assertThat(roleHasPermission("school_admin", "stability.disputes_manage")).isFalse();
        assertThat(roleHasPermission("teacher", "stability.disputes_manage")).isFalse();

        assertThat(roleHasPermission("district_admin", "academics.mmc_requirements_manage")).isTrue();
        assertThat(roleHasPermission("school_admin", "academics.mmc_requirements_manage")).isTrue();
        assertThat(roleHasPermission("counselor", "academics.mmc_requirements_manage")).isTrue();
        assertThat(roleHasPermission("teacher", "academics.mmc_requirements_manage")).isFalse();
    }

    @Test
    void personalFinanceChecksSubRequirementsAndDistrictGraduationRequirementsSeed() throws SQLException {
        // Seeded cohort_year_from = 2028 with 0.50 credits and substitution_area = math.
        try (Connection c = connect();
                Statement s = c.createStatement();
                ResultSet rs = s.executeQuery("""
                        SELECT cohort_year_from, personal_finance_credits, substitution_area
                        FROM dbo.district_graduation_requirements
                        WHERE cohort_year_from = 2028
                        """)) {
            assertThat(rs.next()).isTrue();
            assertThat(rs.getInt("cohort_year_from")).isEqualTo(2028);
            assertThat(rs.getBigDecimal("personal_finance_credits")).isEqualByComparingTo("0.50");
            assertThat(rs.getString("substitution_area")).isEqualTo("math");
        }

        // Expanded V030 CHECK constraints accept N'personal_finance'.
        long edpId = insert("""
                INSERT INTO dbo.student_edps (student_id, school_id, school_year_id, status)
                VALUES (%d, %d, %d, N'in_progress')
                """.formatted(studentId, schoolId, schoolYearId));
        long plannedId = insert("""
                INSERT INTO dbo.student_edp_planned_courses
                    (edp_id, student_id, target_grade_level, course_title, mmc_requirement_area, planned_credits)
                VALUES (%d, %d, N'11', N'Personal Finance', N'personal_finance', 0.50)
                """.formatted(edpId, studentId));
        assertThat(plannedId).isPositive();

        long pcId = insert("""
                INSERT INTO dbo.student_personal_curriculum_overrides
                    (student_id, school_id, mmc_requirement_area, required_credits, modification_basis,
                     parent_requested_on, rationale, active)
                VALUES (%d, %d, N'personal_finance', 0.50, N'iep_modification', '2026-09-10', N'IEP aligned', 0)
                """.formatted(studentId, schoolId));
        assertThat(pcId).isPositive();

        // dbo.courses & dbo.transcript_entries accept valid mmc_sub_requirement values and reject invalid ones.
        long courseId = insert("""
                INSERT INTO dbo.courses
                    (district_id, school_id, course_code, title, credits, mmc_requirement_area, mmc_sub_requirement)
                VALUES (%d, %d, N'FIN-280', N'Personal Finance', 0.50, N'personal_finance', N'personal_finance')
                """.formatted(districtId, schoolId));
        assertThat(courseId).isPositive();

        assertThatThrownBy(() -> execute("""
                INSERT INTO dbo.courses
                    (district_id, school_id, course_code, title, credits, mmc_sub_requirement)
                VALUES (%d, %d, N'BAD-SUB', N'Bad Sub', 1.00, N'not_a_sub_req')
                """.formatted(districtId, schoolId))).isInstanceOf(SQLException.class);

        long teId = insert("""
                INSERT INTO dbo.transcript_entries
                    (student_id, school_year_id, school_id, course_code, course_title, subject_area,
                     mmc_sub_requirement, grade_level, term_label, letter_grade, credits_attempted, credits_earned)
                VALUES (%d, %d, %d, N'MTH-101', N'Algebra 1', N'math', N'algebra_1', N'09', N'S1', N'A', 1.00, 1.00)
                """.formatted(studentId, schoolYearId, schoolId));
        assertThat(teId).isPositive();
    }

    @Test
    void elWidaScreenerAltAccessHistoryFlepReviewsAndNullableDobPreEnrollmentWork() throws SQLException {
        long screenerAssessment = insert("""
                INSERT INTO dbo.student_assessments
                    (student_id, school_id, school_year_id, assessment_family, subject_area,
                     administration_window, administered_on, grade_tested, scale_score, proficiency_level)
                VALUES (%d, %d, %d, N'wida_screener', N'ELD', N'fall', '2026-09-05', N'11', 3.40, N'partially_proficient')
                """.formatted(studentId, schoolId, schoolYearId));
        assertThat(screenerAssessment).isPositive();

        long altAssessment = insert("""
                INSERT INTO dbo.student_assessments
                    (student_id, school_id, school_year_id, assessment_family, subject_area,
                     administration_window, administered_on, grade_tested, scale_score, proficiency_level)
                VALUES (%d, %d, %d, N'wida_alt_access', N'ELD', N'spring', '2027-02-15', N'11', 5.00, N'proficient')
                """.formatted(studentId, schoolId, schoolYearId));
        assertThat(altAssessment).isPositive();

        long histId = insert("""
                INSERT INTO dbo.student_el_wida_history
                    (student_id, assessment_kind, administered_on, composite_score, listening_score)
                VALUES (%d, N'wida_screener', '2026-09-05', 3.40, 3.80)
                """.formatted(studentId));
        assertThat(histId).isPositive();

        long reviewId = insert("""
                INSERT INTO dbo.el_flep_monitoring_reviews
                    (student_id, monitoring_year, reviewed_on, academic_status, reviewer_user_id, notes)
                VALUES (%d, 1, '2027-01-15', N'on_track', %d, N'Passing all core classes')
                """.formatted(studentId, adminUserId));
        assertThat(reviewId).isPositive();

        // Duplicate (student_id, monitoring_year) rejected by unique constraint.
        assertThatThrownBy(() -> execute("""
                INSERT INTO dbo.el_flep_monitoring_reviews
                    (student_id, monitoring_year, reviewed_on, academic_status)
                VALUES (%d, 1, '2027-01-20', N'needs_support')
                """.formatted(studentId))).isInstanceOf(SQLException.class);

        // Immediate-enrollment packet allows NULL birth_date and stores 2-question HLS columns.
        long packetId = insert("""
                INSERT INTO dbo.pre_enrollment_packets
                    (packet_number, school_id, school_year_id, status, student_first_name, student_last_name,
                     birth_date, grade_level, requested_entry_date, created_by_user_id,
                     hls_primary_language, hls_home_language, immediate_enrollment_pathway, unaccompanied_youth_self_enroll)
                VALUES (N'REG-2026-MV001', %d, %d, N'submitted', N'Samir', N'Nasser',
                        NULL, N'10', '2026-09-02', %d, N'Arabic', N'Arabic', 1, 1)
                """.formatted(schoolId, schoolYearId, adminUserId));
        assertThat(packetId).isPositive();
    }

    @Test
    void sealedDisputesAndBidsUseSha256OnlyAuditTriggersAndDenySisQuery() throws Exception {
        byte[] disputeCipher = "SEALED_DISPUTE_RATIONALE_BLOB_SECRET".getBytes(StandardCharsets.UTF_8);
        long disputeId = new ActorContextConnection(dataSource()).callAs(liaisonUserId, conn -> {
            try (PreparedStatement ps = conn.prepareStatement("""
                    INSERT INTO dbo.student_stability_disputes
                        (stability_case_id, student_id, opened_on, dispute_stage,
                         pending_enrollment_enforced, pending_transport_enforced,
                         rationale_ciphertext, key_version, created_by_user_id)
                    VALUES (?, ?, '2026-09-12', N'district_review', 1, 1, ?, 1, ?)
                    """, Statement.RETURN_GENERATED_KEYS)) {
                ps.setLong(1, stabilityCaseId);
                ps.setLong(2, studentId);
                ps.setBytes(3, disputeCipher);
                ps.setLong(4, liaisonUserId);
                ps.executeUpdate();
                try (ResultSet keys = ps.getGeneratedKeys()) {
                    assertThat(keys.next()).isTrue();
                    return keys.getLong(1);
                }
            }
        });
        assertSha256OnlyAudit("student_stability_disputes", disputeId, liaisonUserId,
                "rationale_ciphertext_sha256", "SEALED_DISPUTE_RATIONALE_BLOB_SECRET");

        byte[] bidCipher = "SEALED_BID_FACTORS_BLOB_SECRET".getBytes(StandardCharsets.UTF_8);
        long bidId = new ActorContextConnection(dataSource()).callAs(liaisonUserId, conn -> {
            try (PreparedStatement ps = conn.prepareStatement("""
                    INSERT INTO dbo.student_stability_bids
                        (stability_case_id, student_id, determined_on, cost_excluded_attested,
                         mdhhs_poc_name, factors_ciphertext, key_version, created_by_user_id)
                    VALUES (?, ?, '2026-09-12', 1, N'M. Alvarez', ?, 1, ?)
                    """, Statement.RETURN_GENERATED_KEYS)) {
                ps.setLong(1, stabilityCaseId);
                ps.setLong(2, studentId);
                ps.setBytes(3, bidCipher);
                ps.setLong(4, liaisonUserId);
                ps.executeUpdate();
                try (ResultSet keys = ps.getGeneratedKeys()) {
                    assertThat(keys.next()).isTrue();
                    return keys.getLong(1);
                }
            }
        });
        assertSha256OnlyAudit("student_stability_bids", bidId, liaisonUserId,
                "factors_ciphertext_sha256", "SEALED_BID_FACTORS_BLOB_SECRET");

        // All 6 new base tables deny sis_query (SQL error 229).
        for (String table : NEW_BASE_TABLES) {
            SisQueryException ex = catchThrowableOfType(
                    () -> RUNNER.queryAsUser(district(), liaisonUserId, "SELECT TOP (1) * FROM " + table, TIMEOUT),
                    SisQueryException.class);
            assertThat(ex).as("sis_query denied on " + table).isNotNull();
            assertThat(ex.getCause()).isInstanceOf(SQLException.class);
            assertThat(((SQLException) ex.getCause()).getErrorCode()).isEqualTo(PERMISSION_DENIED);
        }

        // Zero ON DELETE CASCADE and zero FLOAT/REAL on any new V069 table.
        try (Connection c = connect(); Statement s = c.createStatement()) {
            try (ResultSet rs = s.executeQuery("""
                    SELECT COUNT(*)
                    FROM sys.foreign_keys
                    WHERE parent_object_id IN (
                        OBJECT_ID(N'dbo.district_graduation_requirements'),
                        OBJECT_ID(N'dbo.student_el_wida_history'),
                        OBJECT_ID(N'dbo.el_flep_monitoring_reviews'),
                        OBJECT_ID(N'dbo.stability_intake_referrals'),
                        OBJECT_ID(N'dbo.student_stability_disputes'),
                        OBJECT_ID(N'dbo.student_stability_bids')
                    )
                      AND delete_referential_action <> 0
                    """)) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getInt(1)).isZero();
            }

            try (ResultSet rs = s.executeQuery("""
                    SELECT COUNT(*)
                    FROM sys.columns col
                    JOIN sys.types typ ON typ.user_type_id = col.user_type_id
                    WHERE col.object_id IN (
                        OBJECT_ID(N'dbo.district_graduation_requirements'),
                        OBJECT_ID(N'dbo.student_el_wida_history'),
                        OBJECT_ID(N'dbo.el_flep_monitoring_reviews'),
                        OBJECT_ID(N'dbo.stability_intake_referrals'),
                        OBJECT_ID(N'dbo.student_stability_disputes'),
                        OBJECT_ID(N'dbo.student_stability_bids')
                    )
                      AND typ.name IN (N'float', N'real')
                    """)) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getInt(1)).isZero();
            }
        }
    }

    private static void assertSha256OnlyAudit(
            String tableName, long recordId, long expectedActor,
            String shaColumnName, String forbiddenSubstring) throws SQLException {
        boolean sawSha = false;
        try (Connection c = connect();
                PreparedStatement ps = c.prepareStatement("""
                        SELECT column_name, old_value, new_value
                        FROM dbo.record_changes
                        WHERE table_name = ? AND record_id = ? AND actor_user_id = ?
                        """)) {
            ps.setString(1, tableName);
            ps.setLong(2, recordId);
            ps.setLong(3, expectedActor);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String col = rs.getString("column_name");
                    String oldVal = rs.getString("old_value");
                    String newVal = rs.getString("new_value");
                    if (oldVal != null) {
                        assertThat(oldVal).doesNotContain(forbiddenSubstring);
                    }
                    if (newVal != null) {
                        assertThat(newVal).doesNotContain(forbiddenSubstring);
                    }
                    if (shaColumnName.equals(col)) {
                        sawSha = true;
                        assertThat(newVal).matches("^[0-9A-F]{64}$");
                    }
                }
            }
        }
        assertThat(sawSha).as("SHA-256 digest audited for " + tableName).isTrue();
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

    private static long createUser(String email, String displayName) throws SQLException {
        return insert("INSERT INTO dbo.users (email, display_name, status) VALUES (N'"
                + email + "', N'" + displayName + "', N'active')");
    }

    private static void assignRole(long userId, String roleKey, Long assignedSchoolId) throws SQLException {
        try (Connection c = connect();
                PreparedStatement ps = c.prepareStatement("""
                        INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id, active)
                        SELECT ?, id, ?, 1 FROM dbo.roles WHERE role_key COLLATE DATABASE_DEFAULT = ?
                        """)) {
            ps.setLong(1, userId);
            if (assignedSchoolId == null) {
                ps.setNull(2, java.sql.Types.BIGINT);
            } else {
                ps.setLong(2, assignedSchoolId);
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
                "v069-dist", "V069 Compliance District", Set.of("v069-dist.test"),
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
