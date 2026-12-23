package org.hydrogen.web.registrar;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayInputStream;
import java.math.BigDecimal;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Types;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import javax.sql.DataSource;
import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.lock.AppLockService;
import org.hydrogen.db.migration.HydrogenMigrator;
import org.hydrogen.db.ops.OpsDataSourceProvider;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.db.tenancy.TenantRegistry;
import org.hydrogen.db.test.SharedSqlServer;
import org.hydrogen.domain.audit.AccessLogRepository;
import org.hydrogen.domain.auth.OtpDelivery;
import org.hydrogen.domain.enrollment.EnrollmentDomainConfig;
import org.hydrogen.domain.ferpa.FerpaComplianceService;
import org.hydrogen.domain.grading.transcript.TranscriptDomainConfig;
import org.hydrogen.domain.grading.transcript.pesc.PescTranscriptModels;
import org.hydrogen.domain.home.HomeReachService;
import org.hydrogen.domain.registrar.RegistrarLifecycleService;
import org.hydrogen.domain.roles.StudentScopeService;
import org.hydrogen.web.audit.AccessLogRouteSweep;
import org.hydrogen.web.audit.AccessLogWebConfig;
import org.hydrogen.web.security.HydrogenSecurityConfig;
import org.hydrogen.web.security.HydrogenSessionConfig;
import org.hydrogen.web.security.SignInController;
import org.hydrogen.web.tenancy.DistrictRoutingFilter;
import org.hydrogen.web.tenancy.TrustedProxyMatcher;
import org.hydrogen.web.ui.PrivacyBlurController;
import org.hydrogen.web.ui.PrivacyBlurFilter;
import org.hydrogen.web.ui.shell.ShellNavigation;
import org.hydrogen.web.ui.shell.UiShellFilter;
import org.hydrogen.web.ui.shell.UiShellRegistry;
import org.hydrogen.web.ui.shell.UiShellRepository;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.SqlParameterValue;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;
import org.w3c.dom.Document;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * End-to-end Spring Boot + Spring Security (CSRF + SQL Server Spring Session) + JTE + live SQL Server
 * web tests for Wave 3 T1-06 Track 6D — Registrar Parchment &amp; PESC eTranscript Export UI:
 * <ul>
 *   <li>{@code GET /registrar/etranscripts} (single {@code <h1>}, zero student names in {@code <title>},
 *       {@code data-pii-blur}, strict {@code private, no-store}, export history ledger);</li>
 *   <li>{@code POST /students/{studentId}/transcript/pesc.xml} (PESC High School Transcript XML v1.6.0
 *       attachment + {@code X-FERPA-Disclosure-Log-Id} + atomic {@code dbo.ferpa_disclosure_logs} write);</li>
 *   <li>{@code POST /students/{studentId}/transcript/parchment.zip} (Parchment ZIP containing XML,
 *       Official PDF, and SHA-256 {@code manifest.json});</li>
 *   <li>Home-school RBAC 403 (staff, teacher, cross-school registrar, host {@code center_program} registrar),
 *       CSRF 403, validation 400, active MCL 380.1134 missing-child hold 409 Conflict;</li>
 *   <li>{@link AccessLogRouteSweep}, CSP hygiene, zero raw hex, zero disallowed hues, icon verification,
 *       and copy hygiene.</li>
 * </ul>
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@SpringBootTest(
        classes = PescTranscriptExportWebTest.TestApp.class,
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "spring.flyway.enabled=false",
            "spring.main.banner-mode=off",
            "hydrogen.auth.session.secure-cookie=false",
            "hydrogen.auth.otp.max-per-email=100",
            "hydrogen.auth.otp.max-per-ip=200",
            "spring.autoconfigure.exclude=org.springframework.boot.session.jdbc.autoconfigure.JdbcSessionAutoConfiguration"
        })
class PescTranscriptExportWebTest {

    private static final String HOST = "pesc-web.test";
    private static final String MASTER_KEY = Base64.getEncoder().encodeToString(
            "hydrogen-pesc-web-test-key-0001!".getBytes(StandardCharsets.UTF_8));
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private static final List<String> BANNED_WORDS = List.of(
            "Power" + "School",
            "MI" + "STAR",
            "Sky" + "ward",
            "Infinite " + "Campus",
            "Syn" + "ergy",
            "Ae" + "ries",
            "Met" + "ro",
            "Share" + "Point",
            "Off" + "ice",
            "Win" + "dows");
    private static final String DISALLOWED_HEX_A = "0072" + "78";
    private static final String DISALLOWED_HEX_B = "0775" + "68";
    private static final String DISALLOWED_HUE_TOKEN = "--ui-" + "te" + "al";
    private static final String DISALLOWED_HUE_WORD = "te" + "al";

    private static final Pattern INLINE_STYLE_ATTR = Pattern.compile("\\sstyle\\s*=", Pattern.CASE_INSENSITIVE);
    private static final Pattern INLINE_EVENT_ATTR = Pattern.compile("\\son[a-z]+\\s*=", Pattern.CASE_INSENSITIVE);
    private static final Pattern INLINE_SCRIPT_TAG =
            Pattern.compile("<script(?![^>]*\\bsrc=)[^>]*>", Pattern.CASE_INSENSITIVE);
    private static final Pattern RAW_HEX_COLOR = Pattern.compile("#[0-9a-fA-F]{3,8}\\b");
    private static final Pattern ICON_REF = Pattern.compile(
            "@template\\.layout\\.icon\\(\\s*name\\s*=\\s*\"([a-z0-9_]+)\"|data-icon=\"([a-z0-9_]+)\"");
    private static final Pattern TITLE_TAG = Pattern.compile("<title>([^<]+)</title>", Pattern.CASE_INSENSITIVE);
    private static final Pattern H1_OPEN_TAG = Pattern.compile("<h1\\b", Pattern.CASE_INSENSITIVE);

    private static final ConcurrentHashMap<String, String> OTP_CODES = new ConcurrentHashMap<>();

    private static String dbName;
    private static String dbOpsName;
    private static TenantPoolManager testPools;
    private static TenantDescriptor tenant;
    private static DriverManagerDataSource ds;

    private static long homeSchoolId;
    private static long otherSchoolId;
    private static long hostCenterId;
    private static long schoolYearId;

    private static long adminUserId;
    private static long homeRegistrarId;
    private static long studentMainId;
    private static long studentOtherId;
    private static long studentMissingChildId;
    private static long transferRequestId;

    @Value("${local.server.port}")
    int port;

    @Autowired
    @Qualifier("requestMappingHandlerMapping")
    RequestMappingHandlerMapping handlerMapping;

    @Autowired
    RegistrarLifecycleService registrarLifecycleService;

    @DynamicPropertySource
    static void registerProps(DynamicPropertyRegistry registry) {
        registry.add("hydrogen.auth.secret-key", () -> MASTER_KEY);
    }

    @BeforeAll
    static void setUpDatabase() {
        dbName = SharedSqlServer.createDatabase("pesc_web");
        dbOpsName = SharedSqlServer.createDatabase("pesc_web_ops");
        tenant = new TenantDescriptor(
                "pesc-web-a",
                "Huron Valley Schools",
                Set.of(HOST),
                SharedSqlServer.jdbcUrl(dbName),
                null,
                SharedSqlServer.username(),
                SharedSqlServer.password(),
                null,
                null,
                TenantDescriptor.STATUS_ACTIVE);

        HydrogenMigrator migrator = new HydrogenMigrator();
        migrator.migrateAllDistricts(List.of(tenant), 1);
        migrator.migrateOps(new DriverManagerDataSource(
                SharedSqlServer.jdbcUrl(dbOpsName), SharedSqlServer.username(), SharedSqlServer.password()));

        ds = new DriverManagerDataSource(
                SharedSqlServer.jdbcUrl(dbName), SharedSqlServer.username(), SharedSqlServer.password());
        JdbcClient db = JdbcClient.create(ds);

        // Allow email OTP sign-in for privileged test fixtures (V063 defaults require_mfa_for_privileged = 1).
        db.sql("UPDATE dbo.district_passkey_policies SET require_mfa_for_privileged = 0 WHERE id = 1").update();

        long districtId = insert(db,
                "INSERT INTO dbo.districts (slug, name, state_district_code) VALUES (N'pesc-web-a', N'Huron Valley Schools', N'63220')");
        homeSchoolId = insert(db,
                "INSERT INTO dbo.schools (district_id, name, state_school_code, ceeb_code, nces_school_id) "
                        + "VALUES (" + districtId + ", N'Northview High School', N'01234', N'231456', N'260123400123')");
        otherSchoolId = insert(db,
                "INSERT INTO dbo.schools (district_id, name, state_school_code, ceeb_code, nces_school_id) "
                        + "VALUES (" + districtId + ", N'Southview High School', N'05678', N'231789', N'260123400456')");
        hostCenterId = insert(db,
                "INSERT INTO dbo.schools (district_id, name, entity_type, state_school_code) "
                        + "VALUES (" + districtId + ", N'Regional Career Tech Center', N'unique_education_provider', N'09999')");

        schoolYearId = insert(db,
                "INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) VALUES (N'2026-27', '2026-08-25', '2027-06-15', 1)");

        adminUserId = seedUser(db, "admin@pesc.test", "Jordan Admin", "district_admin", null);
        homeRegistrarId = seedUser(db, "home.reg@pesc.test", "Elena Registrar", "registrar", homeSchoolId);
        seedUser(db, "other.reg@pesc.test", "Morgan Other Registrar", "registrar", otherSchoolId);
        seedUser(db, "host.reg@pesc.test", "Taylor Host Registrar", "registrar", hostCenterId);
        seedUser(db, "teacher@pesc.test", "Sam Teacher", "teacher", homeSchoolId);
        seedUserWithoutRole(db, "staff@pesc.test", "Casey Staff");

        // Primary student with home + center_program enrollments and graduation_date.
        studentMainId = insert(db, """
                INSERT INTO dbo.students
                    (school_id, sis_id, state_student_id, first_name, middle_name, last_name,
                     birth_date, grade_level, graduation_cohort_year, graduation_date, status)
                VALUES (""" + homeSchoolId
                + ", N'PESC-1001', N'9900112233', N'José', N'María', N'Núñez-Škoda', "
                + "'2009-04-12', N'12', 2027, '2027-06-05', N'active')");
        db.sql("""
                INSERT INTO dbo.enrollments
                    (student_id, school_id, school_year_id, grade_level, is_primary, enrollment_role, fte, start_date, status)
                VALUES (?, ?, ?, N'12', 1, N'home', 0.50, '2026-08-25', N'active'),
                       (?, ?, ?, N'12', 0, N'center_program', 0.50, '2026-08-25', N'active')
                """)
                .params(studentMainId, homeSchoolId, schoolYearId, studentMainId, hostCenterId, schoolYearId)
                .update();

        // Student at otherSchoolId for cross-school isolation tests.
        studentOtherId = insert(db, """
                INSERT INTO dbo.students
                    (school_id, sis_id, first_name, last_name, grade_level, graduation_cohort_year, status)
                VALUES (""" + otherSchoolId + ", N'PESC-2001', N'Owen', N'Other', N'11', 2028, N'active')");
        db.sql("""
                INSERT INTO dbo.enrollments
                    (student_id, school_id, school_year_id, grade_level, is_primary, enrollment_role, fte, start_date, status)
                VALUES (?, ?, ?, N'11', 1, N'home', 1.00, '2026-08-25', N'active')
                """)
                .params(studentOtherId, otherSchoolId, schoolYearId)
                .update();

        // Student at homeSchoolId who will be placed under an active missing-child hold.
        studentMissingChildId = insert(db, """
                INSERT INTO dbo.students
                    (school_id, sis_id, first_name, last_name, grade_level, graduation_cohort_year, status)
                VALUES (""" + homeSchoolId + ", N'PESC-3001', N'Riley', N'Hold', N'10', 2029, N'active')");
        db.sql("""
                INSERT INTO dbo.enrollments
                    (student_id, school_id, school_year_id, grade_level, is_primary, enrollment_role, fte, start_date, status)
                VALUES (?, ?, ?, N'10', 1, N'home', 1.00, '2026-08-25', N'active')
                """)
                .params(studentMissingChildId, homeSchoolId, schoolYearId)
                .update();

        // Seed transcript entries for studentMainId and studentMissingChildId.
        insertTranscriptEntry(db, studentMainId, homeSchoolId, "MTH-AP1", "AP Calculus AB", "02124", "math",
                "12", "Semester 1", "A", "95.500", "4.000", "5.000", "0.50", "0.50", "ap");
        insertTranscriptEntry(db, studentMainId, homeSchoolId, "SCI-H1", "Honors Chemistry", "03101", "science",
                "12", "Semester 1", "B+", "88.000", "3.300", "3.800", "0.50", "0.50", "honors");
        insertTranscriptEntry(db, studentMissingChildId, homeSchoolId, "ENG-10", "English 10", "01002", "english",
                "10", "Semester 1", "A", "94.000", "4.000", "4.000", "0.50", "0.50", "regular");

        // Seed an outbound records transfer request for studentMainId to verify linkage.
        transferRequestId = insert(db, """
                INSERT INTO dbo.records_transfer_requests
                    (student_id, school_id, direction, partner_district_name, requested_date, due_date, status, created_by_user_id)
                VALUES (""" + studentMainId + ", " + homeSchoolId
                + ", N'outbound', N'Lakeshore Public Schools', '2026-11-01', '2026-11-15', N'requested', "
                + homeRegistrarId + ")");
    }

    @AfterAll
    static void tearDown() {
        if (testPools != null) {
            testPools.close();
            testPools = null;
        }
        SharedSqlServer.dropDatabaseQuietly(dbName);
        SharedSqlServer.dropDatabaseQuietly(dbOpsName);
    }

    @Test
    @Order(1)
    void routeSweepAndStaticAssetsPassCspZeroHexHueIconAndCopyHygieneChecks() throws Exception {
        AccessLogRouteSweep.assertNoViolations(handlerMapping);

        Path cssPath = Path.of("src/main/resources/static/css/registrar_etranscripts.css");
        String css = Files.readString(cssPath, StandardCharsets.UTF_8);
        String cssLower = css.toLowerCase(Locale.ROOT);
        assertThat(RAW_HEX_COLOR.matcher(css).find())
                .as("registrar_etranscripts.css must contain zero raw hex colors")
                .isFalse();
        assertThat(cssLower)
                .doesNotContain(DISALLOWED_HEX_A)
                .doesNotContain(DISALLOWED_HEX_B)
                .doesNotContain(DISALLOWED_HUE_TOKEN)
                .doesNotContain(DISALLOWED_HUE_WORD)
                .doesNotContain("box-shadow")
                .doesNotContain("gradient")
                .doesNotContain("http://")
                .doesNotContain("https://");
        assertNoBannedWords("registrar_etranscripts.css", css);

        Path controllerPath = Path.of("src/main/java/org/hydrogen/web/registrar/PescTranscriptExportController.java");
        assertNoBannedWords(
                "PescTranscriptExportController.java", Files.readString(controllerPath, StandardCharsets.UTF_8));

        String iconsCss = Files.readString(Path.of("src/main/resources/static/css/ui/icons.css"), StandardCharsets.UTF_8);
        Path jtePath = Path.of("src/main/jte/registrar/etranscripts.jte");
        String jte = Files.readString(jtePath, StandardCharsets.UTF_8);
        String jteLower = jte.toLowerCase(Locale.ROOT);
        assertThat(INLINE_STYLE_ATTR.matcher(jte).find()).as("etranscripts.jte zero inline style=").isFalse();
        assertThat(INLINE_EVENT_ATTR.matcher(jte).find()).as("etranscripts.jte zero inline on*=").isFalse();
        assertThat(INLINE_SCRIPT_TAG.matcher(jte).find()).as("etranscripts.jte zero inline <script>").isFalse();
        assertThat(jteLower)
                .as("etranscripts.jte zero <svg or disallowed hues")
                .doesNotContain("<svg")
                .doesNotContain(DISALLOWED_HEX_A)
                .doesNotContain(DISALLOWED_HEX_B)
                .doesNotContain(DISALLOWED_HUE_TOKEN)
                .doesNotContain(DISALLOWED_HUE_WORD);
        assertNoBannedWords("etranscripts.jte", jte);

        Matcher iconMatcher = ICON_REF.matcher(jte);
        while (iconMatcher.find()) {
            String iconName = iconMatcher.group(1) != null ? iconMatcher.group(1) : iconMatcher.group(2);
            assertThat(iconsCss)
                    .as("icon '%s' referenced in etranscripts.jte must exist in icons.css", iconName)
                    .contains("[data-icon=\"" + iconName + "\"]");
        }
    }

    @Test
    @Order(2)
    void rbacCrossSchoolHostCenterAndCsrfAreEnforced() throws Exception {
        Browser anon = new Browser();
        assertThat(anon.get("/registrar/etranscripts").statusCode()).isIn(302, 401);
        assertThat(anon.postBytes("/students/" + studentMainId + "/transcript/pesc.xml", Map.of(), "application/xml")
                .statusCode()).isIn(302, 401, 403);
        assertThat(anon.postBytes("/students/" + studentMainId + "/transcript/parchment.zip", Map.of(), "application/zip")
                .statusCode()).isIn(302, 401, 403);

        // Staff without registrar.pesc_export -> 403 with strict no-store headers.
        Browser staff = signedIn("staff@pesc.test");
        HttpResponse<String> staffWorkspace = staff.get("/registrar/etranscripts");
        assertThat(staffWorkspace.statusCode()).isEqualTo(403);
        assertNoStoreHeaders(staffWorkspace);

        // Teacher lacks registrar.pesc_export -> 403.
        Browser teacher = signedIn("teacher@pesc.test");
        HttpResponse<String> teacherWorkspace = teacher.get("/registrar/etranscripts");
        assertThat(teacherWorkspace.statusCode()).isEqualTo(403);
        assertNoStoreHeaders(teacherWorkspace);

        // Cross-school registrar may open workspace for own school only; denied on homeSchoolId student.
        Browser otherReg = signedIn("other.reg@pesc.test");
        HttpResponse<String> otherWorkspace = otherReg.get("/registrar/etranscripts");
        assertThat(otherWorkspace.statusCode()).isEqualTo(200);
        assertThat(otherWorkspace.body()).contains("PESC-2001").doesNotContain("PESC-1001");
        assertThat(otherReg.get("/registrar/etranscripts?studentId=" + studentMainId).statusCode()).isEqualTo(403);

        String otherCsrf = extractCsrf(otherWorkspace.body());
        HttpResponse<byte[]> otherXmlDenied = otherReg.postBytes(
                "/students/" + studentMainId + "/transcript/pesc.xml",
                Map.of("_csrf", otherCsrf, "recipientName", "Cross School Attempt"),
                "application/xml");
        assertThat(otherXmlDenied.statusCode()).isEqualTo(403);
        assertNoStoreHeaders(otherXmlDenied);

        HttpResponse<byte[]> otherZipDenied = otherReg.postBytes(
                "/students/" + studentMainId + "/transcript/parchment.zip",
                Map.of("_csrf", otherCsrf, "recipientName", "Cross School Attempt"),
                "application/zip");
        assertThat(otherZipDenied.statusCode()).isEqualTo(403);
        assertNoStoreHeaders(otherZipDenied);

        // Host-school (center_program) registrar is strictly denied home-school PESC exports.
        Browser hostReg = signedIn("host.reg@pesc.test");
        HttpResponse<String> hostWorkspace = hostReg.get("/registrar/etranscripts");
        assertThat(hostWorkspace.statusCode()).isEqualTo(200);
        assertThat(hostWorkspace.body()).doesNotContain("PESC-1001");
        assertThat(hostReg.get("/registrar/etranscripts?studentId=" + studentMainId).statusCode()).isEqualTo(403);

        String hostCsrf = extractCsrf(hostWorkspace.body());
        HttpResponse<byte[]> hostXmlDenied = hostReg.postBytes(
                "/students/" + studentMainId + "/transcript/pesc.xml",
                Map.of("_csrf", hostCsrf, "recipientName", "Host Center Attempt"),
                "application/xml");
        assertThat(hostXmlDenied.statusCode()).isEqualTo(403);
        assertNoStoreHeaders(hostXmlDenied);

        // Authorized home registrar without CSRF token receives 403.
        Browser homeReg = signedIn("home.reg@pesc.test");
        assertThat(homeReg.postBytes(
                "/students/" + studentMainId + "/transcript/pesc.xml",
                Map.of("recipientName", "Missing CSRF Admissions"),
                "application/xml").statusCode()).isEqualTo(403);
        assertThat(homeReg.postBytes(
                "/students/" + studentMainId + "/transcript/parchment.zip",
                Map.of("recipientName", "Missing CSRF Admissions"),
                "application/zip").statusCode()).isEqualTo(403);
    }

    @Test
    @Order(3)
    void workspaceRendersSingleH1ZeroStudentNameInTitleAndPiiBlur() throws Exception {
        Browser homeReg = signedIn("home.reg@pesc.test");
        HttpResponse<String> selectedPage = homeReg.get("/registrar/etranscripts?studentId=" + studentMainId);
        assertThat(selectedPage.statusCode()).isEqualTo(200);
        assertNoStoreHeaders(selectedPage);

        String html = selectedPage.body();
        assertThat(countMatches(H1_OPEN_TAG, html))
                .as("Rendered /registrar/etranscripts must contain exactly one <h1>")
                .isEqualTo(1);

        Matcher titleMatcher = TITLE_TAG.matcher(html);
        assertThat(titleMatcher.find()).isTrue();
        String title = titleMatcher.group(1);
        assertThat(title)
                .doesNotContain("Núñez")
                .doesNotContain("José")
                .doesNotContain("PESC-1001");

        assertThat(html)
                .contains("data-pii-blur")
                .contains("Núñez-Škoda")
                .contains("PESC-1001")
                .contains("/students/" + studentMainId + "/transcript/pesc.xml")
                .contains("formaction=\"/students/" + studentMainId + "/transcript/parchment.zip\"")
                .contains("Lakeshore Public Schools")
                .doesNotContain("<svg");
        assertThat(INLINE_STYLE_ATTR.matcher(html).find()).as("rendered HTML zero inline style=").isFalse();
        assertThat(INLINE_EVENT_ATTR.matcher(html).find()).as("rendered HTML zero inline on*=").isFalse();
        assertNoBannedWords("GET /registrar/etranscripts", html);
    }

    @Test
    @Order(4)
    void pescXmlAndParchmentZipExportsReturnValidPayloadsLogFerpaAndPopulateLedger() throws Exception {
        Browser homeReg = signedIn("home.reg@pesc.test");
        HttpResponse<String> workspace = homeReg.get("/registrar/etranscripts?studentId=" + studentMainId);
        assertThat(workspace.statusCode()).isEqualTo(200);
        String csrf = extractCsrf(workspace.body());

        // 1. Download standalone PESC High School Transcript XML v1.6.0.
        HttpResponse<byte[]> xmlResp = homeReg.postBytes(
                "/students/" + studentMainId + "/transcript/pesc.xml",
                Map.of(
                        "_csrf", csrf,
                        "recipientName", "Undergraduate Admissions",
                        "recipientOrganization", "Michigan State University",
                        "recipientCeebCode", "1465",
                        "ferpaExceptionCode", "transfer_enrollment"),
                "application/xml");
        assertThat(xmlResp.statusCode()).isEqualTo(200);
        assertNoStoreHeaders(xmlResp);
        assertThat(xmlResp.headers().firstValue("Content-Type").orElse("")).startsWith("application/xml");
        assertThat(xmlResp.headers().firstValue("Content-Disposition").orElse(""))
                .contains("attachment")
                .contains("pesc-transcript-PESC-1001.xml");

        String xmlFerpaIdRaw = xmlResp.headers().firstValue(PescTranscriptExportController.HEADER_FERPA_DISCLOSURE_LOG_ID)
                .orElse("");
        assertThat(xmlFerpaIdRaw).matches("\\d+");
        long xmlFerpaId = Long.parseLong(xmlFerpaIdRaw);
        assertThat(xmlResp.headers().firstValue(PescTranscriptExportController.HEADER_PESC_DOCUMENT_ID))
                .isPresent();
        assertThat(xmlResp.headers().firstValue(PescTranscriptExportController.HEADER_PESC_XML_SHA256))
                .isPresent();

        String xmlBody = new String(xmlResp.body(), StandardCharsets.UTF_8);
        Document parsedXml = parseXml(xmlResp.body());
        assertThat(parsedXml.getDocumentElement().getNamespaceURI())
                .isEqualTo("urn:org:pesc:message:HighSchoolTranscript:v1.6.0");
        assertThat(xmlBody)
                .contains("Núñez-Škoda")
                .contains("231456")
                .contains("1465")
                .contains("AP Calculus AB")
                .contains("02124");

        // Verify immutable FERPA disclosure row in dbo.ferpa_disclosure_logs.
        JdbcClient db = JdbcClient.create(ds);
        Map<String, Object> disclosureRow = db.sql("""
                SELECT student_id, recipient_party, recipient_organization, ferpa_exception_code,
                       redisclosure_notice_included, source_action
                FROM dbo.ferpa_disclosure_logs
                WHERE id = ?
                """)
                .param(xmlFerpaId)
                .query()
                .singleRow();
        assertThat(((Number) disclosureRow.get("student_id")).longValue()).isEqualTo(studentMainId);
        assertThat(disclosureRow.get("recipient_party")).isEqualTo("Undergraduate Admissions");
        assertThat(disclosureRow.get("recipient_organization")).isEqualTo("Michigan State University");
        assertThat(disclosureRow.get("ferpa_exception_code")).isEqualTo("transfer_enrollment");
        assertThat(disclosureRow.get("redisclosure_notice_included")).isEqualTo(true);
        assertThat(disclosureRow.get("source_action")).isEqualTo(PescTranscriptModels.SOURCE_ACTION_PESC_EXPORT);

        // 2. Download Parchment-compatible ZIP bundle linked to records_transfer_requests.
        HttpResponse<byte[]> zipResp = homeReg.postBytes(
                "/students/" + studentMainId + "/transcript/parchment.zip",
                Map.of(
                        "_csrf", csrf,
                        "recipientName", "Parchment Clearinghouse",
                        "recipientOrganization", "University of Michigan",
                        "recipientCeebCode", "1839",
                        "ferpaExceptionCode", "parent_consent",
                        "recordsTransferRequestId", Long.toString(transferRequestId),
                        "includeOfficialPdf", "true"),
                "application/zip");
        assertThat(zipResp.statusCode()).isEqualTo(200);
        assertNoStoreHeaders(zipResp);
        assertThat(zipResp.headers().firstValue("Content-Type").orElse("")).startsWith("application/zip");
        assertThat(zipResp.headers().firstValue("Content-Disposition").orElse(""))
                .contains("attachment")
                .contains("parchment-transcript-PESC-1001.zip");

        String zipFerpaIdRaw = zipResp.headers().firstValue(PescTranscriptExportController.HEADER_FERPA_DISCLOSURE_LOG_ID)
                .orElse("");
        assertThat(zipFerpaIdRaw).matches("\\d+");
        long zipFerpaId = Long.parseLong(zipFerpaIdRaw);
        assertThat(zipFerpaId).isGreaterThan(xmlFerpaId);

        Map<String, byte[]> zipEntries = unzip(zipResp.body());
        assertThat(zipEntries.keySet()).containsExactlyInAnyOrder(
                "pesc-transcript-PESC-1001.xml",
                "official-transcript-PESC-1001.pdf",
                "manifest.json");
        assertThat(new String(zipEntries.get("official-transcript-PESC-1001.pdf"), 0, 5, StandardCharsets.US_ASCII))
                .isEqualTo("%PDF-");

        JsonNode manifest = JSON.readTree(zipEntries.get("manifest.json"));
        assertThat(manifest.path("bundleFormat").asText())
                .isEqualTo(PescTranscriptModels.FORMAT_PARCHMENT_BUNDLE_ZIP);
        assertThat(manifest.path("pescMessageNamespace").asText())
                .isEqualTo("urn:org:pesc:message:HighSchoolTranscript:v1.6.0");
        assertThat(manifest.path("ferpaExceptionCode").asText()).isEqualTo("parent_consent");
        assertThat(manifest.path("files").size()).isEqualTo(2);
        assertThat(manifest.path("files").get(0).path("sha256").asText()).hasSize(64);
        assertThat(manifest.path("files").get(1).path("sha256").asText()).hasSize(64);

        // 3. Reload /registrar/etranscripts ledger and verify both rows + FERPA disclosure links appear.
        HttpResponse<String> ledgerPage = homeReg.get("/registrar/etranscripts?studentId=" + studentMainId);
        assertThat(ledgerPage.statusCode()).isEqualTo(200);
        assertNoStoreHeaders(ledgerPage);
        String ledgerHtml = ledgerPage.body();
        assertThat(ledgerHtml)
                .contains("PESC XML v1.6.0")
                .contains("Parchment ZIP")
                .contains("Undergraduate Admissions")
                .contains("Parchment Clearinghouse")
                .contains("CEEB 1465")
                .contains("CEEB 1839")
                .contains("Disclosure #" + xmlFerpaId)
                .contains("Disclosure #" + zipFerpaId)
                .contains("/students/" + studentMainId + "/guardians#ferpa-disclosures-title")
                .contains("Transfer #" + transferRequestId);
        assertNoBannedWords("GET /registrar/etranscripts ledger", ledgerHtml);
    }

    @Test
    @Order(5)
    void blankRecipientReturns400AndActiveMissingChildHoldHardBlocksWith409() throws Exception {
        Browser homeReg = signedIn("home.reg@pesc.test");
        HttpResponse<String> workspace = homeReg.get("/registrar/etranscripts?studentId=" + studentMainId);
        String csrf = extractCsrf(workspace.body());

        // Blank recipient -> 400 Bad Request with strict no-store headers.
        HttpResponse<byte[]> badReq = homeReg.postBytes(
                "/students/" + studentMainId + "/transcript/pesc.xml",
                Map.of("_csrf", csrf, "recipientName", "   "),
                "application/xml");
        assertThat(badReq.statusCode()).isEqualTo(400);
        assertNoStoreHeaders(badReq);

        // Place active MCL 380.1134 missing-child hold on studentMissingChildId.
        registrarLifecycleService.flagMissingChild(
                ds,
                adminUserId,
                studentMissingChildId,
                "Michigan State Police",
                "517-555-0199",
                "MSP-2026-8821",
                LocalDate.of(2026, 11, 2));

        HttpResponse<byte[]> blockedXml = homeReg.postBytes(
                "/students/" + studentMissingChildId + "/transcript/pesc.xml",
                Map.of(
                        "_csrf", csrf,
                        "recipientName", "External Admissions",
                        "ferpaExceptionCode", "transfer_enrollment"),
                "application/xml");
        assertThat(blockedXml.statusCode()).isEqualTo(409);
        assertNoStoreHeaders(blockedXml);
        assertThat(new String(blockedXml.body(), StandardCharsets.UTF_8)).contains("MSP-2026-8821");

        HttpResponse<byte[]> blockedZip = homeReg.postBytes(
                "/students/" + studentMissingChildId + "/transcript/parchment.zip",
                Map.of(
                        "_csrf", csrf,
                        "recipientName", "External Admissions",
                        "ferpaExceptionCode", "transfer_enrollment"),
                "application/zip");
        assertThat(blockedZip.statusCode()).isEqualTo(409);
        assertNoStoreHeaders(blockedZip);

        JdbcClient db = JdbcClient.create(ds);
        Integer exportCount = db.sql("SELECT COUNT(*) FROM dbo.pesc_transcript_exports WHERE student_id = ?")
                .param(studentMissingChildId)
                .query(Integer.class)
                .single();
        assertThat(exportCount).isZero();

        Integer disclosureCount = db.sql("SELECT COUNT(*) FROM dbo.ferpa_disclosure_logs WHERE student_id = ?")
                .param(studentMissingChildId)
                .query(Integer.class)
                .single();
        assertThat(disclosureCount).isZero();

        Integer alertCount = db.sql("SELECT COUNT(*) FROM dbo.missing_child_request_alerts WHERE student_id = ?")
                .param(studentMissingChildId)
                .query(Integer.class)
                .single();
        assertThat(alertCount).isGreaterThanOrEqualTo(1);
    }

    // ---- Helpers ----------------------------------------------------------------------------------------

    private static void assertNoStoreHeaders(HttpResponse<?> resp) {
        assertThat(resp.headers().firstValue("Cache-Control").orElse("")).contains("no-store");
        assertThat(resp.headers().firstValue("Vary").orElse("")).contains("Cookie");
        assertThat(resp.headers().firstValue("X-Content-Type-Options").orElse("")).isEqualTo("nosniff");
    }

    private static void assertNoBannedWords(String where, String text) {
        String lower = text.toLowerCase(Locale.ROOT);
        for (String banned : BANNED_WORDS) {
            assertThat(lower)
                    .as("%s must not contain banned word '%s'", where, banned)
                    .doesNotContain(banned.toLowerCase(Locale.ROOT));
        }
    }

    private static int countMatches(Pattern pattern, String input) {
        Matcher matcher = pattern.matcher(input);
        int count = 0;
        while (matcher.find()) {
            count++;
        }
        return count;
    }

    private static Document parseXml(byte[] xmlBytes) throws Exception {
        DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
        factory.setNamespaceAware(true);
        factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
        factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
        return factory.newDocumentBuilder().parse(new ByteArrayInputStream(xmlBytes));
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

    private static String extractCsrf(String html) {
        Matcher m = Pattern.compile("name=\"_csrf\"\\s+value=\"([^\"]+)\"|value=\"([^\"]+)\"\\s+name=\"_csrf\"")
                .matcher(html);
        assertThat(m.find()).as("CSRF hidden field present").isTrue();
        return m.group(1) != null ? m.group(1) : m.group(2);
    }

    private static long seedUser(JdbcClient db, String email, String name, String roleKey, Long schoolId) {
        long uid = seedUserWithoutRole(db, email, name);
        long rid = db.sql("SELECT id FROM dbo.roles WHERE role_key = ?").param(roleKey).query(Long.class).single();
        if (schoolId == null) {
            db.sql("INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id, active) VALUES (?, ?, NULL, 1)")
                    .params(uid, rid)
                    .update();
        } else {
            db.sql("INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id, active) VALUES (?, ?, ?, 1)")
                    .params(uid, rid, schoolId)
                    .update();
        }
        return uid;
    }

    private static long seedUserWithoutRole(JdbcClient db, String email, String name) {
        long uid = insert(db, "INSERT INTO dbo.users (email, display_name, status) VALUES (N'"
                + email + "', N'" + name + "', N'active')");
        db.sql("INSERT INTO dbo.auth_identities (user_id, provider, email) VALUES (?, N'email_otp', ?)")
                .params(uid, email)
                .update();
        return uid;
    }

    private static void insertTranscriptEntry(
            JdbcClient db,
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
            String courseLevel) {
        db.sql("""
                INSERT INTO dbo.transcript_entries (
                    student_id, school_year_id, school_id, course_code, course_title, sced_code,
                    subject_area, grade_level, term_label, letter_grade, percentage,
                    gpa_points, weighted_gpa_points, credits_attempted, credits_earned,
                    course_level, is_transfer, transfer_school_name, retake_excluded, status
                )
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 0, ?, 0, N'posted')
                """)
                .params(
                        studentId,
                        schoolYearId,
                        schoolId,
                        courseCode,
                        courseTitle,
                        scedCode,
                        subjectArea,
                        gradeLevel,
                        termLabel,
                        letterGrade,
                        new BigDecimal(percentage),
                        new BigDecimal(gpaPoints),
                        new BigDecimal(weightedGpaPoints),
                        new BigDecimal(creditsAttempted),
                        new BigDecimal(creditsEarned),
                        courseLevel,
                        new SqlParameterValue(Types.NVARCHAR, null))
                .update();
    }

    private static long insert(JdbcClient db, String sql) {
        return db.sql(sql + "; SELECT CAST(SCOPE_IDENTITY() AS BIGINT);").query(Long.class).single();
    }

    private Browser signedIn(String email) throws Exception {
        Browser browser = new Browser();
        HttpResponse<String> signInPage = browser.get("/sign-in");
        assertThat(signInPage.statusCode()).isEqualTo(200);
        String csrf = extractCsrf(signInPage.body());
        OTP_CODES.remove(email.toLowerCase(Locale.ROOT));
        HttpResponse<String> sent = browser.post("/sign-in/email", Map.of("_csrf", csrf, "email", email));
        assertThat(sent.statusCode()).isEqualTo(200);
        String code = OTP_CODES.get(email.toLowerCase(Locale.ROOT));
        assertThat(code).as("OTP code for %s", email).isNotBlank();
        HttpResponse<String> done = browser.post("/sign-in/email/verify", Map.of(
                "_csrf", extractCsrf(sent.body()),
                "email", email,
                "code", code));
        assertThat(done.statusCode()).isIn(302, 303);
        return browser;
    }

    private final class Browser {
        private final HttpClient http = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();
        private final Map<String, String> cookies = new LinkedHashMap<>();
        private final String clientIp = "198.51.100." + (int) (Math.random() * 200 + 10);

        HttpResponse<String> get(String path) throws Exception {
            HttpRequest.Builder req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                    .header("X-Forwarded-Host", HOST)
                    .header("X-Forwarded-For", clientIp)
                    .header("Accept", "text/html");
            applyCookies(req);
            HttpResponse<String> resp = http.send(req.GET().build(), HttpResponse.BodyHandlers.ofString());
            captureCookies(resp);
            return resp;
        }

        HttpResponse<String> post(String path, Map<String, String> form) throws Exception {
            HttpRequest.Builder req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                    .header("X-Forwarded-Host", HOST)
                    .header("X-Forwarded-For", clientIp)
                    .header("Accept", "text/html")
                    .header("Content-Type", "application/x-www-form-urlencoded")
                    .POST(HttpRequest.BodyPublishers.ofString(encodeForm(form)));
            applyCookies(req);
            HttpResponse<String> resp = http.send(req.build(), HttpResponse.BodyHandlers.ofString());
            captureCookies(resp);
            return resp;
        }

        HttpResponse<byte[]> postBytes(String path, Map<String, String> form, String accept) throws Exception {
            HttpRequest.Builder req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                    .header("X-Forwarded-Host", HOST)
                    .header("X-Forwarded-For", clientIp)
                    .header("Accept", accept)
                    .header("Content-Type", "application/x-www-form-urlencoded")
                    .POST(HttpRequest.BodyPublishers.ofString(encodeForm(form)));
            applyCookies(req);
            HttpResponse<byte[]> resp = http.send(req.build(), HttpResponse.BodyHandlers.ofByteArray());
            captureCookies(resp);
            return resp;
        }

        private String encodeForm(Map<String, String> form) {
            StringBuilder body = new StringBuilder();
            for (var entry : form.entrySet()) {
                if (!body.isEmpty()) {
                    body.append('&');
                }
                body.append(URLEncoder.encode(entry.getKey(), StandardCharsets.UTF_8))
                        .append('=')
                        .append(URLEncoder.encode(entry.getValue(), StandardCharsets.UTF_8));
            }
            return body.toString();
        }

        private void applyCookies(HttpRequest.Builder req) {
            if (!cookies.isEmpty()) {
                List<String> pairs = new ArrayList<>();
                cookies.forEach((k, v) -> pairs.add(k + "=" + v));
                req.header("Cookie", String.join("; ", pairs));
            }
        }

        private void captureCookies(HttpResponse<?> resp) {
            for (String setCookie : resp.headers().allValues("Set-Cookie")) {
                String pair = setCookie.split(";", 2)[0].trim();
                int eq = pair.indexOf('=');
                if (eq > 0) {
                    String name = pair.substring(0, eq).trim();
                    String val = pair.substring(eq + 1).trim();
                    if (val.isEmpty() || setCookie.contains("Max-Age=0")) {
                        cookies.remove(name);
                    } else {
                        cookies.put(name, val);
                    }
                }
            }
        }
    }

    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration(excludeName = "org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration")
    @Import({
        HydrogenSecurityConfig.class,
        HydrogenSessionConfig.class,
        SignInController.class,
        EnrollmentDomainConfig.class,
        TranscriptDomainConfig.class,
        FerpaComplianceService.class,
        RegistrarLifecycleService.class,
        PescTranscriptExportController.class,
        AppLockService.class,
        StudentScopeService.class,
        HomeReachService.class,
        ShellNavigation.class,
        UiShellRegistry.class,
        UiShellRepository.class,
        UiShellFilter.class,
        PrivacyBlurController.class,
        PrivacyBlurFilter.class,
        AccessLogWebConfig.class,
        AccessLogRepository.class
    })
    static class TestApp {

        @Bean(destroyMethod = "close")
        TenantPoolManager tenantPoolManager() {
            testPools = new TenantPoolManager(16, 4);
            return testPools;
        }

        @Bean
        OpsDataSourceProvider opsDataSourceProvider() {
            DataSource ops = new DriverManagerDataSource(
                    SharedSqlServer.jdbcUrl(dbOpsName), SharedSqlServer.username(), SharedSqlServer.password());
            return OpsDataSourceProvider.multi(ops);
        }

        @Bean
        TenantRegistry tenantRegistry() {
            return new TenantRegistry() {
                @Override
                public Optional<TenantDescriptor> findByHost(String normalizedHost) {
                    return tenant.hostnames().contains(normalizedHost) ? Optional.of(tenant) : Optional.empty();
                }

                @Override
                public Optional<TenantDescriptor> findBySlug(String slug) {
                    return tenant.slug().equals(slug) ? Optional.of(tenant) : Optional.empty();
                }

                @Override
                public List<TenantDescriptor> listActive() {
                    return List.of(tenant);
                }
            };
        }

        @Bean
        TrustedProxyMatcher trustedProxyMatcher() {
            return new TrustedProxyMatcher(List.of("127.0.0.1/32", "::1/128"));
        }

        @Bean
        DistrictRoutingFilter districtRoutingFilter(TenantRegistry registry, TrustedProxyMatcher proxies) {
            return new DistrictRoutingFilter(registry, proxies);
        }

        @Bean
        OtpDelivery otpDelivery() {
            return (districtSlug, email, code) -> OTP_CODES.put(email.toLowerCase(Locale.ROOT), code);
        }
    }
}
