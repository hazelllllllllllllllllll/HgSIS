package org.hydrogen.domain.cepi;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDate;
import java.util.List;
import java.util.Set;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.migration.HydrogenMigrator;
import org.hydrogen.db.test.SharedSqlServer;
import org.hydrogen.domain.cepi.CepiWorkbenchModels.CepiAccessDeniedException;
import org.hydrogen.domain.cepi.CepiWorkbenchModels.CepiDashboardSnapshot;
import org.hydrogen.domain.cepi.CepiWorkbenchModels.CepiXmlDownload;
import org.hydrogen.domain.cepi.CepiWorkbenchModels.CollectionRunDetail;
import org.hydrogen.domain.cepi.CepiWorkbenchModels.CollectionRunSummary;
import org.hydrogen.domain.cepi.CepiWorkbenchModels.CreateSection25eClaimRequest;
import org.hydrogen.domain.cepi.CepiWorkbenchModels.EemEntityView;
import org.hydrogen.domain.cepi.CepiWorkbenchModels.Section25eClaimView;
import org.hydrogen.domain.cepi.CepiWorkbenchModels.UicImportResult;
import org.hydrogen.domain.cepi.CepiWorkbenchModels.UicQueueItemView;
import org.hydrogen.domain.cepi.CepiWorkbenchModels.UpsertEemEntityRequest;
import org.hydrogen.domain.cepi.CepiWorkbenchModels.ValidationIssueView;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

/**
 * Live SQL Server end-to-end integration tests for {@link CepiWorkbenchService}:
 * MSDS (Fall General), TSDL, and REP XML generation through {@code hydrogen-cepi-mi},
 * validation drilldown &amp; fix links, privacy-only boolean indicator extraction, prior-run diff,
 * certification gate, UIC scan/export/import, EEM sync, and Section 25e claims.
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class CepiWorkbenchServiceTest {

    private static final String SENTINEL_CIPHERTEXT = "SEALED-STABILITY-NARRATIVE-NEVER-LEAK-INTO-CEPI";

    private static String dbName;
    private static DriverManagerDataSource ds;
    private static CepiWorkbenchService service;

    private static long districtId;
    private static long schoolHighId;
    private static long schoolYearId;
    private static long adminId;
    private static long pupilAccountantId;
    private static long registrarId;
    private static long spedDirectorId;
    private static long teacherId;

    private static long studentCleanId;
    private static long studentMissingUicId;
    private static long initialFallRunId;

    @BeforeAll
    static void setup() {
        dbName = SharedSqlServer.createDatabase("cepi_workbench_domain");
        ds = new DriverManagerDataSource(
                SharedSqlServer.jdbcUrl(dbName), SharedSqlServer.username(), SharedSqlServer.password());
        TenantDescriptor tenant = new TenantDescriptor(
                "cepi-dom",
                "Grand Traverse Area Schools",
                Set.of("cepi-dom.test"),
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
                VALUES (N'cepi-dom', N'Grand Traverse Area Schools', N'28010')
                """);
        schoolHighId = insert(jdbc, """
                INSERT INTO dbo.schools (district_id, name, state_school_code)
                VALUES (%d, N'Traverse Bay High School', N'04112')
                """.formatted(districtId));
        schoolYearId = insert(jdbc, """
                INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current)
                VALUES (N'2026-27', '2026-08-25', '2027-06-15', 1)
                """);
        long termId = insert(jdbc, """
                INSERT INTO dbo.terms (school_year_id, name, starts_on, ends_on, code, is_current)
                VALUES (%d, N'Semester 1', '2026-08-25', '2027-01-22', N'S1', 1)
                """.formatted(schoolYearId));
        long gradingPeriodId = insert(jdbc, """
                INSERT INTO dbo.grading_periods (school_year_id, term_id, code, name, starts_on, ends_on, status)
                VALUES (%d, %d, N'Q1', N'Quarter 1', '2026-08-25', '2026-10-30', N'posted')
                """.formatted(schoolYearId, termId));

        adminId = createUserWithRole(jdbc, "admin@cepi-dom.test", "Taylor Admin", "district_admin", null);
        pupilAccountantId = createUserWithRole(jdbc, "pupil@cepi-dom.test", "Jordan Accountant", "pupil_accountant", null);
        registrarId = createUserWithRole(jdbc, "reg@cepi-dom.test", "Morgan Registrar", "registrar", null);
        spedDirectorId = createUserWithRole(jdbc, "sped@cepi-dom.test", "Riley SpEdDirector", "sped_director", null);
        teacherId = createUserWithRole(jdbc, "teacher@cepi-dom.test", "Casey Educator", "teacher", schoolHighId);

        // Staff profile, active MDE credential, and active REP assignment for teacherId
        jdbc.sql("UPDATE dbo.users SET state_staff_id = N'482910' WHERE id = ?").param(teacherId).update();
        jdbc.sql("""
                INSERT INTO dbo.staff_profiles
                    (user_id, pic, employee_number, legal_first_name, legal_last_name, birth_date,
                     hire_date, employment_status, primary_school_id, fte, job_title)
                VALUES (?, N'482910', N'EMP-482', N'Casey', N'Educator', '1986-03-19',
                        '2021-08-18', N'active', ?, 1.00, N'Mathematics Teacher')
                """).params(teacherId, schoolHighId).update();
        jdbc.sql("""
                INSERT INTO dbo.staff_credentials
                    (user_id, credential_number, credential_type, issued_on, expires_on, endorsements_json, status)
                VALUES (?, N'MI-PRO-55210', N'professional_teaching', '2022-07-01', '2029-06-30', N'["EX"]', N'active')
                """).param(teacherId).update();
        jdbc.sql("""
                INSERT INTO dbo.staff_rep_assignments
                    (user_id, school_year_id, school_id, rep_assignment_code, rep_field_code, grade_span, fte, active)
                VALUES (?, ?, ?, N'00001', N'EX', N'09-12', 1.00, 1)
                """).params(teacherId, schoolYearId, schoolHighId).update();

        // Student 1: Clean 10-digit UIC + IEP + EL + Free Lunch + McKinney-Vento (with sealed ciphertext sentinel)
        studentCleanId = insert(jdbc, """
                INSERT INTO dbo.students
                    (school_id, sis_id, state_student_id, uic, first_name, last_name, birth_date, gender, grade_level, status)
                VALUES (%d, N'STU-9001', N'1029384756', N'1029384756', N'Elena', N'Vargas',
                        '2011-04-12', N'F', N'10', N'active')
                """.formatted(schoolHighId));
        insert(jdbc, """
                INSERT INTO dbo.enrollments
                    (student_id, school_id, school_year_id, start_date, grade_level, is_primary, enrollment_role, fte, entry_code)
                VALUES (%d, %d, %d, '2026-08-25', N'10', 1, N'home', 1.00, N'10')
                """.formatted(studentCleanId, schoolHighId, schoolYearId));
        jdbc.sql("""
                INSERT INTO dbo.support_plans
                    (student_id, school_id, plan_type, status, primary_disability_code, lre_code)
                VALUES (?, ?, N'iep', N'active', N'10', N'110')
                """).params(studentCleanId, schoolHighId).update();
        jdbc.sql("""
                INSERT INTO dbo.student_el_profiles
                    (student_id, school_id, home_language_code, primary_language_code, el_status)
                VALUES (?, ?, N'spa', N'spa', N'active_el')
                """).params(studentCleanId, schoolHighId).update();
        jdbc.sql("""
                INSERT INTO dbo.cafeteria_student_eligibility
                    (student_id, school_year_id, eligibility_status, basis_code, effective_from, active)
                VALUES (?, ?, N'free', N'direct_cert_snap', '2026-08-25', 1)
                """).params(studentCleanId, schoolYearId).update();
        jdbc.sql("""
                INSERT INTO dbo.student_stability_cases
                    (student_id, school_year_id, program_type, status, identified_on,
                     school_of_origin_id, liaison_user_id, notes_ciphertext, kek_version)
                VALUES (?, ?, N'mckinney_vento', N'active', '2026-09-01', ?, ?, ?, N'v1-test-kek')
                """).params(studentCleanId, schoolYearId, schoolHighId, adminId, SENTINEL_CIPHERTEXT).update();

        // Student 2: Missing UIC (triggers MSDS_INVALID_UIC error and UIC resolution queue flow)
        studentMissingUicId = insert(jdbc, """
                INSERT INTO dbo.students
                    (school_id, sis_id, first_name, last_name, birth_date, gender, grade_level, status)
                VALUES (%d, N'STU-9002', N'Marcus', N'Patel', '2010-11-08', N'M', N'11', N'active')
                """.formatted(schoolHighId));
        insert(jdbc, """
                INSERT INTO dbo.enrollments
                    (student_id, school_id, school_year_id, start_date, grade_level, is_primary, enrollment_role, fte, entry_code)
                VALUES (%d, %d, %d, '2026-08-25', N'11', 1, N'home', 1.00, N'10')
                """.formatted(studentMissingUicId, schoolHighId, schoolYearId));

        // Course, section, teacher, schedule, and posted term mark for TSDL
        long courseId = insert(jdbc, """
                INSERT INTO dbo.courses (district_id, course_code, title, sced_code, credits, gpa_weight_tier)
                VALUES (%d, N'ALG2', N'Algebra II', N'02056', 1.00, N'standard')
                """.formatted(districtId));
        long sectionId = insert(jdbc, """
                INSERT INTO dbo.sections (school_year_id, term_id, school_id, course_id, section_number)
                VALUES (%d, %d, %d, %d, N'01')
                """.formatted(schoolYearId, termId, schoolHighId, courseId));
        jdbc.sql("""
                INSERT INTO dbo.section_teachers (section_id, user_id, teacher_role, active)
                VALUES (?, ?, N'primary', 1)
                """).params(sectionId, teacherId).update();
        jdbc.sql("""
                INSERT INTO dbo.student_schedules (student_id, section_id, start_date, status)
                VALUES (?, ?, '2026-08-25', N'active')
                """).params(studentCleanId, sectionId).update();
        jdbc.sql("""
                INSERT INTO dbo.term_marks
                    (student_id, section_id, grading_period_id, school_year_id, school_id,
                     letter_grade, credits_attempted, credits_earned, status)
                VALUES (?, ?, ?, ?, ?, N'A', 1.00, 1.00, N'posted')
                """).params(studentCleanId, sectionId, gradingPeriodId, schoolYearId, schoolHighId).update();

        service = new CepiWorkbenchService();
    }

    @AfterAll
    static void tearDown() {
        SharedSqlServer.dropDatabaseQuietly(dbName);
    }

    @Test
    @Order(1)
    void roleAccessMatrixIsEnforcedForViewManageAndCertify() {
        assertThat(service.hasViewAccess(ds, adminId)).isTrue();
        assertThat(service.hasManageAccess(ds, adminId)).isTrue();
        assertThat(service.hasCertifyAccess(ds, adminId)).isTrue();
        assertThat(service.hasXmlExportAccess(ds, adminId)).isTrue();

        assertThat(service.hasViewAccess(ds, pupilAccountantId)).isTrue();
        assertThat(service.hasManageAccess(ds, pupilAccountantId)).isTrue();
        assertThat(service.hasCertifyAccess(ds, pupilAccountantId)).isTrue();
        assertThat(service.hasXmlExportAccess(ds, pupilAccountantId)).isFalse();

        assertThat(service.hasViewAccess(ds, registrarId)).isTrue();
        assertThat(service.hasManageAccess(ds, registrarId)).isTrue();
        assertThat(service.hasCertifyAccess(ds, registrarId)).isFalse();
        assertThat(service.hasXmlExportAccess(ds, registrarId)).isFalse();

        assertThat(service.hasViewAccess(ds, spedDirectorId)).isTrue();
        assertThat(service.hasManageAccess(ds, spedDirectorId)).isFalse();
        assertThat(service.hasCertifyAccess(ds, spedDirectorId)).isFalse();
        assertThat(service.hasXmlExportAccess(ds, spedDirectorId)).isFalse();

        assertThat(service.hasViewAccess(ds, teacherId)).isFalse();
        assertThatThrownBy(() -> service.loadDashboard(ds, teacherId, null))
                .isInstanceOf(CepiAccessDeniedException.class);
        assertThatThrownBy(() -> service.syncEemEntitiesFromSchools(ds, spedDirectorId))
                .isInstanceOf(CepiAccessDeniedException.class);
    }

    @Test
    @Order(2)
    void eemSyncAndUpsertPopulateDistrictAndBuildingEntities() {
        int synced = service.syncEemEntitiesFromSchools(ds, registrarId);
        assertThat(synced).isEqualTo(2);

        // Upsert grade range on building so EEM validation checks grades too
        EemEntityView updated = service.upsertEemEntity(ds, registrarId, new UpsertEemEntityRequest(
                "04112", "Traverse Bay High School", "school_building", "28010", schoolHighId, "09-12", true));
        assertThat(updated.gradeRange()).isEqualTo("09-12");
        assertThat(updated.schoolId()).isEqualTo(schoolHighId);
        assertThat(updated.schoolName()).isEqualTo("Traverse Bay High School");

        List<EemEntityView> entities = service.listEemEntities(ds, spedDirectorId);
        assertThat(entities).extracting(EemEntityView::entityCode).containsExactly("28010", "04112");
    }

    @Test
    @Order(3)
    void fallGeneralMsdsCapturesMissingUicErrorBlocksCertificationAndPreservesPrivacy() throws SQLException {
        CollectionRunDetail run = service.generateAndValidateRun(ds, registrarId, "fall_general", "Initial Fall draft");
        initialFallRunId = run.run().id();

        assertThat(run.run().collectionType()).isEqualTo("fall_general");
        assertThat(run.run().districtEemCode()).isEqualTo("28010");
        assertThat(run.run().recordCount()).isEqualTo(2);
        assertThat(run.run().status()).isEqualTo("draft");
        assertThat(run.run().openErrorCount()).isGreaterThanOrEqualTo(1);
        assertThat(run.run().xmlSha256Hex()).matches("^[0-9a-f]{64}$");
        assertThat(run.run().xmlVerified()).isTrue();

        // Missing UIC surfaced with student deep link
        ValidationIssueView uicIssue = run.issues().stream()
                .filter(i -> "MSDS_INVALID_UIC".equals(i.ruleCode()))
                .findFirst()
                .orElseThrow();
        assertThat(uicIssue.severity()).isEqualTo("error");
        assertThat(uicIssue.entityKind()).isEqualTo("student");
        assertThat(uicIssue.entityId()).isEqualTo(studentMissingUicId);
        assertThat(uicIssue.fixHref()).isEqualTo("/students/" + studentMissingUicId);

        // Certification gate blocks while open errors remain (and registrar lacks certify perm)
        assertThatThrownBy(() -> service.certifyRun(ds, registrarId, initialFallRunId))
                .isInstanceOf(CepiAccessDeniedException.class);
        assertThatThrownBy(() -> service.certifyRun(ds, pupilAccountantId, initialFallRunId))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("open error");

        // Privacy invariant: registrar and sped_director are DENIED unredacted XML export (P0-10).
        assertThatThrownBy(() -> service.downloadRunXml(ds, registrarId, initialFallRunId))
                .isInstanceOf(CepiAccessDeniedException.class);
        assertThatThrownBy(() -> service.downloadRunXml(ds, spedDirectorId, initialFallRunId))
                .isInstanceOf(CepiAccessDeniedException.class);

        // Privacy invariant: sealed McKinney-Vento ciphertext NEVER appears in XML or student snapshots
        CepiXmlDownload draftXml = service.downloadRunXml(ds, adminId, initialFallRunId);
        assertThat(draftXml.xmlContent())
                .contains("<GeneralCollection")
                .contains("<FreeReducedLunch>F</FreeReducedLunch>")
                .contains("<Homeless>true</Homeless>")
                .contains("<EnglishLearner>true</EnglishLearner>")
                .contains("<SpecialEducation>")
                .doesNotContain(SENTINEL_CIPHERTEXT)
                .doesNotContain("direct_cert_snap");

        try (Connection conn = ds.getConnection();
                PreparedStatement ps = conn.prepareStatement("""
                        SELECT econ_disadv, sped_flag, el_flag, homeless_flag, snapshot_json
                        FROM dbo.cepi_collection_student_snapshots
                        WHERE run_id = ? AND student_id = ?
                        """)) {
            ps.setLong(1, initialFallRunId);
            ps.setLong(2, studentCleanId);
            try (ResultSet rs = ps.executeQuery()) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getBoolean("econ_disadv")).isTrue();
                assertThat(rs.getBoolean("sped_flag")).isTrue();
                assertThat(rs.getBoolean("el_flag")).isTrue();
                assertThat(rs.getBoolean("homeless_flag")).isTrue();
                assertThat(rs.getString("snapshot_json"))
                        .doesNotContain(SENTINEL_CIPHERTEXT)
                        .doesNotContain("direct_cert_snap");
            }
        }
    }

    @Test
    @Order(4)
    void uicQueueScanExportAndImportUpdatesStudentsAndResolvesQueue() throws SQLException {
        int enqueued = service.scanMissingUicsIntoQueue(ds, registrarId);
        assertThat(enqueued).isEqualTo(1);
        // Second scan is idempotent
        assertThat(service.scanMissingUicsIntoQueue(ds, registrarId)).isZero();

        byte[] csvBytes = service.exportUicRequestCsv(ds, registrarId);
        String csvText = new String(csvBytes, StandardCharsets.UTF_8);
        assertThat(csvText).contains("LocalID,StudentID,LastName,FirstName");
        assertThat(csvText).contains("STU-9002");

        List<UicQueueItemView> exportedQueue = service.listUicQueue(ds, registrarId);
        assertThat(exportedQueue).hasSize(1);
        assertThat(exportedQueue.getFirst().status()).isEqualTo("exported");
        assertThat(exportedQueue.getFirst().requestBatchKey()).startsWith("UIC-");

        // Import matched 10-digit UIC + an invalid row to verify validation counts
        String importCsv = """
                LocalID,UIC
                STU-9002,2039485761
                UNKNOWN-99,9999999999
                """;
        UicImportResult importResult = service.importMatchedUicsCsv(ds, registrarId, importCsv);
        assertThat(importResult.matchedCount()).isEqualTo(1);
        assertThat(importResult.errorCount()).isEqualTo(1);

        // Verify dbo.students.state_student_id and dbo.students.uic were both updated
        try (Connection conn = ds.getConnection();
                PreparedStatement ps = conn.prepareStatement(
                        "SELECT state_student_id, uic FROM dbo.students WHERE id = ?")) {
            ps.setLong(1, studentMissingUicId);
            try (ResultSet rs = ps.executeQuery()) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getString("state_student_id")).isEqualTo("2039485761");
                assertThat(rs.getString("uic")).isEqualTo("2039485761");
            }
        }

        List<UicQueueItemView> resolvedQueue = service.listUicQueue(ds, registrarId);
        assertThat(resolvedQueue.getFirst().status()).isEqualTo("matched");
        assertThat(resolvedQueue.getFirst().matchedUic()).isEqualTo("2039485761");
    }

    @Test
    @Order(5)
    void cleanMsdsRegenerationShowsPriorRunDiffExportsAndCertifies() {
        CollectionRunDetail cleanRun = service.generateAndValidateRun(
                ds, pupilAccountantId, "fall_general", "Clean Fall submission");

        assertThat(cleanRun.run().status()).isEqualTo("validated");
        assertThat(cleanRun.run().openErrorCount()).isZero();
        assertThat(cleanRun.run().xmlVerified()).isTrue();
        assertThat(cleanRun.issues().stream().filter(i -> "error".equals(i.severity()))).isEmpty();

        // Prior-run diff compares against initialFallRunId and captures UIC change (NEVER homeless flag)
        assertThat(cleanRun.diffAgainstPrior().priorRunId()).isEqualTo(initialFallRunId);
        assertThat(cleanRun.diffAgainstPrior().changedCount()).isEqualTo(1);
        assertThat(cleanRun.diffAgainstPrior().sampleChanges())
                .anyMatch(s -> s.contains("Marcus Patel") && s.contains("2039485761"))
                .noneMatch(s -> s.toLowerCase(java.util.Locale.ROOT).contains("homeless"));

        // Download transitions validated -> exported (district_admin holds state_reporting.cepi_xml_export)
        assertThatThrownBy(() -> service.downloadRunXml(ds, registrarId, cleanRun.run().id()))
                .isInstanceOf(CepiAccessDeniedException.class);
        CepiXmlDownload download = service.downloadRunXml(ds, adminId, cleanRun.run().id());
        assertThat(download.verified()).isTrue();
        assertThat(download.fileName()).startsWith("cepi-fall_general-28010-");
        assertThat(download.xmlContent()).contains("<UIC>2039485761</UIC>");

        // Certify succeeds for pupil_accountant once clean
        CollectionRunSummary certified = service.certifyRun(ds, pupilAccountantId, cleanRun.run().id());
        assertThat(certified.status()).isEqualTo("certified");
        assertThat(certified.certifiedAt()).isNotNull();
        assertThat(certified.certifiedByName()).isEqualTo("Jordan Accountant");
    }

    @Test
    @Order(6)
    void tsdlAndRepGenerateVerifiedXmlThroughHydrogenCepiMi() {
        CollectionRunDetail tsdlRun = service.generateAndValidateRun(ds, pupilAccountantId, "tsdl", "Annual TSDL");
        assertThat(tsdlRun.run().status()).isEqualTo("validated");
        assertThat(tsdlRun.run().recordCount()).isEqualTo(1);
        assertThat(tsdlRun.run().openErrorCount()).isZero();
        assertThat(tsdlRun.run().xmlVerified()).isTrue();

        CepiXmlDownload tsdlXml = service.downloadRunXml(ds, adminId, tsdlRun.run().id());
        assertThat(tsdlXml.xmlContent())
                .contains("<TSDLCollection")
                .contains("<StudentCourseRecord>")
                .contains("<UIC>1029384756</UIC>")
                .contains("<PIC>482910</PIC>")
                .contains("<SCEDCourseCode>02056</SCEDCourseCode>")
                .contains("<CompletionStatus>CP</CompletionStatus>");

        CollectionRunDetail repRun = service.generateAndValidateRun(ds, pupilAccountantId, "rep", "Fall REP");
        assertThat(repRun.run().status()).isEqualTo("validated");
        assertThat(repRun.run().recordCount()).isEqualTo(1);
        assertThat(repRun.run().openErrorCount()).isZero();
        assertThat(repRun.run().xmlVerified()).isTrue();

        CepiXmlDownload repXml = service.downloadRunXml(ds, adminId, repRun.run().id());
        assertThat(repXml.xmlContent())
                .contains("<REPCollection")
                .contains("<PersonnelRecord>")
                .contains("<PIC>482910</PIC>")
                .contains("<AssignmentCode>00001</AssignmentCode>")
                .contains("<CertificationStatus>VALID</CertificationStatus>");
    }

    @Test
    @Order(7)
    void section25eClaimsLifecycleAndDashboardSnapshotReflectLiveState() {
        Section25eClaimView created = service.createSection25eClaim(ds, registrarId, new CreateSection25eClaimRequest(
                studentMissingUicId, "82015", "Prior Transfer District",
                LocalDate.of(2026, 11, 12), new BigDecimal("0.75"), "Mid-year transfer"));
        assertThat(created.status()).isEqualTo("draft");
        assertThat(created.claimedFte()).isEqualByComparingTo("0.75");
        assertThat(created.uic()).isEqualTo("2039485761");

        Section25eClaimView approved = service.updateSection25eStatus(
                ds, pupilAccountantId, created.id(), "approved", "Approved by ISD auditor");
        assertThat(approved.status()).isEqualTo("approved");
        assertThat(approved.notes()).isEqualTo("Approved by ISD auditor");

        List<Section25eClaimView> claims = service.listSection25eClaims(ds, spedDirectorId);
        assertThat(claims).hasSize(1);

        CepiDashboardSnapshot dashboard = service.loadDashboard(ds, pupilAccountantId, null);
        assertThat(dashboard.currentSchoolYearId()).isEqualTo(schoolYearId);
        assertThat(dashboard.districtEemCode()).isEqualTo("28010");
        assertThat(dashboard.canManage()).isTrue();
        assertThat(dashboard.canCertify()).isTrue();
        assertThat(dashboard.totalRuns()).isEqualTo(4);
        assertThat(dashboard.certifiedRuns()).isEqualTo(1);
        assertThat(dashboard.missingUicCount()).isZero();
        assertThat(dashboard.activeSection25eCount()).isEqualTo(1);
        assertThat(dashboard.selectedRun()).isNotNull();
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
