package org.hydrogen.web.security;

import static org.assertj.core.api.Assertions.assertThat;

import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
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
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.interfaces.RSAPrivateKey;
import java.security.interfaces.RSAPublicKey;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Date;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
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
import org.hydrogen.domain.auth.AuthSecrets;
import org.hydrogen.domain.auth.Base32;
import org.hydrogen.domain.auth.OtpDelivery;
import org.hydrogen.domain.auth.TotpCodes;
import org.hydrogen.domain.auth.TotpService;
import org.hydrogen.domain.student.SmokeStudentRepository;
import org.hydrogen.web.audit.AccessLogWebConfig;
import org.hydrogen.web.smoke.SmokeStudentController;
import org.hydrogen.web.tenancy.DistrictRoutingFilter;
import org.hydrogen.web.tenancy.TrustedProxyMatcher;
import org.hydrogen.web.ui.PrivacyBlurController;
import org.hydrogen.web.ui.PrivacyBlurFilter;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.security.crypto.argon2.Argon2PasswordEncoder;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Sign-in and HTTP sessions against a real SQL Server 2022: two districts with their own OIDC providers
 * (served by a small identity provider in this JVM), passwordless email codes, break-glass passwords with
 * TOTP and recovery codes, and the session rows Spring Session JDBC writes to the shared ops database.
 *
 * <p>Every request goes through the real filter order: district routing from {@code X-Forwarded-Host}, then
 * the session, then Spring Security. Each "browser" keeps its own cookies and sends its own client address
 * in {@code X-Forwarded-For}, so the per-address limits of one test never reach another.
 */
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@ActiveProfiles("conformance") // SmokeStudentController is registered only under this profile
@SpringBootTest(
        classes = AuthAndSessionSecurityTest.TestApp.class,
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "spring.flyway.enabled=false",
            "spring.main.banner-mode=off",
            "hydrogen.auth.otp.max-per-email=5",
            "hydrogen.auth.otp.max-per-ip=8",
            "hydrogen.auth.session.secure-cookie=false",
            "hydrogen.sse.timeout-seconds=1",
            "hydrogen.sse.heartbeat-seconds=1",
            // Unlike the M0a tests, Boot's own security and OAuth2-client auto-configuration stay on, as in the
            // assembled application, to show they back off next to HydrogenSecurityConfig. Only JDBC sessions stay
            // off: this test's ops pool is a DataSource bean, which the application does not have.
            "spring.autoconfigure.exclude=org.springframework.boot.session.jdbc.autoconfigure.JdbcSessionAutoConfiguration"
        })
@org.junit.jupiter.api.extension.ExtendWith(org.springframework.boot.test.system.OutputCaptureExtension.class)
class AuthAndSessionSecurityTest {

    private static String DB_A;
    private static String DB_B;
    private static String DB_OPS;
    private static TenantPoolManager testPools;
    private static com.zaxxer.hikari.HikariDataSource testOpsPool;
    private static DistrictSessionRepository testSessionRepo;
    private static final String MASTER_KEY = Base64.getEncoder().encodeToString(
            "0123456789abcdef0123456789abcdef".getBytes(StandardCharsets.US_ASCII));
    private static final String BREAK_GLASS_PASSWORD = "correct horse battery staple 2026";
    private static final List<String> BANNED_WORDS = List.of(
            "PowerSchool", "MISTAR", "Skyward", "Infinite Campus", "Synergy", "Aeries", "Metro", "SharePoint",
            "Office", "Windows");
    private static final JsonMapper JSON = JsonMapper.builder().build();

    static FakeIdentityProvider idp;
    static final CapturingOtpDelivery MAIL = new CapturingOtpDelivery();

    @Value("${local.server.port}")
    int port;

    @Autowired
    TotpService totp;

    @Autowired
    TenantPoolManager pools;

    @Autowired
    TenantRegistry registry;

    @DynamicPropertySource
    static void authProperties(DynamicPropertyRegistry properties) {
        properties.add("hydrogen.auth.secret-key", () -> MASTER_KEY);
        String hash = "{argon2}" + Argon2PasswordEncoder.defaultsForSpringSecurity_v5_8().encode(BREAK_GLASS_PASSWORD);
        properties.add("hydrogen.auth.break-glass.accounts[0].district", () -> "district-a");
        properties.add("hydrogen.auth.break-glass.accounts[0].email", () -> "root@a.test");
        properties.add("hydrogen.auth.break-glass.accounts[0].password-hash", () -> hash);
        properties.add("hydrogen.auth.break-glass.accounts[1].district", () -> "district-a");
        properties.add("hydrogen.auth.break-glass.accounts[1].email", () -> "alice@a.test");
        properties.add("hydrogen.auth.break-glass.accounts[1].password-hash", () -> hash);
    }

    @BeforeAll
    static void migrateAndSeed() throws Exception {
        idp = new FakeIdentityProvider();
        DB_A = SharedSqlServer.createDatabase("auth_a");
        DB_B = SharedSqlServer.createDatabase("auth_b");
        DB_OPS = SharedSqlServer.createDatabase("auth_ops");
        HydrogenMigrator migrator = new HydrogenMigrator();
        migrator.migrateAllDistricts(List.of(district("district-a", DB_A), district("district-b", DB_B)), 2);
        migrator.migrateOps(SharedSqlServer.dataSource(DB_OPS));

        AuthSecrets secrets = new AuthSecrets(Base64.getDecoder().decode(MASTER_KEY));
        byte[] secretA = secrets.encrypt("client-a-secret".getBytes(StandardCharsets.UTF_8),
                AuthSecrets.oidcClientSecretContext("district-a", idp.issuer("a"), "client-a"));

        execute(DB_A, """
                INSERT INTO dbo.districts (slug, name) VALUES (N'district-a', N'District A');
                INSERT INTO dbo.schools (district_id, name) VALUES (1, N'Alder Ridge High School');
                INSERT INTO dbo.students (school_id, sis_id, uic, first_name, last_name, grade_level, status)
                VALUES (1, N'A-1001', N'9940281741', N'Maya', N'Quillfeather', N'11', N'active');
                INSERT INTO dbo.users (email, display_name) VALUES
                    (N'alice@a.test', N'Alice Arbor'), (N'carol@a.test', N'Carol Cedar'), (N'dana@family.test', N'Dana Dogwood'),
                    (N'root@a.test', N'Break Glass'), (N'erin@family.test', N'Erin Elm'), (N'gone@a.test', N'Gone Away');
                UPDATE dbo.users SET status = N'inactive' WHERE email = N'gone@a.test';
                INSERT INTO dbo.auth_identities (user_id, provider, email)
                SELECT id, N'local', email FROM dbo.users WHERE email = N'root@a.test';
                """);
        executeWithBytes(DB_A, "INSERT INTO dbo.district_oidc_configs (provider, display_name, issuer_uri, client_id, "
                + "client_secret_ciphertext, require_mfa_amr, allowed_email_domains) "
                + "VALUES (N'entra', N'Alder Ridge staff sign-in', ?, N'client-a', ?, 1, N'a.test')", idp.issuer("a"), secretA);
        execute(DB_B, """
                INSERT INTO dbo.districts (slug, name) VALUES (N'district-b', N'District B');
                INSERT INTO dbo.schools (district_id, name) VALUES (1, N'Birchwood Middle School');
                INSERT INTO dbo.students (school_id, sis_id, uic, first_name, last_name, grade_level, status)
                VALUES (1, N'B-2001', N'1234567890', N'Tobias', N'Marrowby', N'07', N'active');
                INSERT INTO dbo.users (email, display_name) VALUES (N'bob@b.test', N'Bob Birch'), (N'bea@b.test', N'Bea Beech');
                """);
        executeWithBytes(DB_B, "INSERT INTO dbo.district_oidc_configs (provider, display_name, issuer_uri, client_id, "
                + "client_secret_ciphertext, require_mfa_amr) VALUES (N'google', N'Birchwood staff sign-in', ?, N'client-b', ?, 0)",
                idp.issuer("b"), null);
    }

    @AfterAll
    static void stopIdentityProvider() {
        if (testSessionRepo != null) {
            testSessionRepo.close();
            testSessionRepo = null;
        }
        if (testPools != null) {
            testPools.close();
            testPools = null;
        }
        if (testOpsPool != null) {
            testOpsPool.close();
            testOpsPool = null;
        }
        if (idp != null) {
            idp.close();
        }
        SharedSqlServer.dropDatabaseQuietly(DB_A);
        SharedSqlServer.dropDatabaseQuietly(DB_B);
        SharedSqlServer.dropDatabaseQuietly(DB_OPS);
    }

    // ---- the sign-in page and the CSP ------------------------------------------------------------------

    @Test
    void anAnonymousRequestIsSentToSignInAndTheSignInPageListsOnlyThisDistrictsProvider() throws Exception {
        Browser browser = new Browser("district-a.test", "198.51.100.1");

        HttpResponse<String> student = browser.get("/students/1");
        assertThat(student.statusCode()).isEqualTo(302);
        assertThat(student.headers().firstValue("Location")).hasValueSatisfying(l -> assertThat(l).endsWith("/sign-in"));

        HttpResponse<String> page = browser.get("/sign-in");
        assertThat(page.statusCode()).isEqualTo(200);
        String html = page.body();
        assertThat(html).startsWith("<!DOCTYPE html>").contains("/css/b3c.css").contains("Alder Ridge staff sign-in");
        assertThat(html).doesNotContain("Birchwood staff sign-in").contains("href=\"/oauth2/authorization/oidc-1\"");
        assertThat(html).containsPattern("<form[^>]*method=\"post\"[^>]*action=\"/sign-in/email\"");
        assertThat(html).containsPattern("name=\"_csrf\"[^>]*value=\"[^\"]+\"");
        assertThat(bannedWordsIn(html)).isEmpty();
        assertThat(page.headers().firstValue("Cache-Control")).hasValueSatisfying(v -> assertThat(v).contains("no-store"));
    }

    @Test
    void everyResponseCarriesAStrictNonceCspAndTheNonceChangesPerRequest() throws Exception {
        Browser browser = new Browser("district-a.test", "198.51.100.2");

        HttpResponse<String> first = browser.get("/sign-in");
        HttpResponse<String> second = browser.get("/sign-in");
        String csp = first.headers().firstValue("Content-Security-Policy").orElseThrow();

        assertThat(csp).contains("default-src 'self'").contains("object-src 'none'").contains("base-uri 'none'")
                .contains("frame-ancestors 'none'").contains("form-action 'self'")
                .doesNotContain("unsafe-inline").doesNotContain("unsafe-eval");
        String nonce = nonceOf(csp);
        assertThat(nonce).matches("[A-Za-z0-9+/=_-]{22,}");
        assertThat(csp).contains("script-src 'self' 'nonce-" + nonce + "'").contains("style-src 'self' 'nonce-" + nonce + "'");
        assertThat(first.body()).contains("nonce=\"" + nonce + "\"");
        assertThat(nonceOf(second.headers().firstValue("Content-Security-Policy").orElseThrow())).isNotEqualTo(nonce);
        assertThat(first.headers().firstValue("X-Content-Type-Options")).hasValue("nosniff");
        assertThat(first.headers().firstValue("X-Frame-Options")).hasValue("DENY");
        // Static files get the header too.
        assertThat(browser.get("/css/b3c.css").headers().firstValue("Content-Security-Policy")).isPresent();
    }

    @Test
    void theAuthTemplatesNameNoOtherProduct() throws Exception {
        for (String file : List.of("src/main/jte/auth/sign_in.jte", "src/main/jte/auth/verify_2fa.jte")) {
            assertThat(bannedWordsIn(java.nio.file.Files.readString(java.nio.file.Path.of(file)))).as(file).isEmpty();
        }
    }

    // ---- OIDC ------------------------------------------------------------------------------------------

    @Test
    void theSameRegistrationIdResolvesToEachDistrictsOwnProvider() throws Exception {
        HttpResponse<String> a = new Browser("district-a.test", "198.51.100.3").get("/oauth2/authorization/oidc-1");
        HttpResponse<String> b = new Browser("district-b.test", "198.51.100.3").get("/oauth2/authorization/oidc-1");

        assertThat(a.statusCode()).isEqualTo(302);
        String toA = a.headers().firstValue("Location").orElseThrow();
        assertThat(toA).startsWith(idp.issuer("a") + "/authorize?");
        assertThat(queryParams(toA)).containsEntry("client_id", "client-a")
                .containsEntry("redirect_uri", "http://district-a.test/login/oauth2/code/oidc-1")
                .containsKeys("nonce", "state");
        String toB = b.headers().firstValue("Location").orElseThrow();
        assertThat(toB).startsWith(idp.issuer("b") + "/authorize?");
        assertThat(queryParams(toB)).containsEntry("client_id", "client-b")
                .containsEntry("redirect_uri", "http://district-b.test/login/oauth2/code/oidc-1")
                .containsKey("code_challenge"); // a public client (no secret) uses PKCE

        HttpResponse<String> unknown = new Browser("district-a.test", "198.51.100.3").get("/oauth2/authorization/oidc-99");
        assertThat(unknown.headers().firstValue("Location").orElse("")).doesNotStartWith(idp.base());
    }

    @Test
    void anOidcSignInWithAMultiFactorAmrIsCompleteAndTheAccessLogNamesTheUser() throws Exception {
        Browser browser = new Browser("district-a.test", "198.51.100.4");
        browser.get("/sign-in");
        String anonymousSession = browser.cookie("HYDROGEN_SESSION");

        HttpResponse<String> done = browser.oidcSignIn("a", "oidc-1", "alice-subject", "alice@a.test", List.of("pwd", "mfa"));

        assertThat(done.statusCode()).isEqualTo(302);
        assertThat(done.headers().firstValue("Location")).hasValueSatisfying(l -> assertThat(l).endsWith("/"));
        assertThat(browser.cookie("HYDROGEN_SESSION")).isNotNull().isNotEqualTo(anonymousSession);
        // Client authentication used the decrypted secret.
        assertThat(idp.lastTokenAuthorization("a")).isEqualTo("Basic " + Base64.getEncoder()
                .encodeToString("client-a:client-a-secret".getBytes(StandardCharsets.UTF_8)));

        HttpResponse<String> student = browser.get("/students/1");
        assertThat(student.statusCode()).isEqualTo(200);
        assertThat(student.body()).contains("Quillfeather");

        long aliceId = userId(DB_A, "alice@a.test");
        Awaitility.await().atMost(Duration.ofSeconds(15)).until(() -> !accessLogUsers(DB_A, "/students/1").isEmpty());
        assertThat(accessLogUsers(DB_A, "/students/1")).contains(aliceId);
        assertThat(queryLong(DB_A, "SELECT COUNT(*) FROM dbo.auth_identities WHERE provider = N'oidc' AND subject = N'alice-subject' "
                + "AND user_id = " + aliceId)).isEqualTo(1);
    }

    @Test
    void anOidcSignInWithoutMultiFactorNeedsHydrogensOwnTotpAndRecoveryCodesAreSingleUse() throws Exception {
        Browser browser = new Browser("district-a.test", "198.51.100.5");
        HttpResponse<String> callback = browser.oidcSignIn("a", "oidc-1", "carol-subject", "carol@a.test", List.of("pwd"));

        assertThat(callback.headers().firstValue("Location")).hasValueSatisfying(l -> assertThat(l).endsWith("/sign-in/verify-2fa"));
        assertThat(browser.get("/students/1").statusCode()).isEqualTo(302); // the first factor alone opens nothing

        // No authenticator yet: the second-factor page enrols one.
        HttpResponse<String> enrol = browser.get("/sign-in/verify-2fa");
        assertThat(enrol.statusCode()).isEqualTo(200);
        assertThat(bannedWordsIn(enrol.body())).isEmpty();
        Matcher secretMatch = Pattern.compile("data-totp-secret=\"([A-Z2-7]+)\"").matcher(enrol.body());
        assertThat(secretMatch.find()).isTrue();
        byte[] secret = Base32.decode(secretMatch.group(1));

        HttpResponse<String> confirmed = browser.post("/sign-in/verify-2fa/enrol", Map.of("code", TotpCodes.at(secret, Instant.now())));
        assertThat(confirmed.statusCode()).isEqualTo(200);
        List<String> recoveryCodes = new ArrayList<>();
        Matcher codes = Pattern.compile("data-recovery-code>([a-z2-7]{4}-[a-z2-7]{4}-[a-z2-7]{4})<").matcher(confirmed.body());
        while (codes.find()) {
            recoveryCodes.add(codes.group(1));
        }
        assertThat(recoveryCodes).hasSize(10).doesNotHaveDuplicates();
        assertThat(browser.get("/students/1").statusCode()).isEqualTo(200);

        // Next time, a recovery code stands in for the authenticator, once.
        Browser again = new Browser("district-a.test", "198.51.100.5");
        again.oidcSignIn("a", "oidc-1", "carol-subject", "carol@a.test", List.of("pwd"));
        again.get("/sign-in/verify-2fa");
        HttpResponse<String> recovered = again.post("/sign-in/verify-2fa", Map.of("code", recoveryCodes.get(3)));
        assertThat(recovered.statusCode()).isEqualTo(302);
        assertThat(again.get("/students/1").statusCode()).isEqualTo(200);

        Browser third = new Browser("district-a.test", "198.51.100.5");
        third.oidcSignIn("a", "oidc-1", "carol-subject", "carol@a.test", List.of("pwd"));
        third.get("/sign-in/verify-2fa");
        HttpResponse<String> reused = third.post("/sign-in/verify-2fa", Map.of("code", recoveryCodes.get(3)));
        assertThat(reused.statusCode()).isEqualTo(200);
        assertThat(third.get("/students/1").statusCode()).isEqualTo(302);
    }

    @Test
    void anOidcSignInForSomeoneHydrogenDoesNotKnowOrWhoIsInactiveIsRefused() throws Exception {
        for (String email : List.of("stranger@a.test", "gone@a.test")) {
            Browser browser = new Browser("district-a.test", "198.51.100.6");
            HttpResponse<String> callback = browser.oidcSignIn("a", "oidc-1", email + "-subject", email, List.of("mfa"));

            assertThat(callback.headers().firstValue("Location")).as(email)
                    .hasValueSatisfying(l -> assertThat(l).contains("/sign-in?error"));
            assertThat(browser.get("/students/1").statusCode()).as(email).isEqualTo(302);
        }
    }

    @Test
    void aSessionCookieFromOneDistrictIsAnonymousOnAnother() throws Exception {
        Browser a = new Browser("district-a.test", "198.51.100.7");
        a.oidcSignIn("a", "oidc-1", "alice-subject", "alice@a.test", List.of("mfa"));
        assertThat(a.get("/students/1").statusCode()).isEqualTo(200);

        Browser b = new Browser("district-b.test", "198.51.100.7");
        b.cookies.putAll(a.cookies);
        HttpResponse<String> crossed = b.get("/students/1");

        assertThat(crossed.statusCode()).isEqualTo(302);
        assertThat(crossed.body()).doesNotContain("Marrowby").doesNotContain("Quillfeather");
    }

    // ---- email codes -----------------------------------------------------------------------------------

    @Test
    void anEmailCodeSignsInOnceAndOnlyBeforeItExpires() throws Exception {
        Browser browser = new Browser("district-a.test", "198.51.100.8");
        browser.get("/sign-in");
        HttpResponse<String> sent = browser.post("/sign-in/email", Map.of("email", "Dana@Family.test"));
        assertThat(sent.statusCode()).isEqualTo(200);
        assertThat(sent.body()).containsPattern("action=\"/sign-in/email/verify\"");
        String code = MAIL.lastCodeFor("dana@family.test");
        assertThat(code).matches("\\d{6}");

        Map<String, Object> row = latestChallenge(DB_A, "dana@family.test");
        assertThat((byte[]) row.get("code_hash")).hasSize(32).isNotEqualTo(sha256(code));
        assertThat(((Number) row.get("ttl_seconds")).longValue()).isBetween(595L, 601L);

        HttpResponse<String> wrong = browser.post("/sign-in/email/verify", Map.of("email", "dana@family.test", "code", flip(code)));
        assertThat(wrong.statusCode()).isEqualTo(200);
        assertThat(browser.get("/students/1").statusCode()).isEqualTo(302);

        HttpResponse<String> right = browser.post("/sign-in/email/verify", Map.of("email", "dana@family.test", "code", code));
        assertThat(right.statusCode()).isEqualTo(302);
        assertThat(browser.get("/students/1").statusCode()).isEqualTo(200);

        Browser replay = new Browser("district-a.test", "198.51.100.8");
        replay.get("/sign-in");
        replay.post("/sign-in/email/verify", Map.of("email", "dana@family.test", "code", code));
        assertThat(replay.get("/students/1").statusCode()).as("a used code is spent").isEqualTo(302);

        Browser late = new Browser("district-a.test", "198.51.100.8");
        late.get("/sign-in");
        late.post("/sign-in/email", Map.of("email", "dana@family.test"));
        String lateCode = MAIL.lastCodeFor("dana@family.test");
        execute(DB_A, "UPDATE dbo.otp_challenges SET expires_at = DATEADD(SECOND, -1, SYSUTCDATETIME()) "
                + "WHERE id = (SELECT MAX(id) FROM dbo.otp_challenges WHERE email = N'dana@family.test')");
        late.post("/sign-in/email/verify", Map.of("email", "dana@family.test", "code", lateCode));
        assertThat(late.get("/students/1").statusCode()).as("an expired code").isEqualTo(302);
    }

    @Test
    void staffOidcDomainAndBreakGlassAccountsCannotBypassViaEmailOtp() throws Exception {
        int before = MAIL.count();
        Browser browser = new Browser("district-a.test", "198.51.100.99");
        browser.get("/sign-in");
        assertThat(browser.post("/sign-in/email", Map.of("email", "alice@a.test")).statusCode()).isEqualTo(200);
        assertThat(browser.post("/sign-in/email", Map.of("email", "root@a.test")).statusCode()).isEqualTo(200);
        assertThat(MAIL.count()).as("no OTP code may be sent to OIDC-domain or break-glass accounts").isEqualTo(before);
    }

    @Test
    void privilegedEmailOtpForcesMfaEnrolmentUnlessDisabledByDistrictPolicy() throws Exception {
        execute(DB_B, """
                UPDATE dbo.district_oidc_configs SET enabled = 0;
                INSERT INTO dbo.users (email, display_name) VALUES
                    (N'liaison@b.test', N'Lin Liaison'),
                    (N'nurse@b.test', N'Nora Nurse');
                INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id, active)
                    SELECT u.id, r.id, NULL, 1
                    FROM dbo.users u, dbo.roles r
                    WHERE u.email = N'liaison@b.test' AND r.role_key = N'student_stability_liaison';
                INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id, active)
                    SELECT u.id, r.id, 1, 1
                    FROM dbo.users u, dbo.roles r
                    WHERE u.email = N'nurse@b.test' AND r.role_key = N'school_nurse';
                """);
        try {
            // 1. Default policy (require_mfa_for_privileged = 1): Email OTP MUST NOT complete 1FA sign-in;
            //    it must redirect to /sign-in/verify-2fa in enrolment mode.
            Browser liaison = new Browser("district-b.test", "198.51.100.77");
            liaison.get("/sign-in");
            assertThat(liaison.post("/sign-in/email", Map.of("email", "liaison@b.test")).statusCode()).isEqualTo(200);
            String otp1 = MAIL.lastCodeFor("liaison@b.test");
            assertThat(otp1).matches("\\d{6}");
            HttpResponse<String> verified1 = liaison.post("/sign-in/email/verify",
                    Map.of("email", "liaison@b.test", "code", otp1));
            assertThat(verified1.statusCode()).isEqualTo(302);
            assertThat(verified1.headers().firstValue("Location"))
                    .hasValueSatisfying(l -> assertThat(l).endsWith("/sign-in/verify-2fa"));
            assertThat(liaison.get("/students/1").statusCode())
                    .as("privileged user cannot access app before completing MFA enrolment")
                    .isEqualTo(302);

            HttpResponse<String> enrolPage = liaison.get("/sign-in/verify-2fa");
            assertThat(enrolPage.statusCode()).isEqualTo(200);
            Matcher secretMatch = Pattern.compile("data-totp-secret=\"([A-Z2-7]+)\"").matcher(enrolPage.body());
            assertThat(secretMatch.find()).as("MFA enrolment secret presented").isTrue();
            byte[] secret = Base32.decode(secretMatch.group(1));
            HttpResponse<String> enrolled = liaison.post("/sign-in/verify-2fa/enrol",
                    Map.of("code", TotpCodes.at(secret, Instant.now())));
            assertThat(enrolled.statusCode()).isEqualTo(200);
            assertThat(liaison.get("/students/1").statusCode()).isEqualTo(200);

            // 2. When explicitly disabled by district policy (require_mfa_for_privileged = 0), Email OTP completes.
            execute(DB_B, "UPDATE dbo.district_passkey_policies SET require_mfa_for_privileged = 0 WHERE id = 1");
            Browser nurse = new Browser("district-b.test", "198.51.100.78");
            nurse.get("/sign-in");
            assertThat(nurse.post("/sign-in/email", Map.of("email", "nurse@b.test")).statusCode()).isEqualTo(200);
            String otp2 = MAIL.lastCodeFor("nurse@b.test");
            HttpResponse<String> verified2 = nurse.post("/sign-in/email/verify",
                    Map.of("email", "nurse@b.test", "code", otp2));
            assertThat(verified2.statusCode()).isEqualTo(302);
            assertThat(verified2.headers().firstValue("Location"))
                    .hasValueSatisfying(l -> assertThat(l).endsWith("/"));
            assertThat(nurse.get("/students/1").statusCode()).isEqualTo(200);
        } finally {
            execute(DB_B, """
                    UPDATE dbo.district_passkey_policies SET require_mfa_for_privileged = 1 WHERE id = 1;
                    UPDATE dbo.district_oidc_configs SET enabled = 1;
                    """);
        }
    }

    @Test
    void oidcPolicyRejectsFalseEmailVerifiedAndSingleFactorAmr() {
        var config = new org.hydrogen.domain.auth.DistrictOidcConfig(
                1L, "entra", "Entra", "https://idp.test", "cid", null, List.of("openid", "email"), true, List.of("a.test"));
        assertThat(org.hydrogen.domain.auth.OidcSignInPolicy.mayLinkByEmail(config, "alice@a.test", Boolean.FALSE))
                .isFalse();
        assertThat(org.hydrogen.domain.auth.OidcSignInPolicy.mayLinkByEmail(config, "alice@a.test", Boolean.TRUE))
                .isTrue();
        assertThat(org.hydrogen.domain.auth.OidcSignInPolicy.amrShowsMultiFactor(List.of("otp"))).isFalse();
        assertThat(org.hydrogen.domain.auth.OidcSignInPolicy.amrShowsMultiFactor(List.of("pwd", "otp"))).isTrue();
        assertThat(org.hydrogen.domain.auth.OidcSignInPolicy.amrShowsMultiFactor(List.of("mfa"))).isTrue();
    }

    @Test
    void aCodeStopsWorkingAfterFiveWrongGuessesAndAnUnknownAddressGetsTheSameAnswer() throws Exception {
        Browser browser = new Browser("district-a.test", "198.51.100.9");
        browser.get("/sign-in");
        browser.post("/sign-in/email", Map.of("email", "erin@family.test"));
        String code = MAIL.lastCodeFor("erin@family.test");
        for (int i = 0; i < 5; i++) {
            browser.post("/sign-in/email/verify", Map.of("email", "erin@family.test", "code", flip(code)));
        }
        browser.post("/sign-in/email/verify", Map.of("email", "erin@family.test", "code", code));
        assertThat(browser.get("/students/1").statusCode()).isEqualTo(302);
        assertThat(((Number) latestChallenge(DB_A, "erin@family.test").get("attempts")).intValue()).isEqualTo(5);

        int mailsBefore = MAIL.count();
        Browser stranger = new Browser("district-a.test", "198.51.100.9");
        stranger.get("/sign-in");
        HttpResponse<String> known = browser.post("/sign-in/email", Map.of("email", "erin@family.test"));
        HttpResponse<String> unknown = stranger.post("/sign-in/email", Map.of("email", "nobody@a.test"));
        assertThat(unknown.statusCode()).isEqualTo(known.statusCode());
        assertThat(stripVolatile(unknown.body())).isEqualTo(stripVolatile(known.body()).replace("erin@family.test", "nobody@a.test"));
        assertThat(MAIL.count()).isEqualTo(mailsBefore + 1); // erin's, not the stranger's
    }

    @Test
    void codeRequestsAreLimitedPerAddressAndPerClient() throws Exception {
        Browser browser = new Browser("district-b.test", "203.0.113.10");
        browser.get("/sign-in");
        for (int i = 0; i < 5; i++) {
            assertThat(browser.post("/sign-in/email", Map.of("email", "bob@b.test")).statusCode()).isEqualTo(200);
        }
        int mails = MAIL.count();
        assertThat(browser.post("/sign-in/email", Map.of("email", "bob@b.test")).statusCode()).isEqualTo(429);
        assertThat(MAIL.count()).isEqualTo(mails);
        assertThat(queryLong(DB_B, "SELECT COUNT(*) FROM dbo.otp_challenges WHERE email = N'bob@b.test'")).isEqualTo(5);

        Browser spray = new Browser("district-b.test", "203.0.113.11");
        spray.get("/sign-in");
        for (int i = 0; i < 8; i++) {
            assertThat(spray.post("/sign-in/email", Map.of("email", "spray" + i + "@b.test")).statusCode()).isEqualTo(200);
        }
        assertThat(spray.post("/sign-in/email", Map.of("email", "spray9@b.test")).statusCode()).isEqualTo(429);
    }

    // ---- break-glass -----------------------------------------------------------------------------------

    @Test
    void breakGlassNeedsThePasswordThenATotpCodeThatCannotBeReplayed() throws Exception {
        DataSource a = pools.primaryFor(registry.findBySlug("district-a").orElseThrow());
        long rootId = userId(DB_A, "root@a.test");
        TotpService.Enrolment enrolment = totp.enrol(a, "district-a", rootId, "Break-glass card");
        byte[] secret = Base32.decode(enrolment.secretBase32());
        assertThat(totp.confirm(a, "district-a", rootId, TotpCodes.at(secret, Instant.now().minusSeconds(30)))).isTrue();
        List<String> recovery = totp.regenerateRecoveryCodes(a, rootId);

        Browser wrong = new Browser("district-a.test", "198.51.100.12");
        wrong.get("/sign-in");
        HttpResponse<String> refused = wrong.post("/sign-in/break-glass", Map.of("email", "root@a.test", "password", "nope"));
        assertThat(refused.statusCode()).isEqualTo(200);
        assertThat(wrong.get("/sign-in/verify-2fa").statusCode()).isEqualTo(302);

        Browser browser = new Browser("district-a.test", "198.51.100.12");
        browser.get("/sign-in");
        HttpResponse<String> first = browser.post("/sign-in/break-glass", Map.of("email", "root@a.test", "password", BREAK_GLASS_PASSWORD));
        assertThat(first.headers().firstValue("Location")).hasValueSatisfying(l -> assertThat(l).endsWith("/sign-in/verify-2fa"));
        assertThat(browser.get("/students/1").statusCode()).isEqualTo(302);
        HttpResponse<String> verifyPage = browser.get("/sign-in/verify-2fa");
        assertThat(verifyPage.body()).doesNotContain("data-totp-secret"); // break-glass never enrols on the spot
        String code = TotpCodes.at(secret, Instant.now());
        assertThat(browser.post("/sign-in/verify-2fa", Map.of("code", code)).statusCode()).isEqualTo(302);
        assertThat(browser.get("/students/1").statusCode()).isEqualTo(200);

        Browser replay = new Browser("district-a.test", "198.51.100.12");
        replay.get("/sign-in");
        replay.post("/sign-in/break-glass", Map.of("email", "root@a.test", "password", BREAK_GLASS_PASSWORD));
        replay.get("/sign-in/verify-2fa");
        assertThat(replay.post("/sign-in/verify-2fa", Map.of("code", code)).statusCode()).isEqualTo(200);
        assertThat(replay.get("/students/1").statusCode()).as("a TOTP code works once").isEqualTo(302);
        assertThat(replay.post("/sign-in/verify-2fa", Map.of("code", recovery.getFirst())).statusCode()).isEqualTo(302);
        assertThat(replay.get("/students/1").statusCode()).isEqualTo(200);
    }

    @Test
    void breakGlassIsRefusedWithoutALocalIdentityOrWithoutAnAuthenticator() throws Exception {
        // alice has a configured password hash but no local identity row; nobody else has a hash at all.
        Browser browser = new Browser("district-a.test", "198.51.100.13");
        browser.get("/sign-in");
        HttpResponse<String> alice = browser.post("/sign-in/break-glass", Map.of("email", "alice@a.test", "password", BREAK_GLASS_PASSWORD));
        HttpResponse<String> dana = browser.post("/sign-in/break-glass", Map.of("email", "dana@family.test", "password", BREAK_GLASS_PASSWORD));

        assertThat(alice.statusCode()).isEqualTo(200);
        assertThat(dana.statusCode()).isEqualTo(200);
        assertThat(browser.get("/sign-in/verify-2fa").statusCode()).isEqualTo(302);
    }

    // ---- CSRF ------------------------------------------------------------------------------------------

    @Test
    void privacyBlurNeedsTheCsrfTokenFromTheShell() throws Exception {
        Browser browser = signedInWithEmailCode("district-a.test", "198.51.100.14", "dana@family.test");

        HttpResponse<String> forged = browser.postWithoutToken("/ui/privacy-blur", Map.of("blur", "on", "next", "/students/1"));
        assertThat(forged.statusCode()).isEqualTo(403);

        HttpResponse<String> page = browser.get("/students/1");
        assertThat(page.body()).containsPattern("(?s)<form[^>]*action=\"/ui/privacy-blur\".*?name=\"_csrf\"[^>]*value=\"[^\"]+\".*?</form>");
        HttpResponse<String> toggled = browser.post("/ui/privacy-blur", Map.of("blur", "on", "next", "/students/1"));
        assertThat(toggled.statusCode()).isEqualTo(303);
        assertThat(toggled.headers().firstValue("Location")).hasValue("/students/1");
    }

    @Test
    void signInFormsNeedTheCsrfTokenToo() throws Exception {
        Browser browser = new Browser("district-a.test", "198.51.100.15");
        browser.get("/sign-in");
        assertThat(browser.postWithoutToken("/sign-in/email", Map.of("email", "dana@family.test")).statusCode()).isEqualTo(403);
    }

    // ---- async dispatch ----------------------------------------------------------------------------------

    @Test
    void aSignedInEventStreamRunsToItsEndWithoutTheAsyncDispatchBeingRefused(
            org.springframework.boot.test.system.CapturedOutput output) throws Exception {
        Browser browser = signedInWithEmailCode("district-a.test", "198.51.100.19", "dana@family.test");
        assertThat(new Browser("district-a.test", "198.51.100.19").get("/events/stream?channel=t").statusCode())
                .as("anonymous").isEqualTo(302);

        HttpResponse<String> stream = browser.send(browser.base("/events/stream?channel=user:3:todos")
                .header("Accept", "text/event-stream").GET());

        assertThat(stream.statusCode()).isEqualTo(200);
        assertThat(stream.body()).contains(": keep-alive");
        Thread.sleep(500); // the completion dispatch runs after the body ends
        assertThat(output.getAll()).doesNotContain("AccessDeniedException").doesNotContain("Cannot call sendRedirect")
                .doesNotContain("Unable to handle the Spring Security Exception");
    }

    // ---- sessions --------------------------------------------------------------------------------------

    @Test
    void sessionRowsAreUtf8JsonAndCarryTheirDistrict() throws Exception {
        // Leave behind every kind of session state: a full sign-in in each district, an OIDC redirect that was
        // never finished, a pending second factor, and a failed sign-in.
        new Browser("district-a.test", "198.51.100.16").oidcSignIn("a", "oidc-1", "alice-subject", "alice@a.test", List.of("mfa"));
        signedInWithEmailCode("district-b.test", "198.51.100.16", "bea@b.test");
        new Browser("district-b.test", "198.51.100.16").get("/oauth2/authorization/oidc-1");
        new Browser("district-a.test", "198.51.100.16").oidcSignIn("a", "oidc-1", "carol-subject", "carol@a.test", List.of("pwd"));
        Browser failed = new Browser("district-a.test", "198.51.100.16");
        failed.get("/sign-in");
        failed.post("/sign-in/break-glass", Map.of("email", "root@a.test", "password", "wrong"));

        List<Map<String, Object>> attributes = opsRows("SELECT a.attribute_name, a.attribute_bytes, a.district_slug, s.district_slug AS session_slug "
                + "FROM dbo.spring_session_attributes a JOIN dbo.spring_session s ON s.primary_id = a.session_primary_id");
        assertThat(attributes).isNotEmpty();
        for (Map<String, Object> row : attributes) {
            byte[] bytes = (byte[]) row.get("attribute_bytes");
            String name = (String) row.get("attribute_name");
            assertThat(bytes.length >= 2 && (bytes[0] & 0xFF) == 0xAC && (bytes[1] & 0xFF) == 0xED)
                    .as("%s is not Java serialization", name).isFalse();
            String text = strictUtf8(bytes);
            JsonNode json = JSON.readTree(text);
            assertThat(json.isObject()).as("%s is a JSON object: %s", name, text).isTrue();
            assertThat(json.get("type")).as(name).isNotNull();
            assertThat(row.get("district_slug")).as("%s has a district", name).isNotNull().isEqualTo(row.get("session_slug"));
        }
        assertThat(attributes).extracting(r -> r.get("attribute_name")).contains(
                HydrogenSessionConfig.DISTRICT_ATTRIBUTE, AuthUserSecurityContextRepository.AUTH_USER_ATTRIBUTE,
                SessionCsrfTokenRepository.ATTRIBUTE, JsonSessionAuthorizationRequestRepository.ATTRIBUTE,
                SignInController.PENDING_ATTRIBUTE);

        List<Map<String, Object>> sessions = opsRows("SELECT district_slug, max_inactive_interval FROM dbo.spring_session");
        assertThat(sessions).allSatisfy(s -> {
            assertThat(s.get("district_slug")).isIn("district-a", "district-b");
            assertThat(((Number) s.get("max_inactive_interval")).intValue()).isIn(900, 1800);
        });
        assertThat(sessions).extracting(s -> s.get("district_slug")).contains("district-a", "district-b");
    }

    @Test
    void theIdleTimeoutSlidesWithUseAndThenSignsTheUserOut() throws Exception {
        Browser browser = signedInWithEmailCode("district-a.test", "198.51.100.17", "dana@family.test");
        String sessionId = browser.cookie("HYDROGEN_SESSION");
        String sessionIdSql = sessionIdOf(sessionId);

        executeOps("UPDATE dbo.spring_session SET last_access_time = last_access_time - 1200000, expiry_time = expiry_time - 1200000 "
                + "WHERE session_id = '" + sessionIdSql + "'");
        assertThat(browser.get("/students/1").statusCode()).as("20 idle minutes is inside the window").isEqualTo(200);
        long lastAccess = queryOpsLong("SELECT last_access_time FROM dbo.spring_session WHERE session_id = '" + sessionIdSql + "'");
        assertThat(System.currentTimeMillis() - lastAccess).as("the request slid the window").isLessThan(60_000);

        executeOps("UPDATE dbo.spring_session SET last_access_time = last_access_time - 1860000, expiry_time = expiry_time - 1860000 "
                + "WHERE session_id = '" + sessionIdSql + "'");
        HttpResponse<String> expired = browser.get("/students/1");
        assertThat(expired.statusCode()).as("31 idle minutes signs out").isEqualTo(302);
        assertThat(expired.headers().firstValue("Location")).hasValueSatisfying(l -> assertThat(l).endsWith("/sign-in"));
    }

    @Test
    void signingOutEndsTheSession() throws Exception {
        Browser browser = signedInWithEmailCode("district-a.test", "198.51.100.18", "dana@family.test");
        String sessionIdSql = sessionIdOf(browser.cookie("HYDROGEN_SESSION"));
        browser.get("/students/1");

        HttpResponse<String> out = browser.post("/sign-out", Map.of());
        assertThat(out.statusCode()).isEqualTo(302);
        assertThat(browser.get("/students/1").statusCode()).isEqualTo(302);
        assertThat(queryOpsLong("SELECT COUNT(*) FROM dbo.spring_session WHERE session_id = '" + sessionIdSql + "'")).isZero();
    }

    // ---- helpers ---------------------------------------------------------------------------------------

    private Browser signedInWithEmailCode(String host, String ip, String email) throws Exception {
        Browser browser = new Browser(host, ip);
        browser.get("/sign-in");
        assertThat(browser.post("/sign-in/email", Map.of("email", email)).statusCode()).isEqualTo(200);
        HttpResponse<String> verified = browser.post("/sign-in/email/verify", Map.of("email", email, "code", MAIL.lastCodeFor(email)));
        assertThat(verified.statusCode()).isEqualTo(302);
        return browser;
    }

    private static String sessionIdOf(String cookieValue) {
        // DefaultCookieSerializer base64-encodes the session id.
        return new String(Base64.getDecoder().decode(cookieValue), StandardCharsets.US_ASCII);
    }

    private static String nonceOf(String csp) {
        Matcher m = Pattern.compile("'nonce-([^']+)'").matcher(csp);
        assertThat(m.find()).as("a nonce in %s", csp).isTrue();
        return m.group(1);
    }

    private static String stripVolatile(String html) {
        return html.replaceAll("nonce=\"[^\"]*\"", "").replaceAll("name=\"_csrf\" value=\"[^\"]*\"", "");
    }

    private static String flip(String code) {
        char last = code.charAt(5);
        return code.substring(0, 5) + (last == '9' ? '0' : (char) (last + 1));
    }

    private static byte[] sha256(String text) throws Exception {
        return java.security.MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8));
    }

    private static String strictUtf8(byte[] bytes) throws CharacterCodingException {
        return StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes))
                .toString();
    }

    private static List<String> bannedWordsIn(String text) {
        String lower = text.toLowerCase(Locale.ROOT);
        return BANNED_WORDS.stream().filter(w -> lower.contains(w.toLowerCase(Locale.ROOT))).toList();
    }

    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    private static Map<String, String> queryParams(String uri) {
        Map<String, String> params = new HashMap<>();
        String query = URI.create(uri).getRawQuery();
        for (String pair : query.split("&")) {
            int eq = pair.indexOf('=');
            params.put(URLDecoder.decode(pair.substring(0, eq), StandardCharsets.UTF_8),
                    URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8));
        }
        return params;
    }

    private static long userId(String db, String email) throws SQLException {
        return queryLong(db, "SELECT id FROM dbo.users WHERE email = N'" + email + "'");
    }

    private static List<Long> accessLogUsers(String db, String path) throws SQLException {
        List<Long> users = new ArrayList<>();
        try (Connection c = connect(jdbcUrl(db));
                var s = c.prepareStatement("SELECT user_id FROM dbo.access_log_entries WHERE path = ? AND user_id IS NOT NULL")) {
            s.setString(1, path);
            try (ResultSet r = s.executeQuery()) {
                while (r.next()) {
                    users.add(r.getLong(1));
                }
            }
        }
        return users;
    }

    private static Map<String, Object> latestChallenge(String db, String email) throws SQLException {
        List<Map<String, Object>> rows = rows(jdbcUrl(db), "SELECT TOP (1) code_hash, attempts, "
                + "DATEDIFF(SECOND, created_at, expires_at) AS ttl_seconds FROM dbo.otp_challenges WHERE email = N'" + email
                + "' ORDER BY id DESC");
        return rows.getFirst();
    }

    private static long queryLong(String db, String sql) throws SQLException {
        return ((Number) rows(jdbcUrl(db), sql).getFirst().values().iterator().next()).longValue();
    }

    private static long queryOpsLong(String sql) throws SQLException {
        return queryLong(DB_OPS, sql);
    }

    private static List<Map<String, Object>> opsRows(String sql) throws SQLException {
        return rows(jdbcUrl(DB_OPS), sql);
    }

    private static List<Map<String, Object>> rows(String url, String sql) throws SQLException {
        List<Map<String, Object>> rows = new ArrayList<>();
        try (Connection c = connect(url); Statement s = c.createStatement(); ResultSet r = s.executeQuery(sql)) {
            int columns = r.getMetaData().getColumnCount();
            while (r.next()) {
                Map<String, Object> row = new LinkedHashMap<>();
                for (int i = 1; i <= columns; i++) {
                    row.put(r.getMetaData().getColumnLabel(i), r.getObject(i));
                }
                rows.add(row);
            }
        }
        return rows;
    }

    private static void execute(String db, String sql) throws SQLException {
        try (Connection c = connect(jdbcUrl(db)); Statement s = c.createStatement()) {
            s.execute(sql);
        }
    }

    private static void executeOps(String sql) throws SQLException {
        execute(DB_OPS, sql);
    }

    private static void executeWithBytes(String db, String sql, String text, byte[] bytes) throws SQLException {
        try (Connection c = connect(jdbcUrl(db)); var s = c.prepareStatement(sql)) {
            s.setString(1, text);
            s.setBytes(2, bytes);
            s.executeUpdate();
        }
    }

    private static Connection connect(String url) throws SQLException {
        return DriverManager.getConnection(url, SharedSqlServer.username(), SharedSqlServer.password());
    }

    private static String jdbcUrl(String database) {
        return SharedSqlServer.jdbcUrl(database);
    }

    private static TenantDescriptor district(String slug, String database) {
        return new TenantDescriptor(slug, "District " + slug, Set.of(slug + ".test"), jdbcUrl(database), null,
                SharedSqlServer.username(), SharedSqlServer.password(), null, null, TenantDescriptor.STATUS_ACTIVE);
    }

    /** One browser: its own cookie jar and client address, never following redirects. */
    final class Browser {

        final String host;
        final String ip;
        final Map<String, String> cookies = new LinkedHashMap<>();
        private final HttpClient http = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();
        private String csrf;

        Browser(String host, String ip) {
            this.host = host;
            this.ip = ip;
        }

        String cookie(String name) {
            return cookies.get(name);
        }

        HttpResponse<String> get(String path) throws Exception {
            return send(base(path).header("Accept", "text/html").GET());
        }

        HttpResponse<String> post(String path, Map<String, String> form) throws Exception {
            Map<String, String> withToken = new LinkedHashMap<>(form);
            if (csrf != null) {
                withToken.put("_csrf", csrf);
            }
            return postWithoutToken(path, withToken);
        }

        HttpResponse<String> postWithoutToken(String path, Map<String, String> form) throws Exception {
            StringBuilder body = new StringBuilder();
            form.forEach((k, v) -> body.append(body.isEmpty() ? "" : "&").append(encode(k)).append('=').append(encode(v)));
            return send(base(path)
                    .header("Accept", "text/html")
                    .header("Content-Type", "application/x-www-form-urlencoded")
                    .POST(HttpRequest.BodyPublishers.ofString(body.toString())));
        }

        /** Starts the OIDC redirect, has the identity provider issue a token for the claims, and follows the callback. */
        HttpResponse<String> oidcSignIn(String tenant, String registrationId, String subject, String email, List<String> amr)
                throws Exception {
            HttpResponse<String> start = get("/oauth2/authorization/" + registrationId);
            assertThat(start.statusCode()).as("redirect to the identity provider").isEqualTo(302);
            Map<String, String> authorize = queryParams(start.headers().firstValue("Location").orElseThrow());
            String code = idp.issueCode(tenant, authorize.get("client_id"), authorize.get("nonce"), subject, email, amr);
            return get("/login/oauth2/code/" + registrationId + "?code=" + encode(code) + "&state=" + encode(authorize.get("state")));
        }

        HttpRequest.Builder base(String path) {
            HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                    .header("X-Forwarded-Host", host)
                    .header("X-Forwarded-For", ip);
            if (!cookies.isEmpty()) {
                StringBuilder cookie = new StringBuilder();
                cookies.forEach((k, v) -> cookie.append(cookie.isEmpty() ? "" : "; ").append(k).append('=').append(v));
                builder.header("Cookie", cookie.toString());
            }
            return builder;
        }

        HttpResponse<String> send(HttpRequest.Builder request) throws Exception {
            HttpResponse<String> response = http.send(request.build(), HttpResponse.BodyHandlers.ofString());
            for (String setCookie : response.headers().allValues("Set-Cookie")) {
                String pair = setCookie.split(";", 2)[0];
                int eq = pair.indexOf('=');
                String name = pair.substring(0, eq).trim();
                String value = pair.substring(eq + 1).trim();
                if (value.isEmpty() || setCookie.toLowerCase(Locale.ROOT).contains("max-age=0")) {
                    cookies.remove(name);
                } else {
                    cookies.put(name, value);
                }
            }
            Matcher token = Pattern.compile("name=\"_csrf\" value=\"([^\"]+)\"").matcher(response.body() == null ? "" : response.body());
            if (token.find()) {
                csrf = token.group(1);
            }
            return response;
        }
    }

    /** Codes "sent" by email, kept for the test to read. */
    static final class CapturingOtpDelivery implements OtpDelivery {

        private final List<String[]> sent = new CopyOnWriteArrayList<>();

        @Override
        public void send(String districtSlug, String email, String code) {
            sent.add(new String[] {email.toLowerCase(Locale.ROOT), code});
        }

        String lastCodeFor(String email) {
            for (int i = sent.size() - 1; i >= 0; i--) {
                if (sent.get(i)[0].equals(email)) {
                    return sent.get(i)[1];
                }
            }
            throw new AssertionError("no code was sent to " + email);
        }

        int count() {
            return sent.size();
        }
    }

    /**
     * Two OIDC issuers ({@code /a} and {@code /b}) on one local HTTP server: discovery, a JWKS, and a token
     * endpoint that answers a code the test issued with an RS256 ID token for the claims it chose.
     */
    static final class FakeIdentityProvider implements AutoCloseable {

        private final HttpServer server;
        private final RSAKey key;
        private final Map<String, JWTClaimsSet> codes = new ConcurrentHashMap<>();
        private final Map<String, String> lastAuthorization = new ConcurrentHashMap<>();

        FakeIdentityProvider() throws Exception {
            KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
            generator.initialize(2048);
            KeyPair pair = generator.generateKeyPair();
            key = new RSAKey.Builder((RSAPublicKey) pair.getPublic()).privateKey((RSAPrivateKey) pair.getPrivate())
                    .keyID("test-key").build();
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            for (String tenant : List.of("a", "b")) {
                server.createContext("/" + tenant + "/.well-known/openid-configuration", ex -> json(ex, discovery(tenant)));
                server.createContext("/" + tenant + "/jwks", ex -> json(ex, new JWKSet(key.toPublicJWK()).toString()));
                server.createContext("/" + tenant + "/token", ex -> token(tenant, ex));
            }
            server.start();
        }

        String base() {
            return "http://127.0.0.1:" + server.getAddress().getPort();
        }

        String issuer(String tenant) {
            return base() + "/" + tenant;
        }

        String lastTokenAuthorization(String tenant) {
            return lastAuthorization.get(tenant);
        }

        String issueCode(String tenant, String clientId, String nonce, String subject, String email, List<String> amr) {
            Instant now = Instant.now();
            JWTClaimsSet claims = new JWTClaimsSet.Builder()
                    .issuer(issuer(tenant))
                    .subject(subject)
                    .audience(clientId)
                    .issueTime(Date.from(now))
                    .expirationTime(Date.from(now.plusSeconds(300)))
                    .claim("nonce", nonce)
                    .claim("email", email)
                    .claim("email_verified", true)
                    .claim("name", subject)
                    .claim("amr", amr)
                    .build();
            String code = tenant + "-" + java.util.UUID.randomUUID();
            codes.put(code, claims);
            return code;
        }

        private String discovery(String tenant) {
            String issuer = issuer(tenant);
            return """
                    {"issuer":"%1$s","authorization_endpoint":"%1$s/authorize","token_endpoint":"%1$s/token",
                     "jwks_uri":"%1$s/jwks","response_types_supported":["code"],"subject_types_supported":["public"],
                     "id_token_signing_alg_values_supported":["RS256"],"scopes_supported":["openid","profile","email"],
                     "token_endpoint_auth_methods_supported":["client_secret_basic","none"]}
                    """.formatted(issuer);
        }

        private void token(String tenant, HttpExchange exchange) throws IOException {
            String form = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            Map<String, String> params = queryParams("http://x/?" + form);
            String authorization = exchange.getRequestHeaders().getFirst("Authorization");
            lastAuthorization.put(tenant, authorization == null ? "none" : authorization);
            JWTClaimsSet claims = codes.remove(params.get("code"));
            if (claims == null) {
                byte[] body = "{\"error\":\"invalid_grant\"}".getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(400, body.length);
                exchange.getResponseBody().write(body);
                exchange.close();
                return;
            }
            try {
                SignedJWT jwt = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.RS256).keyID(key.getKeyID()).build(), claims);
                jwt.sign(new RSASSASigner(key));
                json(exchange, "{\"access_token\":\"at-" + java.util.UUID.randomUUID() + "\",\"token_type\":\"Bearer\","
                        + "\"expires_in\":300,\"scope\":\"openid profile email\",\"id_token\":\"" + jwt.serialize() + "\"}");
            } catch (Exception e) {
                throw new IOException(e);
            }
        }

        private static void json(HttpExchange exchange, String json) throws IOException {
            byte[] body = json.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        }

        @Override
        public void close() {
            server.stop(0);
        }
    }

    // ---- the application under test --------------------------------------------------------------------

    /** The real web stack plus sign-in; sessions live in the separate ops database, as in multi mode. */
    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration(excludeName = "org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration")
    @Import({HydrogenSecurityConfig.class, HydrogenSessionConfig.class, SignInController.class,
            SmokeStudentController.class, SmokeStudentRepository.class, PrivacyBlurController.class, PrivacyBlurFilter.class,
            AccessLogWebConfig.class, AccessLogRepository.class,
            org.hydrogen.web.events.SseStreamController.class, org.hydrogen.web.events.LiveEventPublisher.class})
    static class TestApp {

        @Bean
        SmartInitializingSingleton captureSessionRepository(DistrictSessionRepository sessionRepository) {
            return () -> testSessionRepo = sessionRepository;
        }

        @Bean(destroyMethod = "close")
        TenantPoolManager tenantPoolManager() {
            testPools = new TenantPoolManager(16, 4);
            return testPools;
        }

        @Bean
        TenantRegistry tenantRegistry() {
            List<TenantDescriptor> tenants = List.of(district("district-a", DB_A), district("district-b", DB_B));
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
            config.setJdbcUrl(jdbcUrl(DB_OPS));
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
            return MAIL;
        }
    }
}
