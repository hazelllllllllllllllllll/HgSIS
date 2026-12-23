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
 * Live SQL Server verification for {@code V081__public_olr_and_annual_data_confirmation.sql}:
 * <ul>
 *   <li>Permission dual-sync for {@code olr.manage} ({@code area = 'enrollment'},
 *       {@code sort_order = 2840}, {@code sensitive = 1},
 *       {@code default_role_keys = 'district_admin,registrar,school_admin'}) into both
 *       {@code dbo.permissions} and {@code dbo.role_permissions};</li>
 *   <li>Nullable {@code dbo.pre_enrollment_packets.created_by_user_id} plus public OLR columns
 *       and CHECK constraints ({@code submission_channel}, {@code preferred_language});</li>
 *   <li>Tables {@code dbo.olr_public_campaigns} and {@code dbo.annual_data_confirmations} with
 *       exact numeric types (zero FLOAT/REAL), {@code ON DELETE NO ACTION} on every FK,
 *       {@code ISJSON(...) = 1} checks, and unique constraints;</li>
 *   <li>Set-based {@code dbo.record_changes} audit triggers on both new tables;</li>
 *   <li>Explicit {@code sis_query} SQL error {@code 229} denial on both new base tables.</li>
 * </ul>
 */
class PublicOlrAndConfirmationMigrationTest {

    private static final int PERMISSION_DENIED = 229;
    private static final Duration TIMEOUT = Duration.ofSeconds(30);

    private static final HydrogenMigrator MIGRATOR = new HydrogenMigrator();
    private static final SisQueryRunner RUNNER = new SisQueryRunner();

    private static String db;
    private static long districtId;
    private static long schoolId;
    private static long schoolYearId;
    private static long adminUserId;
    private static long guardianUserId;
    private static long studentId;
    private static long guardianId;

    @BeforeAll
    static void migrateAndSeed() throws SQLException {
        db = SharedSqlServer.createDatabase("olr_confirm_v081");
        MIGRATOR.migrateDistrict(district(), dataSource());

        districtId = insert(
                "INSERT INTO dbo.districts (slug, name) VALUES (N'v081-dist', N'V081 OLR District')");
        schoolId = insert(
                "INSERT INTO dbo.schools (district_id, name) VALUES (" + districtId + ", N'Cedar Elementary')");
        schoolYearId = insert(
                "INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) "
                        + "VALUES (N'2026-27', '2026-08-25', '2027-06-11', 1)");
        adminUserId = insert(
                "INSERT INTO dbo.users (email, display_name) VALUES (N'admin@v081.test', N'District Admin')");
        guardianUserId = insert(
                "INSERT INTO dbo.users (email, display_name) VALUES (N'parent@v081.test', N'Samira Haddad')");
        assignRole(adminUserId, "district_admin", null);

        studentId = insert(
                "INSERT INTO dbo.students (school_id, sis_id, first_name, last_name, grade_level, status) "
                        + "VALUES (" + schoolId + ", N'S-81001', N'Tariq', N'Haddad', N'04', N'active')");
        guardianId = insert(
                "INSERT INTO dbo.guardians (user_id, first_name, last_name, email) "
                        + "VALUES (" + guardianUserId + ", N'Samira', N'Haddad', N'parent@v081.test')");
        insert("INSERT INTO dbo.student_guardians (student_id, guardian_id, relationship, emergency_priority) "
                + "VALUES (" + studentId + ", " + guardianId + ", N'Mother', 1)");
    }

    @AfterAll
    static void tearDown() {
        SharedSqlServer.dropDatabaseQuietly(db);
    }

    @Test
    void permissionDualSyncSeedsOlrManageAndGrantsDefaultRoles() throws SQLException {
        try (Connection c = connect();
                PreparedStatement ps = c.prepareStatement("""
                        SELECT area, label, default_role_keys, sort_order, sensitive
                        FROM dbo.permissions
                        WHERE permission_key COLLATE DATABASE_DEFAULT = N'olr.manage'
                        """);
                ResultSet rs = ps.executeQuery()) {
            assertThat(rs.next()).isTrue();
            assertThat(rs.getString("area")).isEqualTo("enrollment");
            assertThat(rs.getString("label")).isEqualTo("Online Registration + Data Confirmation");
            assertThat(rs.getString("default_role_keys")).isEqualTo("district_admin,registrar,school_admin");
            assertThat(rs.getInt("sort_order")).isEqualTo(2840);
            assertThat(rs.getBoolean("sensitive")).isTrue();
        }

        for (String roleKey : List.of("district_admin", "registrar", "school_admin")) {
            try (Connection c = connect();
                    PreparedStatement ps = c.prepareStatement("""
                            SELECT COUNT(*)
                            FROM dbo.role_permissions rp
                            JOIN dbo.roles r ON r.id = rp.role_id
                            WHERE r.role_key COLLATE DATABASE_DEFAULT = ?
                              AND rp.permission_key COLLATE DATABASE_DEFAULT = N'olr.manage'
                            """)) {
                ps.setString(1, roleKey);
                try (ResultSet rs = ps.executeQuery()) {
                    assertThat(rs.next()).isTrue();
                    assertThat(rs.getInt(1)).as("role %s should hold olr.manage", roleKey).isEqualTo(1);
                }
            }
        }
    }

    @Test
    void preEnrollmentPacketsSupportsNullableCreatorAndPublicOlrColumns() throws SQLException {
        long packetId = insert("""
                INSERT INTO dbo.pre_enrollment_packets (
                    packet_number, school_id, school_year_id, status,
                    student_first_name, student_last_name, birth_date, grade_level,
                    requested_entry_date, created_by_user_id, submission_channel,
                    applicant_email, resume_token_hash_sha256, preferred_language,
                    e_signed_name, e_signed_at, sibling_group_key
                )
                VALUES (
                    N'OLR-2026-MIG001', %d, %d, N'submitted',
                    N'Layla', N'Haddad', '2018-05-10', N'02',
                    '2026-09-01', NULL, N'public_olr',
                    N'parent@v081.test', REPLICATE(N'a', 64), N'ar',
                    N'Samira Haddad', SYSUTCDATETIME(), N'SIB-MIG001'
                )
                """.formatted(schoolId, schoolYearId));
        assertThat(packetId).isPositive();

        SQLException badChannel = catchThrowableOfType(() -> insert("""
                INSERT INTO dbo.pre_enrollment_packets (
                    packet_number, school_id, school_year_id, status,
                    student_first_name, student_last_name, birth_date, grade_level,
                    requested_entry_date, submission_channel
                )
                VALUES (
                    N'OLR-2026-BADCH1', %d, %d, N'submitted',
                    N'Bad', N'Channel', '2018-05-10', N'02',
                    '2026-09-01', N'kiosk'
                )
                """.formatted(schoolId, schoolYearId)), SQLException.class);
        assertThat((Throwable) badChannel).isNotNull();

        SQLException badLang = catchThrowableOfType(() -> insert("""
                INSERT INTO dbo.pre_enrollment_packets (
                    packet_number, school_id, school_year_id, status,
                    student_first_name, student_last_name, birth_date, grade_level,
                    requested_entry_date, preferred_language
                )
                VALUES (
                    N'OLR-2026-BADLG1', %d, %d, N'submitted',
                    N'Bad', N'Lang', '2018-05-10', N'02',
                    '2026-09-01', N'fr'
                )
                """.formatted(schoolId, schoolYearId)), SQLException.class);
        assertThat((Throwable) badLang).isNotNull();
    }

    @Test
    void schemaEnforcesNoFloatNoCascadeJsonChecksAndNoSecurityPolicies() throws SQLException {
        try (Connection c = connect(); Statement s = c.createStatement();
                ResultSet rs = s.executeQuery("""
                        SELECT COUNT(*)
                        FROM sys.columns col
                        JOIN sys.types t ON t.user_type_id = col.user_type_id
                        WHERE col.object_id IN (
                            OBJECT_ID(N'dbo.olr_public_campaigns'),
                            OBJECT_ID(N'dbo.annual_data_confirmations')
                        )
                          AND t.name IN (N'float', N'real')
                        """)) {
            assertThat(rs.next()).isTrue();
            assertThat(rs.getInt(1)).isZero();
        }

        try (Connection c = connect(); Statement s = c.createStatement();
                ResultSet rs = s.executeQuery("""
                        SELECT COUNT(*)
                        FROM sys.foreign_keys
                        WHERE parent_object_id IN (
                            OBJECT_ID(N'dbo.olr_public_campaigns'),
                            OBJECT_ID(N'dbo.annual_data_confirmations')
                        )
                          AND delete_referential_action <> 0
                        """)) {
            assertThat(rs.next()).isTrue();
            assertThat(rs.getInt(1)).isZero();
        }

        try (Connection c = connect(); Statement s = c.createStatement();
                ResultSet rs = s.executeQuery("SELECT COUNT(*) FROM sys.security_policies")) {
            assertThat(rs.next()).isTrue();
            assertThat(rs.getInt(1)).isZero();
        }

        SQLException badCampaignJson = catchThrowableOfType(() -> insert("""
                INSERT INTO dbo.olr_public_campaigns (school_year_id, allowed_school_ids_json)
                VALUES (%d, N'not-json')
                """.formatted(schoolYearId)), SQLException.class);
        assertThat((Throwable) badCampaignJson).isNotNull();

        SQLException badConfirmStatus = catchThrowableOfType(() -> insert("""
                INSERT INTO dbo.annual_data_confirmations (school_year_id, student_id, guardian_id, status)
                VALUES (%d, %d, %d, N'invalid_status')
                """.formatted(schoolYearId, studentId, guardianId)), SQLException.class);
        assertThat((Throwable) badConfirmStatus).isNotNull();

        SQLException badConfirmJson = catchThrowableOfType(() -> insert("""
                INSERT INTO dbo.annual_data_confirmations
                    (school_year_id, student_id, guardian_id, proposed_address_json)
                VALUES (%d, %d, %d, N'{bad-json')
                """.formatted(schoolYearId, studentId, guardianId)), SQLException.class);
        assertThat((Throwable) badConfirmJson).isNotNull();
    }

    @Test
    void auditTriggersAndSisQueryDeniesWorkOnNewTables() throws Exception {
        long campaignId = new ActorContextConnection(dataSource()).callAs(adminUserId, conn -> {
            try (PreparedStatement ps = conn.prepareStatement("""
                    INSERT INTO dbo.olr_public_campaigns (
                        school_year_id, public_olr_enabled, allowed_school_ids_json,
                        welcome_message, data_confirmation_enabled, gate_schedule_until_confirmed,
                        updated_by_user_id
                    )
                    VALUES (?, 1, ?, N'Welcome families', 1, 0, ?)
                    """, Statement.RETURN_GENERATED_KEYS)) {
                ps.setLong(1, schoolYearId);
                ps.setString(2, "[" + schoolId + "]");
                ps.setLong(3, adminUserId);
                ps.executeUpdate();
                try (ResultSet keys = ps.getGeneratedKeys()) {
                    assertThat(keys.next()).isTrue();
                    return keys.getLong(1);
                }
            }
        });

        Map<String, String> campaignAudit = auditedNewValues("olr_public_campaigns", campaignId, adminUserId);
        assertThat(campaignAudit)
                .containsEntry("public_olr_enabled", "1")
                .containsEntry("welcome_message", "Welcome families")
                .containsEntry("data_confirmation_enabled", "1");

        long confirmId = new ActorContextConnection(dataSource()).callAs(guardianUserId, conn -> {
            try (PreparedStatement ps = conn.prepareStatement("""
                    INSERT INTO dbo.annual_data_confirmations (
                        school_year_id, student_id, guardian_id, status,
                        address_changed, e_signed_name, e_signed_at
                    )
                    VALUES (?, ?, ?, N'confirmed', 0, N'Samira Haddad', SYSUTCDATETIME())
                    """, Statement.RETURN_GENERATED_KEYS)) {
                ps.setLong(1, schoolYearId);
                ps.setLong(2, studentId);
                ps.setLong(3, guardianId);
                ps.executeUpdate();
                try (ResultSet keys = ps.getGeneratedKeys()) {
                    assertThat(keys.next()).isTrue();
                    return keys.getLong(1);
                }
            }
        });

        Map<String, String> confirmAudit = auditedNewValues("annual_data_confirmations", confirmId, guardianUserId);
        assertThat(confirmAudit)
                .containsEntry("status", "confirmed")
                .containsEntry("e_signed_name", "Samira Haddad");

        // Duplicate (school_year_id, student_id) rejected.
        SQLException dupConfirm = catchThrowableOfType(() -> insert("""
                INSERT INTO dbo.annual_data_confirmations (school_year_id, student_id, guardian_id, status)
                VALUES (%d, %d, %d, N'pending')
                """.formatted(schoolYearId, studentId, guardianId)), SQLException.class);
        assertThat((Throwable) dupConfirm).isNotNull();

        for (String table : List.of("dbo.olr_public_campaigns", "dbo.annual_data_confirmations")) {
            SisQueryException denied = catchThrowableOfType(
                    () -> RUNNER.queryAsUser(district(), adminUserId, "SELECT TOP 1 * FROM " + table, TIMEOUT),
                    SisQueryException.class);
            assertThat(denied).as("sis_query denied on %s", table).isNotNull();
            assertThat(denied.getCause()).isInstanceOf(SQLException.class);
            assertThat(((SQLException) denied.getCause()).getErrorCode()).isEqualTo(PERMISSION_DENIED);
        }
    }

    // ---- Helpers ---------------------------------------------------------------------------------------

    private static Map<String, String> auditedNewValues(String tableName, long recordId, long actorId)
            throws SQLException {
        Map<String, String> out = new LinkedHashMap<>();
        try (Connection c = connect();
                PreparedStatement ps = c.prepareStatement("""
                        SELECT column_name, new_value
                        FROM dbo.record_changes
                        WHERE table_name = ?
                          AND record_id = ?
                          AND actor_user_id = ?
                        ORDER BY id ASC
                        """)) {
            ps.setString(1, tableName);
            ps.setLong(2, recordId);
            ps.setLong(3, actorId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.put(rs.getString("column_name"), rs.getString("new_value"));
                }
            }
        }
        return out;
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
        try (Connection c = connect(); Statement s = c.createStatement()) {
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
                "v081-dist",
                "V081 OLR District",
                Set.of("v081.test"),
                SharedSqlServer.jdbcUrl(db),
                null,
                SharedSqlServer.username(),
                SharedSqlServer.password(),
                null,
                null,
                TenantDescriptor.STATUS_ACTIVE);
    }
}
