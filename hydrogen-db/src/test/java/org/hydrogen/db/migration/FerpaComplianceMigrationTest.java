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
 * Live SQL Server verification for {@code V061__ferpa_disclosures_directory_optout_and_custody_audit.sql}:
 * <ul>
 *   <li>Dual-synced permissions {@code ferpa.disclosures_manage} (2560),
 *       {@code ferpa.directory_optout_manage} (2570), and {@code students.custody_flags_manage} (2580);</li>
 *   <li>Exact numeric types only and {@code ON DELETE NO ACTION} on all foreign keys across the 4 new tables;</li>
 *   <li>Seeded {@code dbo.district_directory_info_uses} rows (8 default uses) and column expansions on
 *       {@code dbo.students} ({@code is_postsecondary_eligible}) and {@code dbo.student_guardians}
 *       ({@code court_order_reference}, {@code court_order_expires_on});</li>
 *   <li>Immutability trigger {@code dbo.trg_ferpa_disclosure_logs_immutable} throwing SQL error {@code 51030}
 *       on both {@code UPDATE} and {@code DELETE};</li>
 *   <li>Set-based {@code dbo.trg_student_guardians_record_changes} audit trigger writing {@code dbo.record_changes}
 *       with {@code actor_user_id};</li>
 *   <li>Explicit {@code DENY SELECT, INSERT, UPDATE, DELETE} to {@code sis_query} (SQL error {@code 229}) on
 *       all 4 new base tables.</li>
 * </ul>
 */
class FerpaComplianceMigrationTest {

    private static final int PERMISSION_DENIED = 229;
    private static final int FERPA_LOG_IMMUTABLE = 51030;
    private static final Duration TIMEOUT = Duration.ofSeconds(30);

    private static final HydrogenMigrator MIGRATOR = new HydrogenMigrator();
    private static final SisQueryRunner RUNNER = new SisQueryRunner();

    private static String db;
    private static long adminId;
    private static long studentId;
    private static long guardianId;

    @BeforeAll
    static void migrateAndSeed() throws SQLException {
        db = SharedSqlServer.createDatabase("ferpa_v061");
        MIGRATOR.migrateDistrict(district(), dataSource());

        long districtId = insert("INSERT INTO dbo.districts (slug, name) VALUES (N'ferpa-v061', N'FERPA Test District')");
        long schoolId = insert("INSERT INTO dbo.schools (district_id, name) VALUES (" + districtId + ", N'Maple Grove High')");
        adminId = insert("INSERT INTO dbo.users (email, display_name, status) "
                + "VALUES (N'admin@v061.test', N'Jordan Admin', N'active')");
        assignRole(adminId, "district_admin", null);

        studentId = insert("INSERT INTO dbo.students (school_id, sis_id, first_name, last_name, grade_level, status) "
                + "VALUES (" + schoolId + ", N'F-6101', N'Avery', N'Kim', N'12', N'active')");
        guardianId = insert("INSERT INTO dbo.guardians (first_name, last_name, email) "
                + "VALUES (N'Taylor', N'Kim', N'taylor.kim@v061.test')");
    }

    @AfterAll
    static void tearDown() {
        SharedSqlServer.dropDatabaseQuietly(db);
    }

    @Test
    void permissionsAreDualSyncedAndDirectoryUsesAreSeeded() throws SQLException {
        assertPermission("ferpa.disclosures_manage", 2560, "district_admin", "registrar", "school_admin");
        assertPermission("ferpa.directory_optout_manage", 2570,
                "district_admin", "registrar", "school_admin", "attendance_clerk");
        assertPermission("students.custody_flags_manage", 2580, "district_admin", "registrar", "school_admin");

        List<String> useKeys = new ArrayList<>();
        try (Connection c = connect();
                PreparedStatement ps = c.prepareStatement(
                        "SELECT use_key FROM dbo.district_directory_info_uses WHERE is_active = 1 ORDER BY sort_order");
                ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                useKeys.add(rs.getString(1));
            }
        }
        assertThat(useKeys).containsExactly(
                "yearbook",
                "honor_roll",
                "athletics_programs",
                "graduation_programs",
                "student_photos",
                "district_news_social",
                "military_recruiters",
                "higher_ed_recruiters");
    }

    @Test
    void schemaEnforcesExactTypesNoCascadeAndExpandedColumns() throws SQLException {
        List<String> tables = List.of(
                "dbo.ferpa_disclosure_logs",
                "dbo.district_directory_info_uses",
                "dbo.student_directory_opt_outs",
                "dbo.annual_privacy_notices");

        try (Connection c = connect(); Statement s = c.createStatement()) {
            for (String table : tables) {
                try (ResultSet rs = s.executeQuery("""
                        SELECT COUNT(*)
                        FROM sys.columns AS col
                        JOIN sys.types AS t ON t.user_type_id = col.user_type_id
                        WHERE col.object_id = OBJECT_ID(N'""" + table + """
                        ')
                          AND t.name IN (N'float', N'real')
                        """)) {
                    assertThat(rs.next()).isTrue();
                    assertThat(rs.getInt(1)).as("No float/real columns on " + table).isZero();
                }

                try (ResultSet rs = s.executeQuery("""
                        SELECT COUNT(*)
                        FROM sys.foreign_keys
                        WHERE parent_object_id = OBJECT_ID(N'""" + table + """
                        ')
                          AND delete_referential_action <> 0
                        """)) {
                    assertThat(rs.next()).isTrue();
                    assertThat(rs.getInt(1)).as("ON DELETE NO ACTION on " + table).isZero();
                }
            }

            try (ResultSet rs = s.executeQuery("""
                    SELECT COL_LENGTH(N'dbo.students', N'is_postsecondary_eligible'),
                           COL_LENGTH(N'dbo.student_guardians', N'court_order_reference'),
                           COL_LENGTH(N'dbo.student_guardians', N'court_order_expires_on')
                    """)) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getObject(1)).isNotNull();
                assertThat(rs.getObject(2)).isNotNull();
                assertThat(rs.getObject(3)).isNotNull();
            }
        }
    }

    @Test
    void ferpaDisclosureLogsAreImmutableWithError51030() throws SQLException {
        long logId;
        try (Connection c = connect();
                PreparedStatement ps = c.prepareStatement("""
                        INSERT INTO dbo.ferpa_disclosure_logs
                            (student_id, disclosed_by_user_id, recipient_party, recipient_organization,
                             ferpa_exception_code, legitimate_interest_basis, record_categories_json,
                             redisclosure_notice_included, source_action)
                        VALUES (?, ?, N'Receiving Registrar', N'Northside Public Schools',
                                N'transfer_enrollment', N'Transfer of cumulative record upon enrollment',
                                N'["transcript","attendance"]', 1, N'records_transfer')
                        """, Statement.RETURN_GENERATED_KEYS)) {
            ps.setLong(1, studentId);
            ps.setLong(2, adminId);
            ps.executeUpdate();
            try (ResultSet keys = ps.getGeneratedKeys()) {
                assertThat(keys.next()).isTrue();
                logId = keys.getLong(1);
            }
        }
        assertThat(logId).isPositive();

        SQLException updateErr = catchThrowableOfType(() -> {
            try (Connection c = connect();
                    PreparedStatement ps = c.prepareStatement(
                            "UPDATE dbo.ferpa_disclosure_logs SET recipient_party = N'Tampered' WHERE id = ?")) {
                ps.setLong(1, logId);
                ps.executeUpdate();
            }
        }, SQLException.class);
        assertThat((Throwable) updateErr).isNotNull();
        assertThat(updateErr.getErrorCode()).isEqualTo(FERPA_LOG_IMMUTABLE);

        SQLException deleteErr = catchThrowableOfType(() -> {
            try (Connection c = connect();
                    PreparedStatement ps = c.prepareStatement(
                            "DELETE FROM dbo.ferpa_disclosure_logs WHERE id = ?")) {
                ps.setLong(1, logId);
                ps.executeUpdate();
            }
        }, SQLException.class);
        assertThat((Throwable) deleteErr).isNotNull();
        assertThat(deleteErr.getErrorCode()).isEqualTo(FERPA_LOG_IMMUTABLE);
    }

    @Test
    void studentGuardiansAuditTriggerWritesRecordChangesWithActor() throws Exception {
        long linkId = new ActorContextConnection(dataSource()).callAs(adminId, conn -> {
            long id;
            try (PreparedStatement ps = conn.prepareStatement("""
                    INSERT INTO dbo.student_guardians
                        (student_id, guardian_id, relationship, educational_rights, lives_with, flags_json)
                    VALUES (?, ?, N'Mother', 1, 1, N'[]')
                    """, Statement.RETURN_GENERATED_KEYS)) {
                ps.setLong(1, studentId);
                ps.setLong(2, guardianId);
                ps.executeUpdate();
                try (ResultSet keys = ps.getGeneratedKeys()) {
                    assertThat(keys.next()).isTrue();
                    id = keys.getLong(1);
                }
            }

            try (PreparedStatement ps = conn.prepareStatement("""
                    UPDATE dbo.student_guardians
                    SET flags_json = N'["custody_restricted","do_not_release"]',
                        court_order_reference = N'Case #2026-DM-4412',
                        court_order_expires_on = '2028-06-30',
                        updated_at = SYSUTCDATETIME()
                    WHERE id = ?
                    """)) {
                ps.setLong(1, id);
                ps.executeUpdate();
            }
            return id;
        });

        boolean sawFlagsUpdate = false;
        boolean sawCourtOrderRef = false;
        try (Connection c = connect();
                PreparedStatement ps = c.prepareStatement("""
                        SELECT operation, column_name, old_value, new_value, actor_user_id
                        FROM dbo.record_changes
                        WHERE table_name = N'student_guardians'
                          AND record_id = ?
                        """)) {
            ps.setLong(1, linkId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    assertThat(rs.getLong("actor_user_id")).isEqualTo(adminId);
                    String op = rs.getString("operation");
                    String col = rs.getString("column_name");
                    if ("UPDATE".equals(op) && "flags_json".equals(col)) {
                        sawFlagsUpdate = true;
                        assertThat(rs.getString("old_value")).isEqualTo("[]");
                        assertThat(rs.getString("new_value")).contains("custody_restricted");
                    }
                    if ("UPDATE".equals(op) && "court_order_reference".equals(col)) {
                        sawCourtOrderRef = true;
                        assertThat(rs.getString("new_value")).isEqualTo("Case #2026-DM-4412");
                    }
                }
            }
        }
        assertThat(sawFlagsUpdate).isTrue();
        assertThat(sawCourtOrderRef).isTrue();
    }

    @Test
    void sisQueryIsDeniedAllFourNewTables() {
        for (String table : List.of(
                "dbo.ferpa_disclosure_logs",
                "dbo.district_directory_info_uses",
                "dbo.student_directory_opt_outs",
                "dbo.annual_privacy_notices")) {
            SisQueryException denied = catchThrowableOfType(
                    () -> RUNNER.queryAsUser(district(), adminId, "SELECT TOP (1) * FROM " + table, TIMEOUT),
                    SisQueryException.class);
            assertThat(denied).as("sis_query denied on " + table).isNotNull();
            assertThat(sqlErrorCode(denied)).as("SQL error 229 on " + table).isEqualTo(PERMISSION_DENIED);
        }
    }

    private static void assertPermission(String key, int expectedSortOrder, String... expectedRoles)
            throws SQLException {
        try (Connection c = connect();
                PreparedStatement ps = c.prepareStatement("""
                        SELECT area, sort_order
                        FROM dbo.permissions
                        WHERE permission_key = ?
                        """)) {
            ps.setString(1, key);
            try (ResultSet rs = ps.executeQuery()) {
                assertThat(rs.next()).as("permission exists: " + key).isTrue();
                assertThat(rs.getString("area")).isEqualTo("enrollment");
                assertThat(rs.getInt("sort_order")).isEqualTo(expectedSortOrder);
            }
        }

        List<String> roles = new ArrayList<>();
        try (Connection c = connect();
                PreparedStatement ps = c.prepareStatement("""
                        SELECT r.role_key
                        FROM dbo.role_permissions AS rp
                        JOIN dbo.roles AS r ON r.id = rp.role_id
                        WHERE rp.permission_key = ?
                        ORDER BY r.role_key
                        """)) {
            ps.setString(1, key);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    roles.add(rs.getString(1));
                }
            }
        }
        assertThat(roles).containsExactlyInAnyOrder(expectedRoles);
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
                "ferpa-v061", "FERPA Test District", Set.of("ferpa-v061.test"),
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
