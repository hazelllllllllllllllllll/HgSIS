package org.hydrogen.db.migration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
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
import org.hydrogen.db.query.SisQueryRunner;
import org.hydrogen.db.query.SisQueryRunner.SisQueryException;
import org.hydrogen.db.test.SharedSqlServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

/**
 * Live SQL Server verification for {@code V064__cepi_msds_tsdl_rep_cteis_schema.sql}:
 * <ul>
 *   <li>{@code dbo.enrollments} carries {@code resident_lea_number} and {@code residency_code}
 *       defaulting to {@code N'14'} (Michigan CEPI Resident);</li>
 *   <li>{@code dbo.cepi_collection_runs} accepts {@code rep_fall}, {@code rep_eoy}, and {@code cteis}
 *       alongside all existing collection types and rejects unknown values;</li>
 *   <li>{@code dbo.cepi_section_25e_claims} carries {@code first_day_in_attendance}, exact numeric
 *       {@code fall_claimed_fte DECIMAL(5,4)}, and {@code submitted_within_30_days} audited into
 *       {@code dbo.record_changes};</li>
 *   <li>{@code sis_query} is explicitly denied (SQL error 229) on {@code dbo.enrollments},
 *       {@code dbo.cepi_collection_runs}, and {@code dbo.cepi_section_25e_claims}.</li>
 * </ul>
 */
class CepiComplianceMigrationTest {

    private static final int PERMISSION_DENIED = 229;
    private static final Duration TIMEOUT = Duration.ofSeconds(30);
    private static final HydrogenMigrator MIGRATOR = new HydrogenMigrator();
    private static final SisQueryRunner RUNNER = new SisQueryRunner();

    private static String db;
    private static DriverManagerDataSource ds;
    private static long schoolId;
    private static long schoolYearId;
    private static long adminId;
    private static long studentId;

    @BeforeAll
    static void migrateAndSeed() throws SQLException {
        db = SharedSqlServer.createDatabase("cepi_compliance_v064");
        ds = new DriverManagerDataSource(
                SharedSqlServer.jdbcUrl(db), SharedSqlServer.username(), SharedSqlServer.password());
        MIGRATOR.migrateDistrict(district(), ds);

        long districtId = insert(
                "INSERT INTO dbo.districts (slug, name, state_district_code) "
                        + "VALUES (N'cepi-v064', N'Washtenaw Consolidated Schools', N'81010')");
        schoolId = insert(
                "INSERT INTO dbo.schools (district_id, name, state_school_code) "
                        + "VALUES (" + districtId + ", N'Pioneer Secondary School', N'03105')");
        schoolYearId = insert(
                "INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) "
                        + "VALUES (N'2025-26', '2025-09-02', '2026-06-12', 1)");

        adminId = insert(
                "INSERT INTO dbo.users (email, display_name, status) "
                        + "VALUES (N'admin@cepi-v064.test', N'Taylor DistrictAdmin', N'active')");
        try (Connection conn = ds.getConnection();
                PreparedStatement ps = conn.prepareStatement("""
                        INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id, active)
                        SELECT ?, id, NULL, 1 FROM dbo.roles WHERE role_key = N'district_admin'
                        """)) {
            ps.setLong(1, adminId);
            ps.executeUpdate();
        }

        studentId = insert(
                "INSERT INTO dbo.students (school_id, sis_id, state_student_id, uic, first_name, last_name, "
                        + "birth_date, gender, grade_level, status) "
                        + "VALUES (" + schoolId + ", N'V064-STU-1', N'2049581726', N'2049581726', N'Jordan', N'Hayes', "
                        + "'2010-03-21', N'F', N'10', N'active')");
    }

    @AfterAll
    static void tearDown() {
        SharedSqlServer.dropDatabaseQuietly(db);
    }

    @Test
    void enrollmentsDefaultResidencyCodeTo14AndPersistResidentLeaNumber() throws SQLException {
        long enrollmentId = insert("""
                INSERT INTO dbo.enrollments
                    (student_id, school_id, school_year_id, start_date, grade_level, is_primary, enrollment_role, fte, resident_lea_number)
                VALUES (%d, %d, %d, '2025-09-02', N'10', 1, N'home', 1.00, N'81010')
                """.formatted(studentId, schoolId, schoolYearId));

        try (Connection conn = ds.getConnection();
                PreparedStatement ps = conn.prepareStatement(
                        "SELECT resident_lea_number, residency_code FROM dbo.enrollments WHERE id = ?")) {
            ps.setLong(1, enrollmentId);
            try (ResultSet rs = ps.executeQuery()) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getString("resident_lea_number")).isEqualTo("81010");
                assertThat(rs.getString("residency_code")).isEqualTo("14");
            }
        }
    }

    @Test
    void collectionRunsAllowRepFallRepEoyAndCteisAndRejectUnknown() throws SQLException {
        for (String collectionType : List.of(
                "fall_general", "spring_general", "eoy_general", "srm", "tsdl",
                "early_childhood", "rep", "rep_fall", "rep_eoy", "cteis")) {
            long runId = insert("""
                    INSERT INTO dbo.cepi_collection_runs
                        (school_year_id, collection_type, status, district_eem_code, generated_by_user_id)
                    VALUES (%d, N'%s', N'draft', N'81010', %d)
                    """.formatted(schoolYearId, collectionType, adminId));
            assertThat(runId).isPositive();
        }

        assertThatThrownBy(() -> execute("""
                INSERT INTO dbo.cepi_collection_runs
                    (school_year_id, collection_type, status, district_eem_code, generated_by_user_id)
                VALUES (%d, N'invalid_cepi_type', N'draft', N'81010', %d)
                """.formatted(schoolYearId, adminId)))
                .isInstanceOf(SQLException.class);
    }

    @Test
    void section25eColumnsUseExactNumericsAndAuditTriggerCapturesAllThreeNewColumns() throws SQLException {
        // Verify fall_claimed_fte is exact DECIMAL(5,4) and zero float/real columns exist.
        try (Connection conn = ds.getConnection();
                PreparedStatement ps = conn.prepareStatement("""
                        SELECT c.name, t.name AS type_name, c.precision, c.scale
                        FROM sys.columns AS c
                        JOIN sys.types AS t ON t.user_type_id = c.user_type_id
                        WHERE c.object_id = OBJECT_ID(N'dbo.cepi_section_25e_claims')
                          AND c.name IN (N'first_day_in_attendance', N'fall_claimed_fte', N'submitted_within_30_days')
                        ORDER BY c.name
                        """);
                ResultSet rs = ps.executeQuery()) {
            List<String> cols = new ArrayList<>();
            while (rs.next()) {
                cols.add(rs.getString("name") + ":" + rs.getString("type_name")
                        + "(" + rs.getInt("precision") + "," + rs.getInt("scale") + ")");
            }
            assertThat(cols).containsExactly(
                    "fall_claimed_fte:decimal(5,4)",
                    "first_day_in_attendance:date(10,0)",
                    "submitted_within_30_days:bit(1,0)");
        }

        ActorContextConnection audited = new ActorContextConnection(ds);
        long claimId = audited.callAs(adminId, conn -> {
            try (PreparedStatement ps = conn.prepareStatement("""
                    INSERT INTO dbo.cepi_section_25e_claims
                        (school_year_id, student_id, prior_district_code, prior_district_name,
                         enrollment_date, first_day_in_attendance, claimed_fte, fall_claimed_fte,
                         submitted_within_30_days, created_by_user_id)
                    VALUES (?, ?, N'82015', N'Prior Public Schools', '2025-11-03', '2025-11-04',
                            0.75, 0.8750, 0, ?)
                    """, Statement.RETURN_GENERATED_KEYS)) {
                ps.setLong(1, schoolYearId);
                ps.setLong(2, studentId);
                ps.setLong(3, adminId);
                ps.executeUpdate();
                try (ResultSet keys = ps.getGeneratedKeys()) {
                    assertThat(keys.next()).isTrue();
                    return keys.getLong(1);
                }
            }
        });

        try (Connection conn = ds.getConnection()) {
            try (PreparedStatement ps = conn.prepareStatement("""
                    SELECT first_day_in_attendance, fall_claimed_fte, submitted_within_30_days
                    FROM dbo.cepi_section_25e_claims
                    WHERE id = ?
                    """)) {
                ps.setLong(1, claimId);
                try (ResultSet rs = ps.executeQuery()) {
                    assertThat(rs.next()).isTrue();
                    assertThat(rs.getDate("first_day_in_attendance").toLocalDate().toString()).isEqualTo("2025-11-04");
                    assertThat(rs.getBigDecimal("fall_claimed_fte")).isEqualByComparingTo(new BigDecimal("0.8750"));
                    assertThat(rs.getBoolean("submitted_within_30_days")).isFalse();
                }
            }

            try (PreparedStatement ps = conn.prepareStatement("""
                    SELECT column_name
                    FROM dbo.record_changes
                    WHERE table_name = N'cepi_section_25e_claims'
                      AND record_id = ?
                      AND actor_user_id = ?
                    """)) {
                ps.setLong(1, claimId);
                ps.setLong(2, adminId);
                List<String> auditedCols = new ArrayList<>();
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        auditedCols.add(rs.getString("column_name"));
                    }
                }
                assertThat(auditedCols).contains(
                        "first_day_in_attendance",
                        "fall_claimed_fte",
                        "submitted_within_30_days");
            }
        }
    }

    @Test
    void sisQueryIsDeniedOnEnrollmentsRunsAndSection25eClaims() {
        TenantDescriptor tenant = district();
        for (String table : List.of(
                "dbo.enrollments",
                "dbo.cepi_collection_runs",
                "dbo.cepi_section_25e_claims")) {
            SisQueryException denied = catchThrowableOfType(
                    () -> RUNNER.queryAsUser(tenant, adminId, "SELECT TOP (1) * FROM " + table, TIMEOUT),
                    SisQueryException.class);
            assertThat(denied).as("sis_query denied on " + table).isNotNull();
            assertThat(sqlErrorCode(denied)).as("SQL error 229 on " + table).isEqualTo(PERMISSION_DENIED);
        }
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

    private static long insert(String sql) throws SQLException {
        try (Connection conn = DriverManager.getConnection(
                SharedSqlServer.jdbcUrl(db), SharedSqlServer.username(), SharedSqlServer.password());
                PreparedStatement ps = conn.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS)) {
            ps.executeUpdate();
            try (ResultSet keys = ps.getGeneratedKeys()) {
                assertThat(keys.next()).isTrue();
                return keys.getLong(1);
            }
        }
    }

    private static void execute(String sql) throws SQLException {
        try (Connection conn = DriverManager.getConnection(
                SharedSqlServer.jdbcUrl(db), SharedSqlServer.username(), SharedSqlServer.password());
                Statement st = conn.createStatement()) {
            st.execute(sql);
        }
    }

    private static TenantDescriptor district() {
        return new TenantDescriptor(
                "cepi-v064",
                "Washtenaw Consolidated Schools",
                Set.of("cepi-v064.test"),
                SharedSqlServer.jdbcUrl(db),
                null,
                SharedSqlServer.username(),
                SharedSqlServer.password(),
                null,
                null,
                TenantDescriptor.STATUS_ACTIVE);
    }
}
