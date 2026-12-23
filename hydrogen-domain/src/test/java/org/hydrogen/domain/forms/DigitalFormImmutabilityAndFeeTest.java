package org.hydrogen.domain.forms;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import com.zaxxer.hikari.HikariDataSource;
import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.lock.AppLockService;
import org.hydrogen.db.migration.HydrogenMigrator;
import org.hydrogen.db.query.SisQueryRunner;
import org.hydrogen.db.query.SisQueryRunner.SisQueryException;
import org.hydrogen.db.test.SharedSqlServer;
import org.hydrogen.domain.fees.FeeAccessService;
import org.hydrogen.domain.fees.FeeLedgerService;
import org.hydrogen.domain.fees.FeeModels.AssessChargeRequest;
import org.hydrogen.domain.fees.FeeModels.AssessChargeResult;
import org.hydrogen.domain.fees.FeeWaiverCipherService;
import org.hydrogen.domain.ferpa.FerpaComplianceService;
import org.hydrogen.domain.forms.DigitalFormModels.AssignmentTrackerView;
import org.hydrogen.domain.forms.DigitalFormModels.CompletionRosterRow;
import org.hydrogen.domain.forms.DigitalFormModels.CreateAssignmentRequest;
import org.hydrogen.domain.forms.DigitalFormModels.CreateTemplateRequest;
import org.hydrogen.domain.forms.DigitalFormModels.FormAssignment;
import org.hydrogen.domain.forms.DigitalFormModels.FormFieldDefinition;
import org.hydrogen.domain.forms.DigitalFormModels.FormSubmission;
import org.hydrogen.domain.forms.DigitalFormModels.FormTemplate;
import org.hydrogen.domain.forms.DigitalFormModels.LocalizedFormCopy;
import org.hydrogen.domain.forms.DigitalFormModels.SubmitSignatureRequest;
import org.hydrogen.domain.forms.DigitalFormModels.UpdateTemplateRequest;
import org.hydrogen.domain.portals.PortalAccessService;
import org.hydrogen.domain.roles.StudentScopeService;
import org.hydrogen.dr.crypto.DistrictEnvelopeCipher;
import org.hydrogen.dr.crypto.KeyEncryptionKey;
import org.hydrogen.dr.crypto.KeyRing;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.springframework.jdbc.core.simple.JdbcClient;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/**
 * Live SQL Server 2022 integration tests for Digital Forms, Field-Trip Slips &amp; E-Signatures
 * ({@code T2-06}, {@code V090}):
 * <ul>
 *   <li>{@code V090} schema invariants (3 tables, exact numerics, zero CASCADE/SET NULL, zero RLS,
 *       unique submission index, dual-seeded permissions {@code 3080–3100}, explicit {@code sis_query}
 *       DENY with SQL error {@code 229} on all 3 tables, and set-based {@code dbo.record_changes}
 *       audit triggers with {@code actor_user_id});</li>
 *   <li>Append-only immutability trigger {@code dbo.trg_digital_form_submissions_immutable} throwing
 *       SQL error {@code 52090} on both {@code UPDATE} and {@code DELETE};</li>
 *   <li>Deterministic SHA-256 canonical snapshot verification, template version freezing, duplicate-sign
 *       rejection, and Fund 25 fee catalog rejection;</li>
 *   <li>Idempotent {@code V028} field-trip fee assessment ({@code form:<assignmentId>:student:<studentId>})
 *       with neutral tracker fee pills and graceful skip when the Fees module is inactive or unwired.</li>
 * </ul>
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class DigitalFormImmutabilityAndFeeTest {

    private static final int SQL_PERMISSION_DENIED = 229;
    private static final int SQL_IMMUTABLE_SUBMISSION = 52090;
    private static final Duration QUERY_TIMEOUT = Duration.ofSeconds(15);
    private static final ZoneId DISTRICT_ZONE = ZoneId.of("America/Detroit");
    private static final SisQueryRunner SIS_QUERY = new SisQueryRunner();
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {};

    private static String dbName;
    private static TenantDescriptor tenant;
    private static HikariDataSource ds;
    private static JdbcClient jdbc;

    private static Clock fixedClock;
    private static DigitalFormAccessService accessService;
    private static DigitalFormTemplateService templateService;
    private static DigitalFormAssignmentService assignmentService;
    private static DigitalFormSubmissionService submissionService;
    private static DigitalFormSubmissionService submissionServiceNoFees;
    private static FeeLedgerService feeLedger;

    private static long schoolA;
    private static long yearId;

    private static long districtAdmin;
    private static long schoolAdmin;

    private static long student1;
    private static long guardian1User;
    private static long guardian1Id;

    private static long student2;
    private static long guardian2User;
    private static long guardian2Id;

    private static long student3;
    private static long student3User;
    private static long guardian3User;
    private static long guardian3Id;

    private static long tripFeeCatalogId;
    private static long fund25CatalogId;

    // Shared across ordered tests.
    private static FormTemplate handbookTemplate;
    private static FormAssignment handbookAssignment;
    private static FormSubmission handbookSubmission;

    @BeforeAll
    static void setUp() {
        dbName = SharedSqlServer.createDatabase("forms_immut");
        tenant = new TenantDescriptor(
                "forms-immut",
                "Cedar Creek Schools",
                Set.of("forms-immut.test"),
                SharedSqlServer.jdbcUrl(dbName),
                null,
                SharedSqlServer.username(),
                SharedSqlServer.password(),
                null,
                null,
                TenantDescriptor.STATUS_ACTIVE);
        new HydrogenMigrator().migrateAllDistricts(List.of(tenant), 1);

        ds = new HikariDataSource();
        ds.setJdbcUrl(SharedSqlServer.jdbcUrl(dbName));
        ds.setUsername(SharedSqlServer.username());
        ds.setPassword(SharedSqlServer.password());
        ds.setMaximumPoolSize(10);
        jdbc = JdbcClient.create(ds);

        LocalDate today = LocalDate.now(DISTRICT_ZONE);
        Instant noonToday = today.atTime(12, 0).atZone(DISTRICT_ZONE).toInstant();
        fixedClock = Clock.fixed(noonToday, DISTRICT_ZONE);

        StudentScopeService scope = new StudentScopeService();
        AppLockService locks = new AppLockService();
        PortalAccessService portalAccess = new PortalAccessService();
        FerpaComplianceService ferpa = new FerpaComplianceService();

        FeeAccessService feeAccess = new FeeAccessService(scope);
        DistrictEnvelopeCipher cipher =
                new DistrictEnvelopeCipher(KeyRing.of(KeyEncryptionKey.generate("kek-v1")));
        FeeWaiverCipherService waiverCipher = new FeeWaiverCipherService(feeAccess, cipher);
        feeLedger = new FeeLedgerService(feeAccess, waiverCipher, locks, portalAccess);

        accessService = new DigitalFormAccessService(scope, fixedClock);
        templateService = new DigitalFormTemplateService(accessService);
        assignmentService = new DigitalFormAssignmentService(
                accessService, templateService, portalAccess, ferpa, fixedClock);
        submissionService = new DigitalFormSubmissionService(
                accessService, templateService, assignmentService, portalAccess, feeLedger, feeAccess, locks, fixedClock);
        submissionServiceNoFees = new DigitalFormSubmissionService(
                accessService, templateService, assignmentService, portalAccess, null, null, locks, fixedClock);

        long districtId = insert(
                "INSERT INTO dbo.districts (slug, name) VALUES (N'forms-immut', N'Cedar Creek Schools')");
        schoolA = insert("INSERT INTO dbo.schools (district_id, name, state_school_code) VALUES ("
                + districtId + ", N'Cedar Creek Elementary', N'08601')");
        yearId = insert("INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) VALUES (N'2026-27', '"
                + today.minusMonths(2) + "', '" + today.plusMonths(8) + "', 1)");

        districtAdmin = userWithRole("dadmin@forms-immut.test", "District Admin", "district_admin", null);
        schoolAdmin = userWithRole("sadmin@forms-immut.test", "Principal Brooks", "school_admin", schoolA);

        // Student 1 + Guardian 1
        guardian1User = insert(
                "INSERT INTO dbo.users (email, display_name, status) VALUES (N'parent1@forms-immut.test', N'Hannah Miller', N'active')");
        guardian1Id = insert(
                "INSERT INTO dbo.guardians (user_id, first_name, last_name, email, phone_mobile, preferred_language) VALUES ("
                        + guardian1User + ", N'Hannah', N'Miller', N'parent1@forms-immut.test', N'+17345550201', N'en')");
        student1 = studentAt(schoolA, yearId, "DF-101", "9960100101", "Owen", "Miller", today.minusYears(11), "5");
        linkGuardian(student1, guardian1Id, "Mother", true, "[]");

        // Student 2 + Guardian 2
        guardian2User = insert(
                "INSERT INTO dbo.users (email, display_name, status) VALUES (N'parent2@forms-immut.test', N'Carlos Vega', N'active')");
        guardian2Id = insert(
                "INSERT INTO dbo.guardians (user_id, first_name, last_name, email, phone_mobile, preferred_language) VALUES ("
                        + guardian2User + ", N'Carlos', N'Vega', N'parent2@forms-immut.test', N'+17345550202', N'es')");
        student2 = studentAt(schoolA, yearId, "DF-102", "9960100102", "Lucia", "Vega", today.minusYears(10), "5");
        linkGuardian(student2, guardian2Id, "Father", true, "[]");

        // Student 3 + Guardian 3 + Student Portal Account (for dual-signer & idempotent fee check)
        guardian3User = insert(
                "INSERT INTO dbo.users (email, display_name, status) VALUES (N'parent3@forms-immut.test', N'Priya Nair', N'active')");
        guardian3Id = insert(
                "INSERT INTO dbo.guardians (user_id, first_name, last_name, email, phone_mobile, preferred_language) VALUES ("
                        + guardian3User + ", N'Priya', N'Nair', N'parent3@forms-immut.test', N'+17345550203', N'en')");
        student3 = studentAt(schoolA, yearId, "DF-103", "9960100103", "Rohan", "Nair", today.minusYears(11), "5");
        linkGuardian(student3, guardian3Id, "Mother", true, "[]");
        student3User = userWithRole("rohan.nair@forms-immut.test", "Rohan Nair", "student", schoolA);
        jdbc.sql("UPDATE dbo.students SET custom_fields_json = ? WHERE id = ?")
                .params("{\"portalUserId\":" + student3User + "}", student3)
                .update();
        jdbc.sql("""
                INSERT INTO dbo.student_portal_accounts (student_id, user_id, email, enabled, provisioned_by_user_id)
                VALUES (?, ?, N'rohan.nair@forms-immut.test', 1, ?)
                """).params(student3, student3User, districtAdmin).update();

        // Seed V028 fee catalog items: valid Fund 11 field-trip fee and prohibited Fund 25 food service item.
        tripFeeCatalogId = insert("""
                INSERT INTO dbo.fee_catalog_items (
                    school_id, item_code, title, fee_category, default_amount,
                    fund_code, gl_revenue_account, active
                ) VALUES (""" + schoolA + """
                , N'TRIP-SCI-2026', N'Science Museum Field Trip', N'field_trip', 25.00,
                    N'11', N'11-0199-0000-000-0000-00000', 1)""");
    }

    @AfterAll
    static void tearDown() {
        if (ds != null) {
            ds.close();
        }
        SharedSqlServer.dropDatabaseQuietly(dbName);
    }

    @Test
    @Order(1)
    void v090SchemaPermissionsSisQueryDenyAndRecordChangesTriggers() throws SQLException {
        List<String> expectedTables = List.of(
                "digital_form_templates",
                "digital_form_assignments",
                "digital_form_submissions");

        try (Connection conn = ds.getConnection(); Statement st = conn.createStatement()) {
            // 1. All 3 V090 base tables exist.
            try (ResultSet rs = st.executeQuery("""
                    SELECT COUNT(*)
                    FROM sys.tables
                    WHERE schema_id = SCHEMA_ID(N'dbo')
                      AND name IN (
                          N'digital_form_templates',
                          N'digital_form_assignments',
                          N'digital_form_submissions'
                      )
                    """)) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getInt(1)).isEqualTo(3);
            }

            // 2. Exact numeric types only (zero FLOAT/REAL).
            try (ResultSet rs = st.executeQuery("""
                    SELECT COUNT(*)
                    FROM sys.columns AS c
                    JOIN sys.types AS t ON t.user_type_id = c.user_type_id
                    WHERE c.object_id IN (
                        OBJECT_ID(N'dbo.digital_form_templates'),
                        OBJECT_ID(N'dbo.digital_form_assignments'),
                        OBJECT_ID(N'dbo.digital_form_submissions')
                    )
                      AND t.name IN (N'float', N'real')
                    """)) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getInt(1)).isZero();
            }

            // 3. Zero ON DELETE CASCADE / SET NULL on any FK.
            try (ResultSet rs = st.executeQuery("""
                    SELECT COUNT(*)
                    FROM sys.foreign_keys
                    WHERE parent_object_id IN (
                        OBJECT_ID(N'dbo.digital_form_templates'),
                        OBJECT_ID(N'dbo.digital_form_assignments'),
                        OBJECT_ID(N'dbo.digital_form_submissions')
                    )
                      AND delete_referential_action <> 0
                    """)) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getInt(1)).isZero();
            }

            // 4. Zero RLS security policies.
            try (ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM sys.security_policies")) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getInt(1)).isZero();
            }

            // 5. Unique index on (assignment_id, student_id, signer_role).
            try (ResultSet rs = st.executeQuery("""
                    SELECT COUNT(*)
                    FROM sys.indexes
                    WHERE object_id = OBJECT_ID(N'dbo.digital_form_submissions')
                      AND is_unique = 1
                      AND name = N'ux_digital_form_submissions_assignment_student_role'
                    """)) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getInt(1)).isEqualTo(1);
            }

            // 6. Explicit DENY for SELECT, INSERT, UPDATE, DELETE to sis_query on all 3 tables (12 grants).
            try (ResultSet rs = st.executeQuery("""
                    SELECT COUNT(*)
                    FROM sys.database_permissions AS dp
                    JOIN sys.database_principals AS pr ON pr.principal_id = dp.grantee_principal_id
                    WHERE pr.name = N'sis_query'
                      AND dp.state = 'D'
                      AND dp.permission_name IN (N'SELECT', N'INSERT', N'UPDATE', N'DELETE')
                      AND dp.major_id IN (
                          OBJECT_ID(N'dbo.digital_form_templates'),
                          OBJECT_ID(N'dbo.digital_form_assignments'),
                          OBJECT_ID(N'dbo.digital_form_submissions')
                      )
                    """)) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getInt(1)).isEqualTo(12);
            }
        }

        // 7. Dual-seeded permissions (sort_order 3080, 3090, 3100) in dbo.permissions and dbo.role_permissions.
        record PermExpectation(String key, int sortOrder, boolean sensitive, int minRoles) {}
        List<PermExpectation> expectedPerms = List.of(
                new PermExpectation("forms.manage", 3080, false, 3),
                new PermExpectation("forms.track", 3090, false, 5),
                new PermExpectation("forms.remind", 3100, true, 3));
        for (PermExpectation pe : expectedPerms) {
            record PermRow(String area, int sortOrder, boolean sensitive) {}
            PermRow row = jdbc.sql("""
                            SELECT area, sort_order, sensitive
                            FROM dbo.permissions
                            WHERE permission_key COLLATE DATABASE_DEFAULT = ?
                            """)
                    .param(pe.key())
                    .query((rs, n) -> new PermRow(
                            rs.getString("area"), rs.getInt("sort_order"), rs.getBoolean("sensitive")))
                    .single();
            assertThat(row.area()).isEqualTo("enrollment");
            assertThat(row.sortOrder()).isEqualTo(pe.sortOrder());
            assertThat(row.sensitive()).isEqualTo(pe.sensitive());

            int rolePermCount = jdbc.sql("""
                            SELECT COUNT(*)
                            FROM dbo.role_permissions
                            WHERE permission_key COLLATE DATABASE_DEFAULT = ?
                            """)
                    .param(pe.key())
                    .query(Integer.class)
                    .single();
            assertThat(rolePermCount)
                    .as("dbo.role_permissions dual-seeded for %s", pe.key())
                    .isGreaterThanOrEqualTo(pe.minRoles());
        }

        // 8. Live sis_query execution is DENIED with SQL Server error 229 on all 3 tables.
        for (String table : expectedTables) {
            SisQueryException denied = catchThrowableOfType(
                    () -> SIS_QUERY.queryAsUser(tenant, districtAdmin, "SELECT TOP (1) * FROM dbo." + table, QUERY_TIMEOUT),
                    SisQueryException.class);
            assertThat(denied).as("sis_query denied on dbo.%s", table).isNotNull();
            assertThat(sqlErrorCode(denied)).as("SQL 229 on dbo.%s", table).isEqualTo(SQL_PERMISSION_DENIED);
        }

        // 9. Mutate all 3 tables through domain services and verify dbo.record_changes captures actor_user_id.
        handbookTemplate = templateService.createTemplate(ds, schoolAdmin, new CreateTemplateRequest(
                schoolA,
                "handbook-2026",
                "handbook",
                "guardian",
                List.of(
                        new FormFieldDefinition("handbook_read", "attestation", true, List.of(), null),
                        new FormFieldDefinition("photo_opt", "yes_no", true, List.of(), null),
                        new FormFieldDefinition("emergency_phone", "emergency_contact", true, List.of(), null)),
                Map.of(
                        "en", new LocalizedFormCopy(
                                "2026-27 Family Handbook Acknowledgment",
                                "Please review the Cedar Creek Elementary Student Handbook and acknowledge receipt.",
                                Map.of(
                                        "handbook_read", "I have reviewed the 2026-27 Student Handbook.",
                                        "photo_opt", "May your student appear in school yearbook photos?",
                                        "emergency_phone", "Daytime emergency phone number"))),
                null));
        assertThat(handbookTemplate.versionNumber()).isEqualTo(1);

        // Updating template copy increments version to 2 and fires UPDATE trigger.
        handbookTemplate = templateService.updateTemplate(ds, schoolAdmin, handbookTemplate.id(),
                new UpdateTemplateRequest(
                        null,
                        null,
                        null,
                        Map.of(
                                "en", new LocalizedFormCopy(
                                        "2026-27 Family Handbook Acknowledgment (Rev 2)",
                                        "Updated handbook copy: please review and sign below.",
                                        Map.of(
                                                "handbook_read", "I have reviewed the 2026-27 Student Handbook.",
                                                "photo_opt", "May your student appear in school yearbook photos?",
                                                "emergency_phone", "Daytime emergency phone number"))),
                        null,
                        true));
        assertThat(handbookTemplate.versionNumber()).isEqualTo(2);

        handbookAssignment = assignmentService.createAssignment(ds, schoolAdmin, new CreateAssignmentRequest(
                handbookTemplate.id(),
                yearId,
                "Fall Handbook Sign-Off",
                "school",
                schoolA,
                null,
                null,
                null,
                null,
                "family",
                null,
                false,
                LocalDate.now(DISTRICT_ZONE).plusDays(14),
                false));
        assertThat(handbookAssignment.status()).isEqualTo("draft");
        assertThat(handbookAssignment.templateVersion()).isEqualTo(2);

        handbookAssignment = assignmentService.publishAssignment(ds, schoolAdmin, handbookAssignment.id());
        assertThat(handbookAssignment.status()).isEqualTo("published");

        handbookSubmission = submissionService.submitSignature(ds, guardian1User, new SubmitSignatureRequest(
                handbookAssignment.id(),
                student1,
                "Hannah Miller",
                "en",
                Map.of(
                        "handbook_read", true,
                        "photo_opt", "yes",
                        "emergency_phone", "734-555-0201"),
                "198.51.100.11",
                "HydrogenTestBrowser/1.0"));

        try (Connection conn = ds.getConnection()) {
            assertAuditPresent(conn, "digital_form_templates", handbookTemplate.id(), schoolAdmin, "INSERT");
            assertAuditPresent(conn, "digital_form_templates", handbookTemplate.id(), schoolAdmin, "UPDATE");
            assertAuditPresent(conn, "digital_form_assignments", handbookAssignment.id(), schoolAdmin, "INSERT");
            assertAuditPresent(conn, "digital_form_assignments", handbookAssignment.id(), schoolAdmin, "UPDATE");
            assertAuditPresent(conn, "digital_form_submissions", handbookSubmission.id(), guardian1User, "INSERT");
        }
    }

    @Test
    @Order(2)
    void submissionImmutabilityTriggerThrows52090OnUpdateAndDelete() throws SQLException {
        long submissionId = handbookSubmission.id();
        String originalSignedName = handbookSubmission.signedName();
        String originalDigest = handbookSubmission.contentSha256();

        try (Connection conn = ds.getConnection()) {
            // 1. Direct UPDATE must fail with THROW 52090.
            SQLException updateEx = catchThrowableOfType(() -> {
                try (PreparedStatement ps = conn.prepareStatement(
                        "UPDATE dbo.digital_form_submissions SET signed_name = N'Tampered Signer' WHERE id = ?")) {
                    ps.setLong(1, submissionId);
                    ps.executeUpdate();
                }
            }, SQLException.class);
            assertThat((Throwable) updateEx).as("UPDATE rejected by immutability trigger").isNotNull();
            assertThat(sqlErrorCode(updateEx)).isEqualTo(SQL_IMMUTABLE_SUBMISSION);
            assertThat(updateEx.getMessage()).containsIgnoringCase("digital_form_submissions is immutable");

            // 2. Direct DELETE must fail with THROW 52090.
            SQLException deleteEx = catchThrowableOfType(() -> {
                try (PreparedStatement ps = conn.prepareStatement(
                        "DELETE FROM dbo.digital_form_submissions WHERE id = ?")) {
                    ps.setLong(1, submissionId);
                    ps.executeUpdate();
                }
            }, SQLException.class);
            assertThat((Throwable) deleteEx).as("DELETE rejected by immutability trigger").isNotNull();
            assertThat(sqlErrorCode(deleteEx)).isEqualTo(SQL_IMMUTABLE_SUBMISSION);
            assertThat(deleteEx.getMessage()).containsIgnoringCase("digital_form_submissions is immutable");
        }

        // 3. Original row remains completely intact.
        record SubCheck(String signedName, String sha256) {}
        SubCheck persisted = jdbc.sql("""
                        SELECT signed_name, content_sha256
                        FROM dbo.digital_form_submissions
                        WHERE id = ?
                        """)
                .param(submissionId)
                .query((rs, n) -> new SubCheck(rs.getString("signed_name"), rs.getString("content_sha256")))
                .single();
        assertThat(persisted.signedName()).isEqualTo(originalSignedName);
        assertThat(persisted.sha256()).isEqualTo(originalDigest);
    }

    @Test
    @Order(3)
    void sha256CanonicalSnapshotVerificationDuplicateSignRejectionAndFund25Guard() {
        // 1. Stored content_sha256 is 64 lowercase hex chars matching canonical digest recomputation.
        assertThat(handbookSubmission.contentSha256()).matches("^[0-9a-f]{64}$");
        String recomputed = DigitalFormSubmissionService.computeContentSha256(
                handbookSubmission.signedSnapshotJson(),
                handbookSubmission.signerRole(),
                handbookSubmission.signerUserId(),
                handbookSubmission.signedName(),
                handbookSubmission.signedAt());
        assertThat(recomputed).isEqualTo(handbookSubmission.contentSha256());

        // Altering signer name changes the SHA-256 digest.
        String tampered = DigitalFormSubmissionService.computeContentSha256(
                handbookSubmission.signedSnapshotJson(),
                handbookSubmission.signerRole(),
                handbookSubmission.signerUserId(),
                handbookSubmission.signedName() + " Jr.",
                handbookSubmission.signedAt());
        assertThat(tampered).isNotEqualTo(handbookSubmission.contentSha256());

        // 2. Canonical snapshot JSON captures frozen template copy, responses, signer & student metadata.
        Map<String, Object> snapshot = JSON.readValue(handbookSubmission.signedSnapshotJson(), MAP_TYPE);
        assertThat(snapshot.get("templateKey")).isEqualTo("handbook-2026");
        assertThat(((Number) snapshot.get("templateVersion")).intValue()).isEqualTo(2);
        assertThat(snapshot.get("localizedTitle")).isEqualTo("2026-27 Family Handbook Acknowledgment (Rev 2)");
        assertThat(snapshot.get("localizedBody")).isEqualTo("Updated handbook copy: please review and sign below.");
        assertThat(snapshot.get("signedName")).isEqualTo("Hannah Miller");
        assertThat(snapshot.get("signedLanguage")).isEqualTo("en");
        assertThat(snapshot.get("signerIp")).isEqualTo("198.51.100.11");
        assertThat(((Number) snapshot.get("studentId")).longValue()).isEqualTo(student1);
        assertThat(snapshot.get("studentSisId")).isEqualTo("DF-101");
        assertThat(snapshot.get("studentDisplayName")).isEqualTo("Owen Miller");
        @SuppressWarnings("unchecked")
        Map<String, Object> frozenResponses = (Map<String, Object>) snapshot.get("responses");
        assertThat(frozenResponses)
                .containsEntry("handbook_read", true)
                .containsEntry("photo_opt", "yes")
                .containsEntry("emergency_phone", "734-555-0201");

        // Updating the live template to v3 must NOT alter the frozen submission snapshot or assignment version.
        FormTemplate v3 = templateService.updateTemplate(ds, schoolAdmin, handbookTemplate.id(),
                new UpdateTemplateRequest(
                        null,
                        null,
                        null,
                        Map.of(
                                "en", new LocalizedFormCopy(
                                        "2026-27 Family Handbook Acknowledgment (Rev 3)",
                                        "Completely new revision 3 body.",
                                        Map.of(
                                                "handbook_read", "I have reviewed Rev 3.",
                                                "photo_opt", "Photo permission?",
                                                "emergency_phone", "Emergency phone"))),
                        null,
                        true));
        assertThat(v3.versionNumber()).isEqualTo(3);

        FormSubmission reloaded = submissionService.findSubmissionForStaff(ds, schoolAdmin, handbookSubmission.id())
                .orElseThrow();
        assertThat(reloaded.templateVersion()).isEqualTo(2);
        assertThat(reloaded.signedSnapshotJson()).contains("Rev 2").doesNotContain("Rev 3");
        assertThat(reloaded.contentSha256()).isEqualTo(handbookSubmission.contentSha256());

        // 3. Duplicate submission for the same (assignmentId, studentId, signerRole) is rejected cleanly.
        assertThatThrownBy(() -> submissionService.submitSignature(ds, guardian1User, new SubmitSignatureRequest(
                handbookAssignment.id(),
                student1,
                "Hannah Miller",
                "en",
                Map.of(
                        "handbook_read", true,
                        "photo_opt", "yes",
                        "emergency_phone", "734-555-0201"),
                "198.51.100.11",
                "HydrogenTestBrowser/1.0")))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("already been signed");

        // 4. Fund 25 (Food Service) fee catalog items are blocked at the database CHECK constraint level
        //    (ck_fee_cat_no_fund25) so Fund 25 can never be linked to digital forms or assignments.
        assertThatThrownBy(() -> insert("""
                INSERT INTO dbo.fee_catalog_items (
                    school_id, item_code, title, fee_category, default_amount,
                    fund_code, gl_revenue_account, active
                ) VALUES (""" + schoolA + """
                , N'MEAL-F25', N'Food Service Meal Fee', N'other', 10.00,
                    N'25', N'25-0161-0000-000-0000-00000', 1)"""))
                .hasMessageContaining("ck_fee_cat_no_fund25");
    }

    @Test
    @Order(4)
    void idempotentV028FieldTripFeeAssessmentAndGracefulSkipWhenFeesModuleInactive() {
        // Ensure Fees module is active before field-trip fee assessment.
        jdbc.sql("UPDATE dbo.district_modules SET enabled = 1 WHERE module_key COLLATE DATABASE_DEFAULT = N'fees'")
                .update();
        assertThat(submissionService.isFeesModuleActive(ds)).isTrue();

        FormTemplate tripTemplate = templateService.createTemplate(ds, schoolAdmin, new CreateTemplateRequest(
                schoolA,
                "science-museum-trip",
                "field_trip",
                "both",
                List.of(
                        new FormFieldDefinition("trip_permission", "attestation", true, List.of(), null),
                        new FormFieldDefinition("lunch_choice", "select", true, List.of("Bag lunch", "School sack lunch"), "Bag lunch"),
                        new FormFieldDefinition("emergency_contact", "emergency_contact", true, List.of(), null)),
                Map.of(
                        "en", new LocalizedFormCopy(
                                "Science Museum Field Trip Permission Slip",
                                "Grade 5 students will visit the Science Museum on Friday. Trip fee is $25.00.",
                                Map.of(
                                        "trip_permission", "I give permission for my student to attend.",
                                        "lunch_choice", "Lunch preference",
                                        "emergency_contact", "Emergency contact name and phone"))),
                tripFeeCatalogId));

        FormAssignment tripAssignment = assignmentService.createAssignment(ds, schoolAdmin, new CreateAssignmentRequest(
                tripTemplate.id(),
                yearId,
                "Grade 5 Science Museum Trip",
                "school",
                schoolA,
                null,
                null,
                null,
                null,
                "both",
                tripFeeCatalogId,
                true,
                LocalDate.now(DISTRICT_ZONE).plusDays(21),
                true));

        // 1. Guardian 3 signs for Student 3 -> posts V028 field-trip obligation with deterministic idempotency key.
        FormSubmission g3Sub = submissionService.submitSignature(ds, guardian3User, new SubmitSignatureRequest(
                tripAssignment.id(),
                student3,
                "Priya Nair",
                "en",
                Map.of(
                        "trip_permission", true,
                        "lunch_choice", "Bag lunch",
                        "emergency_contact", "Priya Nair 734-555-0203"),
                "198.51.100.13",
                "HydrogenTestBrowser/1.0"));

        assertThat(g3Sub.feeObligationId()).isNotNull().isPositive();
        assertThat(g3Sub.feeSyncStatus()).isEqualTo(DigitalFormModels.FEE_SYNC_POSTED);

        String expectedKey = DigitalFormSubmissionService.idempotencyKeyForFormFee(tripAssignment.id(), student3);
        assertThat(expectedKey).isEqualTo("form:" + tripAssignment.id() + ":student:" + student3);

        record ObligationRow(long id, String fundCode, String category, BigDecimal assessed, BigDecimal remaining, String status) {}
        ObligationRow obligation = jdbc.sql("""
                        SELECT id, fund_code, fee_category, assessed_amount, remaining_balance, status
                        FROM dbo.fee_student_obligations
                        WHERE idempotency_key COLLATE DATABASE_DEFAULT = ?
                        """)
                .param(expectedKey)
                .query((rs, n) -> new ObligationRow(
                        rs.getLong("id"),
                        rs.getString("fund_code"),
                        rs.getString("fee_category"),
                        rs.getBigDecimal("assessed_amount"),
                        rs.getBigDecimal("remaining_balance"),
                        rs.getString("status")))
                .single();
        assertThat(obligation.id()).isEqualTo(g3Sub.feeObligationId());
        assertThat(obligation.fundCode()).isEqualTo("11");
        assertThat(obligation.category()).isEqualTo("field_trip");
        assertThat(obligation.assessed()).isEqualByComparingTo("25.00");
        assertThat(obligation.remaining()).isEqualByComparingTo("25.00");
        assertThat(obligation.status()).isEqualTo("open");

        BigDecimal accountBalance = jdbc.sql("SELECT current_balance FROM dbo.fee_student_accounts WHERE student_id = ?")
                .param(student3).query(BigDecimal.class).single();
        assertThat(accountBalance).isEqualByComparingTo("25.00");

        // 2. Idempotency proof: minor student co-signing AND repeating FeeLedgerService.assessCharge with
        //    the identical form:<assignmentId>:student:<studentId> key NEVER creates a duplicate obligation!
        FormSubmission s3Sub = submissionService.submitSignature(ds, student3User, new SubmitSignatureRequest(
                tripAssignment.id(),
                student3,
                "Rohan Nair",
                "en",
                Map.of(
                        "trip_permission", true,
                        "lunch_choice", "Bag lunch",
                        "emergency_contact", "Priya Nair 734-555-0203"),
                "198.51.100.13",
                "HydrogenTestBrowser/1.0"));
        assertThat(s3Sub.signerRole()).isEqualTo("student");
        assertThat(s3Sub.feeObligationId()).isNull();

        AssessChargeResult duplicateAttempt = feeLedger.assessCharge(ds, schoolAdmin, new AssessChargeRequest(
                student3,
                tripFeeCatalogId,
                null,
                "Duplicate field trip post",
                tripAssignment.dueOn(),
                null,
                null,
                null,
                "FORM-" + tripAssignment.id(),
                expectedKey,
                false));
        assertThat(duplicateAttempt.duplicateSkipped()).isTrue();
        assertThat(duplicateAttempt.obligationId()).isEqualTo(g3Sub.feeObligationId());

        int obligationCount = jdbc.sql("""
                        SELECT COUNT(*)
                        FROM dbo.fee_student_obligations
                        WHERE idempotency_key COLLATE DATABASE_DEFAULT = ?
                        """)
                .param(expectedKey).query(Integer.class).single();
        assertThat(obligationCount).isEqualTo(1);
        BigDecimal balanceAfterDup = jdbc.sql("SELECT current_balance FROM dbo.fee_student_accounts WHERE student_id = ?")
                .param(student3).query(BigDecimal.class).single();
        assertThat(balanceAfterDup).isEqualByComparingTo("25.00");

        // 3. Tracker displays strictly neutral "open" -> "paid" fee pills after balance is cleared.
        AssignmentTrackerView trackerOpen = assignmentService.loadTracker(ds, schoolAdmin, tripAssignment.id(), null, null);
        CompletionRosterRow student3RowOpen = trackerOpen.rows().stream()
                .filter(r -> r.studentId() == student3)
                .findFirst()
                .orElseThrow();
        assertThat(student3RowOpen.isSigned()).isTrue();
        assertThat(student3RowOpen.feeStatus()).isEqualTo(DigitalFormModels.FEE_STATUS_OPEN);
        assertThat(student3RowOpen.feePillLabel()).isEqualTo("Fee Open");

        jdbc.sql("""
                UPDATE dbo.fee_student_obligations
                SET paid_amount = 25.00, remaining_balance = 0.00, status = N'paid'
                WHERE id = ?
                """).param(g3Sub.feeObligationId()).update();

        AssignmentTrackerView trackerPaid = assignmentService.loadTracker(ds, schoolAdmin, tripAssignment.id(), null, null);
        CompletionRosterRow student3RowPaid = trackerPaid.rows().stream()
                .filter(r -> r.studentId() == student3)
                .findFirst()
                .orElseThrow();
        assertThat(student3RowPaid.feeStatus()).isEqualTo(DigitalFormModels.FEE_STATUS_PAID);
        assertThat(student3RowPaid.feePillLabel()).isEqualTo("Fee Paid");

        // 4. Graceful skip when dbo.district_modules('fees') = 0: signing succeeds with zero fee obligation.
        jdbc.sql("UPDATE dbo.district_modules SET enabled = 0 WHERE module_key COLLATE DATABASE_DEFAULT = N'fees'")
                .update();
        try {
            assertThat(submissionService.isFeesModuleActive(ds)).isFalse();
            FormSubmission g2Sub = submissionService.submitSignature(ds, guardian2User, new SubmitSignatureRequest(
                    tripAssignment.id(),
                    student2,
                    "Carlos Vega",
                    "es",
                    Map.of(
                            "trip_permission", true,
                            "lunch_choice", "School sack lunch",
                            "emergency_contact", "Carlos Vega 734-555-0202"),
                    "198.51.100.12",
                    "HydrogenTestBrowser/1.0"));
            assertThat(g2Sub.id()).isPositive();
            assertThat(g2Sub.feeObligationId()).isNull();
            assertThat(g2Sub.feeSyncStatus()).isEqualTo(DigitalFormModels.FEE_SYNC_MODULE_INACTIVE);

            int student2Obligations = jdbc.sql(
                            "SELECT COUNT(*) FROM dbo.fee_student_obligations WHERE student_id = ?")
                    .param(student2).query(Integer.class).single();
            assertThat(student2Obligations).isZero();
        } finally {
            jdbc.sql("UPDATE dbo.district_modules SET enabled = 1 WHERE module_key COLLATE DATABASE_DEFAULT = N'fees'")
                    .update();
        }

        // 5. Graceful skip when FeeLedgerService is not wired (null) even with module flag enabled.
        assertThat(submissionServiceNoFees.isFeesModuleActive(ds)).isFalse();
        FormSubmission g1Sub = submissionServiceNoFees.submitSignature(ds, guardian1User, new SubmitSignatureRequest(
                tripAssignment.id(),
                student1,
                "Hannah Miller",
                "en",
                Map.of(
                        "trip_permission", true,
                        "lunch_choice", "Bag lunch",
                        "emergency_contact", "Hannah Miller 734-555-0201"),
                "198.51.100.11",
                "HydrogenTestBrowser/1.0"));
        assertThat(g1Sub.id()).isPositive();
        assertThat(g1Sub.feeObligationId()).isNull();
        assertThat(g1Sub.feeSyncStatus()).isEqualTo(DigitalFormModels.FEE_SYNC_MODULE_INACTIVE);

        int student1Obligations = jdbc.sql(
                        "SELECT COUNT(*) FROM dbo.fee_student_obligations WHERE student_id = ?")
                .param(student1).query(Integer.class).single();
        assertThat(student1Obligations).isZero();
    }

    // ---- Helpers -------------------------------------------------------------------------------------------

    private static void assertAuditPresent(
            Connection conn, String tableName, long recordId, long expectedActor, String operation)
            throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT COUNT(*)
                FROM dbo.record_changes
                WHERE table_name = ? AND record_id = ? AND actor_user_id = ? AND operation = ?
                """)) {
            ps.setString(1, tableName);
            ps.setLong(2, recordId);
            ps.setLong(3, expectedActor);
            ps.setString(4, operation);
            try (ResultSet rs = ps.executeQuery()) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getInt(1))
                        .as("record_changes %s rows for %s#%d by actor %d", operation, tableName, recordId, expectedActor)
                        .isGreaterThanOrEqualTo(1);
            }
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

    private static long userWithRole(String email, String displayName, String roleKey, Long schoolId) {
        long uid = insert("INSERT INTO dbo.users (email, display_name, status) VALUES (N'"
                + email + "', N'" + displayName + "', N'active')");
        jdbc.sql("""
                INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id, active)
                SELECT ?, r.id, ?, 1 FROM dbo.roles r WHERE r.role_key = ?
                """).params(uid, schoolId, roleKey).update();
        if (schoolId != null) {
            jdbc.sql("INSERT INTO dbo.user_school_scopes (user_id, school_id) VALUES (?, ?)")
                    .params(uid, schoolId).update();
        }
        return uid;
    }

    private static long studentAt(
            long schoolId, long schoolYearId, String sisId, String uic,
            String first, String last, LocalDate birthDate, String gradeLevel) {
        long sid = insert("INSERT INTO dbo.students (school_id, sis_id, uic, state_student_id, first_name, last_name, birth_date, grade_level, status) VALUES ("
                + schoolId + ", N'" + sisId + "', N'" + uic + "', N'" + uic + "', N'"
                + first + "', N'" + last + "', '" + birthDate + "', N'" + gradeLevel + "', N'active')");
        jdbc.sql("""
                INSERT INTO dbo.enrollments (student_id, school_id, school_year_id, grade_level, start_date, is_primary, enrollment_role, fte, status)
                VALUES (?, ?, ?, ?, ?, 1, N'home', 1.00, N'active')
                """)
                .params(sid, schoolId, schoolYearId, gradeLevel, java.sql.Date.valueOf(LocalDate.now(DISTRICT_ZONE).minusMonths(2)))
                .update();
        return sid;
    }

    private static void linkGuardian(
            long studentId, long guardianId, String relationship, boolean educationalRights, String flagsJson) {
        jdbc.sql("""
                INSERT INTO dbo.student_guardians (student_id, guardian_id, relationship, educational_rights, lives_with, flags_json)
                VALUES (?, ?, ?, ?, 1, ?)
                """).params(studentId, guardianId, relationship, educationalRights, flagsJson).update();
    }

    private static long insert(String sql) {
        return jdbc.sql(sql + "; SELECT CAST(SCOPE_IDENTITY() AS BIGINT);").query(Long.class).single();
    }
}
