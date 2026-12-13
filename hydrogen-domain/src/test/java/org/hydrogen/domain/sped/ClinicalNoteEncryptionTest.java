package org.hydrogen.domain.sped;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.SQLException;
import java.time.LocalDate;
import java.util.List;
import java.util.Set;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.migration.HydrogenMigrator;
import org.hydrogen.db.test.SharedSqlServer;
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
 * Verifies {@link ClinicalNoteService} AES-256-GCM envelope encryption via {@code hydrogen-dr} on real SQL Server:
 * <ul>
 *   <li>Plaintext clinical note body NEVER appears in {@code dbo.plan_clinical_notes} or {@code dbo.record_changes};</li>
 *   <li>V012 trigger writes only {@code body_ciphertext_sha256} and {@code actor_user_id};</li>
 *   <li>AAD binding ({@code district_slug|support_plan_id|student_id}) rejects ciphertext transplants across
 *       students, plans, districts, or byte-level tampering;</li>
 *   <li>Only Tier 3 authorized users ({@code sped.restricted} or explicit {@code clinical_notes} grant) may decrypt.</li>
 * </ul>
 */
class ClinicalNoteEncryptionTest {

    private static final String DISTRICT_SLUG = "oakridge";
    private static final String SECRET_BODY = "CONFIDENTIAL_CLINICAL_OBSERVATION_ALPHA_9941_TRAUMA_EVAL";

    private static String dbName;
    private static DriverManagerDataSource ds;

    private static long schoolId;
    private static long directorId;
    private static long schoolAdminId;
    private static long specialistId;
    private static long studentA;
    private static long studentB;
    private static long planA;
    private static long planB;

    private static SpedAccessService accessService;
    private static SupportPlanService planService;
    private static ClinicalNoteService clinicalNoteService;

    @BeforeAll
    static void setup() throws SQLException {
        dbName = SharedSqlServer.createDatabase("sped_clinical");
        String url = SharedSqlServer.jdbcUrl(dbName);
        ds = new DriverManagerDataSource(url, SharedSqlServer.username(), SharedSqlServer.password());

        TenantDescriptor tenant = new TenantDescriptor(
                DISTRICT_SLUG, "Oakridge Public Schools", Set.of("oakridge.test"),
                url, null, SharedSqlServer.username(), SharedSqlServer.password(),
                null, null, TenantDescriptor.STATUS_ACTIVE);
        new HydrogenMigrator().migrateDistrict(tenant, ds);

        JdbcClient jdbc = JdbcClient.create(ds);
        long districtId = insert(jdbc, "INSERT INTO dbo.districts (slug, name) VALUES (N'oakridge', N'Oakridge Public Schools')");
        schoolId = insert(jdbc, "INSERT INTO dbo.schools (district_id, name) VALUES (" + districtId + ", N'Oakridge High')");
        long yearId = insert(jdbc, "INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) VALUES (N'2026-27', '2026-08-25', '2027-06-15', 1)");

        directorId = createUserWithRole(jdbc, "dir@oakridge.test", "Devon Director", "sped_director", null);
        schoolAdminId = createUserWithRole(jdbc, "admin@oakridge.test", "Alex Admin", "school_admin", schoolId);
        specialistId = createUserWithRole(jdbc, "psych@oakridge.test", "Pat Psychologist", "teacher", schoolId);

        studentA = insert(jdbc, "INSERT INTO dbo.students (school_id, sis_id, first_name, last_name, grade_level, status) VALUES (" + schoolId + ", N'OAK-1', N'Avery', N'Alpha', N'10', N'active')");
        studentB = insert(jdbc, "INSERT INTO dbo.students (school_id, sis_id, first_name, last_name, grade_level, status) VALUES (" + schoolId + ", N'OAK-2', N'Blake', N'Beta', N'10', N'active')");
        jdbc.sql("INSERT INTO dbo.enrollments (student_id, school_id, school_year_id, grade_level, is_primary, enrollment_role, fte, start_date, status) VALUES (?, ?, ?, N'10', 1, N'home', 1.00, '2026-08-25', N'active')").params(studentA, schoolId, yearId).update();
        jdbc.sql("INSERT INTO dbo.enrollments (student_id, school_id, school_year_id, grade_level, is_primary, enrollment_role, fte, start_date, status) VALUES (?, ?, ?, N'10', 1, N'home', 1.00, '2026-08-25', N'active')").params(studentB, schoolId, yearId).update();

        accessService = new SpedAccessService();
        planService = new SupportPlanService(accessService);
        DistrictEnvelopeCipher cipher = new DistrictEnvelopeCipher(KeyRing.of(KeyEncryptionKey.generate("kek-v1")));
        clinicalNoteService = new ClinicalNoteService(accessService, cipher);

        planA = planService.createPlan(ds, directorId, new SupportPlanService.CreateSupportPlanCommand(
                studentA, schoolId, "iep", "active", LocalDate.of(2026, 9, 1), LocalDate.of(2027, 9, 1), null,
                directorId, "EI", "LRE-80", null));
        planB = planService.createPlan(ds, directorId, new SupportPlanService.CreateSupportPlanCommand(
                studentB, schoolId, "iep", "active", LocalDate.of(2026, 9, 1), LocalDate.of(2027, 9, 1), null,
                directorId, "SLD", "LRE-80", null));
    }

    @AfterAll
    static void cleanup() {
        SharedSqlServer.dropDatabaseQuietly(dbName);
    }

    @Test
    void plaintextNeverTouchesSqlServerTablesOrAuditLogAndDecryptsForTier3Only() {
        long noteId = clinicalNoteService.createNote(
                ds, DISTRICT_SLUG, directorId, studentA, planA, "psych_eval", "Fall Psych Eval", SECRET_BODY);

        JdbcClient jdbc = JdbcClient.create(ds);

        // 1. Raw SQL inspection of dbo.plan_clinical_notes: ZERO plaintext anywhere!
        String storedCiphertext = jdbc.sql("SELECT body_ciphertext FROM dbo.plan_clinical_notes WHERE id = ?")
                .param(noteId).query(String.class).single();
        String storedKekVersion = jdbc.sql("SELECT kek_version FROM dbo.plan_clinical_notes WHERE id = ?")
                .param(noteId).query(String.class).single();
        assertThat(storedKekVersion).isEqualTo("kek-v1");
        assertThat(storedCiphertext)
                .doesNotContain(SECRET_BODY)
                .doesNotContain("CONFIDENTIAL_CLINICAL")
                .contains("\"v\":2")
                .contains("wdek2:");

        // 2. Raw SQL inspection of dbo.record_changes: ZERO plaintext; contains SHA-256 digest & actor_user_id!
        List<String> auditValues = jdbc.sql("""
                        SELECT CONCAT(column_name, '=', ISNULL(old_value, ''), '|', ISNULL(new_value, ''), '|actor=', ISNULL(CAST(actor_user_id AS NVARCHAR(20)), ''))
                        FROM dbo.record_changes
                        WHERE table_name = N'plan_clinical_notes' AND record_id = ?
                        """)
                .param(noteId).query(String.class).list();
        assertThat(auditValues).isNotEmpty();
        for (String row : auditValues) {
            assertThat(row).doesNotContain(SECRET_BODY).doesNotContain("CONFIDENTIAL_CLINICAL");
        }
        assertThat(auditValues).anySatisfy(row ->
                assertThat(row).startsWith("body_ciphertext_sha256=").contains("|actor=" + directorId));

        // 3. Authorized Tier 3 user decrypts exact plaintext.
        List<ClinicalNote> decrypted =
                clinicalNoteService.listDecryptedNotes(ds, DISTRICT_SLUG, directorId, studentA, planA);
        assertThat(decrypted).anySatisfy(n -> {
            assertThat(n.id()).isEqualTo(noteId);
            assertThat(n.bodyPlaintext()).isEqualTo(SECRET_BODY);
            assertThat(n.kekVersion()).isEqualTo("kek-v1");
        });

        // 4. Tier 2-only school_admin gets denied!
        assertThatThrownBy(() -> clinicalNoteService.listDecryptedNotes(ds, DISTRICT_SLUG, schoolAdminId, studentA, planA))
                .isInstanceOf(SpedAccessDeniedException.class);

        // 5. Explicit clinical_notes grant unlocks Tier 3 on planA ONLY (never planB).
        long grantId = planService.grantAccess(ds, directorId, studentA, planA, specialistId, "clinical_notes");
        assertThat(clinicalNoteService.listDecryptedNotes(ds, DISTRICT_SLUG, specialistId, studentA, planA))
                .extracting(ClinicalNote::bodyPlaintext).contains(SECRET_BODY);
        assertThatThrownBy(() -> clinicalNoteService.listDecryptedNotes(ds, DISTRICT_SLUG, specialistId, studentB, planB))
                .isInstanceOf(SpedAccessDeniedException.class);
        planService.revokeAccessGrant(ds, directorId, studentA, planA, grantId);
        assertThatThrownBy(() -> clinicalNoteService.listDecryptedNotes(ds, DISTRICT_SLUG, specialistId, studentA, planA))
                .isInstanceOf(SpedAccessDeniedException.class);
    }

    @Test
    void aadTamperingAndCrossStudentCiphertextTransplantFailDecryption() {
        long sourceNoteId = clinicalNoteService.createNote(
                ds, DISTRICT_SLUG, directorId, studentA, planA, "clinical", "Bound Note", "BOUND_SECRET_BODY_42");
        JdbcClient jdbc = JdbcClient.create(ds);
        String stolenCiphertext = jdbc.sql("SELECT body_ciphertext FROM dbo.plan_clinical_notes WHERE id = ?")
                .param(sourceNoteId).query(String.class).single();

        // 1. Transplant stolen ciphertext from (planA, studentA) into (planB, studentB) directly in SQL!
        long transplantedId = insert(jdbc, """
                INSERT INTO dbo.plan_clinical_notes
                    (support_plan_id, student_id, note_type, title, body_ciphertext, kek_version, author_user_id)
                VALUES (%d, %d, N'clinical', N'Transplanted', N'%s', N'kek-v1', %d)
                """.formatted(planB, studentB, stolenCiphertext.replace("'", "''"), directorId));
        try {
            // Attempting to read planB MUST fail GCM authentication because AAD is bound to district|plan|student!
            assertThatThrownBy(() -> clinicalNoteService.listDecryptedNotes(ds, DISTRICT_SLUG, directorId, studentB, planB))
                    .isInstanceOf(EnvelopeCryptoException.class);
        } finally {
            jdbc.sql("DELETE FROM dbo.plan_clinical_notes WHERE id = ?").param(transplantedId).update();
        }

        // 2. Wrong district slug AAD fails decryption.
        assertThatThrownBy(() -> clinicalNoteService.decryptEnvelope(
                stolenCiphertext, "other-district", "kek-v1",
                ClinicalNoteService.aadContext("other-district", planA, studentA)))
                .isInstanceOf(EnvelopeCryptoException.class);

        // 3. Wrong planId or studentId in AAD context fails decryption.
        assertThatThrownBy(() -> clinicalNoteService.decryptEnvelope(
                stolenCiphertext, DISTRICT_SLUG, "kek-v1",
                ClinicalNoteService.aadContext(DISTRICT_SLUG, planB, studentA)))
                .isInstanceOf(EnvelopeCryptoException.class);

        // 4. Bit-flip tampering inside ciphertext fails decryption.
        int ctPos = stolenCiphertext.indexOf("\"ct\":\"") + 6;
        char original = stolenCiphertext.charAt(ctPos + 20);
        char flipped = original == 'A' ? 'B' : 'A';
        String tampered = stolenCiphertext.substring(0, ctPos + 20) + flipped + stolenCiphertext.substring(ctPos + 21);
        assertThatThrownBy(() -> clinicalNoteService.decryptEnvelope(
                tampered, DISTRICT_SLUG, "kek-v1",
                ClinicalNoteService.aadContext(DISTRICT_SLUG, planA, studentA)))
                .isInstanceOf(EnvelopeCryptoException.class);
    }

    private static long createUserWithRole(
            JdbcClient jdbc, String email, String displayName, String roleKey, Long schoolId) {
        long userId = insert(jdbc, "INSERT INTO dbo.users (email, display_name, status) VALUES (N'"
                + email + "', N'" + displayName + "', N'active')");
        long roleId = jdbc.sql("SELECT id FROM dbo.roles WHERE role_key = ?")
                .param(roleKey).query(Long.class).single();
        jdbc.sql("INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id, active) VALUES (?, ?, ?, 1)")
                .params(userId, roleId, schoolId).update();
        return userId;
    }

    private static long insert(JdbcClient jdbc, String sql) {
        return jdbc.sql(sql + "; SELECT CAST(SCOPE_IDENTITY() AS BIGINT);").query(Long.class).single();
    }
}
