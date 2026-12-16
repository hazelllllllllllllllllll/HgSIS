package org.hydrogen.domain.privacy;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.time.LocalDate;
import java.util.List;
import java.util.Set;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.migration.HydrogenMigrator;
import org.hydrogen.db.test.SharedSqlServer;
import org.hydrogen.domain.privacy.HouseholdAddressPolicy.AddressConfidentialityMode;
import org.hydrogen.domain.privacy.HouseholdAddressPolicy.SafeAddress;
import org.hydrogen.domain.privacy.Tier3ConfidentialCompartmentService.CreateJuvenileJusticeNoticeRequest;
import org.hydrogen.domain.privacy.Tier3ConfidentialCompartmentService.CreateThreatAssessmentRequest;
import org.hydrogen.domain.privacy.Tier3ConfidentialCompartmentService.CreateTitleIxCaseRequest;
import org.hydrogen.domain.privacy.Tier3ConfidentialCompartmentService.JuvenileJusticeNoticeDetail;
import org.hydrogen.domain.privacy.Tier3ConfidentialCompartmentService.ThreatAssessmentDetail;
import org.hydrogen.domain.privacy.Tier3ConfidentialCompartmentService.Tier3AccessDeniedException;
import org.hydrogen.domain.privacy.Tier3ConfidentialCompartmentService.TitleIxCaseDetail;
import org.hydrogen.domain.privacy.Tier3ConfidentialCompartmentService.TitleIxRoleSeparationException;
import org.hydrogen.dr.crypto.DistrictEnvelopeCipher;
import org.hydrogen.dr.crypto.EnvelopeCryptoException;
import org.hydrogen.dr.crypto.KeyEncryptionKey;
import org.hydrogen.dr.crypto.KeyRing;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

/**
 * Live SQL Server integration tests for {@link Tier3ConfidentialCompartmentService} and
 * {@link HouseholdAddressPolicy} ({@code V062}):
 * <ul>
 *   <li>AES-256-GCM sealed payload encryption/decryption for Title IX, Threat Assessment, and Juvenile Justice;</li>
 *   <li>Strict RBAC &amp; school-scope enforcement ({@code tier3.title_ix_manage},
 *       {@code tier3.threat_assessment_manage}, {@code tier3.juvenile_justice_manage});</li>
 *   <li>34 CFR § 106.45 Title IX role separation enforcement (trigger error 51031);</li>
 *   <li>Cross-row / cross-table / cross-district AAD tamper protection ({@link EnvelopeCryptoException});</li>
 *   <li>Zero plaintext leakage in raw database bytes or {@code dbo.record_changes};</li>
 *   <li>Michigan ACP ({@code MCL 780.851}) and shelter-suppressed address resolution.</li>
 * </ul>
 */
class Tier3ConfidentialCompartmentServiceTest {

    private static final String DISTRICT_SLUG = "oakridge-tier3";

    private static String dbName;
    private static DriverManagerDataSource ds;
    private static JdbcClient jdbc;
    private static Tier3ConfidentialCompartmentService service;

    private static long schoolA;
    private static long schoolB;
    private static long districtAdminId;
    private static long schoolAdminAId;
    private static long schoolAdminBId;
    private static long registrarId;
    private static long teacherId;
    private static long studentA;

    @BeforeAll
    static void setUp() throws SQLException {
        dbName = SharedSqlServer.createDatabase("tier3_compartments");
        String url = SharedSqlServer.jdbcUrl(dbName);
        ds = new DriverManagerDataSource(url, SharedSqlServer.username(), SharedSqlServer.password());

        TenantDescriptor tenant = new TenantDescriptor(
                DISTRICT_SLUG, "Oakridge Tier3 District", Set.of("oakridge-tier3.test"),
                url, null, SharedSqlServer.username(), SharedSqlServer.password(),
                null, null, TenantDescriptor.STATUS_ACTIVE);
        new HydrogenMigrator().migrateDistrict(tenant, ds);

        jdbc = JdbcClient.create(ds);
        long districtId = insert("INSERT INTO dbo.districts (slug, name) VALUES (N'oakridge-tier3', N'Oakridge Tier3 District')");
        schoolA = insert("INSERT INTO dbo.schools (district_id, name, state_school_code) VALUES ("
                + districtId + ", N'Oakridge High', N'06210')");
        schoolB = insert("INSERT INTO dbo.schools (district_id, name, state_school_code) VALUES ("
                + districtId + ", N'Cedar Middle', N'06220')");

        districtAdminId = createUserWithRole("admin@t3.test", "Avery DistrictAdmin", "district_admin", null);
        schoolAdminAId = createUserWithRole("sadmin-a@t3.test", "Jordan PrincipalA", "school_admin", schoolA);
        schoolAdminBId = createUserWithRole("sadmin-b@t3.test", "Taylor PrincipalB", "school_admin", schoolB);
        registrarId = createUserWithRole("reg@t3.test", "Riley Registrar", "registrar", schoolA);
        teacherId = createUserWithRole("teacher@t3.test", "Casey Teacher", "teacher", schoolA);

        studentA = insert("""
                INSERT INTO dbo.students
                    (school_id, sis_id, state_student_id, uic, first_name, last_name, birth_date, grade_level, status)
                VALUES (%d, N'T3-101', N'9621000101', N'9621000101', N'Noah', N'Patel', '2011-05-20', N'10', N'active')
                """.formatted(schoolA));

        DistrictEnvelopeCipher cipher = new DistrictEnvelopeCipher(
                KeyRing.of(KeyEncryptionKey.generate("kek-v1")));
        service = new Tier3ConfidentialCompartmentService(cipher);
    }

    @AfterAll
    static void tearDown() {
        SharedSqlServer.dropDatabaseQuietly(dbName);
    }

    @Test
    void householdAddressPolicyHandlesStandardAcpSubstituteAndShelterSuppression() {
        SafeAddress std = HouseholdAddressPolicy.resolveForExternalExport(
                AddressConfidentialityMode.STANDARD, "123 Maple St", "Dearborn", "MI", "48124");
        assertThat(std.suppressed()).isFalse();
        assertThat(std.street()).isEqualTo("123 Maple St");
        assertThat(std.city()).isEqualTo("Dearborn");

        SafeAddress acp = HouseholdAddressPolicy.resolveForExternalExport(
                AddressConfidentialityMode.ACP_SUBSTITUTE, "PO Box 30001", "Lansing", "MI", "48909");
        assertThat(acp.suppressed()).isFalse();
        assertThat(acp.effectiveMode()).isEqualTo(AddressConfidentialityMode.ACP_SUBSTITUTE);
        assertThat(acp.street()).isEqualTo("PO Box 30001");

        SafeAddress shelterMode = HouseholdAddressPolicy.resolveForExternalExport(
                AddressConfidentialityMode.SHELTER_SUPPRESSED, "777 Safe Haven Ct", "Dearborn", "MI", "48124");
        assertThat(shelterMode.suppressed()).isTrue();
        assertThat(shelterMode.street()).isEmpty();
        assertThat(shelterMode.city()).isEmpty();
        assertThat(shelterMode.state()).isEmpty();
        assertThat(shelterMode.zip()).isEmpty();

        SafeAddress shelterCase = HouseholdAddressPolicy.resolveHouseholdAddress(
                AddressConfidentialityMode.STANDARD, "777 Safe Haven Ct", "Dearborn", "MI", "48124", true);
        assertThat(shelterCase.suppressed()).isTrue();
        assertThat(shelterCase.street()).isEmpty();
    }

    @Test
    void titleIxCompartmentEncryptsEnforcesRbacRoleSeparationAndAadBinding() {
        String secretNarrative = "SEALED_TITLE_IX_INTERVIEW_NOTES_CONFIDENTIAL_42";

        // school_admin and teacher lack tier3.title_ix_manage.
        assertThatThrownBy(() -> service.createTitleIxCase(ds, DISTRICT_SLUG, schoolAdminAId,
                new CreateTitleIxCaseRequest("TIX-DENIED", schoolA, LocalDate.of(2026, 9, 10), "intake", secretNarrative)))
                .isInstanceOf(Tier3AccessDeniedException.class);
        assertThatThrownBy(() -> service.listTitleIxCases(ds, teacherId, schoolA))
                .isInstanceOf(Tier3AccessDeniedException.class);

        // district_admin creates, lists, and decrypts.
        TitleIxCaseDetail created = service.createTitleIxCase(ds, DISTRICT_SLUG, districtAdminId,
                new CreateTitleIxCaseRequest("TIX-2026-100", schoolA, LocalDate.of(2026, 9, 10), "intake", secretNarrative));
        assertThat(created.sealedPayloadPlaintext()).isEqualTo(secretNarrative);
        assertThat(service.listTitleIxCases(ds, districtAdminId, schoolA))
                .extracting(Tier3ConfidentialCompartmentService.TitleIxCaseSummary::caseNumber)
                .contains("TIX-2026-100");

        // Raw DB ciphertext and dbo.record_changes NEVER contain plaintext!
        byte[] rawCipher = jdbc.sql("SELECT sealed_payload_ciphertext FROM dbo.title_ix_cases WHERE id = ?")
                .param(created.id()).query(byte[].class).single();
        assertThat(new String(rawCipher, StandardCharsets.UTF_8)).doesNotContain("SEALED_TITLE_IX");
        Integer leaked = jdbc.sql("""
                        SELECT COUNT(*) FROM dbo.record_changes
                        WHERE table_name = N'title_ix_cases' AND record_id = ?
                          AND (new_value LIKE N'%SEALED_TITLE_IX%' OR old_value LIKE N'%SEALED_TITLE_IX%')
                        """).param(created.id()).query(Integer.class).single();
        assertThat(leaked).isZero();

        // Role separation (34 CFR 106.45): distinct roles succeed; coordinator + decision_maker on same user throws!
        service.assignTitleIxRole(ds, districtAdminId, created.id(), districtAdminId, "coordinator");
        service.assignTitleIxRole(ds, districtAdminId, created.id(), schoolAdminAId, "decision_maker");
        service.assignTitleIxRole(ds, districtAdminId, created.id(), schoolAdminBId, "appeal_reviewer");

        assertThatThrownBy(() -> service.assignTitleIxRole(ds, districtAdminId, created.id(), districtAdminId, "decision_maker"))
                .isInstanceOf(TitleIxRoleSeparationException.class);
        assertThatThrownBy(() -> service.assignTitleIxRole(ds, districtAdminId, created.id(), schoolAdminAId, "investigator"))
                .isInstanceOf(TitleIxRoleSeparationException.class);

        // Wrong district slug AAD fails decryption!
        assertThatThrownBy(() -> service.readTitleIxCase(ds, "other-district", districtAdminId, created.id()))
                .isInstanceOf(EnvelopeCryptoException.class);

        // Cross-row ciphertext transplant fails AAD verification!
        TitleIxCaseDetail second = service.createTitleIxCase(ds, DISTRICT_SLUG, districtAdminId,
                new CreateTitleIxCaseRequest("TIX-2026-101", schoolA, LocalDate.of(2026, 9, 11), "intake", "SECOND_CASE"));
        jdbc.sql("UPDATE dbo.title_ix_cases SET sealed_payload_ciphertext = ? WHERE id = ?")
                .params(rawCipher, second.id()).update();
        assertThatThrownBy(() -> service.readTitleIxCase(ds, DISTRICT_SLUG, districtAdminId, second.id()))
                .isInstanceOf(EnvelopeCryptoException.class);
    }

    @Test
    void threatAssessmentAndJuvenileJusticeCompartmentsEnforceSchoolScopedRbacAndEncryption() {
        String threatSecret = "SEALED_THREAT_ASSESSMENT_PROTOCOL_991";
        String juvSecret = "SEALED_MCL_712A28_COURT_DISPOSITION_554";

        // school_admin at schoolA creates & reads schoolA threat case; schoolAdminB and registrar are DENIED!
        ThreatAssessmentDetail threat = service.createThreatAssessmentCase(ds, DISTRICT_SLUG, schoolAdminAId,
                new CreateThreatAssessmentRequest(schoolA, studentA, LocalDate.of(2026, 9, 12), "moderate", "open", threatSecret));
        assertThat(threat.sealedPayloadPlaintext()).isEqualTo(threatSecret);
        assertThat(service.listThreatAssessmentCases(ds, schoolAdminAId, null))
                .extracting(Tier3ConfidentialCompartmentService.ThreatAssessmentSummary::id)
                .contains(threat.id());
        assertThat(service.listThreatAssessmentCases(ds, schoolAdminBId, null))
                .extracting(Tier3ConfidentialCompartmentService.ThreatAssessmentSummary::id)
                .doesNotContain(threat.id());
        assertThatThrownBy(() -> service.readThreatAssessmentCase(ds, DISTRICT_SLUG, schoolAdminBId, threat.id()))
                .isInstanceOf(Tier3AccessDeniedException.class);
        assertThatThrownBy(() -> service.readThreatAssessmentCase(ds, DISTRICT_SLUG, registrarId, threat.id()))
                .isInstanceOf(Tier3AccessDeniedException.class);

        // Juvenile justice notice: schoolAdminA & districtAdmin allowed; teacher & schoolAdminB denied.
        JuvenileJusticeNoticeDetail notice = service.createJuvenileJusticeNotice(ds, DISTRICT_SLUG, schoolAdminAId,
                new CreateJuvenileJusticeNoticeRequest(
                        schoolA, studentA, LocalDate.of(2026, 9, 14), "WC-2026-JUV-11",
                        LocalDate.of(2028, 6, 30), "active", juvSecret));
        assertThat(notice.sealedPayloadPlaintext()).isEqualTo(juvSecret);
        assertThat(service.readJuvenileJusticeNotice(ds, DISTRICT_SLUG, districtAdminId, notice.id())
                .sealedPayloadPlaintext()).isEqualTo(juvSecret);
        assertThatThrownBy(() -> service.readJuvenileJusticeNotice(ds, DISTRICT_SLUG, teacherId, notice.id()))
                .isInstanceOf(Tier3AccessDeniedException.class);
        assertThatThrownBy(() -> service.readJuvenileJusticeNotice(ds, DISTRICT_SLUG, schoolAdminBId, notice.id()))
                .isInstanceOf(Tier3AccessDeniedException.class);

        // Cross-table ciphertext transplant (threat -> juvenile justice) fails AAD authentication!
        byte[] threatBlob = jdbc.sql("SELECT sealed_payload_ciphertext FROM dbo.threat_assessment_cases WHERE id = ?")
                .param(threat.id()).query(byte[].class).single();
        jdbc.sql("UPDATE dbo.juvenile_justice_notices SET sealed_payload_ciphertext = ? WHERE id = ?")
                .params(threatBlob, notice.id()).update();
        assertThatThrownBy(() -> service.readJuvenileJusticeNotice(ds, DISTRICT_SLUG, districtAdminId, notice.id()))
                .isInstanceOf(EnvelopeCryptoException.class);
    }

    private static long createUserWithRole(String email, String name, String roleKey, Long schoolId) {
        long uid = insert("INSERT INTO dbo.users (email, display_name, status) VALUES (N'"
                + email + "', N'" + name + "', N'active')");
        jdbc.sql("""
                INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id, active)
                SELECT ?, id, ?, 1 FROM dbo.roles WHERE role_key COLLATE DATABASE_DEFAULT = ?
                """).params(uid, schoolId, roleKey).update();
        return uid;
    }

    private static long insert(String sql) {
        return jdbc.sql(sql + "; SELECT CAST(SCOPE_IDENTITY() AS BIGINT);").query(Long.class).single();
    }
}
