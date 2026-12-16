package org.hydrogen.web.assessments;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayOutputStream;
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
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.sql.DataSource;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.lock.AppLockService;
import org.hydrogen.db.migration.HydrogenMigrator;
import org.hydrogen.db.ops.OpsDataSourceProvider;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.db.tenancy.TenantRegistry;
import org.hydrogen.db.test.SharedSqlServer;
import org.hydrogen.domain.academics.AcademicsModels;
import org.hydrogen.domain.academics.AcademicsService;
import org.hydrogen.domain.assessments.AssessmentModels;
import org.hydrogen.domain.assessments.AssessmentRepositoryService;
import org.hydrogen.domain.audit.AccessLogRepository;
import org.hydrogen.domain.auth.OtpDelivery;
import org.hydrogen.domain.enrollment.EnrollmentDomainConfig;
import org.hydrogen.domain.home.HomeReach;
import org.hydrogen.domain.home.HomeReach.PermissionScope;
import org.hydrogen.domain.home.HomeReachService;
import org.hydrogen.domain.portals.PortalsDomainConfig;
import org.hydrogen.domain.roles.StudentScopeService;
import org.hydrogen.domain.roles.StudentScopeService.ScopeFilter;
import org.hydrogen.web.audit.AccessLogRouteSweep;
import org.hydrogen.web.audit.AccessLogWebConfig;
import org.hydrogen.web.portals.PortalChromeLoader;
import org.hydrogen.web.portals.PortalController;
import org.hydrogen.web.security.HydrogenSecurityConfig;
import org.hydrogen.web.security.HydrogenSessionConfig;
import org.hydrogen.web.security.SignInController;
import org.hydrogen.web.students.StudentFrame;
import org.hydrogen.web.tenancy.DistrictRoutingFilter;
import org.hydrogen.web.tenancy.TrustedProxyMatcher;
import org.hydrogen.web.ui.PrivacyBlurController;
import org.hydrogen.web.ui.PrivacyBlurFilter;
import org.hydrogen.web.ui.shell.ShellNavigation;
import org.hydrogen.web.ui.shell.UiShellContext;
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
 * tests for Wave C Track C4 Longitudinal Assessments Web UI, Student 360 Assessments Tab, Parent Portal
 * Academics integration (Assessment Trends + Online Course Requests), Shell Navigation, and FERPA Sweep.
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@SpringBootTest(
        classes = AssessmentsWebTest.TestApp.class,
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "spring.flyway.enabled=false",
            "spring.main.banner-mode=off",
            "hydrogen.auth.session.secure-cookie=false",
            "hydrogen.auth.otp.max-per-email=100",
            "hydrogen.auth.otp.max-per-ip=200",
            "spring.autoconfigure.exclude=org.springframework.boot.session.jdbc.autoconfigure.JdbcSessionAutoConfiguration"
        })
class AssessmentsWebTest {

    private static final String HOST = "assessments-web.test";
    private static final String MASTER_KEY = Base64.getEncoder().encodeToString(
            "hydrogen-assessments-web-key!!!!".getBytes(StandardCharsets.UTF_8));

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
    private static final Pattern INLINE_STYLE_ATTR = Pattern.compile("\\sstyle\\s*=", Pattern.CASE_INSENSITIVE);
    private static final Pattern INLINE_EVENT_ATTR = Pattern.compile("\\son[a-z]+\\s*=", Pattern.CASE_INSENSITIVE);
    private static final Pattern INLINE_SCRIPT_TAG =
            Pattern.compile("<script(?![^>]*\\bsrc=)[^>]*>", Pattern.CASE_INSENSITIVE);
    private static final Pattern TD_VISIBLE_INPUT = Pattern.compile(
            "<td[^>]*>(?:(?!</td).)*(<select\\b|<textarea\\b|<input\\b(?![^>]*type\\s*=\\s*\"hidden\"))",
            Pattern.CASE_INSENSITIVE | Pattern.DOTALL);
    private static final Pattern ICON_REF = Pattern.compile(
            "@template\\.layout\\.icon\\(\\s*name\\s*=\\s*\"([a-z0-9_]+)\"|data-icon=\"([a-z0-9_]+)\"");

    private static final ConcurrentHashMap<String, String> OTP_CODES = new ConcurrentHashMap<>();

    private static String dbName;
    private static String dbOpsName;
    private static TenantPoolManager testPools;
    private static TenantDescriptor tenant;
    private static DriverManagerDataSource ds;

    private static long hsSchoolId;
    private static long elemSchoolId;
    private static long hsStudentId;
    private static long elemStudentId;
    private static long courseId1;
    private static long courseId2;

    @Value("${local.server.port}")
    int port;

    @Autowired
    @Qualifier("requestMappingHandlerMapping")
    RequestMappingHandlerMapping handlerMapping;

    @DynamicPropertySource
    static void registerProps(DynamicPropertyRegistry registry) {
        registry.add("hydrogen.auth.secret-key", () -> MASTER_KEY);
    }

    @BeforeAll
    static void setUpDatabase() {
        dbName = SharedSqlServer.createDatabase("assess_web");
        dbOpsName = SharedSqlServer.createDatabase("assess_web_ops");
        tenant = new TenantDescriptor(
                "assess-a",
                "Alder Ridge Public Schools",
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
                "INSERT INTO dbo.districts (slug, name, state_district_code) VALUES (N'assess-a', N'Alder Ridge Public Schools', N'82010')");
        hsSchoolId = insert(db,
                "INSERT INTO dbo.schools (district_id, name, state_school_code) VALUES (" + districtId
                        + ", N'Alder Ridge High School', N'04512')");
        elemSchoolId = insert(db,
                "INSERT INTO dbo.schools (district_id, name, state_school_code) VALUES (" + districtId
                        + ", N'Cedar Creek Elementary', N'04513')");
        long schoolYearId = insert(db,
                "INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) VALUES (N'2026-27', '2026-08-25', '2027-06-15', 1)");

        long counselorUserId = seedUser(db, "counselor@assess.test", "Jordan Counselor", "counselor", hsSchoolId);
        db.sql("INSERT INTO dbo.user_school_scopes (user_id, school_id) VALUES (?, ?), (?, ?)")
                .params(counselorUserId, hsSchoolId, counselorUserId, elemSchoolId)
                .update();
        long counselorRoleId = db.sql("SELECT id FROM dbo.roles WHERE role_key = N'counselor'").query(Long.class).single();
        db.sql("INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id, active) VALUES (?, ?, ?, 1)")
                .params(counselorUserId, counselorRoleId, elemSchoolId)
                .update();
        seedUser(db, "teacher@assess.test", "Morgan Teacher", "teacher", hsSchoolId);
        seedUser(db, "nurse@assess.test", "Nadia Nurse", "school_nurse", null);
        long parentUserId = seedUserWithoutRole(db, "parent@assess.test", "Elena Hernandez");

        long guardianId = insert(db,
                "INSERT INTO dbo.guardians (user_id, first_name, last_name, email, phone_mobile) "
                        + "VALUES (" + parentUserId + ", N'Elena', N'Hernandez', N'parent@assess.test', N'734-555-0142')");

        hsStudentId = createStudent(
                db, hsSchoolId, schoolYearId, "ASM-101", "9940283101", "Maya", "Hernandez", "11",
                LocalDate.of(2010, 3, 14));
        elemStudentId = createStudent(
                db, elemSchoolId, schoolYearId, "ASM-201", "9940283201", "Liam", "Brooks", "02",
                LocalDate.of(2018, 6, 21));

        db.sql("""
                        INSERT INTO dbo.student_counselor_assignments (
                            student_id, school_id, school_year_id, counselor_user_id,
                            is_primary, assignment_reason, effective_from, active, assigned_by_user_id
                        )
                        VALUES (?, ?, ?, ?, 1, N'manual_override', '2026-08-25', 1, ?),
                               (?, ?, ?, ?, 1, N'manual_override', '2026-08-25', 1, ?)
                        """)
                .params(
                        hsStudentId, hsSchoolId, schoolYearId, counselorUserId, counselorUserId,
                        elemStudentId, elemSchoolId, schoolYearId, counselorUserId, counselorUserId)
                .update();

        db.sql("INSERT INTO dbo.student_guardians (student_id, guardian_id, relationship, educational_rights, lives_with) "
                        + "VALUES (?, ?, N'Mother', 1, 1)")
                .params(hsStudentId, guardianId)
                .update();

        courseId1 = insert(db,
                "INSERT INTO dbo.courses (district_id, school_id, course_code, title, department, credits, active) "
                        + "VALUES (" + districtId + ", NULL, N'AP-BIO', N'AP Biology', N'Science', 1.00, 1)");
        courseId2 = insert(db,
                "INSERT INTO dbo.courses (district_id, school_id, course_code, title, department, credits, active) "
                        + "VALUES (" + districtId + ", NULL, N'SPAN3', N'Spanish III', N'World Languages', 1.00, 1)");

        LocalDate today = LocalDate.now();
        db.sql("""
                        INSERT INTO dbo.course_request_windows (
                            school_id, target_school_year_id, opens_on, closes_on,
                            min_requests, max_requests, portal_enabled, instructions, updated_by_user_id
                        )
                        VALUES (?, ?, ?, ?, 6, 8, 1, N'Select preferred courses for next school year.', ?)
                        """)
                .params(hsSchoolId, schoolYearId, today.minusDays(1), today.plusDays(30), counselorUserId)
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
    void routeSweepShellNavigationAndCspHygieneChecksPass() throws Exception {
        AccessLogRouteSweep.assertNoViolations(handlerMapping);
        assertThat(AccessLogRouteSweep.PROTECTED_PREFIXES).contains("/academics", "/assessments");

        ShellNavigation.NavigationView baseline = ShellNavigation.baseline();
        ShellNavigation.NavArea academics = baseline.areas().stream()
                .filter(a -> "academics".equals(a.id()))
                .findFirst()
                .orElseThrow();
        assertThat(academics.features()).extracting(ShellNavigation.NavLink::href)
                .contains(
                        "/assessments",
                        "/academics/honor-roll",
                        "/academics/graduation-audit",
                        "/academics/cte-virtual",
                        "/academics/course-requests")
                .doesNotHaveDuplicates();

        ShellNavigation nav = new ShellNavigation();
        HomeReach teacherReach = new HomeReach(
                10L, false, Set.of(), false, Set.of(hsSchoolId), ScopeFilter.NONE, Map.of(), Map.of(), Map.of());
        ShellNavigation.NavigationView teacherView = nav.forReach(teacherReach, false);
        assertThat(teacherView.allModules().stream().flatMap(m -> m.features().stream()).map(ShellNavigation.NavLink::href))
                .doesNotContain(
                        "/assessments",
                        "/academics/honor-roll",
                        "/academics/graduation-audit",
                        "/academics/cte-virtual",
                        "/academics/course-requests");

        PermissionScope all = new PermissionScope(true, Set.of());
        HomeReach academicsReach = new HomeReach(
                11L, false, Set.of(), false, Set.of(), ScopeFilter.NONE,
                Map.of(), Map.of(), Map.of(
                        AssessmentModels.PERM_ASSESSMENTS_VIEW, all,
                        AcademicsModels.PERM_HONOR_ROLL, all,
                        AcademicsModels.PERM_GRADUATION_AUDIT, all,
                        AcademicsModels.PERM_COURSE_REQUESTS_PORTAL, all));
        ShellNavigation.NavigationView academicsView = nav.forReach(academicsReach, false);
        assertThat(academicsView.allModules().stream().flatMap(m -> m.features().stream()).map(ShellNavigation.NavLink::href))
                .contains(
                        "/assessments",
                        "/academics/honor-roll",
                        "/academics/graduation-audit",
                        "/academics/cte-virtual",
                        "/academics/course-requests");
        assertThat(academicsView.activeAreaId("Assessments")).isEqualTo("academics");
        assertThat(academicsView.activeAreaId("Academics")).isEqualTo("academics");

        assertThat(UiShellContext.moduleHref("Assessments")).isEqualTo("/assessments");
        assertThat(UiShellContext.moduleHref("Honor Roll & Rank")).isEqualTo("/academics/honor-roll");
        assertThat(UiShellContext.moduleHref("Graduation Audit")).isEqualTo("/academics/graduation-audit");
        assertThat(UiShellContext.moduleHref("CTE & Virtual")).isEqualTo("/academics/cte-virtual");
        assertThat(UiShellContext.moduleHref("Course Requests")).isEqualTo("/academics/course-requests");
        assertThat(UiShellContext.areaForPath("/assessments")).isEqualTo("academics");
        assertThat(UiShellContext.areaForPath("/academics/honor-roll")).isEqualTo("academics");
        assertThat(UiShellContext.academicsTitleForPath("/assessments")).isEqualTo("Assessments");
        assertThat(UiShellContext.academicsTitleForPath("/academics/graduation-audit")).isEqualTo("Graduation Audit");

        Path controllerPath = Path.of("src/main/java/org/hydrogen/web/assessments/AssessmentsController.java");
        assertNoBannedWords("AssessmentsController.java", Files.readString(controllerPath, StandardCharsets.UTF_8));

        String iconsCss = Files.readString(Path.of("src/main/resources/static/css/ui/icons.css"), StandardCharsets.UTF_8);
        for (String rel : List.of(
                "assessments/index.jte",
                "assessments/student_tab.jte",
                "students/frame.jte",
                "portals/academics.jte")) {
            Path jtePath = Path.of("src/main/jte", rel);
            String jte = Files.readString(jtePath, StandardCharsets.UTF_8);
            assertThat(INLINE_STYLE_ATTR.matcher(jte).find()).as(rel + " zero inline style=").isFalse();
            assertThat(INLINE_EVENT_ATTR.matcher(jte).find()).as(rel + " zero inline on*=").isFalse();
            assertThat(INLINE_SCRIPT_TAG.matcher(jte).find()).as(rel + " zero inline <script>").isFalse();
            if (!"portals/academics.jte".equals(rel)) {
                assertThat(TD_VISIBLE_INPUT.matcher(jte).find()).as(rel + " zero visible inputs in <td>").isFalse();
            }
            assertThat(jte.toLowerCase(Locale.ROOT)).as(rel + " zero <svg").doesNotContain("<svg");
            assertNoBannedWords(rel, jte);

            Matcher iconMatcher = ICON_REF.matcher(jte);
            while (iconMatcher.find()) {
                String iconName = iconMatcher.group(1) != null ? iconMatcher.group(1) : iconMatcher.group(2);
                assertThat(iconsCss)
                        .as("icon '%s' referenced in %s must exist in icons.css", iconName, rel)
                        .contains("[data-icon=\"" + iconName + "\"]");
            }
        }
    }

    @Test
    @Order(2)
    void rbacCsrfAndNoStoreHeadersAreEnforced() throws Exception {
        Browser anon = new Browser();
        assertThat(anon.get("/assessments").statusCode()).isIn(302, 401);
        assertThat(anon.get("/students/" + hsStudentId + "/assessments").statusCode()).isIn(302, 401);

        // School nurse lacks assessments.view -> 403 on GET routes
        Browser nurse = signedIn("nurse@assess.test");
        for (String route : List.of("/assessments", "/students/" + hsStudentId + "/assessments")) {
            HttpResponse<String> denied = nurse.get(route);
            assertThat(denied.statusCode()).as(route).isEqualTo(403);
            assertNoStoreHeaders(denied);
        }

        // Teacher has assessments.view (200 on GET) but lacks assessments.manage -> 403 on POST mutations
        Browser teacher = signedIn("teacher@assess.test");
        HttpResponse<String> teacherView = teacher.get("/assessments");
        assertThat(teacherView.statusCode()).isEqualTo(200);
        assertNoStoreHeaders(teacherView);
        String teacherCsrf = extractCsrf(teacherView.body());

        HttpResponse<String> teacherPostEntry = teacher.post("/assessments/entry", Map.of(
                "_csrf", teacherCsrf,
                "studentId", Long.toString(hsStudentId),
                "assessmentFamily", "psat_sat",
                "subjectArea", "Mathematics",
                "administrationWindow", "fall",
                "administeredOn", "2026-10-14",
                "proficiencyLevel", "proficient"));
        assertThat(teacherPostEntry.statusCode()).isEqualTo(403);
        assertNoStoreHeaders(teacherPostEntry);

        // Missing CSRF token -> 403 for authorized counselor and parent
        Browser counselor = signedIn("counselor@assess.test");
        assertThat(counselor.post("/assessments/entry", Map.of(
                "studentId", Long.toString(hsStudentId),
                "assessmentFamily", "psat_sat",
                "subjectArea", "Mathematics",
                "administrationWindow", "fall",
                "administeredOn", "2026-10-14",
                "proficiencyLevel", "proficient")).statusCode()).isEqualTo(403);
        assertThat(counselor.post("/assessments/1/create-irip", Map.of()).statusCode()).isEqualTo(403);

        Browser parent = signedIn("parent@assess.test");
        assertThat(parent.post("/portal/students/" + hsStudentId + "/course-requests", Map.of(
                "courseId", Long.toString(courseId1),
                "priority", "primary")).statusCode()).isEqualTo(403);
        assertThat(parent.post("/portal/students/" + hsStudentId + "/course-requests/1/withdraw", Map.of())
                .statusCode()).isEqualTo(403);
    }

    @Test
    @Order(3)
    void assessmentsDashboardManualEntryCsvImportAndOneClickCreateIripWorkEndToEnd() throws Exception {
        Browser counselor = signedIn("counselor@assess.test");

        HttpResponse<String> initial = counselor.get("/assessments");
        assertThat(initial.statusCode()).isEqualTo(200);
        assertNoStoreHeaders(initial);
        assertRenderedHtmlHygiene(initial.body());
        assertThat(initial.body())
                .contains("Longitudinal Assessments")
                .contains("Total Scores")
                .contains("Proficient / Advanced %")
                .contains("Open Read by Grade 3 Alerts")
                .contains("Recent Imports")
                .contains("Read by Grade Three (RBG3) Action Queue")
                .contains("enctype=\"multipart/form-data\"")
                .contains("data-no-boost")
                .contains("data-student-picker");

        // 1. Manual score entry for HS student
        String csrf = extractCsrf(initial.body());
        HttpResponse<String> entryResp = counselor.post("/assessments/entry", Map.ofEntries(
                Map.entry("_csrf", csrf),
                Map.entry("studentId", Long.toString(hsStudentId)),
                Map.entry("assessmentFamily", "psat_sat"),
                Map.entry("subjectArea", "Evidence-Based Reading & Writing"),
                Map.entry("administrationWindow", "fall"),
                Map.entry("administeredOn", "2026-10-14"),
                Map.entry("gradeTested", "11"),
                Map.entry("scaleScore", "650"),
                Map.entry("percentile", "91"),
                Map.entry("proficiencyLevel", "advanced"),
                Map.entry("growthPercentile", "78"),
                Map.entry("lexileScore", "1280"),
                Map.entry("notes", "Strong reading analysis score")));
        assertThat(entryResp.statusCode()).isEqualTo(303);
        String entryLoc = entryResp.headers().firstValue("Location").orElse("");
        assertThat(entryLoc).startsWith("/assessments?notice=");

        HttpResponse<String> afterEntry = counselor.get(entryLoc);
        assertThat(afterEntry.statusCode()).isEqualTo(200);
        assertRenderedHtmlHygiene(afterEntry.body());
        assertThat(afterEntry.body())
                .contains("PSAT / SAT")
                .contains("Evidence-Based Reading &amp; Writing")
                .contains("650")
                .contains("Advanced");

        // 2. Multipart CSV dry-run preview (NWEA MAP Grade 2 Reading -> RBG3 flagged, plus 1 unmatched row)
        String csvPayload = "LocalID,Subject,Window,TestDate,Grade,ScaleScore,Percentile,Proficiency,GrowthPercentile,Lexile,Notes\n"
                + "ASM-201,Reading,fall,2026-09-18,02,162,15,not_proficient,31,320,Needs phonics support\n"
                + "UNKNOWN-999,Reading,fall,2026-09-18,02,155,12,not_proficient,25,290,Unknown student\n";
        byte[] csvBytes = csvPayload.getBytes(StandardCharsets.UTF_8);

        HttpResponse<String> dryRunResp = counselor.postMultipart(
                "/assessments/import",
                Map.of(
                        "_csrf", extractCsrf(afterEntry.body()),
                        "assessmentFamily", "nwea_map",
                        "dryRun", "true"),
                "file",
                "nwea-fall-2026.csv",
                "text/csv",
                csvBytes);
        assertThat(dryRunResp.statusCode()).isEqualTo(200);
        assertNoStoreHeaders(dryRunResp);
        assertRenderedHtmlHygiene(dryRunResp.body());
        assertThat(dryRunResp.body())
                .contains("CSV Dry-Run Preview")
                .contains("nwea-fall-2026.csv")
                .contains("Dry-run preview complete");

        JdbcClient db = JdbcClient.create(ds);
        Integer elemScoresAfterDryRun = db.sql("SELECT COUNT(*) FROM dbo.student_assessments WHERE student_id = ?")
                .param(elemStudentId)
                .query(Integer.class)
                .single();
        assertThat(elemScoresAfterDryRun).isZero();

        // 3. Live CSV commit
        HttpResponse<String> commitResp = counselor.postMultipart(
                "/assessments/import",
                Map.of(
                        "_csrf", extractCsrf(dryRunResp.body()),
                        "assessmentFamily", "nwea_map",
                        "dryRun", "false"),
                "file",
                "nwea-fall-2026.csv",
                "text/csv",
                csvBytes);
        assertThat(commitResp.statusCode()).isEqualTo(200);
        assertNoStoreHeaders(commitResp);
        assertRenderedHtmlHygiene(commitResp.body());
        assertThat(commitResp.body())
                .contains("CSV Import Summary")
                .contains("Imported 1 NWEA MAP scores")
                .contains("Create IRIP Plan")
                .contains("data-no-row-select")
                .contains("data-pii-blur");

        long rbg3AssessmentId = db.sql("""
                        SELECT TOP (1) id
                        FROM dbo.student_assessments
                        WHERE student_id = ? AND rbg3_flagged = 1
                        ORDER BY id DESC
                        """)
                .param(elemStudentId)
                .query(Long.class)
                .single();
        assertThat(rbg3AssessmentId).isGreaterThan(0L);

        Integer committedBatches = db.sql("SELECT COUNT(*) FROM dbo.assessment_import_batches WHERE status = N'committed'")
                .query(Integer.class)
                .single();
        assertThat(committedBatches).isGreaterThanOrEqualTo(1);

        // 4. One-click Create IRIP POST
        HttpResponse<String> iripResp = counselor.post(
                "/assessments/" + rbg3AssessmentId + "/create-irip",
                Map.of("_csrf", extractCsrf(commitResp.body())));
        assertThat(iripResp.statusCode()).isEqualTo(303);
        String iripLoc = iripResp.headers().firstValue("Location").orElse("");
        assertThat(iripLoc).isEqualTo("/assessments?notice=Read+by+Grade+Three+IRIP+created+in+MTSS.");

        Long linkedIripId = db.sql("SELECT linked_irip_plan_id FROM dbo.student_assessments WHERE id = ?")
                .param(rbg3AssessmentId)
                .query(Long.class)
                .single();
        assertThat(linkedIripId).isNotNull().isGreaterThan(0L);

        String planDomain = db.sql("SELECT domain FROM dbo.mtss_intervention_plans WHERE id = ?")
                .param(linkedIripId)
                .query(String.class)
                .single();
        assertThat(planDomain).isEqualTo("reading_irip");

        HttpResponse<String> afterIrip = counselor.get(iripLoc);
        assertThat(afterIrip.statusCode()).isEqualTo(200);
        assertThat(afterIrip.body())
                .contains("Read by Grade Three IRIP created in MTSS.")
                .contains("/counseling/interventions");
    }

    @Test
    @Order(4)
    void student360AssessmentsTabRendersStudentFrameAndProfile() throws Exception {
        Browser counselor = signedIn("counselor@assess.test");

        HttpResponse<String> hsTab = counselor.get("/students/" + hsStudentId + "/assessments");
        assertThat(hsTab.statusCode()).isEqualTo(200);
        assertNoStoreHeaders(hsTab);
        assertRenderedHtmlHygiene(hsTab.body());
        assertThat(hsTab.body())
                .contains("/students/" + hsStudentId + "/assessments")
                .contains("Assessment Family Summary")
                .contains("Chronological Assessment History")
                .contains("Evidence-Based Reading &amp; Writing")
                .contains("Add Assessment Score")
                .contains("data-no-row-select")
                .contains("data-pii-blur");

        HttpResponse<String> elemTab = counselor.get("/students/" + elemStudentId + "/assessments");
        assertThat(elemTab.statusCode()).isEqualTo(200);
        assertNoStoreHeaders(elemTab);
        assertRenderedHtmlHygiene(elemTab.body());
        assertThat(elemTab.body())
                .contains("Active Reading IRIP on File")
                .contains("NWEA MAP")
                .contains("RBG3 Flagged");
    }

    @Test
    @Order(5)
    void parentPortalAcademicsShowsAssessmentsAndHandlesCourseRequests() throws Exception {
        Browser parent = signedIn("parent@assess.test");

        HttpResponse<String> academicsPage = parent.get("/portal/students/" + hsStudentId + "/academics");
        assertThat(academicsPage.statusCode()).isEqualTo(200);
        assertNoStoreHeaders(academicsPage);
        assertThat(INLINE_STYLE_ATTR.matcher(academicsPage.body()).find()).isFalse();
        assertThat(INLINE_EVENT_ATTR.matcher(academicsPage.body()).find()).isFalse();
        assertThat(INLINE_SCRIPT_TAG.matcher(academicsPage.body()).find()).isFalse();
        assertNoBannedWords("portal academics HTML", academicsPage.body());
        assertThat(academicsPage.body())
                .contains("State &amp; Benchmark Assessments")
                .contains("PSAT / SAT")
                .contains("Evidence-Based Reading &amp; Writing")
                .contains("Next-Year Course Requests")
                .contains("AP-BIO")
                .contains("SPAN3");

        // Submit a course request
        HttpResponse<String> submitResp = parent.post(
                "/portal/students/" + hsStudentId + "/course-requests",
                Map.of(
                        "_csrf", extractCsrf(academicsPage.body()),
                        "courseId", Long.toString(courseId1),
                        "priority", "primary",
                        "notes", "Interested in lab sciences"));
        assertThat(submitResp.statusCode()).isEqualTo(303);
        assertThat(submitResp.headers().firstValue("Location"))
                .hasValue("/portal/students/" + hsStudentId + "/academics?notice=Course+request+saved.");

        HttpResponse<String> afterSubmit = parent.get(submitResp.headers().firstValue("Location").orElseThrow());
        assertThat(afterSubmit.statusCode()).isEqualTo(200);
        assertThat(afterSubmit.body())
                .contains("Course request saved.")
                .contains("AP Biology")
                .contains("Interested in lab sciences");

        JdbcClient db = JdbcClient.create(ds);
        long requestId = db.sql("""
                        SELECT TOP (1) id
                        FROM dbo.course_requests
                        WHERE student_id = ? AND course_id = ? AND request_status = N'active'
                        ORDER BY id DESC
                        """)
                .params(hsStudentId, courseId1)
                .query(Long.class)
                .single();

        // Withdraw the course request
        HttpResponse<String> withdrawResp = parent.post(
                "/portal/students/" + hsStudentId + "/course-requests/" + requestId + "/withdraw",
                Map.of("_csrf", extractCsrf(afterSubmit.body())));
        assertThat(withdrawResp.statusCode()).isEqualTo(303);
        assertThat(withdrawResp.headers().firstValue("Location"))
                .hasValue("/portal/students/" + hsStudentId + "/academics?notice=Course+request+removed.");

        String statusAfterWithdraw = db.sql("SELECT request_status FROM dbo.course_requests WHERE id = ?")
                .param(requestId)
                .query(String.class)
                .single();
        assertThat(statusAfterWithdraw).isEqualTo("withdrawn");
    }

    // ---- Helpers ----------------------------------------------------------------------------------------

    private static void assertNoStoreHeaders(HttpResponse<?> resp) {
        assertThat(resp.headers().firstValue("Cache-Control")).hasValue("private, no-store");
        assertThat(resp.headers().allValues("Vary")).anyMatch(v -> v.contains("Cookie"));
        assertThat(resp.headers().firstValue("X-Content-Type-Options")).hasValue("nosniff");
    }

    private static void assertRenderedHtmlHygiene(String html) {
        assertThat(INLINE_STYLE_ATTR.matcher(html).find()).as("rendered HTML zero inline style=").isFalse();
        assertThat(INLINE_EVENT_ATTR.matcher(html).find()).as("rendered HTML zero inline on*=").isFalse();
        assertThat(INLINE_SCRIPT_TAG.matcher(html).find()).as("rendered HTML zero inline <script>").isFalse();
        assertThat(TD_VISIBLE_INPUT.matcher(html).find()).as("rendered HTML zero visible inputs in <td>").isFalse();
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
                    .params(uid, rid)
                    .update();
        } else {
            db.sql("INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id, active) VALUES (?, ?, ?, 1)")
                    .params(uid, rid, schoolId)
                    .update();
        }
        return uid;
    }

    private static long seedUserWithoutRole(JdbcClient db, String email, String name) {
        long uid = insert(db, "INSERT INTO dbo.users (email, display_name, status) VALUES (N'"
                + email + "', N'" + name + "', N'active')");
        db.sql("INSERT INTO dbo.auth_identities (user_id, provider, email) VALUES (?, N'email_otp', ?)")
                .params(uid, email)
                .update();
        return uid;
    }

    private static long createStudent(
            JdbcClient db,
            long schoolId,
            long yearId,
            String sisId,
            String stateStudentId,
            String first,
            String last,
            String grade,
            LocalDate dob) {
        String stateExpr = stateStudentId == null ? "NULL" : "N'" + stateStudentId + "'";
        long sid = insert(db,
                "INSERT INTO dbo.students (school_id, sis_id, state_student_id, first_name, last_name, grade_level, birth_date, status) "
                        + "VALUES (" + schoolId + ", N'" + sisId + "', " + stateExpr + ", N'" + first + "', N'"
                        + last + "', N'" + grade + "', '" + dob + "', N'active')");
        db.sql("INSERT INTO dbo.enrollments (student_id, school_id, school_year_id, grade_level, is_primary, enrollment_role, fte, start_date, status) "
                        + "VALUES (?, ?, ?, ?, 1, N'home', 1.00, '2026-08-25', N'active')")
                .params(sid, schoolId, yearId, grade)
                .update();
        return sid;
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

        HttpResponse<String> postMultipart(
                String path,
                Map<String, String> fields,
                String fileField,
                String fileName,
                String contentType,
                byte[] fileBytes)
                throws Exception {
            String boundary = "----HydrogenBoundary" + UUID.randomUUID().toString().replace("-", "");
            ByteArrayOutputStream body = new ByteArrayOutputStream();
            for (var entry : fields.entrySet()) {
                body.write(("--" + boundary + "\r\n").getBytes(StandardCharsets.UTF_8));
                body.write(("Content-Disposition: form-data; name=\"" + entry.getKey() + "\"\r\n\r\n")
                        .getBytes(StandardCharsets.UTF_8));
                body.write(entry.getValue().getBytes(StandardCharsets.UTF_8));
                body.write("\r\n".getBytes(StandardCharsets.UTF_8));
            }
            body.write(("--" + boundary + "\r\n").getBytes(StandardCharsets.UTF_8));
            body.write(("Content-Disposition: form-data; name=\"" + fileField + "\"; filename=\"" + fileName + "\"\r\n")
                    .getBytes(StandardCharsets.UTF_8));
            body.write(("Content-Type: " + contentType + "\r\n\r\n").getBytes(StandardCharsets.UTF_8));
            body.write(fileBytes);
            body.write(("\r\n--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8));

            HttpRequest.Builder req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                    .header("X-Forwarded-Host", HOST)
                    .header("X-Forwarded-For", clientIp)
                    .header("Accept", "text/html")
                    .header("Content-Type", "multipart/form-data; boundary=" + boundary)
                    .POST(HttpRequest.BodyPublishers.ofByteArray(body.toByteArray()));
            if (fields.containsKey("_csrf")) {
                req.header("X-CSRF-TOKEN", fields.get("_csrf"));
            }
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
        PortalsDomainConfig.class,
        PortalChromeLoader.class,
        PortalController.class,
        AssessmentRepositoryService.class,
        AcademicsService.class,
        AssessmentsController.class,
        StudentFrame.ContextSupport.class,
        AppLockService.class,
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
