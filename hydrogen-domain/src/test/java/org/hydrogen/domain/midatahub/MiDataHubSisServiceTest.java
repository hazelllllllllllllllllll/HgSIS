package org.hydrogen.domain.midatahub;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.migration.HydrogenMigrator;
import org.hydrogen.db.test.SharedSqlServer;
import org.hydrogen.domain.midatahub.MiDataHubSisModels.ConnectionTestResult;
import org.hydrogen.domain.midatahub.MiDataHubSisModels.MiDataHubSisException;
import org.hydrogen.domain.midatahub.MiDataHubSisModels.PublishRunResult;
import org.hydrogen.domain.midatahub.MiDataHubSisModels.PublishRunView;
import org.hydrogen.domain.midatahub.MiDataHubSisModels.SaveSettingsRequest;
import org.hydrogen.domain.midatahub.MiDataHubSisModels.SettingsView;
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
 * Live SQL Server + JDK {@link HttpServer} integration tests for {@link MiDataHubSisService}
 * and {@link SisEdFiOdsPublisherClient} ({@code V076}):
 * <ul>
 *   <li>Encrypted settings save/load/preserve-secret + SHA-256-only audit logging;</li>
 *   <li>{@code testConnection} (Ed-Fi v7.2 discovery + OAuth2 client_credentials Basic Auth);</li>
 *   <li>{@code publishToMiDataHub(..., dryRun=true)} missing-UIC pre-flight warning without HTTP writes;</li>
 *   <li>{@code publishToMiDataHub(..., dryRun=false)} ordered POSTs to {@code /data/v3/ed-fi/*};</li>
 *   <li>{@code lookupSnackPackByUic} against BOTH the mock Ed-Fi ODS v7.2 server AND built-in Sandbox mode,
 *       verifying {@code dbo.midatahub_snackpack_imports} persistence and {@code dbo.record_changes} audit log;</li>
 *   <li>Strict SSRF guard blocking private, cloud-metadata, and loopback URLs when
 *       {@code allowLoopbackForTest = false}.</li>
 * </ul>
 */
class MiDataHubSisServiceTest {

    private static final String DISTRICT_SLUG = "midatahub-svc";
    private static final String CLIENT_ID = "mi-hub-client-81010";
    private static final String CLIENT_SECRET = "midatahub-super-secret-oauth-key-material-v7";
    private static final String MOCK_TOKEN = "edfi-v7-mock-bearer-token-98765";
    private static final Instant FIXED_NOW = Instant.parse("2026-10-20T14:00:00Z");

    private static String dbName;
    private static DriverManagerDataSource ds;
    private static JdbcClient jdbc;
    private static KeyRing keyRing;
    private static Clock fixedClock;
    private static MiDataHubSisService service;
    private static HttpServer mockOdsServer;
    private static String mockBaseUrl;
    private static final List<String> recordedPostPaths = new CopyOnWriteArrayList<>();

    private static long adminUserId;
    private static long registrarUserId;
    private static long teacherUserId;
    private static long studentWithUicId;

    @BeforeAll
    static void migrateSeedAndStartMockOds() throws IOException {
        dbName = SharedSqlServer.createDatabase("midatahub_service");
        ds = new DriverManagerDataSource(
                SharedSqlServer.jdbcUrl(dbName), SharedSqlServer.username(), SharedSqlServer.password());
        new HydrogenMigrator().migrateDistrict(district(), ds);
        jdbc = JdbcClient.create(ds);

        keyRing = KeyRing.of(KeyEncryptionKey.generate("kek-v1"));
        fixedClock = Clock.fixed(FIXED_NOW, ZoneOffset.UTC);
        SisEdFiOdsPublisherClient loopbackClient = new SisEdFiOdsPublisherClient(true);
        service = new MiDataHubSisService(keyRing, loopbackClient, fixedClock);

        // Seed realistic Michigan district topology, staff, students (1 with 10-digit UIC, 1 missing UIC),
        // courses, sections, enrollments, schedules, attendance, and posted term marks.
        long distId = insert(
                "INSERT INTO dbo.districts (slug, name, state_district_code) "
                        + "VALUES (N'midatahub-svc', N'Huron Valley Test District', N'81010')");
        long schoolId = insert(
                "INSERT INTO dbo.schools (district_id, name, state_school_code) "
                        + "VALUES (" + distId + ", N'Huron High School', N'08101')");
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
                        + "VALUES (" + distId + ", " + schoolId + ", N'BIO101', N'Biology 1', N'03051', 1.00)");
        long sectionId = insert(
                "INSERT INTO dbo.sections (school_year_id, term_id, school_id, course_id, section_number, room, active) "
                        + "VALUES (" + yearId + ", " + termId + ", " + schoolId + ", " + courseId + ", N'01', N'204', 1)");

        adminUserId = insert(
                "INSERT INTO dbo.users (email, display_name, state_staff_id) "
                        + "VALUES (N'admin@huron.test', N'Dana Admin', N'654321')");
        registrarUserId = insert(
                "INSERT INTO dbo.users (email, display_name, state_staff_id) "
                        + "VALUES (N'registrar@huron.test', N'Sam Registrar', N'654322')");
        teacherUserId = insert(
                "INSERT INTO dbo.users (email, display_name, state_staff_id) "
                        + "VALUES (N'teacher@huron.test', N'Alex Teacher', N'654323')");

        assignRole(adminUserId, "district_admin", null);
        assignRole(registrarUserId, "registrar", schoolId);
        assignRole(teacherUserId, "teacher", schoolId);

        jdbc.sql("INSERT INTO dbo.section_teachers (section_id, user_id, teacher_role, active) VALUES (?, ?, N'primary', 1)")
                .params(sectionId, teacherUserId).update();

        studentWithUicId = insert(
                "INSERT INTO dbo.students (school_id, sis_id, state_student_id, first_name, last_name, birth_date, gender, grade_level, status) "
                        + "VALUES (" + schoolId + ", N'HV-1001', N'1029384756', N'Maya', N'Chen', '2011-04-12', N'F', N'10', N'active')");
        // Second active student intentionally missing a 10-digit UIC to trigger pre-flight warning.
        insert("INSERT INTO dbo.students (school_id, sis_id, first_name, last_name, grade_level, status) "
                + "VALUES (" + schoolId + ", N'HV-1002', N'Noah', N'MissingUic', N'10', N'active')");

        long enrollmentId = insert(
                "INSERT INTO dbo.enrollments (student_id, school_id, school_year_id, grade_level, start_date, status, is_primary, enrollment_role, fte) "
                        + "VALUES (" + studentWithUicId + ", " + schoolId + ", " + yearId + ", N'10', '2026-08-25', N'active', 1, N'home', 1.00)");
        jdbc.sql("INSERT INTO dbo.student_schedules (student_id, section_id, enrollment_id, start_date, status) "
                + "VALUES (?, ?, ?, '2026-08-25', N'active')")
                .params(studentWithUicId, sectionId, enrollmentId).update();

        long presentCodeId = jdbc.sql("SELECT id FROM dbo.attendance_codes WHERE code = N'P'").query(Long.class).single();
        jdbc.sql("INSERT INTO dbo.attendance_records (student_id, section_id, school_id, attendance_date, attendance_code_id, source) "
                + "VALUES (?, ?, ?, '2026-10-15', ?, N'teacher')")
                .params(studentWithUicId, sectionId, schoolId, presentCodeId).update();

        jdbc.sql("""
                INSERT INTO dbo.term_marks
                    (student_id, section_id, grading_period_id, school_year_id, school_id,
                     percentage, letter_grade, gpa_points, credits_attempted, credits_earned, status)
                VALUES (?, ?, ?, ?, ?, 94.500, N'A', 4.000, 0.50, 0.50, N'posted')
                """)
                .params(studentWithUicId, sectionId, gpId, yearId, schoolId).update();

        startMockEdFiOdsServer();
    }

    @AfterAll
    static void tearDown() {
        if (mockOdsServer != null) {
            mockOdsServer.stop(0);
        }
        SharedSqlServer.dropDatabaseQuietly(dbName);
    }

    @Test
    void settingsSaveEncryptsSecretPreservesOnBlankAndAuditsHashOnly() {
        // Teacher without integrations.midatahub_manage is rejected.
        assertThat(service.hasManagePermission(ds, teacherUserId)).isFalse();
        assertThatThrownBy(() -> service.saveSettings(
                ds,
                DISTRICT_SLUG,
                teacherUserId,
                new SaveSettingsRequest(
                        true, "edfi_v7", mockBaseUrl, mockBaseUrl + "/oauth/token",
                        2026, "81010", CLIENT_ID, CLIENT_SECRET,
                        true, true, true, true, true)))
                .isInstanceOf(SecurityException.class);

        // Save initial settings with secret.
        SettingsView saved = service.saveSettings(
                ds,
                DISTRICT_SLUG,
                adminUserId,
                new SaveSettingsRequest(
                        true, "edfi_v7", mockBaseUrl + "/", mockBaseUrl + "/oauth/token/",
                        2026, "81010", CLIENT_ID, CLIENT_SECRET,
                        true, true, true, true, true));

        assertThat(saved.enabled()).isTrue();
        assertThat(saved.apiMode()).isEqualTo("edfi_v7");
        assertThat(saved.apiBaseUrl()).isEqualTo(mockBaseUrl);
        assertThat(saved.oauthTokenUrl()).isEqualTo(mockBaseUrl + "/oauth/token");
        assertThat(saved.schoolYear()).isEqualTo(2026);
        assertThat(saved.leaCode()).isEqualTo("81010");
        assertThat(saved.clientId()).isEqualTo(CLIENT_ID);
        assertThat(saved.hasClientSecret()).isTrue();
        assertThat(saved.publishGrades()).isTrue();

        // Ciphertext stored in SQL Server uses AES-256-GCM envelope v2 and never exposes plaintext secret.
        String storedEnc = jdbc.sql("SELECT client_secret_enc FROM dbo.midatahub_settings WHERE id = 1")
                .query(String.class).single();
        assertThat(storedEnc)
                .contains("\"v\":2")
                .doesNotContain(CLIENT_SECRET);

        // Audit trigger logged SHA-256 hash only — never raw secret or ciphertext.
        List<String> auditedHashes = jdbc.sql("""
                        SELECT new_value
                        FROM dbo.record_changes
                        WHERE table_name = N'midatahub_settings'
                          AND column_name = N'client_secret_sha256'
                        ORDER BY id ASC
                        """)
                .query(String.class).list();
        assertThat(auditedHashes).isNotEmpty();
        assertThat(auditedHashes.getLast())
                .matches("^[0-9A-Fa-f]{64}$")
                .doesNotContain(CLIENT_SECRET);

        // Saving again with blank secret preserves existing encrypted secret verbatim.
        SettingsView preserved = service.saveSettings(
                ds,
                DISTRICT_SLUG,
                adminUserId,
                new SaveSettingsRequest(
                        true, "edfi_v7", mockBaseUrl, mockBaseUrl + "/oauth/token",
                        2026, "81010", CLIENT_ID, "",
                        true, true, true, true, true));
        assertThat(preserved.hasClientSecret()).isTrue();
        String storedAfterBlank = jdbc.sql("SELECT client_secret_enc FROM dbo.midatahub_settings WHERE id = 1")
                .query(String.class).single();
        assertThat(storedAfterBlank).isEqualTo(storedEnc);
    }

    @Test
    void testConnectionDryRunAndLivePublishVerifyOrderedEdFiPosts() {
        service.saveSettings(
                ds,
                DISTRICT_SLUG,
                adminUserId,
                new SaveSettingsRequest(
                        true, "edfi_v7", mockBaseUrl, null,
                        2026, "81010", CLIENT_ID, CLIENT_SECRET,
                        true, true, true, true, true));

        // 1. Test connection -> root discovery + OAuth2 client_credentials.
        ConnectionTestResult connResult = service.testConnection(ds, DISTRICT_SLUG, adminUserId);
        assertThat(connResult.ok()).isTrue();
        assertThat(connResult.apiMode()).isEqualTo("edfi_v7");
        assertThat(connResult.apiVersion()).isEqualTo("7.2.0");
        assertThat(connResult.dataModels()).contains("Ed-Fi 5.1.0", "MiDataHub 7.2");

        SettingsView afterTest = service.loadSettings(ds);
        assertThat(afterTest.lastTestedAt()).isNotNull();
        assertThat(afterTest.lastTestStatus()).isEqualTo("ok");

        // 2. Dry-run pre-flight -> warns on student missing 10-digit UIC and makes ZERO HTTP POST writes.
        recordedPostPaths.clear();
        PublishRunResult dryRun = service.publishToMiDataHub(ds, DISTRICT_SLUG, adminUserId, true);
        assertThat(dryRun.dryRun()).isTrue();
        assertThat(dryRun.runId()).isPositive();
        assertThat(dryRun.status()).isEqualTo("warning");
        assertThat(dryRun.schoolsPushed()).isEqualTo(1);
        assertThat(dryRun.studentsPushed()).isEqualTo(1);
        assertThat(dryRun.sectionsPushed()).isEqualTo(1);
        assertThat(dryRun.enrollmentsPushed()).isEqualTo(2);
        assertThat(dryRun.attendancePushed()).isEqualTo(1);
        assertThat(dryRun.gradesPushed()).isEqualTo(1);
        assertThat(dryRun.warnings()).anySatisfy(w -> assertThat(w).contains("HV-1002").contains("10-digit Michigan UIC"));
        assertThat(dryRun.errors()).isEmpty();
        assertThat(recordedPostPaths).isEmpty();

        // 3. Live publish -> verifies ordered POSTs to /data/v3/ed-fi/* endpoints.
        recordedPostPaths.clear();
        PublishRunResult liveRun = service.publishToMiDataHub(ds, DISTRICT_SLUG, adminUserId, false);
        assertThat(liveRun.dryRun()).isFalse();
        assertThat(liveRun.runId()).isPositive();
        assertThat(liveRun.status()).isEqualTo("warning");
        assertThat(liveRun.errors()).isEmpty();
        assertThat(liveRun.schoolsPushed()).isEqualTo(1);
        assertThat(liveRun.studentsPushed()).isEqualTo(1);
        assertThat(liveRun.staffPushed()).isGreaterThanOrEqualTo(3);
        assertThat(liveRun.sectionsPushed()).isEqualTo(1);
        assertThat(liveRun.enrollmentsPushed()).isEqualTo(2);
        assertThat(liveRun.attendancePushed()).isEqualTo(1);
        assertThat(liveRun.gradesPushed()).isEqualTo(1);

        assertThat(recordedPostPaths).contains(
                "/data/v3/ed-fi/schools",
                "/data/v3/ed-fi/courses",
                "/data/v3/ed-fi/sections",
                "/data/v3/ed-fi/staffs",
                "/data/v3/ed-fi/students",
                "/data/v3/ed-fi/studentEducationOrganizationAssociations",
                "/data/v3/ed-fi/studentSchoolAssociations",
                "/data/v3/ed-fi/studentSectionAssociations",
                "/data/v3/ed-fi/studentSchoolAttendanceEvents",
                "/data/v3/ed-fi/grades");

        // Verify dependency ordering: schools -> courses -> sections -> students -> associations -> attendance -> grades.
        assertThat(recordedPostPaths.indexOf("/data/v3/ed-fi/schools"))
                .isLessThan(recordedPostPaths.indexOf("/data/v3/ed-fi/courses"));
        assertThat(recordedPostPaths.indexOf("/data/v3/ed-fi/courses"))
                .isLessThan(recordedPostPaths.indexOf("/data/v3/ed-fi/sections"));
        assertThat(recordedPostPaths.indexOf("/data/v3/ed-fi/students"))
                .isLessThan(recordedPostPaths.indexOf("/data/v3/ed-fi/studentSchoolAssociations"));
        assertThat(recordedPostPaths.indexOf("/data/v3/ed-fi/sections"))
                .isLessThan(recordedPostPaths.indexOf("/data/v3/ed-fi/studentSectionAssociations"));
        assertThat(recordedPostPaths.indexOf("/data/v3/ed-fi/studentSectionAssociations"))
                .isLessThan(recordedPostPaths.indexOf("/data/v3/ed-fi/grades"));

        List<PublishRunView> recentRuns = service.listRecentRuns(ds, 10);
        assertThat(recentRuns).isNotEmpty();
        assertThat(recentRuns.getFirst().id()).isEqualTo(liveRun.runId());
        assertThat(recentRuns.getFirst().runKind()).isEqualTo("publish");
        assertThat(recentRuns.getFirst().triggeredByName()).isEqualTo("Dana Admin");
    }

    @Test
    void snackPackLookupWorksAgainstLiveEdFiMockAndSandboxWithFerpaAudit() {
        // Invalid UIC rejected with MiDataHubSisException.
        assertThatThrownBy(() -> service.lookupSnackPackByUic(ds, DISTRICT_SLUG, registrarUserId, "12345"))
                .isInstanceOf(MiDataHubSisException.class)
                .hasMessageContaining("10 numeric digits");

        // Teacher lacks integrations.midatahub_snackpack_view -> SecurityException.
        assertThatThrownBy(() -> service.lookupSnackPackByUic(ds, DISTRICT_SLUG, teacherUserId, "1029384756"))
                .isInstanceOf(SecurityException.class);

        // 1. Live Ed-Fi v7.2 Snack-Pack lookup as registrar (has integrations.midatahub_snackpack_view).
        service.saveSettings(
                ds,
                DISTRICT_SLUG,
                adminUserId,
                new SaveSettingsRequest(
                        true, "edfi_v7", mockBaseUrl, mockBaseUrl + "/oauth/token",
                        2026, "81010", CLIENT_ID, CLIENT_SECRET,
                        true, true, true, false, true));

        SnackPackProfile liveProfile = service.lookupSnackPackByUic(ds, DISTRICT_SLUG, registrarUserId, "1029384756");
        assertThat(liveProfile.uic()).isEqualTo("1029384756");
        assertThat(liveProfile.firstName()).isEqualTo("Maya");
        assertThat(liveProfile.lastName()).isEqualTo("Chen");
        assertThat(liveProfile.birthDate()).isEqualTo(LocalDate.of(2011, 4, 12));
        assertThat(liveProfile.gradeLevel()).isEqualTo("10");
        assertThat(liveProfile.sourceLeaCode()).isEqualTo("33020");
        assertThat(liveProfile.sourceDistrictName()).isEqualTo("Lansing Public School District");
        assertThat(liveProfile.sourceSchoolName()).isEqualTo("Eastern High School");
        assertThat(liveProfile.attendanceRatePct()).isEqualByComparingTo(new BigDecimal("75.00"));
        assertThat(liveProfile.hasIepIndicator()).isTrue();
        assertThat(liveProfile.hasElIndicator()).isFalse();
        assertThat(liveProfile.hasStabilityIndicator()).isTrue();
        assertThat(liveProfile.recentCourses()).hasSize(2);
        assertThat(liveProfile.recentCourses().getFirst().courseCode()).isEqualTo("ALG201");
        assertThat(liveProfile.recentCourses().getFirst().creditsEarned()).isEqualByComparingTo("0.50");
        assertThat(liveProfile.apiMode()).isEqualTo("edfi_v7");

        // 2. Built-in Sandbox Snack-Pack lookup (no external credentials required).
        service.saveSettings(
                ds,
                DISTRICT_SLUG,
                adminUserId,
                new SaveSettingsRequest(
                        true, "sandbox", null, null,
                        2026, "81010", null, null,
                        true, true, true, false, true));

        SnackPackProfile sandboxProfile = service.lookupSnackPackByUic(ds, DISTRICT_SLUG, registrarUserId, "9876543210");
        assertThat(sandboxProfile.uic()).isEqualTo("9876543210");
        assertThat(sandboxProfile.apiMode()).isEqualTo("sandbox");
        assertThat(sandboxProfile.firstName()).isNotBlank();
        assertThat(sandboxProfile.lastName()).isNotBlank();
        assertThat(sandboxProfile.sourceLeaCode()).matches("^[0-9]{5}$");
        assertThat(sandboxProfile.sourceDistrictName()).isNotBlank();
        assertThat(sandboxProfile.attendanceRatePct()).isNotNull();
        assertThat(sandboxProfile.recentCourses()).isNotEmpty();

        // Verify both lookups persisted to dbo.midatahub_snackpack_imports and audited in dbo.record_changes.
        List<SnackPackImportView> imports = service.listRecentSnackPackImports(ds, 10);
        assertThat(imports).hasSizeGreaterThanOrEqualTo(2);
        assertThat(imports.getFirst().uic()).isEqualTo("9876543210");
        assertThat(imports.getFirst().apiMode()).isEqualTo("sandbox");
        assertThat(imports.getFirst().importedByName()).isEqualTo("Sam Registrar");

        SnackPackImportView liveImport = imports.stream()
                .filter(i -> "1029384756".equals(i.uic()))
                .findFirst()
                .orElseThrow();
        assertThat(liveImport.studentId()).isEqualTo(studentWithUicId);
        assertThat(liveImport.sourceLeaCode()).isEqualTo("33020");

        Integer auditRows = jdbc.sql("""
                        SELECT COUNT(*)
                        FROM dbo.record_changes
                        WHERE table_name = N'midatahub_snackpack_imports'
                          AND actor_user_id = ?
                        """)
                .param(registrarUserId)
                .query(Integer.class)
                .single();
        assertThat(auditRows).isGreaterThanOrEqualTo(2);
    }

    @Test
    void ssrfGuardBlocksPrivateMetadataAndLoopbackUrlsInProductionMode() {
        SisEdFiOdsPublisherClient prodClient = new SisEdFiOdsPublisherClient(false);
        MiDataHubSisService prodService = new MiDataHubSisService(keyRing, prodClient, fixedClock);

        // Cloud metadata 169.254.169.254 blocked.
        assertThatThrownBy(() -> prodClient.validateOutboundUrl("https://169.254.169.254/latest/meta-data"))
                .isInstanceOf(MiDataHubSisException.class)
                .hasMessageContaining("Blocked outbound MiDataHub URL");

        // RFC 1918 private IPs blocked.
        assertThatThrownBy(() -> prodClient.validateOutboundUrl("https://10.0.0.5/api"))
                .isInstanceOf(MiDataHubSisException.class)
                .hasMessageContaining("Blocked outbound MiDataHub URL");
        assertThatThrownBy(() -> prodClient.validateOutboundUrl("https://192.168.1.10/api"))
                .isInstanceOf(MiDataHubSisException.class)
                .hasMessageContaining("Blocked outbound MiDataHub URL");

        // Loopback HTTP and HTTPS blocked when allowLoopbackForTest = false.
        assertThatThrownBy(() -> prodClient.validateOutboundUrl("http://127.0.0.1:8080/api"))
                .isInstanceOf(MiDataHubSisException.class);
        assertThatThrownBy(() -> prodClient.validateOutboundUrl("https://127.0.0.1:8443/api"))
                .isInstanceOf(MiDataHubSisException.class)
                .hasMessageContaining("loopback");
        assertThatThrownBy(() -> prodClient.validateOutboundUrl("https://localhost:8443/api"))
                .isInstanceOf(MiDataHubSisException.class)
                .hasMessageContaining("loopback");

        // Plain HTTP to public host blocked.
        assertThatThrownBy(() -> prodClient.validateUrlForConfig("http://api.michigandatahub.org/v7"))
                .isInstanceOf(MiDataHubSisException.class)
                .hasMessageContaining("https://");

        // Production service blocks saving loopback URL AND blocks testConnection even if loopback URL is already in DB.
        assertThatThrownBy(() -> prodService.saveSettings(
                ds,
                DISTRICT_SLUG,
                adminUserId,
                new SaveSettingsRequest(
                        true, "edfi_v7", mockBaseUrl, null,
                        2026, "81010", CLIENT_ID, CLIENT_SECRET,
                        true, true, true, false, true)))
                .isInstanceOf(MiDataHubSisException.class);

        // Save via loopback test service, then attempt testConnection through production service -> blocked!
        service.saveSettings(
                ds,
                DISTRICT_SLUG,
                adminUserId,
                new SaveSettingsRequest(
                        true, "edfi_v7", mockBaseUrl, null,
                        2026, "81010", CLIENT_ID, CLIENT_SECRET,
                        true, true, true, false, true));

        assertThatThrownBy(() -> prodService.testConnection(ds, DISTRICT_SLUG, adminUserId))
                .isInstanceOf(MiDataHubSisException.class);
    }

    // ---- Mock Ed-Fi ODS/API v7.2 HTTP Server -----------------------------------------------------------

    private static void startMockEdFiOdsServer() throws IOException {
        mockOdsServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        int port = mockOdsServer.getAddress().getPort();
        mockBaseUrl = "http://127.0.0.1:" + port;

        mockOdsServer.createContext("/", exchange -> {
            String method = exchange.getRequestMethod();
            String path = exchange.getRequestURI().getPath();
            String query = exchange.getRequestURI().getRawQuery();

            // 1. Root discovery
            if ("GET".equalsIgnoreCase(method) && ("/".equals(path) || path.isEmpty())) {
                String json = """
                        {
                          "version": "7.2.0",
                          "apiMode": "District Specific",
                          "dataModels": [
                            {"name": "Ed-Fi", "version": "5.1.0"},
                            {"name": "MiDataHub", "version": "7.2"}
                          ],
                          "urls": {
                            "oauth": "%s/oauth/token",
                            "dataManagementApi": "%s/data/v3/"
                          }
                        }
                        """.formatted(mockBaseUrl, mockBaseUrl);
                respondJson(exchange, 200, json);
                return;
            }

            // 2. OAuth2 client_credentials token endpoint
            if ("POST".equalsIgnoreCase(method) && "/oauth/token".equals(path)) {
                String expectedAuth = "Basic " + Base64.getEncoder()
                        .encodeToString((CLIENT_ID + ":" + CLIENT_SECRET).getBytes(StandardCharsets.UTF_8));
                String actualAuth = exchange.getRequestHeaders().getFirst("Authorization");
                if (!expectedAuth.equals(actualAuth)) {
                    respondJson(exchange, 401, "{\"error\":\"invalid_client\"}");
                    return;
                }
                respondJson(exchange, 200, "{\"access_token\":\"" + MOCK_TOKEN + "\",\"token_type\":\"bearer\",\"expires_in\":1800}");
                return;
            }

            // All /data/v3/ed-fi/* endpoints require Bearer token
            String auth = exchange.getRequestHeaders().getFirst("Authorization");
            if (!("Bearer " + MOCK_TOKEN).equals(auth)) {
                respondJson(exchange, 401, "{\"message\":\"Unauthorized\"}");
                return;
            }

            // 3. Publish POSTs
            if ("POST".equalsIgnoreCase(method) && path.startsWith("/data/v3/ed-fi/")) {
                // Consume request body to keep keep-alive clean
                exchange.getRequestBody().readAllBytes();
                recordedPostPaths.add(path);
                respondJson(exchange, 201, "{\"status\":\"accepted\"}");
                return;
            }

            // 4. Snack-Pack GETs
            if ("GET".equalsIgnoreCase(method) && path.startsWith("/data/v3/ed-fi/")) {
                if ("/data/v3/ed-fi/students".equals(path) && query != null && query.contains("1029384756")) {
                    respondJson(exchange, 200, """
                            [{"studentUniqueId":"1029384756","firstName":"Maya","lastSurname":"Chen","birthDate":"2011-04-12"}]
                            """);
                    return;
                }
                if ("/data/v3/ed-fi/studentSchoolAssociations".equals(path)) {
                    respondJson(exchange, 200, """
                            [{
                              "entryGradeLevelDescriptor":"uri://ed-fi.org/GradeLevelDescriptor#Tenth grade",
                              "schoolName":"Eastern High School",
                              "districtName":"Lansing Public School District",
                              "localEducationAgencyId":"33020",
                              "schoolReference":{"schoolId":330201}
                            }]
                            """);
                    return;
                }
                if ("/data/v3/ed-fi/studentSchoolAttendanceEvents".equals(path)) {
                    respondJson(exchange, 200, """
                            [
                              {"eventDate":"2026-09-02","attendanceEventCategoryDescriptor":"uri://ed-fi.org/AttendanceEventCategoryDescriptor#In Attendance"},
                              {"eventDate":"2026-09-03","attendanceEventCategoryDescriptor":"uri://ed-fi.org/AttendanceEventCategoryDescriptor#In Attendance"},
                              {"eventDate":"2026-09-04","attendanceEventCategoryDescriptor":"uri://ed-fi.org/AttendanceEventCategoryDescriptor#Tardy"},
                              {"eventDate":"2026-09-05","attendanceEventCategoryDescriptor":"uri://ed-fi.org/AttendanceEventCategoryDescriptor#Unexcused Absence"}
                            ]
                            """);
                    return;
                }
                if ("/data/v3/ed-fi/studentCourseTranscripts".equals(path)) {
                    respondJson(exchange, 200, """
                            [
                              {
                                "courseReference":{"courseCode":"ALG201"},
                                "courseTitle":"Algebra II",
                                "studentAcademicRecordReference":{"termDescriptor":"uri://ed-fi.org/TermDescriptor#Fall Semester"},
                                "finalLetterGradeEarned":"A-",
                                "earnedCredits":0.50
                              },
                              {
                                "courseReference":{"courseCode":"ENG201"},
                                "courseTitle":"English 10",
                                "studentAcademicRecordReference":{"termDescriptor":"uri://ed-fi.org/TermDescriptor#Fall Semester"},
                                "finalLetterGradeEarned":"B+",
                                "earnedCredits":0.50
                              }
                            ]
                            """);
                    return;
                }
                if ("/data/v3/ed-fi/studentSpecialEducationProgramAssociations".equals(path)) {
                    respondJson(exchange, 200, "[{\"id\":\"iep-indicator-only\"}]");
                    return;
                }
                if ("/data/v3/ed-fi/studentLanguageInstructionProgramAssociations".equals(path)) {
                    respondJson(exchange, 200, "[]");
                    return;
                }
                if ("/data/v3/ed-fi/studentHomelessProgramAssociations".equals(path)) {
                    respondJson(exchange, 200, "[{\"id\":\"stability-indicator-only\"}]");
                    return;
                }
                respondJson(exchange, 200, "[]");
                return;
            }

            respondJson(exchange, 404, "{\"error\":\"not_found\"}");
        });

        mockOdsServer.setExecutor(Executors.newCachedThreadPool());
        mockOdsServer.start();
    }

    private static void respondJson(HttpExchange exchange, int status, String json) throws IOException {
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(bytes);
        }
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
                "Huron Valley Test District",
                Set.of("midatahub-svc.test"),
                SharedSqlServer.jdbcUrl(dbName),
                null,
                SharedSqlServer.username(),
                SharedSqlServer.password(),
                null,
                null,
                TenantDescriptor.STATUS_ACTIVE);
    }
}
