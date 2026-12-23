package org.hydrogen.domain.documents;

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
import org.hydrogen.domain.documents.DocumentPayloadValidator.ValidatedPayload;
import org.hydrogen.domain.documents.StudentDocumentModels.ConfidentialityTier;
import org.hydrogen.domain.documents.StudentDocumentModels.DecryptedDocumentPayload;
import org.hydrogen.domain.documents.StudentDocumentModels.DocumentAccessDecision;
import org.hydrogen.domain.documents.StudentDocumentModels.DocumentAccessDeniedException;
import org.hydrogen.domain.documents.StudentDocumentModels.DocumentCategory;
import org.hydrogen.domain.documents.StudentDocumentModels.DocumentSummary;
import org.hydrogen.domain.documents.StudentDocumentModels.UploadDocumentRequest;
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
 * Live SQL Server integration tests for {@link StudentDocumentService},
 * {@link StudentDocumentAccessService}, {@link StudentDocumentLinkService}, and
 * {@link DocumentPayloadValidator} ({@code V082}):
 * <ul>
 *   <li>AES-256-GCM envelope v2 round-trip across PDF/JPEG/PNG/WebP + zero-rewrite KEK rotation;</li>
 *   <li>Row-bound and district-bound AAD tamper rejection ({@link EnvelopeCryptoException});</li>
 *   <li>Strict magic-byte validation rejecting SVG, HTML, XML, polyglot PDF, MIME mismatch, and &gt;10 MiB;</li>
 *   <li>3-tier confidentiality RBAC across district admin, registrar, school admin (other school),
 *       attendance clerk, school nurse, IEP case manager, and teacher;</li>
 *   <li>Supersede version chain lifecycle;</li>
 *   <li>Legal-hold ({@code dbo.student_legal_holds}) and FERPA inspection destruction-hold
 *       ({@code dbo.ferpa_inspection_requests}) archive blocking with {@code legal_hold_blocked} events;</li>
 *   <li>Pre-enrollment packet document promotion and cross-module entity/category queries.</li>
 * </ul>
 */
class StudentDocumentServiceTest {

    private static final String DISTRICT_SLUG = "oakridge-docs";

    private static final byte[] SAMPLE_PDF =
            "%PDF-1.4\n1 0 obj\n<< /Type /Catalog >>\nendobj\n%CONFIDENTIAL_DOC_MARKER_PDF\n%%EOF\n"
                    .getBytes(StandardCharsets.US_ASCII);
    private static final byte[] SAMPLE_PDF_V2 =
            "%PDF-1.7\n1 0 obj\n<< /Type /Catalog /Version 2 >>\nendobj\n%%EOF\n"
                    .getBytes(StandardCharsets.US_ASCII);
    private static final byte[] SAMPLE_PNG = new byte[] {
        (byte) 0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 0x00, 0x00, 0x00, 0x0D
    };
    private static final byte[] SAMPLE_JPEG = new byte[] {
        (byte) 0xFF, (byte) 0xD8, (byte) 0xFF, (byte) 0xE0, 0x00, 0x10, 0x4A, 0x46
    };
    private static final byte[] SAMPLE_WEBP = new byte[] {
        0x52, 0x49, 0x46, 0x46, 0x10, 0x00, 0x00, 0x00, 0x57, 0x45, 0x42, 0x50, 0x56, 0x50, 0x38, 0x20
    };

    private static String dbName;
    private static DriverManagerDataSource ds;
    private static JdbcClient jdbc;
    private static KeyRing initialKeyRing;
    private static StudentDocumentAccessService accessService;
    private static StudentDocumentService documentService;
    private static StudentDocumentLinkService linkService;

    private static long schoolA;
    private static long schoolB;
    private static long schoolYearId;
    private static long districtAdminId;
    private static long registrarAId;
    private static long schoolAdminBId;
    private static long attendanceClerkAId;
    private static long schoolNurseAId;
    private static long caseManagerAId;
    private static long teacherAId;
    private static long studentA;
    private static long studentHold;
    private static long studentPromoted;
    private static long supportPlanA;

    @BeforeAll
    static void setUp() throws SQLException {
        dbName = SharedSqlServer.createDatabase("student_documents_domain");
        String url = SharedSqlServer.jdbcUrl(dbName);
        ds = new DriverManagerDataSource(url, SharedSqlServer.username(), SharedSqlServer.password());

        TenantDescriptor tenant = new TenantDescriptor(
                DISTRICT_SLUG, "Oakridge Docs District", Set.of("oakridge-docs.test"),
                url, null, SharedSqlServer.username(), SharedSqlServer.password(),
                null, null, TenantDescriptor.STATUS_ACTIVE);
        new HydrogenMigrator().migrateDistrict(tenant, ds);

        jdbc = JdbcClient.create(ds);
        long districtId = insert(
                "INSERT INTO dbo.districts (slug, name) VALUES (N'oakridge-docs', N'Oakridge Docs District')");
        schoolA = insert("INSERT INTO dbo.schools (district_id, name, state_school_code) VALUES ("
                + districtId + ", N'Oakridge High', N'08210')");
        schoolB = insert("INSERT INTO dbo.schools (district_id, name, state_school_code) VALUES ("
                + districtId + ", N'Cedar Middle', N'08220')");
        schoolYearId = insert("""
                INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current)
                VALUES (N'2026-27', '2026-08-25', '2027-06-15', 1)
                """);

        districtAdminId = createUserWithRole("admin@docs.test", "Avery Admin", "district_admin", null);
        registrarAId = createUserWithRole("reg-a@docs.test", "Riley Registrar", "registrar", schoolA);
        schoolAdminBId = createUserWithRole("sadmin-b@docs.test", "Taylor PrincipalB", "school_admin", schoolB);
        attendanceClerkAId = createUserWithRole("clerk-a@docs.test", "Jordan Clerk", "attendance_clerk", schoolA);
        schoolNurseAId = createUserWithRole("nurse-a@docs.test", "Morgan Nurse", "school_nurse", schoolA);
        caseManagerAId = createUserWithRole("cm-a@docs.test", "Casey CaseMgr", "case_manager", schoolA);
        teacherAId = createUserWithRole("teacher-a@docs.test", "Sam Teacher", "teacher", schoolA);

        studentA = createEnrolledStudent(schoolA, "DOC-101", "Noah", "Patel");
        studentHold = createEnrolledStudent(schoolA, "DOC-102", "Elena", "Reyes");
        studentPromoted = createEnrolledStudent(schoolA, "DOC-103", "Liam", "Chen");

        supportPlanA = insert("""
                INSERT INTO dbo.support_plans (student_id, school_id, plan_type, status, case_manager_user_id)
                VALUES (%d, %d, N'iep', N'active', %d)
                """.formatted(studentA, schoolA, caseManagerAId));

        initialKeyRing = KeyRing.of(KeyEncryptionKey.generate("kek-v1"));
        accessService = new StudentDocumentAccessService();
        documentService = new StudentDocumentService(new DistrictEnvelopeCipher(initialKeyRing), accessService);
        linkService = new StudentDocumentLinkService(accessService);
    }

    @AfterAll
    static void tearDown() {
        SharedSqlServer.dropDatabaseQuietly(dbName);
    }

    @Test
    void payloadValidatorEnforcesMagicBytesSizePolyglotAndFilenameSanitization() {
        ValidatedPayload pdf = DocumentPayloadValidator.validate(
                "../../unsafe\\path/Birth\r\n\"Cert\" (2026).pdf", "application/pdf", SAMPLE_PDF);
        assertThat(pdf.contentType()).isEqualTo("application/pdf");
        assertThat(pdf.sanitizedFilename()).doesNotContain("/", "\\", "..", "\r", "\n", "\"");
        assertThat(pdf.byteSize()).isEqualTo(SAMPLE_PDF.length);
        assertThat(pdf.sha256Hex()).hasSize(64);

        assertThat(DocumentPayloadValidator.validate("scan.jpg", "image/jpeg", SAMPLE_JPEG).contentType())
                .isEqualTo("image/jpeg");
        assertThat(DocumentPayloadValidator.validate("scan.png", "image/png", SAMPLE_PNG).contentType())
                .isEqualTo("image/png");
        assertThat(DocumentPayloadValidator.validate("scan.webp", "image/webp", SAMPLE_WEBP).contentType())
                .isEqualTo("image/webp");

        // Reject SVG, HTML, XML, JavaScript, polyglot PDF, MIME mismatch, empty, and >10 MiB
        assertThatThrownBy(() -> DocumentPayloadValidator.validate(
                "badge.svg", "image/svg+xml", "<svg xmlns='http://www.w3.org/2000/svg'/>".getBytes(StandardCharsets.UTF_8)))
                .isInstanceOf(IllegalArgumentException.class);

        assertThatThrownBy(() -> DocumentPayloadValidator.validate(
                "fake.pdf", "application/pdf", "<!DOCTYPE html><script>alert(1)</script>".getBytes(StandardCharsets.UTF_8)))
                .isInstanceOf(IllegalArgumentException.class);

        assertThatThrownBy(() -> DocumentPayloadValidator.validate(
                "polyglot.pdf", "application/pdf",
                "%PDF-1.4\n<html><script>alert(1)</script></html>".getBytes(StandardCharsets.UTF_8)))
                .isInstanceOf(IllegalArgumentException.class);

        assertThatThrownBy(() -> DocumentPayloadValidator.validate(
                "disguised.pdf", "application/pdf", SAMPLE_PNG))
                .isInstanceOf(IllegalArgumentException.class);

        assertThatThrownBy(() -> DocumentPayloadValidator.validate(
                "script.html", "application/pdf", SAMPLE_PDF))
                .isInstanceOf(IllegalArgumentException.class);

        assertThatThrownBy(() -> DocumentPayloadValidator.validate(
                "empty.pdf", "application/pdf", new byte[0]))
                .isInstanceOf(IllegalArgumentException.class);

        byte[] tooLarge = new byte[StudentDocumentModels.MAX_DOCUMENT_BYTES + 1];
        System.arraycopy(SAMPLE_PDF, 0, tooLarge, 0, SAMPLE_PDF.length);
        assertThatThrownBy(() -> DocumentPayloadValidator.validate("huge.pdf", "application/pdf", tooLarge))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void envelopeEncryptDecryptRoundTripAadTamperRejectionAndKekRotation() {
        DocumentSummary doc1 = documentService.uploadDocument(
                ds,
                DISTRICT_SLUG,
                registrarAId,
                new UploadDocumentRequest(
                        studentA, null, schoolA,
                        DocumentCategory.PRIOR_SCHOOL_RECORDS.key(),
                        null,
                        "Prior Transcript 2025",
                        "prior_transcript.pdf",
                        "application/pdf",
                        SAMPLE_PDF,
                        LocalDate.of(2025, 6, 15),
                        null,
                        null,
                        null));

        assertThat(doc1.id()).isPositive();
        assertThat(doc1.confidentialityTier()).isEqualTo(ConfidentialityTier.TIER1_STANDARD.key());
        assertThat(doc1.createdAt()).isNotNull();

        // Raw DB ciphertext never contains plaintext marker
        byte[] rawCipher = jdbc.sql("SELECT ciphertext_bytes FROM dbo.student_document_blobs WHERE document_id = ?")
                .param(doc1.id()).query(byte[].class).single();
        assertThat(new String(rawCipher, StandardCharsets.ISO_8859_1)).doesNotContain("CONFIDENTIAL_DOC_MARKER_PDF");

        // Preview and download round-trips succeed and log events
        DecryptedDocumentPayload previewed = documentService.loadDecrypted(
                ds, DISTRICT_SLUG, registrarAId, doc1.id(), "preview");
        assertThat(previewed.plaintextBytes()).isEqualTo(SAMPLE_PDF);

        DecryptedDocumentPayload downloaded = documentService.loadDecrypted(
                ds, DISTRICT_SLUG, districtAdminId, doc1.id(), "download");
        assertThat(downloaded.plaintextBytes()).isEqualTo(SAMPLE_PDF);

        List<String> events = jdbc.sql("""
                SELECT event_kind FROM dbo.student_document_events
                WHERE document_id = ? ORDER BY id ASC
                """).param(doc1.id()).query(String.class).list();
        assertThat(events).containsExactly("upload", "preview", "download");

        // Wrong district slug fails AAD verification
        assertThatThrownBy(() -> documentService.loadDecrypted(
                ds, "other-district", districtAdminId, doc1.id(), "download"))
                .isInstanceOf(EnvelopeCryptoException.class);

        // Cross-row blob transplant fails row-bound AAD verification (student_documents:<docId>)
        DocumentSummary doc2 = documentService.uploadDocument(
                ds,
                DISTRICT_SLUG,
                registrarAId,
                new UploadDocumentRequest(
                        studentA, null, schoolA,
                        DocumentCategory.HOME_LANGUAGE_SURVEY.key(),
                        null,
                        "Home Language Survey",
                        "hls.png",
                        "image/png",
                        SAMPLE_PNG,
                        null,
                        null,
                        null,
                        null));

        String doc1Wdek = jdbc.sql("SELECT wrapped_dek_encoded FROM dbo.student_document_blobs WHERE document_id = ?")
                .param(doc1.id()).query(String.class).single();
        String doc1Sha = jdbc.sql("SELECT ciphertext_sha256_hex FROM dbo.student_document_blobs WHERE document_id = ?")
                .param(doc1.id()).query(String.class).single();
        jdbc.sql("""
                UPDATE dbo.student_document_blobs
                SET wrapped_dek_encoded = ?,
                    ciphertext_bytes = ?,
                    ciphertext_byte_size = ?,
                    ciphertext_sha256_hex = ?
                WHERE document_id = ?
                """).params(doc1Wdek, rawCipher, rawCipher.length, doc1Sha, doc2.id()).update();

        assertThatThrownBy(() -> documentService.loadDecrypted(
                ds, DISTRICT_SLUG, districtAdminId, doc2.id(), "download"))
                .isInstanceOf(EnvelopeCryptoException.class);

        // Zero-rewrite KEK rotation preserves decryption without modifying ciphertext_bytes
        KeyRing rotatedRing = initialKeyRing.rotateTo(KeyEncryptionKey.generate("kek-v2"));
        documentService.installKeyRing(rotatedRing);
        String newKek = documentService.rewrapDocumentDek(ds, districtAdminId, doc1.id(), "kek-v2");
        assertThat(newKek).isEqualTo("kek-v2");

        byte[] cipherAfterRewrap = jdbc.sql("SELECT ciphertext_bytes FROM dbo.student_document_blobs WHERE document_id = ?")
                .param(doc1.id()).query(byte[].class).single();
        assertThat(cipherAfterRewrap).isEqualTo(rawCipher);

        DecryptedDocumentPayload afterRotation = documentService.loadDecrypted(
                ds, DISTRICT_SLUG, districtAdminId, doc1.id(), "preview");
        assertThat(afterRotation.plaintextBytes()).isEqualTo(SAMPLE_PDF);
    }

    @Test
    void threeTierConfidentialityRbacAndMinimumTierEnforcement() {
        // Upload one document per tier/entitlement bucket; attempt to downgrade birth_certificate to tier1_standard
        DocumentSummary tier1Other = documentService.uploadDocument(
                ds, DISTRICT_SLUG, registrarAId,
                new UploadDocumentRequest(
                        studentA, null, schoolA,
                        DocumentCategory.CUMULATIVE_OTHER.key(), null,
                        "Cumulative Cover Sheet", "cover.pdf", "application/pdf", SAMPLE_PDF,
                        null, null, null, null));

        DocumentSummary tier2Residency = documentService.uploadDocument(
                ds, DISTRICT_SLUG, registrarAId,
                new UploadDocumentRequest(
                        studentA, null, schoolA,
                        DocumentCategory.RESIDENCY_PROOF.key(), null,
                        "Utility Bill Residency", "utility.jpg", "image/jpeg", SAMPLE_JPEG,
                        null, null, null, null));

        DocumentSummary tier2Immunization = documentService.uploadDocument(
                ds, DISTRICT_SLUG, registrarAId,
                new UploadDocumentRequest(
                        studentA, null, schoolA,
                        DocumentCategory.IMMUNIZATION_RECORD.key(), null,
                        "MCIR Immunization Card", "mcir.png", "image/png", SAMPLE_PNG,
                        null, null, StudentDocumentModels.LINK_HEALTH_IMMUNIZATION, 501L));

        DocumentSummary tier3BirthCert = documentService.uploadDocument(
                ds, DISTRICT_SLUG, registrarAId,
                new UploadDocumentRequest(
                        studentA, null, schoolA,
                        DocumentCategory.BIRTH_CERTIFICATE.key(),
                        ConfidentialityTier.TIER1_STANDARD.key(), // attempted downgrade must be ignored!
                        "State Birth Certificate", "birth_cert.pdf", "application/pdf", SAMPLE_PDF,
                        null, null, null, null));
        assertThat(tier3BirthCert.confidentialityTier()).isEqualTo(ConfidentialityTier.TIER3_CONFIDENTIAL.key());

        DocumentSummary tier3Custody = documentService.uploadDocument(
                ds, DISTRICT_SLUG, registrarAId,
                new UploadDocumentRequest(
                        studentA, null, schoolA,
                        DocumentCategory.CUSTODY_COURT_ORDER.key(), null,
                        "Custody Decree", "custody.pdf", "application/pdf", SAMPLE_PDF,
                        null, LocalDate.of(2028, 6, 30), StudentDocumentModels.LINK_STUDENT_GUARDIAN, 77L));

        DocumentSummary tier3IepConsent = documentService.uploadDocument(
                ds, DISTRICT_SLUG, registrarAId,
                new UploadDocumentRequest(
                        studentA, null, schoolA,
                        DocumentCategory.IEP_CONSENT.key(), null,
                        "Signed IEP Consent", "iep_consent.pdf", "application/pdf", SAMPLE_PDF,
                        null, null, StudentDocumentModels.LINK_SUPPORT_PLAN, supportPlanA));

        // Teacher: denied upload, list, and decrypt across all tiers
        assertThat(documentService.listForStudent(ds, teacherAId, studentA, null, false)).isEmpty();
        assertThatThrownBy(() -> documentService.loadDecrypted(ds, DISTRICT_SLUG, teacherAId, tier1Other.id(), "preview"))
                .isInstanceOf(DocumentAccessDeniedException.class);
        assertThatThrownBy(() -> documentService.uploadDocument(
                ds, DISTRICT_SLUG, teacherAId,
                new UploadDocumentRequest(
                        studentA, null, schoolA, DocumentCategory.CUMULATIVE_OTHER.key(), null,
                        "Blocked Upload", "x.pdf", "application/pdf", SAMPLE_PDF, null, null, null, null)))
                .isInstanceOf(DocumentAccessDeniedException.class);

        // School admin from School B (out of scope): denied all docs for School A student
        assertThat(documentService.listForStudent(ds, schoolAdminBId, studentA, null, false)).isEmpty();
        assertThatThrownBy(() -> documentService.loadDecrypted(ds, DISTRICT_SLUG, schoolAdminBId, tier3BirthCert.id(), "preview"))
                .isInstanceOf(DocumentAccessDeniedException.class);

        // Attendance clerk (Tier 1 only): sees Tier-1, blocked from Tier-2 and Tier-3
        List<Long> clerkVisibleIds = documentService.listForStudent(ds, attendanceClerkAId, studentA, null, false)
                .stream().map(DocumentSummary::id).toList();
        assertThat(clerkVisibleIds).contains(tier1Other.id());
        assertThat(clerkVisibleIds).doesNotContain(
                tier2Residency.id(), tier2Immunization.id(),
                tier3BirthCert.id(), tier3Custody.id(), tier3IepConsent.id());
        assertThatThrownBy(() -> documentService.loadDecrypted(ds, DISTRICT_SLUG, attendanceClerkAId, tier3BirthCert.id(), "download"))
                .isInstanceOf(DocumentAccessDeniedException.class);

        // School nurse: sees Tier-1 and Tier-2 health, blocked from Tier-2 residency and Tier-3
        List<Long> nurseVisibleIds = documentService.listForStudent(ds, schoolNurseAId, studentA, null, false)
                .stream().map(DocumentSummary::id).toList();
        assertThat(nurseVisibleIds).contains(tier1Other.id(), tier2Immunization.id());
        assertThat(nurseVisibleIds).doesNotContain(
                tier2Residency.id(), tier3BirthCert.id(), tier3Custody.id(), tier3IepConsent.id());

        // Assigned IEP case manager: can view & decrypt linked IEP consent, blocked from birth cert & custody order
        List<Long> cmVisibleIds = documentService.listForStudent(ds, caseManagerAId, studentA, null, false)
                .stream().map(DocumentSummary::id).toList();
        assertThat(cmVisibleIds).contains(tier3IepConsent.id());
        assertThat(cmVisibleIds).doesNotContain(tier3BirthCert.id(), tier3Custody.id());
        assertThat(documentService.loadDecrypted(ds, DISTRICT_SLUG, caseManagerAId, tier3IepConsent.id(), "preview")
                .plaintextBytes()).isEqualTo(SAMPLE_PDF);
        assertThatThrownBy(() -> documentService.loadDecrypted(ds, DISTRICT_SLUG, caseManagerAId, tier3BirthCert.id(), "preview"))
                .isInstanceOf(DocumentAccessDeniedException.class);

        // Registrar at School A & District Admin: see all 6 documents
        List<Long> regVisibleIds = documentService.listForStudent(ds, registrarAId, studentA, null, false)
                .stream().map(DocumentSummary::id).toList();
        assertThat(regVisibleIds).contains(
                tier1Other.id(), tier2Residency.id(), tier2Immunization.id(),
                tier3BirthCert.id(), tier3Custody.id(), tier3IepConsent.id());

        // Cross-module entity & category link queries respect tier gating
        assertThat(linkService.listByLinkedEntity(
                ds, schoolNurseAId, studentA, StudentDocumentModels.LINK_HEALTH_IMMUNIZATION, 501L))
                .extracting(DocumentSummary::id).containsExactly(tier2Immunization.id());
        assertThat(linkService.listByLinkedEntity(
                ds, attendanceClerkAId, studentA, StudentDocumentModels.LINK_HEALTH_IMMUNIZATION, 501L))
                .isEmpty();
        assertThat(linkService.listByCategories(
                ds, caseManagerAId, studentA, List.of(DocumentCategory.IEP_CONSENT.key(), DocumentCategory.BIRTH_CERTIFICATE.key())))
                .extracting(DocumentSummary::id).containsExactly(tier3IepConsent.id());
    }

    @Test
    void supersedeAndLegalHoldArchiveBlockingWorkEndToEnd() {
        DocumentSummary v1 = documentService.uploadDocument(
                ds, DISTRICT_SLUG, registrarAId,
                new UploadDocumentRequest(
                        studentHold, null, schoolA,
                        DocumentCategory.SPORTS_PHYSICAL.key(), null,
                        "Fall Sports Physical", "physical_v1.pdf", "application/pdf", SAMPLE_PDF,
                        LocalDate.of(2026, 8, 1), LocalDate.of(2027, 4, 15), null, null));

        DocumentSummary v2 = documentService.supersedeDocument(
                ds, DISTRICT_SLUG, registrarAId, v1.id(),
                new UploadDocumentRequest(
                        studentHold, null, schoolA,
                        DocumentCategory.SPORTS_PHYSICAL.key(), null,
                        "Updated Sports Physical", "physical_v2.pdf", "application/pdf", SAMPLE_PDF_V2,
                        LocalDate.of(2026, 8, 20), LocalDate.of(2027, 4, 15), null, null));

        assertThat(v2.status()).isEqualTo("active");
        assertThat(documentService.listForStudent(ds, registrarAId, studentHold, DocumentCategory.SPORTS_PHYSICAL.key(), false))
                .extracting(DocumentSummary::id).containsExactly(v2.id());
        assertThat(documentService.listForStudent(ds, registrarAId, studentHold, DocumentCategory.SPORTS_PHYSICAL.key(), true))
                .extracting(DocumentSummary::id).containsExactly(v2.id(), v1.id());

        // Activate litigation legal hold -> archive MUST fail and record legal_hold_blocked
        long holdId = insert("""
                INSERT INTO dbo.student_legal_holds (student_id, hold_reason, hold_active, placed_on, placed_by_user_id)
                VALUES (%d, N'Pending Due Process Review', 1, '2026-09-01', %d)
                """.formatted(studentHold, districtAdminId));

        DocumentAccessDecision decisionUnderHold = accessService.evaluateForStudent(ds, registrarAId, studentHold);
        assertThat(decisionUnderHold.legalHoldActive()).isTrue();
        assertThat(accessService.isLegalHoldActive(ds, studentHold)).isTrue();

        assertThatThrownBy(() -> documentService.archiveDocument(ds, registrarAId, v2.id(), "Duplicate upload"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("legal hold");

        String statusAfterHoldBlock = jdbc.sql("SELECT status FROM dbo.student_documents WHERE id = ?")
                .param(v2.id()).query(String.class).single();
        assertThat(statusAfterHoldBlock).isEqualTo("active");

        List<String> blockedEvents = jdbc.sql("""
                SELECT event_kind FROM dbo.student_document_events
                WHERE document_id = ? AND event_kind = N'legal_hold_blocked'
                """).param(v2.id()).query(String.class).list();
        assertThat(blockedEvents).hasSize(1);

        // Release litigation hold, activate FERPA inspection destruction hold -> archive STILL blocked
        jdbc.sql("UPDATE dbo.student_legal_holds SET hold_active = 0 WHERE id = ?").param(holdId).update();
        long ferpaReqId = insert("""
                INSERT INTO dbo.ferpa_inspection_requests
                    (student_id, requester_name, requester_relationship, requested_on, due_on,
                     record_scope, status, destruction_hold_active)
                VALUES (%d, N'Parent Guardian', N'parent', '2026-09-10', '2026-10-20',
                        N'Full cumulative folder', N'open', 1)
                """.formatted(studentHold));

        assertThat(accessService.isLegalHoldActive(ds, studentHold)).isTrue();
        assertThatThrownBy(() -> documentService.archiveDocument(ds, registrarAId, v2.id(), "Cleanup"))
                .isInstanceOf(IllegalStateException.class);

        // Release FERPA destruction hold -> archive now succeeds!
        jdbc.sql("UPDATE dbo.ferpa_inspection_requests SET status = N'fulfilled', destruction_hold_active = 0 WHERE id = ?")
                .param(ferpaReqId).update();
        assertThat(accessService.isLegalHoldActive(ds, studentHold)).isFalse();

        documentService.archiveDocument(ds, registrarAId, v2.id(), "Replaced by newer physical");
        String archivedStatus = jdbc.sql("SELECT status FROM dbo.student_documents WHERE id = ?")
                .param(v2.id()).query(String.class).single();
        assertThat(archivedStatus).isEqualTo("archived");

        Integer archiveEventCount = jdbc.sql("""
                SELECT COUNT(*) FROM dbo.student_document_events
                WHERE document_id = ? AND event_kind = N'archive'
                """).param(v2.id()).query(Integer.class).single();
        assertThat(archiveEventCount).isEqualTo(1);
    }

    @Test
    void preEnrollmentPacketDocumentsPromoteAtomicallyToStudentAndStayDecryptable() {
        long packetId = insert("""
                INSERT INTO dbo.pre_enrollment_packets
                    (packet_number, school_id, school_year_id, status,
                     student_first_name, student_last_name, birth_date, grade_level,
                     requested_entry_date, created_by_user_id)
                VALUES (N'PKT-2026-8201', %d, %d, N'submitted',
                        N'Liam', N'Chen', '2014-03-12', N'7', '2026-09-01', %d)
                """.formatted(schoolA, schoolYearId, registrarAId));

        DocumentSummary pktBirth = documentService.uploadDocument(
                ds, DISTRICT_SLUG, registrarAId,
                new UploadDocumentRequest(
                        null, packetId, schoolA,
                        DocumentCategory.BIRTH_CERTIFICATE.key(), null,
                        "Packet Birth Certificate", "packet_birth.pdf", "application/pdf", SAMPLE_PDF,
                        null, null, StudentDocumentModels.LINK_PRE_ENROLLMENT_CHECKLIST, 11L));

        DocumentSummary pktResidency = documentService.uploadDocument(
                ds, DISTRICT_SLUG, registrarAId,
                new UploadDocumentRequest(
                        null, packetId, schoolA,
                        DocumentCategory.RESIDENCY_PROOF.key(), null,
                        "Packet Lease Proof", "lease.webp", "image/webp", SAMPLE_WEBP,
                        null, null, StudentDocumentModels.LINK_PRE_ENROLLMENT_CHECKLIST, 12L));

        assertThat(linkService.listForPacket(ds, registrarAId, packetId))
                .extracting(DocumentSummary::id).containsExactlyInAnyOrder(pktBirth.id(), pktResidency.id());
        // Attendance clerk lacks Tier-2 residency & Tier-3 birth certificate entitlements
        assertThat(linkService.listForPacket(ds, attendanceClerkAId, packetId)).isEmpty();

        // Promote packet docs onto studentPromoted
        int promotedCount = linkService.promotePacketDocumentsToStudent(ds, registrarAId, packetId, studentPromoted);
        assertThat(promotedCount).isEqualTo(2);

        // Both documents now appear on studentPromoted and decrypt cleanly with unchanged row-bound AAD!
        assertThat(documentService.listForStudent(ds, registrarAId, studentPromoted, null, false))
                .extracting(DocumentSummary::id).containsExactlyInAnyOrder(pktBirth.id(), pktResidency.id());
        assertThat(documentService.loadDecrypted(ds, DISTRICT_SLUG, registrarAId, pktBirth.id(), "download")
                .plaintextBytes()).isEqualTo(SAMPLE_PDF);
        assertThat(documentService.loadDecrypted(ds, DISTRICT_SLUG, registrarAId, pktResidency.id(), "preview")
                .plaintextBytes()).isEqualTo(SAMPLE_WEBP);

        // Promote events were appended to dbo.student_document_events
        Integer promoteEvents = jdbc.sql("""
                SELECT COUNT(*) FROM dbo.student_document_events
                WHERE student_id = ? AND event_kind = N'promote'
                """).param(studentPromoted).query(Integer.class).single();
        assertThat(promoteEvents).isEqualTo(2);

        // Re-running promotion is idempotent (0 remaining pending docs)
        assertThat(linkService.promotePacketDocumentsToStudent(ds, registrarAId, packetId, studentPromoted))
                .isZero();
    }

    // ---- Test Seed Helpers -----------------------------------------------------------------------------

    private static long createEnrolledStudent(long schoolId, String sisId, String first, String last) {
        long sid = insert("""
                INSERT INTO dbo.students
                    (school_id, sis_id, first_name, last_name, birth_date, grade_level, status)
                VALUES (%d, N'%s', N'%s', N'%s', '2011-05-20', N'10', N'active')
                """.formatted(schoolId, sisId, first, last));
        jdbc.sql("""
                INSERT INTO dbo.enrollments (student_id, school_id, start_date, status)
                VALUES (?, ?, '2026-08-25', N'active')
                """).params(sid, schoolId).update();
        return sid;
    }

    private static long createUserWithRole(String email, String name, String roleKey, Long schoolScope) {
        long uid = insert("INSERT INTO dbo.users (email, display_name, status) VALUES (N'"
                + email + "', N'" + name + "', N'active')");
        jdbc.sql("""
                INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id, active)
                SELECT ?, id, ?, 1 FROM dbo.roles WHERE role_key COLLATE DATABASE_DEFAULT = ?
                """).params(uid, schoolScope, roleKey).update();
        return uid;
    }

    private static long insert(String sql) {
        return jdbc.sql(sql + "; SELECT CAST(SCOPE_IDENTITY() AS BIGINT);").query(Long.class).single();
    }
}
