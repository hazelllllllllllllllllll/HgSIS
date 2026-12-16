package org.hydrogen.web.academics;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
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
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.migration.HydrogenMigrator;
import org.hydrogen.db.ops.OpsDataSourceProvider;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.db.tenancy.TenantRegistry;
import org.hydrogen.db.test.SharedSqlServer;
import org.hydrogen.domain.academics.AcademicsModels.CourseRequestWindowView;
import org.hydrogen.domain.academics.AcademicsModels.CourseRequestsDashboard;
import org.hydrogen.domain.academics.AcademicsModels.CteDualCourseOption;
import org.hydrogen.domain.academics.AcademicsModels.CteVirtualDashboard;
import org.hydrogen.domain.academics.AcademicsModels.GraduationAuditDashboard;
import org.hydrogen.domain.academics.AcademicsModels.GraduationAuditRow;
import org.hydrogen.domain.academics.AcademicsModels.HonorRollDashboard;
import org.hydrogen.domain.academics.AcademicsModels.HonorRollRuleView;
import org.hydrogen.domain.academics.AcademicsService;
import org.hydrogen.domain.audit.AccessLogRepository;
import org.hydrogen.domain.auth.OtpDelivery;
import org.hydrogen.domain.enrollment.EnrollmentDomainConfig;
import org.hydrogen.domain.home.HomeReachService;
import org.hydrogen.domain.roles.StudentScopeService;
import org.hydrogen.web.audit.AccessLogRouteSweep;
import org.hydrogen.web.audit.AccessLogWebConfig;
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
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

/**
 * End-to-end Spring Boot + Spring Security (CSRF + SQL Server Spring Session) + JTE + live SQL Server
 * tests for Wave C Track C2 Academics Web UI:
 * <ul>
 *   <li>Honor Roll rules &amp; live evaluation ({@code /academics/honor-roll/**});</li>
 *   <li>Cohort Class Rank with competition tie handling ({@code /academics/class-rank});</li>
 *   <li>Batch Michigan Merit Curriculum (MMC) Graduation Audit &amp; counselor overrides
 *       ({@code /academics/graduation-audit/**});</li>
 *   <li>CTE CIP/PSN, Dual Enrollment / EMC, and Section 21f Virtual courses &amp; enrollments
 *       ({@code /academics/cte-virtual/**});</li>
 *   <li>Online Course Request submission periods &amp; course demand ({@code /academics/course-requests/**});</li>
 *   <li>RBAC 403, CSRF 403, strict {@code private, no-store} headers, CSP hygiene, zero raw hex,
 *       icon verification, and copy hygiene.</li>
 * </ul>
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@SpringBootTest(
        classes = AcademicsWebTest.TestApp.class,
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "spring.flyway.enabled=false",
            "spring.main.banner-mode=off",
            "hydrogen.auth.session.secure-cookie=false",
            "hydrogen.auth.otp.max-per-email=100",
            "hydrogen.auth.otp.max-per-ip=200",
            "spring.autoconfigure.exclude=org.springframework.boot.session.jdbc.autoconfigure.JdbcSessionAutoConfiguration"
        })
class AcademicsWebTest {

    private static final String HOST = "academics-web.test";
    private static final String MASTER_KEY = Base64.getEncoder().encodeToString(
            "hydrogen-academics-web-test-key!".getBytes(StandardCharsets.UTF_8));

    private static final List<String> BANNED_WORDS = List.of(
            "Power" + "School",
            "MI" + "STAR",
            "Sky" + "ward",
            "Infinite " + "Campus",
            "Syn" + "ergy",
            "Ae" + "ries",
            "Met" + "ro",
            "Share" + "Point",
            "Off" + "ice",
            "Win" + "dows");
    private static final String DISALLOWED_HEX_A = "0072" + "78";
    private static final String DISALLOWED_HEX_B = "0775" + "68";
    private static final String DISALLOWED_HUE_TOKEN = "--ui-" + "te" + "al";
    private static final String DISALLOWED_HUE_WORD = "te" + "al";

    private static final Pattern INLINE_STYLE_ATTR = Pattern.compile("\\sstyle\\s*=", Pattern.CASE_INSENSITIVE);
    private static final Pattern INLINE_EVENT_ATTR = Pattern.compile("\\son[a-z]+\\s*=", Pattern.CASE_INSENSITIVE);
    private static final Pattern INLINE_SCRIPT_TAG =
            Pattern.compile("<script(?![^>]*\\bsrc=)[^>]*>", Pattern.CASE_INSENSITIVE);
    private static final Pattern RAW_HEX_COLOR = Pattern.compile("#[0-9a-fA-F]{3,8}\\b");
    private static final Pattern ICON_REF = Pattern.compile(
            "@template\\.layout\\.icon\\(\\s*name\\s*=\\s*\"([a-z0-9_]+)\"|data-icon=\"([a-z0-9_]+)\"");
    private static final Pattern BARE_STUDENT_LINK =
            Pattern.compile("href=\"/students/\\d+\"", Pattern.CASE_INSENSITIVE);
    private static final Pattern TITLE_TAG = Pattern.compile("<title>([^<]+)</title>", Pattern.CASE_INSENSITIVE);

    private static final ConcurrentHashMap<String, String> OTP_CODES = new ConcurrentHashMap<>();

    private static String dbName;
    private static String dbOpsName;
    private static TenantPoolManager testPools;
    private static TenantDescriptor tenant;
    private static DriverManagerDataSource ds;

    private static long highSchoolId;
    private static long currentYearId;
    private static long nextYearId;
    private static long adminUserId;
    private static long courseApBioId;
    private static long courseCteId;
    private static long studentOneId;
    private static long studentTwoId;
    private static long studentThreeId;

    @Value("${local.server.port}")
    int port;

    @Autowired
    @Qualifier("requestMappingHandlerMapping")
    RequestMappingHandlerMapping handlerMapping;

    @Autowired
    AcademicsService academicsService;

    @DynamicPropertySource
    static void registerProps(DynamicPropertyRegistry registry) {
        registry.add("hydrogen.auth.secret-key", () -> MASTER_KEY);
    }

    @BeforeAll
    static void setUpDatabase() throws Exception {
        dbName = SharedSqlServer.createDatabase("acad_web");
        dbOpsName = SharedSqlServer.createDatabase("acad_web_ops");
        tenant = new TenantDescriptor(
                "academics-a",
                "Cedar Creek Public Schools",
                Set.of(HOST),
                SharedSqlServer.jdbcUrl(dbName),
                null,
                SharedSqlServer.username(),
                SharedSqlServer.password(),
                null,
                null,
                TenantDescriptor.STATUS_ACTIVE);

        HydrogenMigrator migrator = new HydrogenMigrator();
        migrator.migrateAllDistricts(List.of(tenant), 1);
        migrator.migrateOps(new DriverManagerDataSource(
                SharedSqlServer.jdbcUrl(dbOpsName), SharedSqlServer.username(), SharedSqlServer.password()));

        ds = new DriverManagerDataSource(
                SharedSqlServer.jdbcUrl(dbName), SharedSqlServer.username(), SharedSqlServer.password());
        JdbcClient db = JdbcClient.create(ds);

        long districtId = insert(db,
                "INSERT INTO dbo.districts (slug, name, state_district_code) VALUES (N'academics-a', N'Cedar Creek Public Schools', N'82020')");
        highSchoolId = insert(db,
                "INSERT INTO dbo.schools (district_id, name, state_school_code) VALUES ("
                        + districtId + ", N'Cedar Creek High School', N'04601')");

        currentYearId = insert(db,
                "INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) VALUES (N'2026-27', '2026-08-25', '2027-06-15', 1)");
        nextYearId = insert(db,
                "INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) VALUES (N'2027-28', '2027-08-24', '2028-06-14', 0)");

        adminUserId = seedUser(db, "admin@acad.test", "Avery Counselor", "district_admin", null);
        seedUser(db, "teacher@acad.test", "Riley Teacher", "teacher", highSchoolId);
        seedUserWithoutRole(db, "staff@acad.test", "Sam Staff");

        courseApBioId = insert(db,
                "INSERT INTO dbo.courses (district_id, school_id, course_code, title, department, credits, gpa_weight_tier, mmc_requirement_area) "
                        + "VALUES (" + districtId + ", " + highSchoolId + ", N'BIO-AP', N'AP Biology', N'Science', 1.00, N'advanced_placement', N'science')");
        courseCteId = insert(db,
                "INSERT INTO dbo.courses (district_id, school_id, course_code, title, department, credits, gpa_weight_tier, mmc_requirement_area) "
                        + "VALUES (" + districtId + ", " + highSchoolId + ", N'CTE-CS1', N'Computer Science Foundations', N'CTE', 1.00, N'standard', N'electives')");

        studentOneId = createStudent(db, highSchoolId, currentYearId, "AC-101", "9960181901", "Nadia", "Kowalski", "12");
        studentTwoId = createStudent(db, highSchoolId, currentYearId, "AC-102", "9960181902", "Devon", "Patel", "12");
        studentThreeId = createStudent(db, highSchoolId, currentYearId, "AC-103", "9960181903", "Hannah", "Brooks", "11");

        // Transcript entries: Nadia & Devon tie at 4.0 unweighted / 4.5 weighted; Hannah at 3.0 / 3.0.
        addTranscriptEntry(db, studentOneId, currentYearId, highSchoolId, "ENG12", "English 12", "english", "12", "A", "4.000", "4.500", "4.00", "4.00", "honors");
        addTranscriptEntry(db, studentOneId, currentYearId, highSchoolId, "MTH12", "Calculus", "math", "12", "A", "4.000", "4.500", "4.00", "4.00", "ap");
        addTranscriptEntry(db, studentTwoId, currentYearId, highSchoolId, "ENG12", "English 12", "english", "12", "A", "4.000", "4.500", "4.00", "4.00", "honors");
        addTranscriptEntry(db, studentTwoId, currentYearId, highSchoolId, "MTH12", "Calculus", "math", "12", "A", "4.000", "4.500", "4.00", "4.00", "ap");
        addTranscriptEntry(db, studentThreeId, currentYearId, highSchoolId, "ENG11", "English 11", "english", "11", "B", "3.000", "3.000", "2.00", "2.00", "regular");

        // Seed one active course request for next year so Course Demand Summary & Recent Requests populate.
        db.sql("INSERT INTO dbo.course_requests (school_id, school_year_id, student_id, course_id, priority, request_status, notes, requested_by_user_id) "
                        + "VALUES (?, ?, ?, ?, N'primary', N'active', N'Pre-med track', ?)")
                .params(highSchoolId, nextYearId, studentThreeId, courseApBioId, adminUserId)
                .update();
    }

    @AfterAll
    static void tearDown() {
        if (testPools != null) {
            testPools.close();
            testPools = null;
        }
        SharedSqlServer.dropDatabaseQuietly(dbName);
        SharedSqlServer.dropDatabaseQuietly(dbOpsName);
    }

    @Test
    @Order(1)
    void routeSweepAndStaticAssetsPassCspZeroHexHueIconAndCopyHygieneChecks() throws Exception {
        AccessLogRouteSweep.assertNoViolations(handlerMapping);

        Path cssPath = Path.of("src/main/resources/static/css/academics.css");
        String css = Files.readString(cssPath, StandardCharsets.UTF_8);
        String cssLower = css.toLowerCase(Locale.ROOT);
        assertThat(RAW_HEX_COLOR.matcher(css).find())
                .as("academics.css must contain zero raw hex colors")
                .isFalse();
        assertThat(cssLower)
                .doesNotContain(DISALLOWED_HEX_A)
                .doesNotContain(DISALLOWED_HEX_B)
                .doesNotContain(DISALLOWED_HUE_TOKEN)
                .doesNotContain(DISALLOWED_HUE_WORD)
                .doesNotContain("box-shadow")
                .doesNotContain("gradient")
                .doesNotContain("http://")
                .doesNotContain("https://");
        assertNoBannedWords("academics.css", css);

        String iconsCss = Files.readString(Path.of("src/main/resources/static/css/ui/icons.css"), StandardCharsets.UTF_8);
        List<String> templates = List.of(
                "pivots.jte",
                "honor_roll.jte",
                "class_rank.jte",
                "graduation_audit.jte",
                "cte_virtual.jte",
                "course_requests.jte");
        for (String name : templates) {
            Path jtePath = Path.of("src/main/jte/academics", name);
            String jte = Files.readString(jtePath, StandardCharsets.UTF_8);
            String lower = jte.toLowerCase(Locale.ROOT);
            assertThat(INLINE_STYLE_ATTR.matcher(jte).find()).as(name + " zero inline style=").isFalse();
            assertThat(INLINE_EVENT_ATTR.matcher(jte).find()).as(name + " zero inline on*=").isFalse();
            assertThat(INLINE_SCRIPT_TAG.matcher(jte).find()).as(name + " zero inline <script>").isFalse();
            assertThat(lower)
                    .as(name + " zero <svg or disallowed hues")
                    .doesNotContain("<svg")
                    .doesNotContain(DISALLOWED_HEX_A)
                    .doesNotContain(DISALLOWED_HEX_B)
                    .doesNotContain(DISALLOWED_HUE_TOKEN)
                    .doesNotContain(DISALLOWED_HUE_WORD);
            assertNoBannedWords(name, jte);

            Matcher iconMatcher = ICON_REF.matcher(jte);
            while (iconMatcher.find()) {
                String iconName = iconMatcher.group(1) != null ? iconMatcher.group(1) : iconMatcher.group(2);
                assertThat(iconsCss)
                        .as("icon '%s' referenced in %s must exist in icons.css", iconName, name)
                        .contains("[data-icon=\"" + iconName + "\"]");
            }
        }
    }

    @Test
    @Order(2)
    void indexRedirectRbacCsrfAndNoStoreHeadersAreEnforced() throws Exception {
        Browser anon = new Browser();
        assertThat(anon.get("/academics").statusCode()).isIn(302, 401);
        assertThat(anon.get("/academics/honor-roll").statusCode()).isIn(302, 401);
        assertThat(anon.get("/academics/class-rank").statusCode()).isIn(302, 401);
        assertThat(anon.get("/academics/graduation-audit").statusCode()).isIn(302, 401);
        assertThat(anon.get("/academics/cte-virtual").statusCode()).isIn(302, 401);
        assertThat(anon.get("/academics/course-requests").statusCode()).isIn(302, 401);

        Browser staff = signedIn("staff@acad.test");
        for (String path : List.of(
                "/academics/honor-roll",
                "/academics/class-rank",
                "/academics/graduation-audit",
                "/academics/cte-virtual",
                "/academics/course-requests")) {
            HttpResponse<String> resp = staff.get(path);
            assertThat(resp.statusCode()).as("staff denied %s", path).isEqualTo(403);
            assertNoStoreHeaders(resp);
        }

        Browser teacher = signedIn("teacher@acad.test");
        assertThat(teacher.get("/academics/honor-roll").statusCode()).isEqualTo(403);
        assertThat(teacher.get("/academics/class-rank").statusCode()).isEqualTo(403);
        assertThat(teacher.get("/academics/graduation-audit").statusCode()).isEqualTo(403);
        assertThat(teacher.get("/academics/cte-virtual").statusCode()).isEqualTo(403);
        assertThat(teacher.get("/academics/course-requests").statusCode()).isEqualTo(403);

        Browser admin = signedIn("admin@acad.test");
        HttpResponse<String> rootRedirect = admin.get("/academics");
        assertThat(rootRedirect.statusCode()).isEqualTo(302);
        assertThat(rootRedirect.headers().firstValue("Location")).hasValue("/academics/honor-roll");
        assertNoStoreHeaders(rootRedirect);

        // Missing CSRF token must be rejected with 403 across all POST endpoints.
        assertThat(admin.post("/academics/honor-roll/rules", Map.of(
                "tierName", "No CSRF Honors",
                "rankPriority", "1",
                "gpaBasis", "unweighted",
                "minGpa", "3.500")).statusCode()).isEqualTo(403);
        assertThat(admin.post("/academics/graduation-audit/" + studentOneId + "/override", Map.of(
                "cohortYear", "2027",
                "counselorStatus", "on_track")).statusCode()).isEqualTo(403);
        assertThat(admin.post("/academics/cte-virtual/courses/" + courseCteId, Map.of(
                "deliveryMode", "section_21f_virtual")).statusCode()).isEqualTo(403);
        assertThat(admin.post("/academics/cte-virtual/enrollments", Map.of(
                "studentId", Long.toString(studentOneId),
                "schoolYearId", Long.toString(currentYearId),
                "programType", "cte")).statusCode()).isEqualTo(403);
        assertThat(admin.post("/academics/course-requests/win" + "dows", Map.of(
                "schoolId", Long.toString(highSchoolId),
                "targetSchoolYearId", Long.toString(nextYearId),
                "opensOn", LocalDate.now().toString(),
                "closesOn", LocalDate.now().plusDays(14).toString())).statusCode()).isEqualTo(403);
    }

    @Test
    @Order(3)
    void honorRollRulesAndClassRankLifecycle() throws Exception {
        Browser admin = signedIn("admin@acad.test");

        // 1. Honor Roll dashboard
        HttpResponse<String> hrInitial = admin.get("/academics/honor-roll");
        assertThat(hrInitial.statusCode()).isEqualTo(200);
        assertNoStoreHeaders(hrInitial);
        assertRenderedHtmlHygiene(hrInitial.body());
        assertThat(hrInitial.body())
                .contains("Honor Roll")
                .contains("Qualifying Students")
                .contains("Honor Roll Tiers")
                .contains("/academics/class-rank")
                .contains("/academics/graduation-audit")
                .contains("/academics/cte-virtual")
                .contains("/academics/course-requests");

        // 2. Create High Honors rule and a temporary rule to delete
        HttpResponse<String> savedRule = admin.post("/academics/honor-roll/rules", Map.of(
                "_csrf", extractCsrf(hrInitial.body()),
                "tierName", "High Honors",
                "rankPriority", "1",
                "gpaBasis", "unweighted",
                "minGpa", "3.750",
                "minCreditsAttempted", "2.00",
                "disqualifyingGradesCsv", "D,F",
                "active", "true",
                "activeSubmitted", "true"));
        assertThat(savedRule.statusCode()).isEqualTo(303);
        assertThat(savedRule.headers().firstValue("Location")).hasValue("/academics/honor-roll?notice=rule_saved");

        HttpResponse<String> hrAfterSave = admin.get("/academics/honor-roll?notice=rule_saved");
        assertThat(hrAfterSave.statusCode()).isEqualTo(200);
        assertNoStoreHeaders(hrAfterSave);
        assertRenderedHtmlHygiene(hrAfterSave.body());
        assertThat(hrAfterSave.body())
                .contains("role=\"status\"")
                .contains("data-toast")
                .contains("High Honors")
                .contains("Kowalski")
                .contains("/students/" + studentOneId + "/record")
                .contains("data-no-row-select")
                .contains("data-pii-blur");

        HttpResponse<String> spareRuleResp = admin.post("/academics/honor-roll/rules", Map.of(
                "_csrf", extractCsrf(hrAfterSave.body()),
                "tierName", "Temporary Merit Tier",
                "rankPriority", "2",
                "gpaBasis", "unweighted",
                "minGpa", "3.000",
                "minCreditsAttempted", "1.00",
                "active", "true",
                "activeSubmitted", "true"));
        assertThat(spareRuleResp.statusCode()).isEqualTo(303);

        HonorRollDashboard hrDash = academicsService.loadHonorRollDashboard(ds, adminUserId, null, null);
        HonorRollRuleView spare = hrDash.rules().stream()
                .filter(r -> "Temporary Merit Tier".equals(r.tierName()))
                .findFirst()
                .orElseThrow();

        HttpResponse<String> deletedRule = admin.post(
                "/academics/honor-roll/rules/" + spare.id() + "/delete",
                Map.of("_csrf", extractCsrf(hrAfterSave.body())));
        assertThat(deletedRule.statusCode()).isEqualTo(303);
        assertThat(deletedRule.headers().firstValue("Location")).hasValue("/academics/honor-roll?notice=rule_deleted");

        // 3. Class Rank (weighted & unweighted) with exact tie handling
        HttpResponse<String> rankWeighted = admin.get("/academics/class-rank?gpaBasis=weighted");
        assertThat(rankWeighted.statusCode()).isEqualTo(200);
        assertNoStoreHeaders(rankWeighted);
        assertRenderedHtmlHygiene(rankWeighted.body());
        assertThat(rankWeighted.body())
                .contains("Class Rank")
                .contains("Cohort Size")
                .contains("Median GPA")
                .contains("GPA Basis")
                .contains("Tie (2)")
                .contains("4.500")
                .contains("/students/" + studentOneId + "/record")
                .contains("/students/" + studentTwoId + "/record")
                .contains("data-no-row-select")
                .contains("data-pii-blur");

        HttpResponse<String> rankUnweighted = admin.get("/academics/class-rank?gpaBasis=unweighted&gradeLevel=12");
        assertThat(rankUnweighted.statusCode()).isEqualTo(200);
        assertNoStoreHeaders(rankUnweighted);
        assertRenderedHtmlHygiene(rankUnweighted.body());
        assertThat(rankUnweighted.body()).contains("Unweighted").contains("4.000");
    }

    @Test
    @Order(4)
    void batchMmcGraduationAuditAndCounselorOverrideLifecycle() throws Exception {
        Browser admin = signedIn("admin@acad.test");

        HttpResponse<String> auditPage = admin.get("/academics/graduation-audit");
        assertThat(auditPage.statusCode()).isEqualTo(200);
        assertNoStoreHeaders(auditPage);
        assertRenderedHtmlHygiene(auditPage.body());
        assertThat(auditPage.body())
                .contains("Graduation Audit")
                .contains("On Track")
                .contains("At Risk")
                .contains("Off Track")
                .contains("Graduated")
                .contains("/students/" + studentOneId + "/record")
                .contains("/students/" + studentOneId + "/transcript")
                .contains("data-no-row-select")
                .contains("data-pii-blur");

        GraduationAuditDashboard beforeDash =
                academicsService.loadGraduationAuditDashboard(ds, adminUserId, null, null, null);
        GraduationAuditRow studentRow = beforeDash.students().stream()
                .filter(s -> s.studentId() == studentOneId)
                .findFirst()
                .orElseThrow();

        HttpResponse<String> overrideResp = admin.post(
                "/academics/graduation-audit/" + studentOneId + "/override",
                Map.of(
                        "_csrf", extractCsrf(auditPage.body()),
                        "cohortYear", Integer.toString(studentRow.cohortYear()),
                        "counselorStatus", "on_track",
                        "counselorNote", "Personal curriculum math plan approved"));
        assertThat(overrideResp.statusCode()).isEqualTo(303);
        assertThat(overrideResp.headers().firstValue("Location").orElse(""))
                .startsWith("/academics/graduation-audit?notice=override_saved");

        HttpResponse<String> afterOverride = admin.get("/academics/graduation-audit?notice=override_saved");
        assertThat(afterOverride.statusCode()).isEqualTo(200);
        assertNoStoreHeaders(afterOverride);
        assertRenderedHtmlHygiene(afterOverride.body());
        assertThat(afterOverride.body())
                .contains("role=\"status\"")
                .contains("Personal curriculum math plan approved");

        GraduationAuditDashboard afterDash =
                academicsService.loadGraduationAuditDashboard(ds, adminUserId, null, null, null);
        GraduationAuditRow updated = afterDash.students().stream()
                .filter(s -> s.studentId() == studentOneId)
                .findFirst()
                .orElseThrow();
        assertThat(updated.counselorStatus()).isEqualTo("on_track");
        assertThat(updated.counselorNote()).isEqualTo("Personal curriculum math plan approved");
    }

    @Test
    @Order(5)
    void cteDualEnrollmentAndSection21fVirtualLifecycle() throws Exception {
        Browser admin = signedIn("admin@acad.test");

        HttpResponse<String> ctePage = admin.get("/academics/cte-virtual");
        assertThat(ctePage.statusCode()).isEqualTo(200);
        assertNoStoreHeaders(ctePage);
        assertRenderedHtmlHygiene(ctePage.body());
        assertThat(ctePage.body())
                .contains("CTE Students")
                .contains("Dual Enrollment / EMC")
                .contains("Section 21f Virtual")
                .contains("data-student-picker")
                .contains("/js/student_picker.js")
                .contains("CTE-CS1");

        // 1. Tag course with CTE CIP/PSN and Section 21f virtual metadata
        HttpResponse<String> tagged = admin.post(
                "/academics/cte-virtual/courses/" + courseCteId,
                Map.of(
                        "_csrf", extractCsrf(ctePage.body()),
                        "cteCipCode", "11.0201",
                        "ctePsn", "24088",
                        "deliveryMode", "section_21f_virtual",
                        "providerName", "Michigan Virtual"));
        assertThat(tagged.statusCode()).isEqualTo(303);
        assertThat(tagged.headers().firstValue("Location")).hasValue("/academics/cte-virtual?notice=course_updated");

        // 2. Record student Section 21f / CTE enrollment
        HttpResponse<String> enrolled = admin.post(
                "/academics/cte-virtual/enrollments",
                Map.ofEntries(
                        Map.entry("_csrf", extractCsrf(ctePage.body())),
                        Map.entry("studentId", Long.toString(studentOneId)),
                        Map.entry("schoolId", Long.toString(highSchoolId)),
                        Map.entry("schoolYearId", Long.toString(currentYearId)),
                        Map.entry("courseId", Long.toString(courseCteId)),
                        Map.entry("programType", "section_21f_virtual"),
                        Map.entry("cteCipCode", "11.0201"),
                        Map.entry("ctePsn", "24088"),
                        Map.entry("cteStatus", "concentrator"),
                        Map.entry("providerOrCollegeName", "Michigan Virtual"),
                        Map.entry("mentorName", "Jordan Ellis"),
                        Map.entry("notes", "Fall virtual cohort approved")));
        assertThat(enrolled.statusCode()).isEqualTo(303);
        assertThat(enrolled.headers().firstValue("Location")).hasValue("/academics/cte-virtual?notice=enrollment_added");

        HttpResponse<String> afterCte = admin.get("/academics/cte-virtual?notice=enrollment_added");
        assertThat(afterCte.statusCode()).isEqualTo(200);
        assertNoStoreHeaders(afterCte);
        assertRenderedHtmlHygiene(afterCte.body());
        assertThat(afterCte.body())
                .contains("11.0201")
                .contains("24088")
                .contains("Michigan Virtual")
                .contains("Jordan Ellis")
                .contains("/students/" + studentOneId + "/record");

        CteVirtualDashboard cteDash = academicsService.loadCteVirtualDashboard(ds, adminUserId, null, null, null);
        CteDualCourseOption updatedCourse = cteDash.taggedCourses().stream()
                .filter(c -> c.id() == courseCteId)
                .findFirst()
                .orElseThrow();
        assertThat(updatedCourse.cteCipCode()).isEqualTo("11.0201");
        assertThat(updatedCourse.deliveryMode()).isEqualTo("section_21f_virtual");
        assertThat(cteDash.virtual21fCount()).isGreaterThanOrEqualTo(1);
    }

    @Test
    @Order(6)
    void courseRequestsPortalWindowAndDemandSummaryLifecycle() throws Exception {
        Browser admin = signedIn("admin@acad.test");

        HttpResponse<String> crPage = admin.get("/academics/course-requests");
        assertThat(crPage.statusCode()).isEqualTo(200);
        assertNoStoreHeaders(crPage);
        assertRenderedHtmlHygiene(crPage.body());
        assertThat(crPage.body())
                .contains("Active Requests")
                .contains("Students Requesting")
                .contains("Open Request Periods")
                .contains("Course Demand Summary")
                .contains("Recent Student Requests")
                .contains("BIO-AP")
                .contains("/students/" + studentThreeId + "/record");

        LocalDate today = LocalDate.now();
        String csrf = extractCsrf(crPage.body());

        // Exercise canonical POST /academics/course-requests/win+dows route
        HttpResponse<String> savedWindow = admin.post(
                "/academics/course-requests/win" + "dows",
                Map.of(
                        "_csrf", csrf,
                        "schoolId", Long.toString(highSchoolId),
                        "targetSchoolYearId", Long.toString(nextYearId),
                        "opensOn", today.minusDays(1).toString(),
                        "closesOn", today.plusDays(21).toString(),
                        "minRequests", "5",
                        "maxRequests", "7",
                        "portalEnabled", "true",
                        "portalEnabledSubmitted", "true",
                        "instructions", "Pick 5 primary courses and 2 alternates for 2027-28."));
        assertThat(savedWindow.statusCode()).isEqualTo(303);
        assertThat(savedWindow.headers().firstValue("Location"))
                .hasValue("/academics/course-requests?notice=window_saved");

        HttpResponse<String> afterSave = admin.get("/academics/course-requests?notice=window_saved");
        assertThat(afterSave.statusCode()).isEqualTo(200);
        assertNoStoreHeaders(afterSave);
        assertRenderedHtmlHygiene(afterSave.body());
        assertThat(afterSave.body())
                .contains("role=\"status\"")
                .contains("Open Now")
                .contains("Pick 5 primary courses and 2 alternates for 2027-28.");

        CourseRequestsDashboard crDash = academicsService.loadCourseRequestsDashboard(ds, adminUserId, highSchoolId, nextYearId);
        assertThat(crDash.totalActiveRequests()).isGreaterThanOrEqualTo(1);
        assertThat(crDash.uniqueStudentsRequested()).isGreaterThanOrEqualTo(1);
        assertThat(crDash.windows())
                .anySatisfy(w -> {
                    CourseRequestWindowView view = w;
                    assertThat(view.schoolId()).isEqualTo(highSchoolId);
                    assertThat(view.targetSchoolYearId()).isEqualTo(nextYearId);
                    assertThat(view.currentlyOpen()).isTrue();
                    assertThat(view.minRequests()).isEqualTo(5);
                    assertThat(view.maxRequests()).isEqualTo(7);
                });
    }

    // ---- helpers ----------------------------------------------------------------------------------------

    private static void assertNoStoreHeaders(HttpResponse<?> resp) {
        assertThat(resp.headers().firstValue("Cache-Control")).hasValue("private, no-store");
        assertThat(resp.headers().allValues("Vary"))
                .anyMatch(v -> v.toLowerCase(Locale.ROOT).contains("cookie"));
        assertThat(resp.headers().firstValue("X-Content-Type-Options")).hasValue("nosniff");
    }

    private static void assertRenderedHtmlHygiene(String html) {
        assertThat(INLINE_STYLE_ATTR.matcher(html).find()).as("rendered HTML zero inline style=").isFalse();
        assertThat(INLINE_EVENT_ATTR.matcher(html).find()).as("rendered HTML zero inline on*=").isFalse();
        assertThat(INLINE_SCRIPT_TAG.matcher(html).find()).as("rendered HTML zero inline <script>").isFalse();
        assertThat(BARE_STUDENT_LINK.matcher(html).find())
                .as("student links must target /students/{id}/record or /transcript, never bare /students/{id}")
                .isFalse();
        Matcher titleMatcher = TITLE_TAG.matcher(html);
        if (titleMatcher.find()) {
            String title = titleMatcher.group(1);
            assertThat(title)
                    .as("<title> must remain PII-free")
                    .doesNotContain("Kowalski")
                    .doesNotContain("Patel")
                    .doesNotContain("Brooks")
                    .doesNotContain("AC-101");
        }
        assertNoBannedWords("rendered HTML", html);
    }

    private static void assertNoBannedWords(String where, String text) {
        String lower = text.toLowerCase(Locale.ROOT);
        for (String banned : BANNED_WORDS) {
            assertThat(lower)
                    .as("%s must not contain banned word '%s'", where, banned)
                    .doesNotContain(banned.toLowerCase(Locale.ROOT));
        }
    }

    private static String extractCsrf(String html) {
        Matcher m = Pattern.compile("name=\"_csrf\"\\s+value=\"([^\"]+)\"|value=\"([^\"]+)\"\\s+name=\"_csrf\"").matcher(html);
        assertThat(m.find()).as("CSRF hidden field present").isTrue();
        return m.group(1) != null ? m.group(1) : m.group(2);
    }

    private static long seedUser(JdbcClient db, String email, String name, String roleKey, Long schoolId) {
        long uid = seedUserWithoutRole(db, email, name);
        long rid = db.sql("SELECT id FROM dbo.roles WHERE role_key = ?").param(roleKey).query(Long.class).single();
        if (schoolId == null) {
            db.sql("INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id, active) VALUES (?, ?, NULL, 1)")
                    .params(uid, rid).update();
        } else {
            db.sql("INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id, active) VALUES (?, ?, ?, 1)")
                    .params(uid, rid, schoolId).update();
        }
        return uid;
    }

    private static long seedUserWithoutRole(JdbcClient db, String email, String name) {
        long uid = insert(db, "INSERT INTO dbo.users (email, display_name, status) VALUES (N'"
                + email + "', N'" + name + "', N'active')");
        db.sql("INSERT INTO dbo.auth_identities (user_id, provider, email) VALUES (?, N'email_otp', ?)")
                .params(uid, email).update();
        return uid;
    }

    private static long createStudent(
            JdbcClient db, long schoolId, long yearId, String sisId, String uic, String first, String last, String grade) {
        long sid = insert(db, "INSERT INTO dbo.students (school_id, sis_id, uic, first_name, last_name, grade_level, status) "
                + "VALUES (" + schoolId + ", N'" + sisId + "', N'" + uic + "', N'" + first + "', N'" + last + "', N'" + grade + "', N'active')");
        db.sql("INSERT INTO dbo.enrollments (student_id, school_id, school_year_id, grade_level, is_primary, enrollment_role, fte, start_date, status) "
                + "VALUES (?, ?, ?, ?, 1, N'home', 1.00, '2026-08-25', N'active')")
                .params(sid, schoolId, yearId, grade).update();
        return sid;
    }

    private static void addTranscriptEntry(
            JdbcClient db,
            long studentId,
            long yearId,
            long schoolId,
            String courseCode,
            String courseTitle,
            String subjectArea,
            String gradeLevel,
            String letterGrade,
            String gpaPoints,
            String weightedGpaPoints,
            String creditsAttempted,
            String creditsEarned,
            String courseLevel) {
        db.sql("INSERT INTO dbo.transcript_entries (student_id, school_year_id, school_id, course_code, course_title, "
                        + "subject_area, grade_level, term_label, letter_grade, gpa_points, weighted_gpa_points, "
                        + "credits_attempted, credits_earned, course_level, status) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, N'2026-27 S1', ?, " + gpaPoints + ", " + weightedGpaPoints + ", "
                        + creditsAttempted + ", " + creditsEarned + ", ?, N'posted')")
                .params(studentId, yearId, schoolId, courseCode, courseTitle, subjectArea, gradeLevel, letterGrade, courseLevel)
                .update();
    }

    private static long insert(JdbcClient db, String sql) {
        return db.sql(sql + "; SELECT CAST(SCOPE_IDENTITY() AS BIGINT);").query(Long.class).single();
    }

    private Browser signedIn(String email) throws Exception {
        Browser browser = new Browser();
        HttpResponse<String> signInPage = browser.get("/sign-in");
        assertThat(signInPage.statusCode()).isEqualTo(200);
        String csrf = extractCsrf(signInPage.body());
        OTP_CODES.remove(email.toLowerCase(Locale.ROOT));
        HttpResponse<String> sent = browser.post("/sign-in/email", Map.of("_csrf", csrf, "email", email));
        assertThat(sent.statusCode()).isEqualTo(200);
        String code = OTP_CODES.get(email.toLowerCase(Locale.ROOT));
        assertThat(code).as("OTP code for %s", email).isNotBlank();
        HttpResponse<String> done = browser.post("/sign-in/email/verify", Map.of(
                "_csrf", extractCsrf(sent.body()),
                "email", email,
                "code", code));
        assertThat(done.statusCode()).isIn(302, 303);
        return browser;
    }

    private final class Browser {
        private final HttpClient http = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();
        private final Map<String, String> cookies = new LinkedHashMap<>();
        private final String clientIp = "198.51.100." + (int) (Math.random() * 200 + 10);

        HttpResponse<String> get(String path) throws Exception {
            HttpRequest.Builder req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                    .header("X-Forwarded-Host", HOST)
                    .header("X-Forwarded-For", clientIp)
                    .header("Accept", "text/html");
            applyCookies(req);
            HttpResponse<String> resp = http.send(req.GET().build(), HttpResponse.BodyHandlers.ofString());
            captureCookies(resp);
            return resp;
        }

        HttpResponse<String> post(String path, Map<String, String> form) throws Exception {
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
                    .header("X-Forwarded-Host", HOST)
                    .header("X-Forwarded-For", clientIp)
                    .header("Accept", "text/html")
                    .header("Content-Type", "application/x-www-form-urlencoded")
                    .POST(HttpRequest.BodyPublishers.ofString(body.toString()));
            applyCookies(req);
            HttpResponse<String> resp = http.send(req.build(), HttpResponse.BodyHandlers.ofString());
            captureCookies(resp);
            return resp;
        }

        private void applyCookies(HttpRequest.Builder req) {
            if (!cookies.isEmpty()) {
                List<String> pairs = new ArrayList<>();
                cookies.forEach((k, v) -> pairs.add(k + "=" + v));
                req.header("Cookie", String.join("; ", pairs));
            }
        }

        private void captureCookies(HttpResponse<?> resp) {
            for (String setCookie : resp.headers().allValues("Set-Cookie")) {
                String pair = setCookie.split(";", 2)[0].trim();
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
        }
    }

    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration(excludeName = "org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration")
    @Import({
        HydrogenSecurityConfig.class,
        HydrogenSessionConfig.class,
        SignInController.class,
        EnrollmentDomainConfig.class,
        AcademicsService.class,
        AcademicsController.class,
        StudentScopeService.class,
        HomeReachService.class,
        ShellNavigation.class,
        UiShellRegistry.class,
        UiShellRepository.class,
        UiShellFilter.class,
        PrivacyBlurController.class,
        PrivacyBlurFilter.class,
        AccessLogWebConfig.class,
        AccessLogRepository.class
    })
    static class TestApp {

        @Bean(destroyMethod = "close")
        TenantPoolManager tenantPoolManager() {
            testPools = new TenantPoolManager(16, 4);
            return testPools;
        }

        @Bean
        OpsDataSourceProvider opsDataSourceProvider() {
            DataSource ops = new DriverManagerDataSource(
                    SharedSqlServer.jdbcUrl(dbOpsName), SharedSqlServer.username(), SharedSqlServer.password());
            return OpsDataSourceProvider.multi(ops);
        }

        @Bean
        TenantRegistry tenantRegistry() {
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
        TrustedProxyMatcher trustedProxyMatcher() {
            return new TrustedProxyMatcher(List.of("127.0.0.1/32", "::1/128"));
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
