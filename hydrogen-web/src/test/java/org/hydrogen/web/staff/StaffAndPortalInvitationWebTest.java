package org.hydrogen.web.staff;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.ZoneOffset;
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
import javax.sql.DataSource;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.lock.AppLockService;
import org.hydrogen.db.migration.HydrogenMigrator;
import org.hydrogen.db.ops.OpsDataSourceProvider;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.db.tenancy.TenantRegistry;
import org.hydrogen.db.test.SharedSqlServer;
import org.hydrogen.domain.audit.AccessLogRepository;
import org.hydrogen.domain.auth.OtpDelivery;
import org.hydrogen.domain.home.HomeReachService;
import org.hydrogen.domain.portals.PortalsDomainConfig;
import org.hydrogen.domain.roles.StudentScopeService;
import org.hydrogen.domain.staff.StaffDomainConfig;
import org.hydrogen.web.audit.AccessLogRouteSweep;
import org.hydrogen.web.audit.AccessLogWebConfig;
import org.hydrogen.web.portals.PortalInvitationController;
import org.hydrogen.web.security.AuthUserSecurityContextRepository;
import org.hydrogen.web.security.AuthenticatedUserAttributeFilter;
import org.hydrogen.web.security.CspNonceFilter;
import org.hydrogen.web.security.HydrogenSecurityConfig;
import org.hydrogen.web.security.HydrogenSessionConfig;
import org.hydrogen.web.security.PublicOriginFilter;
import org.hydrogen.web.security.SessionCsrfTokenRepository;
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
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.AnonymousAuthenticationFilter;
import org.springframework.security.web.header.HeaderWriterFilter;
import org.springframework.security.web.savedrequest.NullRequestCache;
import org.springframework.security.web.session.DisableEncodeUrlFilter;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

/**
 * End-to-end Spring Boot + Spring Security (CSRF + SQL Server Spring Session) + JTE + real SQL Server
 * tests for Pilot Wave 1 Track 1B ({@code V041}):
 * <ul>
 *   <li>Staff directory CRUD, 6-digit Michigan PIC sync, MDE credentials &amp; expiring alerts,
 *       REP assignments, and active section PIC/endorsement checks;</li>
 *   <li>Bulk guardian portal invitations, standalone byte-0 printable batch letter packet (zero JS),
 *       and public rate-limited, CSRF-protected {@code /portal/activate} redemption with anti-enumeration
 *       and anti-staff-takeover enforcement;</li>
 *   <li>RBAC 403/200 enforcement, {@code Cache-Control: private, no-store}, {@code Vary: Cookie},
 *       {@code X-Content-Type-Options: nosniff}, {@link AccessLogRouteSweep}, and strict CSP /
 *       banned-word / zero-teal / zero-{@code <td>}-input hygiene.</li>
 * </ul>
 */
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@SpringBootTest(
        classes = StaffAndPortalInvitationWebTest.TestApp.class,
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "spring.flyway.enabled=false",
            "spring.main.banner-mode=off",
            "hydrogen.auth.session.secure-cookie=false",
            "hydrogen.auth.otp.max-per-email=100",
            "hydrogen.auth.otp.max-per-ip=200",
            "spring.autoconfigure.exclude=org.springframework.boot.session.jdbc.autoconfigure.JdbcSessionAutoConfiguration"
        })
class StaffAndPortalInvitationWebTest {

    private static final String HOST = "staff-w1b.test";
    private static final String MASTER_KEY = Base64.getEncoder().encodeToString(
            "0123456789abcdef0123456789abcdef".getBytes(StandardCharsets.US_ASCII));
    private static final LocalDate TODAY = LocalDate.now(ZoneOffset.UTC);

    private static final List<String> BANNED_WORDS = List.of(
            "PowerSchool", "MISTAR", "Skyward", "Infinite Campus", "Synergy", "Aeries",
            "Metro", "SharePoint", "Office", "Windows");
    private static final Pattern INLINE_STYLE_ATTR = Pattern.compile("\\sstyle\\s*=", Pattern.CASE_INSENSITIVE);
    private static final Pattern INLINE_EVENT_ATTR = Pattern.compile("\\son[a-z]+\\s*=", Pattern.CASE_INSENSITIVE);
    private static final Pattern INLINE_SCRIPT_TAG =
            Pattern.compile("<script(?![^>]*\\bsrc=)[^>]*>", Pattern.CASE_INSENSITIVE);
    private static final Pattern RAW_HEX_COLOR = Pattern.compile("#[0-9a-fA-F]{3,8}\\b");
    private static final Pattern TD_VISIBLE_INPUT = Pattern.compile(
            "<td[^>]*>(?:(?!</td).)*(<select\\b|<textarea\\b|<input\\b(?![^>]*type\\s*=\\s*\"hidden\"))",
            Pattern.CASE_INSENSITIVE | Pattern.DOTALL);
    private static final Pattern GATED_INLINE_EDIT_ROW = Pattern.compile(
            "<tr[^>]*class=\"[^\"]*b3c-inline-(?:subrow|panel)[^\"]*\"[^>]*>.*?</tr>",
            Pattern.CASE_INSENSITIVE | Pattern.DOTALL);
    private static final Pattern GATED_INLINE_FIELD = Pattern.compile(
            "<div[^>]*\\bdata-inline-field\\b[^>]*>.*?</div>"
                    + "|<label[^>]*\\bdata-inline-field\\b[^>]*>.*?</label>"
                    + "|<select\\b[^>]*\\bdata-inline-field\\b[^>]*>.*?</select>"
                    + "|<textarea\\b[^>]*\\bdata-inline-field\\b[^>]*>.*?</textarea>"
                    + "|<input\\b[^>]*\\bdata-inline-field\\b[^>]*>",
            Pattern.CASE_INSENSITIVE | Pattern.DOTALL);
    private static final Pattern CSRF_INPUT = Pattern.compile(
            "name=\"_csrf\"\\s+value=\"([^\"]+)\"|value=\"([^\"]+)\"\\s+name=\"_csrf\"");

    static final Map<String, String> OTP_CODES = new ConcurrentHashMap<>();

    private static String dbName;
    private static String dbOpsName;
    private static TenantPoolManager testPools;
    private static DriverManagerDataSource ds;

    private static long schoolOneId;
    private static long schoolYearId;
    private static long districtAdminId;
    private static long teacherNoPermId;
    private static long teacherGapId;
    private static long studentOneId;
    private static long guardianOneId;

    @Value("${local.server.port}")
    int port;

    @Autowired
    @Qualifier("requestMappingHandlerMapping")
    RequestMappingHandlerMapping handlerMapping;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("hydrogen.auth.secret-key", () -> MASTER_KEY);
    }

    @BeforeAll
    static void migrateAndSeed() {
        dbName = SharedSqlServer.createDatabase("staff_w1b_web");
        dbOpsName = SharedSqlServer.createDatabase("staff_w1b_web_ops");
        HydrogenMigrator migrator = new HydrogenMigrator();
        migrator.migrateAllDistricts(List.of(district()), 1);
        migrator.migrateOps(new DriverManagerDataSource(
                SharedSqlServer.jdbcUrl(dbOpsName), SharedSqlServer.username(), SharedSqlServer.password()));

        ds = new DriverManagerDataSource(
                SharedSqlServer.jdbcUrl(dbName), SharedSqlServer.username(), SharedSqlServer.password());
        JdbcClient jdbc = JdbcClient.create(ds);

        long districtId = insert(jdbc, "INSERT INTO dbo.districts (slug, name) VALUES (N'staff-w1b', N'Keweenaw Public Schools')");
        schoolOneId = insert(jdbc, "INSERT INTO dbo.schools (district_id, name, state_school_code) VALUES ("
                + districtId + ", N'Copper Harbor High', N'09101')");
        schoolYearId = insert(jdbc, "INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) "
                + "VALUES (N'2026-27', '" + TODAY.minusDays(60) + "', '" + TODAY.plusDays(200) + "', 1)");
        long termId = insert(jdbc, "INSERT INTO dbo.terms (school_year_id, name, starts_on, ends_on, code, is_current) "
                + "VALUES (" + schoolYearId + ", N'Semester 1', '" + TODAY.minusDays(30) + "', '" + TODAY.plusDays(90) + "', N'S1', 1)");
        long courseId = insert(jdbc, "INSERT INTO dbo.courses (district_id, course_code, title, credits) "
                + "VALUES (" + districtId + ", N'ENG101', N'English 9', 1.00)");
        long sectionId = insert(jdbc, "INSERT INTO dbo.sections (school_year_id, term_id, school_id, course_id, section_number) "
                + "VALUES (" + schoolYearId + ", " + termId + ", " + schoolOneId + ", " + courseId + ", N'01')");

        districtAdminId = createUserWithRole(jdbc, "admin@staff-w1b.test", "Alex DistrictAdmin", "district_admin", null);
        teacherNoPermId = createUserWithRole(jdbc, "teacher@staff-w1b.test", "Jordan Teacher", "teacher", schoolOneId);
        teacherGapId = createUserWithRole(jdbc, "gap-teacher@staff-w1b.test", "Sam Unendorsed", "teacher", schoolOneId);

        jdbc.sql("INSERT INTO dbo.section_teachers (section_id, user_id, teacher_role, active) VALUES (?, ?, N'primary', 1)")
                .params(sectionId, teacherGapId).update();

        studentOneId = insert(jdbc, """
                INSERT INTO dbo.students (school_id, sis_id, first_name, last_name, grade_level, birth_date, status)
                VALUES (%d, N'W1B-5001', N'Clara', N'Nieminen', N'09', '2012-03-19', N'active')
                """.formatted(schoolOneId));
        guardianOneId = insert(jdbc, "INSERT INTO dbo.guardians (first_name, last_name, email) "
                + "VALUES (N'Sari', N'Nieminen', N'sari.nieminen@family.test')");
        jdbc.sql("INSERT INTO dbo.student_guardians (student_id, guardian_id, relationship, educational_rights, flags_json) "
                + "VALUES (?, ?, N'Mother', 1, N'[]')").params(studentOneId, guardianOneId).update();
    }

    @AfterAll
    static void cleanup() {
        if (testPools != null) {
            testPools.close();
            testPools = null;
        }
        SharedSqlServer.dropDatabaseQuietly(dbName);
        SharedSqlServer.dropDatabaseQuietly(dbOpsName);
    }

    @Test
    void accessLogRouteSweepAndStaticHygienePass() throws Exception {
        AccessLogRouteSweep.assertNoViolations(handlerMapping);

        // Static CSS checks: zero raw hex, zero teal, zero banned words
        Path cssPath = Path.of("src/main/resources/static/css/staff_admin.css");
        String css = Files.readString(cssPath);
        assertThat(RAW_HEX_COLOR.matcher(css).find()).as("zero raw hex colors in staff_admin.css").isFalse();
        assertThat(css.toLowerCase(Locale.ROOT)).doesNotContain("teal", "tier--3", "#007278");
        assertNoBannedWords("staff_admin.css", css);

        // Template checks: zero banned words, zero teal, byte-0 DOCTYPE on standalone templates
        for (String rel : List.of(
                "src/main/jte/staff/pivots.jte",
                "src/main/jte/staff/index.jte",
                "src/main/jte/staff/detail.jte",
                "src/main/jte/portals/invitations.jte",
                "src/main/jte/portals/invitations_print.jte",
                "src/main/jte/portals/activate.jte")) {
            String src = Files.readString(Path.of(rel));
            assertNoBannedWords(rel, src);
            assertThat(src.toLowerCase(Locale.ROOT)).doesNotContain("--ui-teal", "tier--3", "#007278");
            assertThat(src).doesNotContain("app-button--raised", "app-button--outlined");
            assertThat(INLINE_STYLE_ATTR.matcher(src).find()).as("no inline style in " + rel).isFalse();
            assertThat(INLINE_EVENT_ATTR.matcher(src).find()).as("no inline event in " + rel).isFalse();
            assertThat(INLINE_SCRIPT_TAG.matcher(src).find()).as("no inline script in " + rel).isFalse();
        }
    }

    @Test
    void staffDirectoryCrudCredentialsRepAndRbacEndToEnd() throws Exception {
        // Teacher without staff.directory_view receives HTTP 403
        SessionClient teacher = signIn("teacher@staff-w1b.test");
        HttpResponse<String> deniedStaff = teacher.get("/district/staff");
        assertThat(deniedStaff.statusCode()).isEqualTo(403);
        assertThat(teacher.get("/portals/invitations").statusCode()).isEqualTo(403);

        // District admin opens /district/staff (200, headers, endorsement gap alert visible)
        SessionClient admin = signIn("admin@staff-w1b.test");
        HttpResponse<String> indexResp = admin.get("/district/staff");
        assertThat(indexResp.statusCode()).isEqualTo(200);
        assertSecurityHeaders(indexResp);
        assertRenderedHtmlHygiene("/district/staff", indexResp.body());
        assertThat(indexResp.body()).contains("TSDL and REP readiness alert");
        assertThat(indexResp.body()).contains("Sam Unendorsed");

        String csrf = extractCsrf(indexResp.body());

        // Create new staff member with 6-digit Michigan PIC
        HttpResponse<String> createResp = admin.post("/district/staff", Map.of(
                "_csrf", csrf,
                "legalFirstName", "Hanna",
                "legalLastName", "Korhonen",
                "email", "hanna.korhonen@staff-w1b.test",
                "pic", "246810",
                "primarySchoolId", String.valueOf(schoolOneId),
                "jobTitle", "Chemistry Teacher",
                "fte", "1.00",
                "employmentStatus", "active"));
        assertThat(createResp.statusCode()).isEqualTo(302);
        String detailPath = URI.create(createResp.headers().firstValue("Location").orElseThrow()).getPath();
        assertThat(detailPath).startsWith("/district/staff/");

        HttpResponse<String> detailResp = admin.get(detailPath);
        assertThat(detailResp.statusCode()).isEqualTo(200);
        assertSecurityHeaders(detailResp);
        assertRenderedHtmlHygiene(detailPath, detailResp.body());
        assertThat(detailResp.body()).contains("<title>Staff Profile · Hydrogen SIS</title>");
        assertThat(detailResp.body()).doesNotContain("<title>Hanna");
        assertThat(detailResp.body()).contains("246810");

        // Add expiring MDE credential (30 days out) and REP assignment
        String detailCsrf = extractCsrf(detailResp.body());
        HttpResponse<String> credResp = admin.post(detailPath + "/credentials", Map.of(
                "_csrf", detailCsrf,
                "credentialNumber", "MI-STD-24681",
                "credentialType", "standard_teaching",
                "endorsements", "DE, DX",
                "issuedOn", TODAY.minusYears(1).toString(),
                "expiresOn", TODAY.plusDays(30).toString(),
                "status", "active"));
        assertThat(credResp.statusCode()).isEqualTo(302);

        HttpResponse<String> repResp = admin.post(detailPath + "/rep-assignments", Map.of(
                "_csrf", detailCsrf,
                "schoolYearId", String.valueOf(schoolYearId),
                "schoolId", String.valueOf(schoolOneId),
                "repAssignmentCode", "00001",
                "repFieldCode", "DE",
                "gradeSpan", "9-12",
                "fte", "1.00"));
        assertThat(repResp.statusCode()).isEqualTo(302);

        HttpResponse<String> afterDetail = admin.get(detailPath);
        assertThat(afterDetail.body()).contains("MI-STD-24681", "DE, DX", "00001", "Expires in 30d");
    }

    @Test
    void bulkGuardianInvitationsPrintPacketAndPublicActivationEndToEnd() throws Exception {
        SessionClient admin = signIn("admin@staff-w1b.test");
        HttpResponse<String> invIndex = admin.get("/portals/invitations");
        assertThat(invIndex.statusCode()).isEqualTo(200);
        assertSecurityHeaders(invIndex);
        assertRenderedHtmlHygiene("/portals/invitations", invIndex.body());

        // Bulk generate printable letter packet for W1B-5001
        String csrf = extractCsrf(invIndex.body());
        HttpResponse<String> bulkResp = admin.post("/portals/invitations/bulk", Map.of(
                "_csrf", csrf,
                "schoolId", String.valueOf(schoolOneId),
                "studentSisId", "W1B-5001",
                "deliveryChannel", "print_letter",
                "expiryDays", "14"));
        assertThat(bulkResp.statusCode()).isEqualTo(302);
        assertThat(bulkResp.headers().firstValue("Location").map(l -> URI.create(l).getPath()))
                .hasValue("/portals/invitations/print");

        // Print packet: byte-0 DOCTYPE, zero inline JS, contains raw activation code for printing
        HttpResponse<String> printResp = admin.get("/portals/invitations/print");
        assertThat(printResp.statusCode()).isEqualTo(200);
        assertSecurityHeaders(printResp);
        assertThat(printResp.body()).startsWith("<!DOCTYPE html>");
        assertRenderedHtmlHygiene("/portals/invitations/print", printResp.body());
        assertThat(printResp.body()).contains("Sari Nieminen", "Clara Nieminen", "W1B-5001");

        Matcher codeMatcher = Pattern.compile("hyd_code_[A-Za-z0-9_-]{30,}").matcher(printResp.body());
        assertThat(codeMatcher.find()).as("raw activation code on printable letter").isTrue();
        String rawCode = codeMatcher.group();

        // Invitations index NEVER echoes raw code
        HttpResponse<String> invIndexAfter = admin.get("/portals/invitations");
        assertThat(invIndexAfter.body()).doesNotContain(rawCode).contains("HYD-****-");

        // Public anonymous visitor opens GET /portal/activate?token=... (byte-0 DOCTYPE, zero student PII)
        SessionClient anon = new SessionClient("198.51.100.10");
        HttpResponse<String> actGet = anon.get("/portal/activate?token=" + URLEncoder.encode(rawCode, StandardCharsets.UTF_8));
        assertThat(actGet.statusCode()).isEqualTo(200);
        assertSecurityHeaders(actGet);
        assertThat(actGet.body()).startsWith("<!DOCTYPE html>");
        assertRenderedHtmlHygiene("/portal/activate", actGet.body());
        assertThat(actGet.body()).doesNotContain("Clara", "Nieminen", "W1B-5001");

        // POST without CSRF token is rejected (403)
        HttpResponse<String> noCsrf = anon.post("/portal/activate", Map.of(
                "token", rawCode,
                "studentBirthDate", "2012-03-19",
                "email", "sari.nieminen@family.test"));
        assertThat(noCsrf.statusCode()).isEqualTo(403);

        String pubCsrf = extractCsrf(actGet.body());

        // Anti-enumeration: wrong DOB and staff-takeover email both return HTTP 422 with identical generic copy
        HttpResponse<String> wrongDob = anon.post("/portal/activate", Map.of(
                "_csrf", pubCsrf,
                "token", rawCode,
                "studentBirthDate", "2012-03-20",
                "email", "sari.nieminen@family.test"));
        assertThat(wrongDob.statusCode()).isEqualTo(422);

        HttpResponse<String> staffTakeover = anon.post("/portal/activate", Map.of(
                "_csrf", pubCsrf,
                "token", rawCode,
                "studentBirthDate", "2012-03-19",
                "email", "admin@staff-w1b.test"));
        assertThat(staffTakeover.statusCode()).isEqualTo(422);
        assertThat(staffTakeover.body()).contains("That activation code or verification detail could not be matched.");
        assertThat(wrongDob.body()).contains("That activation code or verification detail could not be matched.");

        // Valid activation succeeds (200 completed confirmation, links guardians.user_id)
        HttpResponse<String> validAct = anon.post("/portal/activate", Map.of(
                "_csrf", pubCsrf,
                "token", rawCode,
                "studentBirthDate", "2012-03-19",
                "email", "sari.nieminen@family.test"));
        assertThat(validAct.statusCode()).isEqualTo(200);
        assertThat(validAct.body()).contains("portal activated");

        Long linkedUserId = JdbcClient.create(ds)
                .sql("SELECT user_id FROM dbo.guardians WHERE id = ?")
                .param(guardianOneId).query(Long.class).single();
        assertThat(linkedUserId).isNotNull().isGreaterThan(0L);

        // Rate-limiting check on distinct client IP: 16th attempt in 15m returns HTTP 429
        SessionClient bruteForcer = new SessionClient("198.51.100.99");
        String bfCsrf = extractCsrf(bruteForcer.get("/portal/activate").body());
        for (int i = 0; i < 15; i++) {
            HttpResponse<String> attempt = bruteForcer.post("/portal/activate", Map.of(
                    "_csrf", bfCsrf,
                    "token", "hyd_code_guess_" + i,
                    "studentBirthDate", "2012-01-01",
                    "email", "nobody@example.test"));
            assertThat(attempt.statusCode()).isEqualTo(422);
        }
        HttpResponse<String> throttled = bruteForcer.post("/portal/activate", Map.of(
                "_csrf", bfCsrf,
                "token", "hyd_code_guess_16",
                "studentBirthDate", "2012-01-01",
                "email", "nobody@example.test"));
        assertThat(throttled.statusCode()).isEqualTo(429);
    }

    // ---- Assertions & HTTP session client helpers ------------------------------------------------------

    private static void assertSecurityHeaders(HttpResponse<?> resp) {
        assertThat(resp.headers().firstValue("Cache-Control")).hasValue("private, no-store");
        assertThat(resp.headers().firstValue("Vary")).hasValueSatisfying(v -> assertThat(v).contains("Cookie"));
        assertThat(resp.headers().firstValue("X-Content-Type-Options")).hasValue("nosniff");
    }

    private static void assertRenderedHtmlHygiene(String path, String html) {
        assertNoBannedWords(path, html);
        assertThat(html.toLowerCase(Locale.ROOT)).doesNotContain("--ui-teal", "tier--3", "#007278");
        assertThat(INLINE_STYLE_ATTR.matcher(html).find()).as("zero inline style on " + path).isFalse();
        assertThat(INLINE_EVENT_ATTR.matcher(html).find()).as("zero inline events on " + path).isFalse();
        assertThat(INLINE_SCRIPT_TAG.matcher(html).find()).as("zero inline script on " + path).isFalse();
        assertThat(TD_VISIBLE_INPUT.matcher(withoutGatedInlineEditors(html)).find())
                .as("zero un-gated visible inputs in <td> on " + path)
                .isFalse();
    }

    private static String withoutGatedInlineEditors(String markup) {
        String withoutRows = GATED_INLINE_EDIT_ROW.matcher(markup).replaceAll("");
        return GATED_INLINE_FIELD.matcher(withoutRows).replaceAll("");
    }

    private static void assertNoBannedWords(String where, String content) {
        String lower = content.toLowerCase(Locale.ROOT);
        for (String banned : BANNED_WORDS) {
            assertThat(lower).as("%s must not contain banned word %s", where, banned)
                    .doesNotContain(banned.toLowerCase(Locale.ROOT));
        }
    }

    private static String extractCsrf(String html) {
        Matcher m = CSRF_INPUT.matcher(html);
        assertThat(m.find()).as("CSRF hidden input present").isTrue();
        return m.group(1) != null ? m.group(1) : m.group(2);
    }

    private SessionClient signIn(String email) throws Exception {
        SessionClient client = new SessionClient("127.0.0.1");
        HttpResponse<String> signInGet = client.get("/sign-in");
        String csrf = extractCsrf(signInGet.body());
        HttpResponse<String> reqOtp = client.post("/sign-in/email", Map.of("_csrf", csrf, "email", email));
        assertThat(reqOtp.statusCode()).isIn(200, 302, 303);
        String code = OTP_CODES.get(email.toLowerCase(Locale.ROOT));
        assertThat(code).as("OTP code issued for " + email).isNotNull();
        String verifyCsrf = extractCsrf(reqOtp.body());
        HttpResponse<String> verifyResp = client.post("/sign-in/email/verify", Map.of(
                "_csrf", verifyCsrf, "email", email, "code", code));
        assertThat(verifyResp.statusCode()).isIn(302, 303);
        return client;
    }

    private final class SessionClient {
        private final HttpClient http = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();
        private final Map<String, String> cookies = new LinkedHashMap<>();
        private final String forwardedFor;

        SessionClient(String forwardedFor) {
            this.forwardedFor = forwardedFor;
        }

        HttpResponse<String> get(String path) throws Exception {
            HttpRequest.Builder req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                    .header("X-Forwarded-Host", HOST)
                    .header("X-Forwarded-For", forwardedFor)
                    .header("Accept", "text/html")
                    .GET();
            applyCookies(req);
            HttpResponse<String> resp = http.send(req.build(), HttpResponse.BodyHandlers.ofString());
            captureCookies(resp);
            return resp;
        }

        HttpResponse<String> post(String path, Map<String, String> form) throws Exception {
            StringBuilder body = new StringBuilder();
            for (var e : form.entrySet()) {
                if (!body.isEmpty()) {
                    body.append('&');
                }
                body.append(URLEncoder.encode(e.getKey(), StandardCharsets.UTF_8))
                        .append('=')
                        .append(URLEncoder.encode(e.getValue(), StandardCharsets.UTF_8));
            }
            HttpRequest.Builder req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                    .header("X-Forwarded-Host", HOST)
                    .header("X-Forwarded-For", forwardedFor)
                    .header("Accept", "text/html")
                    .header("Content-Type", "application/x-www-form-urlencoded")
                    .POST(HttpRequest.BodyPublishers.ofString(body.toString()));
            applyCookies(req);
            HttpResponse<String> resp = http.send(req.build(), HttpResponse.BodyHandlers.ofString());
            captureCookies(resp);
            return resp;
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

    private static TenantDescriptor district() {
        return new TenantDescriptor(
                "staff-w1b",
                "Keweenaw Public Schools",
                Set.of(HOST),
                SharedSqlServer.jdbcUrl(dbName),
                null,
                SharedSqlServer.username(),
                SharedSqlServer.password(),
                null,
                null,
                TenantDescriptor.STATUS_ACTIVE);
    }

    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration(excludeName = "org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration")
    @Import({
        HydrogenSecurityConfig.class,
        HydrogenSessionConfig.class,
        SignInController.class,
        PortalsDomainConfig.class,
        StaffDomainConfig.class,
        StudentScopeService.class,
        HomeReachService.class,
        ShellNavigation.class,
        UiShellRegistry.class,
        UiShellRepository.class,
        UiShellFilter.class,
        StaffDirectoryController.class,
        PortalInvitationController.class,
        PrivacyBlurController.class,
        PrivacyBlurFilter.class,
        AccessLogWebConfig.class,
        AccessLogRepository.class
    })
    static class TestApp {

        /**
         * Test-scoped security matcher matching §4.1 Post-Wave Wiring so {@code /portal/activate}
         * is tested anonymously with full CSRF + CSP enforcement without touching {@link HydrogenSecurityConfig}.
         */
        @Bean
        @Order(Ordered.HIGHEST_PRECEDENCE)
        SecurityFilterChain portalActivatePublicChain(
                HttpSecurity http,
                AuthUserSecurityContextRepository contexts,
                TrustedProxyMatcher trustedProxies) throws Exception {
            return http
                    .securityMatcher("/portal/activate")
                    .securityContext(c -> c.securityContextRepository(contexts))
                    .requestCache(c -> c.requestCache(new NullRequestCache()))
                    .csrf(c -> c.csrfTokenRepository(new SessionCsrfTokenRepository()))
                    .headers(h -> h.frameOptions(f -> f.deny()))
                    .authorizeHttpRequests(a -> a.anyRequest().permitAll())
                    .addFilterBefore(new PublicOriginFilter(trustedProxies), DisableEncodeUrlFilter.class)
                    .addFilterBefore(new CspNonceFilter(), HeaderWriterFilter.class)
                    .addFilterAfter(new AuthenticatedUserAttributeFilter(), AnonymousAuthenticationFilter.class)
                    .build();
        }

        @Bean
        AppLockService appLockService() {
            return new AppLockService();
        }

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
            TenantDescriptor tenant = district();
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
