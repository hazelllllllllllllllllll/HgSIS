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
 * Live SQL Server verification for {@code V084__saml_sso_and_pesc_etranscript.sql}:
 * <ul>
 *   <li>Permission dual-sync for {@code security.saml_manage} (2880) and {@code registrar.pesc_export} (2890)
 *       into both {@code dbo.permissions} and {@code dbo.role_permissions};</li>
 *   <li>Widened {@code dbo.auth_identities} CHECK constraints supporting {@code provider = N'saml'} with
 *       required {@code issuer} and {@code subject}, plus nullable {@code dbo.schools.ceeb_code},
 *       {@code dbo.schools.nces_school_id}, and {@code dbo.students.graduation_date};</li>
 *   <li>Both new base tables ({@code dbo.saml_identity_providers}, {@code dbo.pesc_transcript_exports}) using
 *       exact numeric types only (zero FLOAT/REAL), {@code ON DELETE NO ACTION} on every FK, zero RLS policies,
 *       expected indexes, and strict CHECK constraints;</li>
 *   <li>Set-based {@code dbo.record_changes} triggers auditing {@code sp_private_key_ciphertext_sha256} and
 *       {@code sp_key_fingerprint_sha256} only (never raw private key bytes) on {@code dbo.saml_identity_providers}
 *       and full export metadata on {@code dbo.pesc_transcript_exports};</li>
 *   <li>Explicit {@code DENY SELECT, INSERT, UPDATE, DELETE} to {@code sis_query} (SQL error {@code 229})
 *       on both new tables.</li>
 * </ul>
 */
class SamlAndPescMigrationTest {

    private static final int PERMISSION_DENIED = 229;
    private static final Duration TIMEOUT = Duration.ofSeconds(30);
    private static final String SAMPLE_SHA256 =
            "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";
    private static final String SECOND_SHA256 =
            "fedcba9876543210fedcba9876543210fedcba9876543210fedcba9876543210";
    private static final String PLACEHOLDER_CERT =
            "-----BEGIN CERTIFICATE-----\nMIIBTESTCERT\n-----END CERTIFICATE-----";

    private static final HydrogenMigrator MIGRATOR = new HydrogenMigrator();
    private static final SisQueryRunner RUNNER = new SisQueryRunner();

    private static String db;
    private static long schoolId;
    private static long adminUserId;
    private static long studentId;

    @BeforeAll
    static void migrateAndSeed() throws SQLException {
        db = SharedSqlServer.createDatabase("saml_pesc_v084");
        MIGRATOR.migrateDistrict(district(), dataSource());

        long districtId = insert(
                "INSERT INTO dbo.districts (slug, name) VALUES (N'v084-dist', N'V084 SAML and PESC District')");
        schoolId = insert(
                "INSERT INTO dbo.schools (district_id, name) VALUES (" + districtId + ", N'Cedar Ridge High')");
        adminUserId = insert(
                "INSERT INTO dbo.users (email, display_name, status) "
                        + "VALUES (N'admin@v084.test', N'Jordan Admin', N'active')");
        assignRole(adminUserId, "district_admin", null);

        studentId = insert(
                "INSERT INTO dbo.students (school_id, sis_id, first_name, last_name, grade_level, status) "
                        + "VALUES (" + schoolId + ", N'PESC-8401', N'Elena', N'Rivera', N'12', N'active')");
    }

    @AfterAll
    static void tearDown() {
        SharedSqlServer.dropDatabaseQuietly(db);
    }

    @Test
    void permissionsAreDualSyncedIntoPermissionsAndRolePermissions() throws SQLException {
        assertPermission(
                "security.saml_manage",
                "district",
                2880,
                true,
                List.of("district_admin"));

        assertPermission(
                "registrar.pesc_export",
                "enrollment",
                2890,
                false,
                List.of("district_admin", "registrar", "school_admin", "counselor"));
    }

    @Test
    void additiveSchemaExtensionsWidenAuthIdentitiesAndAddSchoolAndStudentColumns() throws SQLException {
        long samlIdentityId = insert("""
                INSERT INTO dbo.auth_identities (user_id, provider, issuer, subject, email)
                VALUES (%d, N'saml', N'https://idp.v084.test/metadata', N'saml-user-001', N'admin@v084.test')
                """.formatted(adminUserId));
        assertThat(samlIdentityId).isPositive();

        // provider = 'saml' with NULL issuer or subject must be rejected
        assertThatThrownBy(() -> insert("""
                INSERT INTO dbo.auth_identities (user_id, provider, issuer, subject, email)
                VALUES (%d, N'saml', NULL, N'saml-user-002', N'admin@v084.test')
                """.formatted(adminUserId)))
                .isInstanceOf(SQLException.class);

        assertThatThrownBy(() -> insert("""
                INSERT INTO dbo.auth_identities (user_id, provider, issuer, subject, email)
                VALUES (%d, N'saml', N'https://idp.v084.test/metadata', NULL, N'admin@v084.test')
                """.formatted(adminUserId)))
                .isInstanceOf(SQLException.class);

        // Additive columns on dbo.schools and dbo.students
        try (Connection c = connect();
                PreparedStatement psSchool = c.prepareStatement(
                        "UPDATE dbo.schools SET ceeb_code = N'230455', nces_school_id = N'260000100123' WHERE id = ?")) {
            psSchool.setLong(1, schoolId);
            assertThat(psSchool.executeUpdate()).isEqualTo(1);
        }
        try (Connection c = connect();
                PreparedStatement psStudent = c.prepareStatement(
                        "UPDATE dbo.students SET graduation_date = '2027-06-05' WHERE id = ?")) {
            psStudent.setLong(1, studentId);
            assertThat(psStudent.executeUpdate()).isEqualTo(1);
        }

        try (Connection c = connect();
                PreparedStatement ps = c.prepareStatement(
                        "SELECT ceeb_code, nces_school_id FROM dbo.schools WHERE id = ?")) {
            ps.setLong(1, schoolId);
            try (ResultSet rs = ps.executeQuery()) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getString("ceeb_code")).isEqualTo("230455");
                assertThat(rs.getString("nces_school_id")).isEqualTo("260000100123");
            }
        }
        try (Connection c = connect();
                PreparedStatement ps = c.prepareStatement(
                        "SELECT graduation_date FROM dbo.students WHERE id = ?")) {
            ps.setLong(1, studentId);
            try (ResultSet rs = ps.executeQuery()) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getDate("graduation_date").toLocalDate().toString()).isEqualTo("2027-06-05");
            }
        }
    }

    @Test
    void schemaEnforcesExactNumericTypesNoDeleteCascadeZeroRlsAndExpectedIndexes() throws SQLException {
        try (Connection c = connect(); Statement s = c.createStatement()) {
            try (ResultSet rs = s.executeQuery("""
                    SELECT COUNT(*)
                    FROM sys.tables
                    WHERE schema_id = SCHEMA_ID(N'dbo')
                      AND name IN (
                          N'saml_identity_providers',
                          N'pesc_transcript_exports'
                      )
                    """)) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getInt(1)).isEqualTo(2);
            }

            try (ResultSet rs = s.executeQuery("""
                    SELECT COUNT(*)
                    FROM sys.columns AS col
                    JOIN sys.types AS t ON t.user_type_id = col.user_type_id
                    WHERE col.object_id IN (
                        OBJECT_ID(N'dbo.saml_identity_providers'),
                        OBJECT_ID(N'dbo.pesc_transcript_exports')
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
                        OBJECT_ID(N'dbo.saml_identity_providers'),
                        OBJECT_ID(N'dbo.pesc_transcript_exports')
                    )
                      AND delete_referential_action <> 0
                    """)) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getInt(1)).isZero();
            }

            try (ResultSet rs = s.executeQuery("""
                    SELECT COUNT(*)
                    FROM sys.foreign_keys
                    WHERE parent_object_id IN (
                        OBJECT_ID(N'dbo.saml_identity_providers'),
                        OBJECT_ID(N'dbo.pesc_transcript_exports')
                    )
                    """)) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getInt(1)).isEqualTo(7);
            }

            try (ResultSet rs = s.executeQuery("SELECT COUNT(*) FROM sys.security_policies")) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getInt(1)).isZero();
            }

            try (ResultSet rs = s.executeQuery("""
                    SELECT name, has_filter
                    FROM sys.indexes
                    WHERE object_id IN (
                        OBJECT_ID(N'dbo.saml_identity_providers'),
                        OBJECT_ID(N'dbo.pesc_transcript_exports')
                    )
                      AND name IN (
                          N'ix_saml_identity_providers_enabled',
                          N'ix_pesc_transcript_exports_student',
                          N'ix_pesc_transcript_exports_school',
                          N'ix_pesc_transcript_exports_transfer'
                      )
                    ORDER BY name
                    """)) {
                List<String> indexes = new ArrayList<>();
                while (rs.next()) {
                    indexes.add(rs.getString("name") + "|" + rs.getBoolean("has_filter"));
                }
                assertThat(indexes).containsExactly(
                        "ix_pesc_transcript_exports_school|false",
                        "ix_pesc_transcript_exports_student|false",
                        "ix_pesc_transcript_exports_transfer|true",
                        "ix_saml_identity_providers_enabled|false");
            }
        }
    }

    @Test
    void checkConstraintsRejectInvalidSamlAndPescRows() {
        // Empty sp_private_key_ciphertext rejected
        assertThatThrownBy(() -> insert("""
                INSERT INTO dbo.saml_identity_providers
                    (registration_slug, display_name, idp_entity_id, idp_sso_url, idp_x509_cert_pem,
                     sp_entity_id, sp_x509_cert_pem, sp_private_key_ciphertext, sp_key_fingerprint_sha256)
                VALUES (N'empty-key', N'Empty Key', N'https://idp.test/e', N'https://idp.test/sso', N'%s',
                        N'https://sp.test/e', N'%s', 0x, N'%s')
                """.formatted(PLACEHOLDER_CERT, PLACEHOLDER_CERT, SAMPLE_SHA256)))
                .isInstanceOf(SQLException.class);

        // Short sp_key_fingerprint_sha256 rejected
        assertThatThrownBy(() -> insert("""
                INSERT INTO dbo.saml_identity_providers
                    (registration_slug, display_name, idp_entity_id, idp_sso_url, idp_x509_cert_pem,
                     sp_entity_id, sp_x509_cert_pem, sp_private_key_ciphertext, sp_key_fingerprint_sha256)
                VALUES (N'short-fp', N'Short FP', N'https://idp.test/e', N'https://idp.test/sso', N'%s',
                        N'https://sp.test/e', N'%s', 0x01020304, N'short')
                """.formatted(PLACEHOLDER_CERT, PLACEHOLDER_CERT)))
                .isInstanceOf(SQLException.class);

        // Invalid export_format rejected
        assertThatThrownBy(() -> insert("""
                INSERT INTO dbo.pesc_transcript_exports
                    (student_id, school_id, export_format, recipient_name, ferpa_exception_code,
                     document_id, pesc_xml_sha256, bundle_size_bytes)
                VALUES (%d, %d, N'invalid_format', N'State University', N'transfer_enrollment',
                        N'DOC-BAD-FMT', N'%s', 1024)
                """.formatted(studentId, schoolId, SAMPLE_SHA256)))
                .isInstanceOf(SQLException.class);

        // Invalid status rejected
        assertThatThrownBy(() -> insert("""
                INSERT INTO dbo.pesc_transcript_exports
                    (student_id, school_id, export_format, recipient_name, ferpa_exception_code,
                     document_id, pesc_xml_sha256, bundle_size_bytes, status)
                VALUES (%d, %d, N'pesc_xml_1_6_0', N'State University', N'transfer_enrollment',
                        N'DOC-BAD-STATUS', N'%s', 1024, N'deleted')
                """.formatted(studentId, schoolId, SAMPLE_SHA256)))
                .isInstanceOf(SQLException.class);

        // Negative bundle_size_bytes rejected
        assertThatThrownBy(() -> insert("""
                INSERT INTO dbo.pesc_transcript_exports
                    (student_id, school_id, export_format, recipient_name, ferpa_exception_code,
                     document_id, pesc_xml_sha256, bundle_size_bytes)
                VALUES (%d, %d, N'parchment_bundle_zip', N'State University', N'parent_consent',
                        N'DOC-NEG-SIZE', N'%s', -1)
                """.formatted(studentId, schoolId, SAMPLE_SHA256)))
                .isInstanceOf(SQLException.class);
    }

    @Test
    void auditTriggersLogPrivateKeyHashOnlyOnSamlAndAuditPescExports() throws Exception {
        byte[] sentinelKeyBytes = "RAW_SAML_SP_PRIVATE_KEY_CIPHERTEXT_SENTINEL".getBytes(StandardCharsets.UTF_8);

        long samlId = new ActorContextConnection(dataSource()).callAs(adminUserId, conn -> {
            long id;
            try (PreparedStatement ps = conn.prepareStatement("""
                    INSERT INTO dbo.saml_identity_providers
                        (registration_slug, display_name, idp_entity_id, idp_sso_url, idp_x509_cert_pem,
                         sp_entity_id, sp_x509_cert_pem, sp_private_key_ciphertext, sp_key_fingerprint_sha256,
                         enabled, created_by_user_id, updated_by_user_id)
                    VALUES (N'okta-audited', N'Okta Audited', N'https://okta.v084.test/idp',
                            N'https://okta.v084.test/sso', ?, N'https://v084.test/saml2/service-provider-metadata/okta-audited',
                            ?, ?, ?, 1, ?, ?)
                    """, Statement.RETURN_GENERATED_KEYS)) {
                ps.setString(1, PLACEHOLDER_CERT);
                ps.setString(2, PLACEHOLDER_CERT);
                ps.setBytes(3, sentinelKeyBytes);
                ps.setString(4, SAMPLE_SHA256);
                ps.setLong(5, adminUserId);
                ps.setLong(6, adminUserId);
                ps.executeUpdate();
                try (ResultSet keys = ps.getGeneratedKeys()) {
                    assertThat(keys.next()).isTrue();
                    id = keys.getLong(1);
                }
            }
            return id;
        });

        Map<String, String> samlAudit = auditedNewValues("saml_identity_providers", samlId, adminUserId);
        assertThat(samlAudit)
                .containsEntry("registration_slug", "okta-audited")
                .containsEntry("display_name", "Okta Audited")
                .containsEntry("sp_key_fingerprint_sha256", SAMPLE_SHA256)
                .containsEntry("enabled", "1")
                .containsKey("sp_private_key_ciphertext_sha256")
                .doesNotContainKey("sp_private_key_ciphertext");
        assertThat(samlAudit.get("sp_private_key_ciphertext_sha256"))
                .matches("^[0-9A-Fa-f]{64}$")
                .doesNotContain("RAW_SAML_SP_PRIVATE_KEY_CIPHERTEXT_SENTINEL");

        long exportId = new ActorContextConnection(dataSource()).callAs(adminUserId, conn -> {
            try (PreparedStatement ps = conn.prepareStatement("""
                    INSERT INTO dbo.pesc_transcript_exports
                        (student_id, school_id, export_format, recipient_name, recipient_ceeb_code,
                         recipient_organization, ferpa_exception_code, document_id, pesc_xml_sha256,
                         bundle_size_bytes, include_official_pdf, status, exported_by_user_id)
                    VALUES (?, ?, N'parchment_bundle_zip', N'University of Michigan', N'1839',
                            N'Office of Undergraduate Admissions', N'transfer_enrollment', N'PESC-DOC-8401', ?,
                            4096, 1, N'generated', ?)
                    """, Statement.RETURN_GENERATED_KEYS)) {
                ps.setLong(1, studentId);
                ps.setLong(2, schoolId);
                ps.setString(3, SECOND_SHA256);
                ps.setLong(4, adminUserId);
                ps.executeUpdate();
                try (ResultSet keys = ps.getGeneratedKeys()) {
                    assertThat(keys.next()).isTrue();
                    return keys.getLong(1);
                }
            }
        });

        Map<String, String> pescAudit = auditedNewValues("pesc_transcript_exports", exportId, adminUserId);
        assertThat(pescAudit)
                .containsEntry("export_format", "parchment_bundle_zip")
                .containsEntry("recipient_name", "University of Michigan")
                .containsEntry("recipient_ceeb_code", "1839")
                .containsEntry("document_id", "PESC-DOC-8401")
                .containsEntry("pesc_xml_sha256", SECOND_SHA256)
                .containsEntry("status", "generated");
    }

    @Test
    void sisQueryIsDeniedBothNewTables() {
        for (String table : List.of(
                "dbo.saml_identity_providers",
                "dbo.pesc_transcript_exports")) {
            SisQueryException denied = catchThrowableOfType(
                    () -> RUNNER.queryAsUser(district(), adminUserId, "SELECT TOP (1) * FROM " + table, TIMEOUT),
                    SisQueryException.class);
            assertThat(denied).as("sis_query denied on %s", table).isNotNull();
            assertThat(sqlErrorCode(denied)).as("SQL error 229 on %s", table).isEqualTo(PERMISSION_DENIED);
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

    private static void assertPermission(
            String key,
            String expectedArea,
            int expectedSortOrder,
            boolean expectedSensitive,
            List<String> expectedRoles) throws SQLException {
        try (Connection c = connect();
                PreparedStatement ps = c.prepareStatement("""
                        SELECT area, sort_order, sensitive
                        FROM dbo.permissions
                        WHERE permission_key COLLATE DATABASE_DEFAULT = ?
                        """)) {
            ps.setString(1, key);
            try (ResultSet rs = ps.executeQuery()) {
                assertThat(rs.next()).as("permission %s exists", key).isTrue();
                assertThat(rs.getString("area")).isEqualTo(expectedArea);
                assertThat(rs.getInt("sort_order")).isEqualTo(expectedSortOrder);
                assertThat(rs.getBoolean("sensitive")).isEqualTo(expectedSensitive);
            }
        }

        List<String> assignedRoles = new ArrayList<>();
        try (Connection c = connect();
                PreparedStatement ps = c.prepareStatement("""
                        SELECT r.role_key
                        FROM dbo.role_permissions AS rp
                        JOIN dbo.roles AS r ON r.id = rp.role_id
                        WHERE rp.permission_key COLLATE DATABASE_DEFAULT = ?
                        ORDER BY r.role_key
                        """)) {
            ps.setString(1, key);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    assignedRoles.add(rs.getString(1));
                }
            }
        }
        assertThat(assignedRoles).containsExactlyInAnyOrderElementsOf(expectedRoles);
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

    private static void assignRole(long userId, String roleKey, Long schoolScope) throws SQLException {
        try (Connection c = connect();
                PreparedStatement ps = c.prepareStatement("""
                        INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id, active)
                        SELECT ?, id, ?, 1 FROM dbo.roles WHERE role_key COLLATE DATABASE_DEFAULT = ?
                        """)) {
            ps.setLong(1, userId);
            if (schoolScope == null) {
                ps.setNull(2, java.sql.Types.BIGINT);
            } else {
                ps.setLong(2, schoolScope);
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
                "v084-dist", "V084 SAML and PESC District", Set.of("v084-dist.test"),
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
