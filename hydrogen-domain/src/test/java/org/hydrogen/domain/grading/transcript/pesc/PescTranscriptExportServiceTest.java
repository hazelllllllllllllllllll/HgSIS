package org.hydrogen.domain.grading.transcript.pesc;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayInputStream;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Types;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.lock.AppLockService;
import org.hydrogen.db.migration.HydrogenMigrator;
import org.hydrogen.db.test.SharedSqlServer;
import org.hydrogen.domain.ferpa.FerpaComplianceModels.FerpaDisclosureLogRow;
import org.hydrogen.domain.ferpa.FerpaComplianceService;
import org.hydrogen.domain.grading.transcript.TranscriptAccessDeniedException;
import org.hydrogen.domain.grading.transcript.TranscriptEntryRecord;
import org.hydrogen.domain.grading.transcript.TranscriptPdfService;
import org.hydrogen.domain.grading.transcript.TranscriptSummary;
import org.hydrogen.domain.grading.transcript.TranscriptSummaryService;
import org.hydrogen.domain.grading.transcript.TranscriptValidationException;
import org.hydrogen.domain.grading.transcript.pesc.PescTranscriptModels.ClassRankInfo;
import org.hydrogen.domain.grading.transcript.pesc.PescTranscriptModels.PescExportBundle;
import org.hydrogen.domain.grading.transcript.pesc.PescTranscriptModels.PescExportHistoryRow;
import org.hydrogen.domain.grading.transcript.pesc.PescTranscriptModels.PescExportRequest;
import org.hydrogen.domain.grading.transcript.pesc.PescTranscriptModels.PescTranscriptDocumentData;
import org.hydrogen.domain.grading.transcript.pesc.PescTranscriptModels.RecipientInfo;
import org.hydrogen.domain.grading.transcript.pesc.PescTranscriptModels.SendingSchoolInfo;
import org.hydrogen.domain.grading.transcript.pesc.PescTranscriptModels.StudentIdentity;
import org.hydrogen.domain.registrar.RegistrarLifecycleModels.MissingChildTransferBlockedException;
import org.hydrogen.domain.registrar.RegistrarLifecycleService;
import org.hydrogen.domain.roles.StudentScopeService;
import org.hydrogen.spi.grading.GraduationAudit;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.SqlParameterValue;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Unit and live SQL Server integration tests for Track 6C ({@code V084}):
 * <ul>
 *   <li>Deterministic PESC High School Transcript XML v1.6.0 StAX serialization with exact {@link BigDecimal}
 *       unweighted/weighted GPA, credits, class rank, school CEEB/NCES/state codes, and Unicode names;</li>
 *   <li>Parchment-compatible ZIP packaging (PESC XML + Official Transcript PDF + SHA-256 {@code manifest.json});</li>
 *   <li>Atomic FERPA {@code 34 CFR § 99.32} disclosure logging ({@code dbo.ferpa_disclosure_logs}) linked to
 *       {@code dbo.pesc_transcript_exports} and optional {@code dbo.records_transfer_requests};</li>
 *   <li>MCL 380.1134 / 380.1135(5) missing-child hold blocking with committed law-enforcement alert;</li>
 *   <li>Strict home-school scope and {@code registrar.pesc_export} permission enforcement.</li>
 * </ul>
 */
class PescTranscriptExportServiceTest {

    private static final Instant FIXED_INSTANT = Instant.parse("2026-11-15T18:30:00Z");
    private static final Clock FIXED_CLOCK = Clock.fixed(FIXED_INSTANT, ZoneOffset.UTC);
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private static String dbName;
    private static DriverManagerDataSource ds;
    private static JdbcClient jdbc;

    private static FerpaComplianceService ferpaService;
    private static RegistrarLifecycleService registrarService;
    private static PescTranscriptExportService exportService;

    private static long districtId;
    private static long homeSchoolId;
    private static long otherSchoolId;
    private static long hostCenterId;
    private static long schoolYearId;

    private static long districtAdminId;
    private static long homeRegistrarId;
    private static long hostRegistrarId;
    private static long otherRegistrarId;
    private static long homeTeacherId;
    private static long homeClerkId;

    private static long studentMainId;
    private static long studentCohortPeerId;
    private static long studentOtherSchoolId;
    private static long studentMissingChildId;

    @BeforeAll
    static void setUpDatabase() {
        dbName = SharedSqlServer.createDatabase("pesc_export");
        TenantDescriptor tenant = new TenantDescriptor(
                "pesc-test", "Huron Valley Schools", Set.of("pesc.test"),
                SharedSqlServer.jdbcUrl(dbName), null,
                SharedSqlServer.username(), SharedSqlServer.password(),
                null, null, TenantDescriptor.STATUS_ACTIVE);
        new HydrogenMigrator().migrateAllDistricts(List.of(tenant), 1);

        ds = new DriverManagerDataSource(
                SharedSqlServer.jdbcUrl(dbName), SharedSqlServer.username(), SharedSqlServer.password());
        jdbc = JdbcClient.create(ds);

        StudentScopeService scopeService = new StudentScopeService();
        TranscriptSummaryService summaryService = new TranscriptSummaryService();
        TranscriptPdfService pdfService = new TranscriptPdfService(summaryService);
        ferpaService = new FerpaComplianceService();
        AppLockService appLock = new AppLockService();
        registrarService = new RegistrarLifecycleService(scopeService, appLock, null);
        exportService = new PescTranscriptExportService(
                scopeService,
                summaryService,
                pdfService,
                ferpaService,
                registrarService,
                appLock,
                new PescHighSchoolTranscriptXmlWriter(),
                FIXED_CLOCK);

        districtId = insert("INSERT INTO dbo.districts (slug, name) VALUES (N'pesc-test', N'Huron Valley Schools')");
        homeSchoolId = insert("""
                INSERT INTO dbo.schools (district_id, name, state_school_code, ceeb_code, nces_school_id)
                VALUES (""" + districtId + ", N'Northview High School', N'01234', N'231456', N'260123400123')");
        otherSchoolId = insert("""
                INSERT INTO dbo.schools (district_id, name, state_school_code, ceeb_code, nces_school_id)
                VALUES (""" + districtId + ", N'Southview High School', N'05678', N'231789', N'260123400456')");
        hostCenterId = insert("""
                INSERT INTO dbo.schools (district_id, name, entity_type, state_school_code)
                VALUES (""" + districtId + ", N'Regional Career Tech Center', N'unique_education_provider', N'09999')");

        schoolYearId = insert("""
                INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current)
                VALUES (N'2026-27', '2026-08-25', '2027-06-15', 1)""");

        districtAdminId = createUserWithRole("dadmin@pesc.test", "Jordan District Admin", "district_admin", null);
        homeRegistrarId = createUserWithRole("reg.home@pesc.test", "Elena Home Registrar", "registrar", homeSchoolId);
        hostRegistrarId = createUserWithRole("reg.host@pesc.test", "Taylor Host Registrar", "registrar", hostCenterId);
        otherRegistrarId = createUserWithRole("reg.other@pesc.test", "Morgan Other Registrar", "registrar", otherSchoolId);
        homeTeacherId = createUserWithRole("teach.home@pesc.test", "Sam Teacher", "teacher", homeSchoolId);
        homeClerkId = createUserWithRole("clerk.home@pesc.test", "Casey Clerk", "attendance_clerk", homeSchoolId);

        // Primary student with home + center_program enrollment and graduation_date.
        studentMainId = insert("""
                INSERT INTO dbo.students
                    (school_id, sis_id, state_student_id, first_name, middle_name, last_name,
                     birth_date, grade_level, graduation_cohort_year, graduation_date, status)
                VALUES (""" + homeSchoolId
                + ", N'PESC-1001', N'9900112233', N'José', N'María', N'Núñez-Škoda', "
                + "'2009-04-12', N'12', 2027, '2027-06-05', N'active')");
        execute("""
                INSERT INTO dbo.enrollments
                    (student_id, school_id, school_year_id, grade_level, start_date, fte, enrollment_role, is_primary)
                VALUES
                    (""" + studentMainId + ", " + homeSchoolId + ", " + schoolYearId + ", N'12', '2026-08-25', 0.50, N'home', 1), "
                + "(" + studentMainId + ", " + hostCenterId + ", " + schoolYearId + ", N'12', '2026-08-25', 0.50, N'center_program', 0)");

        // Same-cohort peer at homeSchoolId with lower GPA so live cohort rank is deterministic (1 of 2).
        studentCohortPeerId = insert("""
                INSERT INTO dbo.students
                    (school_id, sis_id, state_student_id, first_name, last_name,
                     birth_date, grade_level, graduation_cohort_year, status)
                VALUES (""" + homeSchoolId
                + ", N'PESC-1002', N'9900112244', N'Avery', N'Bennett', '2009-07-19', N'12', 2027, N'active')");
        execute("""
                INSERT INTO dbo.enrollments
                    (student_id, school_id, school_year_id, grade_level, start_date, fte, enrollment_role, is_primary)
                VALUES (""" + studentCohortPeerId + ", " + homeSchoolId + ", " + schoolYearId
                + ", N'12', '2026-08-25', 1.00, N'home', 1)");

        // Student at otherSchoolId.
        studentOtherSchoolId = insert("""
                INSERT INTO dbo.students
                    (school_id, sis_id, first_name, last_name, grade_level, graduation_cohort_year, status)
                VALUES (""" + otherSchoolId + ", N'PESC-2001', N'Owen', N'Other', N'11', 2028, N'active')");
        execute("""
                INSERT INTO dbo.enrollments
                    (student_id, school_id, school_year_id, grade_level, start_date, fte, enrollment_role, is_primary)
                VALUES (""" + studentOtherSchoolId + ", " + otherSchoolId + ", " + schoolYearId
                + ", N'11', '2026-08-25', 1.00, N'home', 1)");

        // Student who will receive an active missing-child hold.
        studentMissingChildId = insert("""
                INSERT INTO dbo.students
                    (school_id, sis_id, first_name, last_name, grade_level, graduation_cohort_year, status)
                VALUES (""" + homeSchoolId + ", N'PESC-3001', N'Riley', N'Hold', N'10', 2029, N'active')");
        execute("""
                INSERT INTO dbo.enrollments
                    (student_id, school_id, school_year_id, grade_level, start_date, fte, enrollment_role, is_primary)
                VALUES (""" + studentMissingChildId + ", " + homeSchoolId + ", " + schoolYearId
                + ", N'10', '2026-08-25', 1.00, N'home', 1)");

        // Seed transcript entries for studentMainId (AP A, Honors B+, Transfer English A).
        insertTranscriptEntry(studentMainId, homeSchoolId, "MTH-AP1", "AP Calculus AB", "02124", "math",
                "12", "Semester 1", "A", "95.500", "4.000", "5.000", "0.50", "0.50", "ap", false, null);
        insertTranscriptEntry(studentMainId, homeSchoolId, "SCI-H1", "Honors Chemistry", "03101", "science",
                "12", "Semester 1", "B+", "88.000", "3.300", "3.800", "0.50", "0.50", "honors", false, null);
        insertTranscriptEntry(studentMainId, homeSchoolId, "ENG-11", "American Literature", "01054", "english",
                "11", "Semester 2", "A", "94.000", "4.000", "4.000", "0.50", "0.50", "regular", true,
                "Lakeside Academy");

        // Seed lower-GPA transcript entry for cohort peer.
        insertTranscriptEntry(studentCohortPeerId, homeSchoolId, "ENG-12", "English 12", "01004", "english",
                "12", "Semester 1", "B", "84.000", "3.000", "3.000", "0.50", "0.50", "regular", false, null);

        // Seed one entry for studentOtherSchoolId.
        insertTranscriptEntry(studentOtherSchoolId, otherSchoolId, "HIS-11", "US History", "04101", "social_studies",
                "11", "Semester 1", "A", "93.000", "4.000", "4.000", "0.50", "0.50", "regular", false, null);
    }

    @AfterAll
    static void tearDownDatabase() {
        SharedSqlServer.dropDatabaseQuietly(dbName);
    }

    @Test
    void xmlWriterEmitsDeterministicPescV160WithAllNamespacesAndExactDecimals() throws Exception {
        PescHighSchoolTranscriptXmlWriter writer = new PescHighSchoolTranscriptXmlWriter();
        TranscriptEntryRecord entry = new TranscriptEntryRecord(
                10L, 1L, 1L, "2026-27", 1L, "Northview High School", null,
                "MTH-AP1", "AP Calculus AB", "02124", "math", "12", "Semester 1",
                "A", new BigDecimal("96.000"), new BigDecimal("4.000"), new BigDecimal("5.000"),
                new BigDecimal("0.50"), new BigDecimal("0.50"), "ap",
                true, "Transfer Prep High", false, false, false, true, new BigDecimal("0.50"),
                "posted", 1L, FIXED_INSTANT, null);
        TranscriptSummary summary = new TranscriptSummary(
                1L,
                new TranscriptSummary.GpaMetrics(
                        new BigDecimal("4.000"),
                        new BigDecimal("5.000"),
                        new BigDecimal("0.50"),
                        new BigDecimal("0.50"),
                        1),
                new GraduationAudit(
                        GraduationAudit.Status.ON_TRACK,
                        new BigDecimal("0.50"),
                        new BigDecimal("18.00"),
                        List.of(),
                        List.of(),
                        List.of()),
                List.of(entry),
                List.of(),
                TranscriptSummaryService.DEFAULT_RETAKE_POLICY);

        PescTranscriptDocumentData docData = new PescTranscriptDocumentData(
                "PESC-DEMO-001",
                FIXED_INSTANT,
                new SendingSchoolInfo(1L, "Northview High School", "Huron Valley Schools", "01234", "231456", "260123400123"),
                new RecipientInfo("Admissions Desk", "1839", "University of Michigan"),
                new StudentIdentity(1L, "STU-01", "9900112233", "José", "María", "Núñez-Škoda", null,
                        LocalDate.of(2009, 4, 12), "12", 2027, LocalDate.of(2027, 6, 5)),
                summary,
                new ClassRankInfo(1, 240, "report_card_snapshot"));

        byte[] first = writer.write(docData);
        byte[] second = writer.write(docData);
        assertThat(first).isEqualTo(second);

        String xmlText = new String(first, StandardCharsets.UTF_8);
        assertThat(xmlText)
                .contains(PescHighSchoolTranscriptXmlWriter.NS_HIGH_SCHOOL_TRANSCRIPT)
                .contains(PescHighSchoolTranscriptXmlWriter.NS_ACADEMIC_RECORD)
                .contains(PescHighSchoolTranscriptXmlWriter.NS_CORE_MAIN)
                .contains("<DocumentID>PESC-DEMO-001</DocumentID>")
                .contains("<CreatedDateTime>2026-11-15T18:30:00Z</CreatedDateTime>")
                .contains("<DocumentTypeCode>RequestedRecord</DocumentTypeCode>")
                .contains("<CEEBACT>231456</CEEBACT>")
                .contains("<NCES>260123400123</NCES>")
                .contains("<LocalOrganizationIDCode>01234</LocalOrganizationIDCode>")
                .contains("<CEEBACT>1839</CEEBACT>")
                .contains("<FirstName>José</FirstName>")
                .contains("<LastName>Núñez-Škoda</LastName>")
                .contains("<AcademicAwardDate>2027-06-05</AcademicAwardDate>")
                .contains("<GradePointAverage>4.000</GradePointAverage>")
                .contains("<GradePointAverage>5.000</GradePointAverage>")
                .contains("<ClassRank>1</ClassRank>")
                .contains("<ClassSize>240</ClassSize>")
                .contains("<CourseSCEDCode>02124</CourseSCEDCode>")
                .contains("<CourseLevel>AdvancedPlacement</CourseLevel>")
                .contains("<OrganizationName>Transfer Prep High</OrganizationName>");

        Document parsed = parseXmlStrict(first);
        Element root = parsed.getDocumentElement();
        assertThat(root.getLocalName()).isEqualTo("HighSchoolTranscript");
        assertThat(root.getNamespaceURI()).isEqualTo(PescHighSchoolTranscriptXmlWriter.NS_HIGH_SCHOOL_TRANSCRIPT);
    }

    @Test
    void homeSchoolScopeAndPermissionChecksEnforceCrossCampusBoundaries() {
        assertThat(exportService.hasAnyPescExportAccess(ds, districtAdminId)).isTrue();
        assertThat(exportService.hasAnyPescExportAccess(ds, homeRegistrarId)).isTrue();
        assertThat(exportService.hasAnyPescExportAccess(ds, homeTeacherId)).isFalse();
        assertThat(exportService.hasAnyPescExportAccess(ds, homeClerkId)).isFalse();

        assertThat(exportService.canExportPesc(ds, districtAdminId, studentMainId)).isTrue();
        assertThat(exportService.canExportPesc(ds, districtAdminId, studentOtherSchoolId)).isTrue();
        assertThat(exportService.canExportPesc(ds, homeRegistrarId, studentMainId)).isTrue();

        // Cross-school registrar, host center_program registrar, teacher, and clerk MUST be denied.
        assertThat(exportService.canExportPesc(ds, hostRegistrarId, studentMainId)).isFalse();
        assertThat(exportService.canExportPesc(ds, otherRegistrarId, studentMainId)).isFalse();
        assertThat(exportService.canExportPesc(ds, homeRegistrarId, studentOtherSchoolId)).isFalse();
        assertThat(exportService.canExportPesc(ds, homeTeacherId, studentMainId)).isFalse();
        assertThat(exportService.canExportPesc(ds, homeClerkId, studentMainId)).isFalse();

        PescExportRequest req = new PescExportRequest(
                studentMainId,
                PescTranscriptModels.FORMAT_PESC_XML_1_6_0,
                "Admissions Registrar",
                "1839",
                "University of Michigan",
                "transfer_enrollment",
                null,
                false);
        assertThatThrownBy(() -> exportService.exportTranscript(ds, "pesc-test", hostRegistrarId, req))
                .isInstanceOf(TranscriptAccessDeniedException.class);
        assertThatThrownBy(() -> exportService.exportTranscript(ds, "pesc-test", homeTeacherId, req))
                .isInstanceOf(TranscriptAccessDeniedException.class);
        assertThatThrownBy(() -> exportService.listRecentExports(ds, homeTeacherId, null, 20))
                .isInstanceOf(TranscriptAccessDeniedException.class);
    }

    @Test
    void standalonePescXmlExportLinksTransferAndLogsFerpaDisclosureAtomically() throws Exception {
        long transferReqId = insert("""
                INSERT INTO dbo.records_transfer_requests
                    (student_id, school_id, direction, partner_district_name, requested_date, due_date, status, created_by_user_id)
                VALUES (""" + studentMainId + ", " + homeSchoolId
                + ", N'outbound', N'University of Michigan Admissions', '2026-11-10', '2026-11-24', N'requested', "
                + homeRegistrarId + ")");

        PescExportBundle bundle = exportService.exportTranscript(
                ds,
                "pesc-test",
                homeRegistrarId,
                new PescExportRequest(
                        studentMainId,
                        PescTranscriptModels.FORMAT_PESC_XML_1_6_0,
                        "Undergraduate Admissions",
                        "1839",
                        "University of Michigan",
                        "transfer_enrollment",
                        transferReqId,
                        false));

        assertThat(bundle.filename()).isEqualTo("pesc-transcript-PESC-1001.xml");
        assertThat(bundle.contentType()).isEqualTo(PescTranscriptModels.CONTENT_TYPE_PESC_XML);
        assertThat(bundle.payloadBytes()).isNotEmpty();

        PescExportHistoryRow row = bundle.record();
        assertThat(row.studentId()).isEqualTo(studentMainId);
        assertThat(row.studentSisId()).isEqualTo("PESC-1001");
        assertThat(row.schoolId()).isEqualTo(homeSchoolId);
        assertThat(row.exportFormat()).isEqualTo(PescTranscriptModels.FORMAT_PESC_XML_1_6_0);
        assertThat(row.recipientName()).isEqualTo("Undergraduate Admissions");
        assertThat(row.recipientCeebCode()).isEqualTo("1839");
        assertThat(row.recipientOrganization()).isEqualTo("University of Michigan");
        assertThat(row.ferpaExceptionCode()).isEqualTo("transfer_enrollment");
        assertThat(row.ferpaDisclosureLogId()).isNotNull().isPositive();
        assertThat(row.recordsTransferRequestId()).isEqualTo(transferReqId);
        assertThat(row.includeOfficialPdf()).isFalse();
        assertThat(row.status()).isEqualTo(PescTranscriptModels.STATUS_GENERATED);
        assertThat(row.bundleSizeBytes()).isEqualTo(bundle.payloadBytes().length);
        assertThat(row.pescXmlSha256()).isEqualTo(sha256Hex(bundle.payloadBytes()));
        assertThat(row.exportedAt()).isNotNull();

        // Parse emitted XML and confirm GPA, class rank (1 of 2), school CEEB/NCES, and 2 sessions.
        Document xmlDoc = parseXmlStrict(bundle.payloadBytes());
        assertThat(textOfFirst(xmlDoc, "DocumentID")).isEqualTo(row.documentId());
        assertThat(textOfFirst(xmlDoc, "ClassRank")).isEqualTo("1");
        assertThat(textOfFirst(xmlDoc, "ClassSize")).isEqualTo("2");
        assertThat(textOfFirst(xmlDoc, "CreditHoursAttempted")).isEqualTo("1.50");
        assertThat(textOfFirst(xmlDoc, "CreditHoursEarned")).isEqualTo("1.50");
        assertThat(xmlDoc.getElementsByTagName("AcademicSession").getLength()).isEqualTo(2);
        assertThat(xmlDoc.getElementsByTagName("Course").getLength()).isEqualTo(3);

        // Verify immutable FERPA 34 CFR 99.32 disclosure row was written atomically.
        List<FerpaDisclosureLogRow> disclosures = ferpaService.listDisclosuresForStudent(ds, studentMainId);
        FerpaDisclosureLogRow matchedDisclosure = disclosures.stream()
                .filter(d -> d.id() == row.ferpaDisclosureLogId())
                .findFirst()
                .orElseThrow();
        assertThat(matchedDisclosure.disclosedByUserId()).isEqualTo(homeRegistrarId);
        assertThat(matchedDisclosure.recipientParty()).isEqualTo("Undergraduate Admissions");
        assertThat(matchedDisclosure.recipientOrganization()).isEqualTo("University of Michigan");
        assertThat(matchedDisclosure.ferpaExceptionCode()).isEqualTo("transfer_enrollment");
        assertThat(matchedDisclosure.redisclosureNoticeIncluded()).isTrue();
        assertThat(matchedDisclosure.sourceAction()).isEqualTo(PescTranscriptModels.SOURCE_ACTION_PESC_EXPORT);
        assertThat(matchedDisclosure.recordCategories())
                .containsExactly("academic_transcript", "pesc_etranscript_xml");

        // Verify dbo.record_changes audit trigger recorded actor_user_id = homeRegistrarId.
        Integer auditedRows = jdbc.sql("""
                SELECT COUNT(*)
                FROM dbo.record_changes
                WHERE table_name = N'pesc_transcript_exports'
                  AND record_id = ?
                  AND operation = 'INSERT'
                  AND actor_user_id = ?
                """)
                .params(row.id(), homeRegistrarId)
                .query(Integer.class)
                .single();
        assertThat(auditedRows).isGreaterThanOrEqualTo(1);
    }

    @Test
    void parchmentBundleZipIncludesXmlOfficialPdfAndVerifiedManifestChecksums() throws Exception {
        PescExportBundle withPdf = exportService.exportTranscript(
                ds,
                "pesc-test",
                homeRegistrarId,
                new PescExportRequest(
                        studentMainId,
                        PescTranscriptModels.FORMAT_PARCHMENT_BUNDLE_ZIP,
                        "Parchment Clearinghouse",
                        "1465",
                        "Michigan State University",
                        "parent_consent",
                        null,
                        true));

        assertThat(withPdf.filename()).isEqualTo("parchment-transcript-PESC-1001.zip");
        assertThat(withPdf.contentType()).isEqualTo(PescTranscriptModels.CONTENT_TYPE_PARCHMENT_ZIP);
        assertThat(withPdf.record().includeOfficialPdf()).isTrue();
        assertThat(withPdf.record().ferpaExceptionCode()).isEqualTo("parent_consent");

        Map<String, byte[]> entries = unzip(withPdf.payloadBytes());
        assertThat(entries.keySet()).containsExactlyInAnyOrder(
                "pesc-transcript-PESC-1001.xml",
                "official-transcript-PESC-1001.pdf",
                "manifest.json");

        byte[] xmlBytes = entries.get("pesc-transcript-PESC-1001.xml");
        byte[] pdfBytes = entries.get("official-transcript-PESC-1001.pdf");
        byte[] manifestBytes = entries.get("manifest.json");

        assertThat(sha256Hex(xmlBytes)).isEqualTo(withPdf.record().pescXmlSha256());
        assertThat(new String(pdfBytes, 0, 5, StandardCharsets.US_ASCII)).isEqualTo("%PDF-");

        JsonNode manifest = JSON.readTree(manifestBytes);
        assertThat(manifest.get("documentId").asString()).isEqualTo(withPdf.record().documentId());
        assertThat(manifest.get("ferpaExceptionCode").asString()).isEqualTo("parent_consent");
        assertThat(manifest.get("student").get("sisId").asString()).isEqualTo("PESC-1001");
        assertThat(manifest.get("sendingSchool").get("ceebCode").asString()).isEqualTo("231456");
        assertThat(manifest.get("recipient").get("ceebCode").asString()).isEqualTo("1465");

        JsonNode filesNode = manifest.get("files");
        assertThat(filesNode.size()).isEqualTo(2);
        assertThat(filesNode.get(0).get("filename").asString()).isEqualTo("pesc-transcript-PESC-1001.xml");
        assertThat(filesNode.get(0).get("sha256").asString()).isEqualTo(sha256Hex(xmlBytes));
        assertThat(filesNode.get(1).get("filename").asString()).isEqualTo("official-transcript-PESC-1001.pdf");
        assertThat(filesNode.get(1).get("sha256").asString()).isEqualTo(sha256Hex(pdfBytes));

        // Without Official PDF: ZIP contains XML + manifest.json only.
        PescExportBundle withoutPdf = exportService.exportTranscript(
                ds,
                "pesc-test",
                homeRegistrarId,
                new PescExportRequest(
                        studentMainId,
                        PescTranscriptModels.FORMAT_PARCHMENT_BUNDLE_ZIP,
                        "Parchment Clearinghouse",
                        "1465",
                        "Michigan State University",
                        "transfer_enrollment",
                        null,
                        false));
        Map<String, byte[]> entriesNoPdf = unzip(withoutPdf.payloadBytes());
        assertThat(entriesNoPdf.keySet()).containsExactlyInAnyOrder(
                "pesc-transcript-PESC-1001.xml",
                "manifest.json");
        assertThat(withoutPdf.record().includeOfficialPdf()).isFalse();
    }

    @Test
    void activeMissingChildHoldHardBlocksExportAndCommitsLawEnforcementAlert() {
        registrarService.flagMissingChild(
                ds,
                districtAdminId,
                studentMissingChildId,
                "Michigan State Police",
                "517-555-0199",
                "MSP-2026-4410",
                LocalDate.of(2026, 11, 1));

        PescExportRequest req = new PescExportRequest(
                studentMissingChildId,
                PescTranscriptModels.FORMAT_PESC_XML_1_6_0,
                "External Admissions",
                "1999",
                "Unknown Receiving School",
                "transfer_enrollment",
                null,
                false);

        assertThatThrownBy(() -> exportService.exportTranscript(ds, "pesc-test", homeRegistrarId, req))
                .isInstanceOf(MissingChildTransferBlockedException.class)
                .hasMessageContaining("MSP-2026-4410");

        Integer alertCount = jdbc.sql("""
                SELECT COUNT(*)
                FROM dbo.missing_child_request_alerts
                WHERE student_id = ?
                """)
                .param(studentMissingChildId)
                .query(Integer.class)
                .single();
        assertThat(alertCount).isGreaterThanOrEqualTo(1);

        Integer exportCount = jdbc.sql("""
                SELECT COUNT(*)
                FROM dbo.pesc_transcript_exports
                WHERE student_id = ?
                """)
                .param(studentMissingChildId)
                .query(Integer.class)
                .single();
        assertThat(exportCount).isZero();

        assertThat(ferpaService.listDisclosuresForStudent(ds, studentMissingChildId)).isEmpty();
    }

    @Test
    void validationAndScopedHistoryListingEnforceSchoolIsolation() {
        assertThatThrownBy(() -> exportService.exportTranscript(
                ds, "pesc-test", homeRegistrarId,
                new PescExportRequest(studentMainId, "invalid_format", "Registrar", null, null, null, null, false)))
                .isInstanceOf(TranscriptValidationException.class);

        assertThatThrownBy(() -> exportService.exportTranscript(
                ds, "pesc-test", homeRegistrarId,
                new PescExportRequest(studentMainId, PescTranscriptModels.FORMAT_PESC_XML_1_6_0, "   ", null, null, null, null, false)))
                .isInstanceOf(TranscriptValidationException.class);

        assertThatThrownBy(() -> exportService.exportTranscript(
                ds, "pesc-test", homeRegistrarId,
                new PescExportRequest(studentMainId, PescTranscriptModels.FORMAT_PESC_XML_1_6_0, "Admissions", null, null, "bogus_code", null, false)))
                .isInstanceOf(TranscriptValidationException.class);

        // Export for studentOtherSchoolId by otherRegistrarId.
        PescExportBundle otherBundle = exportService.exportTranscript(
                ds,
                "pesc-test",
                otherRegistrarId,
                new PescExportRequest(
                        studentOtherSchoolId,
                        PescTranscriptModels.FORMAT_PESC_XML_1_6_0,
                        "Southview Transfer Contact",
                        null,
                        "Grand Valley State University",
                        "transfer_enrollment",
                        null,
                        false));

        // Home registrar cannot see otherSchoolId's exports in listRecentExports.
        List<PescExportHistoryRow> homeHistory = exportService.listRecentExports(ds, homeRegistrarId, null, 50);
        assertThat(homeHistory).allSatisfy(h -> assertThat(h.schoolId()).isEqualTo(homeSchoolId));
        assertThat(homeHistory).noneMatch(h -> h.id() == otherBundle.record().id());

        // Cross-school student filter throws TranscriptAccessDeniedException.
        assertThatThrownBy(() -> exportService.listRecentExports(ds, homeRegistrarId, studentOtherSchoolId, 20))
                .isInstanceOf(TranscriptAccessDeniedException.class);

        // District admin sees exports across all schools.
        List<PescExportHistoryRow> adminHistory = exportService.listRecentExports(ds, districtAdminId, null, 50);
        assertThat(adminHistory).anyMatch(h -> h.id() == otherBundle.record().id());
    }

    // ---- Test Helpers -----------------------------------------------------------------------------------

    private static Document parseXmlStrict(byte[] xmlBytes) throws Exception {
        DocumentBuilderFactory dbf = DocumentBuilderFactory.newInstance();
        dbf.setNamespaceAware(true);
        dbf.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
        dbf.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
        dbf.setFeature("http://xml.org/sax/features/external-general-entities", false);
        dbf.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
        dbf.setXIncludeAware(false);
        dbf.setExpandEntityReferences(false);
        return dbf.newDocumentBuilder().parse(new ByteArrayInputStream(xmlBytes));
    }

    private static String textOfFirst(Document doc, String localName) {
        NodeList nodes = doc.getElementsByTagName(localName);
        assertThat(nodes.getLength()).as("Expected element <" + localName + ">").isGreaterThan(0);
        return nodes.item(0).getTextContent().trim();
    }

    private static Map<String, byte[]> unzip(byte[] zipBytes) throws Exception {
        Map<String, byte[]> entries = new LinkedHashMap<>();
        try (ZipInputStream zis = new ZipInputStream(new ByteArrayInputStream(zipBytes), StandardCharsets.UTF_8)) {
            ZipEntry entry;
            while ((entry = zis.getNextEntry()) != null) {
                entries.put(entry.getName(), zis.readAllBytes());
                zis.closeEntry();
            }
        }
        return entries;
    }

    private static String sha256Hex(byte[] bytes) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }

    private static long createUserWithRole(String email, String displayName, String roleKey, Long schoolId) {
        long userId = insert("INSERT INTO dbo.users (email, display_name) VALUES (N'" + email + "', N'" + displayName + "')");
        jdbc.sql("INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id) "
                        + "SELECT ?, id, ? FROM dbo.roles WHERE role_key = ?")
                .params(userId, schoolId == null ? new SqlParameterValue(Types.BIGINT, null) : schoolId, roleKey)
                .update();
        return userId;
    }

    private static void insertTranscriptEntry(
            long studentId,
            long schoolId,
            String courseCode,
            String courseTitle,
            String scedCode,
            String subjectArea,
            String gradeLevel,
            String termLabel,
            String letterGrade,
            String percentage,
            String gpaPoints,
            String weightedGpaPoints,
            String creditsAttempted,
            String creditsEarned,
            String courseLevel,
            boolean transfer,
            String transferSchoolName) {
        jdbc.sql("""
                INSERT INTO dbo.transcript_entries (
                    student_id, school_year_id, school_id, course_code, course_title, sced_code,
                    subject_area, grade_level, term_label, letter_grade, percentage,
                    gpa_points, weighted_gpa_points, credits_attempted, credits_earned,
                    course_level, is_transfer, transfer_school_name, retake_excluded, status
                )
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 0, N'posted')
                """)
                .params(
                        studentId,
                        schoolYearId,
                        schoolId,
                        courseCode,
                        courseTitle,
                        scedCode == null ? new SqlParameterValue(Types.NVARCHAR, null) : scedCode,
                        subjectArea == null ? new SqlParameterValue(Types.NVARCHAR, null) : subjectArea,
                        gradeLevel,
                        termLabel,
                        letterGrade,
                        new BigDecimal(percentage),
                        new BigDecimal(gpaPoints),
                        new BigDecimal(weightedGpaPoints),
                        new BigDecimal(creditsAttempted),
                        new BigDecimal(creditsEarned),
                        courseLevel,
                        transfer ? 1 : 0,
                        transferSchoolName == null ? new SqlParameterValue(Types.NVARCHAR, null) : transferSchoolName)
                .update();
    }

    private static long insert(String sql) {
        return jdbc.sql(sql + "; SELECT CAST(SCOPE_IDENTITY() AS BIGINT)").query(Long.class).single();
    }

    private static void execute(String sql) {
        jdbc.sql(sql).update();
    }
}
