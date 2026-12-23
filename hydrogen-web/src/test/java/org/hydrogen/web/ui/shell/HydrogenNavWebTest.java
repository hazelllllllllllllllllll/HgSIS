package org.hydrogen.web.ui.shell;

import static org.assertj.core.api.Assertions.assertThat;

import gg.jte.Content;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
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
import org.hydrogen.core.tenant.TenantContext;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.migration.HydrogenMigrator;
import org.hydrogen.db.ops.OpsDataSourceProvider;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.db.tenancy.TenantRegistry;
import org.hydrogen.db.test.SharedSqlServer;
import org.hydrogen.domain.audit.AccessLogRepository;
import org.hydrogen.domain.auth.OtpDelivery;
import org.hydrogen.domain.home.HomeReachService;
import org.hydrogen.domain.roles.StudentScopeService;
import org.hydrogen.web.audit.AccessLogWebConfig;
import org.hydrogen.web.audit.NonStudentEndpoint;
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
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.stereotype.Controller;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;

/**
 * Verifies the zero-reload navigation engine ({@code /js/hydrogen_nav.js}), shell wiring ({@code b3c_shell.jte}
 * and {@code b3c.css}), strict CSP / copy / FERPA prefetch hygiene, and live authenticated {@code X-Hydrogen-Nav}
 * requests with {@code Cache-Control: private, no-store} and {@code Content-Security-Policy}.
 */
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@SpringBootTest(
        classes = HydrogenNavWebTest.TestApp.class,
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "spring.flyway.enabled=false",
            "spring.main.banner-mode=off",
            "hydrogen.auth.session.secure-cookie=false",
            "hydrogen.auth.otp.max-per-email=50",
            "hydrogen.auth.otp.max-per-ip=100",
            "spring.autoconfigure.exclude=org.springframework.boot.session.jdbc.autoconfigure.JdbcSessionAutoConfiguration"
        })
class HydrogenNavWebTest {

    private static final String HOST = "nav-a.test";
    private static final String MASTER_KEY = Base64.getEncoder().encodeToString(
            "0123456789abcdef0123456789abcdef".getBytes(StandardCharsets.US_ASCII));
    private static final List<String> BANNED_WORDS = List.of(
            "Power" + "School",
            "MIS" + "TAR",
            "Sky" + "ward",
            "Infinite " + "Campus",
            "Syn" + "ergy",
            "Aer" + "ies",
            "Met" + "ro",
            "Share" + "Point",
            "Off" + "ice",
            "Win" + "dows");
    private static final Pattern HEX_COLOR = Pattern.compile("#[0-9a-fA-F]{3,8}\\b");
    private static final Pattern INLINE_STYLE_ATTR = Pattern.compile("\\sstyle\\s*=", Pattern.CASE_INSENSITIVE);
    private static final Pattern INLINE_EVENT_ATTR = Pattern.compile("\\son[a-z]+\\s*=", Pattern.CASE_INSENSITIVE);
    private static final Pattern INLINE_SCRIPT_TAG = Pattern.compile("<script(?![^>]*\\bsrc=)[^>]*>", Pattern.CASE_INSENSITIVE);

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
    static void migrateAndSeed() throws SQLException {
        db = SharedSqlServer.createDatabase("hn_nav_a");
        dbOps = SharedSqlServer.createDatabase("hn_nav_ops");
        HydrogenMigrator migrator = new HydrogenMigrator();
        migrator.migrateAllDistricts(List.of(district()), 1);
        migrator.migrateOps(new DriverManagerDataSource(jdbcUrl(dbOps), SharedSqlServer.username(), SharedSqlServer.password()));

        execute(db, """
                INSERT INTO dbo.districts (slug, name) VALUES (N'nav-a', N'Nav Test District');
                INSERT INTO dbo.schools (district_id, name) VALUES (1, N'Alder Ridge High');
                INSERT INTO dbo.users (email, display_name) VALUES (N'admin@nav.test', N'Dana Admin');
                INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id)
                    SELECT u.id, r.id, NULL FROM dbo.users u, dbo.roles r
                    WHERE u.email = N'admin@nav.test' AND r.role_key = N'district_admin';
                UPDATE dbo.district_passkey_policies SET require_mfa_for_privileged = 0 WHERE id = 1;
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
    void hydrogenNavScriptIsServedAndObeysCspAndCopyHygieneRules() throws Exception {
        Browser browser = new Browser();
        HttpResponse<String> response = browser.get("/js/hydrogen_nav.js", Map.of());
        assertThat(response.statusCode()).isEqualTo(200);

        String js = response.body();
        String diskJs = Files.readString(Path.of("src/main/resources/static/js/hydrogen_nav.js"));
        assertThat(js).isEqualTo(diskJs);

        // Strict CSP & zero dynamic code execution
        assertThat(js)
                .doesNotContain(".style.")
                .doesNotContain("eval(")
                .doesNotContain("new Function")
                .doesNotContain("http://")
                .doesNotContain("https://");

        // Zero banned copy-hygiene words
        assertNoBannedWords("hydrogen_nav.js", js);

        // Public API and core navigation mechanics
        assertThat(js)
                .contains("window.HydrogenNav")
                .contains("navigate: navigate")
                .contains("submitForm: submitForm")
                .contains("prefetch: prefetch")
                .contains("onCleanup: onCleanup")
                .contains("X-Hydrogen-Nav")
                .contains("X-Hydrogen-Prefetch")
                .contains("hydrogen:before-swap")
                .contains("hydrogen:load")
                .contains("popstate")
                .contains("b3c-filter")
                .contains("data-hn-progress")
                .contains("data-no-boost");
    }

    @Test
    void prefetchGuardExplicitlyExcludesFerpaStudentRoutes() throws IOException {
        String js = Files.readString(Path.of("src/main/resources/static/js/hydrogen_nav.js"));

        assertThat(js).contains("function isSafeToPrefetch(");
        for (String ferpaPath : List.of(
                "'/students/'",
                "'/sped/'",
                "'/special-programs/'",
                "'/health/'",
                "'/counseling/'",
                "'/discipline/'",
                "'/portal/'",
                "'/printing/'",
                "'/attendance/sections/'",
                "'/gradebook/sections/'",
                "'/transcripts/'",
                "'/report-cards/'",
                "'/cafeteria/eligibility'",
                "'/fees/waivers'",
                "'studentid='")) {
            assertThat(js).as("FERPA prefetch guard must exclude %s", ferpaPath).contains(ferpaPath);
        }

        // Denylist check must execute before allowlist check inside isSafeToPrefetch
        int fnStart = js.indexOf("function isSafeToPrefetch(");
        int denyCheck = js.indexOf("PREFETCH_DENY_FRAGMENTS", fnStart);
        int allowCheck = js.indexOf("PREFETCH_ALLOW_PREFIXES", fnStart);
        assertThat(fnStart).isGreaterThan(0);
        assertThat(denyCheck).isGreaterThan(fnStart);
        assertThat(allowCheck).isGreaterThan(denyCheck);
    }

    @Test
    void b3cShellTemplateAndCssWireProgressBarAndNavScript() throws IOException {
        String shellJte = Files.readString(Path.of("src/main/jte/layout/b3c_shell.jte"));
        assertThat(shellJte)
                .contains("<div class=\"hn-progress\" data-hn-progress aria-hidden=\"true\"></div>")
                .contains("<script src=\"${org.hydrogen.web.ui.AssetManifest.url(\"/js/hydrogen_nav.js\")}\" defer nonce=\"${cspNonce}\"></script>")
                .contains("href=\"${org.hydrogen.web.ui.AssetManifest.url(\"/css/b3c.css\")}\"")
                .contains("href=\"${org.hydrogen.web.ui.AssetManifest.url(shell.stylesheetPath())}\"")
                .contains("src=\"${org.hydrogen.web.ui.AssetManifest.url(\"/js/hydrogen_shell.js\")}\"")
                .contains("src=\"${org.hydrogen.web.ui.AssetManifest.url(shell.scriptPath())}\"");
        assertThat(INLINE_STYLE_ATTR.matcher(shellJte).find()).isFalse();
        assertThat(INLINE_EVENT_ATTR.matcher(shellJte).find()).isFalse();
        assertThat(INLINE_SCRIPT_TAG.matcher(shellJte).find()).isFalse();
        assertNoBannedWords("b3c_shell.jte", shellJte);

        String css = Files.readString(Path.of("src/main/resources/static/css/b3c.css"));
        int hnStart = css.indexOf(".hn-progress {");
        assertThat(hnStart).isGreaterThan(0);
        String hnBlock = css.substring(hnStart);
        assertThat(hnBlock)
                .contains(".hn-progress.is-loading")
                .contains(".hn-progress.is-done")
                .contains("prefers-reduced-motion: reduce")
                .doesNotContain("gradient")
                .doesNotContain("box-shadow");
        assertThat(HEX_COLOR.matcher(hnBlock).find()).isFalse();
        assertNoBannedWords("b3c.css (.hn-progress)", hnBlock);
    }

    @Test
    void authenticatedSoftNavigationRequestReturnsNoStoreAndCspHeaders() throws Exception {
        Browser admin = signedIn("admin@nav.test");

        HttpResponse<String> response = admin.get("/test-nav/page", Map.of("X-Hydrogen-Nav", "1"));
        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.headers().firstValue("Cache-Control")).hasValue("private, no-store");
        assertThat(response.headers().firstValue("Content-Security-Policy"))
                .isPresent()
                .get()
                .asString()
                .contains("default-src 'self'")
                .contains("script-src 'self' 'nonce-");

        String html = response.body();
        assertThat(html)
                .startsWith("<!DOCTYPE html>")
                .contains("data-hn-progress")
                .containsPattern("<script src=\"(/assets/[0-9a-f]{12})?/js/hydrogen_nav\\.js\" defer nonce=\"")
                .contains("data-b3c-shell")
                .contains("id=\"main-content\"")
                .contains("Nav harness body");
        assertThat(Pattern.compile("<header[\\s>]").matcher(html).results().count()).isEqualTo(1);
        assertThat(Pattern.compile("<h1[\\s>]").matcher(html).results().count()).isEqualTo(1);
        assertNoBannedWords("GET /test-nav/page", html);

        // Fingerprinted core bundle serves over HTTP with 1-year immutable Cache-Control and zero @import waterfall.
        String bundledB3cUrl = org.hydrogen.web.ui.AssetManifest.url("/css/b3c.css");
        assertThat(bundledB3cUrl).matches("^/assets/[0-9a-f]{12}/css/b3c\\.css$");
        HttpResponse<String> bundleResp = admin.get(bundledB3cUrl, Map.of());
        assertThat(bundleResp.statusCode()).isEqualTo(200);
        assertThat(bundleResp.headers().firstValue("Cache-Control"))
                .isPresent()
                .get()
                .asString()
                .contains("max-age=31536000")
                .contains("public")
                .contains("immutable");
        assertThat(bundleResp.body()).doesNotContain("@import").contains(".hn-progress");

        // Mismatched fingerprint fails closed with 404 (never cached as immutable).
        HttpResponse<String> badHashResp = admin.get("/assets/000000000000/css/b3c.css", Map.of());
        assertThat(badHashResp.statusCode()).isEqualTo(404);

        // Authenticated POST with X-Hydrogen-Nav redirects 303 and follow-up GET preserves no-store + CSP.
        String csrf = extractCsrf(html);
        HttpResponse<String> posted = admin.post(
                "/test-nav/action",
                Map.of("_csrf", csrf, "mode", "save"),
                Map.of("X-Hydrogen-Nav", "1"));
        assertThat(posted.statusCode()).isEqualTo(303);
        assertThat(posted.headers().firstValue("Location")).hasValue("/test-nav/page?notice=saved");

        HttpResponse<String> afterPost = admin.get("/test-nav/page?notice=saved", Map.of("X-Hydrogen-Nav", "1"));
        assertThat(afterPost.statusCode()).isEqualTo(200);
        assertThat(afterPost.headers().firstValue("Cache-Control")).hasValue("private, no-store");
        assertThat(afterPost.headers().firstValue("Content-Security-Policy")).isPresent();
        assertThat(afterPost.body()).contains("Saved notice");
    }

    // ---- helpers -------------------------------------------------------------------------------------------

    private static void assertNoBannedWords(String where, String content) {
        String lower = content.toLowerCase(Locale.ROOT);
        for (String banned : BANNED_WORDS) {
            assertThat(lower).as("%s must not contain banned word '%s'", where, banned)
                    .doesNotContain(banned.toLowerCase(Locale.ROOT));
        }
    }

    private static String extractCsrf(String html) {
        Matcher m = Pattern.compile("name=\"_csrf\"\\s+value=\"([^\"]+)\"|value=\"([^\"]+)\"\\s+name=\"_csrf\"").matcher(html);
        assertThat(m.find()).as("CSRF hidden field present").isTrue();
        return m.group(1) != null ? m.group(1) : m.group(2);
    }

    private Browser signedIn(String email) throws Exception {
        Browser browser = new Browser();
        HttpResponse<String> signInPage = browser.get("/sign-in", Map.of());
        assertThat(signInPage.statusCode()).isEqualTo(200);
        String csrf = extractCsrf(signInPage.body());
        OTP_CODES.remove(email.toLowerCase(Locale.ROOT));
        HttpResponse<String> sent = browser.post("/sign-in/email", Map.of("_csrf", csrf, "email", email), Map.of());
        assertThat(sent.statusCode()).isEqualTo(200);
        String code = OTP_CODES.get(email.toLowerCase(Locale.ROOT));
        assertThat(code).as("OTP code for %s", email).isNotBlank();
        HttpResponse<String> done = browser.post("/sign-in/email/verify", Map.of(
                "_csrf", extractCsrf(sent.body()),
                "email", email,
                "code", code), Map.of());
        assertThat(done.statusCode()).isIn(302, 303);
        return browser;
    }

    private final class Browser {
        private final HttpClient client = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();
        private final Map<String, String> cookies = new LinkedHashMap<>();
        private final String clientIp = "198.51.100." + (int) (Math.random() * 200 + 10);

        HttpResponse<String> get(String path, Map<String, String> extraHeaders) throws Exception {
            HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                    .header("X-Forwarded-Host", HOST)
                    .header("X-Forwarded-For", clientIp)
                    .header("Accept", "text/html");
            extraHeaders.forEach(b::header);
            applyCookies(b);
            HttpResponse<String> resp = client.send(b.GET().build(), HttpResponse.BodyHandlers.ofString());
            captureCookies(resp);
            return resp;
        }

        HttpResponse<String> post(String path, Map<String, String> form, Map<String, String> extraHeaders) throws Exception {
            StringBuilder body = new StringBuilder();
            for (var entry : form.entrySet()) {
                if (!body.isEmpty()) {
                    body.append('&');
                }
                body.append(URLEncoder.encode(entry.getKey(), StandardCharsets.UTF_8))
                        .append('=')
                        .append(URLEncoder.encode(entry.getValue(), StandardCharsets.UTF_8));
            }
            HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                    .header("X-Forwarded-Host", HOST)
                    .header("X-Forwarded-For", clientIp)
                    .header("Accept", "text/html")
                    .header("Content-Type", "application/x-www-form-urlencoded");
            extraHeaders.forEach(b::header);
            applyCookies(b);
            HttpResponse<String> resp = client.send(
                    b.POST(HttpRequest.BodyPublishers.ofString(body.toString())).build(),
                    HttpResponse.BodyHandlers.ofString());
            captureCookies(resp);
            return resp;
        }

        private void applyCookies(HttpRequest.Builder b) {
            if (cookies.isEmpty()) {
                return;
            }
            String header = cookies.entrySet().stream()
                    .map(e -> e.getKey() + "=" + e.getValue())
                    .reduce((a, c) -> a + "; " + c)
                    .orElse("");
            b.header("Cookie", header);
        }

        private void captureCookies(HttpResponse<?> resp) {
            for (String setCookie : resp.headers().allValues("Set-Cookie")) {
                String pair = setCookie.split(";", 2)[0].trim();
                int eq = pair.indexOf('=');
                if (eq > 0) {
                    String name = pair.substring(0, eq).trim();
                    String val = pair.substring(eq + 1).trim();
                    if (setCookie.contains("Max-Age=0") || val.isEmpty()) {
                        cookies.remove(name);
                    } else {
                        cookies.put(name, val);
                    }
                }
            }
        }
    }

    private static void execute(String database, String sql) throws SQLException {
        try (Connection c = DriverManager.getConnection(jdbcUrl(database), SharedSqlServer.username(), SharedSqlServer.password());
                Statement s = c.createStatement()) {
            s.execute(sql);
        }
    }

    private static String jdbcUrl(String database) {
        return SharedSqlServer.jdbcUrl(database);
    }

    private static TenantDescriptor district() {
        return new TenantDescriptor("nav-a", "Nav Test District", Set.of(HOST), jdbcUrl(db), null,
                SharedSqlServer.username(), SharedSqlServer.password(), null, null, TenantDescriptor.STATUS_ACTIVE);
    }

    @Controller
    @NonStudentEndpoint(reason = "Test harness controller for zero-reload navigation checks")
    static class TestNavController {

        @GetMapping("/test-nav/page")
        String page(
                @RequestParam(name = "notice", required = false) String notice,
                HttpServletRequest request,
                HttpServletResponse response,
                Model model) {
            response.setHeader(HttpHeaders.CACHE_CONTROL, "private, no-store");
            response.setHeader(HttpHeaders.VARY, "Cookie");
            TenantDescriptor tenant = TenantContext.requireCurrent();
            model.addAttribute("pageTitle", "Nav Harness");
            model.addAttribute("districtName", tenant.displayName());
            model.addAttribute("schoolName", "Alder Ridge High");
            model.addAttribute("privacyBlurred", PrivacyBlurFilter.isBlurred(request));
            model.addAttribute("currentPath", "/test-nav/page");
            model.addAttribute("activeModule", "Home");
            model.addAttribute("heading", "Nav Harness");
            model.addAttribute("focusMode", false);
            model.addAttribute("stepper", (Content) out -> {});
            String noticeHtml = "saved".equals(notice) ? "<p role=\"status\">Saved notice</p>" : "";
            model.addAttribute("main", (Content) out -> out.writeContent(
                    "<section class=\"b3c-box\">" + noticeHtml + "<p>Nav harness body</p></section>"));
            return "layout/b3c_shell";
        }

        @PostMapping("/test-nav/action")
        ResponseEntity<Void> action(@RequestParam(name = "mode", defaultValue = "save") String mode) {
            return ResponseEntity.status(HttpStatus.SEE_OTHER)
                    .header(HttpHeaders.CACHE_CONTROL, "private, no-store")
                    .header(HttpHeaders.LOCATION, "/test-nav/page?notice=saved")
                    .build();
        }
    }

    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration(excludeName = "org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration")
    @Import({
        HydrogenSecurityConfig.class,
        HydrogenSessionConfig.class,
        SignInController.class,
        PrivacyBlurController.class,
        PrivacyBlurFilter.class,
        StaticResourceCachingConfig.class,
        UiShellRegistry.class,
        UiShellRepository.class,
        ShellNavigation.class,
        UiShellFilter.class,
        UiShellController.class,
        HomeReachService.class,
        StudentScopeService.class,
        AccessLogWebConfig.class,
        AccessLogRepository.class,
        TestNavController.class
    })
    static class TestApp {

        @Bean(destroyMethod = "close")
        TenantPoolManager tenantPoolManager() {
            testPools = new TenantPoolManager(16, 4);
            return testPools;
        }

        @Bean
        OpsDataSourceProvider opsDataSourceProvider() {
            DataSource ops = new DriverManagerDataSource(jdbcUrl(dbOps), SharedSqlServer.username(), SharedSqlServer.password());
            return OpsDataSourceProvider.multi(ops);
        }

        @Bean
        TenantRegistry tenantRegistry() {
            TenantDescriptor d = district();
            return new TenantRegistry() {
                @Override
                public Optional<TenantDescriptor> findByHost(String normalizedHost) {
                    return d.hostnames().contains(normalizedHost) ? Optional.of(d) : Optional.empty();
                }

                @Override
                public Optional<TenantDescriptor> findBySlug(String slug) {
                    return d.slug().equals(slug) ? Optional.of(d) : Optional.empty();
                }

                @Override
                public List<TenantDescriptor> listActive() {
                    return List.of(d);
                }
            };
        }

        @Bean
        TrustedProxyMatcher trustedProxyMatcher() {
            return new TrustedProxyMatcher(List.of("127.0.0.1/32"));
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
