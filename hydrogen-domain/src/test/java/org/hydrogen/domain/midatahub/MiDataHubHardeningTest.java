package org.hydrogen.domain.midatahub;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.migration.HydrogenMigrator;
import org.hydrogen.db.test.SharedSqlServer;
import org.hydrogen.domain.midatahub.MiDataHubEdFiPayloadValidator.AttendanceInput;
import org.hydrogen.domain.midatahub.MiDataHubEdFiPayloadValidator.CourseInput;
import org.hydrogen.domain.midatahub.MiDataHubEdFiPayloadValidator.PublishPreflightSnapshot;
import org.hydrogen.domain.midatahub.MiDataHubEdFiPayloadValidator.SchoolInput;
import org.hydrogen.domain.midatahub.MiDataHubEdFiPayloadValidator.SectionInput;
import org.hydrogen.domain.midatahub.MiDataHubEdFiPayloadValidator.StudentInput;
import org.hydrogen.domain.midatahub.MiDataHubEdFiPayloadValidator.TermGradeInput;
import org.hydrogen.domain.midatahub.MiDataHubEdFiPayloadValidator.ValidationOutcome;
import org.hydrogen.domain.midatahub.MiDataHubSisModels.MiDataHubSisException;
import org.hydrogen.domain.midatahub.MiDataHubSisModels.PreflightValidationReport;
import org.hydrogen.domain.midatahub.MiDataHubSisModels.PublishRunResult;
import org.hydrogen.domain.midatahub.MiDataHubSisModels.SaveSettingsRequest;
import org.hydrogen.domain.midatahub.MiDataHubSisModels.SnackPackCourseRecord;
import org.hydrogen.domain.midatahub.MiDataHubSisModels.SnackPackImportView;
import org.hydrogen.domain.midatahub.MiDataHubSisModels.SnackPackProfile;
import org.hydrogen.dr.crypto.KeyEncryptionKey;
import org.hydrogen.dr.crypto.KeyRing;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

/**
 * Pure unit + offline SQL Server hardening tests for {@link MiDataHubEdFiPayloadValidator}
 * and {@link MiDataHubSisService} Michigan Snack-Pack transfer intake.
 *
 * <p>Requires zero live MiDataHub credentials and zero outbound network access.
 */
class MiDataHubHardeningTest {

    private static final String DISTRICT_SLUG = "midatahub-hardening";
    private static final Instant FIXED_NOW = Instant.parse("2026-10-21T16:30:00Z");

    private static String dbName;
    private static DriverManagerDataSource ds;
    private static JdbcClient jdbc;
    private static KeyRing keyRing;
    private static Clock fixedClock;
    private static MiDataHubSisService service;

    private static long adminUserId;
    private static long registrarUserId;
    private static long formattedStudentId;

    @BeforeAll
    static void migrateAndSeed() {
        dbName = SharedSqlServer.createDatabase("midatahub_hardening");
        ds = new DriverManagerDataSource(
                SharedSqlServer.jdbcUrl(dbName), SharedSqlServer.username(), SharedSqlServer.password());
        new HydrogenMigrator().migrateDistrict(district(), ds);
        jdbc = JdbcClient.create(ds);

        keyRing = KeyRing.of(KeyEncryptionKey.generate("kek-v1"));
        fixedClock = Clock.fixed(FIXED_NOW, ZoneOffset.UTC);
        service = new MiDataHubSisService(keyRing, new SisEdFiOdsPublisherClient(false), fixedClock);

        // Intentionally seed 4-digit district code and 3-digit building code to exercise non-blocking warnings.
        long distId = insert(
                "INSERT INTO dbo.districts (slug, name, state_district_code) "
                        + "VALUES (N'midatahub-hardening', N'Cedar Creek Public Schools', N'8101')");
        long schoolId = insert(
                "INSERT INTO dbo.schools (district_id, name, state_school_code) "
                        + "VALUES (" + distId + ", N'Cedar Creek High', N'810')");
        long yearId = insert(
                "INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) "
                        + "VALUES (N'2026-27', '2026-08-25', '2027-06-15', 1)");
        long termId = insert(
                "INSERT INTO dbo.terms (school_year_id, name, starts_on, ends_on, code, is_current) "
                        + "VALUES (" + yearId + ", N'Semester 1', '2026-08-25', '2027-01-20', N'S1', 1)");
        long gpId = insert(
                "INSERT INTO dbo.grading_periods (school_year_id, term_id, code, name, starts_on, ends_on, status) "
                        + "VALUES (" + yearId + ", " + termId + ", N'Q1', N'Quarter 1', '2026-08-25', '2026-11-15', N'posted')");
        long courseId = insert(
                "INSERT INTO dbo.courses (district_id, school_id, course_code, title, sced_code, credits) "
                        + "VALUES (" + distId + ", " + schoolId + ", N'MTH101', N'Algebra 1', N'02052', 1.00)");
        long sectionId = insert(
                "INSERT INTO dbo.sections (school_year_id, term_id, school_id, course_id, section_number, room, active) "
                        + "VALUES (" + yearId + ", " + termId + ", " + schoolId + ", " + courseId + ", N'01', N'105', 1)");

        adminUserId = insert(
                "INSERT INTO dbo.users (email, display_name, state_staff_id) "
                        + "VALUES (N'admin@cedar.test', N'Dana Admin', N'710001')");
        registrarUserId = insert(
                "INSERT INTO dbo.users (email, display_name, state_staff_id) "
                        + "VALUES (N'registrar@cedar.test', N'Sam Registrar', N'710002')");
        assignRole(adminUserId, "district_admin", null);
        assignRole(registrarUserId, "registrar", schoolId);

        // Student 1: valid 10-digit UIC stored with whitespace and hyphen separators.
        formattedStudentId = insert(
                "INSERT INTO dbo.students (school_id, sis_id, state_student_id, first_name, last_name, birth_date, gender, grade_level, status) "
                        + "VALUES (" + schoolId + ", N'HD-1001', N' 1029-384 756 ', N'Maya', N'Chen', '2011-04-12', N'F', N'10', N'active')");
        // Students 2 & 3: distinct raw strings that collide on the exact same 10-digit normalized UIC.
        insert("INSERT INTO dbo.students (school_id, sis_id, state_student_id, first_name, last_name, grade_level, status) "
                + "VALUES (" + schoolId + ", N'HD-1002', N'2223334445', N'Liam', N'DuplicateOne', N'10', N'active')");
        insert("INSERT INTO dbo.students (school_id, sis_id, state_student_id, first_name, last_name, grade_level, status) "
                + "VALUES (" + schoolId + ", N'HD-1003', N'2223-334-445', N'Nora', N'DuplicateTwo', N'10', N'active')");
        // Student 4: malformed 9-digit UIC.
        insert("INSERT INTO dbo.students (school_id, sis_id, state_student_id, first_name, last_name, grade_level, status) "
                + "VALUES (" + schoolId + ", N'HD-1004', N'987654321', N'Eli', N'ShortUic', N'09', N'active')");

        // Out-of-range posted term grade (175.000 exceeds Ed-Fi 0.00..150.00 invariant while passing SQL DECIMAL(6,3)).
        jdbc.sql("""
                INSERT INTO dbo.term_marks
                    (student_id, section_id, grading_period_id, school_year_id, school_id,
                     percentage, letter_grade, gpa_points, credits_attempted, credits_earned, status)
                VALUES (?, ?, ?, ?, ?, 175.000, N'A+', 4.000, 0.50, 0.50, N'posted')
                """)
                .params(formattedStudentId, sectionId, gpId, yearId, schoolId).update();
    }

    @AfterAll
    static void tearDown() {
        SharedSqlServer.dropDatabaseQuietly(dbName);
    }

    // ---- 1. Pure Unit Tests: MiDataHubEdFiPayloadValidator ---------------------------------------------

    @Test
    void validMichiganDistrictBuildingUicAndGradePayloadsProduceZeroWarningsAndZeroErrors() {
        PublishPreflightSnapshot snapshot = new PublishPreflightSnapshot(
                "81010",
                2026,
                List.of(new SchoolInput(1L, "Pioneer High School", "08101")),
                List.of(new CourseInput(10L, 1L, "ALG101", "Algebra 1")),
                List.of(new SectionInput(100L, 1L, "ALG101", "01")),
                List.of(
                        new StudentInput(1001L, "ST-1", "1029384756", "Maya", "Chen"),
                        new StudentInput(1002L, "ST-2", " 9876-543 210 ", "Devon", "Brooks")),
                List.of(new AttendanceInput(
                        500L,
                        1001L,
                        1L,
                        LocalDate.of(2026, 10, 15),
                        "uri://ed-fi.org/AttendanceEventCategoryDescriptor#In Attendance")),
                List.of(
                        new TermGradeInput(600L, 1001L, 100L, "ALG101", new BigDecimal("0.00"), "E"),
                        new TermGradeInput(601L, 1001L, 100L, "ALG101", new BigDecimal("94.50"), "A"),
                        new TermGradeInput(602L, 1002L, 100L, "ALG101", new BigDecimal("150.00"), "A+"),
                        new TermGradeInput(603L, 1002L, 100L, "ALG101", null, "P")));

        ValidationOutcome outcome = MiDataHubEdFiPayloadValidator.evaluate(snapshot);
        PreflightValidationReport report = outcome.report();

        assertThat(report.warnings()).isEmpty();
        assertThat(report.warningCount()).isZero();
        assertThat(report.blockingErrors()).isEmpty();
        assertThat(report.blockingErrorCount()).isZero();
        assertThat(report.clean()).isTrue();
        assertThat(report.publishable()).isTrue();

        assertThat(outcome.validNormalizedUicByStudentId())
                .containsEntry(1001L, "1029384756")
                .containsEntry(1002L, "9876543210");
        assertThat(outcome.duplicateUics()).isEmpty();
        assertThat(outcome.invalidCourseIds()).isEmpty();
        assertThat(outcome.invalidSectionIds()).isEmpty();
        assertThat(outcome.invalidAttendanceIds()).isEmpty();
        assertThat(outcome.invalidGradeIds()).isEmpty();
    }

    @Test
    void validatorSurfacesSpecificDiagnosticsForMalformedUicDuplicatesCodesGradesAndDescriptors() {
        PublishPreflightSnapshot snapshot = new PublishPreflightSnapshot(
                "8101",
                1999,
                List.of(new SchoolInput(1L, "North High", "810")),
                List.of(new CourseInput(10L, 1L, "  ", "Nameless Course")),
                List.of(
                        new SectionInput(100L, 1L, "", "01"),
                        new SectionInput(101L, 999L, "BIO101", "02")),
                List.of(
                        new StudentInput(1L, "ST-MISSING", null, "Alex", "NoUic"),
                        new StudentInput(2L, "ST-NINE", "123456789", "Sam", "NineDigits"),
                        new StudentInput(3L, "ST-DUP-A", "5556667778", "Jordan", "DupA"),
                        new StudentInput(4L, "ST-DUP-B", "5556-667 778", "Taylor", "DupB")),
                List.of(
                        new AttendanceInput(500L, 3L, 1L, LocalDate.of(2026, 10, 15), null),
                        new AttendanceInput(501L, 3L, 1L, LocalDate.of(2026, 10, 16), "Present"),
                        new AttendanceInput(
                                502L,
                                3L,
                                1L,
                                null,
                                "uri://ed-fi.org/AttendanceEventCategoryDescriptor#In Attendance")),
                List.of(
                        new TermGradeInput(600L, 3L, 100L, "BIO101", new BigDecimal("-0.01"), "E"),
                        new TermGradeInput(601L, 3L, 100L, "BIO101", new BigDecimal("150.01"), "A+"),
                        new TermGradeInput(602L, 3L, 100L, " ", new BigDecimal("88.00"), "B+")));

        ValidationOutcome outcome = MiDataHubEdFiPayloadValidator.evaluate(snapshot);
        PreflightValidationReport report = outcome.report();

        // Warnings: 4-digit district code, 3-digit building code, missing UIC, 9-digit UIC.
        assertThat(report.warningCount()).isEqualTo(4);
        assertThat(report.warnings())
                .anySatisfy(w -> assertThat(w).contains("8101").contains("5-digit Michigan EEM district code"))
                .anySatisfy(w -> assertThat(w).contains("North High").contains("810").contains("5-digit Michigan EEM building code"))
                .anySatisfy(w -> assertThat(w).contains("ST-MISSING").contains("10-digit Michigan UIC"))
                .anySatisfy(w -> assertThat(w).contains("ST-NINE").contains("123456789").contains("10-digit Michigan UIC"));

        // Blocking errors: school year 1999, blank course, blank section course, unlinked section school,
        // duplicate UIC 5556667778, 3 attendance issues, and 3 grade issues.
        assertThat(report.publishable()).isFalse();
        assertThat(report.blockingErrorCount()).isEqualTo(11);
        assertThat(report.blockingErrors())
                .anySatisfy(e -> assertThat(e).contains("1999").contains("2000..2100"))
                .anySatisfy(e -> assertThat(e).contains("Course #10").contains("courseCode"))
                .anySatisfy(e -> assertThat(e).contains("Section #100").contains("courseCode"))
                .anySatisfy(e -> assertThat(e).contains("Section #101").contains("school link"))
                .anySatisfy(e -> assertThat(e).contains("Duplicate 10-digit Michigan UIC 5556667778").contains("ST-DUP-A").contains("ST-DUP-B"))
                .anySatisfy(e -> assertThat(e).contains("Attendance event #500").contains("AttendanceEventCategoryDescriptor"))
                .anySatisfy(e -> assertThat(e).contains("Attendance event #501").contains("AttendanceEventCategoryDescriptor"))
                .anySatisfy(e -> assertThat(e).contains("Attendance event #502").contains("eventDate"))
                .anySatisfy(e -> assertThat(e).contains("Term grade #600").contains("-0.01").contains("0.00 and 150.00"))
                .anySatisfy(e -> assertThat(e).contains("Term grade #601").contains("150.01").contains("0.00 and 150.00"))
                .anySatisfy(e -> assertThat(e).contains("Term grade #602").contains("courseCode"));

        assertThat(outcome.validNormalizedUicByStudentId()).isEmpty();
        assertThat(outcome.duplicateUics()).containsExactly("5556667778");
        assertThat(outcome.invalidCourseIds()).containsExactly(10L);
        assertThat(outcome.invalidSectionIds()).containsExactlyInAnyOrder(100L, 101L);
        assertThat(outcome.invalidAttendanceIds()).containsExactlyInAnyOrder(500L, 501L, 502L);
        assertThat(outcome.invalidGradeIds()).containsExactlyInAnyOrder(600L, 601L, 602L);

        // Exact BigDecimal parser rejects NaN, Infinity, negative, and > 150.00 without floating-point coercion.
        assertThat(MiDataHubEdFiPayloadValidator.parseAndValidateTermGradePercentage("99.75"))
                .isEqualByComparingTo(new BigDecimal("99.75"));
        for (String bad : List.of("NaN", "Infinity", "-Infinity", "-1.00", "150.01", "abc")) {
            assertThatThrownBy(() -> MiDataHubEdFiPayloadValidator.parseAndValidateTermGradePercentage(bad))
                    .isInstanceOf(MiDataHubSisException.class);
        }
    }

    // ---- 2. Pure Unit Tests: Snack-Pack UIC Normalization & Optional-Field Sanitization ----------------

    @Test
    void snackPackUicNormalizationAndOptionalFieldSanitizationAreNullSafe() {
        assertThat(MiDataHubSisService.normalizeSnackPackUic(" 1234-567 890 ")).isEqualTo("1234567890");
        assertThat(MiDataHubSisService.normalizeSnackPackUic("1234567890")).isEqualTo("1234567890");

        for (String invalid : Arrays.asList(null, "", "   ", "123456789", "12345678901", "12345ABCDE", "1234-567-89X")) {
            assertThatThrownBy(() -> MiDataHubSisService.normalizeSnackPackUic(invalid))
                    .isInstanceOf(MiDataHubSisException.class)
                    .hasMessageContaining("10 numeric digits");
        }

        // Sparse profile with null/blank optional fields and null course elements must sanitize cleanly.
        List<SnackPackCourseRecord> sparseCourses = Arrays.asList(
                null,
                new SnackPackCourseRecord("  ", "", null, null, null),
                new SnackPackCourseRecord("ENG101", null, null, null, null));
        SnackPackProfile rawSparse = new SnackPackProfile(
                " 1234-567 890 ",
                null,
                null,
                null,
                "   ",
                "",
                null,
                "  ",
                null,
                false,
                false,
                false,
                sparseCourses,
                null,
                null);

        SnackPackProfile clean = MiDataHubSisService.sanitizeSnackPackProfile(
                rawSparse, "1234567890", MiDataHubSisModels.API_MODE_SANDBOX, FIXED_NOW);

        assertThat(clean.uic()).isEqualTo("1234567890");
        assertThat(clean.firstName()).isEmpty();
        assertThat(clean.lastName()).isEmpty();
        assertThat(clean.birthDate()).isNull();
        assertThat(clean.gradeLevel()).isNull();
        assertThat(clean.sourceLeaCode()).isNull();
        assertThat(clean.sourceDistrictName()).isNull();
        assertThat(clean.sourceSchoolName()).isNull();
        assertThat(clean.attendanceRatePct()).isNull();
        assertThat(clean.apiMode()).isEqualTo(MiDataHubSisModels.API_MODE_SANDBOX);
        assertThat(clean.retrievedAt()).isEqualTo(FIXED_NOW);
        assertThat(clean.recentCourses()).hasSize(1);
        assertThat(clean.recentCourses().getFirst().courseCode()).isEqualTo("ENG101");
        assertThat(clean.recentCourses().getFirst().creditsEarned()).isEqualByComparingTo(new BigDecimal("0.00"));
    }

    // ---- 3. Live SQL Server Integration Tests (100% Offline / Sandbox) ---------------------------------

    @Test
    void offlinePreflightAndDryRunSurfaceDiagnosticsInSandboxWithoutCredentials() {
        service.saveSettings(
                ds,
                DISTRICT_SLUG,
                adminUserId,
                new SaveSettingsRequest(
                        true, MiDataHubSisModels.API_MODE_SANDBOX, null, null,
                        2026, null, null, null,
                        true, true, true, true, true));

        PreflightValidationReport report = service.runPreflightValidation(ds);
        assertThat(report.warningCount()).isEqualTo(3);
        assertThat(report.blockingErrorCount()).isEqualTo(2);
        assertThat(report.publishable()).isFalse();
        assertThat(report.warnings())
                .anySatisfy(w -> assertThat(w).contains("8101").contains("5-digit Michigan EEM district code"))
                .anySatisfy(w -> assertThat(w).contains("Cedar Creek High").contains("810"))
                .anySatisfy(w -> assertThat(w).contains("HD-1004").contains("987654321"));
        assertThat(report.blockingErrors())
                .anySatisfy(e -> assertThat(e).contains("Duplicate 10-digit Michigan UIC 2223334445"))
                .anySatisfy(e -> assertThat(e).contains("175.000").contains("0.00 and 150.00"));

        // Dry-run publish surfaces the exact preflight diagnostics and skips duplicates + out-of-range grades.
        PublishRunResult dryRun = service.publishToMiDataHub(ds, DISTRICT_SLUG, adminUserId, true);
        assertThat(dryRun.dryRun()).isTrue();
        assertThat(dryRun.apiMode()).isEqualTo(MiDataHubSisModels.API_MODE_SANDBOX);
        assertThat(dryRun.status()).isEqualTo("failed");
        assertThat(dryRun.schoolsPushed()).isEqualTo(1);
        assertThat(dryRun.studentsPushed()).isEqualTo(1); // Only formatted valid HD-1001; duplicates & 9-digit skipped.
        assertThat(dryRun.gradesPushed()).isZero(); // Out-of-range 175.000 term grade skipped.
        assertThat(dryRun.warnings()).hasSize(3);
        assertThat(dryRun.errors()).hasSize(2);

        String storedSummary = jdbc.sql("SELECT summary_json FROM dbo.midatahub_publish_runs WHERE id = ?")
                .param(dryRun.runId())
                .query(String.class)
                .single();
        assertThat(storedSummary)
                .contains("\"preflightWarningCount\":3")
                .contains("\"preflightBlockingErrorCount\":2");
    }

    @Test
    void snackPackTransferIntakeNormalizesUicHandlesSparseRecordsAndDeduplicatesImportsInSqlServer() {
        service.saveSettings(
                ds,
                DISTRICT_SLUG,
                adminUserId,
                new SaveSettingsRequest(
                        true, MiDataHubSisModels.API_MODE_SANDBOX, null, null,
                        2026, "81010", null, null,
                        true, true, true, false, true));

        // 1. Malformed UICs rejected with MiDataHubSisException before DB writes.
        assertThatThrownBy(() -> service.lookupSnackPackByUic(ds, DISTRICT_SLUG, registrarUserId, "123456789"))
                .isInstanceOf(MiDataHubSisException.class)
                .hasMessageContaining("10 numeric digits");
        assertThatThrownBy(() -> service.lookupSnackPackByUic(ds, DISTRICT_SLUG, registrarUserId, "12345ABCDE"))
                .isInstanceOf(MiDataHubSisException.class)
                .hasMessageContaining("10 numeric digits");

        // 2. Formatted UIC normalizes cleanly and repeated lookup with same payload deduplicates cleanly.
        SnackPackProfile first = service.lookupSnackPackByUic(
                ds, DISTRICT_SLUG, registrarUserId, " 1234-567 890 ");
        assertThat(first.uic()).isEqualTo("1234567890");
        assertThat(first.apiMode()).isEqualTo(MiDataHubSisModels.API_MODE_SANDBOX);

        SnackPackProfile second = service.lookupSnackPackByUic(
                ds, DISTRICT_SLUG, registrarUserId, "1234567890");
        assertThat(second.uic()).isEqualTo("1234567890");

        Integer importCount = jdbc.sql("""
                        SELECT COUNT(*)
                        FROM dbo.midatahub_snackpack_imports
                        WHERE uic = N'1234567890'
                          AND api_mode = N'sandbox'
                        """)
                .query(Integer.class)
                .single();
        assertThat(importCount).isEqualTo(1);

        List<String> lookupSummaries = jdbc.sql("""
                        SELECT summary_json
                        FROM dbo.midatahub_publish_runs
                        WHERE run_kind = N'snackpack_lookup'
                          AND summary_json LIKE N'%"1234567890"%'
                        ORDER BY id ASC
                        """)
                .query(String.class)
                .list();
        assertThat(lookupSummaries).hasSize(2);
        assertThat(lookupSummaries.get(0)).contains("\"deduplicated\":false");
        assertThat(lookupSummaries.get(1)).contains("\"deduplicated\":true");

        // 3. Formatted local student UIC links cleanly to student_id in dbo.midatahub_snackpack_imports.
        SnackPackProfile localMatch = service.lookupSnackPackByUic(
                ds, DISTRICT_SLUG, registrarUserId, "1029-384-756");
        assertThat(localMatch.uic()).isEqualTo("1029384756");
        Long linkedStudentId = jdbc.sql("""
                        SELECT student_id
                        FROM dbo.midatahub_snackpack_imports
                        WHERE uic = N'1029384756'
                        """)
                .query(Long.class)
                .single();
        assertThat(linkedStudentId).isEqualTo(formattedStudentId);

        // 4. Sparse Snack-Pack payload (null prior school code, null grade, null attendance, empty courses)
        //    persists and deduplicates cleanly without NullPointerException.
        SisEdFiOdsPublisherClient sparseClient = new SisEdFiOdsPublisherClient(false) {
            @Override
            public SnackPackProfile lookupSnackPack(
                    String apiMode,
                    String apiBaseUrl,
                    String oauthTokenUrl,
                    String clientId,
                    String clientSecret,
                    String uic) {
                return new SnackPackProfile(
                        uic,
                        "Jordan",
                        "Transfer",
                        null,
                        null,
                        null,
                        null,
                        null,
                        null,
                        false,
                        false,
                        false,
                        List.of(),
                        apiMode,
                        FIXED_NOW);
            }
        };
        MiDataHubSisService sparseService = new MiDataHubSisService(keyRing, sparseClient, fixedClock);

        SnackPackProfile sparse1 = sparseService.lookupSnackPackByUic(
                ds, DISTRICT_SLUG, registrarUserId, " 4444-555 666 ");
        SnackPackProfile sparse2 = sparseService.lookupSnackPackByUic(
                ds, DISTRICT_SLUG, registrarUserId, "4444555666");
        assertThat(sparse1.uic()).isEqualTo("4444555666");
        assertThat(sparse1.sourceLeaCode()).isNull();
        assertThat(sparse1.gradeLevel()).isNull();
        assertThat(sparse1.attendanceRatePct()).isNull();
        assertThat(sparse1.recentCourses()).isEmpty();
        assertThat(sparse2.uic()).isEqualTo("4444555666");

        Integer sparseRows = jdbc.sql("""
                        SELECT COUNT(*)
                        FROM dbo.midatahub_snackpack_imports
                        WHERE uic = N'4444555666'
                        """)
                .query(Integer.class)
                .single();
        assertThat(sparseRows).isEqualTo(1);

        List<SnackPackImportView> recent = sparseService.listRecentSnackPackImports(ds, 10);
        assertThat(recent).anySatisfy(row -> {
            assertThat(row.uic()).isEqualTo("4444555666");
            assertThat(row.sourceLeaCode()).isNull();
            assertThat(row.sourceDistrictName()).isNull();
            assertThat(row.sourceSchoolName()).isNull();
            assertThat(row.importedAt()).isNotNull();
        });
    }

    // ---- Helpers ---------------------------------------------------------------------------------------

    private static long insert(String sql) {
        return jdbc.sql(sql + "; SELECT CAST(SCOPE_IDENTITY() AS BIGINT)").query(Long.class).single();
    }

    private static void assignRole(long userId, String roleKey, Long schoolId) {
        if (schoolId == null) {
            jdbc.sql("INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id, active) "
                    + "SELECT ?, id, NULL, 1 FROM dbo.roles WHERE role_key COLLATE DATABASE_DEFAULT = ?")
                    .params(userId, roleKey).update();
        } else {
            jdbc.sql("INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id, active) "
                    + "SELECT ?, id, ?, 1 FROM dbo.roles WHERE role_key COLLATE DATABASE_DEFAULT = ?")
                    .params(userId, schoolId, roleKey).update();
        }
    }

    private static TenantDescriptor district() {
        return new TenantDescriptor(
                DISTRICT_SLUG,
                "Cedar Creek Public Schools",
                Set.of("midatahub-hardening.test"),
                SharedSqlServer.jdbcUrl(dbName),
                null,
                SharedSqlServer.username(),
                SharedSqlServer.password(),
                null,
                null,
                TenantDescriptor.STATUS_ACTIVE);
    }
}
