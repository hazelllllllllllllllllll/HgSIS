package org.hydrogen.web.portals;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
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
import org.hydrogen.domain.enrollment.EnrollmentDomainConfig;
import org.hydrogen.domain.home.HomeReachService;
import org.hydrogen.domain.portals.PortalsDomainConfig;
import org.hydrogen.domain.portals.StudentPortalAccountDomainConfig;
import org.hydrogen.domain.roles.StudentScopeService;
import org.hydrogen.domain.staff.StaffDomainConfig;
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
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

/**
 * End-to-end Spring Boot + Spring Security (CSRF + SQL Server Spring Session) + JTE + real SQL Server
 * tests for Pilot Wave 2 Track 2A ({@code V044}):
 * <ul>
 *   <li>{@link AccessLogRouteSweep} verification across all Track 2A routes;</li>
 *   <li>Strict static &amp; rendered HTML hygiene (zero raw hex, zero teal, zero banned words, zero inline
 *       styles/scripts/events, zero bare inputs inside {@code <td>}, PII-free {@code <title>});</li>
 *   <li>1-click enable, conflict refusal, live Spring Session invalidation keyed by {@code tenantSlug:userId}
 *       on revoke, bulk dry-run preview, bulk commit, CSRF enforcement, {@code Cache-Control: private, no-store},
 *       and 403 enforcement for unauthorized roles.</li>
 * </ul>
 */
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@SpringBootTest(
        classes = StudentPortalAccountWebTest.TestApp.class,
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "spring.flyway.enabled=false",
            "spring.main.banner-mode=off",
            "hydrogen.auth.session.secure-cookie=false",
            "hydrogen.auth.otp.max-per-email=100",
            "hydrogen.auth.otp.max-per-ip=200",
            "spring.autoconfigure.exclude=org.springframework.boot.session.jdbc.autoconfigure.JdbcSessionAutoConfiguration"
        })
class StudentPortalAccountWebTest {

    private static final String SLUG = "spo-w2a";
    private static final String HOST = "spo-w2a.test";
    private static final String MASTER_KEY = Base64.getEncoder().encodeToString(
            "0123456789abcdef0123456789abcdef".getBytes(StandardCharsets.US_ASCII));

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
    private static final Pattern CSRF_INPUT = Pattern.compile(
            "name=\"_csrf\"\\s+value=\"([^\"]+)\"|value=\"([^\"]+)\"\\s+name=\"_csrf\"");

    static final Map<String, String> OTP_CODES = new ConcurrentHashMap<>();

    private static String dbName;
    private static String dbOpsName;
    private static TenantPoolManager testPools;
    private static DriverManagerDataSource ds;
    private static DriverManagerDataSource opsDs;

    private static long schoolOneId;
    private static long districtAdminId;
    private static long teacherNoPermId;
    private static long studentOneId;
    private static long studentBulkOneId;
    private static long studentBulkTwoId;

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
        dbName = SharedSqlServer.createDatabase("spo_w2a_web");
        dbOpsName = SharedSqlServer.createDatabase("spo_w2a_web_ops");
        HydrogenMigrator migrator = new HydrogenMigrator();
        migrator.migrateAllDistricts(List.of(district()), 1);
        opsDs = new DriverManagerDataSource(
                SharedSqlServer.jdbcUrl(dbOpsName), SharedSqlServer.username(), SharedSqlServer.password());
        migrator.migrateOps(opsDs);

        ds = new DriverManagerDataSource(
                SharedSqlServer.jdbcUrl(dbName), SharedSqlServer.username(), SharedSqlServer.password());
        JdbcClient jdbc = JdbcClient.create(ds);

        long districtId = insert(jdbc, "INSERT INTO dbo.districts (slug, name) VALUES (N'spo-w2a', N'Keweenaw Public Schools')");
        schoolOneId = insert(jdbc, "INSERT INTO dbo.schools (district_id, name, state_school_code) VALUES ("
                + districtId + ", N'Alder Ridge High', N'04421')");

        districtAdminId = createUserWithRole(jdbc, "admin@spo-w2a.test", "Alex DistrictAdmin", "district_admin", null);
        teacherNoPermId = createUserWithRole(jdbc, "teacher@spo-w2a.test", "Jordan Teacher", "teacher", schoolOneId);

        studentOneId = insert(jdbc, """
                INSERT INTO dbo.students (school_id, sis_id, first_name, last_name, grade_level, graduation_cohort_year, status)
                VALUES (%d, N'W2A-1001', N'Maya', N'Quillfeather', N'11', 2028, N'active')
                """.formatted(schoolOneId));
        studentBulkOneId = insert(jdbc, """
                INSERT INTO dbo.students (school_id, sis_id, first_name, last_name, grade_level, graduation_cohort_year, status)
                VALUES (%d, N'W2A-2001', N'Noor', N'Plainwell', N'09', 2030, N'active')
                """.formatted(schoolOneId));
        studentBulkTwoId = insert(jdbc, """
                INSERT INTO dbo.students (school_id, sis_id, first_name, last_name, grade_level, graduation_cohort_year, status)
                VALUES (%d, N'W2A-2002', N'Tobias', N'Marrowby', N'09', 2030, N'active')
                """.formatted(schoolOneId));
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

        Path cssPath = Path.of("src/main/resources/static/css/student_portal_onboarding.css");
        String css = Files.readString(cssPath);
        assertThat(RAW_HEX_COLOR.matcher(css).find()).as("zero raw hex colors in student_portal_onboarding.css").isFalse();
        assertThat(css.toLowerCase(Locale.ROOT)).doesNotContain("teal", "tier--3", "#007278", "#077568");
        assertNoBannedWords("student_portal_onboarding.css", css);

        for (String rel : List.of(
                "src/main/jte/portals/student_portal_tab.jte",
                "src/main/jte/portals/student_portal_bulk.jte")) {
            String src = Files.readString(Path.of(rel));
            assertNoBannedWords(rel, src);
            assertThat(src.toLowerCase(Locale.ROOT)).doesNotContain("--ui-teal", "tier--3", "#007278", "#077568");
            assertThat(src).doesNotContain("app-button--raised", "app-button--outlined", "app-button--quiet", "sx-button");
            assertThat(src).doesNotContain("<svg");
            assertThat(INLINE_STYLE_ATTR.matcher(src).find()).as("no inline style in " + rel).isFalse();
            assertThat(INLINE_EVENT_ATTR.matcher(src).find()).as("no inline event in " + rel).isFalse();
            assertThat(INLINE_SCRIPT_TAG.matcher(src).find()).as("no inline script in " + rel).isFalse();
        }
    }

    @Test
    void singleStudentEnableConflictRevokeSessionPurgeAndCsrfEnforcement() throws Exception {
        SessionClient admin = signIn("admin@spo-w2a.test");

        // GET student portal tab
        HttpResponse<String> tabGet = admin.get("/students/" + studentOneId + "/portal-access");
        assertThat(tabGet.statusCode()).isEqualTo(200);
        assertSecurityHeaders(tabGet);
        assertRenderedHtmlHygiene("/students/{id}/portal-access", tabGet.body());
        assertThat(tabGet.body()).doesNotContain("<title>Maya").doesNotContain("Quillfeather</title>");
        assertThat(tabGet.body()).contains("Not enabled");

        // Missing CSRF on POST returns 403
        HttpResponse<String> noCsrf = admin.post(
                "/students/" + studentOneId + "/portal-access/enable",
                Map.of("email", "maya@students.spo-w2a.test"));
        assertThat(noCsrf.statusCode()).isEqualTo(403);

        // Staff email conflict is refused with banner
        String csrf = extractCsrf(tabGet.body());
        HttpResponse<String> conflictPost = admin.post(
                "/students/" + studentOneId + "/portal-access/enable",
                Map.of("_csrf", csrf, "email", "teacher@spo-w2a.test"));
        assertThat(conflictPost.statusCode()).isEqualTo(303);
        HttpResponse<String> afterConflict = admin.get("/students/" + studentOneId + "/portal-access");
        assertThat(afterConflict.body()).contains("spo-banner--danger").containsIgnoringCase("staff");

        // Valid enable succeeds with 303 and enables the student portal login
        String enableCsrf = extractCsrf(afterConflict.body());
        HttpResponse<String> enablePost = admin.post(
                "/students/" + studentOneId + "/portal-access/enable",
                Map.of("_csrf", enableCsrf, "email", "w2a-1001@students.spo-w2a.test"));
        assertThat(enablePost.statusCode()).isEqualTo(303);
        assertSecurityHeaders(enablePost);

        HttpResponse<String> afterEnable = admin.get("/students/" + studentOneId + "/portal-access");
        assertThat(afterEnable.statusCode()).isEqualTo(200);
        assertThat(afterEnable.body()).contains("w2a-1001@students.spo-w2a.test").contains("Enabled");

        // Sign in as the newly provisioned student so a real Spring Session row exists under "spo-w2a:<userId>"
        SessionClient studentSession = signIn("w2a-1001@students.spo-w2a.test");
        Long studentUserId = JdbcClient.create(ds)
                .sql("SELECT user_id FROM dbo.student_portal_accounts WHERE student_id = ?")
                .param(studentOneId)
                .query(Long.class)
                .single();
        String expectedPrincipalIndex = SLUG + ":" + studentUserId;

        Integer sessionsBeforeRevoke = JdbcClient.create(opsDs)
                .sql("SELECT COUNT(*) FROM dbo.spring_session WHERE principal_name = ?")
                .param(expectedPrincipalIndex)
                .query(Integer.class)
                .single();
        assertThat(sessionsBeforeRevoke).isGreaterThanOrEqualTo(1);

        // Revoke ends the student's active Spring Session immediately
        String revokeCsrf = extractCsrf(afterEnable.body());
        HttpResponse<String> revokePost = admin.post(
                "/students/" + studentOneId + "/portal-access/revoke",
                Map.of("_csrf", revokeCsrf));
        assertThat(revokePost.statusCode()).isEqualTo(303);
        assertSecurityHeaders(revokePost);

        Integer sessionsAfterRevoke = JdbcClient.create(opsDs)
                .sql("SELECT COUNT(*) FROM dbo.spring_session WHERE principal_name = ?")
                .param(expectedPrincipalIndex)
                .query(Integer.class)
                .single();
        assertThat(sessionsAfterRevoke).isZero();

        // Student's old session cookie is no longer authenticated
        HttpResponse<String> studentAfterRevoke = studentSession.get("/students/" + studentOneId + "/portal-access");
        assertThat(studentAfterRevoke.statusCode()).isIn(302, 303, 401);
    }

    @Test
    void bulkPreviewAndProvisionFlowWorksAndTeacherIsForbidden() throws Exception {
        SessionClient teacher = signIn("teacher@spo-w2a.test");
        assertThat(teacher.get("/students/" + studentBulkOneId + "/portal-access").statusCode()).isEqualTo(403);
        assertThat(teacher.get("/portals/invitations/students").statusCode()).isEqualTo(403);

        SessionClient admin = signIn("admin@spo-w2a.test");
        HttpResponse<String> bulkGet = admin.get("/portals/invitations/students");
        assertThat(bulkGet.statusCode()).isEqualTo(200);
        assertSecurityHeaders(bulkGet);
        assertRenderedHtmlHygiene("/portals/invitations/students", bulkGet.body());
        assertThat(bulkGet.body()).contains("<title>Student Portal Logins");

        // Dry-run preview shows 2 ready students in grade 09 without writing rows
        String previewCsrf = extractCsrf(bulkGet.body());
        HttpResponse<String> previewPost = admin.post(
                "/portals/invitations/students/bulk-preview",
                Map.of(
                        "_csrf", previewCsrf,
                        "schoolId", Long.toString(schoolOneId),
                        "gradeLevel", "09",
                        "emailPattern", "{sis_id}@students.spo-w2a.test",
                        "overridesText", "W2A-2002,teacher@spo-w2a.test"));
        assertThat(previewPost.statusCode()).isEqualTo(200);
        assertSecurityHeaders(previewPost);
        assertRenderedHtmlHygiene("/portals/invitations/students/bulk-preview", previewPost.body());
        assertThat(previewPost.body()).contains("w2a-2001@students.spo-w2a.test").contains("Conflict").contains("Ready");

        Integer provisionedDuringPreview = JdbcClient.create(ds)
                .sql("SELECT COUNT(*) FROM dbo.student_portal_accounts WHERE student_id IN (?, ?)")
                .params(studentBulkOneId, studentBulkTwoId)
                .query(Integer.class)
                .single();
        assertThat(provisionedDuringPreview).isZero();

        // Commit provisions only the ready student and skips the staff-email conflict
        String commitCsrf = extractCsrf(previewPost.body());
        HttpResponse<String> commitPost = admin.post(
                "/portals/invitations/students/bulk-provision",
                Map.of(
                        "_csrf", commitCsrf,
                        "schoolId", Long.toString(schoolOneId),
                        "gradeLevel", "09",
                        "emailPattern", "{sis_id}@students.spo-w2a.test",
                        "overridesText", "W2A-2002,teacher@spo-w2a.test"));
        assertThat(commitPost.statusCode()).isEqualTo(303);
        assertSecurityHeaders(commitPost);

        Integer bulkOneCount = JdbcClient.create(ds)
                .sql("SELECT COUNT(*) FROM dbo.student_portal_accounts WHERE student_id = ? AND enabled = 1")
                .param(studentBulkOneId)
                .query(Integer.class)
                .single();
        Integer bulkTwoCount = JdbcClient.create(ds)
                .sql("SELECT COUNT(*) FROM dbo.student_portal_accounts WHERE student_id = ?")
                .param(studentBulkTwoId)
                .query(Integer.class)
                .single();
        assertThat(bulkOneCount).isEqualTo(1);
        assertThat(bulkTwoCount).isZero();
    }

    // ---- Assertions & HTTP session helpers -------------------------------------------------------------

    private static void assertSecurityHeaders(HttpResponse<?> resp) {
        assertThat(resp.headers().firstValue("Cache-Control")).hasValue("private, no-store");
        assertThat(resp.headers().firstValue("Vary")).hasValueSatisfying(v -> assertThat(v).contains("Cookie"));
        assertThat(resp.headers().firstValue("X-Content-Type-Options")).hasValue("nosniff");
    }

    private static void assertRenderedHtmlHygiene(String path, String html) {
        assertNoBannedWords(path, html);
        assertThat(html.toLowerCase(Locale.ROOT)).doesNotContain("--ui-teal", "tier--3", "#007278", "#077568");
        assertThat(INLINE_STYLE_ATTR.matcher(html).find()).as("zero inline style on " + path).isFalse();
        assertThat(INLINE_EVENT_ATTR.matcher(html).find()).as("zero inline events on " + path).isFalse();
        assertThat(INLINE_SCRIPT_TAG.matcher(html).find()).as("zero inline script on " + path).isFalse();
        assertThat(TD_VISIBLE_INPUT.matcher(html).find()).as("zero bare inputs in <td> on " + path).isFalse();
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
                SLUG,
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
        EnrollmentDomainConfig.class,
        PortalsDomainConfig.class,
        StudentPortalAccountDomainConfig.class,
        StaffDomainConfig.class,
        StudentScopeService.class,
        HomeReachService.class,
        ShellNavigation.class,
        UiShellRegistry.class,
        UiShellRepository.class,
        UiShellFilter.class,
        StudentPortalAccountController.class,
        PrivacyBlurController.class,
        PrivacyBlurFilter.class,
        AccessLogWebConfig.class,
        AccessLogRepository.class
    })
    static class TestApp {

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
