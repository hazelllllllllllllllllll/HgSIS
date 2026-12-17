package org.hydrogen.web.federation;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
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
import org.hydrogen.domain.classes.ClassWorkspaceService;
import org.hydrogen.domain.federation.LmsFederationModels.ActorContext;
import org.hydrogen.domain.federation.LmsFederationModels.FavoriteToggleRequest;
import org.hydrogen.domain.federation.LmsFederationModels.GradePassbackRequest;
import org.hydrogen.domain.federation.LmsFederationModels.SaveFederationSettingsRequest;
import org.hydrogen.domain.federation.LmsFederationService;
import org.hydrogen.domain.home.HomeReachService;
import org.hydrogen.domain.portals.PortalAccessService;
import org.hydrogen.domain.roles.StudentScopeService;
import org.hydrogen.web.audit.AccessLogRouteSweep;
import org.hydrogen.web.audit.AccessLogWebConfig;
import org.hydrogen.web.classes.ClassWorkspaceController;
import org.hydrogen.web.security.HydrogenSecurityConfig;
import org.hydrogen.web.security.HydrogenSessionConfig;
import org.hydrogen.web.security.SignInController;
import org.hydrogen.web.tenancy.DistrictRoutingFilter;
import org.hydrogen.web.tenancy.TrustedProxyMatcher;
import org.hydrogen.web.ui.PrivacyBlurController;
import org.hydrogen.web.ui.PrivacyBlurFilter;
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
 * End-to-end Spring Boot + Spring Security + real SQL Server integration tests for Hydrogen LMS Federation
 * ({@link FederationSecurityConfig}, {@link LmsFederationController}, {@link LmsFederationSettingsController},
 * and the Class Workspace {@code Coursework} tab in {@code class_pivots.jte}).
 */
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@SpringBootTest(
        classes = LmsFederationWebTest.TestApp.class,
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "spring.flyway.enabled=false",
            "spring.main.banner-mode=off",
            "hydrogen.auth.session.secure-cookie=false",
            "hydrogen.auth.otp.max-per-email=50",
            "hydrogen.auth.otp.max-per-ip=100",
            "spring.autoconfigure.exclude=org.springframework.boot.session.jdbc.autoconfigure.JdbcSessionAutoConfiguration"
        })
class LmsFederationWebTest {

    private static final String HOST = "fed-l1b.test";
    private static final String MASTER_KEY = Base64.getEncoder().encodeToString(
            "0123456789abcdef0123456789abcdef".getBytes(StandardCharsets.US_ASCII));
    private static final String SHARED_SECRET = "hydrogen-lms-federation-web-test-shared-secret-2026";
    private static final String LMS_BASE_URL = "https://lms.fed-l1b.test";
    private static final JsonMapper JSON = JsonMapper.builder().build();
    static final Map<String, String> OTP_CODES = new ConcurrentHashMap<>();

    private static String dbName;
    private static String dbOps;
    private static TenantPoolManager testPools;
    private static DriverManagerDataSource districtDs;
    private static JdbcClient jdbc;

    private static long adminUserId;
    private static long teacherUserId;
    private static long sectionId;
    private static long studentId;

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
        dbName = SharedSqlServer.createDatabase("lms_fed_web");
        dbOps = SharedSqlServer.createDatabase("lms_fed_ops");
        HydrogenMigrator migrator = new HydrogenMigrator();
        migrator.migrateAllDistricts(List.of(district()), 1);
        migrator.migrateOps(new DriverManagerDataSource(
                SharedSqlServer.jdbcUrl(dbOps), SharedSqlServer.username(), SharedSqlServer.password()));

        districtDs = new DriverManagerDataSource(
                SharedSqlServer.jdbcUrl(dbName), SharedSqlServer.username(), SharedSqlServer.password());
        jdbc = JdbcClient.create(districtDs);

        long distId = insert("INSERT INTO dbo.districts (slug, name) VALUES (N'fed-l1b', N'Summit Public Schools')");
        long schoolId = insert("INSERT INTO dbo.schools (district_id, name) VALUES (" + distId + ", N'Summit High')");
        long yearId = insert("INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) "
                + "VALUES (N'2026-27', '2026-08-25', '2027-06-15', 1)");
        long termId = insert("INSERT INTO dbo.terms (school_year_id, name, starts_on, ends_on, code, is_current) "
                + "VALUES (" + yearId + ", N'Semester 1', '2026-08-25', '2027-01-20', N'S1', 1)");
        insert("INSERT INTO dbo.grading_periods (school_year_id, term_id, code, name, starts_on, ends_on, status) "
                + "VALUES (" + yearId + ", " + termId + ", N'Q1', N'Quarter 1', '2026-08-25', '2026-12-31', N'open')");
        long bellId = insert("INSERT INTO dbo.bell_schedules (school_id, school_year_id, name, is_default) "
                + "VALUES (" + schoolId + ", " + yearId + ", N'Regular', 1)");
        long p1 = insert("INSERT INTO dbo.bell_periods (bell_schedule_id, period_number, code, name, starts_at, ends_at, instructional_minutes, is_attendance_period, sort_order) "
                + "VALUES (" + bellId + ", 1, N'P1', N'Period 1', '08:00:00', '08:50:00', 50, 1, 10)");
        long courseId = insert("INSERT INTO dbo.courses (district_id, school_id, course_code, title, credits) "
                + "VALUES (" + distId + ", " + schoolId + ", N'CHEM101', N'Chemistry 1', 1.00)");
        sectionId = insert("INSERT INTO dbo.sections (school_year_id, term_id, school_id, course_id, bell_period_id, section_number, room, active) "
                + "VALUES (" + yearId + ", " + termId + ", " + schoolId + ", " + courseId + ", " + p1 + ", N'01', N'212', 1)");

        adminUserId = insert("INSERT INTO dbo.users (email, display_name) VALUES (N'admin@fedl1b.test', N'Summit Admin')");
        teacherUserId = insert("INSERT INTO dbo.users (email, display_name) VALUES (N'teacher@fedl1b.test', N'Jamie Chemist')");
        assignRole(adminUserId, "district_admin", null);
        assignRole(teacherUserId, "teacher", schoolId);

        jdbc.sql("INSERT INTO dbo.section_teachers (section_id, user_id, teacher_role, starts_on, active) VALUES (?, ?, N'primary', '2025-08-25', 1)")
                .params(sectionId, teacherUserId).update();

        studentId = insert("INSERT INTO dbo.students (school_id, sis_id, first_name, last_name, grade_level, status) "
                + "VALUES (" + schoolId + ", N'SUM-101', N'Avery', N'Chen', N'11', N'active')");
        long enrollmentId = insert("INSERT INTO dbo.enrollments (student_id, school_id, school_year_id, grade_level, start_date, status, is_primary, enrollment_role, fte) "
                + "VALUES (" + studentId + ", " + schoolId + ", " + yearId + ", N'11', '2026-08-25', N'active', 1, N'home', 1.00)");
        jdbc.sql("UPDATE dbo.district_passkey_policies SET require_mfa_for_privileged = 0 WHERE id = 1").update();
        jdbc.sql("INSERT INTO dbo.student_schedules (student_id, section_id, enrollment_id, start_date, status) VALUES (?, ?, ?, '2026-08-25', N'active')")
                .params(studentId, sectionId, enrollmentId).update();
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
    void allFederationAndClassRoutesPassFerpaAccessLogSweep() {
        AccessLogRouteSweep.assertNoViolations(handlerMapping);
    }

    @Test
    void federationEndpointsRejectBadHmacWith401AndAcceptValidHmacWith200And201() throws Exception {
        enableFederation();

        // 1. GET /api/federation/shell-manifest — bad signature -> 401
        HttpResponse<String> badManifest = signedGet(
                "/api/federation/shell-manifest",
                "actorEmail=teacher@fedl1b.test",
                "wrong-secret");
        assertThat(badManifest.statusCode()).isEqualTo(401);
        assertThat(badManifest.headers().firstValue("Cache-Control"))
                .hasValueSatisfying(v -> assertThat(v).contains("no-store"));
        assertThat(badManifest.headers().firstValue("X-Content-Type-Options")).hasValue("nosniff");

        // 2. GET /api/federation/shell-manifest — valid HMAC -> 200 with real Orbit areas
        HttpResponse<String> okManifest = signedGet(
                "/api/federation/shell-manifest",
                "actorEmail=teacher@fedl1b.test",
                SHARED_SECRET);
        assertThat(okManifest.statusCode()).isEqualTo(200);
        JsonNode manifestJson = JSON.readTree(okManifest.body());
        assertThat(manifestJson.path("districtSlug").asString()).isEqualTo("fed-l1b");
        assertThat(manifestJson.path("districtName").asString()).isEqualTo("Summit Public Schools");
        assertThat(manifestJson.path("actorEmail").asString()).isEqualTo("teacher@fedl1b.test");
        assertThat(manifestJson.path("areas").size()).isGreaterThanOrEqualTo(2);

        // 3. GET /api/federation/classes/{sectionId}/header — bad signature -> 401
        String headerPath = "/api/federation/classes/" + sectionId + "/header";
        HttpResponse<String> badHeader = signedGet(headerPath, "actorEmail=teacher@fedl1b.test", "wrong-secret");
        assertThat(badHeader.statusCode()).isEqualTo(401);

        // 4. GET /api/federation/classes/{sectionId}/header — valid HMAC -> 200 + FERPA audit log
        HttpResponse<String> okHeader = signedGet(headerPath, "actorEmail=teacher@fedl1b.test", SHARED_SECRET);
        assertThat(okHeader.statusCode()).isEqualTo(200);
        JsonNode headerJson = JSON.readTree(okHeader.body());
        assertThat(headerJson.path("sectionId").asLong()).isEqualTo(sectionId);
        assertThat(headerJson.path("courseCode").asString()).isEqualTo("CHEM101");
        assertThat(headerJson.path("lmsCourseworkUrl").asString())
                .isEqualTo(LMS_BASE_URL + "/lms/classes/" + sectionId + "/coursework");

        Awaitility.await().atMost(Duration.ofSeconds(10)).until(() ->
                jdbc.sql("SELECT COUNT(*) FROM dbo.access_log_entries WHERE action = N'federation_class_header' AND http_status = 200")
                        .query(Integer.class).single() > 0);

        // 5. POST /api/federation/gradebook/passback — bad signature -> 401
        String passbackPath = "/api/federation/gradebook/passback";
        GradePassbackRequest req = new GradePassbackRequest(
                "web-idem-chem-001",
                sectionId,
                studentId,
                "lms-chem-lab-1",
                "Titration Lab",
                "Labs",
                new BigDecimal("28.50"),
                new BigDecimal("30.00"),
                "scored",
                false,
                "A",
                Instant.now());
        byte[] body = JSON.writeValueAsBytes(req);

        HttpResponse<String> badPassback = signedPost(passbackPath, body, "wrong-secret");
        assertThat(badPassback.statusCode()).isEqualTo(401);

        // 6. POST /api/federation/gradebook/passback — valid HMAC -> 201 Created, replay -> 200 duplicate
        HttpResponse<String> createdPassback = signedPost(passbackPath, body, SHARED_SECRET);
        assertThat(createdPassback.statusCode()).isEqualTo(201);
        JsonNode receipt1 = JSON.readTree(createdPassback.body());
        assertThat(receipt1.path("accepted").asBoolean()).isTrue();
        assertThat(receipt1.path("duplicate").asBoolean()).isFalse();
        long passbackId = receipt1.path("passbackId").asLong();
        assertThat(passbackId).isPositive();

        HttpResponse<String> dupPassback = signedPost(passbackPath, body, SHARED_SECRET);
        assertThat(dupPassback.statusCode()).isEqualTo(200);
        JsonNode receipt2 = JSON.readTree(dupPassback.body());
        assertThat(receipt2.path("accepted").asBoolean()).isTrue();
        assertThat(receipt2.path("duplicate").asBoolean()).isTrue();
        assertThat(receipt2.path("passbackId").asLong()).isEqualTo(passbackId);

        Awaitility.await().atMost(Duration.ofSeconds(10)).until(() ->
                jdbc.sql("SELECT COUNT(*) FROM dbo.access_log_entries WHERE action = N'federation_grade_passback' AND http_status = 201")
                        .query(Integer.class).single() > 0);
    }

    @Test
    void settingsUiEnforcesPermissionAndClassWorkspaceRendersCourseworkPivot() throws Exception {
        enableFederation();

        // Teacher lacks integrations.lms_federation_manage -> 403 on settings UI, but sees Coursework tab in Class Workspace!
        Browser teacher = new Browser("198.51.100.21");
        teacher.signInWithOtp("teacher@fedl1b.test");

        HttpResponse<String> forbidden = teacher.get("/district/settings/lms-federation");
        assertThat(forbidden.statusCode()).isEqualTo(403);

        HttpResponse<String> rosterPage = teacher.get("/classes/" + sectionId + "/roster");
        assertThat(rosterPage.statusCode()).isEqualTo(200);
        assertThat(rosterPage.body())
                .contains("Coursework")
                .contains(LMS_BASE_URL + "/lms/classes/" + sectionId + "/coursework");

        // District admin can load & save /district/settings/lms-federation with WCAG 2.1 AA + strict CSP markup.
        Browser admin = new Browser("198.51.100.22");
        admin.signInWithOtp("admin@fedl1b.test");

        HttpResponse<String> settingsPage = admin.get("/district/settings/lms-federation");
        assertThat(settingsPage.statusCode()).isEqualTo(200);
        assertThat(settingsPage.headers().firstValue("Cache-Control"))
                .hasValueSatisfying(v -> assertThat(v).contains("no-store"));
        String html = settingsPage.body();
        assertThat(html)
                .contains("LMS Federation")
                .contains("<caption class=\"b3c-sr-only\">Recent LMS grade passbacks</caption>")
                .contains("<th scope=\"col\">")
                .doesNotContain("style=\"")
                .doesNotContain("<svg")
                .doesNotContain(SHARED_SECRET);
    }

    @Test
    void unifiedNavigationAndFederatedFavoritesToggleRoundTripWithValidation() throws Exception {
        // 1. ShellNavigation includes "learning" area & hasLmsFederation == true when enabled, and omits it when disabled.
        disableFederation();
        ShellNavigation.NavigationView disabledNav = shellNavigation.forUser(districtDs, teacherUserId);
        assertThat(disabledNav.hasLmsFederation()).isFalse();
        assertThat(disabledNav.areas())
                .extracting(ShellNavigation.NavArea::id)
                .doesNotContain("learning");

        enableFederation();
        ShellNavigation.NavigationView enabledNav = shellNavigation.forUser(districtDs, teacherUserId);
        assertThat(enabledNav.hasLmsFederation()).isTrue();
        assertThat(enabledNav.areas())
                .extracting(ShellNavigation.NavArea::id)
                .containsSubsequence("daily", "learning");
        assertThat(enabledNav.areas().stream()
                .filter(a -> "learning".equals(a.id()))
                .findFirst()
                .orElseThrow()
                .features())
                .extracting(ShellNavigation.NavLink::href)
                .contains(
                        "/federation/lms-launch?next=/lms/courses",
                        "/federation/lms-launch?next=/lms/grading");

        // 2. POST /api/federation/favorites/toggle — missing/bad HMAC -> 401
        String togglePath = "/api/federation/favorites/toggle";
        FavoriteToggleRequest pinReq = new FavoriteToggleRequest(
                "teacher@fedl1b.test", "Grading Studio", "/lms/grading", "Learning");
        byte[] pinBody = JSON.writeValueAsBytes(pinReq);

        HttpResponse<String> missingHmac = unsignedPost(togglePath, pinBody);
        assertThat(missingHmac.statusCode()).isEqualTo(401);

        HttpResponse<String> badHmac = signedPost(togglePath, pinBody, "wrong-secret");
        assertThat(badHmac.statusCode()).isEqualTo(401);

        // 3. External href rejected with 422
        FavoriteToggleRequest evilReq = new FavoriteToggleRequest(
                "teacher@fedl1b.test", "Evil", "https://evil.example", "Learning");
        HttpResponse<String> evilResp = signedPost(togglePath, JSON.writeValueAsBytes(evilReq), SHARED_SECRET);
        assertThat(evilResp.statusCode()).isEqualTo(422);

        // 4. Valid HMAC pins /lms/grading in dbo.user_favorites and surfaces it in both toggle response and shell-manifest
        HttpResponse<String> pinResp = signedPost(togglePath, pinBody, SHARED_SECRET);
        assertThat(pinResp.statusCode()).isEqualTo(200);
        assertThat(pinResp.headers().firstValue("Cache-Control"))
                .hasValueSatisfying(v -> assertThat(v).contains("no-store"));
        assertThat(pinResp.headers().firstValue("X-Content-Type-Options")).hasValue("nosniff");
        JsonNode pinJson = JSON.readTree(pinResp.body());
        assertThat(pinJson.path("pinned").asBoolean()).isTrue();
        assertThat(containsFavoriteHref(pinJson.path("favorites"), "/lms/grading", "Grading Studio", "Learning")).isTrue();
        assertThat(jdbc.sql("SELECT COUNT(*) FROM dbo.user_favorites WHERE user_id = ? AND href = N'/lms/grading'")
                .param(teacherUserId).query(Integer.class).single()).isEqualTo(1);

        HttpResponse<String> manifestAfterPin = signedGet(
                "/api/federation/shell-manifest", "actorEmail=teacher@fedl1b.test", SHARED_SECRET);
        assertThat(manifestAfterPin.statusCode()).isEqualTo(200);
        JsonNode manifestPinJson = JSON.readTree(manifestAfterPin.body());
        assertThat(containsFavoriteHref(manifestPinJson.path("favorites"), "/lms/grading", "Grading Studio", "Learning")).isTrue();

        // 5. Second toggle unpins /lms/grading in dbo.user_favorites and removes it from both responses
        HttpResponse<String> unpinResp = signedPost(togglePath, pinBody, SHARED_SECRET);
        assertThat(unpinResp.statusCode()).isEqualTo(200);
        JsonNode unpinJson = JSON.readTree(unpinResp.body());
        assertThat(unpinJson.path("pinned").asBoolean()).isFalse();
        assertThat(containsFavoriteHref(unpinJson.path("favorites"), "/lms/grading", "Grading Studio", "Learning")).isFalse();
        assertThat(jdbc.sql("SELECT COUNT(*) FROM dbo.user_favorites WHERE user_id = ? AND href = N'/lms/grading'")
                .param(teacherUserId).query(Integer.class).single()).isEqualTo(0);

        HttpResponse<String> manifestAfterUnpin = signedGet(
                "/api/federation/shell-manifest", "actorEmail=teacher@fedl1b.test", SHARED_SECRET);
        assertThat(manifestAfterUnpin.statusCode()).isEqualTo(200);
        JsonNode manifestUnpinJson = JSON.readTree(manifestAfterUnpin.body());
        assertThat(containsFavoriteHref(manifestUnpinJson.path("favorites"), "/lms/grading", "Grading Studio", "Learning")).isFalse();
    }

    // ---- Helpers ---------------------------------------------------------------------------------------

    private static boolean containsFavoriteHref(JsonNode favoritesArray, String href, String label, String area) {
        if (favoritesArray == null || !favoritesArray.isArray()) {
            return false;
        }
        for (int i = 0; i < favoritesArray.size(); i++) {
            JsonNode item = favoritesArray.get(i);
            if (href.equals(item.path("href").asString())
                    && label.equals(item.path("label").asString())
                    && area.equals(item.path("area").asString())) {
                return true;
            }
        }
        return false;
    }

    private void enableFederation() {
        federationService.saveSettings(
                districtDs,
                new ActorContext(adminUserId, "admin@fedl1b.test"),
                new SaveFederationSettingsRequest(true, LMS_BASE_URL, SHARED_SECRET, false, true, true));
    }

    private void disableFederation() {
        federationService.saveSettings(
                districtDs,
                new ActorContext(adminUserId, "admin@fedl1b.test"),
                new SaveFederationSettingsRequest(false, LMS_BASE_URL, null, false, true, true));
    }

    private HttpResponse<String> unsignedPost(String path, byte[] body) throws Exception {
        HttpRequest req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("X-Forwarded-Host", HOST)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofByteArray(body))
                .build();
        return HttpClient.newHttpClient().send(req, HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> signedGet(String path, String query, String secret) throws Exception {
        String ts = String.valueOf(Instant.now().getEpochSecond());
        String sig = LmsFederationService.computeHmacSignature(secret, ts, "GET", path, new byte[0]);
        String fullPath = (query == null || query.isBlank()) ? path : (path + "?" + query);
        HttpRequest req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + fullPath))
                .header("X-Forwarded-Host", HOST)
                .header(LmsFederationController.HEADER_TIMESTAMP, ts)
                .header(LmsFederationController.HEADER_SIGNATURE, sig)
                .GET()
                .build();
        return HttpClient.newHttpClient().send(req, HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> signedPost(String path, byte[] body, String secret) throws Exception {
        String ts = String.valueOf(Instant.now().getEpochSecond());
        String sig = LmsFederationService.computeHmacSignature(secret, ts, "POST", path, body);
        HttpRequest req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("X-Forwarded-Host", HOST)
                .header("Content-Type", "application/json")
                .header(LmsFederationController.HEADER_TIMESTAMP, ts)
                .header(LmsFederationController.HEADER_SIGNATURE, sig)
                .POST(HttpRequest.BodyPublishers.ofByteArray(body))
                .build();
        return HttpClient.newHttpClient().send(req, HttpResponse.BodyHandlers.ofString());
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

        private String csrfFrom(String html) {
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
                "fed-l1b",
                "Summit Public Schools",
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
        StudentScopeService.class,
        HomeReachService.class,
        UiShellRegistry.class,
        UiShellRepository.class,
        ShellNavigation.class,
        UiShellFilter.class,
        LmsFederationService.class,
        ClassWorkspaceService.class,
        ClassWorkspaceController.class,
        LmsFederationController.class,
        LmsFederationSettingsController.class,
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
