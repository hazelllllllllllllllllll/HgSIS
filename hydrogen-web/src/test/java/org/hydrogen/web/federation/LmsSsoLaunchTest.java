package org.hydrogen.web.federation;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.time.Instant;
import java.util.Base64;
import java.util.HexFormat;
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
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import javax.sql.DataSource;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.migration.HydrogenMigrator;
import org.hydrogen.db.ops.OpsDataSourceProvider;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.db.tenancy.TenantRegistry;
import org.hydrogen.db.test.SharedSqlServer;
import org.hydrogen.domain.audit.AccessLogRepository;
import org.hydrogen.domain.auth.OtpDelivery;
import org.hydrogen.domain.federation.LmsFederationModels.ActorContext;
import org.hydrogen.domain.federation.LmsFederationModels.SaveFederationSettingsRequest;
import org.hydrogen.domain.federation.LmsFederationModels.SsoLaunchRedirect;
import org.hydrogen.domain.federation.LmsFederationService;
import org.hydrogen.domain.home.HomeReachService;
import org.hydrogen.domain.portals.PortalAccessService;
import org.hydrogen.domain.roles.StudentScopeService;
import org.hydrogen.web.audit.AccessLogRouteSweep;
import org.hydrogen.web.audit.AccessLogWebConfig;
import org.hydrogen.web.security.HydrogenSecurityConfig;
import org.hydrogen.web.security.HydrogenSessionConfig;
import org.hydrogen.web.security.SignInController;
import org.hydrogen.web.security.TrackSelectionController;
import org.hydrogen.web.tenancy.DistrictRoutingFilter;
import org.hydrogen.web.tenancy.TrustedProxyMatcher;
import org.hydrogen.web.ui.PrivacyBlurController;
import org.hydrogen.web.ui.PrivacyBlurFilter;
import org.hydrogen.web.ui.RootController;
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
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Unit, live SQL Server, and end-to-end Spring Security web tests for Wave L9-A:
 * Hydrogen SIS &rarr; Hydrogen LMS seamless Single Sign-On launch handoff
 * ({@link LmsFederationService#mintSsoLaunchRedirect}, {@link LmsFederationService#sanitizeLmsNextPath},
 * {@link LmsSsoLaunchController}, and {@link ShellNavigation}).
 */
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@SpringBootTest(
        classes = LmsSsoLaunchTest.TestApp.class,
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "spring.flyway.enabled=false",
            "spring.main.banner-mode=off",
            "hydrogen.auth.session.secure-cookie=false",
            "hydrogen.auth.otp.max-per-email=50",
            "hydrogen.auth.otp.max-per-ip=100",
            "spring.autoconfigure.exclude=org.springframework.boot.session.jdbc.autoconfigure.JdbcSessionAutoConfiguration"
        })
class LmsSsoLaunchTest {

    private static final String SLUG = "sso-l9a";
    private static final String HOST = "sso-l9a.test";
    private static final String MASTER_KEY = Base64.getEncoder().encodeToString(
            "0123456789abcdef0123456789abcdef".getBytes(StandardCharsets.US_ASCII));
    private static final String SHARED_SECRET = "hydrogen-lms-sso-launch-shared-secret-2026-l9a";
    private static final String LMS_BASE_URL = "https://lms.sso-l9a.test";
    private static final JsonMapper JSON = JsonMapper.builder().build();
    static final Map<String, String> OTP_CODES = new ConcurrentHashMap<>();

    private static String dbName;
    private static String dbOps;
    private static TenantPoolManager testPools;
    private static DriverManagerDataSource districtDs;
    private static JdbcClient jdbc;

    private static long schoolId;
    private static long adminUserId;
    private static long teacherUserId;
    private static long studentUserId;
    private static long guardianUserId;
    private static long multiRoleAdminUserId;
    private static long multiRoleMentorUserId;
    private static long inactiveUserId;

    @Value("${local.server.port}")
    int port;

    @Autowired
    @Qualifier("requestMappingHandlerMapping")
    RequestMappingHandlerMapping handlerMapping;

    @Autowired
    LmsFederationService federationService;

    @Autowired
    ShellNavigation shellNavigation;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("hydrogen.auth.secret-key", () -> MASTER_KEY);
    }

    @BeforeAll
    static void migrateAndSeed() throws SQLException {
        dbName = SharedSqlServer.createDatabase("lms_sso_l9a");
        dbOps = SharedSqlServer.createDatabase("lms_sso_l9a_ops");
        HydrogenMigrator migrator = new HydrogenMigrator();
        migrator.migrateAllDistricts(List.of(district()), 1);
        migrator.migrateOps(new DriverManagerDataSource(
                SharedSqlServer.jdbcUrl(dbOps), SharedSqlServer.username(), SharedSqlServer.password()));

        districtDs = new DriverManagerDataSource(
                SharedSqlServer.jdbcUrl(dbName), SharedSqlServer.username(), SharedSqlServer.password());
        jdbc = JdbcClient.create(districtDs);

        long distId = insert("INSERT INTO dbo.districts (slug, name) VALUES (N'sso-l9a', N'Aurora Unified Schools')");
        schoolId = insert("INSERT INTO dbo.schools (district_id, name) VALUES (" + distId + ", N'Aurora High')");

        jdbc.sql("""
                IF NOT EXISTS (SELECT 1 FROM dbo.roles WHERE role_key = N'student')
                    INSERT INTO dbo.roles (role_key, name, built_in, reach, scope_rule, assignable_by)
                    VALUES (N'student', N'Student', 0, N'none', N'either', N'district_admins');
                """).update();
        jdbc.sql("""
                IF NOT EXISTS (SELECT 1 FROM dbo.roles WHERE role_key = N'guardian')
                    INSERT INTO dbo.roles (role_key, name, built_in, reach, scope_rule, assignable_by)
                    VALUES (N'guardian', N'Guardian', 0, N'none', N'either', N'district_admins');
                """).update();

        adminUserId = insert("INSERT INTO dbo.users (email, display_name) VALUES (N'admin@ssol9a.test', N'Aurora Admin')");
        teacherUserId = insert("INSERT INTO dbo.users (email, display_name) VALUES (N'teacher@ssol9a.test', N'Jamie Chemist')");
        studentUserId = insert("INSERT INTO dbo.users (email, display_name) VALUES (N'student@ssol9a.test', N'Avery Student')");
        guardianUserId = insert("INSERT INTO dbo.users (email, display_name) VALUES (N'guardian@ssol9a.test', N'Morgan Parent')");
        multiRoleAdminUserId = insert("INSERT INTO dbo.users (email, display_name) VALUES (N'dualadmin@ssol9a.test', N'Dual Admin')");
        multiRoleMentorUserId = insert("INSERT INTO dbo.users (email, display_name) VALUES (N'dualmentor@ssol9a.test', N'Dual Mentor')");
        inactiveUserId = insert("INSERT INTO dbo.users (email, display_name, status) VALUES (N'inactive@ssol9a.test', N'Former Staff', N'disabled')");

        assignRole(adminUserId, "district_admin", null);
        assignRole(teacherUserId, "teacher", schoolId);
        assignRole(studentUserId, "student", schoolId);
        assignRole(guardianUserId, "guardian", schoolId);

        assignRole(multiRoleAdminUserId, "district_admin", null);
        assignRole(multiRoleAdminUserId, "teacher", schoolId);

        assignRole(multiRoleMentorUserId, "teacher", schoolId);
        assignRole(multiRoleMentorUserId, "guardian", schoolId);

        assignRole(inactiveUserId, "teacher", schoolId);

        jdbc.sql("UPDATE dbo.district_passkey_policies SET require_mfa_for_privileged = 0 WHERE id = 1").update();
    }

    @AfterAll
    static void tearDown() {
        if (testPools != null) {
            testPools.close();
            testPools = null;
        }
        SharedSqlServer.dropDatabaseQuietly(dbName);
        SharedSqlServer.dropDatabaseQuietly(dbOps);
    }

    @Test
    void sanitizeLmsNextPathRejectsOpenRedirectsAndDefaultsToLmsRoot() {
        assertThat(LmsFederationService.sanitizeLmsNextPath(null)).isEqualTo("/lms/");
        assertThat(LmsFederationService.sanitizeLmsNextPath("")).isEqualTo("/lms/");
        assertThat(LmsFederationService.sanitizeLmsNextPath("   ")).isEqualTo("/lms/");
        assertThat(LmsFederationService.sanitizeLmsNextPath("https://evil.com")).isEqualTo("/lms/");
        assertThat(LmsFederationService.sanitizeLmsNextPath("http://evil.com/lms/")).isEqualTo("/lms/");
        assertThat(LmsFederationService.sanitizeLmsNextPath("//evil.com")).isEqualTo("/lms/");
        assertThat(LmsFederationService.sanitizeLmsNextPath("/\\evil.com")).isEqualTo("/lms/");
        assertThat(LmsFederationService.sanitizeLmsNextPath("javascript:alert(1)")).isEqualTo("/lms/");
        assertThat(LmsFederationService.sanitizeLmsNextPath("/lms/foo\r\nSet-Cookie: a=b")).isEqualTo("/lms/");
        assertThat(LmsFederationService.sanitizeLmsNextPath("/lms/foo?redir=https://evil.com")).isEqualTo("/lms/");

        assertThat(LmsFederationService.sanitizeLmsNextPath("/lms/")).isEqualTo("/lms/");
        assertThat(LmsFederationService.sanitizeLmsNextPath("/lms/classes/42/coursework"))
                .isEqualTo("/lms/classes/42/coursework");
        assertThat(LmsFederationService.sanitizeLmsNextPath("/lms/courses/10?tab=grades"))
                .isEqualTo("/lms/courses/10?tab=grades");
    }

    @Test
    void mintSsoLaunchRedirectSignsExactWireFormatAndMapsSisRoles() throws Exception {
        disableFederation();
        assertThat(federationService.mintSsoLaunchRedirect(districtDs, SLUG, teacherUserId, "/lms/")).isEmpty();

        enableFederation();

        // Inactive user is refused.
        assertThat(federationService.mintSsoLaunchRedirect(districtDs, SLUG, inactiveUserId, "/lms/")).isEmpty();

        // Admin role mapping + exact token verification.
        Instant before = Instant.now();
        Optional<SsoLaunchRedirect> adminLaunchOpt = federationService.mintSsoLaunchRedirect(
                districtDs, SLUG, adminUserId, "/lms/classes/99/coursework");
        Instant after = Instant.now();
        assertThat(adminLaunchOpt).isPresent();
        SsoLaunchRedirect adminLaunch = adminLaunchOpt.get();
        assertThat(adminLaunch.lmsRole()).isEqualTo("admin");
        assertThat(adminLaunch.nextPath()).isEqualTo("/lms/classes/99/coursework");
        assertThat(UUID.fromString(adminLaunch.jti())).isNotNull();

        JsonNode adminClaims = verifyAndDecodeLaunchRedirect(adminLaunch.redirectUrl(), SHARED_SECRET);
        assertThat(adminClaims.path("v").asInt()).isEqualTo(1);
        assertThat(adminClaims.path("jti").asString()).isEqualTo(adminLaunch.jti());
        assertThat(adminClaims.path("email").asString()).isEqualTo("admin@ssol9a.test");
        assertThat(adminClaims.path("displayName").asString()).isEqualTo("Aurora Admin");
        assertThat(adminClaims.path("role").asString()).isEqualTo("admin");
        assertThat(adminClaims.path("sisUserId").asLong()).isEqualTo(adminUserId);
        assertThat(adminClaims.path("districtSlug").asString()).isEqualTo(SLUG);
        assertThat(adminClaims.path("exp").asLong())
                .isEqualTo(adminLaunch.expiresAt().getEpochSecond())
                .isBetween(before.plusSeconds(59).getEpochSecond(), after.plusSeconds(61).getEpochSecond());
        assertThat(adminClaims.path("next").asString()).isEqualTo("/lms/classes/99/coursework");

        // Role mappings across teacher, student, guardian, and multi-role priority.
        assertRoleMapping(teacherUserId, "mentor");
        assertRoleMapping(studentUserId, "student");
        assertRoleMapping(guardianUserId, "guardian");
        assertRoleMapping(multiRoleAdminUserId, "admin");
        assertRoleMapping(multiRoleMentorUserId, "mentor");
    }

    @Test
    void lmsLaunchEndpointRedirectsUnauthenticatedToSignInAndAuthenticatedToSignedLmsCallback() throws Exception {
        AccessLogRouteSweep.assertNoViolations(handlerMapping);

        enableFederation();

        // 1. Unauthenticated browser request -> 302 to /sign-in?next=... with strict headers.
        Browser anonymous = new Browser("198.51.100.31");
        HttpResponse<String> unauth = anonymous.get("/federation/lms-launch?next=/lms/classes/7/coursework");
        assertThat(unauth.statusCode()).isEqualTo(302);
        String signInLocation = unauth.headers().firstValue("Location").orElse("");
        assertThat(signInLocation).startsWith("/sign-in?next=");
        String decodedNext = URLDecoder.decode(
                signInLocation.substring("/sign-in?next=".length()), StandardCharsets.UTF_8);
        assertThat(decodedNext).startsWith("/federation/lms-launch?next=");
        assertSecurityHeaders(unauth);

        // 2. Authenticated SIS user -> 302 to signed LMS SSO callback URL with strict headers.
        Browser teacher = new Browser("198.51.100.32");
        teacher.signInWithOtp("teacher@ssol9a.test");

        HttpResponse<String> launchResp = teacher.get("/federation/lms-launch?next=/lms/classes/7/coursework");
        assertThat(launchResp.statusCode()).isEqualTo(302);
        assertSecurityHeaders(launchResp);
        String targetUrl = launchResp.headers().firstValue("Location").orElse("");
        assertThat(targetUrl).startsWith(LMS_BASE_URL + "/lms/sso/callback?token=");

        JsonNode claims = verifyAndDecodeLaunchRedirect(targetUrl, SHARED_SECRET);
        assertThat(claims.path("v").asInt()).isEqualTo(1);
        assertThat(claims.path("email").asString()).isEqualTo("teacher@ssol9a.test");
        assertThat(claims.path("displayName").asString()).isEqualTo("Jamie Chemist");
        assertThat(claims.path("role").asString()).isEqualTo("mentor");
        assertThat(claims.path("sisUserId").asLong()).isEqualTo(teacherUserId);
        assertThat(claims.path("districtSlug").asString()).isEqualTo(SLUG);
        assertThat(claims.path("next").asString()).isEqualTo("/lms/classes/7/coursework");

        // 2b. Signed-in root "/" lands on "/choose-track" when federation is enabled and no track is remembered,
        // while "/?stay=sis" stays on SIS Home.
        HttpResponse<String> chooseTrackRoot = teacher.get("/");
        assertThat(chooseTrackRoot.statusCode()).isEqualTo(302);
        assertThat(chooseTrackRoot.headers().firstValue("Location").orElse(""))
                .endsWith("/choose-track");

        String schoolTrackValue = "school:" + schoolId;
        HttpResponse<String> choosePage = teacher.get("/choose-track");
        assertThat(choosePage.statusCode()).isEqualTo(200);
        assertThat(choosePage.body())
                .contains("Select your track to sign in")
                .contains("action=\"/choose-track\"")
                .contains(schoolTrackValue);
        String trackCsrf = teacher.csrfFrom(choosePage.body());

        // Choosing a school track with remember=true sets the session school scope + cookie and redirects 303 to /home.
        HttpResponse<String> pickSchool = teacher.post(
                "/choose-track",
                "_csrf=" + URLEncoder.encode(trackCsrf, StandardCharsets.UTF_8)
                        + "&track=" + URLEncoder.encode(schoolTrackValue, StandardCharsets.UTF_8)
                        + "&remember=true");
        assertThat(pickSchool.statusCode()).isEqualTo(303);
        assertThat(pickSchool.headers().firstValue("Location").orElse(""))
                .endsWith("/home");
        assertThat(pickSchool.headers().allValues("Set-Cookie"))
                .anySatisfy(c -> assertThat(c).contains("hydrogen_default_track=" + schoolTrackValue));

        // Subsequent GET / skips straight to /home using the remembered school track cookie.
        HttpResponse<String> rememberedRoot = teacher.get("/");
        assertThat(rememberedRoot.statusCode()).isEqualTo(302);
        assertThat(rememberedRoot.headers().firstValue("Location").orElse(""))
                .endsWith("/home");

        // Reset clears the remembered cookie so GET / returns to the school track picker.
        HttpResponse<String> resetPage = teacher.get("/choose-track?reset=1");
        assertThat(resetPage.statusCode()).isEqualTo(200);
        HttpResponse<String> afterResetRoot = teacher.get("/");
        assertThat(afterResetRoot.statusCode()).isEqualTo(302);
        assertThat(afterResetRoot.headers().firstValue("Location").orElse(""))
                .endsWith("/choose-track");

        // Choosing the school track without remember=true still redirects 303 to /home.
        String nonRememberCsrf = teacher.csrfFrom(resetPage.body());
        HttpResponse<String> pickWithoutRemember = teacher.post(
                "/choose-track",
                "_csrf=" + URLEncoder.encode(nonRememberCsrf, StandardCharsets.UTF_8)
                        + "&track=" + URLEncoder.encode(schoolTrackValue, StandardCharsets.UTF_8));
        assertThat(pickWithoutRemember.statusCode()).isEqualTo(303);
        assertThat(pickWithoutRemember.headers().firstValue("Location").orElse(""))
                .endsWith("/home");

        HttpResponse<String> staySisRoot = teacher.get("/?stay=sis");
        assertThat(staySisRoot.statusCode()).isEqualTo(302);
        assertThat(staySisRoot.headers().firstValue("Location").orElse(""))
                .endsWith("/home");

        // Per-school LMS toggle (V078): enabled by default (1), returns false when toggled to 0.
        assertThat(federationService.isLmsEnabledForScope(districtDs, schoolId)).isTrue();
        federationService.saveSchoolLmsTracks(
                districtDs,
                new ActorContext(adminUserId, "admin@ssol9a.test"),
                Map.of(schoolId, false),
                Map.of(schoolId, "Traditional SIS Track"));
        assertThat(federationService.isLmsEnabledForScope(districtDs, schoolId)).isFalse();
        assertThat(federationService.isLmsEnabledForScope(districtDs, null)).isFalse();
        federationService.saveSchoolLmsTracks(
                districtDs,
                new ActorContext(adminUserId, "admin@ssol9a.test"),
                Map.of(schoolId, true),
                Map.of(schoolId, ""));
        assertThat(federationService.isLmsEnabledForScope(districtDs, schoolId)).isTrue();

        // ShellNavigation exposes Hydrogen LMS workspace, Learning area & Daily menu links when enabled.
        ShellNavigation.NavigationView enabledNav = shellNavigation.forUser(districtDs, teacherUserId);
        assertThat(enabledNav.hasLmsFederation()).isTrue();
        assertThat(enabledNav.workspaces())
                .anySatisfy(ws -> {
                    assertThat(ws.label()).isEqualTo("Learning (LMS)");
                    assertThat(ws.href()).isEqualTo("/federation/lms-launch?next=/lms/");
                });
        assertThat(enabledNav.allModules())
                .anySatisfy(mod -> {
                    assertThat(mod.label()).isEqualTo("Learning (LMS)");
                    assertThat(mod.href()).isEqualTo("/federation/lms-launch?next=/lms/");
                });
        assertThat(enabledNav.areas())
                .extracting(ShellNavigation.NavArea::id)
                .containsSubsequence("daily", "learning", "academics");
        assertThat(enabledNav.areas().stream()
                .filter(a -> "learning".equals(a.id()))
                .findFirst()
                .orElseThrow()
                .features())
                .extracting(ShellNavigation.NavLink::href)
                .contains(
                        "/federation/lms-launch?next=/lms/courses",
                        "/federation/lms-launch?next=/lms/grading");

        ShellNavigation.NavigationView adminEnabledNav = shellNavigation.forUser(districtDs, adminUserId);
        assertThat(adminEnabledNav.hasLmsFederation()).isTrue();
        assertThat(adminEnabledNav.allModules())
                .extracting(ShellNavigation.NavModule::id)
                .contains("lms", "lms_action_center", "lms_messages", "courses", "grading_studio", "lms_admin");

        // 3. When federation is disabled -> 303 fallback to /home, root "/" goes to /home, and LMS area/workspace omitted.
        disableFederation();
        HttpResponse<String> disabledRoot = teacher.get("/");
        assertThat(disabledRoot.statusCode()).isEqualTo(302);
        assertThat(disabledRoot.headers().firstValue("Location").orElse(""))
                .endsWith("/home");

        HttpResponse<String> disabledResp = teacher.get("/federation/lms-launch?next=/lms/");
        assertThat(disabledResp.statusCode()).isEqualTo(303);
        assertThat(disabledResp.headers().firstValue("Location")).hasValue("/home");
        assertSecurityHeaders(disabledResp);

        ShellNavigation.NavigationView disabledNav = shellNavigation.forUser(districtDs, teacherUserId);
        assertThat(disabledNav.hasLmsFederation()).isFalse();
        assertThat(disabledNav.areas())
                .extracting(ShellNavigation.NavArea::id)
                .doesNotContain("learning");
        assertThat(disabledNav.workspaces())
                .extracting(ShellNavigation.WorkspaceItem::href)
                .doesNotContain("/federation/lms-launch?next=/lms/");
    }

    // ---- Verification & Helpers ------------------------------------------------------------------------

    private void assertRoleMapping(long userId, String expectedLmsRole) throws Exception {
        SsoLaunchRedirect launch = federationService.mintSsoLaunchRedirect(
                districtDs, SLUG, userId, "/lms/").orElseThrow();
        assertThat(launch.lmsRole()).isEqualTo(expectedLmsRole);
        JsonNode claims = verifyAndDecodeLaunchRedirect(launch.redirectUrl(), SHARED_SECRET);
        assertThat(claims.path("role").asString()).isEqualTo(expectedLmsRole);
        assertThat(claims.path("sisUserId").asLong()).isEqualTo(userId);
    }

    private static JsonNode verifyAndDecodeLaunchRedirect(String redirectUrl, String secret) throws Exception {
        URI uri = URI.create(redirectUrl);
        assertThat(uri.getScheme() + "://" + uri.getAuthority()).isEqualTo(LMS_BASE_URL);
        assertThat(uri.getPath()).isEqualTo("/lms/sso/callback");
        String query = uri.getRawQuery();
        assertThat(query).startsWith("token=");
        String token = URLDecoder.decode(query.substring("token=".length()), StandardCharsets.UTF_8);

        int dot = token.indexOf('.');
        assertThat(dot).isPositive();
        assertThat(token.indexOf('.', dot + 1)).isEqualTo(-1);

        String payloadB64 = token.substring(0, dot);
        String sigHex = token.substring(dot + 1);
        assertThat(sigHex).matches("^[0-9a-f]{64}$");

        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        String expectedHex = HexFormat.of().formatHex(mac.doFinal(payloadB64.getBytes(StandardCharsets.UTF_8)));
        assertThat(sigHex).isEqualTo(expectedHex);

        byte[] jsonBytes = Base64.getUrlDecoder().decode(payloadB64);
        return JSON.readTree(jsonBytes);
    }

    private static void assertSecurityHeaders(HttpResponse<?> resp) {
        assertThat(resp.headers().firstValue("Cache-Control"))
                .hasValueSatisfying(v -> assertThat(v).contains("no-store"));
        assertThat(resp.headers().firstValue("Referrer-Policy")).hasValue("no-referrer");
        assertThat(resp.headers().firstValue("X-Content-Type-Options")).hasValue("nosniff");
    }

    private void enableFederation() {
        federationService.saveSettings(
                districtDs,
                new ActorContext(adminUserId, "admin@ssol9a.test"),
                new SaveFederationSettingsRequest(true, LMS_BASE_URL + "/", SHARED_SECRET, false, true, true));
    }

    private void disableFederation() {
        federationService.saveSettings(
                districtDs,
                new ActorContext(adminUserId, "admin@ssol9a.test"),
                new SaveFederationSettingsRequest(false, LMS_BASE_URL, null, false, true, true));
    }

    private final class Browser {
        private static final Pattern CSRF = Pattern.compile("name=\"_csrf\"\\s+value=\"([^\"]+)\"");
        private final HttpClient http = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();
        private final Map<String, String> cookies = new LinkedHashMap<>();
        private final String clientIp;

        Browser(String clientIp) {
            this.clientIp = clientIp;
        }

        void signInWithOtp(String email) throws Exception {
            OTP_CODES.remove(email.toLowerCase(Locale.ROOT));
            HttpResponse<String> page = get("/sign-in");
            assertThat(page.statusCode()).isEqualTo(200);
            String csrf = csrfFrom(page.body());
            HttpResponse<String> sent = post("/sign-in/email",
                    "_csrf=" + enc(csrf) + "&email=" + enc(email));
            assertThat(sent.statusCode()).isEqualTo(200);
            String code = OTP_CODES.get(email.toLowerCase(Locale.ROOT));
            assertThat(code).isNotBlank();
            String verifyCsrf = csrfFrom(sent.body());
            HttpResponse<String> verified = post("/sign-in/email/verify",
                    "_csrf=" + enc(verifyCsrf) + "&email=" + enc(email) + "&code=" + enc(code));
            assertThat(verified.statusCode()).isIn(302, 303);
        }

        HttpResponse<String> get(String path) throws Exception {
            HttpRequest.Builder req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                    .header("X-Forwarded-Host", HOST)
                    .header("X-Forwarded-For", clientIp)
                    .header("Accept", "text/html");
            applyCookies(req);
            HttpResponse<String> resp = http.send(req.GET().build(), HttpResponse.BodyHandlers.ofString());
            storeCookies(resp);
            return resp;
        }

        HttpResponse<String> post(String path, String formBody) throws Exception {
            HttpRequest.Builder req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                    .header("X-Forwarded-Host", HOST)
                    .header("X-Forwarded-For", clientIp)
                    .header("Content-Type", "application/x-www-form-urlencoded");
            applyCookies(req);
            HttpResponse<String> resp = http.send(
                    req.POST(HttpRequest.BodyPublishers.ofString(formBody)).build(),
                    HttpResponse.BodyHandlers.ofString());
            storeCookies(resp);
            return resp;
        }

        String csrfFrom(String html) {
            Matcher m = CSRF.matcher(html);
            assertThat(m.find()).as("CSRF hidden input").isTrue();
            return m.group(1);
        }

        private void applyCookies(HttpRequest.Builder req) {
            if (!cookies.isEmpty()) {
                String joined = cookies.entrySet().stream()
                        .map(e -> e.getKey() + "=" + e.getValue())
                        .reduce((a, b) -> a + "; " + b)
                        .orElse("");
                req.header("Cookie", joined);
            }
        }

        private void storeCookies(HttpResponse<?> resp) {
            for (String header : resp.headers().allValues("Set-Cookie")) {
                String first = header.split(";", 2)[0];
                int eq = first.indexOf('=');
                if (eq > 0) {
                    String name = first.substring(0, eq).trim();
                    String val = first.substring(eq + 1).trim();
                    if (val.isEmpty() || header.contains("Max-Age=0")) {
                        cookies.remove(name);
                    } else {
                        cookies.put(name, val);
                    }
                }
            }
        }

        private static String enc(String v) {
            return URLEncoder.encode(v, StandardCharsets.UTF_8);
        }
    }

    private static long insert(String sql) {
        return jdbc.sql(sql + "; SELECT CAST(SCOPE_IDENTITY() AS BIGINT)").query(Long.class).single();
    }

    private static void assignRole(long userId, String roleKey, Long schoolId) {
        if (schoolId == null) {
            jdbc.sql("INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id, active) "
                    + "SELECT ?, id, NULL, 1 FROM dbo.roles WHERE role_key COLLATE DATABASE_DEFAULT = ?")
                    .params(userId, roleKey).update();
        } else {
            jdbc.sql("INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id, active) "
                    + "SELECT ?, id, ?, 1 FROM dbo.roles WHERE role_key COLLATE DATABASE_DEFAULT = ?")
                    .params(userId, schoolId, roleKey).update();
        }
    }

    private static TenantDescriptor district() {
        return new TenantDescriptor(
                SLUG,
                "Aurora Unified Schools",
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
        FederationSecurityConfig.class,
        HydrogenSecurityConfig.class,
        HydrogenSessionConfig.class,
        SignInController.class,
        TrackSelectionController.class,
        RootController.class,
        StudentScopeService.class,
        HomeReachService.class,
        UiShellRegistry.class,
        UiShellRepository.class,
        ShellNavigation.class,
        UiShellFilter.class,
        LmsFederationService.class,
        LmsSsoLaunchController.class,
        PrivacyBlurController.class,
        PrivacyBlurFilter.class,
        AccessLogWebConfig.class,
        AccessLogRepository.class
    })
    static class TestApp {

        @Bean
        PortalAccessService portalAccessService() {
            return new PortalAccessService();
        }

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
