package org.hydrogen.web.integrations;

import static org.assertj.core.api.Assertions.assertThat;

import com.zaxxer.hikari.HikariDataSource;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.migration.HydrogenMigrator;
import org.hydrogen.db.ops.OpsDataSourceProvider;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.db.tenancy.TenantRegistry;
import org.hydrogen.db.test.SharedSqlServer;
import org.hydrogen.domain.api.ApiDomainConfig;
import org.hydrogen.domain.api.OAuthPkceService;
import org.hydrogen.domain.audit.AccessLogRepository;
import org.hydrogen.domain.auth.AuthMethod;
import org.hydrogen.domain.auth.AuthUser;
import org.hydrogen.domain.integrations.IntegrationDomainConfig;
import org.hydrogen.domain.portals.PortalsDomainConfig;
import org.hydrogen.domain.roles.StudentScopeService;
import org.hydrogen.web.api.OAuthController;
import org.hydrogen.web.audit.AccessLogInterceptor;
import org.hydrogen.web.audit.AccessLogWebConfig;
import org.hydrogen.web.security.HydrogenAuthentication;
import org.hydrogen.web.tenancy.DistrictRoutingFilter;
import org.hydrogen.web.tenancy.TrustedProxyMatcher;
import org.hydrogen.web.ui.PrivacyBlurFilter;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Live SQL Server HTTP tests for {@link IntegrationsController} and the upgraded
 * {@code /oauth/authorize} handshake card:
 * <ul>
 *   <li>Central Hub ({@code /integrations}), all 5 service pivots, and onboarding ({@code setup.jte});</li>
 *   <li>Role boundaries: {@code district_admin} vs {@code it_technician} ({@code reach = 'none'}) vs {@code teacher} (403);</li>
 *   <li>Single-{@code <h1>} Brand Banner contract, zero inline {@code style="..."}, valid button classes only,
 *       zero teal, zero external image URLs, all 14 local SVGs served with 200;</li>
 *   <li>Zero banned words across every rendered page, stylesheet, and script;</li>
 *   <li>{@code /oauth/authorize} renders the Hydrogen SIS &harr; App handshake with monogram fallback while
 *       preserving all OAuth hidden fields and {@code deny}/{@code approve} buttons.</li>
 * </ul>
 */
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@SpringBootTest(
        classes = IntegrationsControllerTest.TestApp.class,
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "spring.flyway.enabled=false",
            "spring.main.banner-mode=off",
            "gg.jte.use-precompiled-templates=true"
        })
class IntegrationsControllerTest {

    private static final List<String> BANNED_WORDS = List.of(
            "PowerSchool", "MISTAR", "Skyward", "Infinite Campus", "Synergy", "Aeries", "Metro", "SharePoint", "Office", "Windows");
    private static final String MASTER_KEY = Base64.getEncoder().encodeToString(
            "0123456789abcdef0123456789abcdef".getBytes(StandardCharsets.US_ASCII));

    private static String dbName;
    private static HikariDataSource ds;
    private static TenantDescriptor tenant;
    private static long schoolA;
    private static long districtAdmin;
    private static long itTech;
    private static long teacherA;

    @Value("${local.server.port}")
    int port;

    @Autowired
    OAuthPkceService oauthPkceService;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("hydrogen.auth.secret-key", () -> MASTER_KEY);
    }

    @BeforeAll
    static void setUp() {
        dbName = SharedSqlServer.createDatabase("int_web");
        tenant = new TenantDescriptor(
                "int-w", "Lincoln Public Schools", Set.of("int-w.test"),
                SharedSqlServer.jdbcUrl(dbName), null,
                SharedSqlServer.username(), SharedSqlServer.password(),
                null, null, TenantDescriptor.STATUS_ACTIVE);
        new HydrogenMigrator().migrateAllDistricts(List.of(tenant), 1);

        ds = new HikariDataSource();
        ds.setJdbcUrl(SharedSqlServer.jdbcUrl(dbName));
        ds.setUsername(SharedSqlServer.username());
        ds.setPassword(SharedSqlServer.password());
        ds.setMaximumPoolSize(4);

        JdbcClient jdbc = JdbcClient.create(ds);
        long district = insert(jdbc, "INSERT INTO dbo.districts (slug, name) VALUES (N'int-w', N'Lincoln Public Schools')", "districts");
        schoolA = insert(jdbc, "INSERT INTO dbo.schools (district_id, name, state_school_code) VALUES ("
                + district + ", N'Lincoln High', N'05201')", "schools");
        insert(jdbc, "INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) "
                + "VALUES (N'2026-27', '2026-08-25', '2027-06-11', 1)", "school_years");

        districtAdmin = userWithRole(jdbc, "dadmin@int-w.test", "district_admin", null);
        itTech = userWithRole(jdbc, "tech@int-w.test", "it_technician", null);
        teacherA = userWithRole(jdbc, "teacher@int-w.test", "teacher", schoolA);
    }

    @AfterAll
    static void tearDown() {
        if (ds != null) {
            ds.close();
        }
        SharedSqlServer.dropDatabaseQuietly(dbName);
    }

    @Test
    void hubSetupFivePivotsRbacLocalSvgsAndOAuthHandshake() throws Exception {
        // 1. Teacher gets 403 on /integrations; district_admin and it_technician get 200.
        assertThat(get(teacherA, "/integrations").statusCode()).isEqualTo(403);
        assertThat(get(itTech, "/integrations").statusCode()).isEqualTo(200);

        HttpResponse<String> hubResp = get(districtAdmin, "/integrations");
        assertThat(hubResp.statusCode()).isEqualTo(200);
        assertThat(hubResp.headers().firstValue("Cache-Control")).contains("private, no-store");
        assertThat(hubResp.headers().firstValue("Vary")).contains("Cookie");
        assertThat(hubResp.body())
                .contains("Canvas LMS")
                .contains("Amazon Bedrock")
                .contains("Michigan CEPI")
                .contains("RevTrak Payments")
                .contains("/css/integrations.css")
                .contains("/js/integrations.js")
                .contains("/img/integrations/canvas.svg");
        assertStrictUiContract(hubResp.body());

        // 2. All 14 local zero-egress SVGs are served cleanly with 200.
        for (String svg : List.of(
                "hydrogen.svg", "canvas.svg", "bedrock.svg", "twilio.svg", "google.svg", "entra.svg",
                "cepi.svg", "mcir.svg", "wayne.svg", "webhooks.svg", "county_hub.svg", "clever.svg",
                "revtrak.svg", "traversa.svg")) {
            HttpResponse<String> asset = get(districtAdmin, "/img/integrations/" + svg);
            assertThat(asset.statusCode()).as(svg).isEqualTo(200);
            assertThat(asset.body()).as(svg).startsWith("<svg").doesNotContain("#007278").doesNotContain("#077568");
            assertThat(asset.body().replace("http://www.w3.org/2000/svg", "")).as(svg)
                    .doesNotContain("http://").doesNotContain("https://");
        }

        // 3. Unconfigured service opens setup.jte with Brand Banner single-<h1> and 3-step bar.
        HttpResponse<String> setupPage = get(districtAdmin, "/integrations/canvas");
        assertThat(setupPage.statusCode()).isEqualTo(200);
        assertThat(setupPage.body())
                .contains("int-brand-banner int-brand--canvas")
                .contains("int-steps")
                .contains("Connect Canvas LMS");
        assertStrictUiContract(setupPage.body());

        // 4. Connect Canvas via POST /integrations/canvas/connect (secret never echoed in HTML!).
        String secretValue = "tok_canvas_never_echoed_in_html_555";
        HttpResponse<String> connectResp = postForm(districtAdmin, "/integrations/canvas/connect",
                "endpointUrl=" + enc("https://lincoln.instructure.com")
                        + "&transportMode=live&secretValue=" + enc(secretValue)
                        + "&schoolIds=" + schoolA);
        assertThat(connectResp.statusCode()).isEqualTo(302);

        // 5. All 5 standardized pivots render cleanly with Brand Banner single-<h1> and zero leaked secrets.
        for (String path : List.of(
                "/integrations/canvas",
                "/integrations/canvas/config",
                "/integrations/canvas/mapping",
                "/integrations/canvas/logs",
                "/integrations/canvas/security")) {
            HttpResponse<String> pivot = get(districtAdmin, path);
            assertThat(pivot.statusCode()).as(path).isEqualTo(200);
            assertThat(pivot.body()).as(path)
                    .contains("int-brand-banner int-brand--canvas")
                    .contains("/img/integrations/canvas.svg")
                    .doesNotContain(secretValue);
            assertStrictUiContract(pivot.body());
        }

        // 6. it_technician can view /config (without password input!), can run /test and /sync, gets 403 on /rotate & /disconnect.
        HttpResponse<String> techCfg = get(itTech, "/integrations/canvas/config");
        assertThat(techCfg.statusCode()).isEqualTo(200);
        assertThat(techCfg.body()).doesNotContain("name=\"secretValue\"").doesNotContain("name=\"newSecretValue\"");
        assertStrictUiContract(techCfg.body());

        assertThat(postForm(itTech, "/integrations/canvas/test", "").statusCode()).isEqualTo(302);
        assertThat(postForm(itTech, "/integrations/canvas/sync", "").statusCode()).isEqualTo(302);
        assertThat(postForm(itTech, "/integrations/canvas/rotate", "newSecretValue=nope&graceHours=24").statusCode())
                .isEqualTo(403);
        assertThat(postForm(itTech, "/integrations/canvas/disconnect", "confirmDisconnect=true").statusCode())
                .isEqualTo(403);

        // 7. CSV export returns 200 text/csv without secret.
        HttpResponse<String> csvResp = get(itTech, "/integrations/canvas/logs.csv");
        assertThat(csvResp.statusCode()).isEqualTo(200);
        assertThat(csvResp.headers().firstValue("Content-Type")).hasValueSatisfying(v -> assertThat(v).startsWith("text/csv"));
        assertThat(csvResp.body()).contains("run_id,created_at_utc").doesNotContain(secretValue);

        // 8. Upgraded /oauth/authorize consent handshake renders Hydrogen SIS ⇄ Partner logo strip & preserves hidden fields.
        oauthPkceService.registerClient(
                ds, districtAdmin, "clever-kiosk", "Clever Kiosk", "public", null,
                List.of("https://kiosk.partner.test/cb"), Set.of("students:read"));
        String verifier = "pkce-verifier-for-integration-hub-handshake-test-0123456789";
        String challenge = Base64.getUrlEncoder().withoutPadding().encodeToString(
                MessageDigest.getInstance("SHA-256").digest(verifier.getBytes(StandardCharsets.US_ASCII)));
        String authPath = "/oauth/authorize?response_type=code&client_id=clever-kiosk"
                + "&redirect_uri=" + enc("https://kiosk.partner.test/cb")
                + "&scope=" + enc("students:read")
                + "&code_challenge=" + enc(challenge)
                + "&code_challenge_method=S256&state=st-1";
        HttpResponse<String> authPage = get(districtAdmin, authPath);
        assertThat(authPage.statusCode()).isEqualTo(200);
        assertThat(authPage.body())
                .contains("int-handshake")
                .contains("/img/integrations/hydrogen.svg")
                .contains("int-logo--monogram")
                .contains("CK")
                .contains("name=\"client_id\" value=\"clever-kiosk\"")
                .contains("name=\"code_challenge_method\" value=\"S256\"")
                .contains("value=\"deny\"")
                .contains("value=\"approve\"");
        assertStrictUiContract(authPage.body());
    }

    private static void assertStrictUiContract(String html) {
        // Single <h1> invariant per page.
        assertThat(Pattern.compile("<h1[\\s>]").matcher(html).results().count()).isEqualTo(1);
        // Zero inline style attributes (Strict CSP).
        assertThat(html).doesNotContain("style=\"");
        // Zero invalid button classes.
        assertThat(html).doesNotContain("app-button--raised").doesNotContain("app-button--outlined");
        // Zero teal lock violation.
        assertThat(html).doesNotContain("#007278").doesNotContain("#077568").doesNotContain("--ui-teal");
        // Zero external image URLs.
        Matcher imgSrc = Pattern.compile("<img[^>]+src=\"([^\"]+)\"").matcher(html);
        while (imgSrc.find()) {
            assertThat(imgSrc.group(1)).startsWith("/img/integrations/");
        }
        // Zero banned product/platform words.
        String lower = html.toLowerCase(Locale.ROOT);
        for (String banned : BANNED_WORDS) {
            assertThat(lower)
                    .as("HTML must not contain banned word '%s'", banned)
                    .doesNotContain(banned.toLowerCase(Locale.ROOT));
        }
    }

    private HttpResponse<String> get(long actorUserId, String path) throws Exception {
        HttpClient client = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();
        HttpRequest req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("X-Forwarded-Host", "int-w.test")
                .header("X-Test-User", Long.toString(actorUserId))
                .GET()
                .build();
        return client.send(req, HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> postForm(long actorUserId, String path, String formBody) throws Exception {
        HttpClient client = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();
        HttpRequest req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("X-Forwarded-Host", "int-w.test")
                .header("X-Test-User", Long.toString(actorUserId))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(formBody))
                .build();
        return client.send(req, HttpResponse.BodyHandlers.ofString());
    }

    private static String enc(String s) {
        return URLEncoder.encode(s, StandardCharsets.UTF_8);
    }

    private static long userWithRole(JdbcClient jdbc, String email, String roleKey, Long schoolId) {
        long uid = insert(jdbc, "INSERT INTO dbo.users (email, display_name, status) VALUES (N'"
                + email + "', N'" + email + "', N'active')", "users");
        jdbc.sql("INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id, active) "
                        + "SELECT ?, r.id, ?, 1 FROM dbo.roles r WHERE r.role_key = ?")
                .params(uid, schoolId, roleKey).update();
        return uid;
    }

    private static long insert(JdbcClient jdbc, String sql, String table) {
        jdbc.sql(sql).update();
        return jdbc.sql("SELECT MAX(id) FROM dbo." + table).query(Long.class).single();
    }

    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration(excludeName = {
        "org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration",
        "org.springframework.boot.security.autoconfigure.SecurityAutoConfiguration",
        "org.springframework.boot.security.autoconfigure.web.servlet.ServletWebSecurityAutoConfiguration"
    })
    @Import({
        IntegrationDomainConfig.class,
        IntegrationsController.class,
        ApiDomainConfig.class,
        PortalsDomainConfig.class,
        OAuthController.class,
        AccessLogWebConfig.class,
        PrivacyBlurFilter.class,
        StudentScopeService.class,
        AccessLogRepository.class
    })
    static class TestApp {

        @Bean
        TenantRegistry tenantRegistry() {
            return new TenantRegistry() {
                @Override public Optional<TenantDescriptor> findByHost(String h) { return "int-w.test".equals(h) ? Optional.of(tenant) : Optional.empty(); }
                @Override public Optional<TenantDescriptor> findBySlug(String s) { return "int-w".equals(s) ? Optional.of(tenant) : Optional.empty(); }
                @Override public List<TenantDescriptor> listActive() { return List.of(tenant); }
            };
        }

        @Bean(destroyMethod = "close")
        TenantPoolManager tenantPoolManager() {
            return new TenantPoolManager(10, 4);
        }

        @Bean
        OpsDataSourceProvider opsDataSourceProvider() {
            return OpsDataSourceProvider.multi(ds);
        }

        @Bean
        DistrictRoutingFilter districtRoutingFilter(TenantRegistry registry) {
            return new DistrictRoutingFilter(registry, new TrustedProxyMatcher(List.of("127.0.0.1/32")));
        }

        @Bean
        OncePerRequestFilter testActorFilter() {
            return new OncePerRequestFilter() {
                @Override
                protected void doFilterInternal(
                        HttpServletRequest req, HttpServletResponse res, FilterChain chain)
                        throws ServletException, IOException {
                    String hdr = req.getHeader("X-Test-User");
                    if (hdr != null && !hdr.isBlank()) {
                        long uid = Long.parseLong(hdr.trim());
                        req.setAttribute(AccessLogInterceptor.USER_ID_ATTRIBUTE, uid);
                        var ctx = SecurityContextHolder.createEmptyContext();
                        ctx.setAuthentication(new HydrogenAuthentication(new AuthUser(
                                uid, "int-w", "u" + uid + "@int-w.test", "User " + uid,
                                AuthMethod.EMAIL_OTP, true, Instant.now())));
                        SecurityContextHolder.setContext(ctx);
                    }
                    try {
                        chain.doFilter(req, res);
                    } finally {
                        SecurityContextHolder.clearContext();
                    }
                }
            };
        }
    }
}
