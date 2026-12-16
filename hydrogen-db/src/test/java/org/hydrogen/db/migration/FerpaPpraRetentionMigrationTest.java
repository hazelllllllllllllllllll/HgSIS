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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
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
 * Live SQL Server verification for {@code V072__ferpa_rights_ppra_retention_and_vendor_dpas.sql}:
 * <ul>
 *   <li>Dual-synced permissions ({@code sort_order} 2740, 2750, 2760) in {@code dbo.permissions} and
 *       {@code dbo.role_permissions};</li>
 *   <li>All 9 new FERPA rights, PPRA survey consent, DTMB GS02 data retention, legal hold, and vendor DPA tables
 *       with exact numerics (zero {@code FLOAT}/{@code REAL}) and zero {@code ON DELETE CASCADE};</li>
 *   <li>Seeded DTMB GS02 60-year {@code ca60_cumulative_record} policy and transient PII schedules
 *       ({@code ai_messages = 90d}, {@code webhook_deliveries = 90d}, {@code visitor_entries = 365d});</li>
 *   <li>Set-based {@code dbo.record_changes} audit triggers capturing {@code actor_user_id} across all 9 tables;</li>
 *   <li>Explicit {@code sis_query} SQL error {@code 229} permission denials on all 9 new base tables.</li>
 * </ul>
 */
class FerpaPpraRetentionMigrationTest {

    private static final int PERMISSION_DENIED = 229;
    private static final Duration TIMEOUT = Duration.ofSeconds(30);

    private static final HydrogenMigrator MIGRATOR = new HydrogenMigrator();
    private static final SisQueryRunner RUNNER = new SisQueryRunner();

    private static final List<String> V072_TABLES = List.of(
            "ferpa_inspection_requests",
            "ferpa_amendment_requests",
            "ferpa_statements_of_disagreement",
            "ppra_activities",
            "student_ppra_consents",
            "data_retention_policies",
            "student_record_retentions",
            "student_legal_holds",
            "vendor_data_agreements");

    private static String db;
    private static long schoolId;
    private static long schoolYearId;
    private static long adminUserId;
    private static long studentId;

    @BeforeAll
    static void migrateAndSeed() throws SQLException {
        db = SharedSqlServer.createDatabase("ferpa_ppra_v072");
        MIGRATOR.migrateDistrict(district(), dataSource());

        long districtId = insert("INSERT INTO dbo.districts (slug, name) VALUES (N'ferpa-v072', N'FERPA V072 District')");
        schoolId = insert("INSERT INTO dbo.schools (district_id, name, state_school_code) VALUES ("
                + districtId + ", N'Riverbend High School', N'07201')");
        schoolYearId = insert("INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) "
                + "VALUES (N'2026-27', '2026-08-25', '2027-06-15', 1)");
        adminUserId = insert("INSERT INTO dbo.users (email, display_name, status) "
                + "VALUES (N'admin@v072.test', N'Avery DistrictAdmin', N'active')");
        execute("""
                INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id, active)
                SELECT %d, id, NULL, 1 FROM dbo.roles WHERE role_key COLLATE DATABASE_DEFAULT = N'district_admin'
                """.formatted(adminUserId));

        studentId = insert("""
                INSERT INTO dbo.students
                    (school_id, sis_id, state_student_id, uic, first_name, last_name, birth_date, grade_level, status)
                VALUES (%d, N'F72-1001', N'9720001001', N'9720001001', N'Jordan', N'Rivera', '2011-05-10', N'10', N'active')
                """.formatted(schoolId));
        execute("""
                INSERT INTO dbo.enrollments
                    (student_id, school_id, school_year_id, grade_level, start_date, status, is_primary)
                VALUES (%d, %d, %d, N'10', '2026-08-25', N'active', 1)
                """.formatted(studentId, schoolId, schoolYearId));
    }

    @AfterAll
    static void tearDown() {
        SharedSqlServer.dropDatabaseQuietly(db);
    }

    @Test
    void permissionsAreDualSyncedWithExpectedRolesAndSortOrder() throws SQLException {
        List<String> rows = new ArrayList<>();
        try (Connection c = connect();
                Statement s = c.createStatement();
                ResultSet rs = s.executeQuery("""
                        SELECT permission_key, area, default_role_keys, sort_order
                        FROM dbo.permissions
                        WHERE sort_order IN (2740, 2750, 2760)
                        ORDER BY sort_order
                        """)) {
            while (rs.next()) {
                rows.add(rs.getString("permission_key") + "|" + rs.getString("area")
                        + "|" + rs.getString("default_role_keys")
                        + "|" + rs.getInt("sort_order"));
            }
        }
        assertThat(rows).containsExactly(
                "ferpa.rights_manage|enrollment|district_admin,registrar,school_admin|2740",
                "district.retention_manage|district|district_admin|2750",
                "district.vendor_dpa_manage|district|district_admin|2760");

        assertThat(roleHasPermission("district_admin", "ferpa.rights_manage")).isTrue();
        assertThat(roleHasPermission("registrar", "ferpa.rights_manage")).isTrue();
        assertThat(roleHasPermission("school_admin", "ferpa.rights_manage")).isTrue();
        assertThat(roleHasPermission("teacher", "ferpa.rights_manage")).isFalse();

        assertThat(roleHasPermission("district_admin", "district.retention_manage")).isTrue();
        assertThat(roleHasPermission("registrar", "district.retention_manage")).isFalse();

        assertThat(roleHasPermission("district_admin", "district.vendor_dpa_manage")).isTrue();
        assertThat(roleHasPermission("school_admin", "district.vendor_dpa_manage")).isFalse();
    }

    @Test
    void gs02AndTransientRetentionPoliciesAreSeeded() throws SQLException {
        Map<String, String> seeded = new LinkedHashMap<>();
        try (Connection c = connect();
                Statement s = c.createStatement();
                ResultSet rs = s.executeQuery("""
                        SELECT record_class_key, schedule_citation, retention_years, retention_days, purge_eligible
                        FROM dbo.data_retention_policies
                        ORDER BY record_class_key
                        """)) {
            while (rs.next()) {
                Object yrs = rs.getObject("retention_years");
                Object days = rs.getObject("retention_days");
                seeded.put(
                        rs.getString("record_class_key"),
                        rs.getString("schedule_citation") + "|y=" + yrs + "|d=" + days + "|purge=" + rs.getBoolean("purge_eligible"));
            }
        }
        assertThat(seeded)
                .containsEntry("ca60_cumulative_record", "DTMB GS02 2.1400A|y=60|d=null|purge=false")
                .containsEntry("ai_messages", "District Transient PII Schedule|y=null|d=90|purge=true")
                .containsEntry("webhook_deliveries", "District Transient PII Schedule|y=null|d=90|purge=true")
                .containsEntry("visitor_entries", "District Visitor Log Schedule|y=null|d=365|purge=true");
    }

    @Test
    void auditTriggersAndConstraintsEnforceStatutoryRulesOnAllNineTables() throws Exception {
        ActorContextConnection actorConn = new ActorContextConnection(dataSource());

        long inspectionId = actorConn.callAs(adminUserId, conn -> insertReturnId(conn, """
                INSERT INTO dbo.ferpa_inspection_requests
                    (student_id, requester_name, requester_relationship, requested_on, due_on, record_scope)
                VALUES (%d, N'Elena Rivera', N'parent', '2026-10-01', '2026-11-15', N'Full cumulative record')
                """.formatted(studentId)));
        assertThat(auditColumns("ferpa_inspection_requests", inspectionId, adminUserId))
                .contains("student_id", "due_on", "destruction_hold_active", "status");

        // 46-day SLA violates 34 CFR 99.10 CHECK constraint.
        assertThatThrownBy(() -> execute("""
                INSERT INTO dbo.ferpa_inspection_requests
                    (student_id, requester_name, requester_relationship, requested_on, due_on, record_scope)
                VALUES (%d, N'Elena Rivera', N'parent', '2026-10-01', '2026-11-16', N'Too late SLA')
                """.formatted(studentId))).isInstanceOf(SQLException.class);

        long amendmentId = actorConn.callAs(adminUserId, conn -> insertReturnId(conn, """
                INSERT INTO dbo.ferpa_amendment_requests
                    (student_id, requester_name, requester_relationship, contested_record_category,
                     contested_detail, requested_change, requested_on)
                VALUES (%d, N'Elena Rivera', N'parent', N'attendance',
                        N'2026-09-12 marked unexcused', N'Update to excused medical absence', '2026-10-02')
                """.formatted(studentId)));
        assertThat(auditColumns("ferpa_amendment_requests", amendmentId, adminUserId))
                .contains("student_id", "contested_record_category", "status");

        long statementId = actorConn.callAs(adminUserId, conn -> insertReturnId(conn, """
                INSERT INTO dbo.ferpa_statements_of_disagreement
                    (student_id, amendment_request_id, record_category, statement_text, authored_by_name, submitted_on)
                VALUES (%d, %d, N'attendance', N'Parent disagrees with attendance entry.', N'Elena Rivera', '2026-10-10')
                """.formatted(studentId, amendmentId)));
        assertThat(auditColumns("ferpa_statements_of_disagreement", statementId, adminUserId))
                .contains("student_id", "statement_text", "active");

        // Federally funded PPRA survey cannot use opt_out_allowed.
        assertThatThrownBy(() -> execute("""
                INSERT INTO dbo.ppra_activities
                    (school_year_id, school_id, activity_code, title, protected_category, federally_funded, consent_mode)
                VALUES (%d, %d, N'PPRA-BAD', N'Federal Survey', N'mental_psychological_problems', 1, N'opt_out_allowed')
                """.formatted(schoolYearId, schoolId))).isInstanceOf(SQLException.class);

        long activityId = actorConn.callAs(adminUserId, conn -> insertReturnId(conn, """
                INSERT INTO dbo.ppra_activities
                    (school_year_id, school_id, activity_code, title, protected_category, federally_funded, consent_mode)
                VALUES (%d, %d, N'PPRA-2026-1', N'Student Wellness Survey', N'mental_psychological_problems', 1, N'opt_in_required')
                """.formatted(schoolYearId, schoolId)));
        assertThat(auditColumns("ppra_activities", activityId, adminUserId))
                .contains("activity_code", "protected_category", "consent_mode");

        long consentId = actorConn.callAs(adminUserId, conn -> insertReturnId(conn, """
                INSERT INTO dbo.student_ppra_consents
                    (activity_id, student_id, decision, signed_by_name, signed_on, source_channel)
                VALUES (%d, %d, N'opted_in', N'Elena Rivera', '2026-10-12', N'parent_portal')
                """.formatted(activityId, studentId)));
        assertThat(auditColumns("student_ppra_consents", consentId, adminUserId))
                .contains("activity_id", "student_id", "decision");

        long policyId = actorConn.callAs(adminUserId, conn -> insertReturnId(conn, """
                INSERT INTO dbo.data_retention_policies
                    (record_class_key, display_name, schedule_citation, retention_days, purge_eligible)
                VALUES (N'query_log_entries', N'Reporting Query Logs', N'District Audit Schedule', 180, 1)
                """));
        assertThat(auditColumns("data_retention_policies", policyId, adminUserId))
                .contains("record_class_key", "retention_days");

        long retentionId = actorConn.callAs(adminUserId, conn -> insertReturnId(conn, """
                INSERT INTO dbo.student_record_retentions
                    (student_id, record_class_key, last_attendance_on, retain_until_on)
                VALUES (%d, N'ca60_cumulative_record', '2027-06-15', '2087-06-15')
                """.formatted(studentId)));
        assertThat(auditColumns("student_record_retentions", retentionId, adminUserId))
                .contains("student_id", "retain_until_on");

        long holdId = actorConn.callAs(adminUserId, conn -> insertReturnId(conn, """
                INSERT INTO dbo.student_legal_holds
                    (student_id, hold_reason, matter_reference, placed_on, placed_by_user_id)
                VALUES (%d, N'Preservation order', N'HOLD-2026-01', '2026-10-14', %d)
                """.formatted(studentId, adminUserId)));
        assertThat(auditColumns("student_legal_holds", holdId, adminUserId))
                .contains("student_id", "hold_active", "hold_reason");

        long dpaId = actorConn.callAs(adminUserId, conn -> insertReturnId(conn, """
                INSERT INTO dbo.vendor_data_agreements
                    (vendor_key, vendor_name, dpa_signed_on, expires_on, school_official_exception, active)
                VALUES (N'canvas_lms', N'Instructure Canvas', '2026-07-01', '2027-06-30', 1, 1)
                """));
        assertThat(auditColumns("vendor_data_agreements", dpaId, adminUserId))
                .contains("vendor_key", "dpa_signed_on", "expires_on");
    }

    @Test
    void schemaEnforcesZeroFloatZeroCascadeAndSisQuery229DenialOnAllNineTables() throws SQLException {
        String inList = "'" + String.join("','", V072_TABLES) + "'";
        try (Connection c = connect(); Statement s = c.createStatement()) {
            try (ResultSet rs = s.executeQuery("""
                    SELECT COUNT(*)
                    FROM sys.columns col
                    JOIN sys.tables t ON t.object_id = col.object_id
                    JOIN sys.types ty ON ty.user_type_id = col.user_type_id
                    WHERE SCHEMA_NAME(t.schema_id) = N'dbo'
                      AND t.name IN (%s)
                      AND ty.name IN (N'float', N'real')
                    """.formatted(inList))) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getInt(1)).isZero();
            }

            try (ResultSet rs = s.executeQuery("""
                    SELECT COUNT(*)
                    FROM sys.foreign_keys fk
                    JOIN sys.tables t ON t.object_id = fk.parent_object_id
                    WHERE SCHEMA_NAME(t.schema_id) = N'dbo'
                      AND t.name IN (%s)
                      AND fk.delete_referential_action <> 0
                    """.formatted(inList))) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getInt(1)).isZero();
            }
        }

        TenantDescriptor tenant = district();
        for (String table : V072_TABLES) {
            SisQueryException ex = catchThrowableOfType(
                    () -> RUNNER.queryAsUser(tenant, adminUserId, "SELECT TOP 1 * FROM dbo." + table, TIMEOUT),
                    SisQueryException.class);
            assertThat(ex).as("sis_query denied on dbo." + table).isNotNull();
            assertThat(ex.getCause()).isInstanceOf(SQLException.class);
            assertThat(((SQLException) ex.getCause()).getErrorCode()).isEqualTo(PERMISSION_DENIED);
        }
    }

    private static List<String> auditColumns(String tableName, long recordId, long expectedActorId) throws SQLException {
        List<String> cols = new ArrayList<>();
        try (Connection c = connect();
                PreparedStatement ps = c.prepareStatement("""
                        SELECT column_name
                        FROM dbo.record_changes
                        WHERE table_name = ? AND record_id = ? AND actor_user_id = ?
                        """)) {
            ps.setString(1, tableName);
            ps.setLong(2, recordId);
            ps.setLong(3, expectedActorId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    cols.add(rs.getString("column_name"));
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

    private static long insertReturnId(Connection conn, String sql) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS)) {
            ps.executeUpdate();
            try (ResultSet keys = ps.getGeneratedKeys()) {
                assertThat(keys.next()).isTrue();
                return keys.getLong(1);
            }
        }
    }

    private static DriverManagerDataSource dataSource() {
        return new DriverManagerDataSource(
                SharedSqlServer.jdbcUrl(db), SharedSqlServer.username(), SharedSqlServer.password());
    }

    private static TenantDescriptor district() {
        return new TenantDescriptor(
                "ferpa-v072", "FERPA V072 District", Set.of("ferpa-v072.test"),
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
        try (Connection c = connect()) {
            return insertReturnId(c, sql);
        }
    }
}
