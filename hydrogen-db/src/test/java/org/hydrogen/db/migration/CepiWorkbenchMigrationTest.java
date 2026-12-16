package org.hydrogen.db.migration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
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
 * Live SQL Server verification for {@code V053__cepi_state_reporting_workbench.sql}:
 * <ul>
 *   <li>Dual-synced CEPI permissions ({@code 2320}–{@code 2340}) in both
 *       {@code dbo.permissions.default_role_keys} and {@code dbo.role_permissions};</li>
 *   <li>All 6 workbench tables created with exact numeric types (zero {@code float}/{@code real}),
 *       zero {@code ON DELETE CASCADE}, and enforced CHECK constraints;</li>
 *   <li>Set-based {@code dbo.record_changes} triggers on all 6 tables capturing {@code actor_user_id}
 *       while strictly excluding large {@code xml_payload} on {@code dbo.cepi_collection_runs};</li>
 *   <li>Explicit {@code sis_query} {@code DENY} (SQL error 229) on all 6 base tables and
 *       {@code sis_internal.has_cepi_view_access()};</li>
 *   <li>Ownership-chained count-only {@code reporting_cepi.collection_summary_v} returning summary
 *       metrics only (zero student PII or XML) for authorized users and zero rows for unauthorized users.</li>
 * </ul>
 */
class CepiWorkbenchMigrationTest {

    private static final int PERMISSION_DENIED = 229;
    private static final Duration TIMEOUT = Duration.ofSeconds(30);
    private static final HydrogenMigrator MIGRATOR = new HydrogenMigrator();
    private static final SisQueryRunner RUNNER = new SisQueryRunner();

    private static final List<String> BASE_TABLES = List.of(
            "dbo.cepi_eem_entities",
            "dbo.cepi_collection_runs",
            "dbo.cepi_collection_student_snapshots",
            "dbo.cepi_validation_issues",
            "dbo.cepi_section_25e_claims",
            "dbo.cepi_uic_resolution_queue");

    private static String db;
    private static DriverManagerDataSource ds;
    private static long schoolId;
    private static long schoolYearId;
    private static long adminId;
    private static long pupilAccountantId;
    private static long spedDirectorId;
    private static long teacherId;
    private static long studentId;

    @BeforeAll
    static void migrateAndSeed() throws SQLException {
        db = SharedSqlServer.createDatabase("cepi_workbench_v053");
        ds = new DriverManagerDataSource(
                SharedSqlServer.jdbcUrl(db), SharedSqlServer.username(), SharedSqlServer.password());
        MIGRATOR.migrateDistrict(district(), ds);

        long districtId = insert(
                "INSERT INTO dbo.districts (slug, name, state_district_code) "
                        + "VALUES (N'cepi-v053', N'Huron Valley Schools', N'63220')");
        schoolId = insert(
                "INSERT INTO dbo.schools (district_id, name, state_school_code) "
                        + "VALUES (" + districtId + ", N'Milford High School', N'02541')");
        schoolYearId = insert(
                "INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) "
                        + "VALUES (N'2026-27', '2026-08-25', '2027-06-15', 1)");

        adminId = createUser("admin@cepi-v053.test", "Taylor DistrictAdmin");
        pupilAccountantId = createUser("pupil@cepi-v053.test", "Jordan PupilAccountant");
        spedDirectorId = createUser("sped@cepi-v053.test", "Morgan SpEdDirector");
        teacherId = createUser("teacher@cepi-v053.test", "Casey ClassroomTeacher");

        assignRole(adminId, "district_admin", null);
        assignRole(pupilAccountantId, "pupil_accountant", null);
        assignRole(spedDirectorId, "sped_director", null);
        assignRole(teacherId, "teacher", schoolId);

        studentId = insert(
                "INSERT INTO dbo.students (school_id, sis_id, state_student_id, uic, first_name, last_name, "
                        + "birth_date, gender, grade_level, status) "
                        + "VALUES (" + schoolId + ", N'CEPI-101', N'1234567890', N'1234567890', N'Avery', N'Brooks', "
                        + "'2010-05-14', N'F', N'10', N'active')");
    }

    @AfterAll
    static void tearDown() {
        SharedSqlServer.dropDatabaseQuietly(db);
    }

    @Test
    void permissionsAreDualSeededAndSyncedBetweenCatalogAndRolePermissions() throws SQLException {
        try (Connection conn = ds.getConnection();
                PreparedStatement ps = conn.prepareStatement("""
                        SELECT permission_key, area, sort_order, default_role_keys
                        FROM dbo.permissions
                        WHERE sort_order BETWEEN 2320 AND 2340
                        ORDER BY sort_order
                        """);
                ResultSet rs = ps.executeQuery()) {
            List<String> rows = new ArrayList<>();
            while (rs.next()) {
                String key = rs.getString("permission_key");
                String area = rs.getString("area");
                int sortOrder = rs.getInt("sort_order");
                String defaults = rs.getString("default_role_keys");
                rows.add(key + "|" + area + "|" + sortOrder + "|" + defaults);

                Set<String> expectedRoles = Set.of(defaults.split(","));
                Set<String> actualRoles = roleKeysForPermission(conn, key);
                assertThat(actualRoles).as("role_permissions for " + key).containsAll(expectedRoles);
            }
            assertThat(rows).containsExactly(
                    "state_reporting.cepi_view|State Reporting|2320|district_admin,pupil_accountant,registrar,sped_director",
                    "state_reporting.cepi_manage|State Reporting|2330|district_admin,pupil_accountant,registrar",
                    "state_reporting.cepi_certify|State Reporting|2340|district_admin,pupil_accountant");
        }
    }

    @Test
    void allSixTablesUseExactNumericsZeroCascadeAndEnforceConstraints() throws SQLException {
        try (Connection conn = ds.getConnection(); Statement st = conn.createStatement()) {
            // All 6 tables exist.
            try (ResultSet rs = st.executeQuery("""
                    SELECT COUNT(*)
                    FROM sys.tables
                    WHERE schema_id = SCHEMA_ID(N'dbo')
                      AND name IN (
                          N'cepi_eem_entities',
                          N'cepi_collection_runs',
                          N'cepi_collection_student_snapshots',
                          N'cepi_validation_issues',
                          N'cepi_section_25e_claims',
                          N'cepi_uic_resolution_queue'
                      )
                    """)) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getInt(1)).isEqualTo(6);
            }

            // Exact numeric types only (zero float/real).
            try (ResultSet rs = st.executeQuery("""
                    SELECT COUNT(*)
                    FROM sys.columns AS col
                    JOIN sys.types AS t ON t.user_type_id = col.user_type_id
                    WHERE col.object_id IN (
                        OBJECT_ID(N'dbo.cepi_eem_entities'),
                        OBJECT_ID(N'dbo.cepi_collection_runs'),
                        OBJECT_ID(N'dbo.cepi_collection_student_snapshots'),
                        OBJECT_ID(N'dbo.cepi_validation_issues'),
                        OBJECT_ID(N'dbo.cepi_section_25e_claims'),
                        OBJECT_ID(N'dbo.cepi_uic_resolution_queue')
                    )
                      AND t.name IN (N'float', N'real')
                    """)) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getInt(1)).isZero();
            }

            // Zero ON DELETE CASCADE across all 6 tables.
            try (ResultSet rs = st.executeQuery("""
                    SELECT COUNT(*)
                    FROM sys.foreign_keys
                    WHERE parent_object_id IN (
                        OBJECT_ID(N'dbo.cepi_eem_entities'),
                        OBJECT_ID(N'dbo.cepi_collection_runs'),
                        OBJECT_ID(N'dbo.cepi_collection_student_snapshots'),
                        OBJECT_ID(N'dbo.cepi_validation_issues'),
                        OBJECT_ID(N'dbo.cepi_section_25e_claims'),
                        OBJECT_ID(N'dbo.cepi_uic_resolution_queue')
                    )
                      AND delete_referential_action <> 0
                    """)) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getInt(1)).isZero();
            }
        }

        // CHECK constraints reject invalid values.
        assertThatThrownBy(() -> execute("""
                INSERT INTO dbo.cepi_eem_entities (entity_code, entity_name, entity_type)
                VALUES (N'99999', N'Bad Entity', N'invalid_type')
                """)).isInstanceOf(SQLException.class);

        assertThatThrownBy(() -> execute("""
                INSERT INTO dbo.cepi_collection_runs (school_year_id, collection_type, district_eem_code)
                VALUES (%d, N'unknown_collection', N'63220')
                """.formatted(schoolYearId))).isInstanceOf(SQLException.class);

        assertThatThrownBy(() -> execute("""
                INSERT INTO dbo.cepi_section_25e_claims
                    (school_year_id, student_id, prior_district_code, prior_district_name, enrollment_date, claimed_fte)
                VALUES (%d, %d, N'82015', N'Prior District', '2026-11-15', 0.00)
                """.formatted(schoolYearId, studentId))).isInstanceOf(SQLException.class);

        assertThatThrownBy(() -> execute("""
                INSERT INTO dbo.cepi_section_25e_claims
                    (school_year_id, student_id, prior_district_code, prior_district_name, enrollment_date, claimed_fte)
                VALUES (%d, %d, N'82015', N'Prior District', '2026-11-15', 1.25)
                """.formatted(schoolYearId, studentId))).isInstanceOf(SQLException.class);
    }

    @Test
    void auditTriggersCaptureAllSixTablesAndStrictlyExcludeXmlPayload() throws SQLException {
        String sentinelXml = "<?xml version=\"1.0\" encoding=\"UTF-8\"?><GeneralCollection><SENTINEL-XML-V053/></GeneralCollection>";
        String sha = "a".repeat(64);

        ActorContextConnection audited = new ActorContextConnection(ds);
        long[] ids = audited.callAs(adminId, conn -> {
            long eemId = insertOn(conn, """
                    INSERT INTO dbo.cepi_eem_entities
                        (entity_code, entity_name, entity_type, parent_district_code, school_id, updated_by_user_id)
                    VALUES (N'02541', N'Milford High School', N'school_building', N'63220', %d, %d)
                    """.formatted(schoolId, adminId));

            long runId;
            try (PreparedStatement ps = conn.prepareStatement("""
                    INSERT INTO dbo.cepi_collection_runs
                        (school_year_id, collection_type, status, district_eem_code, record_count,
                         error_count, warning_count, xml_payload, xml_sha256_hex, xml_verified, generated_by_user_id)
                    VALUES (?, N'fall_general', N'validated', N'63220', 1, 0, 1, ?, ?, 1, ?)
                    """, Statement.RETURN_GENERATED_KEYS)) {
                ps.setLong(1, schoolYearId);
                ps.setString(2, sentinelXml);
                ps.setString(3, sha);
                ps.setLong(4, adminId);
                ps.executeUpdate();
                try (ResultSet keys = ps.getGeneratedKeys()) {
                    assertThat(keys.next()).isTrue();
                    runId = keys.getLong(1);
                }
            }

            long snapId = insertOn(conn, """
                    INSERT INTO dbo.cepi_collection_student_snapshots
                        (run_id, student_id, uic, building_eem_code, grade_code, fte_claimed, econ_disadv, sped_flag)
                    VALUES (%d, %d, N'1234567890', N'02541', N'10', 1.00, 1, 0)
                    """.formatted(runId, studentId));

            long issueId = insertOn(conn, """
                    INSERT INTO dbo.cepi_validation_issues
                        (run_id, severity, rule_code, entity_kind, entity_id, entity_label, message, fix_href)
                    VALUES (%d, N'warning', N'MSDS_TEST_WARN', N'student', %d, N'Avery Brooks', N'Sample warning', N'/students/%d')
                    """.formatted(runId, studentId, studentId));

            long claimId = insertOn(conn, """
                    INSERT INTO dbo.cepi_section_25e_claims
                        (school_year_id, student_id, prior_district_code, prior_district_name, enrollment_date, claimed_fte, created_by_user_id)
                    VALUES (%d, %d, N'82015', N'Prior Public Schools', '2026-11-02', 0.85, %d)
                    """.formatted(schoolYearId, studentId, adminId));

            long queueId = insertOn(conn, """
                    INSERT INTO dbo.cepi_uic_resolution_queue (student_id, status, notes)
                    VALUES (%d, N'pending_request', N'Audit test queue entry')
                    """.formatted(studentId));

            return new long[] {eemId, runId, snapId, issueId, claimId, queueId};
        });

        try (Connection conn = ds.getConnection()) {
            assertAuditPresent(conn, "cepi_eem_entities", ids[0], adminId);
            assertAuditPresent(conn, "cepi_collection_runs", ids[1], adminId);
            assertAuditPresent(conn, "cepi_collection_student_snapshots", ids[2], adminId);
            assertAuditPresent(conn, "cepi_validation_issues", ids[3], adminId);
            assertAuditPresent(conn, "cepi_section_25e_claims", ids[4], adminId);
            assertAuditPresent(conn, "cepi_uic_resolution_queue", ids[5], adminId);

            // Strictly verify xml_payload is NEVER audited on dbo.cepi_collection_runs.
            try (PreparedStatement ps = conn.prepareStatement("""
                    SELECT column_name, old_value, new_value
                    FROM dbo.record_changes
                    WHERE table_name = N'cepi_collection_runs' AND record_id = ?
                    """)) {
                ps.setLong(1, ids[1]);
                List<String> auditedCols = new ArrayList<>();
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        String col = rs.getString("column_name");
                        auditedCols.add(col);
                        String oldVal = rs.getString("old_value");
                        String newVal = rs.getString("new_value");
                        if (oldVal != null) {
                            assertThat(oldVal).doesNotContain("SENTINEL-XML-V053");
                        }
                        if (newVal != null) {
                            assertThat(newVal).doesNotContain("SENTINEL-XML-V053");
                        }
                    }
                }
                assertThat(auditedCols).contains("collection_type", "status", "xml_sha256_hex", "xml_verified");
                assertThat(auditedCols).doesNotContain("xml_payload");
            }
        }
    }

    @Test
    void sisQueryIsDeniedBaseTablesAndTvfAndScopedOnReportingCepiView() throws SQLException {
        // Ensure at least one run exists for view checks.
        long runId = insert("""
                INSERT INTO dbo.cepi_collection_runs
                    (school_year_id, collection_type, status, district_eem_code, record_count,
                     error_count, warning_count, xml_payload, xml_verified, generated_by_user_id)
                VALUES (%d, N'spring_general', N'draft', N'63220', 12, 1, 2,
                        N'<GeneralCollection>PRIVATE-XML-NEVER-IN-VIEW</GeneralCollection>', 1, %d)
                """.formatted(schoolYearId, adminId));
        insert("""
                INSERT INTO dbo.cepi_validation_issues
                    (run_id, severity, rule_code, entity_kind, entity_id, entity_label, message)
                VALUES (%d, N'error', N'MSDS_INVALID_UIC', N'student', %d, N'Avery Brooks', N'Missing UIC')
                """.formatted(runId, studentId));

        TenantDescriptor tenant = district();

        // All 6 base tables denied to sis_query (SQL error 229).
        for (String table : BASE_TABLES) {
            SisQueryException denied = catchThrowableOfType(
                    () -> RUNNER.queryAsUser(tenant, adminId, "SELECT TOP (1) * FROM " + table, TIMEOUT),
                    SisQueryException.class);
            assertThat(denied).as("sis_query denied on " + table).isNotNull();
            assertThat(sqlErrorCode(denied)).as("SQL error 229 on " + table).isEqualTo(PERMISSION_DENIED);
        }

        // Inline TVF sis_internal.has_cepi_view_access() denied to sis_query (SQL error 229).
        SisQueryException tvfDenied = catchThrowableOfType(
                () -> RUNNER.queryAsUser(tenant, adminId, "SELECT * FROM sis_internal.has_cepi_view_access()", TIMEOUT),
                SisQueryException.class);
        assertThat(tvfDenied).as("sis_query denied on sis_internal.has_cepi_view_access").isNotNull();
        assertThat(sqlErrorCode(tvfDenied)).isEqualTo(PERMISSION_DENIED);

        // Authorized roles (pupil_accountant & sped_director) can query reporting_cepi.collection_summary_v.
        SisQueryResult pupilRes = RUNNER.queryAsUser(
                tenant, pupilAccountantId,
                "SELECT * FROM reporting_cepi.collection_summary_v WHERE run_id = " + runId,
                TIMEOUT);
        assertThat(pupilRes.rows()).hasSize(1);
        assertThat(pupilRes.columns()).doesNotContain("xml_payload", "uic", "first_name", "last_name", "student_id");
        assertThat(pupilRes.rows().getFirst().get("collection_type")).isEqualTo("spring_general");
        assertThat(((Number) pupilRes.rows().getFirst().get("open_error_count")).intValue()).isEqualTo(1);

        SisQueryResult spedRes = RUNNER.queryAsUser(
                tenant, spedDirectorId,
                "SELECT run_id, status FROM reporting_cepi.collection_summary_v WHERE run_id = " + runId,
                TIMEOUT);
        assertThat(spedRes.rows()).hasSize(1);

        // Unauthorized role (classroom teacher) sees zero rows (fail-closed).
        SisQueryResult teacherRes = RUNNER.queryAsUser(
                tenant, teacherId,
                "SELECT * FROM reporting_cepi.collection_summary_v",
                TIMEOUT);
        assertThat(teacherRes.rows()).isEmpty();
    }

    private static void assertAuditPresent(Connection conn, String tableName, long recordId, long expectedActor)
            throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT COUNT(*)
                FROM dbo.record_changes
                WHERE table_name = ? AND record_id = ? AND actor_user_id = ?
                """)) {
            ps.setString(1, tableName);
            ps.setLong(2, recordId);
            ps.setLong(3, expectedActor);
            try (ResultSet rs = ps.executeQuery()) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getInt(1)).as("audit rows for " + tableName).isGreaterThanOrEqualTo(1);
            }
        }
    }

    private static Set<String> roleKeysForPermission(Connection conn, String permissionKey) throws SQLException {
        List<String> out = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT r.role_key
                FROM dbo.role_permissions AS rp
                JOIN dbo.roles AS r ON r.id = rp.role_id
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

    private static long createUser(String email, String displayName) throws SQLException {
        return insert("INSERT INTO dbo.users (email, display_name, status) VALUES (N'"
                + email + "', N'" + displayName + "', N'active')");
    }

    private static void assignRole(long userId, String roleKey, Long assignedSchoolId) throws SQLException {
        try (Connection conn = ds.getConnection();
                PreparedStatement ps = conn.prepareStatement("""
                        INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id, active)
                        SELECT ?, id, ?, 1 FROM dbo.roles WHERE role_key = ?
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

    private static long insertOn(Connection conn, String sql) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS)) {
            ps.executeUpdate();
            try (ResultSet keys = ps.getGeneratedKeys()) {
                assertThat(keys.next()).isTrue();
                return keys.getLong(1);
            }
        }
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
                "cepi-v053",
                "Huron Valley Schools",
                Set.of("cepi-v053.test"),
                SharedSqlServer.jdbcUrl(db),
                null,
                SharedSqlServer.username(),
                SharedSqlServer.password(),
                null,
                null,
                TenantDescriptor.STATUS_ACTIVE);
    }
}
