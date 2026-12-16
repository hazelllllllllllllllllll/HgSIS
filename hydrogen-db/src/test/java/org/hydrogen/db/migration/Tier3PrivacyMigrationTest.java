package org.hydrogen.db.migration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import java.nio.charset.StandardCharsets;
import java.sql.CallableStatement;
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
 * Live SQL Server verification for {@code V062__acp_safe_addresses_and_sealed_tier3b_compartments.sql}:
 * <ul>
 *   <li>Permission dual-sync ({@code sort_order} 2590–2620) with {@code state_reporting.cepi_xml_export}
 *       restricted to {@code district_admin} only;</li>
 *   <li>{@code dbo.households} Michigan ACP &amp; shelter safe-address columns, CHECK constraint, and
 *       SHA-256-only ciphertext audit logging;</li>
 *   <li>{@code transportation.confidential_eligible} revoked from {@code district_admin} and
 *       {@code transportation_coordinator}, retained by {@code student_stability_liaison}, and
 *       {@code restricted.transport_confidential_v} accessible to {@code student_stability_liaison}
 *       ({@code reach = 'none'}) while enforcing {@code sis_ai_mode = 0};</li>
 *   <li>{@code dbo.cepi_collection_student_snapshots} trigger redacting {@code homeless_flag};</li>
 *   <li>34 CFR 106.45 {@code dbo.trg_title_ix_role_separation} throwing SQL error {@code 51031};</li>
 *   <li>SHA-256-only audit triggers, exact numeric types, zero {@code ON DELETE CASCADE}, and
 *       {@code sis_query} SQL error {@code 229} denials on all 4 new Tier-3B base tables.</li>
 * </ul>
 */
class Tier3PrivacyMigrationTest {

    private static final int PERMISSION_DENIED = 229;
    private static final int TITLE_IX_ROLE_SEPARATION = 51031;
    private static final Duration TIMEOUT = Duration.ofSeconds(30);

    private static final HydrogenMigrator MIGRATOR = new HydrogenMigrator();
    private static final SisQueryRunner RUNNER = new SisQueryRunner();

    private static final List<String> TIER3B_TABLES = List.of(
            "dbo.title_ix_cases",
            "dbo.title_ix_case_roles",
            "dbo.threat_assessment_cases",
            "dbo.juvenile_justice_notices");

    private static String db;
    private static long schoolId;
    private static long schoolYearId;
    private static long adminUserId;
    private static long schoolAdminUserId;
    private static long coordinatorUserId;
    private static long liaisonUserId;
    private static long investigatorUserId;
    private static long appealUserId;
    private static long studentId;

    @BeforeAll
    static void migrateAndSeed() throws SQLException {
        db = SharedSqlServer.createDatabase("tier3_privacy_v062");
        MIGRATOR.migrateDistrict(district(), dataSource());

        long districtId = insert("INSERT INTO dbo.districts (slug, name) VALUES (N'priv-v062', N'Privacy V062 District')");
        schoolId = insert("INSERT INTO dbo.schools (district_id, name, state_school_code) VALUES ("
                + districtId + ", N'Riverbend High School', N'06201')");
        schoolYearId = insert("INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) "
                + "VALUES (N'2026-27', '2026-08-25', '2027-06-15', 1)");

        adminUserId = createUser("admin@v062.test", "Avery DistrictAdmin");
        schoolAdminUserId = createUser("sadmin@v062.test", "Morgan SchoolAdmin");
        coordinatorUserId = createUser("coord@v062.test", "Jordan Coordinator");
        liaisonUserId = createUser("liaison@v062.test", "Sam StabilityLiaison");
        investigatorUserId = createUser("inv@v062.test", "Taylor Investigator");
        appealUserId = createUser("appeal@v062.test", "Casey Reviewer");

        assignRole(adminUserId, "district_admin", null);
        assignRole(schoolAdminUserId, "school_admin", schoolId);
        assignRole(coordinatorUserId, "transportation_coordinator", null);
        assignRole(liaisonUserId, "student_stability_liaison", null);
        assignRole(investigatorUserId, "school_admin", schoolId);
        assignRole(appealUserId, "school_admin", schoolId);

        studentId = insert("""
                INSERT INTO dbo.students
                    (school_id, sis_id, state_student_id, uic, first_name, last_name, birth_date, grade_level, status)
                VALUES (%d, N'P62-1001', N'9620001001', N'9620001001', N'Maya', N'Lin', '2011-03-14', N'10', N'active')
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
    void permissionsAreDualSyncedAndCepiXmlExportExcludesRegistrarAndSpedDirector() throws SQLException {
        List<String> rows = new ArrayList<>();
        try (Connection c = connect();
                Statement s = c.createStatement();
                ResultSet rs = s.executeQuery("""
                        SELECT permission_key, area, default_role_keys, sort_order
                        FROM dbo.permissions
                        WHERE sort_order BETWEEN 2590 AND 2620
                        ORDER BY sort_order
                        """)) {
            while (rs.next()) {
                rows.add(rs.getString("permission_key") + "|" + rs.getString("area")
                        + "|" + rs.getString("default_role_keys")
                        + "|" + rs.getInt("sort_order"));
            }
        }
        assertThat(rows).containsExactly(
                "state_reporting.cepi_xml_export|state_data|district_admin|2590",
                "tier3.title_ix_manage|support|district_admin|2600",
                "tier3.threat_assessment_manage|support|district_admin,school_admin|2610",
                "tier3.juvenile_justice_manage|support|district_admin,school_admin|2620");

        assertThat(roleHasPermission("district_admin", "state_reporting.cepi_xml_export")).isTrue();
        assertThat(roleHasPermission("registrar", "state_reporting.cepi_xml_export")).isFalse();
        assertThat(roleHasPermission("sped_director", "state_reporting.cepi_xml_export")).isFalse();
        assertThat(roleHasPermission("teacher", "state_reporting.cepi_xml_export")).isFalse();

        assertThat(roleHasPermission("district_admin", "tier3.title_ix_manage")).isTrue();
        assertThat(roleHasPermission("school_admin", "tier3.title_ix_manage")).isFalse();

        assertThat(roleHasPermission("district_admin", "tier3.threat_assessment_manage")).isTrue();
        assertThat(roleHasPermission("school_admin", "tier3.threat_assessment_manage")).isTrue();
        assertThat(roleHasPermission("registrar", "tier3.threat_assessment_manage")).isFalse();

        assertThat(roleHasPermission("district_admin", "tier3.juvenile_justice_manage")).isTrue();
        assertThat(roleHasPermission("school_admin", "tier3.juvenile_justice_manage")).isTrue();
        assertThat(roleHasPermission("teacher", "tier3.juvenile_justice_manage")).isFalse();
    }

    @Test
    void householdsSupportMichiganAcpSafeAddressColumnsAndSha256OnlyAudit() throws Exception {
        byte[] sealedAddress = "SIMULATED_AES256GCM_ACTUAL_ADDR_BLOB".getBytes(StandardCharsets.UTF_8);
        long householdId = new ActorContextConnection(dataSource()).callAs(adminUserId, conn -> {
            try (PreparedStatement ps = conn.prepareStatement("""
                    INSERT INTO dbo.households (
                        street_line_1, city, state_code, postal_code,
                        address_confidentiality_mode, acp_participant_id,
                        actual_address_ciphertext, actual_address_key_version
                    )
                    VALUES (N'PO Box 30001', N'Lansing', N'MI', N'48909', N'acp_substitute', N'MI-ACP-9001', ?, 1)
                    """, Statement.RETURN_GENERATED_KEYS)) {
                ps.setBytes(1, sealedAddress);
                ps.executeUpdate();
                try (ResultSet keys = ps.getGeneratedKeys()) {
                    assertThat(keys.next()).isTrue();
                    return keys.getLong(1);
                }
            }
        });

        try (Connection c = connect();
                PreparedStatement ps = c.prepareStatement("""
                        SELECT address_confidentiality_mode, acp_participant_id,
                               actual_address_ciphertext, actual_address_key_version
                        FROM dbo.households
                        WHERE id = ?
                        """)) {
            ps.setLong(1, householdId);
            try (ResultSet rs = ps.executeQuery()) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getString("address_confidentiality_mode")).isEqualTo("acp_substitute");
                assertThat(rs.getString("acp_participant_id")).isEqualTo("MI-ACP-9001");
                assertThat(rs.getBytes("actual_address_ciphertext")).isEqualTo(sealedAddress);
                assertThat(rs.getInt("actual_address_key_version")).isEqualTo(1);
            }
        }

        // Default mode is 'standard'; invalid mode rejected by CHECK constraint.
        long defaultHhId = insert("INSERT INTO dbo.households (street_line_1, city, state_code, postal_code) "
                + "VALUES (N'100 Oak St', N'Dearborn', N'MI', N'48124')");
        try (Connection c = connect();
                PreparedStatement ps = c.prepareStatement("SELECT address_confidentiality_mode FROM dbo.households WHERE id = ?")) {
            ps.setLong(1, defaultHhId);
            try (ResultSet rs = ps.executeQuery()) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getString(1)).isEqualTo("standard");
            }
        }

        assertThatThrownBy(() -> execute("""
                INSERT INTO dbo.households (street_line_1, address_confidentiality_mode)
                VALUES (N'999 Bad Mode', N'unrecognized_mode')
                """)).isInstanceOf(SQLException.class);

        // Audit trigger logs SHA-256 hex digest only for actual_address_ciphertext (never raw bytes/plaintext).
        List<String> cols = new ArrayList<>();
        List<String> vals = new ArrayList<>();
        try (Connection c = connect();
                PreparedStatement ps = c.prepareStatement("""
                        SELECT column_name, new_value
                        FROM dbo.record_changes
                        WHERE table_name = N'households' AND record_id = ?
                        """)) {
            ps.setLong(1, householdId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    cols.add(rs.getString("column_name"));
                    String val = rs.getString("new_value");
                    if (val != null) {
                        vals.add(val);
                    }
                    if ("actual_address_ciphertext_sha256".equals(rs.getString("column_name"))) {
                        assertThat(val).matches("^[0-9A-F]{64}$");
                    }
                }
            }
        }
        assertThat(cols).contains("address_confidentiality_mode", "acp_participant_id", "actual_address_ciphertext_sha256");
        assertThat(vals).noneMatch(v -> v.contains("SIMULATED_AES256GCM"));
    }

    @Test
    void transportConfidentialPermissionRevokedFromAdminAndCoordinatorAndViewAllowsStabilityLiaison() throws SQLException {
        assertThat(roleHasPermission("district_admin", "transportation.confidential_eligible")).isFalse();
        assertThat(roleHasPermission("transportation_coordinator", "transportation.confidential_eligible")).isFalse();
        assertThat(roleHasPermission("student_stability_liaison", "transportation.confidential_eligible")).isTrue();

        long arrangementId = insert("""
                INSERT INTO dbo.transport_confidential_arrangements (
                    student_id, school_year_id, program_type, school_of_origin_id,
                    arrangement_type, effective_from, status, notes_ciphertext, kek_version
                )
                VALUES (%d, %d, N'mckinney_vento', %d, N'rideshare_cab', '2026-09-01', N'active',
                        N'{"v":2,"ct":"sealed"}', N'kek-v1')
                """.formatted(studentId, schoolYearId, schoolId));

        TenantDescriptor tenant = district();

        // student_stability_liaison (reach = 'none') sees the row when sis_ai_mode = 0!
        SisQueryResult liaisonRes = RUNNER.queryAsUser(
                tenant, liaisonUserId,
                "SELECT arrangement_id, program_type, has_ciphertext FROM restricted.transport_confidential_v WHERE arrangement_id = " + arrangementId,
                TIMEOUT);
        assertThat(liaisonRes.rows()).hasSize(1);
        assertThat(liaisonRes.rows().getFirst().get("program_type")).isEqualTo("mckinney_vento");

        // Under sis_ai_mode = 1, even student_stability_liaison gets 0 rows!
        assertThat(countRowsAsSisQuery(
                liaisonUserId, true,
                "SELECT COUNT(*) FROM restricted.transport_confidential_v WHERE arrangement_id = " + arrangementId))
                .isZero();

        // district_admin and transportation_coordinator see 0 rows (permission revoked).
        assertThat(RUNNER.queryAsUser(
                tenant, adminUserId,
                "SELECT arrangement_id FROM restricted.transport_confidential_v", TIMEOUT).rows()).isEmpty();
        assertThat(RUNNER.queryAsUser(
                tenant, coordinatorUserId,
                "SELECT arrangement_id FROM restricted.transport_confidential_v", TIMEOUT).rows()).isEmpty();
    }

    @Test
    void cepiSnapshotAuditTriggerNeverWritesHomelessFlagToRecordChanges() throws Exception {
        long runId = insert("""
                INSERT INTO dbo.cepi_collection_runs
                    (school_year_id, collection_type, status, district_eem_code, record_count)
                VALUES (%d, N'fall_general', N'draft', N'82140', 1)
                """.formatted(schoolYearId));

        long snapId = new ActorContextConnection(dataSource()).callAs(adminUserId, conn -> {
            try (PreparedStatement ps = conn.prepareStatement("""
                    INSERT INTO dbo.cepi_collection_student_snapshots
                        (run_id, student_id, uic, building_eem_code, grade_code, fte_claimed,
                         econ_disadv, sped_flag, el_flag, homeless_flag)
                    VALUES (?, ?, N'9620001001', N'06201', N'10', 1.00, 1, 0, 0, 1)
                    """, Statement.RETURN_GENERATED_KEYS)) {
                ps.setLong(1, runId);
                ps.setLong(2, studentId);
                ps.executeUpdate();
                try (ResultSet keys = ps.getGeneratedKeys()) {
                    assertThat(keys.next()).isTrue();
                    return keys.getLong(1);
                }
            }
        });

        List<String> auditedCols = auditColumns("cepi_collection_student_snapshots", snapId, adminUserId);
        assertThat(auditedCols).contains("grade_code", "uic");
        assertThat(auditedCols).doesNotContain("homeless_flag");
    }

    @Test
    void titleIxRoleSeparationTriggerEnforces34Cfr10645WithError51031AndSha256AuditsWork() throws Exception {
        byte[] titleIxCipher = "SEALED_TITLE_IX_BYTES_V1".getBytes(StandardCharsets.UTF_8);
        byte[] threatCipher = "SEALED_THREAT_BYTES_V1".getBytes(StandardCharsets.UTF_8);
        byte[] juvCipher = "SEALED_JUVENILE_BYTES_V1".getBytes(StandardCharsets.UTF_8);

        long caseId = new ActorContextConnection(dataSource()).callAs(adminUserId, conn -> {
            try (PreparedStatement ps = conn.prepareStatement("""
                    INSERT INTO dbo.title_ix_cases
                        (case_number, school_id, opened_on, status, sealed_payload_ciphertext, key_version, created_by_user_id)
                    VALUES (N'TIX-2026-001', ?, '2026-09-15', N'intake', ?, 1, ?)
                    """, Statement.RETURN_GENERATED_KEYS)) {
                ps.setLong(1, schoolId);
                ps.setBytes(2, titleIxCipher);
                ps.setLong(3, adminUserId);
                ps.executeUpdate();
                try (ResultSet keys = ps.getGeneratedKeys()) {
                    assertThat(keys.next()).isTrue();
                    return keys.getLong(1);
                }
            }
        });

        // Distinct users holding coordinator, decision_maker, and appeal_reviewer succeed.
        long coordRoleId = new ActorContextConnection(dataSource()).callAs(adminUserId, conn -> {
            try (PreparedStatement ps = conn.prepareStatement("""
                    INSERT INTO dbo.title_ix_case_roles (case_id, user_id, role_kind)
                    VALUES (?, ?, N'coordinator')
                    """, Statement.RETURN_GENERATED_KEYS)) {
                ps.setLong(1, caseId);
                ps.setLong(2, adminUserId);
                ps.executeUpdate();
                try (ResultSet keys = ps.getGeneratedKeys()) {
                    assertThat(keys.next()).isTrue();
                    return keys.getLong(1);
                }
            }
        });
        insert("INSERT INTO dbo.title_ix_case_roles (case_id, user_id, role_kind) VALUES ("
                + caseId + ", " + schoolAdminUserId + ", N'decision_maker')");
        insert("INSERT INTO dbo.title_ix_case_roles (case_id, user_id, role_kind) VALUES ("
                + caseId + ", " + appealUserId + ", N'appeal_reviewer')");

        // Same user holding coordinator AND decision_maker MUST throw 51031!
        SQLException coordAndDm = catchThrowableOfType(
                () -> execute("INSERT INTO dbo.title_ix_case_roles (case_id, user_id, role_kind) VALUES ("
                        + caseId + ", " + adminUserId + ", N'decision_maker')"),
                SQLException.class);
        assertThat((Throwable) coordAndDm).isNotNull();
        assertThat(coordAndDm.getErrorCode()).isEqualTo(TITLE_IX_ROLE_SEPARATION);

        // Same user holding decision_maker AND investigator MUST throw 51031!
        SQLException dmAndInv = catchThrowableOfType(
                () -> execute("INSERT INTO dbo.title_ix_case_roles (case_id, user_id, role_kind) VALUES ("
                        + caseId + ", " + schoolAdminUserId + ", N'investigator')"),
                SQLException.class);
        assertThat((Throwable) dmAndInv).isNotNull();
        assertThat(dmAndInv.getErrorCode()).isEqualTo(TITLE_IX_ROLE_SEPARATION);

        // Distinct investigator succeeds.
        insert("INSERT INTO dbo.title_ix_case_roles (case_id, user_id, role_kind) VALUES ("
                + caseId + ", " + investigatorUserId + ", N'investigator')");

        // Threat assessment & juvenile justice inserts audit SHA-256 hex digest only.
        long threatId = new ActorContextConnection(dataSource()).callAs(adminUserId, conn -> {
            try (PreparedStatement ps = conn.prepareStatement("""
                    INSERT INTO dbo.threat_assessment_cases
                        (school_id, subject_student_id, opened_on, risk_level, status, sealed_payload_ciphertext, key_version, created_by_user_id)
                    VALUES (?, ?, '2026-09-16', N'moderate', N'open', ?, 1, ?)
                    """, Statement.RETURN_GENERATED_KEYS)) {
                ps.setLong(1, schoolId);
                ps.setLong(2, studentId);
                ps.setBytes(3, threatCipher);
                ps.setLong(4, adminUserId);
                ps.executeUpdate();
                try (ResultSet keys = ps.getGeneratedKeys()) {
                    assertThat(keys.next()).isTrue();
                    return keys.getLong(1);
                }
            }
        });

        long noticeId = new ActorContextConnection(dataSource()).callAs(adminUserId, conn -> {
            try (PreparedStatement ps = conn.prepareStatement("""
                    INSERT INTO dbo.juvenile_justice_notices
                        (school_id, student_id, received_on, court_reference, retain_until_on, status, sealed_payload_ciphertext, key_version, created_by_user_id)
                    VALUES (?, ?, '2026-09-17', N'WC-2026-JUV-88', '2028-06-30', N'active', ?, 1, ?)
                    """, Statement.RETURN_GENERATED_KEYS)) {
                ps.setLong(1, schoolId);
                ps.setLong(2, studentId);
                ps.setBytes(3, juvCipher);
                ps.setLong(4, adminUserId);
                ps.executeUpdate();
                try (ResultSet keys = ps.getGeneratedKeys()) {
                    assertThat(keys.next()).isTrue();
                    return keys.getLong(1);
                }
            }
        });

        assertSha256OnlyAudit("title_ix_cases", caseId, adminUserId, "SEALED_TITLE_IX");
        assertThat(auditColumns("title_ix_case_roles", coordRoleId, adminUserId))
                .contains("case_id", "user_id", "role_kind");
        assertSha256OnlyAudit("threat_assessment_cases", threatId, adminUserId, "SEALED_THREAT");
        assertSha256OnlyAudit("juvenile_justice_notices", noticeId, adminUserId, "SEALED_JUVENILE");
    }

    @Test
    void sisQueryIsDeniedAllFourTier3bTablesAndSchemaUsesExactNumericsZeroCascade() throws SQLException {
        for (String tableName : TIER3B_TABLES) {
            SisQueryException denied = catchThrowableOfType(
                    () -> RUNNER.queryAsUser(district(), adminUserId, "SELECT TOP (1) * FROM " + tableName, TIMEOUT),
                    SisQueryException.class);
            assertThat(denied).as("sis_query must be denied on " + tableName).isNotNull();
            assertThat(denied.getCause()).isInstanceOf(SQLException.class);
            assertThat(((SQLException) denied.getCause()).getErrorCode()).isEqualTo(PERMISSION_DENIED);
        }

        try (Connection c = connect(); Statement s = c.createStatement()) {
            try (ResultSet rs = s.executeQuery("""
                    SELECT COUNT(*)
                    FROM sys.columns col
                    JOIN sys.types t ON t.user_type_id = col.user_type_id
                    WHERE col.object_id IN (
                        OBJECT_ID(N'dbo.title_ix_cases'),
                        OBJECT_ID(N'dbo.title_ix_case_roles'),
                        OBJECT_ID(N'dbo.threat_assessment_cases'),
                        OBJECT_ID(N'dbo.juvenile_justice_notices')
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
                        OBJECT_ID(N'dbo.title_ix_cases'),
                        OBJECT_ID(N'dbo.title_ix_case_roles'),
                        OBJECT_ID(N'dbo.threat_assessment_cases'),
                        OBJECT_ID(N'dbo.juvenile_justice_notices')
                    )
                      AND delete_referential_action <> 0
                    """)) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getInt(1)).isZero();
            }
        }
    }

    private static void assertSha256OnlyAudit(
            String tableName, long recordId, long expectedActor, String forbiddenSubstring) throws SQLException {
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
                    if ("sealed_payload_ciphertext_sha256".equals(col)) {
                        sawSha = true;
                        assertThat(newVal).matches("^[0-9A-F]{64}$");
                    }
                }
            }
        }
        assertThat(sawSha).as("SHA-256 digest audited for " + tableName).isTrue();
    }

    private static int countRowsAsSisQuery(long userId, boolean aiMode, String sql) throws SQLException {
        try (Connection conn = connect()) {
            try (PreparedStatement ps = conn.prepareStatement("EXECUTE AS USER = N'sis_query'")) {
                ps.execute();
            }
            try (CallableStatement cs = conn.prepareCall("{call sys.sp_set_session_context(?, ?)}")) {
                cs.setString(1, "sis_user_id");
                cs.setLong(2, userId);
                cs.execute();
                if (aiMode) {
                    cs.setString(1, "sis_ai_mode");
                    cs.setInt(2, 1);
                    cs.execute();
                }
            }
            try (PreparedStatement q = conn.prepareStatement(sql); ResultSet rs = q.executeQuery()) {
                assertThat(rs.next()).isTrue();
                return rs.getInt(1);
            } finally {
                try (PreparedStatement revert = conn.prepareStatement("REVERT")) {
                    revert.execute();
                }
            }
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
                "priv-v062", "Privacy V062 District", Set.of("priv-v062.test"),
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
