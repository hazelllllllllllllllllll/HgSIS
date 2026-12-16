package org.hydrogen.db.migration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import java.sql.Connection;
import java.sql.Date;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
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
 * {@code V071__usda_consent_verification_tcpa_review_and_sftp_pinning.sql}:
 * <ul>
 *   <li>Permission dual-sync ({@code cafeteria.disclosure_consent_manage} sort 2720 and
 *       {@code outreach.inbound_review_manage} sort 2730) in {@code dbo.permissions} and
 *       {@code dbo.role_permissions};</li>
 *   <li>USDA 7 CFR 245.6(h)-(k) {@code dbo.cafeteria_disclosure_consents},
 *       {@code dbo.cafeteria_disclosure_agreements}, and append-only
 *       {@code dbo.cafeteria_disclosure_log} with {@code THROW 51033} immutability trigger;</li>
 *   <li>Idempotent {@code follow_up_contact_at}, {@code adverse_notice_sent_on}, and
 *       {@code adverse_effective_on} columns on {@code dbo.cafeteria_verification_cases};</li>
 *   <li>FCC 2025 TCPA {@code dbo.comms_inbound_review_queue} check constraints and audit trigger;</li>
 *   <li>{@code dbo.transport_sync_profiles} {@code riders_only} default {@code 1},
 *       {@code include_uic}/{@code include_dob}/{@code include_medical_code} default {@code 0};</li>
 *   <li>Exact numeric types, zero {@code ON DELETE CASCADE}, and explicit {@code sis_query} SQL 229 denials.</li>
 * </ul>
 */
class NutritionCommsTransportMigrationTest {

    private static final int PERMISSION_DENIED = 229;
    private static final int DISCLOSURE_LOG_IMMUTABLE = 51033;
    private static final Duration TIMEOUT = Duration.ofSeconds(30);

    private static final HydrogenMigrator MIGRATOR = new HydrogenMigrator();
    private static final SisQueryRunner RUNNER = new SisQueryRunner();

    private static String db;
    private static long schoolId;
    private static long yearId;
    private static long studentId;
    private static long directorUserId;

    @BeforeAll
    static void migrateAndSeed() throws SQLException {
        db = SharedSqlServer.createDatabase("nct_v071");
        MIGRATOR.migrateDistrict(district(), dataSource());

        long districtId = insert(
                "INSERT INTO dbo.districts (slug, name) VALUES (N'nct-v071', N'Nutrition Comms Transport V071 District')");
        schoolId = insert(
                "INSERT INTO dbo.schools (district_id, name) VALUES (" + districtId + ", N'Cedar Grove Elementary')");
        yearId = insert(
                "INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) "
                        + "VALUES (N'2026-27', '2026-08-31', '2027-06-11', 1)");
        studentId = insert(
                "INSERT INTO dbo.students (school_id, sis_id, first_name, last_name, grade_level, status) "
                        + "VALUES (" + schoolId + ", N'NCT-1001', N'Maya', N'Patel', N'04', N'active')");

        directorUserId = insert(
                "INSERT INTO dbo.users (email, display_name) VALUES (N'director@v071.test', N'Jordan Director')");
        assignRole(directorUserId, "food_service_director", null);
    }

    @AfterAll
    static void tearDown() {
        SharedSqlServer.dropDatabaseQuietly(db);
    }

    @Test
    void permissionsAreDualSyncedInPermissionsAndRolePermissions() throws SQLException {
        List<String> rows = new ArrayList<>();
        try (Connection c = connect();
                Statement s = c.createStatement();
                ResultSet rs = s.executeQuery("""
                        SELECT permission_key, area, sensitive, default_role_keys, sort_order
                        FROM dbo.permissions
                        WHERE sort_order IN (2720, 2730)
                        ORDER BY sort_order ASC
                        """)) {
            while (rs.next()) {
                rows.add(rs.getString("permission_key") + "|" + rs.getString("area")
                        + "|" + rs.getBoolean("sensitive")
                        + "|" + rs.getString("default_role_keys")
                        + "|" + rs.getInt("sort_order"));
            }
        }
        assertThat(rows).containsExactly(
                "cafeteria.disclosure_consent_manage|cafeteria|true|district_admin,food_service_director|2720",
                "outreach.inbound_review_manage|operations|true|district_admin,school_admin,attendance_clerk|2730");

        assertThat(roleHasPermission("district_admin", "cafeteria.disclosure_consent_manage")).isTrue();
        assertThat(roleHasPermission("food_service_director", "cafeteria.disclosure_consent_manage")).isTrue();
        assertThat(roleHasPermission("cafeteria_cashier", "cafeteria.disclosure_consent_manage")).isFalse();

        assertThat(roleHasPermission("district_admin", "outreach.inbound_review_manage")).isTrue();
        assertThat(roleHasPermission("school_admin", "outreach.inbound_review_manage")).isTrue();
        assertThat(roleHasPermission("attendance_clerk", "outreach.inbound_review_manage")).isTrue();
        assertThat(roleHasPermission("teacher", "outreach.inbound_review_manage")).isFalse();
    }

    @Test
    void cafeteriaDisclosureTablesEnforceCheckConstraintsAuditAnd51033Immutability() throws Exception {
        // Invalid program_scope rejected by ck_cdc_program_scope.
        SQLException badScope = catchThrowableOfType(() -> insert("""
                INSERT INTO dbo.cafeteria_disclosure_consents
                    (student_id, school_year_id, program_scope, consented, signed_by_guardian_name, signed_on)
                VALUES (%d, %d, N'marketing_list', 1, N'Nadia Patel', '2026-09-05')
                """.formatted(studentId, yearId)), SQLException.class);
        assertThat((Throwable) badScope).isNotNull();

        long consentId = new ActorContextConnection(dataSource()).callAs(directorUserId, conn -> {
            try (PreparedStatement ps = conn.prepareStatement("""
                    INSERT INTO dbo.cafeteria_disclosure_consents
                        (student_id, school_year_id, program_scope, consented, signed_by_guardian_name,
                         signed_on, recorded_by_user_id)
                    VALUES (?, ?, N'fee_waiver', 1, N'Nadia Patel', ?, ?)
                    """, Statement.RETURN_GENERATED_KEYS)) {
                ps.setLong(1, studentId);
                ps.setLong(2, yearId);
                ps.setDate(3, Date.valueOf(LocalDate.of(2026, 9, 5)));
                ps.setLong(4, directorUserId);
                ps.executeUpdate();
                try (ResultSet keys = ps.getGeneratedKeys()) {
                    assertThat(keys.next()).isTrue();
                    return keys.getLong(1);
                }
            }
        });

        long agreementId = new ActorContextConnection(dataSource()).callAs(directorUserId, conn -> {
            try (PreparedStatement ps = conn.prepareStatement("""
                    INSERT INTO dbo.cafeteria_disclosure_agreements
                        (recipient_program, purpose_code, signed_on, expires_on, active, created_by_user_id)
                    VALUES (N'District Fee Waiver Program', N'fee_waiver', ?, ?, 1, ?)
                    """, Statement.RETURN_GENERATED_KEYS)) {
                ps.setDate(1, Date.valueOf(LocalDate.of(2026, 8, 1)));
                ps.setDate(2, Date.valueOf(LocalDate.of(2027, 6, 30)));
                ps.setLong(3, directorUserId);
                ps.executeUpdate();
                try (ResultSet keys = ps.getGeneratedKeys()) {
                    assertThat(keys.next()).isTrue();
                    return keys.getLong(1);
                }
            }
        });

        assertThat(auditColumns("cafeteria_disclosure_consents", consentId, directorUserId))
                .contains("student_id", "program_scope", "consented", "signed_by_guardian_name");
        assertThat(auditColumns("cafeteria_disclosure_agreements", agreementId, directorUserId))
                .contains("recipient_program", "purpose_code", "expires_on", "active");

        long logId = insert("""
                INSERT INTO dbo.cafeteria_disclosure_log
                    (student_id, consent_id, agreement_id, recipient_program, disclosed_by_user_id)
                VALUES (%d, %d, %d, N'District Fee Waiver Program', %d)
                """.formatted(studentId, consentId, agreementId, directorUserId));
        assertThat(logId).isPositive();

        // Immutability trigger throws 51033 on UPDATE and DELETE.
        SQLException updateBlocked = catchThrowableOfType(() -> execute(
                "UPDATE dbo.cafeteria_disclosure_log SET recipient_program = N'Tampered' WHERE id = " + logId),
                SQLException.class);
        assertThat((Throwable) updateBlocked).isNotNull();
        assertThat(updateBlocked.getErrorCode()).isEqualTo(DISCLOSURE_LOG_IMMUTABLE);

        SQLException deleteBlocked = catchThrowableOfType(() -> execute(
                "DELETE FROM dbo.cafeteria_disclosure_log WHERE id = " + logId),
                SQLException.class);
        assertThat((Throwable) deleteBlocked).isNotNull();
        assertThat(deleteBlocked.getErrorCode()).isEqualTo(DISCLOSURE_LOG_IMMUTABLE);
    }

    @Test
    void verificationColumnsInboundReviewQueueAndTransportMinimizationDefaultsExist() throws Exception {
        // 1. dbo.cafeteria_verification_cases has follow_up_contact_at, adverse_notice_sent_on, adverse_effective_on.
        try (Connection c = connect();
                Statement s = c.createStatement();
                ResultSet rs = s.executeQuery("""
                        SELECT name
                        FROM sys.columns
                        WHERE object_id = OBJECT_ID(N'dbo.cafeteria_verification_cases')
                          AND name IN (N'follow_up_contact_at', N'adverse_notice_sent_on', N'adverse_effective_on')
                        """)) {
            List<String> cols = new ArrayList<>();
            while (rs.next()) {
                cols.add(rs.getString("name"));
            }
            assertThat(cols).containsExactlyInAnyOrder(
                    "follow_up_contact_at", "adverse_notice_sent_on", "adverse_effective_on");
        }

        // 2. dbo.comms_inbound_review_queue inserts, validates status/channel checks, and audits.
        long queueId = new ActorContextConnection(dataSource()).callAs(directorUserId, conn -> {
            try (PreparedStatement ps = conn.prepareStatement("""
                    INSERT INTO dbo.comms_inbound_review_queue
                        (channel, from_address, raw_body, due_by_at)
                    VALUES (N'sms', N'+17345550199', N'Please take my number off your alerts', ?)
                    """, Statement.RETURN_GENERATED_KEYS)) {
                ps.setTimestamp(1, Timestamp.valueOf(LocalDateTime.of(2026, 10, 29, 12, 0)));
                ps.executeUpdate();
                try (ResultSet keys = ps.getGeneratedKeys()) {
                    assertThat(keys.next()).isTrue();
                    return keys.getLong(1);
                }
            }
        });
        assertThat(queueId).isPositive();
        assertThat(auditColumns("comms_inbound_review_queue", queueId, directorUserId))
                .contains("channel", "from_address", "status");

        SQLException badChannel = catchThrowableOfType(() -> insert("""
                INSERT INTO dbo.comms_inbound_review_queue (channel, from_address, raw_body, due_by_at)
                VALUES (N'fax', N'+17345550199', N'Stop', SYSUTCDATETIME())
                """), SQLException.class);
        assertThat((Throwable) badChannel).isNotNull();

        // 3. dbo.transport_sync_profiles defaults: riders_only = 1, include_uic/dob/medical_code = 0.
        try (Connection c = connect();
                Statement s = c.createStatement();
                ResultSet rs = s.executeQuery("""
                        SELECT TOP (1) riders_only, include_uic, include_dob, include_medical_code
                        FROM dbo.transport_sync_profiles
                        ORDER BY id ASC
                        """)) {
            assertThat(rs.next()).isTrue();
            assertThat(rs.getBoolean("riders_only")).isTrue();
            assertThat(rs.getBoolean("include_uic")).isFalse();
            assertThat(rs.getBoolean("include_dob")).isFalse();
            assertThat(rs.getBoolean("include_medical_code")).isFalse();
        }
    }

    @Test
    void sisQueryIsDeniedAllFourV071BaseTables() {
        for (String tableName : List.of(
                "dbo.cafeteria_disclosure_consents",
                "dbo.cafeteria_disclosure_agreements",
                "dbo.cafeteria_disclosure_log",
                "dbo.comms_inbound_review_queue")) {
            SisQueryException denied = catchThrowableOfType(
                    () -> RUNNER.queryAsUser(district(), directorUserId, "SELECT TOP 1 * FROM " + tableName, TIMEOUT),
                    SisQueryException.class);
            assertThat(denied).as("sis_query must be denied on " + tableName).isNotNull();
            assertThat(denied.getCause()).isInstanceOf(SQLException.class);
            assertThat(((SQLException) denied.getCause()).getErrorCode()).isEqualTo(PERMISSION_DENIED);
        }
    }

    @Test
    void schemaUsesExactNumericTypesAndZeroDeleteCascade() throws SQLException {
        try (Connection c = connect(); Statement s = c.createStatement()) {
            try (ResultSet rs = s.executeQuery("""
                    SELECT COUNT(*)
                    FROM sys.columns col
                    JOIN sys.types t ON t.user_type_id = col.user_type_id
                    WHERE col.object_id IN (
                        OBJECT_ID(N'dbo.cafeteria_disclosure_consents'),
                        OBJECT_ID(N'dbo.cafeteria_disclosure_agreements'),
                        OBJECT_ID(N'dbo.cafeteria_disclosure_log'),
                        OBJECT_ID(N'dbo.comms_inbound_review_queue')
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
                        OBJECT_ID(N'dbo.cafeteria_disclosure_consents'),
                        OBJECT_ID(N'dbo.cafeteria_disclosure_agreements'),
                        OBJECT_ID(N'dbo.cafeteria_disclosure_log'),
                        OBJECT_ID(N'dbo.comms_inbound_review_queue')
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
                        FROM dbo.role_permissions AS rp
                        JOIN dbo.roles AS r ON r.id = rp.role_id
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

    private static void assignRole(long userId, String roleKey, Long schoolIdVal) throws SQLException {
        try (Connection c = connect();
                PreparedStatement ps = c.prepareStatement("""
                        INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id, active)
                        SELECT ?, r.id, ?, 1 FROM dbo.roles AS r WHERE r.role_key = ?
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

    private static long insert(String sql) throws SQLException {
        try (Connection c = connect();
                PreparedStatement ps = c.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS)) {
            ps.executeUpdate();
            try (ResultSet rs = ps.getGeneratedKeys()) {
                assertThat(rs.next()).isTrue();
                return rs.getLong(1);
            }
        }
    }

    private static void execute(String sql) throws SQLException {
        try (Connection c = connect(); Statement s = c.createStatement()) {
            s.execute(sql);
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
                "nct-v071", "Nutrition Comms Transport V071 District", Set.of("nct-v071.test"),
                SharedSqlServer.jdbcUrl(db), null,
                SharedSqlServer.username(), SharedSqlServer.password(),
                null, null, TenantDescriptor.STATUS_ACTIVE);
    }
}
