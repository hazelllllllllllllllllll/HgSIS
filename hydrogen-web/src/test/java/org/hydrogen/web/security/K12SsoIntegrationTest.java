package org.hydrogen.web.security;

import static org.assertj.core.api.Assertions.assertThat;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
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
import org.hydrogen.domain.audit.AccessLogRepository;
import org.hydrogen.domain.auth.AuthUser;
import org.hydrogen.domain.auth.K12SsoModels.ConnectionTestResult;
import org.hydrogen.domain.auth.K12SsoModels.ProviderAdminView;
import org.hydrogen.domain.auth.K12SsoProviderService;
import org.hydrogen.domain.auth.OtpDelivery;
import org.hydrogen.web.audit.AccessLogWebConfig;
import org.hydrogen.web.audit.NonStudentEndpoint;
import org.hydrogen.web.tenancy.DistrictRoutingFilter;
import org.hydrogen.web.tenancy.TrustedProxyMatcher;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.stereotype.Controller;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.ResponseBody;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * End-to-end integration test for Wave I2 Track I2-A (RapidIdentity, ClassLink, and Clever SSO):
 * <ul>
 *   <li>Clever Instant Login OAuth2 + PKCE flow (staff email match, student {@code sis_id} match without
 *       email, {@code district} mismatch rejection, and tampered state rejection);</li>
 *   <li>ClassLink LaunchPad OAuth2 + PKCE flow (staff match and {@code TenantId} mismatch rejection);</li>
 *   <li>RapidIdentity OIDC preset saving, discovery connection test, {@code /sign-in} rendering, toggle &amp; delete;</li>
 *   <li>Strict HTTP 403 enforcement on {@code /district/security/sso} for non-admin users.</li>
 * </ul>
 */
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@SpringBootTest(
        classes = K12SsoIntegrationTest.TestApp.class,
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "spring.flyway.enabled=false",
            "spring.main.banner-mode=off",
            "hydrogen.roles=web",
            "hydrogen.auth.session.secure-cookie=false",
            "hydrogen.auth.otp.max-per-email=50",
            "hydrogen.auth.otp.max-per-ip=100",
            "spring.autoconfigure.exclude=org.springframework.boot.session.jdbc.autoconfigure.JdbcSessionAutoConfiguration"
        })
class K12SsoIntegrationTest {

    private static final String HOST = "k12.test";
    private static final String MASTER_KEY = Base64.getEncoder().encodeToString(
            "0123456789abcdef0123456789abcdef".getBytes(StandardCharsets.US_ASCII));
    private static final JsonMapper JSON = JsonMapper.builder().build();

    static final Map<String, String> OTP_CODES = new ConcurrentHashMap<>();

    private static String db;
    private static String dbOps;
    private static TenantPoolManager testPools;
    private static com.zaxxer.hikari.HikariDataSource testOpsPool;
    private static MockK12IdpServer mockIdp;

    @Value("${local.server.port}")
    int port;

    @Autowired
    K12SsoProviderService k12SsoService;

    @Autowired
    TenantPoolManager pools;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("hydrogen.auth.secret-key", () -> MASTER_KEY);
    }

    @BeforeAll
    static void setUpAll() throws Exception {
        db = SharedSqlServer.createDatabase("k12_sso_web");
        dbOps = SharedSqlServer.createDatabase("k12_sso_web_ops");
        HydrogenMigrator migrator = new HydrogenMigrator();
        migrator.migrateAllDistricts(List.of(district()), 1);
        migrator.migrateOps(new DriverManagerDataSource(
                jdbcUrl(dbOps), SharedSqlServer.username(), SharedSqlServer.password()));

        execute(db, """
                INSERT INTO dbo.districts (slug, name) VALUES (N'k12-dist', N'K-12 SSO Test District');
                INSERT INTO dbo.schools (district_id, name) VALUES (1, N'Maple High School');
                INSERT INTO dbo.users (email, display_name) VALUES
                    (N'admin@k12.test', N'Alex Admin'),
                    (N'teacher@k12.test', N'Taylor Teacher'),
                    (N'student7701@k12.test', N'Sam Student');
                INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id)
                    SELECT u.id, r.id, NULL FROM dbo.users u, dbo.roles r
                    WHERE u.email = N'admin@k12.test' AND r.role_key = N'district_admin';
                INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id)
                    SELECT u.id, r.id, s.id FROM dbo.users u, dbo.roles r, dbo.schools s
                    WHERE u.email = N'teacher@k12.test' AND r.role_key = N'teacher' AND s.name = N'Maple High School';
                INSERT INTO dbo.students (school_id, sis_id, first_name, last_name, grade_level, status)
                    SELECT s.id, N'STU-7701', N'Sam', N'Student', N'10', N'active'
                    FROM dbo.schools s WHERE s.name = N'Maple High School';
                INSERT INTO dbo.student_portal_accounts (student_id, user_id, email, enabled, provisioned_by_user_id)
                    SELECT st.id, u.id, N'student7701@k12.test', 1, adm.id
                    FROM dbo.students st, dbo.users u, dbo.users adm
                    WHERE st.sis_id = N'STU-7701'
                      AND u.email = N'student7701@k12.test'
                      AND adm.email = N'admin@k12.test';
                UPDATE dbo.district_passkey_policies SET require_mfa_for_privileged = 0 WHERE id = 1;
                """);

        mockIdp = new MockK12IdpServer();
    }

    @AfterAll
    static void tearDownAll() {
        if (mockIdp != null) {
            mockIdp.close();
            mockIdp = null;
        }
        if (testPools != null) {
            testPools.close();
            testPools = null;
        }
        if (testOpsPool != null) {
            testOpsPool.close();
            testOpsPool = null;
        }
        SharedSqlServer.dropDatabaseQuietly(db);
        SharedSqlServer.dropDatabaseQuietly(dbOps);
    }

    @BeforeEach
    void resetProviders() throws SQLException {
        execute(db, """
                DELETE FROM dbo.district_oidc_configs;
                DELETE FROM dbo.auth_identities WHERE provider = N'oidc';
                """);
    }

    @Test
    void cleverOAuth2FlowAuthenticatesStaffAndStudentBySisIdAndRejectsDistrictMismatch() throws Exception {
        Browser admin = signedInViaOtp("admin@k12.test");
        String csrf = admin.csrfToken();

        HttpResponse<String> saved = admin.post("/district/security/sso", Map.ofEntries(
                Map.entry("_csrf", csrf),
                Map.entry("provider", "clever"),
                Map.entry("displayName", "Sign in with Clever"),
                Map.entry("issuerUri", mockIdp.base() + "/clever"),
                Map.entry("clientId", "clever-cid"),
                Map.entry("clientSecret", "clever-secret-xyz"),
                Map.entry("externalDistrictId", "clever-dist-01"),
                Map.entry("authorizationUri", mockIdp.base() + "/clever/oauth/authorize"),
                Map.entry("tokenUri", mockIdp.base() + "/clever/oauth/tokens"),
                Map.entry("userinfoUri", mockIdp.base() + "/clever/v3.0/me"),
                Map.entry("scopes", "read:user_id"),
                Map.entry("sisIdClaim", "sis_id"),
                Map.entry("requireMfaAmr", "false"),
                Map.entry("allowStudentPortalSso", "true"),
                Map.entry("enabled", "true")));
        assertThat(saved.statusCode()).isEqualTo(303);
        assertThat(saved.headers().firstValue("Location")).hasValue("/district/security/sso?notice=saved");

        ProviderAdminView clever = k12SsoService.listProviders(districtDs()).getFirst();
        assertThat(clever.provider()).isEqualTo("clever");
        assertThat(clever.hasClientSecret()).isTrue();
        assertThat(clever.tileLaunchPath()).isEqualTo("/auth/k12/" + clever.id() + "/start");
        assertThat(clever.callbackPath()).isEqualTo("/auth/k12/" + clever.id() + "/callback");

        // /sign-in lists Clever pointing to /auth/k12/{id}/start.
        Browser anon = new Browser();
        HttpResponse<String> signIn = anon.get("/sign-in");
        assertThat(signIn.statusCode()).isEqualTo(200);
        assertThat(signIn.body())
                .contains("Sign in with Clever")
                .contains("/auth/k12/" + clever.id() + "/start");

        // 1. Staff Clever sign-in (matched by email).
        Browser staffBrowser = new Browser();
        HttpResponse<String> startResp = staffBrowser.get("/auth/k12/" + clever.id() + "/start");
        assertThat(startResp.statusCode()).isEqualTo(302);
        String authorizeLoc = startResp.headers().firstValue("Location").orElseThrow();
        Map<String, String> authParams = queryParams(authorizeLoc);
        assertThat(authParams)
                .containsEntry("client_id", "clever-cid")
                .containsEntry("district_id", "clever-dist-01")
                .containsEntry("code_challenge_method", "S256")
                .containsKey("state")
                .containsKey("code_challenge");

        HttpResponse<String> cbResp = staffBrowser.get(
                "/auth/k12/" + clever.id() + "/callback?code=clever-staff-ok&state=" + urlEncode(authParams.get("state")));
        assertThat(cbResp.statusCode()).isEqualTo(302);
        assertThat(cbResp.headers().firstValue("Location").orElse("")).endsWith("/");

        HttpResponse<String> me = staffBrowser.get("/test-k12/me");
        assertThat(me.statusCode()).isEqualTo(200);
        assertThat(me.body()).isEqualTo("teacher@k12.test");

        // 2. Student Clever sign-in with NO email (matched via sis_id -> dbo.student_portal_accounts).
        Browser studentBrowser = new Browser();
        HttpResponse<String> studentStart = studentBrowser.get("/auth/k12/" + clever.id() + "/start");
        String studentState = queryParams(studentStart.headers().firstValue("Location").orElseThrow()).get("state");
        HttpResponse<String> studentCb = studentBrowser.get(
                "/auth/k12/" + clever.id() + "/callback?code=clever-student-sisid&state=" + urlEncode(studentState));
        assertThat(studentCb.statusCode()).isEqualTo(302);
        assertThat(studentCb.headers().firstValue("Location").orElse("")).endsWith("/");
        assertThat(studentBrowser.get("/test-k12/me").body()).isEqualTo("student7701@k12.test");

        // 3. Clever district mismatch is strictly rejected.
        Browser mismatchBrowser = new Browser();
        HttpResponse<String> mismatchStart = mismatchBrowser.get("/auth/k12/" + clever.id() + "/start");
        String mismatchState = queryParams(mismatchStart.headers().firstValue("Location").orElseThrow()).get("state");
        HttpResponse<String> mismatchCb = mismatchBrowser.get(
                "/auth/k12/" + clever.id() + "/callback?code=clever-wrong-district&state=" + urlEncode(mismatchState));
        assertThat(mismatchCb.statusCode()).isEqualTo(302);
        assertThat(mismatchCb.headers().firstValue("Location").orElse("")).endsWith("/sign-in?error=sso");
        assertThat(mismatchBrowser.get("/test-k12/me").statusCode()).isIn(302, 401);

        // 4. Tampered state is rejected.
        Browser badStateBrowser = new Browser();
        badStateBrowser.get("/auth/k12/" + clever.id() + "/start");
        HttpResponse<String> badStateCb = badStateBrowser.get(
                "/auth/k12/" + clever.id() + "/callback?code=clever-staff-ok&state=forged-state");
        assertThat(badStateCb.statusCode()).isEqualTo(302);
        assertThat(badStateCb.headers().firstValue("Location").orElse("")).endsWith("/sign-in?error=sso");
    }

    @Test
    void classLinkOAuth2FlowAuthenticatesAndRejectsTenantIdMismatch() throws Exception {
        Browser admin = signedInViaOtp("admin@k12.test");
        String csrf = admin.csrfToken();

        HttpResponse<String> saved = admin.post("/district/security/sso", Map.ofEntries(
                Map.entry("_csrf", csrf),
                Map.entry("provider", "classlink"),
                Map.entry("displayName", "Sign in with ClassLink"),
                Map.entry("issuerUri", mockIdp.base() + "/classlink"),
                Map.entry("clientId", "cl-cid"),
                Map.entry("clientSecret", "cl-secret-xyz"),
                Map.entry("externalDistrictId", "cl-tenant-42"),
                Map.entry("authorizationUri", mockIdp.base() + "/classlink/oauth2/v2/auth"),
                Map.entry("tokenUri", mockIdp.base() + "/classlink/oauth2/v2/token"),
                Map.entry("userinfoUri", mockIdp.base() + "/classlink/v2/my/info"),
                Map.entry("scopes", "profile full"),
                Map.entry("sisIdClaim", "SourcedId"),
                Map.entry("requireMfaAmr", "false"),
                Map.entry("allowStudentPortalSso", "true"),
                Map.entry("enabled", "true")));
        assertThat(saved.statusCode()).isEqualTo(303);

        ProviderAdminView classLink = k12SsoService.listProviders(districtDs()).getFirst();
        assertThat(classLink.provider()).isEqualTo("classlink");

        // 1. Valid ClassLink TenantId signs in cleanly.
        Browser okBrowser = new Browser();
        HttpResponse<String> start = okBrowser.get("/auth/k12/" + classLink.id() + "/start");
        assertThat(start.statusCode()).isEqualTo(302);
        String state = queryParams(start.headers().firstValue("Location").orElseThrow()).get("state");
        HttpResponse<String> cb = okBrowser.get(
                "/auth/k12/" + classLink.id() + "/callback?code=cl-ok&state=" + urlEncode(state));
        assertThat(cb.statusCode()).isEqualTo(302);
        assertThat(cb.headers().firstValue("Location").orElse("")).endsWith("/");
        assertThat(okBrowser.get("/test-k12/me").body()).isEqualTo("teacher@k12.test");

        // 2. ClassLink TenantId mismatch is rejected.
        Browser wrongTenantBrowser = new Browser();
        HttpResponse<String> badStart = wrongTenantBrowser.get("/auth/k12/" + classLink.id() + "/start");
        String badState = queryParams(badStart.headers().firstValue("Location").orElseThrow()).get("state");
        HttpResponse<String> badCb = wrongTenantBrowser.get(
                "/auth/k12/" + classLink.id() + "/callback?code=cl-wrong-tenant&state=" + urlEncode(badState));
        assertThat(badCb.statusCode()).isEqualTo(302);
        assertThat(badCb.headers().firstValue("Location").orElse("")).endsWith("/sign-in?error=sso");
        assertThat(wrongTenantBrowser.get("/test-k12/me").statusCode()).isIn(302, 401);
    }

    @Test
    void rapidIdentitySavesDiscoversRendersOnSignInAndNonAdminsGet403() throws Exception {
        Browser teacher = signedInViaOtp("teacher@k12.test");
        // Non-admin gets 403 on GET and POST /district/security/sso.
        assertThat(teacher.get("/district/security/sso").statusCode()).isEqualTo(403);
        String teacherCsrf = teacher.csrfToken();
        assertThat(teacher.post("/district/security/sso", Map.of(
                "_csrf", teacherCsrf,
                "provider", "rapididentity",
                "issuerUri", mockIdp.base() + "/rapididentity",
                "clientId", "ri-blocked",
                "enabled", "true")).statusCode()).isEqualTo(403);

        // Admin saves RapidIdentity preset, tests discovery, toggles, and deletes.
        Browser admin = signedInViaOtp("admin@k12.test");
        String adminCsrf = admin.csrfToken();
        HttpResponse<String> saved = admin.post("/district/security/sso", Map.ofEntries(
                Map.entry("_csrf", adminCsrf),
                Map.entry("provider", "rapididentity"),
                Map.entry("displayName", "Sign in with RapidIdentity"),
                Map.entry("issuerUri", mockIdp.base() + "/rapididentity"),
                Map.entry("clientId", "ri-client-1"),
                Map.entry("clientSecret", "ri-secret-1"),
                Map.entry("requireMfaAmr", "true"),
                Map.entry("allowStudentPortalSso", "true"),
                Map.entry("enabled", "true")));
        assertThat(saved.statusCode()).isEqualTo(303);
        assertThat(saved.headers().firstValue("Location")).hasValue("/district/security/sso?notice=saved");

        ProviderAdminView rapid = k12SsoService.listProviders(districtDs()).getFirst();
        assertThat(rapid.provider()).isEqualTo("rapididentity");
        assertThat(rapid.sisIdClaim()).isEqualTo("sis_id");
        assertThat(rapid.tileLaunchPath()).isEqualTo("/oauth2/authorization/oidc-" + rapid.id());
        assertThat(rapid.callbackPath()).isEqualTo("/login/oauth2/code/oidc-" + rapid.id());

        // /sign-in renders RapidIdentity with OIDC authorization link.
        String signInHtml = new Browser().get("/sign-in").body();
        assertThat(signInHtml)
                .contains("Sign in with RapidIdentity")
                .contains("/oauth2/authorization/oidc-" + rapid.id());

        // Discovery test succeeds via mock /.well-known/openid-configuration.
        ConnectionTestResult testResult = k12SsoService.testProvider(districtDs(), rapid.id());
        assertThat(testResult.ok()).isTrue();
        assertThat(testResult.resolvedAuthEndpoint()).isEqualTo(mockIdp.base() + "/rapididentity/authorize");
        assertThat(testResult.resolvedTokenEndpoint()).isEqualTo(mockIdp.base() + "/rapididentity/token");

        HttpResponse<String> testPost = admin.post("/district/security/sso/" + rapid.id() + "/test",
                Map.of("_csrf", adminCsrf));
        assertThat(testPost.statusCode()).isEqualTo(303);

        // Toggle disabled removes RapidIdentity from /sign-in.
        HttpResponse<String> toggled = admin.post("/district/security/sso/" + rapid.id() + "/toggle",
                Map.of("_csrf", adminCsrf, "enabled", "false"));
        assertThat(toggled.statusCode()).isEqualTo(303);
        assertThat(new Browser().get("/sign-in").body()).doesNotContain("Sign in with RapidIdentity");

        // Delete removes row completely.
        HttpResponse<String> deleted = admin.post("/district/security/sso/" + rapid.id() + "/delete",
                Map.of("_csrf", adminCsrf));
        assertThat(deleted.statusCode()).isEqualTo(303);
        assertThat(k12SsoService.listProviders(districtDs())).isEmpty();
    }

    // ---- Mock Clever + ClassLink + RapidIdentity HTTP Server -------------------------------------------

    static final class MockK12IdpServer implements AutoCloseable {

        private final HttpServer server;

        MockK12IdpServer() throws IOException {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);

            // Clever endpoints
            server.createContext("/clever/oauth/tokens", this::cleverTokens);
            server.createContext("/clever/v3.0/me", this::cleverMe);
            server.createContext("/clever/v3.0/users/", this::cleverUser);

            // ClassLink endpoints
            server.createContext("/classlink/oauth2/v2/token", this::classLinkToken);
            server.createContext("/classlink/v2/my/info", this::classLinkInfo);

            // RapidIdentity OIDC discovery
            server.createContext("/rapididentity/.well-known/openid-configuration", this::rapidIdentityDiscovery);

            server.start();
        }

        String base() {
            return "http://127.0.0.1:" + server.getAddress().getPort();
        }

        private void cleverTokens(HttpExchange ex) throws IOException {
            String auth = ex.getRequestHeaders().getFirst("Authorization");
            String expected = "Basic " + Base64.getEncoder().encodeToString(
                    "clever-cid:clever-secret-xyz".getBytes(StandardCharsets.UTF_8));
            if (!expected.equals(auth)) {
                sendJson(ex, 401, "{\"error\":\"invalid_client\"}");
                return;
            }
            String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            JsonNode json = JSON.readTree(body);
            String code = json.path("code").isString() ? json.path("code").asString() : "";
            sendJson(ex, 200, "{\"access_token\":\"tok-" + code + "\",\"token_type\":\"bearer\"}");
        }

        private void cleverMe(HttpExchange ex) throws IOException {
            String bearer = bearerToken(ex);
            switch (bearer) {
                case "tok-clever-staff-ok" -> sendJson(ex, 200,
                        "{\"data\":{\"id\":\"c-user-teacher\",\"district\":\"clever-dist-01\"}}");
                case "tok-clever-student-sisid" -> sendJson(ex, 200,
                        "{\"data\":{\"id\":\"c-user-stu7701\",\"district\":\"clever-dist-01\"}}");
                case "tok-clever-wrong-district" -> sendJson(ex, 200,
                        "{\"data\":{\"id\":\"c-user-teacher\",\"district\":\"clever-wrong-99\"}}");
                default -> sendJson(ex, 401, "{\"error\":\"invalid_token\"}");
            }
        }

        private void cleverUser(HttpExchange ex) throws IOException {
            String path = ex.getRequestURI().getPath();
            if (path.endsWith("/c-user-teacher")) {
                sendJson(ex, 200, """
                        {"data":{"id":"c-user-teacher","email":"teacher@k12.test",
                         "name":{"first":"Taylor","last":"Teacher"},
                         "roles":{"teacher":{"sis_id":"T-100"}}}}
                        """);
            } else if (path.endsWith("/c-user-stu7701")) {
                sendJson(ex, 200, """
                        {"data":{"id":"c-user-stu7701","email":null,
                         "name":{"first":"Sam","last":"Student"},
                         "roles":{"student":{"sis_id":"STU-7701"}}}}
                        """);
            } else {
                sendJson(ex, 404, "{\"error\":\"not_found\"}");
            }
        }

        private void classLinkToken(HttpExchange ex) throws IOException {
            String form = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            Map<String, String> params = queryParams("http://x/?" + form);
            if (!"cl-cid".equals(params.get("client_id")) || !"cl-secret-xyz".equals(params.get("client_secret"))) {
                sendJson(ex, 401, "{\"error\":\"invalid_client\"}");
                return;
            }
            if (params.get("code_verifier") == null || params.get("code_verifier").isBlank()) {
                sendJson(ex, 400, "{\"error\":\"missing_pkce\"}");
                return;
            }
            sendJson(ex, 200, "{\"access_token\":\"cl-tok-" + params.get("code") + "\",\"token_type\":\"Bearer\"}");
        }

        private void classLinkInfo(HttpExchange ex) throws IOException {
            String bearer = bearerToken(ex);
            if ("cl-tok-cl-ok".equals(bearer)) {
                sendJson(ex, 200, """
                        {"UserId":"cl-u-200","SourcedId":"T-100","Email":"teacher@k12.test",
                         "TenantId":"cl-tenant-42","DisplayName":"Taylor Teacher"}
                        """);
            } else if ("cl-tok-cl-wrong-tenant".equals(bearer)) {
                sendJson(ex, 200, """
                        {"UserId":"cl-u-200","SourcedId":"T-100","Email":"teacher@k12.test",
                         "TenantId":"cl-wrong-99","DisplayName":"Taylor Teacher"}
                        """);
            } else {
                sendJson(ex, 401, "{\"error\":\"invalid_token\"}");
            }
        }

        private void rapidIdentityDiscovery(HttpExchange ex) throws IOException {
            String issuer = base() + "/rapididentity";
            sendJson(ex, 200, """
                    {"issuer":"%1$s","authorization_endpoint":"%1$s/authorize",
                     "token_endpoint":"%1$s/token","jwks_uri":"%1$s/jwks"}
                    """.formatted(issuer));
        }

        private static String bearerToken(HttpExchange ex) {
            String auth = ex.getRequestHeaders().getFirst("Authorization");
            return (auth != null && auth.startsWith("Bearer ")) ? auth.substring("Bearer ".length()).trim() : "";
        }

        private static void sendJson(HttpExchange ex, int status, String body) throws IOException {
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(status, bytes.length);
            ex.getResponseBody().write(bytes);
            ex.close();
        }

        @Override
        public void close() {
            server.stop(0);
        }
    }

    // ---- Test Helpers ----------------------------------------------------------------------------------

    private DataSource districtDs() {
        return pools.primaryFor(district());
    }

    private Browser signedInViaOtp(String email) throws Exception {
        Browser browser = new Browser();
        HttpResponse<String> signIn = browser.get("/sign-in");
        assertThat(signIn.statusCode()).isEqualTo(200);
        String csrf = extractCsrf(signIn.body());
        OTP_CODES.remove(email.toLowerCase(Locale.ROOT));
        HttpResponse<String> sent = browser.post("/sign-in/email", Map.of("_csrf", csrf, "email", email));
        assertThat(sent.statusCode()).isEqualTo(200);
        String code = OTP_CODES.get(email.toLowerCase(Locale.ROOT));
        assertThat(code).as("OTP code for %s", email).isNotBlank();
        HttpResponse<String> verified = browser.post("/sign-in/email/verify", Map.of(
                "_csrf", extractCsrf(sent.body()),
                "email", email,
                "code", code));
        assertThat(verified.statusCode()).isIn(302, 303);
        return browser;
    }

    private static String extractCsrf(String html) {
        Matcher m = Pattern.compile("name=\"_csrf\"\\s+value=\"([^\"]+)\"|value=\"([^\"]+)\"\\s+name=\"_csrf\"").matcher(html);
        assertThat(m.find()).as("CSRF token present").isTrue();
        return m.group(1) != null ? m.group(1) : m.group(2);
    }

    private static Map<String, String> queryParams(String url) {
        Map<String, String> out = new LinkedHashMap<>();
        String q = URI.create(url).getRawQuery();
        if (q == null || q.isBlank()) {
            return out;
        }
        for (String pair : q.split("&")) {
            int eq = pair.indexOf('=');
            if (eq > 0) {
                out.put(
                        URLDecoder.decode(pair.substring(0, eq), StandardCharsets.UTF_8),
                        URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8));
            }
        }
        return out;
    }

    private static String urlEncode(String s) {
        return URLEncoder.encode(s, StandardCharsets.UTF_8);
    }

    private static void execute(String database, String sql) throws SQLException {
        try (Connection c = DriverManager.getConnection(
                jdbcUrl(database), SharedSqlServer.username(), SharedSqlServer.password());
                Statement s = c.createStatement()) {
            s.execute(sql);
        }
    }

    private static String jdbcUrl(String database) {
        return SharedSqlServer.jdbcUrl(database);
    }

    private static TenantDescriptor district() {
        return new TenantDescriptor(
                "k12-dist",
                "K-12 SSO Test District",
                Set.of(HOST),
                jdbcUrl(db),
                null,
                SharedSqlServer.username(),
                SharedSqlServer.password(),
                null,
                null,
                TenantDescriptor.STATUS_ACTIVE);
    }

    private final class Browser {
        private final HttpClient client = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();
        private final Map<String, String> cookies = new LinkedHashMap<>();
        private final String clientIp = "198.51.100." + (int) (Math.random() * 200 + 10);

        String csrfToken() throws Exception {
            HttpResponse<String> resp = get("/test-k12/csrf");
            assertThat(resp.statusCode()).isEqualTo(200);
            return resp.body().trim();
        }

        HttpResponse<String> get(String path) throws Exception {
            HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                    .header("X-Forwarded-Host", HOST)
                    .header("X-Forwarded-For", clientIp)
                    .header("Accept", "text/html, text/plain, */*");
            applyCookies(b);
            HttpResponse<String> resp = client.send(b.GET().build(), HttpResponse.BodyHandlers.ofString());
            captureCookies(resp);
            return resp;
        }

        HttpResponse<String> post(String path, Map<String, String> form) throws Exception {
            StringBuilder body = new StringBuilder();
            for (var entry : form.entrySet()) {
                if (!body.isEmpty()) {
                    body.append('&');
                }
                body.append(urlEncode(entry.getKey())).append('=').append(urlEncode(entry.getValue()));
            }
            HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                    .header("X-Forwarded-Host", HOST)
                    .header("X-Forwarded-For", clientIp)
                    .header("Accept", "text/html")
                    .header("Content-Type", "application/x-www-form-urlencoded");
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
            StringBuilder header = new StringBuilder();
            cookies.forEach((k, v) -> {
                if (!header.isEmpty()) {
                    header.append("; ");
                }
                header.append(k).append('=').append(v);
            });
            b.header("Cookie", header.toString());
        }

        private void captureCookies(HttpResponse<?> resp) {
            for (String setCookie : resp.headers().allValues("Set-Cookie")) {
                String pair = setCookie.split(";", 2)[0];
                int eq = pair.indexOf('=');
                if (eq > 0) {
                    String name = pair.substring(0, eq).trim();
                    String val = pair.substring(eq + 1).trim();
                    if (val.isEmpty()) {
                        cookies.remove(name);
                    } else {
                        cookies.put(name, val);
                    }
                }
            }
        }
    }

    // ---- Test Application ------------------------------------------------------------------------------

    @Controller
    @NonStudentEndpoint("K-12 SSO test endpoints")
    static class TestEndpoints {

        @GetMapping(value = "/test-k12/me", produces = MediaType.TEXT_PLAIN_VALUE)
        @ResponseBody
        String me() {
            AuthUser user = TemplateSecurity.currentUser();
            return user == null ? "" : user.email();
        }

        @GetMapping(value = "/test-k12/csrf", produces = MediaType.TEXT_PLAIN_VALUE)
        @ResponseBody
        String csrf() {
            TemplateSecurity.Csrf token = TemplateSecurity.csrf();
            return token == null ? "" : token.token();
        }
    }

    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration(excludeName = "org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration")
    @Import({
        HydrogenSecurityConfig.class,
        HydrogenSessionConfig.class,
        SignInController.class,
        K12PortalSsoController.class,
        DistrictSsoController.class,
        AccessLogWebConfig.class,
        AccessLogRepository.class,
        TestEndpoints.class
    })
    static class TestApp {

        @Bean(destroyMethod = "close")
        TenantPoolManager tenantPoolManager() {
            testPools = new TenantPoolManager(16, 4);
            return testPools;
        }

        @Bean
        TenantRegistry tenantRegistry() {
            List<TenantDescriptor> tenants = List.of(district());
            return new TenantRegistry() {
                @Override
                public Optional<TenantDescriptor> findByHost(String normalizedHost) {
                    return tenants.stream().filter(t -> t.hostnames().contains(normalizedHost)).findFirst();
                }

                @Override
                public Optional<TenantDescriptor> findBySlug(String slug) {
                    return tenants.stream().filter(t -> t.slug().equals(slug)).findFirst();
                }

                @Override
                public List<TenantDescriptor> listActive() {
                    return tenants;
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

        @Bean(destroyMethod = "close")
        com.zaxxer.hikari.HikariDataSource opsPool() {
            com.zaxxer.hikari.HikariConfig config = new com.zaxxer.hikari.HikariConfig();
            config.setJdbcUrl(jdbcUrl(dbOps));
            config.setUsername(SharedSqlServer.username());
            config.setPassword(SharedSqlServer.password());
            config.setMaximumPoolSize(4);
            testOpsPool = new com.zaxxer.hikari.HikariDataSource(config);
            return testOpsPool;
        }

        @Bean
        OpsDataSourceProvider opsDataSourceProvider(com.zaxxer.hikari.HikariDataSource opsPool) {
            return OpsDataSourceProvider.multi(opsPool);
        }

        @Bean
        OtpDelivery otpDelivery() {
            return (districtSlug, email, code) -> OTP_CODES.put(email.toLowerCase(Locale.ROOT), code);
        }
    }
}
