package org.hydrogen.web.schedulebuilder;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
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
import org.hydrogen.domain.roles.StudentScopeService;
import org.hydrogen.domain.schedulebuilder.MasterGridAndFlexWinConfig;
import org.hydrogen.domain.schedulebuilder.ScheduleBuilderDomainConfig;
import org.hydrogen.domain.scheduling.SchedulingDomainConfig;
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
 * Full Spring Security + SQL Server Spring Session + JTE HTTP integration test for
 * {@link MasterGridAndFlexWinController} ({@code T2-09}, {@code V093}):
 * <ul>
 *   <li>{@link AccessLogRouteSweep#assertNoViolations} and {@link AuditsStudentAccess} audit coverage on all
 *       Master Grid &amp; Flex/WIN handlers;</li>
 *   <li>401 unauthenticated, 403 RBAC &amp; school-scope boundaries, and CSRF enforcement on POSTs;</li>
 *   <li>Master Schedule Grid Board (Teacher &times; Period and Room &times; Period), lock pinning, section
 *       move, live collision badges, and Auto-Solve diagnostics banner;</li>
 *   <li>Flex/WIN block creation, dated offering generation, student sign-up / counselor mandate, and fast
 *       single-click {@code P}/{@code A}/{@code T} attendance roll-call;</li>
 *   <li>{@code Cache-Control: private, no-store}, {@code Vary: Cookie}, strict nonce CSP, Orbit Flat UI
 *       hygiene, {@code data-pii-blur}, single {@code <h1>}, zero student names in {@code <title>}, and
 *       zero banned words.</li>
 * </ul>
 */
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@SpringBootTest(
        classes = MasterGridAndFlexWinWebTest.TestApp.class,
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
class MasterGridAndFlexWinWebTest {

    private static final String HOST = "mgrid-web.test";
    private static final String SLUG = "mgrid-web";
    private static final String MASTER_KEY = Base64.getEncoder().encodeToString(
            "0123456789abcdef0123456789abcdef".getBytes(StandardCharsets.US_ASCII));
    private static final LocalDate FLEX_DATE = LocalDate.of(2026, 11, 18);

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
    private static long teacherA;
    private static long periodA1;
    private static long periodA2;
    private static long scenarioA;
    private static long scenarioB;
    private static long scenSecA1;
    private static long scenSecA2;
    private static long stu1;
    private static long stu2;
    private static long stu3;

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
        db = SharedSqlServer.createDatabase("t209_mgrid_web");
        dbOps = SharedSqlServer.createDatabase("t209_mgrid_web_ops");
        HydrogenMigrator migrator = new HydrogenMigrator();
        migrator.migrateAllDistricts(List.of(district()), 1);
        migrator.migrateOps(new DriverManagerDataSource(
                SharedSqlServer.jdbcUrl(dbOps), SharedSqlServer.username(), SharedSqlServer.password()));

        ds = new DriverManagerDataSource(
                SharedSqlServer.jdbcUrl(db), SharedSqlServer.username(), SharedSqlServer.password());
        jdbc = JdbcClient.create(ds);

        long districtId = insert("INSERT INTO dbo.districts (slug, name) VALUES (N'" + SLUG + "', N'Cedar Ridge Schools')");
        schoolA = insert("INSERT INTO dbo.schools (district_id, name, state_school_code) VALUES ("
                + districtId + ", N'Cedar Ridge High', N'09301')");
        schoolB = insert("INSERT INTO dbo.schools (district_id, name, state_school_code) VALUES ("
                + districtId + ", N'Northview High', N'09302')");
        long yearId = insert("INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) VALUES ("
                + "N'2026-27', '2026-08-25', '2027-06-15', 1)");
        long termId = insert("INSERT INTO dbo.terms (school_year_id, name, starts_on, ends_on) VALUES ("
                + yearId + ", N'Full Year', '2026-08-25', '2027-06-15')");

        long registrarA = userWithRole("registrar.a@mgrid-web.test", "Registrar Cedar", "registrar", schoolA);
        userWithRole("counselor.a@mgrid-web.test", "Counselor Cedar", "counselor", schoolA);
        teacherA = userWithRole("teacher.a@mgrid-web.test", "Ms. Alvarez", "teacher", schoolA);
        userWithRole("nurse.a@mgrid-web.test", "Nurse Rivera", "nurse", schoolA);
        long registrarB = userWithRole("registrar.b@mgrid-web.test", "Registrar North", "registrar", schoolB);

        long bellA = insert("INSERT INTO dbo.bell_schedules (school_id, school_year_id, name, is_default) VALUES ("
                + schoolA + ", " + yearId + ", N'High Regular', 1)");
        periodA1 = insert("INSERT INTO dbo.bell_periods (bell_schedule_id, period_number, code, name, starts_at, ends_at, instructional_minutes, sort_order) VALUES ("
                + bellA + ", 1, N'P1', N'Period 1', '08:00:00', '08:55:00', 55, 1)");
        periodA2 = insert("INSERT INTO dbo.bell_periods (bell_schedule_id, period_number, code, name, starts_at, ends_at, instructional_minutes, sort_order) VALUES ("
                + bellA + ", 2, N'P2', N'Period 2', '09:00:00', '09:55:00', 55, 2)");

        long bellB = insert("INSERT INTO dbo.bell_schedules (school_id, school_year_id, name, is_default) VALUES ("
                + schoolB + ", " + yearId + ", N'North Regular', 1)");
        insert("INSERT INTO dbo.bell_periods (bell_schedule_id, period_number, code, name, starts_at, ends_at, instructional_minutes, sort_order) VALUES ("
                + bellB + ", 1, N'P1', N'Period 1', '08:00:00', '08:55:00', 55, 1)");

        long courseAlg = insert("INSERT INTO dbo.courses (district_id, school_id, course_code, title, credits) VALUES ("
                + districtId + ", " + schoolA + ", N'ALG1', N'Algebra I', 1.00)");
        long courseBio = insert("INSERT INTO dbo.courses (district_id, school_id, course_code, title, credits) VALUES ("
                + districtId + ", " + schoolA + ", N'BIO1', N'Biology I', 1.00)");

        // Live section with primary teacher assignment.
        long liveSection = insert("INSERT INTO dbo.sections (school_year_id, term_id, school_id, course_id, section_number, bell_period_id, room, takes_attendance, active) VALUES ("
                + yearId + ", " + termId + ", " + schoolA + ", " + courseAlg + ", N'01', " + periodA1 + ", N'204', 1, 1)");
        jdbc.sql("INSERT INTO dbo.section_teachers (section_id, user_id, teacher_role, active) VALUES (?, ?, N'primary', 1)")
                .params(liveSection, teacherA).update();

        stu1 = studentAtSchool(schoolA, yearId, "MGW-101", "9970900101", "Elena", "Vargas");
        stu2 = studentAtSchool(schoolA, yearId, "MGW-102", "9970900102", "Marcus", "Okafor");
        stu3 = studentAtSchool(schoolA, yearId, "MGW-103", "9970900103", "Priya", "Nair");

        // Primary course requests for Auto-Solve & Load.
        jdbc.sql("""
                INSERT INTO dbo.course_requests (school_id, school_year_id, student_id, course_id, priority, request_status, requested_by_user_id)
                VALUES (?, ?, ?, ?, N'primary', N'active', ?),
                       (?, ?, ?, ?, N'primary', N'active', ?),
                       (?, ?, ?, ?, N'primary', N'active', ?)
                """).params(
                        schoolA, yearId, stu1, courseAlg, registrarA,
                        schoolA, yearId, stu1, courseBio, registrarA,
                        schoolA, yearId, stu2, courseAlg, registrarA)
                .update();

        // Draft scenario at schoolA with intentional Period 1 teacher+room collision between ALG1 and BIO1.
        scenarioA = insert("INSERT INTO dbo.schedule_scenarios (school_id, school_year_id, term_id, name, status, created_by_user_id) VALUES ("
                + schoolA + ", " + yearId + ", " + termId + ", N'Fall 2026 Master', N'draft', " + registrarA + ")");
        scenSecA1 = insert("INSERT INTO dbo.scenario_sections (scenario_id, course_id, section_number, bell_period_id, teacher_user_id, room, max_seats, is_locked) VALUES ("
                + scenarioA + ", " + courseAlg + ", N'01', " + periodA1 + ", " + teacherA + ", N'204', 28, 0)");
        scenSecA2 = insert("INSERT INTO dbo.scenario_sections (scenario_id, course_id, section_number, bell_period_id, teacher_user_id, room, max_seats, is_locked) VALUES ("
                + scenarioA + ", " + courseBio + ", N'01', " + periodA1 + ", " + teacherA + ", N'204', 28, 0)");

        // Separate scenario at schoolB to verify strict cross-school 403 boundary.
        scenarioB = insert("INSERT INTO dbo.schedule_scenarios (school_id, school_year_id, term_id, name, status, created_by_user_id) VALUES ("
                + schoolB + ", " + yearId + ", " + termId + ", N'Northview Draft', N'draft', " + registrarB + ")");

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
    void routeSweepAndAuditsStudentAccessCoverAllMasterGridAndFlexWinHandlers() {
        AccessLogRouteSweep.assertNoViolations(handlerMapping);

        int audited = 0;
        for (var entry : handlerMapping.getHandlerMethods().entrySet()) {
            var hm = entry.getValue();
            if (hm.getBeanType().equals(MasterGridAndFlexWinController.class)) {
                AuditsStudentAccess marker = AnnotatedElementUtils.findMergedAnnotation(
                        hm.getMethod(), AuditsStudentAccess.class);
                if (marker == null) {
                    marker = AnnotatedElementUtils.findMergedAnnotation(
                            hm.getBeanType(), AuditsStudentAccess.class);
                }
                assertThat(marker)
                        .as("@AuditsStudentAccess on %s#%s", hm.getBeanType().getSimpleName(), hm.getMethod().getName())
                        .isNotNull();
                assertThat(marker.action()).isNotBlank();
                audited++;
            }
        }
        assertThat(audited).isEqualTo(10);
    }

    @Test
    @Order(2)
    void unauthenticatedRequestsRbacAndSchoolScopeAreEnforced() throws Exception {
        Browser anon = new Browser("198.51.100.70");
        assertThat(anon.get("/scheduling/builder/scenarios/" + scenarioA + "/grid", "application/json").statusCode())
                .isEqualTo(401);
        assertThat(anon.get("/scheduling/flex-win", "application/json").statusCode()).isEqualTo(401);
        HttpResponse<String> anonHtml = anon.get("/scheduling/builder/scenarios/" + scenarioA + "/grid");
        assertThat(anonHtml.statusCode()).isEqualTo(302);
        assertThat(location(anonHtml)).endsWith("/sign-in");

        // Nurse lacks scheduling.view, scheduling.edit_master, and scheduling.flex_win -> 403 on both.
        Browser nurse = new Browser("198.51.100.71");
        nurse.signInWithOtp("nurse.a@mgrid-web.test");
        assertThat(nurse.get("/scheduling/builder/scenarios/" + scenarioA + "/grid").statusCode()).isEqualTo(403);
        assertThat(nurse.get("/scheduling/flex-win").statusCode()).isEqualTo(403);

        // Teacher at schoolA: 403 on Master Grid, 200 on Flex/WIN schoolA, 403 on Flex/WIN schoolB.
        Browser teacher = new Browser("198.51.100.72");
        teacher.signInWithOtp("teacher.a@mgrid-web.test");
        assertThat(teacher.get("/scheduling/builder/scenarios/" + scenarioA + "/grid").statusCode()).isEqualTo(403);
        assertThat(teacher.get("/scheduling/flex-win?schoolId=" + schoolA).statusCode()).isEqualTo(200);
        assertThat(teacher.get("/scheduling/flex-win?schoolId=" + schoolB).statusCode()).isEqualTo(403);

        // Counselor at schoolA: read-only 200 on Master Grid, 403 on grid mutations even with valid CSRF.
        Browser counselor = new Browser("198.51.100.73");
        counselor.signInWithOtp("counselor.a@mgrid-web.test");
        HttpResponse<String> counselorGrid = counselor.get("/scheduling/builder/scenarios/" + scenarioA + "/grid");
        assertThat(counselorGrid.statusCode()).isEqualTo(200);
        HttpResponse<String> counselorFlex = counselor.get("/scheduling/flex-win");
        String counselorCsrf = extractCsrf(counselorFlex.body());
        assertThat(counselor.postEntries("/scheduling/builder/scenarios/" + scenarioA + "/grid/solve", List.of(
                Map.entry("_csrf", counselorCsrf),
                Map.entry("mode", "place_and_load"))).statusCode()).isEqualTo(403);

        // Registrar scoped to schoolA cannot open schoolB scenario -> 403.
        Browser registrar = new Browser("198.51.100.74");
        registrar.signInWithOtp("registrar.a@mgrid-web.test");
        assertThat(registrar.get("/scheduling/builder/scenarios/" + scenarioB + "/grid").statusCode()).isEqualTo(403);
    }

    @Test
    @Order(3)
    void masterGridBoardSupportsAxisSwitchingPinMoveSolveAndDiagnostics() throws Exception {
        Browser registrar = new Browser("198.51.100.75");
        registrar.signInWithOtp("registrar.a@mgrid-web.test");

        // 1. Teacher x Period view shows both colliding sections & live collision badges.
        HttpResponse<String> teacherGrid = registrar.get(
                "/scheduling/builder/scenarios/" + scenarioA + "/grid?axis=teacher");
        assertThat(teacherGrid.statusCode()).isEqualTo(200);
        assertSecurityHeaders("GET grid (teacher)", teacherGrid);
        assertPageHygiene("GET grid (teacher)", teacherGrid.body());
        assertThat(teacherGrid.body())
                .contains("ALG1")
                .contains("BIO1")
                .contains("Ms. Alvarez")
                .contains("mg-badge--collision")
                .contains("/js/islands/master_grid.js");

        // 2. Room x Period view switches axis cleanly.
        HttpResponse<String> roomGrid = registrar.get(
                "/scheduling/builder/scenarios/" + scenarioA + "/grid?axis=room");
        assertThat(roomGrid.statusCode()).isEqualTo(200);
        assertSecurityHeaders("GET grid (room)", roomGrid);
        assertPageHygiene("GET grid (room)", roomGrid.body());
        assertThat(roomGrid.body()).contains("204").contains("Room &times; Period");

        // 3. Missing CSRF token on POST is rejected with 403.
        assertThat(registrar.postEntries("/scheduling/builder/scenarios/" + scenarioA + "/grid/lock", List.of(
                Map.entry("sectionId", Long.toString(scenSecA1)),
                Map.entry("locked", "true"))).statusCode()).isEqualTo(403);

        String csrf = extractCsrf(teacherGrid.body());

        // 4. Pin section 1 (ALG1) via POST /grid/lock.
        HttpResponse<String> lockResp = registrar.postEntries(
                "/scheduling/builder/scenarios/" + scenarioA + "/grid/lock",
                List.of(
                        Map.entry("_csrf", csrf),
                        Map.entry("sectionId", Long.toString(scenSecA1)),
                        Map.entry("locked", "true"),
                        Map.entry("axis", "teacher")));
        assertThat(lockResp.statusCode()).isEqualTo(302);
        Boolean isLocked = jdbc.sql("SELECT is_locked FROM dbo.scenario_sections WHERE id = ?")
                .param(scenSecA1).query(Boolean.class).single();
        assertThat(isLocked).isTrue();

        // 5. Move unlocked section 2 (BIO1) to Period 2 via POST /grid/move.
        HttpResponse<String> moveResp = registrar.postEntries(
                "/scheduling/builder/scenarios/" + scenarioA + "/grid/move",
                List.of(
                        Map.entry("_csrf", csrf),
                        Map.entry("sectionId", Long.toString(scenSecA2)),
                        Map.entry("bellPeriodId", Long.toString(periodA2)),
                        Map.entry("teacherUserId", Long.toString(teacherA)),
                        Map.entry("room", "205"),
                        Map.entry("axis", "teacher")));
        assertThat(moveResp.statusCode()).isEqualTo(302);
        long movedPeriod = jdbc.sql("SELECT bell_period_id FROM dbo.scenario_sections WHERE id = ?")
                .param(scenSecA2).query(Long.class).single();
        assertThat(movedPeriod).isEqualTo(periodA2);

        // 6. Run Auto-Solve & Load via POST /grid/solve; verify solver run audit row & diagnostics banner.
        HttpResponse<String> solveResp = registrar.postEntries(
                "/scheduling/builder/scenarios/" + scenarioA + "/grid/solve",
                List.of(
                        Map.entry("_csrf", csrf),
                        Map.entry("mode", "place_and_load"),
                        Map.entry("axis", "teacher")));
        assertThat(solveResp.statusCode()).isEqualTo(302);

        HttpResponse<String> afterSolve = registrar.get(location(solveResp));
        assertThat(afterSolve.statusCode()).isEqualTo(200);
        assertSecurityHeaders("GET grid (after solve)", afterSolve);
        assertPageHygiene("GET grid (after solve)", afterSolve.body());
        assertThat(afterSolve.body())
                .contains("Latest Auto-Solve")
                .contains("100.00%")
                .contains("Pinned");

        int solverRuns = jdbc.sql("SELECT COUNT(*) FROM dbo.scenario_solver_runs WHERE scenario_id = ?")
                .param(scenarioA).query(Integer.class).single();
        assertThat(solverRuns).isGreaterThanOrEqualTo(1);
        long pinnedPeriod = jdbc.sql("SELECT bell_period_id FROM dbo.scenario_sections WHERE id = ?")
                .param(scenSecA1).query(Long.class).single();
        assertThat(pinnedPeriod).isEqualTo(periodA1);
    }

    @Test
    @Order(4)
    void flexWinBlocksOfferingsSignupsAndFastRollCallAttendanceWorkEndToEnd() throws Exception {
        Browser teacher = new Browser("198.51.100.76");
        teacher.signInWithOtp("teacher.a@mgrid-web.test");

        // 1. Load Flex/WIN catalog.
        HttpResponse<String> catalog = teacher.get("/scheduling/flex-win?schoolId=" + schoolA);
        assertThat(catalog.statusCode()).isEqualTo(200);
        assertSecurityHeaders("GET /scheduling/flex-win", catalog);
        assertPageHygiene("GET /scheduling/flex-win", catalog.body());
        assertThat(catalog.body()).contains("/js/islands/master_grid.js");
        String csrf = extractCsrf(catalog.body());

        // 2. Create Flex/WIN block via POST /scheduling/flex-win/blocks.
        HttpResponse<String> blockResp = teacher.postEntries("/scheduling/flex-win/blocks", List.of(
                Map.entry("_csrf", csrf),
                Map.entry("schoolId", Long.toString(schoolA)),
                Map.entry("bellPeriodId", Long.toString(periodA2)),
                Map.entry("title", "Algebra Targeted Lab"),
                Map.entry("category", "intervention"),
                Map.entry("hostUserId", Long.toString(teacherA)),
                Map.entry("room", "Room 210"),
                Map.entry("maxSeats", "20"),
                Map.entry("mandatePriority", "true")));
        assertThat(blockResp.statusCode()).isEqualTo(302);

        long blockId = jdbc.sql("SELECT TOP (1) id FROM dbo.flex_win_blocks WHERE school_id = ? ORDER BY id DESC")
                .param(schoolA).query(Long.class).single();

        // 3. Generate dated Flex/WIN offering via POST /scheduling/flex-win/offerings.
        HttpResponse<String> genResp = teacher.postEntries("/scheduling/flex-win/offerings", List.of(
                Map.entry("_csrf", csrf),
                Map.entry("schoolId", Long.toString(schoolA)),
                Map.entry("fromDate", FLEX_DATE.toString()),
                Map.entry("toDate", FLEX_DATE.toString())));
        assertThat(genResp.statusCode()).isEqualTo(302);

        long offeringId = jdbc.sql("SELECT TOP (1) id FROM dbo.flex_win_offerings WHERE flex_win_block_id = ? ORDER BY id DESC")
                .param(blockId).query(Long.class).single();

        // 4. Assign 3 students (student_choice, teacher_request, counselor_mandate).
        assertThat(teacher.postEntries("/scheduling/flex-win/offerings/" + offeringId + "/signup", List.of(
                Map.entry("_csrf", csrf),
                Map.entry("schoolId", Long.toString(schoolA)),
                Map.entry("studentId", Long.toString(stu1)),
                Map.entry("assignmentSource", "student_choice"))).statusCode()).isEqualTo(302);
        assertThat(teacher.postEntries("/scheduling/flex-win/offerings/" + offeringId + "/signup", List.of(
                Map.entry("_csrf", csrf),
                Map.entry("schoolId", Long.toString(schoolA)),
                Map.entry("studentId", Long.toString(stu2)),
                Map.entry("assignmentSource", "teacher_request"))).statusCode()).isEqualTo(302);
        assertThat(teacher.postEntries("/scheduling/flex-win/offerings/" + offeringId + "/signup", List.of(
                Map.entry("_csrf", csrf),
                Map.entry("schoolId", Long.toString(schoolA)),
                Map.entry("studentId", Long.toString(stu3)),
                Map.entry("assignmentSource", "counselor_mandate"))).statusCode()).isEqualTo(302);

        // 5. Open Flex/WIN attendance roll-call page: verify data-pii-blur, zero student names in <title>, hygiene.
        HttpResponse<String> attPage = teacher.get("/scheduling/flex-win/offerings/" + offeringId + "/attendance");
        assertThat(attPage.statusCode()).isEqualTo(200);
        assertSecurityHeaders("GET Flex/WIN attendance", attPage);
        assertPageHygiene("GET Flex/WIN attendance", attPage.body());
        assertThat(attPage.body())
                .contains("Algebra Targeted Lab")
                .contains("Vargas, Elena")
                .contains("Okafor, Marcus")
                .contains("Nair, Priya")
                .contains("data-pii-blur")
                .contains("Counselor mandate")
                .contains("/js/islands/master_grid.js");

        // 6. Missing CSRF on attendance POST returns 403.
        assertThat(teacher.postEntries("/scheduling/flex-win/offerings/" + offeringId + "/attendance", List.of(
                Map.entry("status[" + stu1 + "]", "present"))).statusCode()).isEqualTo(403);

        // 7. Submit P / A / T roll-call marks atomically.
        String attCsrf = extractCsrf(attPage.body());
        HttpResponse<String> saveAtt = teacher.postEntries(
                "/scheduling/flex-win/offerings/" + offeringId + "/attendance",
                List.of(
                        Map.entry("_csrf", attCsrf),
                        Map.entry("status[" + stu1 + "]", "present"),
                        Map.entry("status[" + stu2 + "]", "absent"),
                        Map.entry("status[" + stu3 + "]", "tardy")));
        assertThat(saveAtt.statusCode()).isEqualTo(302);

        HttpResponse<String> afterAtt = teacher.get(location(saveAtt));
        assertThat(afterAtt.statusCode()).isEqualTo(200);
        assertSecurityHeaders("GET Flex/WIN attendance (after save)", afterAtt);
        assertPageHygiene("GET Flex/WIN attendance (after save)", afterAtt.body());
        assertThat(afterAtt.body()).contains("Saved Flex/WIN attendance for 3 student(s).");

        String st1 = jdbc.sql("SELECT attendance_status FROM dbo.flex_win_signups WHERE offering_id = ? AND student_id = ?")
                .params(offeringId, stu1).query(String.class).single();
        String st2 = jdbc.sql("SELECT attendance_status FROM dbo.flex_win_signups WHERE offering_id = ? AND student_id = ?")
                .params(offeringId, stu2).query(String.class).single();
        String st3 = jdbc.sql("SELECT attendance_status FROM dbo.flex_win_signups WHERE offering_id = ? AND student_id = ?")
                .params(offeringId, stu3).query(String.class).single();
        assertThat(st1).isEqualTo("present");
        assertThat(st2).isEqualTo("absent");
        assertThat(st3).isEqualTo("tardy");

        // 8. Verify FERPA access log captured grid and Flex/WIN actions.
        Awaitility.await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> {
            int gridLogs = jdbc.sql("""
                    SELECT COUNT(*) FROM dbo.access_log_entries
                    WHERE action IN (N'viewed_master_schedule_grid', N'ran_master_schedule_solver')
                    """).query(Integer.class).single();
            int flexLogs = jdbc.sql("""
                    SELECT COUNT(*) FROM dbo.access_log_entries
                    WHERE action IN (N'viewed_flex_win_catalog', N'viewed_flex_win_attendance', N'recorded_flex_win_attendance')
                    """).query(Integer.class).single();
            assertThat(gridLogs).isGreaterThanOrEqualTo(2);
            assertThat(flexLogs).isGreaterThanOrEqualTo(3);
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
        for (String namePart : List.of("Elena", "Vargas", "Marcus", "Okafor", "Priya", "Nair")) {
            assertThat(title).as(label + " <title> omits student name '%s'", namePart).doesNotContain(namePart);
        }

        assertThat(Pattern.compile("<h1[\\s>]").matcher(html).results().count())
                .as(label + " single <h1>")
                .isEqualTo(1);

        assertThat(html).as(label + " zero inline style=").doesNotContainPattern("(?i)\\sstyle\\s*=");
        assertThat(html).as(label + " zero inline event handlers").doesNotContainPattern("(?i)\\son[a-z]+\\s*=");
        assertThat(html).as(label + " zero inline <svg>").doesNotContainPattern("(?i)<svg[\\s>]");
        assertThat(html).as(label + " zero inline <script> without src")
                .doesNotContainPattern("(?i)<script(?![^>]*\\bsrc\\s*=)[^>]*>");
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
                SELECT ?, r.id, ?, 1 FROM dbo.roles r WHERE r.role_key = ?
                """).params(uid, schoolId, roleKey).update();
        if (schoolId != null) {
            jdbc.sql("INSERT INTO dbo.user_school_scopes (user_id, school_id) VALUES (?, ?)")
                    .params(uid, schoolId).update();
        }
        return uid;
    }

    private static long studentAtSchool(
            long schoolId, long yearId, String sisId, String uic, String first, String last) {
        long sid = insert(
                "INSERT INTO dbo.students (school_id, sis_id, uic, state_student_id, first_name, last_name, birth_date, grade_level, status) VALUES ("
                        + schoolId + ", N'" + sisId + "', N'" + uic + "', N'" + uic + "', N'"
                        + first + "', N'" + last + "', '2010-05-14', N'10', N'active')");
        jdbc.sql("INSERT INTO dbo.enrollments (student_id, school_id, school_year_id, grade_level, start_date, is_primary, status) "
                        + "VALUES (?, ?, ?, N'10', '2026-08-25', 1, N'active')")
                .params(sid, schoolId, yearId).update();
        return sid;
    }

    private static long insert(String sql) {
        return jdbc.sql(sql + "; SELECT CAST(SCOPE_IDENTITY() AS BIGINT);").query(Long.class).single();
    }

    private static TenantDescriptor district() {
        return new TenantDescriptor(
                SLUG, "Cedar Ridge Schools", Set.of(HOST),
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
            return get(path, "text/html");
        }

        HttpResponse<String> get(String path, String accept) throws Exception {
            URI target = path.startsWith("http://") || path.startsWith("https://")
                    ? URI.create(path)
                    : URI.create("http://127.0.0.1:" + port + path);
            HttpRequest.Builder req = HttpRequest.newBuilder(target)
                    .header("X-Forwarded-Host", HOST)
                    .header("X-Forwarded-For", clientIp)
                    .header("Accept", accept);
            addCookies(req);
            HttpResponse<String> resp = http.send(req.build(), HttpResponse.BodyHandlers.ofString());
            storeCookies(resp);
            return resp;
        }

        HttpResponse<String> post(String path, Map<String, String> form) throws Exception {
            List<Map.Entry<String, String>> entries = new ArrayList<>(form.entrySet());
            return postEntries(path, entries);
        }

        HttpResponse<String> postEntries(String path, List<Map.Entry<String, String>> entries) throws Exception {
            URI target = path.startsWith("http://") || path.startsWith("https://")
                    ? URI.create(path)
                    : URI.create("http://127.0.0.1:" + port + path);
            StringBuilder body = new StringBuilder();
            for (var e : entries) {
                body.append(body.isEmpty() ? "" : "&")
                        .append(URLEncoder.encode(e.getKey(), StandardCharsets.UTF_8))
                        .append('=')
                        .append(URLEncoder.encode(e.getValue(), StandardCharsets.UTF_8));
            }
            HttpRequest.Builder req = HttpRequest.newBuilder(target)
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

    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration(excludeName = "org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration")
    @Import({
        HydrogenSecurityConfig.class,
        HydrogenSessionConfig.class,
        SignInController.class,
        EnrollmentDomainConfig.class,
        StudentScopeService.class,
        SchedulingDomainConfig.class,
        ScheduleBuilderDomainConfig.class,
        MasterGridAndFlexWinConfig.class,
        MasterGridAndFlexWinController.class,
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
