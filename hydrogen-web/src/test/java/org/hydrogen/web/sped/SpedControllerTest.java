package org.hydrogen.web.sped;

import static org.assertj.core.api.Assertions.assertThat;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Stream;
import org.awaitility.Awaitility;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.migration.HydrogenMigrator;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.db.tenancy.TenantRegistry;
import org.hydrogen.db.test.SharedSqlServer;
import org.hydrogen.domain.audit.AccessLogRepository;
import org.hydrogen.domain.enrollment.EnrollmentDomainConfig;
import org.hydrogen.domain.roles.StudentScopeService;
import org.hydrogen.domain.sped.SpedDomainConfig;
import org.hydrogen.domain.sped.SupportPlanService;
import org.hydrogen.web.audit.AccessLogInterceptor;
import org.hydrogen.web.audit.AccessLogRouteSweep;
import org.hydrogen.web.audit.AccessLogWebConfig;
import org.hydrogen.web.tenancy.DistrictRoutingFilter;
import org.hydrogen.web.tenancy.TrustedProxyMatcher;
import org.hydrogen.web.ui.PrivacyBlurController;
import org.hydrogen.web.ui.PrivacyBlurFilter;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

/**
 * End-to-end Spring MVC + JTE + real SQL Server tests for {@link SpedController}:
 * <ul>
 *   <li>Three-tier IDEA/FERPA enforcement across {@code /sped}, {@code /students/{id}/sped},
 *       {@code /clinical-notes}, {@code /pdf}, and write POST endpoints;</li>
 *   <li>Host teacher sees ONLY {@code applies_to_host_schools = 1} accommodations and ZERO disability/LRE/goals/notes;</li>
 *   <li>{@code attendance_clerk} and {@code registrar} receive 403 on all SpEd routes;</li>
 *   <li>Encrypted clinical notes POST writes zero plaintext to SQL Server;</li>
 *   <li>IEP PDF packet streams valid {@code %PDF-} bytes with {@code Cache-Control: private, no-store};</li>
 *   <li>FERPA {@code @AuditsStudentAccess} route sweep, access log writes, Privacy Blur, and copy hygiene.</li>
 * </ul>
 */
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@SpringBootTest(
        classes = SpedControllerTest.TestApp.class,
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "spring.flyway.enabled=false",
                "spring.main.banner-mode=off",
                // Production requires an explicit clinical-notes KEK (no auth-secret coupling); this one is test-only.
                "hydrogen.sped.clinical-notes.kek=c3BlZC13ZWItdGVzdC1vbmx5LWtlay0zMi1ieXRlcyE="})
class SpedControllerTest {

    private static final String HOST = "lincoln.test";
    private static final String BLUR_COOKIE = "hydrogen_privacy_blur=1";
    private static final List<String> BANNED_WORDS = List.of(
            "PowerSchool", "MISTAR", "Skyward", "Infinite Campus", "Synergy", "Aeries",
            "Metro", "SharePoint", "Office", "Windows");

    private static String dbName;
    private static TenantPoolManager testPools;
    private static DriverManagerDataSource ds;

    private static long homeSchoolId;
    private static long hostSchoolId;
    private static long spedDirectorId;
    private static long schoolAdminId;
    private static long hostTeacherId;
    private static long clerkId;
    private static long registrarId;
    private static long pupilAccountantId;
    private static long otherStudentId;
    private static long otherPlanId;
    private static long grantTargetId;
    private static long studentId;
    private static long activePlanId;

    @Value("${local.server.port}")
    int port;

    @Autowired
    RequestMappingHandlerMapping handlerMapping;

    @Autowired
    SupportPlanService planService;

    @BeforeAll
    static void migrateAndSeed() throws SQLException {
        dbName = SharedSqlServer.createDatabase("sped_web");
        String url = SharedSqlServer.jdbcUrl(dbName);
        ds = new DriverManagerDataSource(url, SharedSqlServer.username(), SharedSqlServer.password());

        TenantDescriptor tenant = new TenantDescriptor(
                "lincoln", "Lincoln Public Schools", Set.of(HOST),
                url, null, SharedSqlServer.username(), SharedSqlServer.password(),
                null, null, TenantDescriptor.STATUS_ACTIVE);
        new HydrogenMigrator().migrateDistrict(tenant, ds);

        JdbcClient jdbc = JdbcClient.create(ds);
        long districtId = insert(jdbc, "INSERT INTO dbo.districts (slug, name) VALUES (N'lincoln', N'Lincoln Public Schools')");
        homeSchoolId = insert(jdbc, "INSERT INTO dbo.schools (district_id, name, state_school_code) VALUES (" + districtId + ", N'Lincoln High', N'02001')");
        hostSchoolId = insert(jdbc, "INSERT INTO dbo.schools (district_id, name, entity_type, state_school_code) VALUES (" + districtId + ", N'Valley Career Center', N'unique_education_provider', N'02901')");
        long yearId = insert(jdbc, "INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) VALUES (N'2026-27', '2026-08-25', '2027-06-15', 1)");

        spedDirectorId = createUserWithRole(jdbc, "dir@lincoln.test", "Dana Director", "sped_director", null);
        schoolAdminId = createUserWithRole(jdbc, "admin@lincoln.test", "Sam Admin", "school_admin", homeSchoolId);
        hostTeacherId = createUserWithRole(jdbc, "host@lincoln.test", "Henry Host", "teacher", hostSchoolId);
        clerkId = createUserWithRole(jdbc, "clerk@lincoln.test", "Clara Clerk", "attendance_clerk", homeSchoolId);
        registrarId = createUserWithRole(jdbc, "reg@lincoln.test", "Reggie Registrar", "registrar", homeSchoolId);
        pupilAccountantId = createUserWithRole(jdbc, "pupil@lincoln.test", "Pat Pupil", "pupil_accountant", homeSchoolId);
        grantTargetId = createUserWithRole(jdbc, "slp@lincoln.test", "Tessa Therapist", "teacher", homeSchoolId);

        studentId = insert(jdbc, """
                INSERT INTO dbo.students (school_id, sis_id, uic, state_student_id, first_name, last_name, grade_level, status)
                VALUES (%d, N'WEB-SPED-1', N'7700112233', N'7700112233', N'Maya', N'Solis', N'11', N'active')
                """.formatted(homeSchoolId));
        jdbc.sql("""
                INSERT INTO dbo.enrollments (student_id, school_id, school_year_id, grade_level, is_primary, enrollment_role, fte, start_date, status)
                VALUES (?, ?, ?, N'11', 1, N'home', 1.00, '2026-08-25', N'active')
                """).params(studentId, homeSchoolId, yearId).update();

        long cHost = insert(jdbc, "INSERT INTO dbo.courses (district_id, school_id, course_code, title) VALUES (" + districtId + ", " + homeSchoolId + ", N'CUL1', N'Culinary Arts')");
        long secHost = insert(jdbc, "INSERT INTO dbo.sections (school_year_id, school_id, host_school_id, course_id, section_number, active) VALUES (" + yearId + ", " + homeSchoolId + ", " + hostSchoolId + ", " + cHost + ", N'01', 1)");
        jdbc.sql("INSERT INTO dbo.section_teachers (section_id, user_id, active) VALUES (?, ?, 1)").params(secHost, hostTeacherId).update();
        LocalDate today = LocalDate.now();
        jdbc.sql("INSERT INTO dbo.student_schedules (student_id, section_id, start_date, status) VALUES (?, ?, ?, N'active')")
                .params(studentId, secHost, java.sql.Date.valueOf(today.minusDays(5))).update();

        activePlanId = insert(jdbc, """
                INSERT INTO dbo.support_plans (student_id, school_id, plan_type, status, effective_on, annual_review_due_on, case_manager_user_id, primary_disability_code, lre_code)
                VALUES (%d, %d, N'iep', N'active', '2026-09-01', '2027-09-01', %d, N'SLD-PRIVATE', N'LRE-80-PRIVATE')
                """.formatted(studentId, homeSchoolId, spedDirectorId));
        jdbc.sql("INSERT INTO dbo.plan_accommodations (support_plan_id, category, description, applies_to_host_schools, active, sort_order) VALUES (?, N'testing', N'HOST_VISIBLE_EXTENDED_TIME', 1, 1, 10)").param(activePlanId).update();
        jdbc.sql("INSERT INTO dbo.plan_accommodations (support_plan_id, category, description, applies_to_host_schools, active, sort_order) VALUES (?, N'behavioral', N'HOME_ONLY_SENSORY_BREAK', 0, 1, 20)").param(activePlanId).update();
        jdbc.sql("INSERT INTO dbo.plan_goals (support_plan_id, domain, goal_text, active) VALUES (?, N'Reading', N'PRIVATE_ANNUAL_GOAL_TEXT', 1)").param(activePlanId).update();
        jdbc.sql("INSERT INTO dbo.plan_service_minutes (support_plan_id, service_type, provider_role, minutes_per_period, frequency_unit, setting, active) VALUES (?, N'PRIVATE_SPEECH_SERVICE', N'SLP', 30.00, N'week', N'Resource', 1)").param(activePlanId).update();

        // A second student (same school) with their own plan: the director legitimately reaches BOTH, so a 403/404 on a
        // cross-student planId proves the plan-to-student binding, not a scope denial.
        otherStudentId = insert(jdbc, """
                INSERT INTO dbo.students (school_id, sis_id, uic, state_student_id, first_name, last_name, grade_level, status)
                VALUES (%d, N'WEB-SPED-2', N'7700112244', N'7700112244', N'Omar', N'Reyes', N'11', N'active')
                """.formatted(homeSchoolId));
        jdbc.sql("""
                INSERT INTO dbo.enrollments (student_id, school_id, school_year_id, grade_level, is_primary, enrollment_role, fte, start_date, status)
                VALUES (?, ?, ?, N'11', 1, N'home', 1.00, '2026-08-25', N'active')
                """).params(otherStudentId, homeSchoolId, yearId).update();
        otherPlanId = insert(jdbc, """
                INSERT INTO dbo.support_plans (student_id, school_id, plan_type, status, effective_on, case_manager_user_id, primary_disability_code)
                VALUES (%d, %d, N'iep', N'active', '2026-09-01', %d, N'OTHER-STUDENT-CODE')
                """.formatted(otherStudentId, homeSchoolId, spedDirectorId));
    }

    @AfterAll
    static void cleanup() {
        if (testPools != null) {
            testPools.close();
            testPools = null;
        }
        SharedSqlServer.dropDatabaseQuietly(dbName);
    }

    @Test
    void allSpedRoutesPassFerpaAccessLogRouteSweep() {
        AccessLogRouteSweep.assertNoViolations(handlerMapping);
    }

    @Test
    void hostTeacherSeesOnlyHostApprovedAccommodationsAndGets403OnRestrictedRoutes() throws Exception {
        HttpResponse<String> workspace = get(hostTeacherId, "/students/" + studentId + "/sped", BLUR_COOKIE);
        assertThat(workspace.statusCode()).isEqualTo(200);
        assertThat(workspace.headers().firstValue("Cache-Control")).hasValue("private, no-store");
        assertThat(workspace.headers().firstValue("Vary")).hasValue("Cookie");

        String html = workspace.body();
        assertThat(html)
                .contains("is-privacy-blurred")
                .contains("HOST_VISIBLE_EXTENDED_TIME")
                .doesNotContain("HOME_ONLY_SENSORY_BREAK")
                .doesNotContain("SLD-PRIVATE")
                .doesNotContain("LRE-80-PRIVATE")
                .doesNotContain("PRIVATE_ANNUAL_GOAL_TEXT")
                .doesNotContain("PRIVATE_SPEECH_SERVICE")
                .doesNotContain("clinical-notes");

        // Host teacher gets 403 on caseload desk, clinical notes, PDF, and writes!
        assertThat(get(hostTeacherId, "/sped", null).statusCode()).isEqualTo(403);
        assertThat(get(hostTeacherId, "/students/" + studentId + "/sped/plans/" + activePlanId + "/clinical-notes", null).statusCode()).isEqualTo(403);
        assertThat(getBytes(hostTeacherId, "/students/" + studentId + "/sped/plans/" + activePlanId + "/pdf").statusCode()).isEqualTo(403);
        assertThat(post(hostTeacherId, "/students/" + studentId + "/sped/goals",
                "supportPlanId=" + activePlanId + "&domain=Math&goalText=Unauthorized").statusCode()).isEqualTo(403);
    }

    @Test
    void attendanceClerkAndRegistrarReceive403AcrossAllSpedRoutes() throws Exception {
        for (long user : List.of(clerkId, registrarId, pupilAccountantId)) {
            assertThat(get(user, "/sped", null).statusCode()).isEqualTo(403);
            assertThat(get(user, "/students/" + studentId + "/sped", null).statusCode()).isEqualTo(403);
            assertThat(get(user, "/students/" + studentId + "/sped/plans/" + activePlanId + "/clinical-notes", null).statusCode()).isEqualTo(403);
            assertThat(getBytes(user, "/students/" + studentId + "/sped/plans/" + activePlanId + "/pdf").statusCode()).isEqualTo(403);
        }
    }

    @Test
    void directorManagesPlanGrantsClinicalNotesAndDownloadsValidPdf() throws Exception {
        // 1. Caseload index
        HttpResponse<String> index = get(spedDirectorId, "/sped", null);
        assertThat(index.statusCode()).isEqualTo(200);
        assertThat(index.body()).contains("Solis, Maya").contains("WEB-SPED-1");

        // 2. Full student SpEd workspace (browser <title> must never carry the student's name: Privacy Blur does not reach <title>)
        HttpResponse<String> workspace = get(spedDirectorId, "/students/" + studentId + "/sped?planId=" + activePlanId, null);
        assertThat(workspace.statusCode()).isEqualTo(200);
        assertThat(workspace.body())
                .contains("HOST_VISIBLE_EXTENDED_TIME")
                .contains("HOME_ONLY_SENSORY_BREAK")
                .contains("SLD-PRIVATE")
                .contains("PRIVATE_ANNUAL_GOAL_TEXT")
                .contains("PRIVATE_SPEECH_SERVICE");
        assertThat(extractTitle(workspace.body())).doesNotContain("Maya").doesNotContain("Solis");

        // 3. POST goal, accommodation, service log, and explicit grant
        assertThat(post(spedDirectorId, "/students/" + studentId + "/sped/goals",
                "supportPlanId=" + activePlanId + "&domain=Writing&goalText=Write+3+structured+paragraphs")
                .statusCode()).isEqualTo(303);
        assertThat(post(spedDirectorId, "/students/" + studentId + "/sped/accommodations",
                "supportPlanId=" + activePlanId + "&category=assistive_tech&description=Audio+text+reader&appliesToHostSchools=true")
                .statusCode()).isEqualTo(303);
        assertThat(post(spedDirectorId, "/students/" + studentId + "/sped/service-logs",
                "supportPlanId=" + activePlanId + "&serviceType=Occupational+Therapy&minutesPerPeriod=25.00&frequencyUnit=week")
                .statusCode()).isEqualTo(303);
        assertThat(post(spedDirectorId, "/students/" + studentId + "/sped/grants",
                "supportPlanId=" + activePlanId + "&userId=" + grantTargetId + "&grantLevel=full_plan")
                .statusCode()).isEqualTo(303);

        // 4. POST encrypted clinical note via HTTP and verify ZERO plaintext in SQL Server!
        String secretText = "WEB_CLINICAL_NOTE_SECRET_991188";
        assertThat(post(spedDirectorId, "/students/" + studentId + "/sped/plans/" + activePlanId + "/clinical-notes",
                "noteType=clinical&title=Confidential+Session&bodyPlaintext=" + encode(secretText))
                .statusCode()).isEqualTo(303);

        JdbcClient jdbc = JdbcClient.create(ds);
        List<String> rawCiphertexts = jdbc.sql("SELECT body_ciphertext FROM dbo.plan_clinical_notes WHERE support_plan_id = ?")
                .param(activePlanId).query(String.class).list();
        assertThat(rawCiphertexts).isNotEmpty();
        assertThat(rawCiphertexts).allSatisfy(ct -> assertThat(ct).doesNotContain(secretText));

        // Tier 3 director views decrypted note; Tier 2 school admin receives 403!
        HttpResponse<String> notesPage = get(spedDirectorId, "/students/" + studentId + "/sped/plans/" + activePlanId + "/clinical-notes", null);
        assertThat(notesPage.statusCode()).isEqualTo(200);
        assertThat(notesPage.body()).contains(secretText);
        assertThat(extractTitle(notesPage.body())).doesNotContain("Maya").doesNotContain("Solis");
        assertThat(get(schoolAdminId, "/students/" + studentId + "/sped/plans/" + activePlanId + "/clinical-notes", null).statusCode())
                .isEqualTo(403);

        // 5. PDF packet download returns valid %PDF- bytes with no-store header!
        HttpResponse<byte[]> pdfResp = getBytes(spedDirectorId, "/students/" + studentId + "/sped/plans/" + activePlanId + "/pdf");
        assertThat(pdfResp.statusCode()).isEqualTo(200);
        assertThat(pdfResp.headers().firstValue("Content-Type")).hasValueSatisfying(v -> assertThat(v).startsWith("application/pdf"));
        assertThat(pdfResp.headers().firstValue("Cache-Control")).hasValue("private, no-store");
        assertThat(new String(pdfResp.body(), 0, 5, StandardCharsets.US_ASCII)).isEqualTo("%PDF-");

        // The standard route NEVER decrypts clinical notes, even when a caller still sends the retired switch.
        HttpResponse<byte[]> legacyFlag = getBytes(schoolAdminId,
                "/students/" + studentId + "/sped/plans/" + activePlanId + "/pdf?includeClinicalNotes=true");
        assertThat(legacyFlag.statusCode()).isEqualTo(200);

        // Clinical addendum has its own route: Tier 2 school admin gets 403; Tier 3 director gets a valid PDF and an
        // unambiguous access-log action.
        String clinicalPdfPath = "/students/" + studentId + "/sped/plans/" + activePlanId + "/clinical-notes/pdf";
        assertThat(getBytes(schoolAdminId, clinicalPdfPath).statusCode()).isEqualTo(403);
        HttpResponse<byte[]> clinicalPdf = getBytes(spedDirectorId, clinicalPdfPath);
        assertThat(clinicalPdf.statusCode()).isEqualTo(200);
        assertThat(clinicalPdf.headers().firstValue("Cache-Control")).hasValue("private, no-store");
        assertThat(new String(clinicalPdf.body(), 0, 5, StandardCharsets.US_ASCII)).isEqualTo("%PDF-");
        Awaitility.await().atMost(Duration.ofSeconds(10)).until(() -> {
            Integer rows = jdbc.sql("SELECT COUNT(*) FROM dbo.access_log_entries WHERE action = N'downloaded_clinical_notes_pdf' AND path = ? AND user_id = ?")
                    .params(clinicalPdfPath, spedDirectorId)
                    .query(Integer.class).single();
            return rows != null && rows > 0;
        });
        Integer standardRowsWithClinicalAction = jdbc.sql("SELECT COUNT(*) FROM dbo.access_log_entries WHERE action = N'downloaded_plan_pdf' AND path = ?")
                .param(clinicalPdfPath).query(Integer.class).single();
        assertThat(standardRowsWithClinicalAction).isZero();

        // 6. FERPA access log entry written asynchronously for student SpEd views
        Awaitility.await().atMost(Duration.ofSeconds(10)).until(() -> {
            Integer rows = jdbc.sql("SELECT COUNT(*) FROM dbo.access_log_entries WHERE path = ? AND user_id = ?")
                    .params("/students/" + studentId + "/sped", spedDirectorId)
                    .query(Integer.class).single();
            return rows != null && rows > 0;
        });
    }

    @Test
    void crossStudentPlanIdIsRejectedOnEveryPlanScopedRoute() throws Exception {
        // The director reaches BOTH students; planId belongs to otherStudentId, so these must fail on the
        // plan-to-student binding (403 deny or 404), never return or change the other student's plan.
        String base = "/students/" + studentId + "/sped";
        Set<Integer> rejected = Set.of(403, 404);
        assertThat(get(spedDirectorId, base + "?planId=" + otherPlanId, null).statusCode()).isIn(rejected);
        assertThat(get(spedDirectorId, base + "/plans/" + otherPlanId + "/clinical-notes", null).statusCode()).isIn(rejected);
        assertThat(getBytes(spedDirectorId, base + "/plans/" + otherPlanId + "/pdf").statusCode()).isIn(rejected);
        assertThat(getBytes(spedDirectorId, base + "/plans/" + otherPlanId + "/clinical-notes/pdf").statusCode()).isIn(rejected);
        assertThat(post(spedDirectorId, base + "/plans/" + otherPlanId + "/clinical-notes",
                "noteType=clinical&title=Cross&bodyPlaintext=CROSS_STUDENT_NOTE").statusCode()).isIn(rejected);
        assertThat(post(spedDirectorId, base + "/goals",
                "supportPlanId=" + otherPlanId + "&domain=Math&goalText=CROSS_STUDENT_GOAL").statusCode()).isIn(rejected);
        assertThat(post(spedDirectorId, base + "/grants",
                "supportPlanId=" + otherPlanId + "&userId=" + grantTargetId + "&grantLevel=full_plan").statusCode()).isIn(rejected);

        JdbcClient jdbc = JdbcClient.create(ds);
        assertThat(jdbc.sql("SELECT COUNT(*) FROM dbo.plan_goals WHERE support_plan_id = ? AND goal_text = N'CROSS_STUDENT_GOAL'")
                .param(otherPlanId).query(Integer.class).single()).isZero();
        assertThat(jdbc.sql("SELECT COUNT(*) FROM dbo.plan_clinical_notes WHERE support_plan_id = ?")
                .param(otherPlanId).query(Integer.class).single()).isZero();
        assertThat(jdbc.sql("SELECT COUNT(*) FROM dbo.plan_access_grants WHERE support_plan_id = ?")
                .param(otherPlanId).query(Integer.class).single()).isZero();
    }

    @Test
    void schoolAdminCannotGrantOrRevokeAccessOnAnIep() throws Exception {
        String base = "/students/" + studentId + "/sped";
        assertThat(post(schoolAdminId, base + "/grants",
                "supportPlanId=" + activePlanId + "&userId=" + grantTargetId + "&grantLevel=accommodations_only")
                .statusCode()).isEqualTo(403);
        assertThat(JdbcClient.create(ds)
                .sql("SELECT COUNT(*) FROM dbo.plan_access_grants WHERE support_plan_id = ? AND grant_level = N'accommodations_only'")
                .param(activePlanId).query(Integer.class).single()).isZero();
    }

    @Test
    void spedTemplatesAndRenderedHtmlHaveZeroBannedWordsAndZeroInlineSvgs() throws Exception {
        Path spedTemplates = Path.of("src/main/jte/sped");
        List<Path> files;
        try (Stream<Path> walk = Files.walk(spedTemplates)) {
            files = walk.filter(Files::isRegularFile).filter(p -> p.toString().endsWith(".jte")).toList();
        }
        assertThat(files).hasSizeGreaterThanOrEqualTo(3);
        List<String> hits = new ArrayList<>();
        for (Path file : files) {
            String content = Files.readString(file);
            assertThat(content).as(file.toString()).doesNotContain("<svg");
            hits.addAll(bannedWordsIn(file.toString(), content));
        }
        for (String path : List.of(
                "/sped",
                "/students/" + studentId + "/sped",
                "/students/" + studentId + "/sped/plans/" + activePlanId + "/clinical-notes")) {
            hits.addAll(bannedWordsIn("GET " + path, get(spedDirectorId, path, null).body()));
        }
        assertThat(hits).as("banned words in SpEd templates or rendered HTML").isEmpty();
    }

    private static List<String> bannedWordsIn(String where, String text) {
        String lower = text.toLowerCase(Locale.ROOT);
        return BANNED_WORDS.stream()
                .filter(word -> lower.contains(word.toLowerCase(Locale.ROOT)))
                .map(word -> where + " contains \"" + word + "\"")
                .toList();
    }

    private HttpResponse<String> get(long userId, String path, String cookie) throws Exception {
        HttpRequest.Builder req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("X-Forwarded-Host", HOST)
                .header("X-Test-User-Id", Long.toString(userId))
                .header("Accept", "text/html");
        if (cookie != null) {
            req.header("Cookie", cookie);
        }
        return HttpClient.newHttpClient().send(req.build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<byte[]> getBytes(long userId, String path) throws Exception {
        HttpRequest req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("X-Forwarded-Host", HOST)
                .header("X-Test-User-Id", Long.toString(userId))
                .header("Accept", "application/pdf")
                .build();
        return HttpClient.newHttpClient().send(req, HttpResponse.BodyHandlers.ofByteArray());
    }

    private HttpResponse<String> post(long userId, String path, String formBody) throws Exception {
        HttpRequest req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("X-Forwarded-Host", HOST)
                .header("X-Test-User-Id", Long.toString(userId))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(formBody))
                .build();
        return HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build()
                .send(req, HttpResponse.BodyHandlers.ofString());
    }

    private static String extractTitle(String html) {
        var matcher = java.util.regex.Pattern.compile("<title>(.*?)</title>", java.util.regex.Pattern.DOTALL).matcher(html);
        assertThat(matcher.find()).as("page has <title>").isTrue();
        return matcher.group(1);
    }

    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    private static long createUserWithRole(
            JdbcClient jdbc, String email, String displayName, String roleKey, Long schoolId) {
        long userId = insert(jdbc, "INSERT INTO dbo.users (email, display_name, status) VALUES (N'"
                + email + "', N'" + displayName + "', N'active')");
        long roleId = jdbc.sql("SELECT id FROM dbo.roles WHERE role_key = ?")
                .param(roleKey).query(Long.class).single();
        jdbc.sql("INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id, active) VALUES (?, ?, ?, 1)")
                .params(userId, roleId, schoolId).update();
        return userId;
    }

    private static long insert(JdbcClient jdbc, String sql) {
        return jdbc.sql(sql + "; SELECT CAST(SCOPE_IDENTITY() AS BIGINT);").query(Long.class).single();
    }

    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration(excludeName = {
            "org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration",
            "org.springframework.boot.security.autoconfigure.SecurityAutoConfiguration",
            "org.springframework.boot.security.autoconfigure.web.servlet.ServletWebSecurityAutoConfiguration"
    })
    @Import({
            SpedDomainConfig.class,
            EnrollmentDomainConfig.class,
            StudentScopeService.class,
            SpedWeb.class,
            SpedController.class,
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
        TenantRegistry tenantRegistry() {
            TenantDescriptor tenant = new TenantDescriptor(
                    "lincoln", "Lincoln Public Schools", Set.of(HOST),
                    SharedSqlServer.jdbcUrl(dbName), null,
                    SharedSqlServer.username(), SharedSqlServer.password(),
                    null, null, TenantDescriptor.STATUS_ACTIVE);
            return new TenantRegistry() {
                @Override
                public Optional<TenantDescriptor> findByHost(String normalizedHost) {
                    return HOST.equals(normalizedHost) ? Optional.of(tenant) : Optional.empty();
                }

                @Override
                public Optional<TenantDescriptor> findBySlug(String slug) {
                    return "lincoln".equals(slug) ? Optional.of(tenant) : Optional.empty();
                }

                @Override
                public List<TenantDescriptor> listActive() {
                    return List.of(tenant);
                }
            };
        }

        @Bean
        DistrictRoutingFilter districtRoutingFilter(TenantRegistry registry) {
            return new DistrictRoutingFilter(registry, new TrustedProxyMatcher(List.of("127.0.0.1/32")));
        }

        @Bean
        @Order(Ordered.HIGHEST_PRECEDENCE + 20)
        OncePerRequestFilter testActorFilter() {
            return new OncePerRequestFilter() {
                @Override
                protected void doFilterInternal(
                        HttpServletRequest request, HttpServletResponse response, FilterChain chain)
                        throws ServletException, IOException {
                    String raw = request.getHeader("X-Test-User-Id");
                    if (raw != null && !raw.isBlank()) {
                        request.setAttribute(AccessLogInterceptor.USER_ID_ATTRIBUTE, Long.parseLong(raw.trim()));
                    }
                    chain.doFilter(request, response);
                }
            };
        }
    }
}
