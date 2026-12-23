package org.hydrogen.web.pbis;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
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
import org.hydrogen.domain.enrollment.EnrollmentDomainConfig;
import org.hydrogen.domain.pbis.PbisDomainConfig;
import org.hydrogen.domain.roles.StudentScopeService;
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
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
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
 * Live SQL Server Spring Boot HTTP integration tests for {@link PbisController} and
 * {@link PbisCicoController} ({@code V091}): route sweep, RBAC, CSRF, 1-tap awards, atomic store
 * redemptions, CICO daily check-in/check-out, subgroup equity dashboard, strict CSP, {@code no-store},
 * and zero banned words.
 */
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@SpringBootTest(
        classes = PbisControllerWebTest.TestApp.class,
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
class PbisControllerWebTest {

    private static final String HOST = "pbis-web.test";
    private static final String SLUG = "pbis-web";
    private static final String MASTER_KEY = Base64.getEncoder().encodeToString(
            "0123456789abcdef0123456789abcdef".getBytes(StandardCharsets.US_ASCII));
    private static final List<String> BANNED_WORDS = List.of(
            "PowerSchool", "MISTAR", "Skyward", "Infinite Campus", "Synergy", "Aeries",
            "Metro", "SharePoint", "Office", "Windows");

    static final Map<String, String> OTP_CODES = new ConcurrentHashMap<>();

    private static String db;
    private static String dbOps;
    private static DriverManagerDataSource ds;
    private static JdbcClient jdbc;
    private static TenantPoolManager testPools;

    private static long schoolA;
    private static long schoolB;
    private static long schoolYearId;
    private static long sectionA;

    private static long schoolAdminA;
    private static long teacherA;
    private static long itTechA;

    private static long studentMaya;
    private static long studentLiam;
    private static long cicoPlanId;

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
        db = SharedSqlServer.createDatabase("t207_pbis_web");
        dbOps = SharedSqlServer.createDatabase("t207_pbis_web_ops");
        HydrogenMigrator migrator = new HydrogenMigrator();
        migrator.migrateAllDistricts(List.of(district()), 1);
        migrator.migrateOps(new DriverManagerDataSource(
                SharedSqlServer.jdbcUrl(dbOps), SharedSqlServer.username(), SharedSqlServer.password()));

        ds = new DriverManagerDataSource(
                SharedSqlServer.jdbcUrl(db), SharedSqlServer.username(), SharedSqlServer.password());
        jdbc = JdbcClient.create(ds);

        long districtId = insert(
                "INSERT INTO dbo.districts (slug, name) VALUES (N'" + SLUG + "', N'Maple Ridge District')");
        schoolA = insert(
                "INSERT INTO dbo.schools (district_id, name, state_school_code) VALUES ("
                        + districtId + ", N'Maple High School', N'08201')");
        schoolB = insert(
                "INSERT INTO dbo.schools (district_id, name, state_school_code) VALUES ("
                        + districtId + ", N'Pine Elementary', N'08202')");
        schoolYearId = insert(
                "INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) "
                        + "VALUES (N'2026-27', '2026-08-25', '2027-06-15', 1)");
        long termId = insert(
                "INSERT INTO dbo.terms (school_year_id, name, starts_on, ends_on) "
                        + "VALUES (" + schoolYearId + ", N'Full Year', '2026-08-25', '2027-06-15')");
        long courseId = insert(
                "INSERT INTO dbo.courses (district_id, school_id, course_code, title, credits) "
                        + "VALUES (" + districtId + ", " + schoolA + ", N'ENG10', N'English 10', 1.00)");
        sectionA = insert(
                "INSERT INTO dbo.sections (school_year_id, term_id, school_id, course_id, section_number, room, active) "
                        + "VALUES (" + schoolYearId + ", " + termId + ", " + schoolA + ", " + courseId + ", N'01', N'112', 1)");

        schoolAdminA = userWithRole("sadmin@pbis-web.test", "Principal Rivera", "school_admin", schoolA);
        teacherA = userWithRole("teacher@pbis-web.test", "Ms. Patel", "teacher", schoolA);
        itTechA = userWithRole("tech@pbis-web.test", "Jordan Tech", "it_technician", schoolA);

        jdbc.sql("INSERT INTO dbo.section_teachers (section_id, user_id, teacher_role, active) VALUES (?, ?, N'primary', 1)")
                .params(sectionA, teacherA).update();

        studentMaya = enrollStudent(schoolA, "PB-1001", "Maya", "Alvarez", "10", "F", "{\"hispanic_latino\":true}");
        studentLiam = enrollStudent(schoolA, "PB-1002", "Liam", "Brooks", "10", "M", "{\"race_ethnicity\":\"WH\"}");
        for (long sid : new long[] {studentMaya, studentLiam}) {
            jdbc.sql("INSERT INTO dbo.student_schedules (student_id, section_id, start_date, status) VALUES (?, ?, '2026-08-25', N'active')")
                    .params(sid, sectionA).update();
        }

        // Seed a V030 behavior_cico MTSS plan for Maya and a V014 discipline incident for equity reporting.
        cicoPlanId = insert("""
                INSERT INTO dbo.mtss_intervention_plans (
                    student_id, school_id, school_year_id, tier, domain, status,
                    goal_statement, strategy_summary, metric_name, metric_unit,
                    baseline_score, target_score, starts_on, lead_user_id
                ) VALUES (
                    %d, %d, %d, N'tier_2', N'behavior_cico', N'active',
                    N'Achieve 80%% daily CICO goal.',
                    N'Daily check-in and check-out.',
                    N'CICO Percent', N'percent', 65.00, 80.00, '2026-09-01', %d
                )
                """.formatted(studentMaya, schoolA, schoolYearId, schoolAdminA));

        long incId = insert("""
                INSERT INTO dbo.discipline_incidents (
                    school_id, school_year_id, incident_number, occurred_on, location_code,
                    behavior_code, severity, summary, reported_by_user_id
                ) VALUES (
                    %d, %d, N'PBW-INC-1', '2026-09-20', N'classroom',
                    N'disruption', N'minor', N'Classroom disruption', %d
                )
                """.formatted(schoolA, schoolYearId, teacherA));
        insert("INSERT INTO dbo.discipline_participants (incident_id, student_id, role) VALUES ("
                + incId + ", " + studentLiam + ", N'offender')");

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
    @Order(1)
    void routeSweepAndAuditsStudentAccessCoverAllPbisHandlers() {
        AccessLogRouteSweep.assertNoViolations(handlerMapping);
        assertThat(AccessLogRouteSweep.protectedHandlerCount(handlerMapping)).isGreaterThanOrEqualTo(10);

        Set<Class<?>> controllers = Set.of(PbisController.class, PbisCicoController.class);
        int audited = 0;
        for (var entry : handlerMapping.getHandlerMethods().entrySet()) {
            var hm = entry.getValue();
            if (controllers.contains(hm.getBeanType())) {
                AuditsStudentAccess marker =
                        AnnotatedElementUtils.findMergedAnnotation(hm.getMethod(), AuditsStudentAccess.class);
                if (marker == null) {
                    marker = AnnotatedElementUtils.findMergedAnnotation(hm.getBeanType(), AuditsStudentAccess.class);
                }
                assertThat(marker)
                        .as("@AuditsStudentAccess on %s#%s", hm.getBeanType().getSimpleName(), hm.getMethod().getName())
                        .isNotNull();
                assertThat(marker.action()).isNotBlank();
                audited++;
            }
        }
        assertThat(audited).isGreaterThanOrEqualTo(10);
    }

    @Test
    @Order(2)
    void unauthenticatedRbacSchoolScopeAndCsrfEnforcedAcrossPbisRoutes() throws Exception {
        // 1. Unauthenticated requests: 401 JSON / 302 sign-in HTML.
        Browser anon = new Browser("198.51.100.60");
        assertThat(anon.getWithAccept("/pbis", "application/json").statusCode()).isEqualTo(401);
        assertThat(anon.getWithAccept("/pbis/cico", "application/json").statusCode()).isEqualTo(401);
        HttpResponse<String> anonHtml = anon.get("/pbis");
        assertThat(anonHtml.statusCode()).isEqualTo(302);
        assertThat(location(anonHtml)).contains("/sign-in");

        // 2. Unauthorized role (it_technician) receives 403 across all PBIS routes.
        Browser tech = new Browser("198.51.100.61");
        tech.signInWithOtp("tech@pbis-web.test");
        for (String path : List.of(
                "/pbis?schoolId=" + schoolA,
                "/pbis/tap?schoolId=" + schoolA,
                "/pbis/store?schoolId=" + schoolA,
                "/pbis/cico?schoolId=" + schoolA,
                "/pbis/equity?schoolId=" + schoolA,
                "/pbis/settings?schoolId=" + schoolA)) {
            assertThat(tech.get(path).statusCode()).as("it_technician 403 on %s", path).isEqualTo(403);
        }

        // 3. Teacher has pbis.award (200 on award/store/cico) but NOT pbis.manage (403 on equity/settings).
        Browser teacher = new Browser("198.51.100.62");
        teacher.signInWithOtp("teacher@pbis-web.test");
        assertThat(teacher.get("/pbis?schoolId=" + schoolA).statusCode()).isEqualTo(200);
        assertThat(teacher.get("/pbis/tap?schoolId=" + schoolA).statusCode()).isEqualTo(200);
        assertThat(teacher.get("/pbis/store?schoolId=" + schoolA).statusCode()).isEqualTo(200);
        assertThat(teacher.get("/pbis/cico?schoolId=" + schoolA).statusCode()).isEqualTo(200);
        assertThat(teacher.get("/pbis/equity?schoolId=" + schoolA).statusCode()).isEqualTo(403);
        assertThat(teacher.get("/pbis/settings?schoolId=" + schoolA).statusCode()).isEqualTo(403);
        assertThat(teacher.get("/pbis?schoolId=" + schoolB).statusCode()).isEqualTo(403);

        // 4. Missing CSRF token returns 403 on PBIS POST mutations.
        assertThat(teacher.post("/pbis/award", Map.of(
                "schoolId", Long.toString(schoolA),
                "singleStudentId", Long.toString(studentMaya),
                "points", "3")).statusCode()).isEqualTo(403);
        assertThat(teacher.post("/pbis/store/redeem", Map.of(
                "schoolId", Long.toString(schoolA),
                "studentId", Long.toString(studentMaya),
                "storeItemId", "1")).statusCode()).isEqualTo(403);
        assertThat(teacher.post("/pbis/cico/" + studentMaya + "/checkin", Map.of(
                "schoolId", Long.toString(schoolA),
                "action", "morning")).statusCode()).isEqualTo(403);
    }

    @Test
    @Order(3)
    void endToEndPbisSettingsOneTapAwardStoreRedeemCicoAndEquityWorkOverHttp() throws Exception {
        Browser admin = new Browser("198.51.100.63");
        admin.signInWithOtp("sadmin@pbis-web.test");

        // 1. Admin creates an expectation on /pbis/settings.
        HttpResponse<String> settingsPage = admin.get("/pbis/settings?schoolId=" + schoolA);
        assertThat(settingsPage.statusCode()).isEqualTo(200);
        assertSecurityHeaders("GET /pbis/settings", settingsPage);
        assertPageHygiene("GET /pbis/settings", settingsPage.body());

        HttpResponse<String> createExp = admin.post("/pbis/settings/expectations", Map.of(
                "_csrf", extractCsrf(settingsPage.body()),
                "schoolId", Long.toString(schoolA),
                "code", "READY",
                "label", "Be Ready",
                "description", "Arrive prepared to learn",
                "defaultPoints", "5",
                "badgeColor", "blue",
                "sortOrder", "10"));
        assertThat(createExp.statusCode()).isEqualTo(302);
        assertThat(location(createExp)).contains("notice=");

        long expId = jdbc.sql("SELECT id FROM dbo.pbis_expectations WHERE school_id = ? AND code = N'READY'")
                .param(schoolA).query(Long.class).single();

        // 2. Admin creates a finite-stock store item on /pbis/store.
        HttpResponse<String> adminStore = admin.get("/pbis/store?schoolId=" + schoolA);
        assertThat(adminStore.statusCode()).isEqualTo(200);
        assertSecurityHeaders("GET /pbis/store (admin)", adminStore);
        assertPageHygiene("GET /pbis/store (admin)", adminStore.body());

        HttpResponse<String> createItem = admin.post("/pbis/store/items", Map.of(
                "_csrf", extractCsrf(adminStore.body()),
                "schoolId", Long.toString(schoolA),
                "title", "Homework Pass",
                "category", "privilege",
                "pointCost", "4",
                "stockQty", "2"));
        assertThat(createItem.statusCode()).isEqualTo(302);
        assertThat(location(createItem)).contains("notice=");

        long itemId = jdbc.sql("SELECT id FROM dbo.pbis_store_items WHERE school_id = ? AND title = N'Homework Pass'")
                .param(schoolA).query(Long.class).single();

        // 3. Teacher performs 1-tap award on /pbis/tap -> POST /pbis/award.
        Browser teacher = new Browser("198.51.100.64");
        teacher.signInWithOtp("teacher@pbis-web.test");

        HttpResponse<String> tapPage = teacher.get("/pbis/tap?schoolId=" + schoolA + "&sectionId=" + sectionA);
        assertThat(tapPage.statusCode()).isEqualTo(200);
        assertSecurityHeaders("GET /pbis/tap", tapPage);
        assertPageHygiene("GET /pbis/tap", tapPage.body());
        assertThat(tapPage.body()).contains("Alvarez, Maya").contains("Be Ready");

        HttpResponse<String> awarded = teacher.post("/pbis/award", Map.of(
                "_csrf", extractCsrf(tapPage.body()),
                "schoolId", Long.toString(schoolA),
                "sectionId", Long.toString(sectionA),
                "singleStudentId", Long.toString(studentMaya),
                "expectationId", Long.toString(expId),
                "locationCode", "classroom",
                "note", "Led peer review"));
        assertThat(awarded.statusCode()).isEqualTo(302);
        assertThat(URLDecoder.decode(location(awarded), StandardCharsets.UTF_8))
                .contains("notice=")
                .contains("+5");

        // 4. Teacher redeems Homework Pass (cost 4) for Maya on /pbis/store.
        HttpResponse<String> storePage = teacher.get("/pbis/store?schoolId=" + schoolA + "&studentId=" + studentMaya);
        assertThat(storePage.statusCode()).isEqualTo(200);
        assertSecurityHeaders("GET /pbis/store (teacher)", storePage);
        assertPageHygiene("GET /pbis/store (teacher)", storePage.body());
        assertThat(storePage.body()).contains("Homework Pass");

        HttpResponse<String> redeemed = teacher.post("/pbis/store/redeem", Map.of(
                "_csrf", extractCsrf(storePage.body()),
                "schoolId", Long.toString(schoolA),
                "studentId", Long.toString(studentMaya),
                "storeItemId", Long.toString(itemId),
                "note", "Redeemed in class"));
        assertThat(redeemed.statusCode()).isEqualTo(302);
        assertThat(URLDecoder.decode(location(redeemed), StandardCharsets.UTF_8))
                .contains("notice=")
                .contains("Remaining balance: 1 pts");

        // 5. Teacher records CICO daily point sheet for Maya on /pbis/cico/{studentId}/checkin.
        HttpResponse<String> cicoPage = teacher.get(
                "/pbis/cico?schoolId=" + schoolA + "&studentId=" + studentMaya + "&date=2026-10-15");
        assertThat(cicoPage.statusCode()).isEqualTo(200);
        assertSecurityHeaders("GET /pbis/cico", cicoPage);
        assertPageHygiene("GET /pbis/cico", cicoPage.body());

        HttpResponse<String> cicoSaved = teacher.post("/pbis/cico/" + studentMaya + "/checkin", Map.ofEntries(
                Map.entry("_csrf", extractCsrf(cicoPage.body())),
                Map.entry("schoolId", Long.toString(schoolA)),
                Map.entry("checkinDate", "2026-10-15"),
                Map.entry("mtssPlanId", Long.toString(cicoPlanId)),
                Map.entry("dailyGoalPct", "80.00"),
                Map.entry("action", "afternoon"),
                Map.entry("periodLabel[0]", "Period 1"),
                Map.entry("periodEarned[0]", "2"),
                Map.entry("periodPossible[0]", "2"),
                Map.entry("periodLabel[1]", "Period 2"),
                Map.entry("periodEarned[1]", "2"),
                Map.entry("periodPossible[1]", "2"),
                Map.entry("periodLabel[2]", "Period 3"),
                Map.entry("periodEarned[2]", "1"),
                Map.entry("periodPossible[2]", "2")));
        assertThat(cicoSaved.statusCode()).isEqualTo(302);
        assertThat(URLDecoder.decode(location(cicoSaved), StandardCharsets.UTF_8))
                .contains("notice=")
                .contains("83.33%")
                .contains("Goal met");

        // 6. Admin views PBIS Overview (/pbis) and Equity Dashboard (/pbis/equity).
        HttpResponse<String> overviewPage = admin.get("/pbis?schoolId=" + schoolA);
        assertThat(overviewPage.statusCode()).isEqualTo(200);
        assertSecurityHeaders("GET /pbis", overviewPage);
        assertPageHygiene("GET /pbis", overviewPage.body());

        HttpResponse<String> equityPage = admin.get("/pbis/equity?schoolId=" + schoolA);
        assertThat(equityPage.statusCode()).isEqualTo(200);
        assertSecurityHeaders("GET /pbis/equity", equityPage);
        assertPageHygiene("GET /pbis/equity", equityPage.body());
        assertThat(equityPage.body()).contains("Hispanic/Latino").contains("White");

        // 7. FERPA access log captured PBIS web requests.
        Awaitility.await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> {
            int logged = jdbc.sql("""
                    SELECT COUNT(*)
                    FROM dbo.access_log_entries
                    WHERE action LIKE N'pbis%'
                    """).query(Integer.class).single();
            assertThat(logged).isGreaterThanOrEqualTo(6);
        });
    }

    // ---- Assertions & Helpers ------------------------------------------------------------------------------

    private static void assertSecurityHeaders(String label, HttpResponse<String> response) {
        assertThat(response.headers().firstValue("Cache-Control"))
                .as(label + " Cache-Control")
                .hasValueSatisfying(v -> assertThat(v).contains("private, no-store"));
        assertThat(response.headers().allValues("Vary"))
                .as(label + " Vary: Cookie")
                .anyMatch(v -> v.toLowerCase(Locale.ROOT).contains("cookie"));
        String csp = response.headers().firstValue("Content-Security-Policy").orElse("");
        assertThat(csp)
                .as(label + " strict CSP")
                .contains("default-src 'self'")
                .contains("script-src 'self' 'nonce-")
                .contains("object-src 'none'")
                .contains("frame-ancestors 'none'")
                .doesNotContain("unsafe-inline")
                .doesNotContain("unsafe-eval");
        assertThat(response.headers().firstValue("X-Content-Type-Options")).contains("nosniff");
    }

    private static void assertPageHygiene(String label, String html) {
        assertThat(html.stripLeading()).as(label + " DOCTYPE").startsWith("<!DOCTYPE html>");

        Matcher titleMatcher = Pattern.compile("<title>(.*?)</title>", Pattern.DOTALL).matcher(html);
        assertThat(titleMatcher.find()).as(label + " <title>").isTrue();
        String title = titleMatcher.group(1);
        for (String namePart : List.of("Maya", "Alvarez", "Liam", "Brooks")) {
            assertThat(title).as(label + " <title> omits student name '%s'", namePart).doesNotContain(namePart);
        }

        assertThat(Pattern.compile("<h1[\\s>]").matcher(html).results().count())
                .as(label + " single <h1>")
                .isEqualTo(1);
        assertThat(html).as(label + " zero inline style=").doesNotContainPattern("(?i)\\sstyle\\s*=");
        assertThat(html).as(label + " zero inline event handlers").doesNotContainPattern("(?i)\\son[a-z]+\\s*=");
        assertThat(html).as(label + " zero inline <svg>").doesNotContainPattern("(?i)<svg[\\s>]");
        assertThat(html).as(label + " zero teal tokens")
                .doesNotContain("#007278")
                .doesNotContain("#077568")
                .doesNotContain("--ui-teal");

        String lower = html.toLowerCase(Locale.ROOT);
        for (String banned : BANNED_WORDS) {
            assertThat(lower)
                    .as(label + " must not contain banned word '%s'", banned)
                    .doesNotContain(banned.toLowerCase(Locale.ROOT));
        }
    }

    private static String location(HttpResponse<String> response) {
        return response.headers().firstValue("Location").orElseThrow();
    }

    private static String extractCsrf(String html) {
        Matcher m = Pattern.compile("name=\"_csrf\"[^>]*value=\"([^\"]+)\"").matcher(html);
        assertThat(m.find()).as("CSRF hidden input in HTML").isTrue();
        return m.group(1);
    }

    private static long userWithRole(String email, String displayName, String roleKey, Long schoolId) {
        long uid = insert("INSERT INTO dbo.users (email, display_name, status) VALUES (N'"
                + email + "', N'" + displayName + "', N'active')");
        jdbc.sql("""
                INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id, active)
                SELECT ?, r.id, ?, 1 FROM dbo.roles AS r WHERE r.role_key COLLATE DATABASE_DEFAULT = ?
                """).params(uid, schoolId, roleKey).update();
        if (schoolId != null) {
            jdbc.sql("INSERT INTO dbo.user_school_scopes (user_id, school_id) VALUES (?, ?)")
                    .params(uid, schoolId).update();
        }
        return uid;
    }

    private static long enrollStudent(
            long schoolId, String sisId, String first, String last, String grade, String gender, String stateJson) {
        long sid = insert(
                "INSERT INTO dbo.students (school_id, sis_id, first_name, last_name, birth_date, gender, grade_level, status, state_fields_json) "
                        + "VALUES (" + schoolId + ", N'" + sisId + "', N'" + first + "', N'" + last
                        + "', '2011-03-14', N'" + gender + "', N'" + grade + "', N'active', N'"
                        + stateJson.replace("'", "''") + "')");
        jdbc.sql("""
                INSERT INTO dbo.enrollments (student_id, school_id, school_year_id, grade_level, start_date, is_primary, enrollment_role, fte, status)
                VALUES (?, ?, ?, ?, '2026-08-25', 1, N'home', 1.00, N'active')
                """).params(sid, schoolId, schoolYearId, grade).update();
        return sid;
    }

    private static long insert(String sql) {
        return jdbc.sql("SET NOCOUNT ON; " + sql + "; SELECT CAST(SCOPE_IDENTITY() AS BIGINT);")
                .query(Long.class)
                .single();
    }

    private static TenantDescriptor district() {
        return new TenantDescriptor(
                SLUG, "Maple Ridge District", Set.of(HOST),
                SharedSqlServer.jdbcUrl(db), null,
                SharedSqlServer.username(), SharedSqlServer.password(),
                null, null, TenantDescriptor.STATUS_ACTIVE);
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
            HttpResponse<String> requested = post("/sign-in/email",
                    Map.of("_csrf", extractCsrf(page.body()), "email", email));
            assertThat(requested.statusCode()).isEqualTo(200);
            String code = OTP_CODES.get(email.toLowerCase(Locale.ROOT));
            assertThat(code).isNotBlank();
            HttpResponse<String> verified = post("/sign-in/email/verify",
                    Map.of("_csrf", extractCsrf(requested.body()), "email", email, "code", code));
            assertThat(verified.statusCode()).isEqualTo(302);
        }

        HttpResponse<String> get(String path) throws Exception {
            return getWithAccept(path, "text/html");
        }

        HttpResponse<String> getWithAccept(String path, String accept) throws Exception {
            HttpRequest.Builder req = HttpRequest.newBuilder(resolveTarget(path))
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
            HttpRequest.Builder req = HttpRequest.newBuilder(resolveTarget(path))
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

        private URI resolveTarget(String path) {
            if (path.startsWith("http://") || path.startsWith("https://")) {
                URI parsed = URI.create(path);
                String rawPath = parsed.getRawPath() == null ? "/" : parsed.getRawPath();
                String rawQuery = parsed.getRawQuery();
                return URI.create("http://127.0.0.1:" + port + rawPath + (rawQuery != null ? "?" + rawQuery : ""));
            }
            return URI.create("http://127.0.0.1:" + port + path);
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

    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration(excludeName = "org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration")
    @Import({
        HydrogenSecurityConfig.class,
        HydrogenSessionConfig.class,
        SignInController.class,
        EnrollmentDomainConfig.class,
        StudentScopeService.class,
        PbisDomainConfig.class,
        PbisController.class,
        PbisCicoController.class,
        PrivacyBlurController.class,
        PrivacyBlurFilter.class,
        AccessLogWebConfig.class,
        AccessLogRepository.class
    })
    static class TestApp {

        @Bean(destroyMethod = "close")
        TenantPoolManager tenantPoolManager() {
            testPools = new TenantPoolManager(10, 4);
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
