package org.hydrogen.web.dataworkspace;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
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
import org.awaitility.Awaitility;
import org.hydrogen.core.role.ConditionalOnHydrogenRole;
import org.hydrogen.core.role.HydrogenRole;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.migration.HydrogenMigrator;
import org.hydrogen.db.ops.OpsDataSourceProvider;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.db.tenancy.TenantRegistry;
import org.hydrogen.db.test.SharedSqlServer;
import org.hydrogen.domain.audit.AccessLogRepository;
import org.hydrogen.domain.auth.OtpDelivery;
import org.hydrogen.domain.dataworkspace.DataWorkspaceDomainConfig;
import org.hydrogen.web.audit.AccessLogRouteSweep;
import org.hydrogen.web.audit.AccessLogWebConfig;
import org.hydrogen.web.security.HydrogenSecurityConfig;
import org.hydrogen.web.security.HydrogenSessionConfig;
import org.hydrogen.web.security.SignInController;
import org.hydrogen.web.tenancy.DistrictRoutingFilter;
import org.hydrogen.web.tenancy.TrustedProxyMatcher;
import org.hydrogen.web.ui.PrivacyBlurController;
import org.hydrogen.web.ui.PrivacyBlurFilter;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.core.env.MapPropertySource;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

/**
 * Full Spring Boot HTTP + Spring Security + CSRF + JTE + FERPA access-log + {@code sis_query} integration
 * tests for {@link DataWorkspaceController} against real SQL Server, plus {@code roles=reporting} split tests.
 */
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@SpringBootTest(
        classes = DataWorkspaceControllerTest.TestApp.class,
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "spring.flyway.enabled=false",
            "spring.main.banner-mode=off",
            "hydrogen.auth.session.secure-cookie=false",
            "hydrogen.auth.otp.max-per-email=100",
            "hydrogen.auth.otp.max-per-ip=200",
            "hydrogen.data-workspace.rate-limit.max-queries=5",
            "hydrogen.data-workspace.rate-limit.window=15m",
            "spring.autoconfigure.exclude=org.springframework.boot.session.jdbc.autoconfigure.JdbcSessionAutoConfiguration"
        })
class DataWorkspaceControllerTest {

    private static String dbDistrict;
    private static String dbOps;
    private static TenantPoolManager testPools;
    private static final String MASTER_KEY = Base64.getEncoder().encodeToString(
            "0123456789abcdef0123456789abcdef".getBytes(StandardCharsets.US_ASCII));
    private static final String BLUR_COOKIE = "hydrogen_privacy_blur=1";

    private static final List<String> BANNED_WORDS = List.of(
            "PowerSchool", "MISTAR", "Skyward", "Infinite Campus", "Synergy", "Aeries",
            "Metro", "SharePoint", "Office", "Windows");

    static final Map<String, String> OTP_CODES = new ConcurrentHashMap<>();

    @Value("${local.server.port}")
    int port;

    @Autowired
    RequestMappingHandlerMapping handlerMapping;

    private static long schoolAId;
    private static long schoolBId;
    private static long schoolYearId;

    private static long regAUserId;
    private static long regBUserId;
    private static long adminUserId;
    private static long teacherUserId;
    private static long rateLimitUserId;
    private static long csvUserId;

    @DynamicPropertySource
    static void registerAuthKey(DynamicPropertyRegistry registry) {
        registry.add("hydrogen.auth.secret-key", () -> MASTER_KEY);
    }

    @BeforeAll
    static void migrateAndSeed() throws SQLException {
        dbDistrict = SharedSqlServer.createDatabase("dw_web_dist");
        dbOps = SharedSqlServer.createDatabase("dw_web_ops");
        HydrogenMigrator migrator = new HydrogenMigrator();
        migrator.migrateAllDistricts(List.of(district()), 1);
        migrator.migrateOps(new DriverManagerDataSource(
                jdbcUrl(dbOps), SharedSqlServer.username(), SharedSqlServer.password()));

        execute("INSERT INTO dbo.districts (slug, name) VALUES (N'dw-web', N'Lakeshore Schools')");
        long districtId = queryLong("SELECT id FROM dbo.districts WHERE slug = N'dw-web'");

        execute("INSERT INTO dbo.schools (district_id, name) VALUES (" + districtId + ", N'Alder Ridge High')");
        schoolAId = queryLong("SELECT id FROM dbo.schools WHERE name = N'Alder Ridge High'");
        execute("INSERT INTO dbo.schools (district_id, name) VALUES (" + districtId + ", N'Birchwood Middle')");
        schoolBId = queryLong("SELECT id FROM dbo.schools WHERE name = N'Birchwood Middle'");

        execute("INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) "
                + "VALUES (N'2026-2027', '2026-08-25', '2027-06-15', 1)");
        schoolYearId = queryLong("SELECT id FROM dbo.school_years WHERE is_current = 1");

        regAUserId = insertUser("reg-a@dw-web.test", "Alder Registrar");
        regBUserId = insertUser("reg-b@dw-web.test", "Birchwood Registrar");
        adminUserId = insertUser("admin@dw-web.test", "District Admin");
        teacherUserId = insertUser("teacher@dw-web.test", "Classroom Teacher");
        rateLimitUserId = insertUser("rate-user@dw-web.test", "Rate Limit User");
        csvUserId = insertUser("csv-user@dw-web.test", "CSV Export User");

        assignRole(regAUserId, "registrar", schoolAId);
        assignRole(regBUserId, "registrar", schoolBId);
        assignRole(adminUserId, "district_admin", null);
        assignRole(teacherUserId, "teacher", schoolAId);
        assignRole(rateLimitUserId, "registrar", schoolAId);
        assignRole(csvUserId, "registrar", schoolAId);

        long sA1 = insertStudent(schoolAId, "A-1001", "Maya", "Quillfeather", "11");
        long sA2 = insertStudent(schoolAId, "A-1002", "=CMD('calc')", "FormulaRisk", "10");
        long sB1 = insertStudent(schoolBId, "B-2001", "Tobias", "Marrowby", "07");

        insertEnrollment(sA1, schoolAId);
        insertEnrollment(sA2, schoolAId);
        insertEnrollment(sB1, schoolBId);
    }

    @AfterAll
    static void cleanup() {
        if (testPools != null) {
            testPools.close();
            testPools = null;
        }
        SharedSqlServer.dropDatabaseQuietly(dbDistrict);
        SharedSqlServer.dropDatabaseQuietly(dbOps);
    }

    @Test
    void getDataRendersTwoPaneCatalogWithPrivacyBlurAndNoStoreHeaders() throws Exception {
        Browser regA = new Browser("10.0.1.1");
        regA.signInWithOtp("reg-a@dw-web.test");

        HttpResponse<String> resp = regA.getWithExtraCookie("/data", BLUR_COOKIE);

        assertThat(resp.statusCode()).isEqualTo(200);
        assertThat(resp.headers().firstValue("Cache-Control")).hasValue("private, no-store");
        assertThat(resp.headers().firstValue("Vary")).hasValue("Cookie");
        String html = resp.body();
        assertThat(html).contains("sis-workspace")
                .contains("sis-workspace__catalog")
                .contains("sis-workspace__main")
                .contains("reporting.students_v")
                .contains("reporting_plans.active_plans_v")
                .contains("/js/data_workspace.js")
                .contains("is-privacy-blurred");
        // Never exposes dbo.*, sis_internal.*, or restricted.* in catalog
        assertThat(html).doesNotContain("dbo.students")
                .doesNotContain("sis_internal.")
                .doesNotContain("restricted.plan_details_v");

        // Static JS asset is served cleanly
        HttpResponse<String> jsResp = regA.get("/js/data_workspace.js");
        assertThat(jsResp.statusCode()).isEqualTo(200);
        assertThat(jsResp.body()).contains("data-insert-sql").contains("data-catalog-toggle");
    }

    @Test
    void postRunExecutesScopedSisQueryMarksResultCellsForPrivacyBlurAndRejectsDbo() throws Exception {
        Browser regA = new Browser("10.0.1.2");
        regA.signInWithOtp("reg-a@dw-web.test");
        String csrf = extractCsrf(regA.get("/data").body());

        // Valid reporting.students_v query is scoped strictly to School A
        HttpResponse<String> okResp = regA.post("/data/run", Map.of(
                "_csrf", csrf,
                "sql", "SELECT sis_id, first_name, last_name, school_name FROM reporting.students_v ORDER BY sis_id"));

        assertThat(okResp.statusCode()).isEqualTo(200);
        assertThat(okResp.headers().firstValue("Cache-Control")).hasValue("private, no-store");
        assertThat(okResp.body())
                .contains("A-1001")
                .contains("Quillfeather")
                .contains("Alder Ridge High")
                .doesNotContain("B-2001")
                .doesNotContain("Marrowby");
        // Result cells carry data-pii-blur for Privacy Blur
        assertThat(okResp.body()).containsPattern("<td[^>]*data-pii-blur[^>]*>\\s*Quillfeather");

        // Missing CSRF token is refused with 403
        HttpResponse<String> noCsrf = regA.post("/data/run", Map.of(
                "sql", "SELECT sis_id FROM reporting.students_v"));
        assertThat(noCsrf.statusCode()).isEqualTo(403);

        // SELECT * FROM dbo.students is rejected (422) and logged in dbo.query_log_entries
        String badSql = "SELECT * FROM dbo.students";
        HttpResponse<String> rejected = regA.post("/data/run", Map.of(
                "_csrf", extractCsrf(okResp.body()),
                "sql", badSql));
        assertThat(rejected.statusCode()).isEqualTo(422);
        assertThat(rejected.body()).contains("SCHEMA_NOT_ALLOWED").doesNotContain("Marrowby");

        long loggedRejected = queryLong(
                "SELECT COUNT(*) FROM dbo.query_log_entries WHERE user_id = " + regAUserId
                        + " AND status = N'rejected' AND error_code = N'SCHEMA_NOT_ALLOWED'");
        assertThat(loggedRejected).isGreaterThanOrEqualTo(1L);

        // FERPA access log captured /data/run
        Awaitility.await().atMost(Duration.ofSeconds(15))
                .until(() -> !accessActions("/data/run").isEmpty());
        assertThat(accessActions("/data/run")).anyMatch(row -> row.startsWith("ran_data_workspace_query|200|"));
    }

    @Test
    void postExportCsvReturnsFormulaSafeAttachmentWithNoStoreHeaders() throws Exception {
        Browser csvUser = new Browser("10.0.1.3");
        csvUser.signInWithOtp("csv-user@dw-web.test");
        String csrf = extractCsrf(csvUser.get("/data").body());

        HttpResponse<String> csvResp = csvUser.post("/data/export.csv", Map.of(
                "_csrf", csrf,
                "sql", "SELECT sis_id, first_name, last_name FROM reporting.students_v ORDER BY sis_id"));

        assertThat(csvResp.statusCode()).isEqualTo(200);
        assertThat(csvResp.headers().firstValue("Cache-Control")).hasValue("private, no-store");
        assertThat(csvResp.headers().firstValue("Vary")).hasValue("Cookie");
        assertThat(csvResp.headers().firstValue("Content-Disposition"))
                .hasValue("attachment; filename=\"query-results.csv\"");
        assertThat(csvResp.headers().firstValue("Content-Type"))
                .hasValueSatisfying(ct -> assertThat(ct).startsWith("text/csv"));

        String body = csvResp.body();
        assertThat(body).startsWith("\uFEFFsis_id,first_name,last_name\r\n");
        assertThat(body).contains("A-1001,Maya,Quillfeather\r\n");
        // Leading '=' formula cell is neutralized with a leading apostrophe
        assertThat(body).contains("A-1002,'=CMD('calc'),FormulaRisk\r\n");
        // Scoped to School A only
        assertThat(body).doesNotContain("B-2001").doesNotContain("Marrowby");
    }

    @Test
    void savedQueriesIsolatePerUserAndAllowDistrictSharedQueries() throws Exception {
        Browser regA = new Browser("10.0.1.4");
        regA.signInWithOtp("reg-a@dw-web.test");
        String csrfA = extractCsrf(regA.get("/data").body());

        // Registrar A saves a private query
        HttpResponse<String> savedA = regA.post("/data/saved", Map.of(
                "_csrf", csrfA,
                "title", "Alder Private List",
                "description", "Only for Registrar A",
                "sql", "SELECT sis_id FROM reporting.students_v"));
        assertThat(savedA.statusCode()).isEqualTo(303);
        String locationA = savedA.headers().firstValue("Location").orElseThrow();
        assertThat(locationA).startsWith("/data?savedQueryId=");
        long privateId = extractQueryId(locationA);

        // Registrar A can open it
        HttpResponse<String> openByOwner = regA.get("/data?savedQueryId=" + privateId);
        assertThat(openByOwner.statusCode()).isEqualTo(200);
        assertThat(openByOwner.body()).contains("Alder Private List");

        // Registrar B CANNOT see, open, run, or delete Registrar A's private query
        Browser regB = new Browser("10.0.1.5");
        regB.signInWithOtp("reg-b@dw-web.test");
        HttpResponse<String> bIndex = regB.get("/data");
        assertThat(bIndex.body()).doesNotContain("Alder Private List");
        assertThat(regB.get("/data?savedQueryId=" + privateId).statusCode()).isEqualTo(404);
        String csrfB = extractCsrf(bIndex.body());
        assertThat(regB.post("/data/saved/" + privateId + "/delete", Map.of("_csrf", csrfB)).statusCode())
                .isEqualTo(404);

        // District admin creates a shared query; Registrar B can open & run it (still scoped to School B!)
        Browser admin = new Browser("10.0.1.6");
        admin.signInWithOtp("admin@dw-web.test");
        String csrfAdmin = extractCsrf(admin.get("/data").body());
        HttpResponse<String> savedShared = admin.post("/data/saved", Map.of(
                "_csrf", csrfAdmin,
                "title", "District Count View",
                "sql", "SELECT sis_id, last_name, school_name FROM reporting.students_v ORDER BY sis_id",
                "sharedWithDistrict", "1"));
        assertThat(savedShared.statusCode()).isEqualTo(303);
        long sharedId = extractQueryId(savedShared.headers().firstValue("Location").orElseThrow());

        HttpResponse<String> bRunsShared = regB.post("/data/run", Map.of(
                "_csrf", csrfB,
                "savedQueryId", Long.toString(sharedId)));
        assertThat(bRunsShared.statusCode()).isEqualTo(200);
        assertThat(bRunsShared.body())
                .contains("B-2001")
                .contains("Marrowby")
                .contains("Birchwood Middle")
                .doesNotContain("A-1001");

        // Owner deletes their private query cleanly
        HttpResponse<String> deleted = regA.post(
                "/data/saved/" + privateId + "/delete", Map.of("_csrf", extractCsrf(openByOwner.body())));
        assertThat(deleted.statusCode()).isEqualTo(303);
        assertThat(regA.get("/data?savedQueryId=" + privateId).statusCode()).isEqualTo(404);
    }

    @Test
    void rateLimitReturnsHttp429WhenUserExceedsWindowLimit() throws Exception {
        Browser user = new Browser("10.0.1.7");
        user.signInWithOtp("rate-user@dw-web.test");
        String csrf = extractCsrf(user.get("/data").body());
        String sql = "SELECT COUNT(*) AS n FROM reporting.students_v";

        // TestApp configures max-queries = 5 per 15m
        for (int i = 0; i < 5; i++) {
            HttpResponse<String> ok = user.post("/data/run", Map.of("_csrf", csrf, "sql", sql));
            assertThat(ok.statusCode()).as("attempt " + (i + 1)).isEqualTo(200);
            csrf = extractCsrf(ok.body());
        }

        HttpResponse<String> throttled = user.post("/data/run", Map.of("_csrf", csrf, "sql", sql));
        assertThat(throttled.statusCode()).isEqualTo(429);
        assertThat(throttled.body()).contains("RATE_LIMITED");
    }

    @Test
    void unprivilegedTeacherGets403OnEveryDataWorkspaceRoute() throws Exception {
        Browser teacher = new Browser("10.0.1.8");
        teacher.signInWithOtp("teacher@dw-web.test");

        assertThat(teacher.get("/data").statusCode()).isEqualTo(403);
        // Fetch the signed-in session's real CSRF token so POSTs pass CSRF and hit controller authorization (403)
        HttpResponse<String> csrfResp = teacher.get("/_test/csrf");
        assertThat(csrfResp.statusCode()).isEqualTo(200);
        String csrf = csrfResp.body().trim();
        assertThat(csrf).isNotBlank();

        assertThat(teacher.post("/data/run", Map.of("_csrf", csrf, "sql", "SELECT 1 AS n")).statusCode()).isEqualTo(403);
        assertThat(teacher.post("/data/export.csv", Map.of("_csrf", csrf, "sql", "SELECT 1 AS n")).statusCode())
                .isEqualTo(403);
        assertThat(teacher.post("/data/saved", Map.of("_csrf", csrf, "title", "x", "sql", "SELECT 1 AS n")).statusCode())
                .isEqualTo(403);
        assertThat(teacher.post("/data/saved/1/delete", Map.of("_csrf", csrf)).statusCode()).isEqualTo(403);

        // Confirm the controller's own FERPA audit interceptor recorded the 403 refusal
        Awaitility.await().atMost(Duration.ofSeconds(15))
                .until(() -> accessActions("/data/run").stream()
                        .anyMatch(r -> r.equals("ran_data_workspace_query|403|" + teacherUserId)));
    }

    @Test
    void rolesReportingSplitRegistersWorkspaceOnReportingAndWebButExcludesWorker() {
        // Dedicated roles=reporting node: DataWorkspaceController IS registered, WEB-only beans are NOT.
        try (AnnotationConfigApplicationContext reportingCtx = roleContext("reporting")) {
            assertThat(reportingCtx.containsBean("dataWorkspaceMarker")).isTrue();
            assertThat(reportingCtx.containsBean("webOnlyMarker")).isFalse();
        }
        // Standard roles=web node: BOTH are registered.
        try (AnnotationConfigApplicationContext webCtx = roleContext("web")) {
            assertThat(webCtx.containsBean("dataWorkspaceMarker")).isTrue();
            assertThat(webCtx.containsBean("webOnlyMarker")).isTrue();
        }
        // Default roles=all node: BOTH are registered.
        try (AnnotationConfigApplicationContext allCtx = roleContext("all")) {
            assertThat(allCtx.containsBean("dataWorkspaceMarker")).isTrue();
            assertThat(allCtx.containsBean("webOnlyMarker")).isTrue();
        }
        // Non-reporting roles=worker node: NEITHER is registered.
        try (AnnotationConfigApplicationContext workerCtx = roleContext("worker")) {
            assertThat(workerCtx.containsBean("dataWorkspaceMarker")).isFalse();
            assertThat(workerCtx.containsBean("webOnlyMarker")).isFalse();
        }
    }

    @Test
    void ferpaSweepAndCopyHygienePassForDataWorkspaceAssets() throws IOException {
        AccessLogRouteSweep.assertNoViolations(handlerMapping);

        Path template = Path.of("src/main/jte/dataworkspace/index.jte");
        Path script = Path.of("src/main/resources/static/js/data_workspace.js");
        String jte = Files.readString(template);
        String js = Files.readString(script);

        assertThat(jte).doesNotContain("<svg").doesNotContain("onclick=").doesNotContain("onsubmit=");
        assertThat(js).doesNotContain("http://").doesNotContain("https://");

        for (String word : BANNED_WORDS) {
            assertThat(jte.toLowerCase(Locale.ROOT)).as("index.jte banned word " + word)
                    .doesNotContain(word.toLowerCase(Locale.ROOT));
            assertThat(js.toLowerCase(Locale.ROOT)).as("data_workspace.js banned word " + word)
                    .doesNotContain(word.toLowerCase(Locale.ROOT));
        }
    }

    // ---- helpers -----------------------------------------------------------------------------------

    private static AnnotationConfigApplicationContext roleContext(String roles) {
        AnnotationConfigApplicationContext ctx = new AnnotationConfigApplicationContext();
        ctx.getEnvironment().getPropertySources().addFirst(
                new MapPropertySource("test-roles", Map.of("hydrogen.roles", roles)));
        ctx.register(RoleSplitProbeConfig.class);
        ctx.refresh();
        return ctx;
    }

    @Configuration(proxyBeanMethods = false)
    static class RoleSplitProbeConfig {
        @Bean
        @ConditionalOnDataWorkspaceRole
        String dataWorkspaceMarker() {
            return "data-workspace";
        }

        @Bean
        @ConditionalOnHydrogenRole(HydrogenRole.WEB)
        String webOnlyMarker() {
            return "web-only";
        }
    }

    private static long extractQueryId(String location) {
        Matcher m = Pattern.compile("savedQueryId=(\\d+)").matcher(location);
        assertThat(m.find()).as("savedQueryId in " + location).isTrue();
        return Long.parseLong(m.group(1));
    }

    private static String extractCsrf(String html) {
        Matcher m = Pattern.compile("name=\"_csrf\"[^>]*value=\"([^\"]+)\"").matcher(html);
        assertThat(m.find()).as("CSRF input in HTML").isTrue();
        return m.group(1);
    }

    private final class Browser {
        private final String clientIp;
        private final Map<String, String> cookies = new LinkedHashMap<>();
        private final HttpClient http = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();

        Browser(String clientIp) {
            this.clientIp = clientIp;
        }

        void signInWithOtp(String email) throws Exception {
            HttpResponse<String> signInPage = get("/sign-in");
            assertThat(signInPage.statusCode()).isEqualTo(200);
            HttpResponse<String> requested = post("/sign-in/email", Map.of(
                    "_csrf", extractCsrf(signInPage.body()),
                    "email", email));
            assertThat(requested.statusCode()).isEqualTo(200);
            String code = OTP_CODES.get(email.toLowerCase(Locale.ROOT));
            assertThat(code).isNotBlank();
            HttpResponse<String> verified = post("/sign-in/email/verify", Map.of(
                    "_csrf", extractCsrf(requested.body()),
                    "email", email,
                    "code", code));
            assertThat(verified.statusCode()).isEqualTo(302);
        }

        HttpResponse<String> get(String path) throws Exception {
            return getWithExtraCookie(path, null);
        }

        HttpResponse<String> getWithExtraCookie(String path, String extraCookie) throws Exception {
            HttpRequest.Builder req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                    .header("X-Forwarded-Host", "dw-web.test")
                    .header("X-Forwarded-For", clientIp)
                    .header("Accept", "text/html");
            addCookies(req, extraCookie);
            HttpResponse<String> resp = http.send(req.build(), HttpResponse.BodyHandlers.ofString());
            storeCookies(resp);
            return resp;
        }

        HttpResponse<String> post(String path, Map<String, String> form) throws Exception {
            StringBuilder body = new StringBuilder();
            form.forEach((k, v) -> body.append(body.isEmpty() ? "" : "&")
                    .append(URLEncoder.encode(k, StandardCharsets.UTF_8))
                    .append('=')
                    .append(URLEncoder.encode(v, StandardCharsets.UTF_8)));
            HttpRequest.Builder req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                    .header("X-Forwarded-Host", "dw-web.test")
                    .header("X-Forwarded-For", clientIp)
                    .header("Accept", "text/html")
                    .header("Content-Type", "application/x-www-form-urlencoded")
                    .POST(HttpRequest.BodyPublishers.ofString(body.toString()));
            addCookies(req, null);
            HttpResponse<String> resp = http.send(req.build(), HttpResponse.BodyHandlers.ofString());
            storeCookies(resp);
            return resp;
        }

        private void addCookies(HttpRequest.Builder req, String extraCookie) {
            List<String> parts = new ArrayList<>();
            cookies.forEach((k, v) -> parts.add(k + "=" + v));
            if (extraCookie != null && !extraCookie.isBlank()) {
                parts.add(extraCookie);
            }
            if (!parts.isEmpty()) {
                req.header("Cookie", String.join("; ", parts));
            }
        }

        private void storeCookies(HttpResponse<?> resp) {
            for (String header : resp.headers().allValues("Set-Cookie")) {
                String pair = header.split(";", 2)[0];
                int eq = pair.indexOf('=');
                if (eq > 0) {
                    String name = pair.substring(0, eq).trim();
                    String val = pair.substring(eq + 1).trim();
                    if (val.isEmpty() || header.contains("Max-Age=0")) {
                        cookies.remove(name);
                    } else {
                        cookies.put(name, val);
                    }
                }
            }
        }
    }

    private static List<String> accessActions(String path) throws SQLException {
        try (Connection c = DriverManager.getConnection(
                        jdbcUrl(dbDistrict), SharedSqlServer.username(), SharedSqlServer.password());
                var ps = c.prepareStatement(
                        "SELECT action, http_status, user_id FROM dbo.access_log_entries WHERE path = ?")) {
            ps.setString(1, path);
            List<String> rows = new ArrayList<>();
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    rows.add(rs.getString(1) + "|" + rs.getInt(2) + "|" + rs.getString(3));
                }
            }
            return rows;
        }
    }

    private static long insertUser(String email, String displayName) throws SQLException {
        execute("INSERT INTO dbo.users (email, display_name, status) VALUES (N'"
                + email + "', N'" + displayName + "', N'active')");
        return queryLong("SELECT id FROM dbo.users WHERE email = N'" + email + "'");
    }

    private static void assignRole(long userId, String roleKey, Long schoolId) throws SQLException {
        execute("INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id) "
                + "SELECT " + userId + ", id, " + (schoolId == null ? "NULL" : schoolId)
                + " FROM dbo.roles WHERE role_key = N'" + roleKey + "'");
    }

    private static long insertStudent(long schoolId, String sisId, String firstName, String lastName, String grade)
            throws SQLException {
        String escFirst = firstName.replace("'", "''");
        String escLast = lastName.replace("'", "''");
        execute("INSERT INTO dbo.students (school_id, sis_id, first_name, last_name, grade_level, status) VALUES ("
                + schoolId + ", N'" + sisId + "', N'" + escFirst + "', N'" + escLast + "', N'" + grade + "', N'active')");
        return queryLong("SELECT id FROM dbo.students WHERE sis_id = N'" + sisId + "'");
    }

    private static void insertEnrollment(long studentId, long schoolId) throws SQLException {
        execute("INSERT INTO dbo.enrollments (student_id, school_id, school_year_id, start_date, grade_level, is_primary) "
                + "VALUES (" + studentId + ", " + schoolId + ", " + schoolYearId + ", '2026-09-01', N'10', 1)");
    }

    private static long queryLong(String sql) throws SQLException {
        try (Connection c = DriverManager.getConnection(
                        jdbcUrl(dbDistrict), SharedSqlServer.username(), SharedSqlServer.password());
                Statement s = c.createStatement();
                ResultSet rs = s.executeQuery(sql)) {
            rs.next();
            return rs.getLong(1);
        }
    }

    private static void execute(String sql) throws SQLException {
        try (Connection c = DriverManager.getConnection(
                        jdbcUrl(dbDistrict), SharedSqlServer.username(), SharedSqlServer.password());
                Statement s = c.createStatement()) {
            s.execute(sql);
        }
    }

    private static String jdbcUrl(String database) {
        return SharedSqlServer.jdbcUrl(database);
    }

    private static TenantDescriptor district() {
        return new TenantDescriptor("dw-web", "Lakeshore Schools", Set.of("dw-web.test"),
                jdbcUrl(dbDistrict), null, SharedSqlServer.username(), SharedSqlServer.password(),
                null, null, TenantDescriptor.STATUS_ACTIVE);
    }

    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration(excludeName = "org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration")
    @Import({
        HydrogenSecurityConfig.class,
        HydrogenSessionConfig.class,
        SignInController.class,
        DataWorkspaceDomainConfig.class,
        DataWorkspaceWeb.class,
        DataWorkspaceController.class,
        PrivacyBlurController.class,
        PrivacyBlurFilter.class,
        AccessLogWebConfig.class,
        AccessLogRepository.class,
        TestCsrfController.class
    })
    static class TestApp {

        @Bean(destroyMethod = "close")
        TenantPoolManager tenantPoolManager() {
            testPools = new TenantPoolManager(16, 4);
            return testPools;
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
        OpsDataSourceProvider opsDataSourceProvider() {
            return OpsDataSourceProvider.multi(new DriverManagerDataSource(
                    jdbcUrl(dbOps), SharedSqlServer.username(), SharedSqlServer.password()));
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
            return (slug, email, code) -> OTP_CODES.put(email.toLowerCase(Locale.ROOT), code);
        }
    }

    @org.springframework.web.bind.annotation.RestController
    static class TestCsrfController {
        @org.springframework.web.bind.annotation.GetMapping("/_test/csrf")
        String csrf() {
            var token = org.hydrogen.web.security.TemplateSecurity.csrf();
            return token == null ? "" : token.token();
        }
    }
}
