package org.hydrogen.web.api;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Deque;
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
import org.hydrogen.domain.api.ApiDomainConfig;
import org.hydrogen.domain.api.OAuthPkceService;
import org.hydrogen.domain.audit.AccessLogRepository;
import org.hydrogen.domain.auth.Base32;
import org.hydrogen.domain.auth.OtpDelivery;
import org.hydrogen.domain.auth.TotpCodes;
import org.hydrogen.domain.portals.PortalsDomainConfig;
import org.hydrogen.domain.roles.StudentScopeService;
import org.hydrogen.web.audit.AccessLogRouteSweep;
import org.hydrogen.web.audit.AccessLogWebConfig;
import org.hydrogen.web.security.HydrogenSecurityConfig;
import org.hydrogen.web.security.HydrogenSessionConfig;
import org.hydrogen.web.security.SignInController;
import org.hydrogen.web.tenancy.DistrictRoutingFilter;
import org.hydrogen.web.tenancy.TrustedProxyMatcher;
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
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/**
 * End-to-end HTTP tests for {@link OAuthController}:
 * <ul>
 *   <li>{@code /oauth/authorize} requires interactive session sign-in, rejects {@code plain} PKCE and
 *       unregistered {@code redirect_uri}, and issues single-use {@code S256} codes;</li>
 *   <li>{@code /oauth/token} exchanges PKCE codes without CSRF/session cookies, rotates refresh tokens, and
 *       revokes tokens on authorization code replay.</li>
 * </ul>
 */
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@SpringBootTest(
        classes = OAuthControllerTest.TestApp.class,
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "spring.flyway.enabled=false",
            "spring.main.banner-mode=off",
            "hydrogen.auth.session.secure-cookie=false",
            "hydrogen.auth.otp.max-per-email=50",
            "hydrogen.auth.otp.max-per-ip=100",
            "spring.autoconfigure.exclude=org.springframework.boot.session.jdbc.autoconfigure.JdbcSessionAutoConfiguration"
        })
class OAuthControllerTest {

    private static final String HOST = "oauth-web.test";
    private static final String REDIRECT_URI = "https://lms.partner.test/cb";
    private static final String VERIFIER = "pkce-s256-verifier-for-oauth-web-integration-test-0123456789";
    private static final String MASTER_KEY = Base64.getEncoder().encodeToString(
            "0123456789abcdef0123456789abcdef".getBytes(StandardCharsets.US_ASCII));
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {};
    private static final Pattern TOTP_SECRET = Pattern.compile("data-totp-secret=\"([A-Z2-7]+)\"");
    private static final Pattern RECOVERY_CODE = Pattern.compile("data-recovery-code>([a-z2-7]{4}-[a-z2-7]{4}-[a-z2-7]{4})<");
    static final Map<String, String> OTP_CODES = new ConcurrentHashMap<>();
    static final Map<String, Deque<String>> RECOVERY_CODES = new ConcurrentHashMap<>();

    private static String db;
    private static String dbOps;
    private static TenantPoolManager testPools;

    @Value("${local.server.port}")
    int port;

    @Autowired
    @Qualifier("requestMappingHandlerMapping")
    RequestMappingHandlerMapping handlerMapping;

    @Autowired
    OAuthPkceService oauthService;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("hydrogen.auth.secret-key", () -> MASTER_KEY);
    }

    @BeforeAll
    static void migrateAndSeed() {
        db = SharedSqlServer.createDatabase("m3_oauth_web");
        dbOps = SharedSqlServer.createDatabase("m3_oauth_web_ops");
        HydrogenMigrator migrator = new HydrogenMigrator();
        migrator.migrateAllDistricts(List.of(district()), 1);
        migrator.migrateOps(new DriverManagerDataSource(
                SharedSqlServer.jdbcUrl(dbOps), SharedSqlServer.username(), SharedSqlServer.password()));

        DriverManagerDataSource ds = new DriverManagerDataSource(
                SharedSqlServer.jdbcUrl(db), SharedSqlServer.username(), SharedSqlServer.password());
        JdbcClient jdbc = JdbcClient.create(ds);
        long distId = jdbc.sql("INSERT INTO dbo.districts (slug, name) VALUES (N'oauth-web', N'OAuth Web District'); "
                + "SELECT CAST(SCOPE_IDENTITY() AS BIGINT)").query(Long.class).single();
        long schoolId = jdbc.sql("INSERT INTO dbo.schools (district_id, name) VALUES (" + distId + ", N'Central High'); "
                + "SELECT CAST(SCOPE_IDENTITY() AS BIGINT)").query(Long.class).single();
        long userId = jdbc.sql("INSERT INTO dbo.users (email, display_name) VALUES (N'admin@oauth-web.test', N'Admin'); "
                + "SELECT CAST(SCOPE_IDENTITY() AS BIGINT)").query(Long.class).single();
        jdbc.sql("INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id) "
                + "SELECT ?, id, NULL FROM dbo.roles WHERE role_key = N'district_admin'").param(userId).update();
        jdbc.sql("INSERT INTO dbo.students (school_id, sis_id, first_name, last_name, grade_level, status) "
                + "VALUES (?, N'OW-1', N'Ava', N'Student', N'11', N'active')").param(schoolId).update();

        new OAuthPkceService().registerClient(
                ds,
                userId,
                "lms-sync",
                "LMS Sync",
                "public",
                null,
                List.of(REDIRECT_URI),
                Set.of(OAuthPkceService.SCOPE_STUDENTS_READ, OAuthPkceService.SCOPE_SECTIONS_READ));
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
    void fullHttpPkceS256FlowRejectsPlainAndReplayedCodeRevokesBearerAccessOnApiV1() throws Exception {
        AccessLogRouteSweep.assertNoViolations(handlerMapping);

        String challenge = s256Challenge(VERIFIER);

        // Unauthenticated GET /oauth/authorize gets 401 (JSON client)
        HttpClient rawClient = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();
        HttpResponse<String> unauth = rawClient.send(
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port
                        + "/oauth/authorize?response_type=code&client_id=lms-sync&redirect_uri="
                        + URLEncoder.encode(REDIRECT_URI, StandardCharsets.UTF_8)
                        + "&scope=students:read&code_challenge=" + challenge + "&code_challenge_method=S256"))
                        .header("X-Forwarded-Host", HOST)
                        .header("Accept", "application/json")
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(unauth.statusCode()).isEqualTo(401);

        // Sign in interactively
        Browser user = new Browser("198.51.100.30");
        user.signInWithOtp("admin@oauth-web.test");

        // Rejects code_challenge_method=plain (400 Bad Request, never redirects!)
        HttpResponse<String> plainAttempt = user.getJson("/oauth/authorize?response_type=code&client_id=lms-sync"
                + "&redirect_uri=" + URLEncoder.encode(REDIRECT_URI, StandardCharsets.UTF_8)
                + "&scope=students:read&code_challenge=" + challenge + "&code_challenge_method=plain");
        assertThat(plainAttempt.statusCode()).isEqualTo(400);
        assertThat(plainAttempt.body()).contains("invalid_request");

        String authorizeQuery = "response_type=code&client_id=lms-sync"
                + "&redirect_uri=" + URLEncoder.encode(REDIRECT_URI, StandardCharsets.UTF_8)
                + "&scope=students:read&code_challenge=" + challenge + "&code_challenge_method=S256&state=s42";
        Map<String, String> approveForm = new LinkedHashMap<>();
        approveForm.put("response_type", "code");
        approveForm.put("client_id", "lms-sync");
        approveForm.put("redirect_uri", REDIRECT_URI);
        approveForm.put("scope", "students:read");
        approveForm.put("code_challenge", challenge);
        approveForm.put("code_challenge_method", "S256");
        approveForm.put("state", "s42");
        long codesBefore = authCodeCount();

        // GET /oauth/authorize renders the CONSENT page: 200, no redirect, and NO code is ever issued.
        HttpResponse<String> consent = user.getHtml("/oauth/authorize?" + authorizeQuery);
        assertThat(consent.statusCode()).isEqualTo(200);
        assertThat(consent.headers().firstValue("Location")).isEmpty();
        assertThat(consent.headers().firstValue("Cache-Control")).hasValueSatisfying(v -> assertThat(v).contains("no-store"));
        assertThat(consent.body())
                .contains("LMS Sync")
                .contains("students:read")
                .contains("data-no-boost=\"true\"")
                .contains("name=\"decision\"")
                .contains("value=\"approve\"")
                .contains("value=\"deny\"")
                .contains("name=\"code_challenge\"")
                .doesNotContain("hyd_code_");
        assertThat(authCodeCount()).as("GET must never issue a code").isEqualTo(codesBefore);

        // Missing/unknown client_id on interactive /oauth/authorize returns 400 without WWW-Authenticate Basic popup.
        HttpResponse<String> missingClient = user.getHtml("/oauth/authorize");
        assertThat(missingClient.statusCode()).isEqualTo(400);
        assertThat(missingClient.headers().firstValue("WWW-Authenticate")).isEmpty();
        String csrf = extractCsrf(consent.body());

        // A GET that would have approved under the old behaviour (an <img src> / link) still only shows consent.
        assertThat(user.getHtml("/oauth/authorize?" + authorizeQuery).statusCode()).isEqualTo(200);
        assertThat(authCodeCount()).isEqualTo(codesBefore);

        // POST without a CSRF token is refused and issues nothing.
        HttpResponse<String> noCsrf = user.postHtml("/oauth/authorize", withDecision(approveForm, "approve", null));
        assertThat(noCsrf.statusCode()).isEqualTo(403);
        assertThat(authCodeCount()).isEqualTo(codesBefore);

        // A missing or unknown decision is a 400, never an approval.
        HttpResponse<String> noDecision = user.postHtml("/oauth/authorize", withDecision(approveForm, null, csrf));
        assertThat(noDecision.statusCode()).isEqualTo(400);
        assertThat(user.postHtml("/oauth/authorize", withDecision(approveForm, "maybe", csrf)).statusCode())
                .isEqualTo(400);
        assertThat(authCodeCount()).isEqualTo(codesBefore);

        // Hidden fields are attacker-editable: the POST re-validates, so an unregistered redirect_uri is refused.
        Map<String, String> tampered = new LinkedHashMap<>(approveForm);
        tampered.put("redirect_uri", "https://evil.example.test/cb");
        HttpResponse<String> tamperedPost = user.postHtml("/oauth/authorize", withDecision(tampered, "approve", csrf));
        assertThat(tamperedPost.statusCode()).isEqualTo(400);
        assertThat(tamperedPost.headers().firstValue("Location")).isEmpty();
        assertThat(user.postHtml("/oauth/authorize", withDecision(tampered, "deny", csrf)).statusCode())
                .as("deny never redirects to an unregistered redirect_uri").isEqualTo(400);
        assertThat(authCodeCount()).isEqualTo(codesBefore);

        // Deny redirects with access_denied and the state, and issues nothing.
        HttpResponse<String> denied = user.postHtml("/oauth/authorize", withDecision(approveForm, "deny", csrf));
        assertThat(denied.statusCode()).isEqualTo(302);
        assertThat(denied.headers().firstValue("Location").orElseThrow())
                .startsWith(REDIRECT_URI + "?error=access_denied")
                .contains("&state=s42")
                .doesNotContain("code=");
        assertThat(authCodeCount()).isEqualTo(codesBefore);

        // Approve (CSRF + decision=approve) issues the single-use S256 code via 302 Found.
        HttpResponse<String> authorized = user.postHtml("/oauth/authorize", withDecision(approveForm, "approve", csrf));
        assertThat(authorized.statusCode()).isEqualTo(302);
        String location = authorized.headers().firstValue("Location").orElseThrow();
        assertThat(location).startsWith(REDIRECT_URI + "?code=hyd_code_").contains("&state=s42");
        assertThat(authCodeCount()).isEqualTo(codesBefore + 1);
        String code = extractQueryParam(URI.create(location), "code");

        // Stateless POST /oauth/token (no cookies, no CSRF) exchanges code + code_verifier
        HttpResponse<String> tokenResp = postFormStateless("/oauth/token", Map.of(
                "grant_type", "authorization_code",
                "client_id", "lms-sync",
                "code", code,
                "redirect_uri", REDIRECT_URI,
                "code_verifier", VERIFIER));
        assertThat(tokenResp.statusCode()).isEqualTo(200);
        assertThat(tokenResp.headers().firstValue("Strict-Transport-Security"))
                .hasValueSatisfying(v -> assertThat(v).contains("max-age=31536000").contains("includeSubDomains"));
        assertThat(tokenResp.headers().firstValue("Content-Security-Policy"))
                .hasValue("default-src 'none'; frame-ancestors 'none'");
        Map<String, Object> tokenBody = JSON.readValue(tokenResp.body(), MAP_TYPE);
        String accessToken = tokenBody.get("access_token").toString();
        assertThat(accessToken).startsWith("hyd_at_");

        // Access token works on GET /api/v1/students
        HttpResponse<String> okApi = getApiStateless("/api/v1/students", accessToken);
        assertThat(okApi.statusCode()).isEqualTo(200);
        assertThat(okApi.body()).contains("OW-1");

        // Replaying the same authorization code returns 400 invalid_grant AND revokes accessToken immediately!
        HttpResponse<String> replayResp = postFormStateless("/oauth/token", Map.of(
                "grant_type", "authorization_code",
                "client_id", "lms-sync",
                "code", code,
                "redirect_uri", REDIRECT_URI,
                "code_verifier", VERIFIER));
        assertThat(replayResp.statusCode()).isEqualTo(400);
        assertThat(replayResp.body()).contains("invalid_grant");

        HttpResponse<String> revokedApi = getApiStateless("/api/v1/students", accessToken);
        assertThat(revokedApi.statusCode()).isEqualTo(401);
    }

    private static Map<String, String> withDecision(Map<String, String> base, String decision, String csrf) {
        Map<String, String> form = new LinkedHashMap<>(base);
        if (decision != null) {
            form.put("decision", decision);
        }
        if (csrf != null) {
            form.put("_csrf", csrf);
        }
        return form;
    }

    private static long authCodeCount() {
        DriverManagerDataSource ds = new DriverManagerDataSource(
                SharedSqlServer.jdbcUrl(db), SharedSqlServer.username(), SharedSqlServer.password());
        return JdbcClient.create(ds).sql("SELECT COUNT(*) FROM dbo.oauth_auth_codes").query(Long.class).single();
    }

    private HttpResponse<String> postFormStateless(String path, Map<String, String> form) throws Exception {
        StringBuilder body = new StringBuilder();
        form.forEach((k, v) -> body.append(body.isEmpty() ? "" : "&")
                .append(URLEncoder.encode(k, StandardCharsets.UTF_8))
                .append('=')
                .append(URLEncoder.encode(v, StandardCharsets.UTF_8)));
        HttpRequest req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("X-Forwarded-Host", HOST)
                .header("X-Forwarded-Proto", "https")
                .header("Accept", "application/json")
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(body.toString()))
                .build();
        return HttpClient.newHttpClient().send(req, HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> getApiStateless(String path, String bearerToken) throws Exception {
        HttpRequest req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("X-Forwarded-Host", HOST)
                .header("Accept", "application/json")
                .header("Authorization", "Bearer " + bearerToken)
                .build();
        return HttpClient.newHttpClient().send(req, HttpResponse.BodyHandlers.ofString());
    }

    private static String s256Challenge(String verifier) throws Exception {
        byte[] digest = MessageDigest.getInstance("SHA-256").digest(verifier.getBytes(StandardCharsets.US_ASCII));
        return Base64.getUrlEncoder().withoutPadding().encodeToString(digest);
    }

    private static String extractQueryParam(URI uri, String key) {
        for (String pair : uri.getRawQuery().split("&")) {
            int eq = pair.indexOf('=');
            if (eq > 0 && pair.substring(0, eq).equals(key)) {
                return URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8);
            }
        }
        throw new AssertionError("Missing query param " + key);
    }

    private static String extractCsrf(String html) {
        Matcher m = Pattern.compile("name=\"_csrf\"[^>]*value=\"([^\"]+)\"").matcher(html);
        assertThat(m.find()).isTrue();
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
            HttpResponse<String> page = getHtml("/sign-in");
            HttpResponse<String> requested = postHtml("/sign-in/email",
                    Map.of("_csrf", extractCsrf(page.body()), "email", email));
            String key = email.toLowerCase(Locale.ROOT);
            String code = OTP_CODES.get(key);
            HttpResponse<String> verified = postHtml("/sign-in/email/verify",
                    Map.of("_csrf", extractCsrf(requested.body()), "email", email, "code", code));
            assertThat(verified.statusCode()).isEqualTo(302);
            String loc = verified.headers().firstValue("Location").orElse("");
            if (loc.endsWith("/sign-in/verify-2fa")) {
                HttpResponse<String> mfaPage = getHtml("/sign-in/verify-2fa");
                assertThat(mfaPage.statusCode()).isEqualTo(200);
                String mfaCsrf = extractCsrf(mfaPage.body());
                Matcher secretMatcher = TOTP_SECRET.matcher(mfaPage.body());
                if (secretMatcher.find()) {
                    byte[] secret = Base32.decode(secretMatcher.group(1));
                    HttpResponse<String> enrolled = postHtml("/sign-in/verify-2fa/enrol", Map.of(
                            "_csrf", mfaCsrf,
                            "code", TotpCodes.at(secret, Instant.now())));
                    assertThat(enrolled.statusCode()).isEqualTo(200);
                    Deque<String> codes = new ArrayDeque<>();
                    Matcher recMatcher = RECOVERY_CODE.matcher(enrolled.body());
                    while (recMatcher.find()) {
                        codes.addLast(recMatcher.group(1));
                    }
                    assertThat(codes).isNotEmpty();
                    RECOVERY_CODES.put(key, codes);
                } else {
                    Deque<String> codes = RECOVERY_CODES.get(key);
                    assertThat(codes).as("Recovery codes for " + email).isNotNull().isNotEmpty();
                    HttpResponse<String> step2 = postHtml("/sign-in/verify-2fa", Map.of(
                            "_csrf", mfaCsrf,
                            "code", codes.removeFirst()));
                    assertThat(step2.statusCode()).isEqualTo(302);
                }
            }
        }

        HttpResponse<String> getHtml(String path) throws Exception {
            return getWithAccept(path, "text/html");
        }

        HttpResponse<String> getJson(String path) throws Exception {
            return getWithAccept(path, "application/json");
        }

        private HttpResponse<String> getWithAccept(String path, String accept) throws Exception {
            HttpRequest.Builder req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                    .header("X-Forwarded-Host", HOST)
                    .header("X-Forwarded-For", clientIp)
                    .header("Accept", accept);
            addCookies(req);
            HttpResponse<String> resp = http.send(req.build(), HttpResponse.BodyHandlers.ofString());
            storeCookies(resp);
            return resp;
        }

        HttpResponse<String> postHtml(String path, Map<String, String> form) throws Exception {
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
                List<String> pairs = new ArrayList<>();
                cookies.forEach((k, v) -> pairs.add(k + "=" + v));
                req.header("Cookie", String.join("; ", pairs));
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

    private static TenantDescriptor district() {
        return new TenantDescriptor("oauth-web", "OAuth Web District", Set.of(HOST),
                SharedSqlServer.jdbcUrl(db), null, SharedSqlServer.username(), SharedSqlServer.password(),
                null, null, TenantDescriptor.STATUS_ACTIVE);
    }

    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration(excludeName = "org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration")
    @Import({
        ApiSecurityConfig.class, HydrogenSecurityConfig.class, HydrogenSessionConfig.class, SignInController.class,
        StudentScopeService.class, PortalsDomainConfig.class, ApiDomainConfig.class,
        OAuthController.class, ApiV1Controller.class, AccessLogWebConfig.class, AccessLogRepository.class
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
