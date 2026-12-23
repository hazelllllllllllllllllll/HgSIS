package org.hydrogen.domain.cepi;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.Set;
import org.hydrogen.cepi.mi.CepiCollectionFamily;
import org.hydrogen.cepi.mi.uic.UicResponseXmlParser.UicResponseParseException;
import org.hydrogen.cepi.mi.xml.CepiXmlVerifier;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.migration.HydrogenMigrator;
import org.hydrogen.db.test.SharedSqlServer;
import org.hydrogen.domain.attendance.CountDayAuditModels.CountDayAccessDeniedException;
import org.hydrogen.domain.attendance.CountDayWorksheetService;
import org.hydrogen.domain.attendance.CountDayWorksheetService.Form4061PacketResult;
import org.hydrogen.domain.attendance.CountDayWorksheetService.WorksheetRow;
import org.hydrogen.domain.cepi.CepiUicXmlBatchService.UicBatchRow;
import org.hydrogen.domain.cepi.CepiUicXmlBatchService.UicExportResult;
import org.hydrogen.domain.cepi.CepiUicXmlBatchService.UicImportResult;
import org.hydrogen.domain.cepi.CepiWorkbenchModels.CepiAccessDeniedException;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

/**
 * Live SQL Server end-to-end integration tests for {@link CepiUicXmlBatchService} and
 * {@link CountDayWorksheetService} ({@code V083}): Request-for-UIC SY 2026-2027 XML batch export,
 * XXE-hardened response XML import (clean match, duplicate-UIC conflict, near-match conflict),
 * Form DS-4061 / Worksheet A &amp; B exact {@code DECIMAL(10,4)} calculation, certification immutability,
 * audit logging, and B&amp;W PDF + RFC-4180 CSV packet rendering with zero Tier-3 narrative leakage.
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class CepiUicXmlAndForm4061ServiceTest {

    private static final String SENTINEL_CIPHERTEXT = "SEALED-TIER3-STABILITY-NARRATIVE-NEVER-LEAK";

    private static String dbName;
    private static DriverManagerDataSource ds;
    private static CepiUicXmlBatchService uicBatchService;
    private static CountDayWorksheetService worksheetService;

    private static long districtId;
    private static long schoolHighId;
    private static long schoolYearId;
    private static long auditId;

    private static long adminId;
    private static long pupilAccountantId;
    private static long registrarId;
    private static long teacherId;

    private static long studentExistingUicId;
    private static long studentMissingUic1Id;
    private static long studentMissingUic2Id;
    private static long studentMissingUic3Id;

    private static long exportedBatchId;

    @BeforeAll
    static void setup() {
        dbName = SharedSqlServer.createDatabase("cepi_uic_form4061");
        ds = new DriverManagerDataSource(
                SharedSqlServer.jdbcUrl(dbName), SharedSqlServer.username(), SharedSqlServer.password());
        TenantDescriptor tenant = new TenantDescriptor(
                "cepi-4c",
                "Grand Traverse Area Schools",
                Set.of("cepi-4c.test"),
                SharedSqlServer.jdbcUrl(dbName),
                null,
                SharedSqlServer.username(),
                SharedSqlServer.password(),
                null,
                null,
                TenantDescriptor.STATUS_ACTIVE);
        new HydrogenMigrator().migrateDistrict(tenant, ds);

        JdbcClient jdbc = JdbcClient.create(ds);
        districtId = insert(jdbc, """
                INSERT INTO dbo.districts (slug, name, state_district_code)
                VALUES (N'cepi-4c', N'Grand Traverse Area Schools', N'28010')
                """);
        schoolHighId = insert(jdbc, """
                INSERT INTO dbo.schools (district_id, name, state_school_code)
                VALUES (%d, N'Traverse Bay High School', N'04112')
                """.formatted(districtId));
        schoolYearId = insert(jdbc, """
                INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current)
                VALUES (N'2026-27', '2026-08-25', '2027-06-15', 1)
                """);

        adminId = createUserWithRole(jdbc, "admin@cepi-4c.test", "Taylor Admin", "district_admin", null);
        pupilAccountantId = createUserWithRole(jdbc, "pupil@cepi-4c.test", "Jordan Accountant", "pupil_accountant", null);
        registrarId = createUserWithRole(jdbc, "reg@cepi-4c.test", "Morgan Registrar", "registrar", null);
        teacherId = createUserWithRole(jdbc, "teacher@cepi-4c.test", "Casey Educator", "teacher", schoolHighId);

        // Student 0: Existing 10-digit UIC, Resident Gen-Ed (1.0000 FTE) + sealed Tier-3 stability sentinel
        studentExistingUicId = insert(jdbc, """
                INSERT INTO dbo.students
                    (school_id, sis_id, state_student_id, uic, first_name, last_name, birth_date, gender, grade_level, status)
                VALUES (%d, N'STU-UIC-0', N'1029384756', N'1029384756', N'Elena', N'Vargas',
                        '2011-04-12', N'F', N'10', N'active')
                """.formatted(schoolHighId));
        insert(jdbc, """
                INSERT INTO dbo.enrollments
                    (student_id, school_id, school_year_id, start_date, grade_level, is_primary,
                     enrollment_role, fte, entry_code, residency_code)
                VALUES (%d, %d, %d, '2026-08-25', N'10', 1, N'home', 1.00, N'10', N'14')
                """.formatted(studentExistingUicId, schoolHighId, schoolYearId));
        jdbc.sql("""
                INSERT INTO dbo.student_stability_cases
                    (student_id, school_year_id, program_type, status, identified_on, nighttime_residence_code,
                     school_of_origin_id, liaison_user_id, notes_ciphertext, kek_version)
                VALUES (?, ?, N'mckinney_vento', N'active', '2026-09-01', N'doubled_up', ?, ?, ?, N'v1-test-kek')
                """).params(studentExistingUicId, schoolYearId, schoolHighId, adminId, SENTINEL_CIPHERTEXT).update();

        // Student 1: Missing UIC, Nonpublic Shared-Time (0.5000 FTE)
        studentMissingUic1Id = insert(jdbc, """
                INSERT INTO dbo.students
                    (school_id, sis_id, first_name, middle_name, last_name, birth_date, gender, grade_level, status)
                VALUES (%d, N'STU-UIC-1', N'Marcus', N'Alan', N'Patel', '2010-11-08', N'M', N'11', N'active')
                """.formatted(schoolHighId));
        insert(jdbc, """
                INSERT INTO dbo.enrollments
                    (student_id, school_id, school_year_id, start_date, grade_level, is_primary,
                     enrollment_role, fte, entry_code, residency_code)
                VALUES (%d, %d, %d, '2026-08-25', N'11', 1, N'nonpublic_shared_time', 0.50, N'10', N'06')
                """.formatted(studentMissingUic1Id, schoolHighId, schoolYearId));

        // Student 2: Missing UIC, Active IEP Sec 52 with 40% Gen-Ed LRE (0.4000 Gen-Ed + 0.6000 SpEd Sec 52)
        studentMissingUic2Id = insert(jdbc, """
                INSERT INTO dbo.students
                    (school_id, sis_id, first_name, last_name, birth_date, gender, grade_level, status)
                VALUES (%d, N'STU-UIC-2', N'Sophia', N'Chen', '2011-02-14', N'F', N'10', N'active')
                """.formatted(schoolHighId));
        insert(jdbc, """
                INSERT INTO dbo.enrollments
                    (student_id, school_id, school_year_id, start_date, grade_level, is_primary,
                     enrollment_role, fte, entry_code, residency_code)
                VALUES (%d, %d, %d, '2026-08-25', N'10', 1, N'home', 1.00, N'10', N'14')
                """.formatted(studentMissingUic2Id, schoolHighId, schoolYearId));
        jdbc.sql("""
                INSERT INTO dbo.support_plans
                    (student_id, school_id, plan_type, status, primary_disability_code,
                     primary_program_service_code, lre_code, lre_gen_ed_pct)
                VALUES (?, ?, N'iep', N'active', N'10', N'194', N'110', 40.00)
                """).params(studentMissingUic2Id, schoolHighId).update();

        // Student 3: Missing UIC, Active IEP Sec 53a court-placed residency '09' (1.0000 SpEd Sec 53a)
        studentMissingUic3Id = insert(jdbc, """
                INSERT INTO dbo.students
                    (school_id, sis_id, first_name, last_name, birth_date, gender, grade_level, status)
                VALUES (%d, N'STU-UIC-3', N'Devon', N'Brooks', '2009-09-22', N'M', N'12', N'active')
                """.formatted(schoolHighId));
        insert(jdbc, """
                INSERT INTO dbo.enrollments
                    (student_id, school_id, school_year_id, start_date, grade_level, is_primary,
                     enrollment_role, fte, entry_code, residency_code)
                VALUES (%d, %d, %d, '2026-08-25', N'12', 1, N'home', 1.00, N'10', N'09')
                """.formatted(studentMissingUic3Id, schoolHighId, schoolYearId));
        jdbc.sql("""
                INSERT INTO dbo.support_plans
                    (student_id, school_id, plan_type, status, primary_disability_code,
                     primary_program_service_code, lre_code)
                VALUES (?, ?, N'iep', N'active', N'03', N'210', N'130')
                """).params(studentMissingUic3Id, schoolHighId).update();

        // Seed Fall Count Day audit totaling exactly 3.5000 FTE
        auditId = insert(jdbc, """
                INSERT INTO dbo.count_day_audits
                    (school_year_id, cycle_kind, count_date, status, total_students, present_count,
                     returned_count, pending_return_count, ineligible_count, total_claimed_fte, created_by_user_id)
                VALUES (%d, N'fall_october', '2026-10-07', N'in_review', 4, 4, 0, 0, 0, 3.5000, %d)
                """.formatted(schoolYearId, pupilAccountantId));
        jdbc.sql("""
                INSERT INTO dbo.count_day_student_determinations
                    (audit_id, student_id, school_id, grade_level, claimed_fte, audit_status)
                VALUES (?, ?, ?, N'10', 1.0000, N'present_on_count_day'),
                       (?, ?, ?, N'11', 0.5000, N'present_on_count_day'),
                       (?, ?, ?, N'10', 1.0000, N'present_on_count_day'),
                       (?, ?, ?, N'12', 1.0000, N'present_on_count_day')
                """).params(
                auditId, studentExistingUicId, schoolHighId,
                auditId, studentMissingUic1Id, schoolHighId,
                auditId, studentMissingUic2Id, schoolHighId,
                auditId, studentMissingUic3Id, schoolHighId).update();

        uicBatchService = new CepiUicXmlBatchService();
        worksheetService = new CountDayWorksheetService();
    }

    @AfterAll
    static void tearDown() {
        SharedSqlServer.dropDatabaseQuietly(dbName);
    }

    @Test
    @Order(1)
    void rbacEnforcesPermissionsForUicXmlAndForm4061Services() {
        assertThatThrownBy(() -> uicBatchService.generateRequestXmlBatch(ds, teacherId, schoolYearId, "28010"))
                .isInstanceOf(CepiAccessDeniedException.class);
        assertThatThrownBy(() -> uicBatchService.importResponseXml(ds, teacherId, 1L, "<RequestForUICResponse/>"))
                .isInstanceOf(CepiAccessDeniedException.class);
        assertThatThrownBy(() -> worksheetService.calculateAndSaveWorksheets(ds, teacherId, auditId))
                .isInstanceOf(CountDayAccessDeniedException.class);
        assertThatThrownBy(() -> worksheetService.certifyWorksheet(ds, registrarId, 1L))
                .isInstanceOf(CountDayAccessDeniedException.class);
    }

    @Test
    @Order(2)
    void generateRequestXmlBatchPersistsAuditRowLinksQueueAndEmitsSy2026Xml() throws SQLException {
        UicExportResult exported = uicBatchService.generateRequestXmlBatch(ds, registrarId, schoolYearId, "28010");
        exportedBatchId = exported.batch().id();

        assertThat(exported.studentCount()).isEqualTo(3);
        assertThat(exported.sha256Hex()).matches("^[0-9a-f]{64}$");
        assertThat(exported.batch().status()).isEqualTo("exported");
        assertThat(exported.batch().requestCount()).isEqualTo(3);
        assertThat(exported.batch().requestXmlSha256()).isEqualTo(exported.sha256Hex());
        assertThat(exported.batch().exportedAt()).isNotNull();

        assertThat(exported.xmlContent())
                .startsWith("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n")
                .contains("<RequestForUICGroup ")
                .contains("SchemaVersionMajor=\"2026\"")
                .contains("SchemaVersionMinor=\"2027\"")
                .contains("SchoolYear=\"2026-2027\"")
                .contains("<SubmittingEntityCode>28010</SubmittingEntityCode>")
                .contains("<LocalStudentId>STU-UIC-1</LocalStudentId>")
                .contains("<LocalStudentId>STU-UIC-2</LocalStudentId>")
                .contains("<LocalStudentId>STU-UIC-3</LocalStudentId>")
                .contains("<BuildingCode>04112</BuildingCode>")
                .doesNotContain("STU-UIC-0")
                .doesNotContain(SENTINEL_CIPHERTEXT);

        assertThat(CepiXmlVerifier.verifyStructure(
                exported.xmlContent().getBytes(StandardCharsets.UTF_8),
                CepiCollectionFamily.REQUEST_FOR_UIC)).isEmpty();

        List<UicBatchRow> batches = uicBatchService.listBatches(ds, schoolYearId);
        assertThat(batches).hasSize(1);
        assertThat(batches.getFirst().id()).isEqualTo(exportedBatchId);

        // Verify queue linkage to dbo.cepi_uic_requests
        try (Connection conn = ds.getConnection();
                PreparedStatement ps = conn.prepareStatement("""
                        SELECT COUNT(*) FROM dbo.cepi_uic_resolution_queue
                        WHERE uic_request_id = ? AND status COLLATE DATABASE_DEFAULT = N'exported'
                        """)) {
            ps.setLong(1, exportedBatchId);
            try (ResultSet rs = ps.executeQuery()) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getInt(1)).isEqualTo(3);
            }
        }
    }

    @Test
    @Order(3)
    void importResponseXmlRejectsXxeUpdatesCleanMatchAndFlagsConflicts() throws SQLException {
        String xxeXml = """
                <?xml version="1.0" encoding="UTF-8"?>
                <!DOCTYPE RequestForUICResponse [<!ENTITY xxe SYSTEM "file:///etc/passwd">]>
                <RequestForUICResponse><StudentResponse><LocalStudentId>&xxe;</LocalStudentId></StudentResponse></RequestForUICResponse>
                """;
        assertThatThrownBy(() -> uicBatchService.importResponseXml(ds, registrarId, exportedBatchId, xxeXml))
                .isInstanceOf(UicResponseParseException.class);

        String responseXml = """
                <?xml version="1.0" encoding="UTF-8"?>
                <RequestForUICResponse SchemaVersionMajor="2026" SchemaVersionMinor="2027">
                  <SubmittingEntity>
                    <SubmittingEntityCode>28010</SubmittingEntityCode>
                  </SubmittingEntity>
                  <StudentResponse>
                    <LocalStudentId>STU-UIC-1</LocalStudentId>
                    <Status>matched</Status>
                    <UIC>2039485761</UIC>
                    <MatchConfidence>exact</MatchConfidence>
                    <Message>Exact demographic match</Message>
                  </StudentResponse>
                  <StudentResponse>
                    <LocalStudentId>STU-UIC-2</LocalStudentId>
                    <Status>matched</Status>
                    <UIC>1029384756</UIC>
                    <MatchConfidence>exact</MatchConfidence>
                  </StudentResponse>
                  <StudentResponse>
                    <LocalStudentId>STU-UIC-3</LocalStudentId>
                    <Status>conflict</Status>
                    <CandidateUICs>
                      <UIC>3049586712</UIC>
                      <UIC>3049586713</UIC>
                    </CandidateUICs>
                    <MatchConfidence>near_match</MatchConfidence>
                    <Message>Multiple candidates returned</Message>
                  </StudentResponse>
                </RequestForUICResponse>
                """;

        UicImportResult imported = uicBatchService.importResponseXml(ds, registrarId, exportedBatchId, responseXml);
        assertThat(imported.matchedCount()).isEqualTo(1);
        assertThat(imported.conflictCount()).isEqualTo(2);
        assertThat(imported.errorCount()).isZero();
        assertThat(imported.responseXmlSha256()).matches("^[0-9a-f]{64}$");
        assertThat(imported.batch().status()).isEqualTo("partial_conflict");
        assertThat(imported.batch().importedAt()).isNotNull();

        // Verify clean match updated BOTH uic and state_student_id
        try (Connection conn = ds.getConnection();
                PreparedStatement ps = conn.prepareStatement(
                        "SELECT uic, state_student_id FROM dbo.students WHERE id = ?")) {
            ps.setLong(1, studentMissingUic1Id);
            try (ResultSet rs = ps.executeQuery()) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getString("uic")).isEqualTo("2039485761");
                assertThat(rs.getString("state_student_id")).isEqualTo("2039485761");
            }
        }

        // Verify duplicate-UIC conflict did NOT overwrite studentMissingUic2Id
        try (Connection conn = ds.getConnection();
                PreparedStatement ps = conn.prepareStatement(
                        "SELECT uic, state_student_id FROM dbo.students WHERE id = ?")) {
            ps.setLong(1, studentMissingUic2Id);
            try (ResultSet rs = ps.executeQuery()) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getString("uic")).isNull();
                assertThat(rs.getString("state_student_id")).isNull();
            }
        }

        // Verify dbo.record_changes logged actor on cepi_uic_requests
        try (Connection conn = ds.getConnection();
                PreparedStatement ps = conn.prepareStatement("""
                        SELECT COUNT(*) FROM dbo.record_changes
                        WHERE table_name COLLATE DATABASE_DEFAULT = N'cepi_uic_requests'
                          AND record_id = ?
                          AND actor_user_id = ?
                        """)) {
            ps.setLong(1, exportedBatchId);
            ps.setLong(2, registrarId);
            try (ResultSet rs = ps.executeQuery()) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getInt(1)).isGreaterThanOrEqualTo(1);
            }
        }
    }

    @Test
    @Order(4)
    void calculateCertifyAndRenderForm4061WorksheetsReconcileExactDecimal4Fte() {
        List<WorksheetRow> calculated = worksheetService.calculateAndSaveWorksheets(ds, pupilAccountantId, auditId);
        assertThat(calculated).hasSize(3);

        WorksheetRow ds4061 = calculated.stream()
                .filter(w -> CountDayWorksheetService.FORM_DS4061.equals(w.formCode()))
                .findFirst().orElseThrow();
        WorksheetRow wsA = calculated.stream()
                .filter(w -> CountDayWorksheetService.FORM_WORKSHEET_A.equals(w.formCode()))
                .findFirst().orElseThrow();
        WorksheetRow wsB = calculated.stream()
                .filter(w -> CountDayWorksheetService.FORM_WORKSHEET_B.equals(w.formCode()))
                .findFirst().orElseThrow();

        // Exact 4-decimal reconciliation:
        // Gen-Ed = 1.0000 (Elena) + 0.4000 (Sophia LRE 40%) = 1.4000
        // Shared-Time = 0.5000 (Marcus)
        // SpEd Sec 52 = 0.6000 (Sophia LRE 60% SpEd)
        // SpEd Sec 53a = 1.0000 (Devon residency 09)
        // Total = 3.5000 == Worksheet A (1.9000) + Worksheet B (1.6000)
        assertThat(ds4061.headcount()).isEqualTo(4);
        assertThat(ds4061.genEdFte()).isEqualByComparingTo(new BigDecimal("1.4000"));
        assertThat(ds4061.sharedTimeFte()).isEqualByComparingTo(new BigDecimal("0.5000"));
        assertThat(ds4061.spedSec52Fte()).isEqualByComparingTo(new BigDecimal("0.6000"));
        assertThat(ds4061.spedSec53aFte()).isEqualByComparingTo(new BigDecimal("1.0000"));
        assertThat(ds4061.totalFte()).isEqualByComparingTo(new BigDecimal("3.5000"));
        assertThat(ds4061.packetSha256()).matches("^[0-9a-f]{64}$");

        assertThat(wsA.totalFte()).isEqualByComparingTo(new BigDecimal("1.9000"));
        assertThat(wsB.totalFte()).isEqualByComparingTo(new BigDecimal("1.6000"));
        assertThat(wsA.totalFte().add(wsB.totalFte())).isEqualByComparingTo(ds4061.totalFte());
        assertThat(wsA.packetSha256()).isEqualTo(ds4061.packetSha256());
        assertThat(wsB.packetSha256()).isEqualTo(ds4061.packetSha256());

        // Certify all 3 worksheets
        for (WorksheetRow row : calculated) {
            WorksheetRow certified = worksheetService.certifyWorksheet(ds, pupilAccountantId, row.id());
            assertThat(certified.status()).isEqualTo("certified");
            assertThat(certified.certifiedByName()).isEqualTo("Jordan Accountant");
            assertThat(certified.certifiedAt()).isNotNull();
        }

        // Certified worksheets are immutable
        assertThatThrownBy(() -> worksheetService.calculateAndSaveWorksheets(ds, pupilAccountantId, auditId))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("immutable");

        // Render PDF + CSV packet
        Form4061PacketResult packet = worksheetService.renderPacketPdfAndCsv(ds, auditId);
        assertThat(packet.pdfFileName()).endsWith(".pdf");
        assertThat(packet.csvFileName()).endsWith(".csv");
        assertThat(packet.packetSha256()).isEqualTo(ds4061.packetSha256());
        assertThat(new String(packet.pdfBytes(), 0, 5, StandardCharsets.US_ASCII)).isEqualTo("%PDF-");

        String csv = new String(packet.csvBytes(), StandardCharsets.UTF_8);
        assertThat(csv)
                .contains("DS-4061,28010,Grand Traverse Area Schools,ALL,DISTRICT_TOTAL,District Unaudited Membership Total,4,1.4000,0.6000,1.0000,0.5000,3.5000")
                .contains("WORKSHEET_A,04112,Traverse Bay High School")
                .contains("WORKSHEET_B,04112,Traverse Bay High School")
                .doesNotContain(SENTINEL_CIPHERTEXT);

        assertThat(worksheetService.listWorksheetsForAudit(ds, auditId)).hasSize(3);
    }

    private static long createUserWithRole(
            JdbcClient jdbc, String email, String displayName, String roleKey, Long schoolId) {
        long userId = insert(jdbc, "INSERT INTO dbo.users (email, display_name, status) VALUES (N'"
                + email + "', N'" + displayName + "', N'active')");
        jdbc.sql("""
                INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id, active)
                SELECT ?, id, ?, 1 FROM dbo.roles WHERE role_key = ?
                """).params(userId, schoolId, roleKey).update();
        return userId;
    }

    private static long insert(JdbcClient jdbc, String sql) {
        return jdbc.sql(sql + "; SELECT CAST(SCOPE_IDENTITY() AS BIGINT);")
                .query(Long.class)
                .single();
    }
}
