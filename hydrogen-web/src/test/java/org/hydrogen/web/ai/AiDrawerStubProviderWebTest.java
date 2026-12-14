package org.hydrogen.web.ai;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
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
import org.hydrogen.db.migration.HydrogenMigrator;
import org.hydrogen.db.ops.OpsDataSourceProvider;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.db.tenancy.TenantRegistry;
import org.hydrogen.db.test.SharedSqlServer;
import org.hydrogen.domain.ai.AiAssistantService;
import org.hydrogen.domain.audit.AccessLogRepository;
import org.hydrogen.domain.auth.OtpDelivery;
import org.hydrogen.domain.roles.RoleRepository;
import org.hydrogen.domain.roles.RoleService;
import org.hydrogen.spi.AiProvider;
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
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * Full Spring MVC + Spring Security + SSE integration test for {@link AiDrawerController} with a stub
 * {@link AiProvider} bean: verifies admin ZDR toggle, {@code POST /ai/conversations} CSRF, SSE stream
 * headers ({@code text/event-stream}, {@code Cache-Control: private, no-store}, {@code X-Accel-Buffering: no}),
 * {@code sis_ai_mode = 1} restricted plan isolation, and User A vs User B conversation isolation.
 */
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@SpringBootTest(
        classes = AiDrawerStubProviderWebTest.TestApp.class,
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "spring.flyway.enabled=false",
            "spring.main.banner-mode=off",
            "hydrogen.auth.session.secure-cookie=false",
            "hydrogen.auth.otp.max-per-email=50",
            "hydrogen.auth.otp.max-per-ip=100",
            "spring.autoconfigure.exclude=org.springframework.boot.session.jdbc.autoconfigure.JdbcSessionAutoConfiguration"
        })
class AiDrawerStubProviderWebTest {

    private static final String HOST = "ai-stub.test";
    private static final String MASTER_KEY = Base64.getEncoder()
            .encodeToString("abcdef0123456789abcdef0123456789".getBytes(StandardCharsets.US_ASCII));

    static final Map<String, String> OTP_CODES = new ConcurrentHashMap<>();

    private static String db;
    private static String dbOps;
    private static TenantPoolManager testPools;

    @Value("${local.server.port}")
    int port;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("hydrogen.auth.secret-key", () -> MASTER_KEY);
    }

    @BeforeAll
    static void migrateAndSeed() throws Exception {
        db = SharedSqlServer.createDatabase("m4_ai_web_stub");
        dbOps = SharedSqlServer.createDatabase("m4_ai_web_stub_ops");
        HydrogenMigrator migrator = new HydrogenMigrator();
        migrator.migrateAllDistricts(List.of(district()), 1);
        migrator.migrateOps(new DriverManagerDataSource(
                SharedSqlServer.jdbcUrl(dbOps), SharedSqlServer.username(), SharedSqlServer.password()));

        execute(db, """
                INSERT INTO dbo.districts (slug, name) VALUES (N'ai-stub', N'Stub AI District');
                INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current)
                    VALUES (N'2026-27', '2026-08-25', '2027-06-12', 1);
                INSERT INTO dbo.schools (district_id, name) VALUES (1, N'North High');
                INSERT INTO dbo.users (email, display_name) VALUES
                    (N'admin@stub.test', N'Dana Admin'),
                    (N'sped@stub.test', N'Sam SpEd'),
                    (N'reg@stub.test', N'Riley Registrar');
                INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id)
                    SELECT 1, id, NULL FROM dbo.roles WHERE role_key = N'district_admin';
                INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id)
                    SELECT 2, id, NULL FROM dbo.roles WHERE role_key = N'sped_director';
                INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id)
                    SELECT 3, id, 1 FROM dbo.roles WHERE role_key = N'registrar';

                INSERT INTO dbo.students (school_id, sis_id, first_name, last_name, grade_level, status)
                    VALUES (1, N'STUB-101', N'Maya', N'Rivera', N'11', N'active');
                INSERT INTO dbo.enrollments (student_id, school_id, school_year_id, start_date, is_primary, enrollment_role, fte)
                    VALUES (1, 1, 1, '2026-09-01', 1, N'home', 1.00);
                INSERT INTO dbo.support_plans (student_id, school_id, plan_type, status, effective_on, primary_disability_code, lre_code)
                    VALUES (1, 1, N'iep', N'active', '2026-09-01', N'13', N'01');
                INSERT INTO dbo.plan_clinical_notes (support_plan_id, student_id, note_type, title, body_ciphertext, kek_version, author_user_id)
                    VALUES (1, 1, N'psych_eval', N'Confidential Psych', N'aes256gcm:v1:cipher', N'kek-v1', 2);
                """);
    }

    @AfterAll
    static void cleanup() {
        if (testPools != null) {
            testPools.close();
            testPools = null;
        }
        SharedSqlServer.dropDatabaseQuietly(db);
        SharedSqlServer.dropDatabaseQuietly(dbOps);
    }

    @Test
    void adminEnablesVerifiedZdrAndUsersStreamScopedAiConversationsWithoutCrossUserLeaks() throws Exception {
        Browser admin = new Browser("198.51.100.21");
        admin.signInWithOtp("admin@stub.test");

        Browser sped = new Browser("198.51.100.22");
        sped.signInWithOtp("sped@stub.test");

        Browser registrar = new Browser("198.51.100.23");
        registrar.signInWithOtp("reg@stub.test");

        // Non-admin cannot open /district/ai-settings -> 403.
        assertThat(registrar.get("/district/ai-settings").statusCode()).isEqualTo(403);

        // Before admin enables AI, POST /ai/conversations fails closed with 503.
        String spedCsrf0 = extractCsrf(sped.get("/ai").body());
        assertThat(sped.post("/ai/conversations", Map.of("_csrf", spedCsrf0, "prompt", "Hello")).statusCode())
                .isEqualTo(503);

        // Admin cannot enable AI for a provider that is not installed -> 503, whatever the form claims.
        HttpResponse<String> settingsPage = admin.get("/district/ai-settings");
        assertThat(settingsPage.body()).doesNotContain("name=\"zdrStatus\"");
        String adminCsrf = extractCsrf(settingsPage.body());
        assertThat(admin.post(
                        "/district/ai-settings",
                        Map.of(
                                "_csrf", adminCsrf,
                                "enabled", "true",
                                "providerId", "no-such-provider",
                                "zdrStatus", "verified_none"))
                .statusCode()).isEqualTo(503);

        // The district ZDR status is read from the installed provider, never from the form: a posted
        // "unverified" changes nothing, and a posted "verified_none" proves nothing.
        HttpResponse<String> enabledResp = admin.post(
                "/district/ai-settings",
                Map.of(
                        "_csrf", adminCsrf,
                        "enabled", "true",
                        "providerId", "stub-web-zdr",
                        "awsRegion", "us-east-1",
                        "zdrStatus", "unverified"));
        assertThat(enabledResp.statusCode()).isEqualTo(303);
        assertThat(queryString("SELECT zdr_status FROM dbo.ai_district_settings WHERE id = 1"))
                .isEqualTo("verified_none");

        // SpEd director posts deferred question that triggers tool lookup on restricted.plan_details_v,
        // then streams via GET /ai/conversations/{id}/stream!
        HttpResponse<String> spedDrawer = sped.get("/ai");
        assertThat(spedDrawer.statusCode()).isEqualTo(200);
        assertThat(spedDrawer.body()).contains("data-ai-prompt-form");
        String spedCsrf = extractCsrf(spedDrawer.body());

        HttpResponse<String> created = sped.post(
                "/ai/conversations",
                Map.of("_csrf", spedCsrf, "prompt", "Check restricted clinical count", "defer", "true"));
        assertThat(created.statusCode()).isEqualTo(303);
        long convId = Long.parseLong(created.headers().firstValue("X-Conversation-Id").orElseThrow());

        HttpResponse<String> sse = sped.getSse("/ai/conversations/" + convId + "/stream");
        assertThat(sse.statusCode()).isEqualTo(200);
        assertThat(sse.headers().firstValue("Content-Type"))
                .hasValueSatisfying(v -> assertThat(v).startsWith("text/event-stream"));
        assertThat(sse.headers().firstValue("Cache-Control")).hasValue("private, no-store");
        assertThat(sse.headers().firstValue("X-Accel-Buffering")).hasValue("no");
        assertThat(sse.body())
                .contains("event:token")
                .contains("not available to Ask AI")
                .doesNotContain("event:provenance")
                .doesNotContain("Unexpected leak")
                .contains("event:done")
                .contains("data:[DONE]");
        // The stream is per-user data: shared caches must key it on the session cookie.
        assertThat(sse.headers().allValues("Vary")).anySatisfy(v -> assertThat(v).containsIgnoringCase("Cookie"));

        // Registrar (User B) CANNOT view or stream SpEd Director's (User A) conversation -> 404!
        assertThat(registrar.get("/ai?conversationId=" + convId).statusCode()).isEqualTo(404);
        HttpResponse<String> refusedStream = registrar.getSse("/ai/conversations/" + convId + "/stream");
        assertThat(refusedStream.statusCode()).isEqualTo(404);
        assertThat(refusedStream.headers().allValues("Vary")).anySatisfy(v -> assertThat(v).containsIgnoringCase("Cookie"));
    }

    // ---- Test client & setup ----------------------------------------------------------------------------

    private static String extractCsrf(String html) {
        Matcher m = Pattern.compile("name=\"_csrf\"[^>]*value=\"([^\"]+)\"").matcher(html);
        assertThat(m.find()).as("CSRF hidden input").isTrue();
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
            HttpResponse<String> page = get("/sign-in");
            HttpResponse<String> requested =
                    post("/sign-in/email", Map.of("_csrf", extractCsrf(page.body()), "email", email));
            String code = OTP_CODES.get(email.toLowerCase(Locale.ROOT));
            HttpResponse<String> verified = post(
                    "/sign-in/email/verify",
                    Map.of("_csrf", extractCsrf(requested.body()), "email", email, "code", code));
            assertThat(verified.statusCode()).isEqualTo(302);
        }

        HttpResponse<String> get(String path) throws Exception {
            return sendGet(path, "text/html");
        }

        HttpResponse<String> getSse(String path) throws Exception {
            return sendGet(path, "text/event-stream");
        }

        private HttpResponse<String> sendGet(String path, String accept) throws Exception {
            HttpRequest.Builder req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                    .header("X-Forwarded-Host", HOST)
                    .header("X-Forwarded-For", clientIp)
                    .header("Accept", accept);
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

    private static String queryString(String sql) throws SQLException {
        try (Connection c = DriverManager.getConnection(
                        SharedSqlServer.jdbcUrl(db), SharedSqlServer.username(), SharedSqlServer.password());
                Statement s = c.createStatement();
                java.sql.ResultSet rs = s.executeQuery(sql)) {
            rs.next();
            return rs.getString(1);
        }
    }

    private static void execute(String database, String sql) throws SQLException {
        try (Connection c = DriverManager.getConnection(
                        SharedSqlServer.jdbcUrl(database), SharedSqlServer.username(), SharedSqlServer.password());
                Statement s = c.createStatement()) {
            s.execute(sql);
        }
    }

    private static TenantDescriptor district() {
        return new TenantDescriptor(
                "ai-stub",
                "Stub AI District",
                Set.of(HOST),
                SharedSqlServer.jdbcUrl(db),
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
        RoleRepository.class,
        RoleService.class,
        AiAssistantService.class,
        AiDrawerController.class,
        PrivacyBlurController.class,
        PrivacyBlurFilter.class,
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

        @Bean
        AiProvider stubVerifiedAiProvider() {
            return new AiProvider() {
                @Override
                public String providerId() {
                    return "stub-web-zdr";
                }

                @Override
                public ZdrStatus zdrStatus() {
                    return ZdrStatus.VERIFIED;
                }

                @Override
                public AiResponse complete(AiRequest request) {
                    if (!request.userPrompt().contains("TOOL_RESULT:")) {
                        return new AiResponse(
                                "{\"tool\":\"run_query\",\"sql\":\"SELECT sis_id FROM restricted.plan_details_v\"}",
                                25,
                                18);
                    }
                    boolean refused = request.userPrompt().contains("\"ok\":false");
                    return new AiResponse(
                            refused ? "The clinical view is not available to Ask AI." : "Unexpected leak!",
                            30,
                            12);
                }
            };
        }
    }
}
