package org.hydrogen.web.reports;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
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
import org.awaitility.Awaitility;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.migration.HydrogenMigrator;
import org.hydrogen.db.ops.OpsDataSourceProvider;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.db.tenancy.TenantRegistry;
import org.hydrogen.db.test.SharedSqlServer;
import org.hydrogen.domain.audit.AccessLogRepository;
import org.hydrogen.domain.auth.OtpDelivery;
import org.hydrogen.domain.dataworkspace.DataWorkspaceDomainConfig;
import org.hydrogen.domain.reports.BlockReportService;
import org.hydrogen.domain.reports.VisualReportBuilderConfig;
import org.hydrogen.domain.roles.RoleRepository;
import org.hydrogen.domain.roles.RoleService;
import org.hydrogen.web.audit.AccessLogRouteSweep;
import org.hydrogen.web.audit.AccessLogWebConfig;
import org.hydrogen.web.audit.AuditsStudentAccess;
import org.hydrogen.web.security.HydrogenSecurityConfig;
import org.hydrogen.web.security.HydrogenSessionConfig;
import org.hydrogen.web.security.SignInController;
import org.hydrogen.web.tenancy.DistrictRoutingFilter;
import org.hydrogen.web.tenancy.TrustedProxyMatcher;
import org.hydrogen.web.ui.PrivacyBlurController;
import org.hydrogen.web.ui.PrivacyBlurFilter;
import org.hydrogen.web.ui.StaticResourceCachingConfig;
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
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

/**
 * Live SQL Server Spring Boot HTTP integration tests for {@link VisualReportBuilderController}
 * ({@code /reports/builder}):
 * <ul>
 *   <li>{@link AccessLogRouteSweep} and {@code @AuditsStudentAccess(action = "visual_report_builder")};</li>
 *   <li>RBAC ({@code data.query}), CSRF on POSTs, {@code Cache-Control: private, no-store}, {@code Vary: Cookie};</li>
 *   <li>Orbit Flat UI + strict CSP hygiene (single {@code <h1>}, zero inline scripts/styles/handlers/SVG,
 *       zero banned words, zero rounded corners/shadows/gradients/teal in CSS, zero {@code innerHTML}/{@code eval} in JS);</li>
 *   <li>Live {@code sis_query} school-scoped preview, save to {@code dbo.custom_reports} + {@code dbo.visual_report_specs},
 *       and clean AI-JAR-omitted narrative handling.</li>
 * </ul>
 */
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@SpringBootTest(
        classes = VisualReportBuilderWebTest.TestApp.class,
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "spring.flyway.enabled=false",
            "spring.main.banner-mode=off",
            "gg.jte.use-precompiled-templates=true",
            "hydrogen.auth.session.secure-cookie=false",
            "hydrogen.auth.otp.max-per-email=50",
            "hydrogen.auth.otp.max-per-ip=100",
            "spring.autoconfigure.exclude=org.springframework.boot.session.jdbc.autoconfigure.JdbcSessionAutoConfiguration"
        })
class VisualReportBuilderWebTest {

    private static final String HOST = "vrb-web.test";
    private static final String SLUG = "vrb-web";
    private static final String MASTER_KEY = Base64.getEncoder()
            .encodeToString("0123456789abcdef0123456789abcdef".getBytes(StandardCharsets.US_ASCII));
    private static final List<String> BANNED_WORDS = List.of(
            "PowerSchool", "MISTAR", "Skyward", "Infinite Campus", "Synergy", "Aeries",
            "Metro", "SharePoint", "Office", "Windows");

    static final Map<String, String> OTP_CODES = new ConcurrentHashMap<>();

    private static String db;
    private static String dbOps;
    private static DriverManagerDataSource ds;
    private static JdbcClient jdbc;
    private static TenantPoolManager testPools;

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
        db = SharedSqlServer.createDatabase("t209_vrb_web");
        dbOps = SharedSqlServer.createDatabase("t209_vrb_web_ops");
        HydrogenMigrator migrator = new HydrogenMigrator();
        migrator.migrateAllDistricts(List.of(district()), 1);
        migrator.migrateOps(new DriverManagerDataSource(
                SharedSqlServer.jdbcUrl(dbOps), SharedSqlServer.username(), SharedSqlServer.password()));

        ds = new DriverManagerDataSource(
                SharedSqlServer.jdbcUrl(db), SharedSqlServer.username(), SharedSqlServer.password());
        jdbc = JdbcClient.create(ds);

        long districtId = insert(
                "INSERT INTO dbo.districts (slug, name) VALUES (N'" + SLUG + "', N'Summit Valley Schools')");
        long yearId = insert(
                "INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) "
                        + "VALUES (N'2026-27', '2026-08-25', '2027-06-12', 1)");
        long schoolNorth = insert(
                "INSERT INTO dbo.schools (district_id, name) VALUES (" + districtId + ", N'North High')");
        long schoolSouth = insert(
                "INSERT INTO dbo.schools (district_id, name) VALUES (" + districtId + ", N'South High')");

        long adminId = insert(
                "INSERT INTO dbo.users (email, display_name) VALUES (N'dadmin@vrb-web.test', N'Dana Admin')");
        long northAdminId = insert(
                "INSERT INTO dbo.users (email, display_name) VALUES (N'nadmin@vrb-web.test', N'North Principal')");
        long teacherId = insert(
                "INSERT INTO dbo.users (email, display_name) VALUES (N'teacher@vrb-web.test', N'Terry Teacher')");

        assign(adminId, "district_admin", null);
        assign(northAdminId, "school_admin", schoolNorth);
        assign(teacherId, "teacher", schoolNorth);

        long s1 = insert("INSERT INTO dbo.students (school_id, sis_id, first_name, last_name, grade_level, status) "
                + "VALUES (" + schoolNorth + ", N'VRW-N1', N'Maya', N'North', N'10', N'active')");
        long s2 = insert("INSERT INTO dbo.students (school_id, sis_id, first_name, last_name, grade_level, status) "
                + "VALUES (" + schoolSouth + ", N'VRW-S1', N'Owen', N'South', N'11', N'active')");

        jdbc.sql("""
                INSERT INTO dbo.enrollments (student_id, school_id, school_year_id, start_date, is_primary, enrollment_role, fte)
                VALUES (?, ?, ?, '2026-09-01', 1, N'home', 1.00),
                       (?, ?, ?, '2026-09-01', 1, N'home', 1.00)
                """)
                .params(s1, schoolNorth, yearId, s2, schoolSouth, yearId)
                .update();

        jdbc.sql("UPDATE dbo.district_passkey_policies SET require_mfa_for_privileged = 0").update();
    }

    @AfterAll
    static void tearDown() {
        if (testPools != null) {
            testPools.close();
            testPools = null;
        }
        SharedSqlServer.dropDatabaseQuietly(db);
        SharedSqlServer.dropDatabaseQuietly(dbOps);
    }

    @Test
    void routeSweepAndAuditsStudentAccessCoverAllBuilderHandlers() {
        AccessLogRouteSweep.assertNoViolations(handlerMapping);

        int audited = 0;
        for (var entry : handlerMapping.getHandlerMethods().entrySet()) {
            var hm = entry.getValue();
            if (hm.getBeanType().equals(VisualReportBuilderController.class)) {
                AuditsStudentAccess marker =
                        AnnotatedElementUtils.findMergedAnnotation(hm.getMethod(), AuditsStudentAccess.class);
                assertThat(marker)
                        .as("@AuditsStudentAccess on VisualReportBuilderController#%s", hm.getMethod().getName())
                        .isNotNull();
                assertThat(marker.action()).isEqualTo("visual_report_builder");
                audited++;
            }
        }
        assertThat(audited).isEqualTo(4);
    }

    @Test
    void builderPreviewsScopedRowsSavesSpecEnforcesSecurityAndPassesOrbitFlatCspHygiene() throws Exception {
        Browser admin = new Browser("198.51.100.81");
        admin.signInWithOtp("dadmin@vrb-web.test");

        Browser northPrincipal = new Browser("198.51.100.82");
        northPrincipal.signInWithOtp("nadmin@vrb-web.test");

        Browser teacher = new Browser("198.51.100.83");
        teacher.signInWithOtp("teacher@vrb-web.test");

        // Teacher without data.query is forbidden.
        assertThat(teacher.get("/reports/builder").statusCode()).isEqualTo(403);

        // GET /reports/builder
        HttpResponse<String> page = admin.get("/reports/builder");
        assertThat(page.statusCode()).isEqualTo(200);
        assertSecurityHeaders("GET /reports/builder", page);
        assertPageHygiene("GET /reports/builder", page.body());
        assertThat(page.body()).contains("Visual Report Builder").contains("reporting.students_v");

        // Verify static CSS and JS asset hygiene.
        HttpResponse<String> cssResp = admin.get("/css/visual_report_builder.css");
        assertThat(cssResp.statusCode()).isEqualTo(200);
        String cssLower = cssResp.body().toLowerCase(Locale.ROOT);
        assertThat(cssLower)
                .doesNotContain("box-shadow")
                .doesNotContain("text-shadow")
                .doesNotContain("gradient(")
                .doesNotContain("teal")
                .doesNotContain("#008080")
                .doesNotContain("#0d9488")
                .doesNotContain("#14b8a6");
        assertThat(Pattern.compile("border-radius\\s*:\\s*(?!0\\b)\\S").matcher(cssLower).find()).isFalse();

        String islandUrl = org.hydrogen.web.ui.AssetManifest.url("/js/islands/visual_report_builder.js");
        HttpResponse<String> jsResp = admin.get(islandUrl);
        assertThat(jsResp.statusCode()).isEqualTo(200);
        assertThat(jsResp.body())
                .doesNotContain("innerHTML")
                .doesNotContain("outerHTML")
                .doesNotContain("insertAdjacentHTML")
                .doesNotContain("eval(")
                .doesNotContain("new Function");

        // POST without CSRF is rejected with 403.
        assertThat(admin.post("/reports/builder/preview", Map.of("specJson", "{}")).statusCode()).isEqualTo(403);

        String specJson = """
                {
                  "view": "reporting.students_v",
                  "columns": ["school_name"],
                  "filters": [{"column": "status", "operator": "=", "value": "active", "values": []}],
                  "groupBy": ["school_name"],
                  "aggregates": [{"function": "COUNT", "column": "*", "alias": "student_count"}],
                  "orderBy": [{"field": "school_name", "direction": "ASC"}],
                  "limit": 25
                }
                """;

        // Admin preview sees both North High and South High.
        String adminCsrf = extractCsrf(page.body());
        HttpResponse<String> adminPreview = admin.post(
                "/reports/builder/preview",
                Map.of("_csrf", adminCsrf, "specJson", specJson));
        assertThat(adminPreview.statusCode()).isEqualTo(200);
        assertSecurityHeaders("POST /reports/builder/preview", adminPreview);
        assertPageHygiene("POST /reports/builder/preview", adminPreview.body());
        assertThat(adminPreview.body())
                .contains("North High")
                .contains("South High")
                .contains("FROM reporting.students_v");

        // North Principal preview is school-scoped via sis_query to North High only!
        String northCsrf = extractCsrf(northPrincipal.get("/reports/builder").body());
        HttpResponse<String> northPreview = northPrincipal.post(
                "/reports/builder/preview",
                Map.of("_csrf", northCsrf, "specJson", specJson));
        assertThat(northPreview.statusCode()).isEqualTo(200);
        assertThat(northPreview.body()).contains("North High").doesNotContain("South High");

        // Disallowed dbo.students view returns 400 Bad Request cleanly.
        HttpResponse<String> badView = admin.post(
                "/reports/builder/preview",
                Map.of(
                        "_csrf", extractCsrf(adminPreview.body()),
                        "specJson", "{\"view\":\"dbo.students\",\"columns\":[\"id\"],\"limit\":10}"));
        assertThat(badView.statusCode()).isEqualTo(400);
        assertThat(badView.body()).contains("not permitted");

        // Save persists to dbo.custom_reports + dbo.visual_report_specs and redirects 303.
        HttpResponse<String> savedResp = admin.post(
                "/reports/builder/save",
                Map.of(
                        "_csrf", extractCsrf(badView.body()),
                        "title", "Visual School Counts",
                        "description", "Built without writing SQL",
                        "blockKind", "table",
                        "blockTitle", "Counts by School",
                        "sharedWithDistrict", "true",
                        "specJson", specJson));
        assertThat(savedResp.statusCode()).isEqualTo(303);
        String savedLoc = savedResp.headers().firstValue("Location").orElseThrow();
        assertThat(savedLoc).contains("/reports/builder?reportId=").contains("&saved");

        assertThat(jdbc.sql("SELECT COUNT(*) FROM dbo.custom_reports WHERE title = N'Visual School Counts'")
                .query(Long.class)
                .single()).isEqualTo(1L);
        assertThat(jdbc.sql("SELECT COUNT(*) FROM dbo.visual_report_specs")
                .query(Long.class)
                .single()).isEqualTo(1L);

        // Reload saved visual report in builder UI.
        HttpResponse<String> reloaded = admin.get(savedLoc);
        assertThat(reloaded.statusCode()).isEqualTo(200);
        assertThat(reloaded.body()).contains("Visual School Counts").contains("saved");

        // Optional AI narrative endpoint works cleanly with no AI provider JAR installed.
        HttpResponse<String> narrativeResp = admin.post(
                "/reports/builder/narrative",
                Map.of("_csrf", extractCsrf(reloaded.body()), "specJson", specJson, "title", "Visual School Counts"));
        assertThat(narrativeResp.statusCode()).isEqualTo(200);
        assertPageHygiene("POST /reports/builder/narrative", narrativeResp.body());
        assertThat(narrativeResp.body()).contains("unavailable");

        // Verify FERPA access log recorded visual_report_builder entries.
        Awaitility.await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> {
            long logged = jdbc.sql(
                            "SELECT COUNT(*) FROM dbo.access_log_entries WHERE action = N'visual_report_builder'")
                    .query(Long.class)
                    .single();
            assertThat(logged).isGreaterThanOrEqualTo(4L);
        });
    }

    // ---- Assertions & helpers ---------------------------------------------------------------------------

    private static void assertSecurityHeaders(String where, HttpResponse<String> resp) {
        String cacheControl = resp.headers().firstValue("Cache-Control").orElse("");
        assertThat(cacheControl).as(where + " Cache-Control").contains("private").contains("no-store");
        assertThat(resp.headers().allValues("Vary"))
                .as(where + " Vary: Cookie")
                .anyMatch(v -> v.toLowerCase(Locale.ROOT).contains("cookie"));
        String csp = resp.headers().firstValue("Content-Security-Policy").orElse("");
        assertThat(csp).as(where + " Content-Security-Policy").contains("script-src").contains("nonce-");
    }

    private static void assertPageHygiene(String where, String html) {
        assertThat(html.stripLeading()).as(where + " DOCTYPE").startsWith("<!DOCTYPE html>");

        int h1Count = countMatches(Pattern.compile("<h1\\b", Pattern.CASE_INSENSITIVE), html);
        assertThat(h1Count).as(where + " single <h1>").isEqualTo(1);

        assertThat(Pattern.compile("\\sstyle\\s*=", Pattern.CASE_INSENSITIVE).matcher(html).find())
                .as(where + " zero inline style=").isFalse();
        assertThat(Pattern.compile("\\son[a-z]+\\s*=", Pattern.CASE_INSENSITIVE).matcher(html).find())
                .as(where + " zero inline on*= handlers").isFalse();
        assertThat(html.toLowerCase(Locale.ROOT)).as(where + " zero inline <svg>").doesNotContain("<svg");
        assertThat(Pattern.compile("<script(?![^>]*\\bsrc\\s*=)", Pattern.CASE_INSENSITIVE).matcher(html).find())
                .as(where + " zero inline <script>").isFalse();
        assertThat(html)
                .as(where + " external visual_report_builder.js island with CSP nonce")
                .containsPattern("src=\"(/assets/[0-9a-f]{12})?/js/islands/visual_report_builder\\.js\"");
        assertThat(Pattern.compile("<script[^>]*src=\"(/assets/[0-9a-f]{12})?/js/islands/visual_report_builder\\.js\"[^>]*nonce=\"[^\"]+\"")
                .matcher(html).find())
                .as(where + " visual_report_builder.js island carries CSP nonce")
                .isTrue();

        String lower = html.toLowerCase(Locale.ROOT);
        for (String banned : BANNED_WORDS) {
            assertThat(lower).as(where + " must not contain " + banned)
                    .doesNotContain(banned.toLowerCase(Locale.ROOT));
        }
    }

    private static int countMatches(Pattern pattern, String text) {
        Matcher m = pattern.matcher(text);
        int count = 0;
        while (m.find()) {
            count++;
        }
        return count;
    }

    private static String extractCsrf(String html) {
        Matcher m = Pattern.compile("name=\"_csrf\"[^>]*value=\"([^\"]+)\"").matcher(html);
        assertThat(m.find()).as("CSRF hidden input").isTrue();
        return m.group(1);
    }

    private static long insert(String sql) {
        return jdbc.sql("SET NOCOUNT ON; " + sql + "; SELECT CAST(SCOPE_IDENTITY() AS BIGINT);")
                .query(Long.class)
                .single();
    }

    private static void assign(long userId, String roleKey, Long schoolId) {
        jdbc.sql("""
                INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id)
                SELECT ?, id, ? FROM dbo.roles WHERE role_key = ?""")
                .params(userId, schoolId, roleKey)
                .update();
    }

    private static TenantDescriptor district() {
        return new TenantDescriptor(
                SLUG,
                "Summit Valley Schools",
                Set.of(HOST),
                SharedSqlServer.jdbcUrl(db),
                null,
                SharedSqlServer.username(),
                SharedSqlServer.password(),
                null,
                null,
                TenantDescriptor.STATUS_ACTIVE);
    }

    private final class Browser {
        private final String clientIp;
        private final Map<String, String> cookies = new LinkedHashMap<>();
        private final HttpClient http = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();

        Browser(String clientIp) {
            this.clientIp = clientIp;
        }

        void signInWithOtp(String email) throws Exception {
            HttpResponse<String> page = get("/sign-in");
            assertThat(page.statusCode()).isEqualTo(200);
            HttpResponse<String> requested = post(
                    "/sign-in/email", Map.of("_csrf", extractCsrf(page.body()), "email", email));
            assertThat(requested.statusCode()).isEqualTo(200);
            String code = OTP_CODES.get(email.toLowerCase(Locale.ROOT));
            assertThat(code).isNotBlank();
            HttpResponse<String> verified = post(
                    "/sign-in/email/verify",
                    Map.of("_csrf", extractCsrf(requested.body()), "email", email, "code", code));
            assertThat(verified.statusCode()).isEqualTo(302);
        }

        HttpResponse<String> get(String path) throws Exception {
            URI target = path.startsWith("http://") || path.startsWith("https://")
                    ? URI.create(path)
                    : URI.create("http://127.0.0.1:" + port + path);
            HttpRequest.Builder req = HttpRequest.newBuilder(target)
                    .header("X-Forwarded-Host", HOST)
                    .header("X-Forwarded-For", clientIp)
                    .header("Accept", "text/html");
            addCookies(req);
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
                    .header("X-Forwarded-Host", HOST)
                    .header("X-Forwarded-For", clientIp)
                    .header("Accept", "text/html")
                    .header("Content-Type", "application/x-www-form-urlencoded")
                    .POST(HttpRequest.BodyPublishers.ofString(body.toString()));
            addCookies(req);
            HttpResponse<String> resp = http.send(req.build(), HttpResponse.BodyHandlers.ofString());
            storeCookies(resp);
            return resp;
        }

        private void addCookies(HttpRequest.Builder req) {
            if (!cookies.isEmpty()) {
                req.header("Cookie", String.join("; ", cookies.entrySet().stream()
                        .map(e -> e.getKey() + "=" + e.getValue()).toList()));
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

    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration(excludeName = "org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration")
    @Import({
        HydrogenSecurityConfig.class,
        HydrogenSessionConfig.class,
        SignInController.class,
        RoleRepository.class,
        RoleService.class,
        DataWorkspaceDomainConfig.class,
        BlockReportService.class,
        VisualReportBuilderConfig.class,
        VisualReportBuilderController.class,
        PrivacyBlurController.class,
        PrivacyBlurFilter.class,
        StaticResourceCachingConfig.class,
        AccessLogWebConfig.class,
        AccessLogRepository.class
    })
    static class TestApp {

        @Bean(destroyMethod = "close")
        TenantPoolManager tenantPoolManager() {
            testPools = new TenantPoolManager(8, 4);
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
            DataSource ops = new DriverManagerDataSource(
                    SharedSqlServer.jdbcUrl(dbOps), SharedSqlServer.username(), SharedSqlServer.password());
            return OpsDataSourceProvider.multi(ops);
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
            return (district, email, code) -> OTP_CODES.put(email.toLowerCase(Locale.ROOT), code);
        }
    }
}
