package org.hydrogen.web.classes;

import static org.assertj.core.api.Assertions.assertThat;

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
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

/**
 * End-to-end Spring MVC + Spring Security (CSRF + OTP) + JTE + real SQL Server tests for Track U3
 * ({@link ClassWorkspaceController}, {@link ClassWorkspaceService}, shared {@code class_header.jte} &amp;
 * {@code class_pivots.jte}, and {@code class_workspace.css}).
 */
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@SpringBootTest(
        classes = ClassWorkspaceWebTest.TestApp.class,
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "spring.flyway.enabled=false",
            "spring.main.banner-mode=off",
            "hydrogen.auth.session.secure-cookie=false",
            "hydrogen.auth.otp.max-per-email=50",
            "hydrogen.auth.otp.max-per-ip=100",
            "spring.autoconfigure.exclude=org.springframework.boot.session.jdbc.autoconfigure.JdbcSessionAutoConfiguration"
        })
class ClassWorkspaceWebTest {

    private static final String HOST = "cls-u3.test";
    private static final String MASTER_KEY = Base64.getEncoder().encodeToString(
            "0123456789abcdef0123456789abcdef".getBytes(StandardCharsets.US_ASCII));
    static final Map<String, String> OTP_CODES = new ConcurrentHashMap<>();

    private static final List<String> BANNED_WORDS = List.of(
            "power" + "school",
            "mis" + "tar",
            "sky" + "ward",
            "infinite " + "campus",
            "syn" + "ergy",
            "aer" + "ies",
            "met" + "ro",
            "share" + "point",
            "off" + "ice",
            "win" + "dows");

    private static String dbName;
    private static String dbOps;
    private static TenantPoolManager testPools;
    private static JdbcClient jdbc;

    private static long section1;
    private static long section2;
    private static long student1;
    private static long teacherA;

    @Value("${local.server.port}")
    int port;

    @Autowired
    RequestMappingHandlerMapping handlerMapping;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("hydrogen.auth.secret-key", () -> MASTER_KEY);
    }

    @BeforeAll
    static void migrateAndSeed() throws SQLException {
        dbName = SharedSqlServer.createDatabase("cls_u3_web");
        dbOps = SharedSqlServer.createDatabase("cls_u3_ops");
        HydrogenMigrator migrator = new HydrogenMigrator();
        migrator.migrateAllDistricts(List.of(district()), 1);
        migrator.migrateOps(new DriverManagerDataSource(
                SharedSqlServer.jdbcUrl(dbOps), SharedSqlServer.username(), SharedSqlServer.password()));

        DriverManagerDataSource ds = new DriverManagerDataSource(
                SharedSqlServer.jdbcUrl(dbName), SharedSqlServer.username(), SharedSqlServer.password());
        jdbc = JdbcClient.create(ds);

        long distId = insert("INSERT INTO dbo.districts (slug, name) VALUES (N'cls-u3', N'Alder District')");
        long school = insert("INSERT INTO dbo.schools (district_id, name) VALUES (" + distId + ", N'Alder Ridge High')");
        long schoolYear = insert("INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) "
                + "VALUES (N'2026-27', '2026-08-25', '2027-06-12', 1)");
        long termS1 = insert("INSERT INTO dbo.terms (school_year_id, name, starts_on, ends_on, code, is_current) "
                + "VALUES (" + schoolYear + ", N'Semester 1', '2026-09-01', '2027-01-20', N'S1', 1)");
        long periodQ1 = insert("INSERT INTO dbo.grading_periods (school_year_id, term_id, code, name, starts_on, ends_on) "
                + "VALUES (" + schoolYear + ", " + termS1 + ", N'Q1', N'Quarter 1', '2026-09-01', '2026-11-06')");
        long bell = insert("INSERT INTO dbo.bell_schedules (school_id, school_year_id, name, is_default) "
                + "VALUES (" + school + ", " + schoolYear + ", N'Regular', 1)");
        long p1 = insert("INSERT INTO dbo.bell_periods (bell_schedule_id, period_number, code, name, starts_at, ends_at, instructional_minutes, is_attendance_period, sort_order) "
                + "VALUES (" + bell + ", 1, N'P1', N'Period 1', '08:00:00', '08:50:00', 50, 1, 10)");
        long p2 = insert("INSERT INTO dbo.bell_periods (bell_schedule_id, period_number, code, name, starts_at, ends_at, instructional_minutes, is_attendance_period, sort_order) "
                + "VALUES (" + bell + ", 2, N'P2', N'Period 2', '08:55:00', '09:45:00', 50, 1, 20)");

        long engCourse = insert("INSERT INTO dbo.courses (district_id, school_id, course_code, title, credits) "
                + "VALUES (" + distId + ", " + school + ", N'ENG101', N'English 10', 1.00)");
        long algCourse = insert("INSERT INTO dbo.courses (district_id, school_id, course_code, title, credits) "
                + "VALUES (" + distId + ", " + school + ", N'ALG101', N'Algebra 1', 1.00)");

        section1 = insert("INSERT INTO dbo.sections (school_year_id, term_id, school_id, course_id, bell_period_id, section_number, room, active) "
                + "VALUES (" + schoolYear + ", " + termS1 + ", " + school + ", " + engCourse + ", " + p1 + ", N'01', N'204', 1)");
        section2 = insert("INSERT INTO dbo.sections (school_year_id, term_id, school_id, course_id, bell_period_id, section_number, room, active) "
                + "VALUES (" + schoolYear + ", " + termS1 + ", " + school + ", " + algCourse + ", " + p2 + ", N'02', N'118', 1)");

        teacherA = insert("INSERT INTO dbo.users (email, display_name) VALUES (N'teacher-a@clsu3.test', N'Jordan Teacher')");
        long teacherB = insert("INSERT INTO dbo.users (email, display_name) VALUES (N'teacher-b@clsu3.test', N'Other Teacher')");
        assignRole(teacherA, "teacher", school);
        assignRole(teacherB, "teacher", school);

        jdbc.sql("INSERT INTO dbo.section_teachers (section_id, user_id, teacher_role, starts_on, active) VALUES (?, ?, N'primary', '2025-08-25', 1)")
                .params(section1, teacherA).update();
        jdbc.sql("INSERT INTO dbo.section_teachers (section_id, user_id, teacher_role, starts_on, active) VALUES (?, ?, N'primary', '2025-08-25', 1)")
                .params(section2, teacherA).update();

        student1 = insert("INSERT INTO dbo.students (school_id, sis_id, state_student_id, first_name, last_name, birth_date, grade_level, status) "
                + "VALUES (" + school + ", N'CLS-1001', N'9900112233', N'Maya', N'Quillfeather', '2011-04-15', N'10', N'active')");
        long enrollment1 = insert("INSERT INTO dbo.enrollments (student_id, school_id, school_year_id, grade_level, start_date, status, is_primary, enrollment_role, fte) "
                + "VALUES (" + student1 + ", " + school + ", " + schoolYear + ", N'10', '2026-08-25', N'active', 1, N'home', 1.00)");
        jdbc.sql("INSERT INTO dbo.student_schedules (student_id, section_id, enrollment_id, start_date, seat_number, status) VALUES (?, ?, ?, '2026-08-25', N'B2', N'active')")
                .params(student1, section1, enrollment1).update();

        long guardian1 = insert("INSERT INTO dbo.guardians (first_name, last_name, email, phone_mobile) "
                + "VALUES (N'Elena', N'Quillfeather', N'elena@example.test', N'555-0101')");
        jdbc.sql("INSERT INTO dbo.student_guardians (student_id, guardian_id, relationship, emergency_priority) VALUES (?, ?, N'Mother', 1)")
                .params(student1, guardian1).update();

        long assignment1 = insert("INSERT INTO dbo.assignments (section_id, grading_period_id, title, points_possible, published) "
                + "VALUES (" + section1 + ", " + periodQ1 + ", N'Narrative Essay', 25.00, 1)");
        jdbc.sql("INSERT INTO dbo.gradebook_scores (assignment_id, student_id, status_code, recorded_by_user_id) VALUES (?, ?, N'missing', ?)")
                .params(assignment1, student1, teacherA).update();

        long planId = insert("INSERT INTO dbo.support_plans (student_id, school_id, plan_type, status) "
                + "VALUES (" + student1 + ", " + school + ", N'iep', N'active')");
        jdbc.sql("INSERT INTO dbo.plan_accommodations (support_plan_id, category, description, active, sort_order) "
                + "VALUES (?, N'testing', N'Extended time on assessments', 1, 10)")
                .params(planId).update();
        jdbc.sql("""
                INSERT INTO dbo.health_alerts
                    (student_id, school_id, alert_category, severity, chip_label, compact_chip_label, action_summary, active)
                VALUES (?, ?, N'severe_allergy', N'life_threatening', N'Severe Allergy', N'EpiPen', N'Follow action plan.', 1)
                """).params(student1, school).update();
        jdbc.sql("""
                INSERT INTO dbo.student_el_profiles
                    (student_id, school_id, home_language_code, primary_language_code, el_status)
                VALUES (?, ?, N'spa', N'spa', N'active_el')
                """).params(student1, school).update();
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
    void everyClassWorkspaceRouteHasAnAuditDecision() {
        assertThat(AccessLogRouteSweep.protectedHandlerCount(handlerMapping)).isGreaterThanOrEqualTo(9);
        AccessLogRouteSweep.assertNoViolations(handlerMapping);
    }

    @Test
    void classesHubAndSectionEntryRenderCleanlyWithNoStoreAndSingleH1() throws Exception {
        Browser browser = new Browser("198.51.100.11");
        browser.signInWithOtp("teacher-a@clsu3.test");

        HttpResponse<String> hub = browser.get("/classes");
        assertThat(hub.statusCode()).isEqualTo(200);
        assertNoStoreHeaders(hub);
        String html = hub.body();
        assertSingleH1("/classes", html);
        assertThat(html).contains("My Classes").contains("English 10").contains("Algebra 1");
        assertThat(html).contains("/attendance/sections/" + section1)
                .contains("/attendance/sections/" + section1 + "/seating")
                .contains("/gradebook/sections/" + section1)
                .contains("/classes/" + section1 + "/roster");
        assertHtmlHygiene("/classes", html);

        HttpResponse<String> redirect = browser.get("/classes/" + section1);
        assertThat(redirect.statusCode()).isEqualTo(303);
        assertThat(redirect.headers().firstValue("Location")).hasValue("/attendance/sections/" + section1);
    }

    @Test
    void rosterEnforcesSmartBoardSafePrivacyDeskModeAndPrivacyBlurLock() throws Exception {
        Browser teacher = new Browser("198.51.100.12");
        teacher.signInWithOtp("teacher-a@clsu3.test");

        // 1. Default Smart-Board Safe view: hides individual IEP/504/Health/EL support flags
        HttpResponse<String> safeResp = teacher.get("/classes/" + section1 + "/roster");
        assertThat(safeResp.statusCode()).isEqualTo(200);
        assertNoStoreHeaders(safeResp);
        String safeHtml = safeResp.body();
        assertSingleH1("/classes/{id}/roster default", safeHtml);
        assertThat(safeHtml).contains("data-cls-picker")
                .contains("/classes/switch?sectionId=" + section2 + "&amp;tab=roster")
                .contains("Smart-Board Safe: ON")
                .contains("Maya Quillfeather")
                .contains("CLS-1001")
                .contains("9900112233")
                .contains("04/15/2011")
                .contains("Elena Quillfeather");
        assertThat(safeHtml).doesNotContain("data-cls-support-flags")
                .doesNotContain("data-cls-flag=\"iep\"")
                .doesNotContain("data-cls-flag=\"health\"")
                .doesNotContain("data-cls-flag=\"el\"")
                .doesNotContain("Extended time on assessments");
        assertHtmlHygiene("/classes/{id}/roster default", safeHtml);

        // 2. ?deskMode=1 WITH Privacy Blur cookie: server forces Desk Mode OFF
        teacher.setCookie(PrivacyBlurFilter.COOKIE_NAME, PrivacyBlurFilter.BLURRED_VALUE);
        HttpResponse<String> blurResp = teacher.get("/classes/" + section1 + "/roster?deskMode=1");
        assertThat(blurResp.statusCode()).isEqualTo(200);
        String blurHtml = blurResp.body();
        assertSingleH1("/classes/{id}/roster blurred", blurHtml);
        assertThat(blurHtml).contains("data-cls-desk-locked")
                .contains("Privacy Mode active")
                .doesNotContain("data-cls-support-flags")
                .doesNotContain("Extended time on assessments");
        teacher.clearCookie(PrivacyBlurFilter.COOKIE_NAME);

        // 3. ?deskMode=1 WITHOUT Privacy Blur cookie: reveals authorized support flags + receipts link
        HttpResponse<String> deskResp = teacher.get("/classes/" + section1 + "/roster?deskMode=1");
        assertThat(deskResp.statusCode()).isEqualTo(200);
        String deskHtml = deskResp.body();
        assertSingleH1("/classes/{id}/roster deskMode", deskHtml);
        assertThat(deskHtml).contains("Private Desk Mode: ON")
                .contains("data-cls-desk-banner")
                .contains("data-cls-support-flags")
                .contains("data-cls-flag=\"iep\"")
                .contains("data-cls-flag=\"health\"")
                .contains("data-cls-flag=\"el\"")
                .contains("Extended time on assessments")
                .contains("/students/" + student1 + "/record")
                .contains("/sped/accommodations/my-receipts");
        assertHtmlHygiene("/classes/{id}/roster deskMode", deskHtml);

        // 4. Unauthorized teacher receives 403; unknown section receives 404
        Browser other = new Browser("198.51.100.13");
        other.signInWithOtp("teacher-b@clsu3.test");
        assertThat(other.get("/classes/" + section1 + "/roster").statusCode()).isEqualTo(403);
        assertThat(teacher.get("/classes/999999/roster").statusCode()).isEqualTo(404);
    }

    @Test
    void subBinderGetAndPostEnforceCsrfAndPersist() throws Exception {
        Browser teacher = new Browser("198.51.100.14");
        teacher.signInWithOtp("teacher-a@clsu3.test");

        HttpResponse<String> getResp = teacher.get("/classes/" + section1 + "/sub-binder");
        assertThat(getResp.statusCode()).isEqualTo(200);
        assertNoStoreHeaders(getResp);
        assertSingleH1("/classes/{id}/sub-binder", getResp.body());
        assertHtmlHygiene("/classes/{id}/sub-binder", getResp.body());
        String csrf = extractCsrf(getResp.body());

        // POST without CSRF token must be rejected 403
        HttpResponse<String> noCsrf = teacher.postForm("/classes/" + section1 + "/sub-binder", Map.of(
                "emergencyPlanNotes", "Backup folder in top drawer",
                "roomRoutines", "Bell ringer on whiteboard",
                "reliableHelpers", "Maya and Sam",
                "neighborContact", "Ms. Patel, Room 206"));
        assertThat(noCsrf.statusCode()).isEqualTo(403);

        // POST with valid CSRF token succeeds 303 and persists
        Map<String, String> payload = new LinkedHashMap<>();
        payload.put("_csrf", csrf);
        payload.put("emergencyPlanNotes", "Backup folder in top drawer");
        payload.put("roomRoutines", "Bell ringer on whiteboard");
        payload.put("reliableHelpers", "Maya and Sam");
        payload.put("neighborContact", "Ms. Patel, Room 206");
        HttpResponse<String> okPost = teacher.postForm("/classes/" + section1 + "/sub-binder", payload);
        assertThat(okPost.statusCode()).isEqualTo(303);
        assertThat(okPost.headers().firstValue("Location")).hasValue("/classes/" + section1 + "/sub-binder");

        HttpResponse<String> afterGet = teacher.get("/classes/" + section1 + "/sub-binder");
        assertThat(afterGet.statusCode()).isEqualTo(200);
        assertThat(afterGet.body()).contains("Sub Binder saved.")
                .contains("Backup folder in top drawer")
                .contains("Bell ringer on whiteboard")
                .contains("Maya and Sam")
                .contains("Ms. Patel, Room 206");

        Integer persisted = jdbc.sql("""
                        SELECT COUNT(*)
                        FROM dbo.substitute_binders
                        WHERE section_id = ? AND plan_date IS NULL AND neighbor_contact = N'Ms. Patel, Room 206'
                        """)
                .param(section1)
                .query(Integer.class)
                .single();
        assertThat(persisted).isEqualTo(1);
    }

    @Test
    void messagesTabPrintSheetsAndClassSwitcherWorkCleanly() throws Exception {
        Browser teacher = new Browser("198.51.100.15");
        teacher.signInWithOtp("teacher-a@clsu3.test");

        // Messages & Reports tab
        HttpResponse<String> msgResp = teacher.get("/classes/" + section1 + "/messages");
        assertThat(msgResp.statusCode()).isEqualTo(200);
        assertNoStoreHeaders(msgResp);
        String msgHtml = msgResp.body();
        assertSingleH1("/classes/{id}/messages", msgHtml);
        assertThat(msgHtml).contains("/outreach/new")
                .contains("/classes/" + section1 + "/print/roster")
                .contains("/classes/" + section1 + "/print/blank-roll")
                .contains("Maya Quillfeather")
                .doesNotContain("data-cls-support-flags");
        assertHtmlHygiene("/classes/{id}/messages", msgHtml);

        // Printable Class Roster & Blank Roll Sheet (zero student names in <title>, zero support flags)
        for (String printPath : List.of(
                "/classes/" + section1 + "/print/roster",
                "/classes/" + section1 + "/print/blank-roll")) {
            HttpResponse<String> printResp = teacher.get(printPath);
            assertThat(printResp.statusCode()).as(printPath).isEqualTo(200);
            assertNoStoreHeaders(printResp);
            String printHtml = printResp.body();
            assertSingleH1(printPath, printHtml);
            String title = extractTitle(printHtml);
            assertThat(title).doesNotContain("Quillfeather").doesNotContain("Maya");
            assertThat(printHtml).contains("Maya Quillfeather")
                    .doesNotContain("Extended time on assessments")
                    .doesNotContain("data-cls-support-flags");
            assertHtmlHygiene(printPath, printHtml);
        }

        // Class Switcher tab preservation + date validation
        assertRedirect(teacher.get("/classes/switch?sectionId=" + section2 + "&tab=gradebook"),
                "/gradebook/sections/" + section2);
        assertRedirect(teacher.get("/classes/switch?sectionId=" + section2 + "&tab=roster"),
                "/classes/" + section2 + "/roster");
        assertRedirect(teacher.get("/classes/switch?sectionId=" + section2 + "&tab=sub-binder"),
                "/classes/" + section2 + "/sub-binder");
        assertRedirect(teacher.get("/classes/switch?sectionId=" + section2 + "&tab=messages"),
                "/classes/" + section2 + "/messages");
        assertRedirect(teacher.get("/classes/switch?sectionId=" + section2 + "&tab=attendance&date=2026-10-15"),
                "/attendance/sections/" + section2 + "?date=2026-10-15");
        assertRedirect(teacher.get("/classes/switch?sectionId=" + section2 + "&tab=seating&date=2026-10-15"),
                "/attendance/sections/" + section2 + "/seating?date=2026-10-15");
        assertRedirect(teacher.get("/classes/switch?sectionId=" + section2 + "&tab=attendance&date=bad-date"),
                "/attendance/sections/" + section2);

        // FERPA access_log_entries recorded asynchronously
        Awaitility.await().atMost(Duration.ofSeconds(15)).until(() -> {
            Integer rows = jdbc.sql("""
                            SELECT COUNT(*)
                            FROM dbo.access_log_entries
                            WHERE user_id = ?
                              AND action IN (N'viewed_class_roster', N'viewed_class_messages', N'printed_class_roster')
                            """)
                    .param(teacherA)
                    .query(Integer.class)
                    .single();
            return rows != null && rows >= 2;
        });
    }

    @Test
    void staticCssAndTemplatesSatisfyStrictCspIconsAndCopyHygiene() throws IOException {
        String css = Files.readString(Path.of("src/main/resources/static/css/class_workspace.css"));
        assertThat(css).doesNotContain("#")
                .doesNotContain("box-shadow")
                .doesNotContain("gradient")
                .doesNotContain("--ui-teal")
                .doesNotContain("http://")
                .doesNotContain("https://");
        assertNoBannedWords("class_workspace.css", css);

        String iconsCss = Files.readString(Path.of("src/main/resources/static/css/ui/icons.css"));
        Pattern iconPattern = Pattern.compile("icon\\(name\\s*=\\s*\"([a-z0-9_]+)\"");

        for (String name : List.of(
                "class_header.jte", "class_pivots.jte", "index.jte",
                "roster.jte", "sub_binder.jte", "messages.jte", "print_sheet.jte")) {
            String jte = Files.readString(Path.of("src/main/jte/classes", name));
            assertThat(jte).as(name).doesNotContain("style=").doesNotContain("onclick=").doesNotContain("<svg");
            assertNoBannedWords(name, jte);
            Matcher m = iconPattern.matcher(jte);
            while (m.find()) {
                String iconName = m.group(1);
                assertThat(iconsCss)
                        .as("icon %s used in %s must exist in ui/icons.css", iconName, name)
                        .contains("[data-icon=\"" + iconName + "\"]");
            }
        }
    }

    // ---- Assertions & HTTP helpers -------------------------------------------------------------------------

    private static void assertNoStoreHeaders(HttpResponse<?> resp) {
        assertThat(resp.headers().firstValue("Cache-Control")).hasValue("private, no-store");
        assertThat(resp.headers().allValues("Vary"))
                .anySatisfy(v -> assertThat(v.toLowerCase(Locale.ROOT)).contains("cookie"));
    }

    private static void assertRedirect(HttpResponse<?> resp, String expectedLocation) {
        assertThat(resp.statusCode()).isEqualTo(303);
        assertThat(resp.headers().firstValue("Location")).hasValue(expectedLocation);
    }

    private static void assertSingleH1(String where, String html) {
        long count = Pattern.compile("<h1[\\s>]").matcher(html).results().count();
        assertThat(count).as(where + " must render exactly one <h1>").isEqualTo(1L);
    }

    private static void assertHtmlHygiene(String where, String html) {
        assertThat(html).as(where + " zero inline style").doesNotContain("style=\"");
        assertThat(html).as(where + " zero inline onclick").doesNotContain("onclick=\"");
        assertThat(Pattern.compile("<script(?![^>]*\\bsrc=)", Pattern.CASE_INSENSITIVE).matcher(html).find())
                .as(where + " zero inline <script>").isFalse();
        assertNoBannedWords(where, html);
    }

    private static void assertNoBannedWords(String where, String text) {
        String lower = text.toLowerCase(Locale.ROOT);
        for (String word : BANNED_WORDS) {
            assertThat(lower).as(where + " must not contain banned term").doesNotContain(word);
        }
    }

    private static String extractCsrf(String html) {
        Matcher m = Pattern.compile("name=\"_csrf\"[^>]*value=\"([^\"]+)\"").matcher(html);
        assertThat(m.find()).as("_csrf hidden field in HTML").isTrue();
        return m.group(1);
    }

    private static String extractTitle(String html) {
        Matcher m = Pattern.compile("<title>(.*?)</title>", Pattern.DOTALL).matcher(html);
        assertThat(m.find()).as("<title> tag").isTrue();
        return m.group(1);
    }

    private final class Browser {
        private final String clientIp;
        private final HttpClient http = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();
        private final Map<String, String> cookies = new LinkedHashMap<>();

        Browser(String clientIp) {
            this.clientIp = clientIp;
        }

        void setCookie(String name, String value) {
            cookies.put(name, value);
        }

        void clearCookie(String name) {
            cookies.remove(name);
        }

        void signInWithOtp(String email) throws Exception {
            HttpResponse<String> signIn = get("/sign-in");
            assertThat(signIn.statusCode()).isEqualTo(200);
            String csrf = extractCsrf(signIn.body());

            HttpResponse<String> reqCode = postForm("/sign-in/email", Map.of("_csrf", csrf, "email", email));
            assertThat(reqCode.statusCode()).isEqualTo(200);
            String code = OTP_CODES.get(email.toLowerCase(Locale.ROOT));
            assertThat(code).isNotBlank();

            HttpResponse<String> verify = postForm("/sign-in/email/verify",
                    Map.of("_csrf", extractCsrf(reqCode.body()), "email", email, "code", code));
            assertThat(verify.statusCode()).isEqualTo(302);
        }

        HttpResponse<String> get(String path) throws Exception {
            HttpRequest.Builder req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                    .header("X-Forwarded-Host", HOST)
                    .header("X-Forwarded-For", clientIp)
                    .header("Accept", "text/html");
            addCookies(req);
            HttpResponse<String> resp = http.send(req.build(), HttpResponse.BodyHandlers.ofString());
            storeCookies(resp);
            return resp;
        }

        HttpResponse<String> postForm(String path, Map<String, String> params) throws Exception {
            StringBuilder body = new StringBuilder();
            for (Map.Entry<String, String> e : params.entrySet()) {
                if (!body.isEmpty()) {
                    body.append('&');
                }
                body.append(URLEncoder.encode(e.getKey(), StandardCharsets.UTF_8))
                        .append('=')
                        .append(URLEncoder.encode(e.getValue(), StandardCharsets.UTF_8));
            }
            HttpRequest.Builder req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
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
                req.header("Cookie", String.join("; ", cookies.entrySet().stream()
                        .map(e -> e.getKey() + "=" + e.getValue()).toList()));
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

    private static long insert(String sql) {
        return jdbc.sql(sql + "; SELECT CAST(SCOPE_IDENTITY() AS BIGINT)").query(Long.class).single();
    }

    private static void assignRole(long userId, String roleKey, long schoolId) {
        jdbc.sql("INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id) SELECT ?, id, ? FROM dbo.roles WHERE role_key = ?")
                .params(userId, schoolId, roleKey).update();
    }

    private static TenantDescriptor district() {
        return new TenantDescriptor(
                "cls-u3", "Alder District", Set.of(HOST), SharedSqlServer.jdbcUrl(dbName), null,
                SharedSqlServer.username(), SharedSqlServer.password(),
                null, null, TenantDescriptor.STATUS_ACTIVE);
    }

    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration(excludeName = "org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration")
    @Import({
        HydrogenSecurityConfig.class,
        HydrogenSessionConfig.class,
        SignInController.class,
        StudentScopeService.class,
        ClassWorkspaceService.class,
        ClassWorkspaceController.class,
        PrivacyBlurController.class,
        PrivacyBlurFilter.class,
        AccessLogWebConfig.class,
        AccessLogRepository.class
    })
    static class TestApp {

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
