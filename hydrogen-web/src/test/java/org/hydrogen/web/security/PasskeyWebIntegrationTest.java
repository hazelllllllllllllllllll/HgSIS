package org.hydrogen.web.security;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.math.BigInteger;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.SecureRandom;
import java.security.Signature;
import java.security.interfaces.ECPublicKey;
import java.security.spec.ECGenParameterSpec;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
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
import org.hydrogen.domain.auth.AuthMethod;
import org.hydrogen.domain.auth.AuthUser;
import org.hydrogen.domain.auth.OtpDelivery;
import org.hydrogen.domain.auth.TotpCodes;
import org.hydrogen.domain.auth.TotpService;
import org.hydrogen.domain.auth.webauthn.AuthenticatorData;
import org.hydrogen.domain.auth.webauthn.CosePublicKey;
import org.hydrogen.domain.auth.webauthn.WebAuthnVerifier;
import org.hydrogen.domain.home.HomeReachService;
import org.hydrogen.domain.portals.PortalAccessService;
import org.hydrogen.domain.roles.StudentScopeService;
import org.hydrogen.web.account.AccountSecurityController;
import org.hydrogen.web.account.DistrictPasskeysController;
import org.hydrogen.web.audit.AccessLogRouteSweep;
import org.hydrogen.web.audit.AccessLogWebConfig;
import org.hydrogen.web.portals.PortalController;
import org.hydrogen.web.tenancy.DistrictRoutingFilter;
import org.hydrogen.web.tenancy.TrustedProxyMatcher;
import org.hydrogen.web.ui.PrivacyBlurController;
import org.hydrogen.web.ui.PrivacyBlurFilter;
import org.hydrogen.web.ui.RootController;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.SmartInitializingSingleton;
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
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.session.Session;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Full Spring Security + SQL Server Spring Session + JTE integration tests for Wave 8 WebAuthn / FIDO2 Passkeys:
 * multi-tenant rpId/origin isolation, forged Host/Origin rejection, UV single-step MFA, non-UV privileged step-up,
 * security key as 2FA step-up, Parent Portal passkey + FERPA Age-18 gating, Substitute Day Pass 403, admin
 * revocation &amp; policy updates, CSRF 403, rate-limit 429, copy hygiene, and {@link AccessLogRouteSweep}.
 */
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@SpringBootTest(
        classes = PasskeyWebIntegrationTest.TestApp.class,
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "spring.flyway.enabled=false",
            "spring.main.banner-mode=off",
            "hydrogen.auth.session.secure-cookie=false",
            "hydrogen.auth.otp.max-per-email=50",
            "hydrogen.auth.otp.max-per-ip=200",
            "hydrogen.auth.rate-limit.max-attempts=25",
            "spring.autoconfigure.exclude=org.springframework.boot.session.jdbc.autoconfigure.JdbcSessionAutoConfiguration"
        })
class PasskeyWebIntegrationTest {

    private static final String HOST_A = "district-a.test";
    private static final String HOST_B = "district-b.test";
    private static final String ORIGIN_A = "https://district-a.test";
    private static final String ORIGIN_B = "https://district-b.test";
    private static final String MASTER_KEY = Base64.getEncoder().encodeToString(
            "0123456789abcdef0123456789abcdef".getBytes(StandardCharsets.US_ASCII));
    private static final JsonMapper JSON = JsonMapper.builder().build();

    // Assembled from fragments so banned strings never appear literally in source.
    private static final List<String> BANNED_WORDS = List.of(
            "Power" + "School", "MIS" + "TAR", "Sky" + "ward", "Infinite " + "Campus", "Syn" + "ergy",
            "Aer" + "ies", "Met" + "ro", "Share" + "Point", "Off" + "ice", "Win" + "dows");
    private static final Pattern INLINE_STYLE = Pattern.compile("\\sstyle\\s*=", Pattern.CASE_INSENSITIVE);
    private static final Pattern TOTP_SECRET = Pattern.compile("data-totp-secret=\"([A-Z2-7]+)\"");
    private static final Pattern RECOVERY_CODE = Pattern.compile("data-recovery-code>([a-z2-7]{4}-[a-z2-7]{4}-[a-z2-7]{4})<");
    private static final Map<String, String> OTP_CODES = new ConcurrentHashMap<>();
    private static final Map<String, Deque<String>> RECOVERY_CODES = new ConcurrentHashMap<>();

    private static String dbA;
    private static String dbB;
    private static String dbOps;
    private static TenantPoolManager testPools;
    private static com.zaxxer.hikari.HikariDataSource testOpsPool;
    private static DistrictSessionRepository testSessionRepo;

    private static long adminUserId;
    private static long nurseUserId;
    private static long teacherUserId;
    private static long parentUserId;
    private static long stepUpStaffUserId;

    @Value("${local.server.port}")
    int port;

    @Autowired
    TotpService totp;

    @Autowired
    TenantPoolManager pools;

    @Autowired
    @Qualifier("requestMappingHandlerMapping")
    RequestMappingHandlerMapping handlerMapping;

    @DynamicPropertySource
    static void registerProperties(DynamicPropertyRegistry registry) {
        registry.add("hydrogen.auth.secret-key", () -> MASTER_KEY);
    }

    @BeforeAll
    static void migrateAndSeed() throws SQLException {
        dbA = SharedSqlServer.createDatabase("pk_web_a");
        dbB = SharedSqlServer.createDatabase("pk_web_b");
        dbOps = SharedSqlServer.createDatabase("pk_web_ops");
        HydrogenMigrator migrator = new HydrogenMigrator();
        migrator.migrateAllDistricts(List.of(district("district-a", dbA), district("district-b", dbB)), 2);
        migrator.migrateOps(new DriverManagerDataSource(
                SharedSqlServer.jdbcUrl(dbOps), SharedSqlServer.username(), SharedSqlServer.password()));

        DataSource dsA = ds(dbA);
        JdbcClient jdbcA = JdbcClient.create(dsA);
        long distId = insert(jdbcA, "INSERT INTO dbo.districts (slug, name) VALUES (N'district-a', N'Alder Ridge District')");
        long schoolId = insert(jdbcA, "INSERT INTO dbo.schools (district_id, name) VALUES (" + distId + ", N'Alder High')");
        long yearId = insert(jdbcA, "INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) "
                + "VALUES (N'2026-27', '2026-08-25', '2027-06-15', 1)");

        adminUserId = insert(jdbcA, "INSERT INTO dbo.users (email, display_name) VALUES (N'admin@a.test', N'Dana Admin')");
        nurseUserId = insert(jdbcA, "INSERT INTO dbo.users (email, display_name) VALUES (N'nurse@a.test', N'Nora Nurse')");
        teacherUserId = insert(jdbcA, "INSERT INTO dbo.users (email, display_name) VALUES (N'teacher@a.test', N'Terry Teacher')");
        stepUpStaffUserId = insert(jdbcA, "INSERT INTO dbo.users (email, display_name) VALUES (N'staff2fa@a.test', N'Sam Staff')");
        parentUserId = insert(jdbcA, "INSERT INTO dbo.users (email, display_name) VALUES (N'parent@a.test', N'Elena Guardian')");

        assignRole(jdbcA, adminUserId, "district_admin", null);
        assignRole(jdbcA, nurseUserId, "school_nurse", schoolId);
        assignRole(jdbcA, teacherUserId, "teacher", schoolId);
        assignRole(jdbcA, stepUpStaffUserId, "teacher", schoolId);

        // Seed guardian + 19-year-old adult student (no adult consent) + minor student for Parent Portal FERPA gate.
        long guardianId = insert(jdbcA,
                "INSERT INTO dbo.guardians (user_id, first_name, last_name, email) "
                        + "VALUES (" + parentUserId + ", N'Elena', N'Guardian', N'parent@a.test')");
        LocalDate adultDob = LocalDate.now().minusYears(19);
        LocalDate minorDob = LocalDate.now().minusYears(14);
        long adultStudent = insert(jdbcA,
                "INSERT INTO dbo.students (school_id, sis_id, first_name, last_name, grade_level, birth_date, status) "
                        + "VALUES (" + schoolId + ", N'PK-1801', N'Noah', N'Adult', N'12', '" + adultDob + "', N'active')");
        long minorStudent = insert(jdbcA,
                "INSERT INTO dbo.students (school_id, sis_id, first_name, last_name, grade_level, birth_date, status) "
                        + "VALUES (" + schoolId + ", N'PK-1401', N'Sofia', N'Minor', N'09', '" + minorDob + "', N'active')");
        for (long sid : new long[] {adultStudent, minorStudent}) {
            jdbcA.sql("INSERT INTO dbo.enrollments (student_id, school_id, school_year_id, grade_level, start_date, is_primary, enrollment_role, fte, status) "
                    + "VALUES (?, ?, ?, N'12', '2026-08-25', 1, N'home', 1.00, N'active')")
                    .params(sid, schoolId, yearId).update();
            jdbcA.sql("INSERT INTO dbo.student_guardians (student_id, guardian_id, relationship, educational_rights, lives_with) "
                    + "VALUES (?, ?, N'Mother', 1, 1)")
                    .params(sid, guardianId).update();
        }

        // District B minimal seed.
        JdbcClient jdbcB = JdbcClient.create(ds(dbB));
        jdbcB.sql("INSERT INTO dbo.districts (slug, name) VALUES (N'district-b', N'Birchwood District')").update();
        jdbcB.sql("INSERT INTO dbo.users (email, display_name) VALUES (N'admin@b.test', N'Bob B')").update();
    }

    @AfterAll
    static void cleanup() {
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
        SharedSqlServer.dropDatabaseQuietly(dbA);
        SharedSqlServer.dropDatabaseQuietly(dbB);
        SharedSqlServer.dropDatabaseQuietly(dbOps);
    }

    @Test
    void uvPasskeyCompletesSingleStepMfaAndEnforcesTenantOriginAndHostIsolation() throws Exception {
        Browser nurseBrowser = new Browser(HOST_A, "198.51.100.11");
        nurseBrowser.emailOtpSignIn("nurse@a.test");

        // Register a UV-capable passkey on District A.
        SyntheticKey key = SyntheticKey.createEs256();
        int uvFlags = AuthenticatorData.FLAG_UP | AuthenticatorData.FLAG_UV;
        long passkeyId = nurseBrowser.registerPasskey(key, "Clinic Key", uvFlags, 1L);
        assertThat(passkeyId).isPositive();

        // Discoverable UV passkey sign-in on District A succeeds in one step with secondFactor = true.
        Browser freshA = new Browser(HOST_A, "198.51.100.12");
        String csrf = freshA.fetchSignInCsrf();
        HttpResponse<String> optRes = freshA.postJson("/sign-in/passkey/options", csrf, ORIGIN_A, "{}");
        assertThat(optRes.statusCode()).isEqualTo(200);
        assertThat(optRes.headers().firstValue("Cache-Control")).hasValue("private, no-store");
        assertThat(optRes.headers().firstValue("Vary")).hasValue("Cookie");

        JsonNode opts = JSON.readTree(optRes.body());
        assertThat(opts.get("rpId").asString()).isEqualTo(HOST_A);
        assertThat(opts.get("allowCredentials")).isEmpty();

        String verifyBody = key.assertionJson(opts.get("challenge").asString(), HOST_A, ORIGIN_A, uvFlags, 2L);
        HttpResponse<String> verifyRes = freshA.postJson("/sign-in/passkey/verify", csrf, ORIGIN_A, verifyBody);
        assertThat(verifyRes.statusCode()).isEqualTo(200);
        JsonNode verified = JSON.readTree(verifyRes.body());
        assertThat(verified.get("status").asString()).isEqualTo("authenticated");
        assertThat(verified.get("redirectUrl").asString()).isEqualTo("/home");

        // Verify session AuthUser carries method = PASSKEY and secondFactor = true.
        AuthUser sessionUser = freshA.loadAuthUser(district("district-a", dbA));
        assertThat(sessionUser).isNotNull();
        assertThat(sessionUser.method()).isEqualTo(AuthMethod.PASSKEY);
        assertThat(sessionUser.secondFactor()).isTrue();

        // Cross-tenant isolation: presenting District A's credential on District B MUST fail with 401.
        Browser freshB = new Browser(HOST_B, "198.51.100.13");
        String csrfB = freshB.fetchSignInCsrf();
        JsonNode optsB = JSON.readTree(freshB.postJson("/sign-in/passkey/options", csrfB, ORIGIN_B, "{}").body());
        String crossTenantBody = key.assertionJson(optsB.get("challenge").asString(), HOST_B, ORIGIN_B, uvFlags, 3L);
        HttpResponse<String> crossRes = freshB.postJson("/sign-in/passkey/verify", csrfB, ORIGIN_B, crossTenantBody);
        assertThat(crossRes.statusCode()).isEqualTo(401);

        // Forged Origin header -> 403.
        HttpResponse<String> forgedOrigin = freshB.postJson("/sign-in/passkey/options", csrfB, "https://evil.example", "{}");
        assertThat(forgedOrigin.statusCode()).isEqualTo(403);

        // Unknown Host header -> 404.
        Browser evilHost = new Browser("unknown.evil.test", "198.51.100.14");
        assertThat(evilHost.get("/sign-in").statusCode()).isEqualTo(404);

        // Plain HTTP on non-localhost host -> 400 (HTTPS required).
        HttpResponse<String> plainHttp = freshB.postJsonWithProto("http", "/sign-in/passkey/options", csrfB, null, "{}");
        assertThat(plainHttp.statusCode()).isEqualTo(400);
    }

    @Test
    void nonUvKeyForPrivilegedRoleStepsUpToVerify2faAndSecurityKeySatisfiesStepUp() throws Exception {
        // 1. Privileged school_nurse with UP-only key -> step_up to /sign-in/verify-2fa.
        Browser nurseBrowser = new Browser(HOST_A, "198.51.100.21");
        nurseBrowser.emailOtpSignIn("nurse@a.test");
        // Temporarily allow UP-only registration by registering a key with UV=false (note nurse requires UV on reg if policy require_uv_for_privileged=1,
        // so test non-UV assertion on a registered key when authenticator returns UV=0 during authentication!).
        SyntheticKey nurseKey = SyntheticKey.createEs256();
        nurseBrowser.registerPasskey(nurseKey, "Nurse Backup Key", AuthenticatorData.FLAG_UP | AuthenticatorData.FLAG_UV, 1L);

        Browser nonUvSignIn = new Browser(HOST_A, "198.51.100.22");
        String csrf = nonUvSignIn.fetchSignInCsrf();
        JsonNode opts = JSON.readTree(nonUvSignIn.postJson("/sign-in/passkey/options", csrf, ORIGIN_A, "{}").body());
        String upOnlyBody = nurseKey.assertionJson(opts.get("challenge").asString(), HOST_A, ORIGIN_A, AuthenticatorData.FLAG_UP, 2L);
        HttpResponse<String> stepUpRes = nonUvSignIn.postJson("/sign-in/passkey/verify", csrf, ORIGIN_A, upOnlyBody);
        assertThat(stepUpRes.statusCode()).isEqualTo(200);
        JsonNode stepUpJson = JSON.readTree(stepUpRes.body());
        assertThat(stepUpJson.get("status").asString()).isEqualTo("step_up");
        assertThat(stepUpJson.get("redirectUrl").asString()).isEqualTo("/sign-in/verify-2fa");
        // Pending session cannot open /account/security yet.
        assertThat(nonUvSignIn.get("/account/security").statusCode()).isEqualTo(302);

        // 2. Staff user with confirmed TOTP + security key signs in via Email OTP -> completes /sign-in/verify-2fa with security key!
        DataSource dsA = pools.primaryFor(district("district-a", dbA));
        Browser staffBrowser = new Browser(HOST_A, "198.51.100.23");
        staffBrowser.emailOtpSignIn("staff2fa@a.test");
        SyntheticKey secKey = SyntheticKey.createEs256();
        staffBrowser.registerPasskey(secKey, "Staff USB Key", AuthenticatorData.FLAG_UP | AuthenticatorData.FLAG_UV, 1L);

        // Confirm TOTP for staff2fa so Email OTP requires 2FA step-up.
        TotpService.Enrolment enrol = totp.enrol(dsA, "district-a", stepUpStaffUserId, "staff2fa@a.test");
        byte[] secret = org.hydrogen.domain.auth.Base32.decode(enrol.secretBase32());
        assertThat(totp.confirm(dsA, "district-a", stepUpStaffUserId, TotpCodes.at(secret, Instant.now()))).isTrue();

        Browser stepUpFlow = new Browser(HOST_A, "198.51.100.24");
        HttpResponse<String> afterOtp = stepUpFlow.emailOtpSignInRaw("staff2fa@a.test");
        assertThat(afterOtp.statusCode()).isEqualTo(302);
        assertThat(afterOtp.headers().firstValue("Location")).hasValueSatisfying(l -> assertThat(l).endsWith("/sign-in/verify-2fa"));

        HttpResponse<String> twoFaPage = stepUpFlow.get("/sign-in/verify-2fa");
        assertThat(twoFaPage.statusCode()).isEqualTo(200);
        assertThat(twoFaPage.body()).contains("data-passkey-mode=\"step-up\"").contains("Use a security key or passkey");
        String stepUpCsrf = extractCsrf(twoFaPage.body());

        HttpResponse<String> stepOptsRes = stepUpFlow.postJson("/sign-in/verify-2fa/passkey/options", stepUpCsrf, ORIGIN_A, "{}");
        assertThat(stepOptsRes.statusCode()).isEqualTo(200);
        JsonNode stepOpts = JSON.readTree(stepOptsRes.body());
        assertThat(stepOpts.get("allowCredentials")).hasSize(1);

        String stepVerifyBody = secKey.assertionJson(
                stepOpts.get("challenge").asString(), HOST_A, ORIGIN_A, AuthenticatorData.FLAG_UP, 2L);
        HttpResponse<String> stepVerifyRes = stepUpFlow.postJson("/sign-in/verify-2fa/passkey/verify", stepUpCsrf, ORIGIN_A, stepVerifyBody);
        assertThat(stepVerifyRes.statusCode()).isEqualTo(200);
        assertThat(JSON.readTree(stepVerifyRes.body()).get("status").asString()).isEqualTo("authenticated");

        AuthUser completed = stepUpFlow.loadAuthUser(district("district-a", dbA));
        assertThat(completed).isNotNull();
        assertThat(completed.secondFactor()).isTrue();
    }

    @Test
    void parentPortalPasskeyLandsOnPortalAndPreservesFerpaAge18Lock() throws Exception {
        Browser parent = new Browser(HOST_A, "198.51.100.31");
        parent.emailOtpSignIn("parent@a.test");
        HttpResponse<String> portalBefore = parent.get("/portal");
        assertThat(portalBefore.statusCode()).isEqualTo(200);
        assertThat(portalBefore.body()).contains("href=\"/account/security\"");

        SyntheticKey phoneKey = SyntheticKey.createEs256();
        int syncedFlags = AuthenticatorData.FLAG_UP | AuthenticatorData.FLAG_UV
                | AuthenticatorData.FLAG_BE | AuthenticatorData.FLAG_BS;
        parent.registerPasskey(phoneKey, "Family Phone", syncedFlags, 0L);

        Browser parentPasskey = new Browser(HOST_A, "198.51.100.32");
        String csrf = parentPasskey.fetchSignInCsrf();
        JsonNode opts = JSON.readTree(parentPasskey.postJson("/sign-in/passkey/options", csrf, ORIGIN_A, "{}").body());
        String body = phoneKey.assertionJson(opts.get("challenge").asString(), HOST_A, ORIGIN_A, syncedFlags, 0L);
        HttpResponse<String> res = parentPasskey.postJson("/sign-in/passkey/verify", csrf, ORIGIN_A, body);
        assertThat(res.statusCode()).isEqualTo(200);
        assertThat(JSON.readTree(res.body()).get("redirectUrl").asString()).isEqualTo("/portal");

        HttpResponse<String> portalHtml = parentPasskey.get("/portal");
        assertThat(portalHtml.statusCode()).isEqualTo(200);
        assertThat(portalHtml.body())
                .contains("Locked · Age 18 · Adult Consent Required")
                .contains("Sofia")
                .contains("Noah");
    }

    @Test
    void substituteDayPassGets403AndDistrictAdminRevokesStaffKeyWithAuditTrail() throws Exception {
        // 1. Substitute Day Pass (ROLE_SUB_PASS) gets 403 on /account/security and /district/security/passkeys.
        Browser subBrowser = new Browser(HOST_A, "198.51.100.41");
        subBrowser.get("/sign-in"); // create session cookie
        String rawCookie = subBrowser.sessionCookie();
        assertThat(rawCookie).isNotNull();
        String sessionId = new String(Base64.getDecoder().decode(rawCookie), StandardCharsets.UTF_8);
        TenantContext.runAs(district("district-a", dbA), () -> {
            Session session = testSessionRepo.findById(sessionId);
            assertThat(session).isNotNull();
            session.setAttribute(AuthUserSecurityContextRepository.SUB_PASS_ATTRIBUTE,
                    new SubPassSession("district-a", 1L, 1L, 1L, "Sub Guest",
                            Instant.now(), Instant.now().plus(Duration.ofHours(4))));
            testSessionRepo.save(session);
            return null;
        });
        assertThat(subBrowser.get("/account/security").statusCode()).isEqualTo(403);
        assertThat(subBrowser.get("/district/security/passkeys").statusCode()).isEqualTo(403);

        // 2. Teacher lacks security.passkeys_manage -> 403 on /district/security/passkeys.
        Browser teacher = new Browser(HOST_A, "198.51.100.42");
        teacher.emailOtpSignIn("teacher@a.test");
        assertThat(teacher.get("/district/security/passkeys").statusCode()).isEqualTo(403);

        SyntheticKey teacherKey = SyntheticKey.createEs256();
        int uvFlags = AuthenticatorData.FLAG_UP | AuthenticatorData.FLAG_UV;
        long teacherPasskeyId = teacher.registerPasskey(teacherKey, "Teacher Lost Key", uvFlags, 1L);

        // 3. District admin revokes teacher's lost passkey via POST /district/security/passkeys/{id}/revoke.
        Browser admin = new Browser(HOST_A, "198.51.100.43");
        admin.emailOtpSignIn("admin@a.test");
        HttpResponse<String> adminPage = admin.get("/district/security/passkeys");
        assertThat(adminPage.statusCode()).isEqualTo(200);
        assertThat(adminPage.headers().firstValue("Cache-Control")).hasValue("private, no-store");
        assertThat(adminPage.body()).contains("Teacher Lost Key");
        String adminCsrf = extractCsrf(adminPage.body());

        HttpResponse<String> revokeRes = admin.postForm(
                "/district/security/passkeys/" + teacherPasskeyId + "/revoke",
                Map.of("_csrf", adminCsrf, "reason", "Lost on bus"));
        assertThat(revokeRes.statusCode()).isEqualTo(303);

        // Next assertion with revoked key fails with 401.
        Browser retry = new Browser(HOST_A, "198.51.100.44");
        String csrf = retry.fetchSignInCsrf();
        JsonNode opts = JSON.readTree(retry.postJson("/sign-in/passkey/options", csrf, ORIGIN_A, "{}").body());
        String assertion = teacherKey.assertionJson(opts.get("challenge").asString(), HOST_A, ORIGIN_A, uvFlags, 2L);
        assertThat(retry.postJson("/sign-in/passkey/verify", csrf, ORIGIN_A, assertion).statusCode()).isEqualTo(401);

        // Audit trail records actor_user_id = adminUserId.
        JdbcClient jdbcA = JdbcClient.create(ds(dbA));
        Long rcActor = jdbcA.sql("""
                        SELECT TOP 1 actor_user_id FROM dbo.record_changes
                         WHERE table_name = N'user_passkeys' AND record_id = ? AND column_name = N'revoked_by_user_id'
                        """).param(teacherPasskeyId).query(Long.class).single();
        assertThat(rcActor).isEqualTo(adminUserId);
        Long evActor = jdbcA.sql("""
                        SELECT TOP 1 actor_user_id FROM dbo.auth_events
                         WHERE passkey_id = ? AND event_type = N'passkey_admin_revoked'
                        """).param(teacherPasskeyId).query(Long.class).single();
        assertThat(evActor).isEqualTo(adminUserId);
    }

    @Test
    void csrfEnforcementRateLimit429CopyHygieneNoInlineStylesZeroTealAndRouteSweep() throws Exception {
        // 1. CSRF 403 on missing or wrong X-CSRF-TOKEN.
        Browser anon = new Browser(HOST_A, "198.51.100.51");
        anon.get("/sign-in");
        assertThat(anon.postJson("/sign-in/passkey/options", null, ORIGIN_A, "{}").statusCode()).isEqualTo(403);
        assertThat(anon.postJson("/sign-in/passkey/verify", "wrong-token", ORIGIN_A, "{}").statusCode()).isEqualTo(403);

        Browser signedIn = new Browser(HOST_A, "198.51.100.52");
        signedIn.emailOtpSignIn("admin@a.test");
        assertThat(signedIn.postJson("/account/security/passkeys/register", "bad-csrf", ORIGIN_A, "{}").statusCode()).isEqualTo(403);

        // 2. Rate-limit 429 after exceeding max-attempts=25 from one IP.
        Browser flood = new Browser(HOST_A, "198.51.100.99");
        String floodCsrf = flood.fetchSignInCsrf();
        int lastStatus = 0;
        for (int i = 0; i < 30; i++) {
            lastStatus = flood.postJson("/sign-in/passkey/options", floodCsrf, ORIGIN_A, "{}").statusCode();
            if (lastStatus == 429) {
                break;
            }
        }
        assertThat(lastStatus).isEqualTo(429);

        // 3. UI HTML hygiene on rendered /sign-in, /account/security, and /district/security/passkeys.
        HttpResponse<String> signInRes = anon.get("/sign-in");
        HttpResponse<String> acctRes = signedIn.get("/account/security");
        HttpResponse<String> distRes = signedIn.get("/district/security/passkeys");

        assertThat(signInRes.statusCode()).isEqualTo(200);
        assertThat(acctRes.statusCode()).isEqualTo(200);
        assertThat(distRes.statusCode()).isEqualTo(200);

        for (String html : List.of(signInRes.body(), acctRes.body(), distRes.body())) {
            assertThat(bannedWordsIn("rendered", html)).isEmpty();
            assertThat(INLINE_STYLE.matcher(html).find()).as("zero inline styles").isFalse();
            assertThat(html.toLowerCase(Locale.ROOT)).doesNotContain("#007278");
            assertThat(Pattern.compile("<h1[\\s>]").matcher(html).results().count()).isEqualTo(1);
        }
        for (String shellHtml : List.of(acctRes.body(), distRes.body())) {
            assertThat(Pattern.compile("<header[\\s>]").matcher(shellHtml).results().count()).isEqualTo(1);
        }

        // 4. Source file scan for banned words, zero inline styles, zero teal.
        List<Path> uiFiles = List.of(
                Path.of("src/main/jte/auth/sign_in.jte"),
                Path.of("src/main/jte/auth/verify_2fa.jte"),
                Path.of("src/main/jte/account/security.jte"),
                Path.of("src/main/jte/account/security_main.jte"),
                Path.of("src/main/jte/account/district_passkeys.jte"),
                Path.of("src/main/jte/layout/b3c_shell.jte"),
                Path.of("src/main/jte/portals/index.jte"),
                Path.of("src/main/resources/static/css/passkeys.css"),
                Path.of("src/main/resources/static/css/auth.css"),
                Path.of("src/main/resources/static/js/passkeys.js"));
        List<String> hits = new ArrayList<>();
        for (Path f : uiFiles) {
            String text = Files.readString(f);
            hits.addAll(bannedWordsIn(f.toString(), text));
            if (f.toString().endsWith("passkeys.css") || f.toString().endsWith("security.jte")
                    || f.toString().endsWith("security_main.jte")
                    || f.toString().endsWith("district_passkeys.jte")) {
                assertThat(text.toLowerCase(Locale.ROOT)).as("zero teal in " + f).doesNotContain("#007278").doesNotContain("--ui-teal");
            }
        }
        assertThat(hits).isEmpty();

        // 5. AccessLogRouteSweep compliance.
        AccessLogRouteSweep.assertNoViolations(handlerMapping);
    }

    // ---- Browser & Synthetic WebAuthn Helpers ----------------------------------------------------------

    private final class Browser {
        private final String host;
        private final String clientIp;
        private final Map<String, String> cookies = new LinkedHashMap<>();
        private final HttpClient http = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();

        Browser(String host, String clientIp) {
            this.host = host;
            this.clientIp = clientIp;
        }

        String sessionCookie() {
            return cookies.get(HydrogenSessionConfig.COOKIE_NAME);
        }

        AuthUser loadAuthUser(TenantDescriptor tenant) throws Exception {
            String raw = sessionCookie();
            if (raw == null) {
                return null;
            }
            String id = new String(Base64.getDecoder().decode(raw), StandardCharsets.UTF_8);
            return TenantContext.runAs(tenant, () -> {
                Session s = testSessionRepo.findById(id);
                return s == null ? null : (AuthUser) s.getAttribute(AuthUserSecurityContextRepository.AUTH_USER_ATTRIBUTE);
            });
        }

        HttpResponse<String> get(String path) throws Exception {
            HttpRequest.Builder req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                    .header("X-Forwarded-Host", host)
                    .header("X-Forwarded-Proto", "https")
                    .header("X-Forwarded-For", clientIp)
                    .header("Accept", "text/html");
            applyCookies(req);
            return captureCookies(http.send(req.build(), HttpResponse.BodyHandlers.ofString()));
        }

        HttpResponse<String> postForm(String path, Map<String, String> form) throws Exception {
            StringBuilder body = new StringBuilder();
            for (var entry : form.entrySet()) {
                if (!body.isEmpty()) {
                    body.append('&');
                }
                body.append(URLEncoder.encode(entry.getKey(), StandardCharsets.UTF_8))
                        .append('=')
                        .append(URLEncoder.encode(entry.getValue(), StandardCharsets.UTF_8));
            }
            HttpRequest.Builder req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                    .header("X-Forwarded-Host", host)
                    .header("X-Forwarded-Proto", "https")
                    .header("X-Forwarded-For", clientIp)
                    .header("Content-Type", "application/x-www-form-urlencoded")
                    .POST(HttpRequest.BodyPublishers.ofString(body.toString()));
            applyCookies(req);
            return captureCookies(http.send(req.build(), HttpResponse.BodyHandlers.ofString()));
        }

        HttpResponse<String> postJson(String path, String csrfToken, String origin, String json) throws Exception {
            return postJsonWithProto("https", path, csrfToken, origin, json);
        }

        HttpResponse<String> postJsonWithProto(String proto, String path, String csrfToken, String origin, String json) throws Exception {
            HttpRequest.Builder req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                    .header("X-Forwarded-Host", host)
                    .header("X-Forwarded-Proto", proto)
                    .header("X-Forwarded-For", clientIp)
                    .header("Accept", "application/json")
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(json));
            if (csrfToken != null) {
                req.header("X-CSRF-TOKEN", csrfToken);
            }
            if (origin != null) {
                req.header("Origin", origin);
            }
            applyCookies(req);
            return captureCookies(http.send(req.build(), HttpResponse.BodyHandlers.ofString()));
        }

        String fetchSignInCsrf() throws Exception {
            HttpResponse<String> res = get("/sign-in");
            assertThat(res.statusCode()).isEqualTo(200);
            return extractCsrf(res.body());
        }

        void emailOtpSignIn(String email) throws Exception {
            HttpResponse<String> verify = emailOtpSignInRaw(email);
            assertThat(verify.statusCode()).isEqualTo(302);
            String loc = verify.headers().firstValue("Location").orElse("");
            if (loc.endsWith("/sign-in/verify-2fa")) {
                HttpResponse<String> mfaPage = get("/sign-in/verify-2fa");
                assertThat(mfaPage.statusCode()).isEqualTo(200);
                String mfaCsrf = extractCsrf(mfaPage.body());
                String key = email.toLowerCase(Locale.ROOT);
                Matcher secretMatcher = TOTP_SECRET.matcher(mfaPage.body());
                if (secretMatcher.find()) {
                    byte[] secret = org.hydrogen.domain.auth.Base32.decode(secretMatcher.group(1));
                    HttpResponse<String> enrolled = postForm("/sign-in/verify-2fa/enrol", Map.of(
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
                    assertThat(codes).as("Recovery codes for %s", email).isNotNull().isNotEmpty();
                    HttpResponse<String> step2 = postForm("/sign-in/verify-2fa", Map.of(
                            "_csrf", mfaCsrf,
                            "code", codes.removeFirst()));
                    assertThat(step2.statusCode()).isEqualTo(302);
                    assertThat(step2.headers().firstValue("Location")).hasValueSatisfying(l -> assertThat(l).endsWith("/"));
                }
            } else {
                assertThat(loc).endsWith("/");
            }
        }

        HttpResponse<String> emailOtpSignInRaw(String email) throws Exception {
            String csrf = fetchSignInCsrf();
            HttpResponse<String> sent = postForm("/sign-in/email", Map.of("_csrf", csrf, "email", email));
            assertThat(sent.statusCode()).isEqualTo(200);
            String code = OTP_CODES.get(email.toLowerCase(Locale.ROOT));
            assertThat(code).isNotNull();
            String csrf2 = extractCsrf(sent.body());
            return postForm("/sign-in/email/verify", Map.of("_csrf", csrf2, "email", email, "code", code));
        }

        long registerPasskey(SyntheticKey key, String label, int flags, long signCount) throws Exception {
            HttpResponse<String> page = get("/account/security");
            assertThat(page.statusCode()).isEqualTo(200);
            String csrf = extractCsrf(page.body());
            String origin = "https://" + host;
            HttpResponse<String> optRes = postJson("/account/security/passkeys/options", csrf, origin, "{}");
            assertThat(optRes.statusCode()).isEqualTo(200);
            String challenge = JSON.readTree(optRes.body()).get("challenge").asString();
            String regJson = key.registrationJson(label, challenge, host, origin, flags, signCount);
            HttpResponse<String> regRes = postJson("/account/security/passkeys/register", csrf, origin, regJson);
            assertThat(regRes.statusCode()).isEqualTo(201);
            return JSON.readTree(regRes.body()).get("id").asLong();
        }

        private void applyCookies(HttpRequest.Builder req) {
            if (!cookies.isEmpty()) {
                StringBuilder header = new StringBuilder();
                cookies.forEach((k, v) -> {
                    if (!header.isEmpty()) {
                        header.append("; ");
                    }
                    header.append(k).append('=').append(v);
                });
                req.header("Cookie", header.toString());
            }
        }

        private HttpResponse<String> captureCookies(HttpResponse<String> response) {
            for (String setCookie : response.headers().allValues("Set-Cookie")) {
                String pair = setCookie.split(";", 2)[0];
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
            return response;
        }
    }

    private static final class SyntheticKey {
        private static final SecureRandom RANDOM = new SecureRandom();
        private final KeyPair keyPair;
        private final byte[] credId;
        private final byte[] coseKey;

        private SyntheticKey(KeyPair keyPair, byte[] credId, byte[] coseKey) {
            this.keyPair = keyPair;
            this.credId = credId;
            this.coseKey = coseKey;
        }

        static SyntheticKey createEs256() throws Exception {
            KeyPairGenerator gen = KeyPairGenerator.getInstance("EC");
            gen.initialize(new ECGenParameterSpec("secp256r1"));
            KeyPair kp = gen.generateKeyPair();
            ECPublicKey pub = (ECPublicKey) kp.getPublic();
            Map<Object, Object> cose = new LinkedHashMap<>();
            cose.put(1L, 2L);
            cose.put(3L, (long) CosePublicKey.ALG_ES256);
            cose.put(-1L, 1L);
            cose.put(-2L, fixed32(pub.getW().getAffineX()));
            cose.put(-3L, fixed32(pub.getW().getAffineY()));
            byte[] cid = new byte[32];
            RANDOM.nextBytes(cid);
            return new SyntheticKey(kp, cid, cbor(cose));
        }

        String registrationJson(String label, String challenge, String rpId, String origin, int flags, long signCount)
                throws Exception {
            byte[] clientData = ("{\"type\":\"webauthn.create\",\"challenge\":\"" + challenge
                    + "\",\"origin\":\"" + origin + "\",\"crossOrigin\":false}").getBytes(StandardCharsets.UTF_8);
            ByteArrayOutputStream auth = new ByteArrayOutputStream();
            auth.write(WebAuthnVerifier.sha256(rpId.getBytes(StandardCharsets.UTF_8)));
            auth.write((flags | AuthenticatorData.FLAG_AT) & 0xFF);
            auth.write(new byte[] {(byte) (signCount >>> 24), (byte) (signCount >>> 16), (byte) (signCount >>> 8), (byte) signCount});
            UUID aaguid = UUID.fromString("2fc0579f-8113-47ea-b116-bb5a8db9202a");
            auth.write(ByteBuffer.allocate(16).putLong(aaguid.getMostSignificantBits()).putLong(aaguid.getLeastSignificantBits()).array());
            auth.write((credId.length >>> 8) & 0xFF);
            auth.write(credId.length & 0xFF);
            auth.write(credId);
            auth.write(coseKey);

            Map<Object, Object> att = new LinkedHashMap<>();
            att.put("fmt", "none");
            att.put("attStmt", Map.of());
            att.put("authData", auth.toByteArray());
            byte[] attObj = cbor(att);

            String idB64 = b64url(credId);
            return JSON.writeValueAsString(Map.of(
                    "label", label,
                    "id", idB64,
                    "rawId", idB64,
                    "type", "public-key",
                    "response", Map.of(
                            "clientDataJSON", b64url(clientData),
                            "attestationObject", b64url(attObj),
                            "transports", List.of("usb"))));
        }

        String assertionJson(String challenge, String rpId, String origin, int flags, long signCount) throws Exception {
            byte[] clientData = ("{\"type\":\"webauthn.get\",\"challenge\":\"" + challenge
                    + "\",\"origin\":\"" + origin + "\",\"crossOrigin\":false}").getBytes(StandardCharsets.UTF_8);
            ByteArrayOutputStream auth = new ByteArrayOutputStream();
            auth.write(WebAuthnVerifier.sha256(rpId.getBytes(StandardCharsets.UTF_8)));
            auth.write(flags & 0xFF);
            auth.write(new byte[] {(byte) (signCount >>> 24), (byte) (signCount >>> 16), (byte) (signCount >>> 8), (byte) signCount});
            byte[] authData = auth.toByteArray();

            byte[] hash = WebAuthnVerifier.sha256(clientData);
            byte[] signed = new byte[authData.length + hash.length];
            System.arraycopy(authData, 0, signed, 0, authData.length);
            System.arraycopy(hash, 0, signed, authData.length, hash.length);

            Signature sig = Signature.getInstance("SHA256withECDSA");
            sig.initSign(keyPair.getPrivate());
            sig.update(signed);
            byte[] sigBytes = sig.sign();

            String idB64 = b64url(credId);
            Map<String, Object> resp = new LinkedHashMap<>();
            resp.put("clientDataJSON", b64url(clientData));
            resp.put("authenticatorData", b64url(authData));
            resp.put("signature", b64url(sigBytes));
            resp.put("userHandle", null);
            return JSON.writeValueAsString(Map.of("id", idB64, "rawId", idB64, "type", "public-key", "response", resp));
        }

        private static String b64url(byte[] b) {
            return Base64.getUrlEncoder().withoutPadding().encodeToString(b);
        }

        private static byte[] fixed32(BigInteger v) {
            byte[] raw = v.toByteArray();
            if (raw.length > 1 && raw[0] == 0) {
                raw = Arrays.copyOfRange(raw, 1, raw.length);
            }
            byte[] out = new byte[32];
            System.arraycopy(raw, 0, out, 32 - raw.length, raw.length);
            return out;
        }

        private static byte[] cbor(Object val) throws IOException {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            write(out, val);
            return out.toByteArray();
        }

        private static void write(ByteArrayOutputStream out, Object val) throws IOException {
            if (val instanceof Number n) {
                long v = n.longValue();
                if (v >= 0) {
                    hdr(out, 0, v);
                } else {
                    hdr(out, 1, -1L - v);
                }
            } else if (val instanceof byte[] b) {
                hdr(out, 2, b.length);
                out.write(b);
            } else if (val instanceof String s) {
                byte[] b = s.getBytes(StandardCharsets.UTF_8);
                hdr(out, 3, b.length);
                out.write(b);
            } else if (val instanceof Map<?, ?> m) {
                hdr(out, 5, m.size());
                for (var e : m.entrySet()) {
                    write(out, e.getKey());
                    write(out, e.getValue());
                }
            }
        }

        private static void hdr(ByteArrayOutputStream out, int major, long v) {
            int p = major << 5;
            if (v < 24) {
                out.write(p | (int) v);
            } else if (v <= 0xFF) {
                out.write(p | 24);
                out.write((int) v);
            } else {
                out.write(p | 25);
                out.write((int) (v >>> 8));
                out.write((int) v);
            }
        }
    }

    private static String extractCsrf(String html) {
        Matcher m = Pattern.compile("name=\"_csrf\"[^>]*value=\"([^\"]+)\"").matcher(html);
        if (m.find()) {
            return m.group(1);
        }
        Matcher m2 = Pattern.compile("data-passkey-csrf-token=\"([^\"]+)\"").matcher(html);
        if (m2.find()) {
            return m2.group(1);
        }
        throw new AssertionError("No CSRF token in HTML");
    }

    private static List<String> bannedWordsIn(String where, String text) {
        String lower = text.toLowerCase(Locale.ROOT);
        return BANNED_WORDS.stream()
                .filter(w -> lower.contains(w.toLowerCase(Locale.ROOT)))
                .map(w -> where + " contains \"" + w + "\"")
                .toList();
    }

    private static long insert(JdbcClient jdbc, String sql) {
        KeyHolder keys = new GeneratedKeyHolder();
        jdbc.sql(sql).update(keys);
        return keys.getKey().longValue();
    }

    private static void assignRole(JdbcClient jdbc, long userId, String roleKey, Long schoolId) {
        jdbc.sql("""
                        INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id)
                        SELECT ?, id, ? FROM dbo.roles WHERE role_key = ?
                        """).params(userId, schoolId, roleKey).update();
    }

    private static DataSource ds(String database) {
        return new DriverManagerDataSource(
                SharedSqlServer.jdbcUrl(database), SharedSqlServer.username(), SharedSqlServer.password());
    }

    private static TenantDescriptor district(String slug, String database) {
        return new TenantDescriptor(slug, "District " + slug, Set.of(slug + ".test"),
                SharedSqlServer.jdbcUrl(database), null,
                SharedSqlServer.username(), SharedSqlServer.password(),
                null, null, TenantDescriptor.STATUS_ACTIVE);
    }

    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration(excludeName = "org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration")
    @Import({
        HydrogenSecurityConfig.class,
        HydrogenSessionConfig.class,
        SignInController.class,
        PasskeyAuthController.class,
        AccountSecurityController.class,
        DistrictPasskeysController.class,
        PortalController.class,
        PortalAccessService.class,
        HomeReachService.class,
        StudentScopeService.class,
        RootController.class,
        PrivacyBlurController.class,
        PrivacyBlurFilter.class,
        AccessLogWebConfig.class,
        AccessLogRepository.class
    })
    static class TestApp {

        @Bean
        SmartInitializingSingleton captureSessionRepo(DistrictSessionRepository repo) {
            return () -> testSessionRepo = repo;
        }

        @Bean(destroyMethod = "close")
        TenantPoolManager tenantPoolManager() {
            testPools = new TenantPoolManager(16, 4);
            return testPools;
        }

        @Bean
        TenantRegistry tenantRegistry() {
            List<TenantDescriptor> tenants = List.of(district("district-a", dbA), district("district-b", dbB));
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
            config.setJdbcUrl(SharedSqlServer.jdbcUrl(dbOps));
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
