package org.hydrogen.web.home;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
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
import org.hydrogen.domain.audit.AccessLogRepository;
import org.hydrogen.domain.auth.OtpDelivery;
import org.hydrogen.domain.home.HomeReachService;
import org.hydrogen.domain.home.StaffTodayService;
import org.hydrogen.domain.home.TeacherNowService;
import org.hydrogen.domain.home.TodoEngine;
import org.hydrogen.domain.roles.StudentScopeService;
import org.hydrogen.web.audit.AccessLogWebConfig;
import org.hydrogen.web.audit.AuditsStudentAccess;
import org.hydrogen.web.security.HydrogenSecurityConfig;
import org.hydrogen.web.security.HydrogenSessionConfig;
import org.hydrogen.web.security.SignInController;
import org.hydrogen.web.tenancy.DistrictRoutingFilter;
import org.hydrogen.web.tenancy.TrustedProxyMatcher;
import org.hydrogen.web.ui.PrivacyBlurController;
import org.hydrogen.web.ui.PrivacyBlurFilter;
import org.hydrogen.web.ui.RootController;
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
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.hydrogen.db.test.SharedSqlServer;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

/**
 * Smart Home end to end: the real web stack (Spring Security with sessions and CSRF, MVC, the compiled templates, the
 * district routing filter, the FERPA access log) against a real SQL Server 2022 with two schools whose To-Do counts
 * all differ. People sign in with the real email-code flow, as they do in the application.
 *
 * <p>The clock is fixed on Wednesday 2027-03-10 at 10:30 AM EST ({@code America/Detroit}, 15:30Z), inside the school
 * year and in the future, so a 24-hour snooze is still a snooze by the database's own clock and renders in the
 * district's local time zone.
 */
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@SpringBootTest(
        classes = HomeControllerTest.TestApp.class,
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "spring.flyway.enabled=false",
            "spring.main.banner-mode=off",
            "hydrogen.auth.session.secure-cookie=false",
            "hydrogen.auth.otp.max-per-email=50",
            "hydrogen.auth.otp.max-per-ip=100",
            "spring.autoconfigure.exclude=org.springframework.boot.session.jdbc.autoconfigure.JdbcSessionAutoConfiguration"
        })
class HomeControllerTest {

    private static String db;
    private static String dbOps;
    private static TenantPoolManager testPools;
    private static final String MASTER_KEY = Base64.getEncoder().encodeToString(
            "fedcba9876543210fedcba9876543210".getBytes(StandardCharsets.US_ASCII));
    private static final Clock CLOCK = Clock.fixed(Instant.parse("2027-03-10T15:30:00Z"), ZoneId.of("America/Detroit"));

    /** Words the product must never print. Compared in lower case, as the shell's own scan does. */
    private static final List<String> BANNED_WORDS = List.of(
            "PowerSchool", "MISTAR", "Skyward", "Infinite Campus", "Synergy", "Aeries", "Metro", "SharePoint", "Office",
            "Windows");

    static final Map<String, String> OTP_CODES = new ConcurrentHashMap<>();

    @Value("${local.server.port}")
    int port;

    @Autowired
    RequestMappingHandlerMapping handlerMapping;

    private static long schoolA;
    private static long schoolB;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("hydrogen.auth.secret-key", () -> MASTER_KEY);
    }

    @BeforeAll
    static void migrateAndSeed() throws Exception {
        db = SharedSqlServer.createDatabase("home_web_a");
        dbOps = SharedSqlServer.createDatabase("home_web_ops");
        HydrogenMigrator migrator = new HydrogenMigrator();
        migrator.migrateAllDistricts(List.of(district()), 2);
        migrator.migrateOps(new DriverManagerDataSource(jdbcUrl(dbOps), SharedSqlServer.username(), SharedSqlServer.password()));

        execute(db, """
                INSERT INTO dbo.districts (slug, name) VALUES (N'district-a', N'District A');
                INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) VALUES (N'2026-27', '2026-08-25', '2027-06-12', 1);
                INSERT INTO dbo.schools (district_id, name) VALUES (1, N'Alder High'), (1, N'Birch Middle');
                INSERT INTO dbo.users (email, display_name) VALUES
                    (N'admin@a.test', N'Dana Admin'), (N'reg.a@a.test', N'Riley Alder'),
                    (N'reg.b@a.test', N'Robin Birch'), (N'clerk.a@a.test', N'Casey Clerk'),
                    (N'teacher@a.test', N'Terry Teacher');
                INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id)
                    SELECT u.id, r.id, NULL FROM dbo.users u, dbo.roles r WHERE u.email = N'admin@a.test' AND r.role_key = N'district_admin';
                INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id)
                    SELECT u.id, r.id, s.id FROM dbo.users u, dbo.roles r, dbo.schools s
                    WHERE u.email = N'reg.a@a.test' AND r.role_key = N'registrar' AND s.name = N'Alder High';
                INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id)
                    SELECT u.id, r.id, s.id FROM dbo.users u, dbo.roles r, dbo.schools s
                    WHERE u.email = N'reg.b@a.test' AND r.role_key = N'registrar' AND s.name = N'Birch Middle';
                INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id)
                    SELECT u.id, r.id, s.id FROM dbo.users u, dbo.roles r, dbo.schools s
                    WHERE u.email = N'clerk.a@a.test' AND r.role_key = N'attendance_clerk' AND s.name = N'Alder High';
                INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id)
                    SELECT u.id, r.id, s.id FROM dbo.users u, dbo.roles r, dbo.schools s
                    WHERE u.email = N'teacher@a.test' AND r.role_key = N'teacher' AND s.name = N'Alder High';
                -- Allow email OTP sign-in for privileged test fixtures (V063 defaults require_mfa_for_privileged = 1).
                UPDATE dbo.district_passkey_policies SET require_mfa_for_privileged = 0 WHERE id = 1;
                """);
        schoolA = queryLong("SELECT id FROM dbo.schools WHERE name = N'Alder High'");
        schoolB = queryLong("SELECT id FROM dbo.schools WHERE name = N'Birch Middle'");
        execute(db, """
                INSERT INTO dbo.courses (district_id, course_code, title) VALUES (1, N'ALG', N'Algebra Quillcourse');
                INSERT INTO dbo.bell_schedules (school_id, school_year_id, name, is_default) VALUES (%1$d, 1, N'Regular', 1), (%2$d, 1, N'Regular', 1);
                INSERT INTO dbo.bell_periods (bell_schedule_id, period_number, code, name, starts_at, ends_at, instructional_minutes, sort_order)
                    SELECT b.id, 1, N'P1', N'Period 1', '08:00', '09:00', 60, 1 FROM dbo.bell_schedules b;
                INSERT INTO dbo.bell_periods (bell_schedule_id, period_number, code, name, starts_at, ends_at, instructional_minutes, sort_order)
                    SELECT b.id, 2, N'P2', N'Period 2', '10:00', '11:00', 60, 2 FROM dbo.bell_schedules b WHERE b.school_id = %1$d;
                INSERT INTO dbo.sections (school_year_id, school_id, course_id, section_number, bell_period_id)
                    SELECT 1, b.school_id, 1, CASE WHEN b.school_id = %1$d THEN N'A1' ELSE N'B1' END, p.id
                    FROM dbo.bell_periods p JOIN dbo.bell_schedules b ON b.id = p.bell_schedule_id WHERE p.code = N'P1';
                INSERT INTO dbo.sections (school_year_id, school_id, course_id, section_number, bell_period_id)
                    SELECT 1, b.school_id, 1, N'A2', p.id
                    FROM dbo.bell_periods p JOIN dbo.bell_schedules b ON b.id = p.bell_schedule_id WHERE p.code = N'P2';
                INSERT INTO dbo.section_teachers (section_id, user_id)
                    SELECT s.id, u.id FROM dbo.sections s, dbo.users u WHERE u.email = N'teacher@a.test' AND s.section_number IN (N'A1', N'A2');
                """.formatted(schoolA, schoolB));
        // Alder: Quillfeather has no state ID but a guardian and a seat; Plainwell has an ID, no guardian, no seat.
        // Birch: three students with no ID, no guardian and no seat.
        student("A-1", "Maya", "Quillfeather", schoolA, null, "01");
        student("A-2", "Noor", "Plainwell", schoolA, "9900000002", "01");
        student("B-1", "Tobias", "Marrowby", schoolB, null, "01");
        student("B-2", "Una", "Marrowtwo", schoolB, null, "01");
        student("B-3", "Vic", "Marrowthree", schoolB, null, "01");
        execute(db, """
                INSERT INTO dbo.guardians (first_name, last_name) VALUES (N'Rosa', N'Quillfeather');
                INSERT INTO dbo.student_guardians (student_id, guardian_id)
                    SELECT s.id, g.id FROM dbo.students s, dbo.guardians g WHERE s.sis_id = N'A-1';
                INSERT INTO dbo.student_schedules (student_id, section_id, start_date)
                    SELECT s.id, x.id, '2026-08-25' FROM dbo.students s, dbo.sections x WHERE s.sis_id = N'A-1' AND x.section_number = N'A1';
                INSERT INTO dbo.absence_excuses (student_id, school_id, start_date, end_date, reason_category, status)
                    SELECT s.id, s.school_id, '2027-03-09', '2027-03-09', N'illness', N'pending' FROM dbo.students s WHERE s.sis_id = N'A-1';
                """);
    }

    @AfterAll
    static void dropDatabases() {
        if (testPools != null) {
            testPools.close();
            testPools = null;
        }
        SharedSqlServer.dropDatabaseQuietly(db);
        SharedSqlServer.dropDatabaseQuietly(dbOps);
    }

    // ---- security and headers -----------------------------------------------------------------------------

    @Test
    void anonymousVisitorsGetNothingAndAreSentToSignIn() throws Exception {
        Browser anonymous = new Browser();

        HttpResponse<String> home = anonymous.get("/home");
        assertThat(home.statusCode()).isEqualTo(302);
        assertThat(home.headers().firstValue("Location")).hasValueSatisfying(l -> assertThat(l).endsWith("/sign-in"));
        assertThat(home.body()).doesNotContain("Quillfeather").doesNotContain("To do");
        assertThat(anonymous.get("/home", "application/json").statusCode()).isEqualTo(401);
        HttpResponse<String> dismiss = anonymous.post("/home/todos/missing_state_student_id:y1:s1:c1/dismiss", Map.of());
        assertThat(dismiss.statusCode()).isEqualTo(403);
    }

    @Test
    void everyRouteIsAuditedAndTheHomePageIsPrivateNoStoreAndInTheWorkstationShell() throws Exception {
        List<String> audited = new ArrayList<>();
        handlerMapping.getHandlerMethods().forEach((info, handler) -> {
            boolean home = info.getPathPatternsCondition().getPatternValues().stream().anyMatch(p -> p.startsWith("/home"));
            if (home) {
                var annotation = AnnotatedElementUtils.findMergedAnnotation(handler.getMethod(), AuditsStudentAccess.class);
                assertThat(annotation).as(handler.getShortLogMessage()).isNotNull();
                assertThat(annotation.action()).isNotBlank();
                audited.add(annotation.action());
            }
        });
        assertThat(audited).containsExactlyInAnyOrder("viewed_home", "dismissed_todo", "restored_todo");

        Browser registrar = signedIn("reg.a@a.test");
        HttpResponse<String> response = registrar.get("/home");

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.headers().firstValue("Cache-Control")).hasValue("private, no-store");
        assertThat(response.headers().allValues("Vary")).anyMatch(v -> v.contains("Cookie"));
        String html = response.body();
        assertThat(html).contains("data-b3c-shell").contains("<main").contains("/css/students.css").contains("To do");
        assertThat(html).contains("<html lang=\"en\"").contains("name=\"viewport\"").contains("<caption");
        assertThat(html).containsPattern("<span class=\"b3c-tab is-active\" aria-current=\"page\">Home</span>");
        assertThat(html).doesNotContain(" style=").doesNotContain("onclick=").doesNotContain("onsubmit=");
        assertThat(response.headers().firstValue("Content-Security-Policy")).hasValueSatisfying(csp -> assertThat(csp).contains("nonce-"));
    }

    @Test
    void theAccessLogRecordsEveryHomeRequestWithTheSignedInUser() throws Exception {
        Browser registrar = signedIn("reg.a@a.test");
        registrar.get("/home");

        List<String> rows = accessRows("/home");
        assertThat(rows).anyMatch(r -> r.startsWith("viewed_home|200|"));
        assertThat(rows.getFirst()).doesNotEndWith("|null");
    }

    // ---- FERPA isolation & permission-wired links ---------------------------------------------------------

    @Test
    void aSchoolARegistrarSeesSchoolACountsAndNeverSchoolBs() throws Exception {
        String html = signedIn("reg.a@a.test").get("/home").body();

        assertThat(html).contains("Alder High").doesNotContain("Birch Middle");
        assertThat(countFor(html, "Missing state student ID")).isEqualTo(1);
        assertThat(countFor(html, "No guardian on file")).isEqualTo(1);
        assertThat(countFor(html, "Enrolled but not scheduled")).isEqualTo(1);
        assertThat(html).doesNotContain("Sections with no teacher");
        assertThat(html).doesNotContain("Attendance not yet submitted"); // registrar lacks todos.attendance_not_taken
        assertThat(html).doesNotContain("Quillfeather").doesNotContain("Plainwell").doesNotContain("Marrow");
        assertThat(html).contains("Today at school").contains("0 of 2 classes").contains("Open roll");
    }

    @Test
    void aSchoolAClerkSeesAttendanceLinksAndNoSnoozeOnSameDayDatedItems() throws Exception {
        String html = signedIn("clerk.a@a.test").get("/home").body();

        assertThat(html).contains("Alder High").doesNotContain("Birch Middle");
        assertThat(countFor(html, "Attendance not yet submitted")).isEqualTo(2);
        assertThat(countFor(html, "Absence excuses waiting for review")).isEqualTo(1);
        assertThat(html).contains("href=\"/attendance/clerk\"").contains("href=\"/attendance/excuses\"");
        assertThat(html).doesNotContain("Missing state student ID");
        // M3: unsubmitted_attendance (dated today) has NO "Snooze 24 hours", while pending excuses DOES.
        assertThat(rowFor(html, "Attendance not yet submitted")).doesNotContain("Snooze 24 hours").contains("Dismiss");
        assertThat(rowFor(html, "Absence excuses waiting for review")).contains("Snooze 24 hours").contains("Dismiss");
    }

    @Test
    void aSchoolBRegistrarSeesSchoolBCountsAndNeverSchoolAs() throws Exception {
        String html = signedIn("reg.b@a.test").get("/home").body();

        assertThat(html).contains("Birch Middle").doesNotContain("Alder High");
        assertThat(countFor(html, "Missing state student ID")).isEqualTo(3);
        assertThat(countFor(html, "No guardian on file")).isEqualTo(3);
        assertThat(countFor(html, "Enrolled but not scheduled")).isEqualTo(3);
        assertThat(countFor(html, "Sections with no teacher")).isEqualTo(1);
        assertThat(html).contains("href=\"/scheduling\"");
        assertThat(html).doesNotContain("Quillfeather").doesNotContain("Marrow");
    }

    @Test
    void aDistrictAdminSeesDistrictTotals() throws Exception {
        String html = signedIn("admin@a.test").get("/home").body();

        assertThat(html).contains("All schools");
        assertThat(countFor(html, "Missing state student ID")).isEqualTo(4);
        assertThat(countFor(html, "Sections with no teacher")).isEqualTo(1);
    }

    @Test
    void aTeacherSeesTheirClassesWithAttendanceLinksAndNoStaffPulse() throws Exception {
        Browser teacher = signedIn("teacher@a.test");
        String html = teacher.get("/home").body();

        assertThat(html).contains("My classes today").contains("Algebra Quillcourse");
        assertThat(html).contains("Happening now").contains("Finished").contains("Take attendance");
        assertThat(html).containsPattern("href=\"/attendance/sections/\\d+\"");
        assertThat(html).doesNotContain("Today at school").doesNotContain("Birch").doesNotContain("Marrow");
        assertThat(countFor(html, "Attendance not yet submitted")).isEqualTo(2);
        assertThat(rowFor(html, "Attendance not yet submitted")).doesNotContain("Snooze 24 hours");
        assertThat(html).doesNotContain("Missing state student ID");
        // Teacher lacks students.menu, so Home's tree, rail and To-Do actions withhold /students links.
        assertThat(html).doesNotContain("class=\"b3c-tree-item\" href=\"/students\"")
                .doesNotContain("class=\"b3c-act-link\" href=\"/students\"")
                .doesNotContain("class=\"sx-button\" href=\"/students\"");
    }

    // ---- dismiss, snooze, restore: CSRF, scope, redirects, local-TZ snooze format -----------------------------

    @Test
    void dismissAndRestoreNeedACsrfTokenAndCannotTouchAnotherSchoolsItems() throws Exception {
        Browser registrar = signedIn("reg.a@a.test");
        String home = registrar.get("/home").body();
        String csrf = extractCsrf(home);
        String key = "missing_guardian_contact:y1:s" + schoolA + ":c1";
        assertThat(home).contains("/home/todos/" + key + "/dismiss");

        assertThat(registrar.post("/home/todos/" + key + "/dismiss", Map.of("snooze", "false")).statusCode()).isEqualTo(403);
        assertThat(registrar.get("/home").body()).contains("No guardian on file");

        HttpResponse<String> dismissed = registrar.post("/home/todos/" + key + "/dismiss", Map.of("_csrf", csrf, "snooze", "false"));
        assertThat(dismissed.statusCode()).isEqualTo(303);
        assertThat(dismissed.headers().firstValue("Location")).hasValueSatisfying(l -> assertThat(l).endsWith("/home?notice=dismissed"));
        String after = registrar.get("/home").body();
        assertThat(after).doesNotContain("No guardian on file").contains("Show 1 hidden");
        String shown = registrar.get("/home?showDismissed=true").body();
        assertThat(shown).contains("No guardian on file").contains("/home/todos/" + key + "/restore").contains("Restore");

        assertThat(registrar.post("/home/todos/" + key + "/restore", Map.of()).statusCode()).isEqualTo(403);
        HttpResponse<String> restored = registrar.post("/home/todos/" + key + "/restore", Map.of("_csrf", csrf));
        assertThat(restored.statusCode()).isEqualTo(303);
        assertThat(registrar.get("/home").body()).contains("No guardian on file");

        assertThat(registrar.post("/home/todos/missing_guardian_contact:y1:s" + schoolB + ":c3/dismiss",
                Map.of("_csrf", csrf, "snooze", "false")).statusCode()).isEqualTo(404);
        assertThat(registrar.post("/home/todos/made_up:s1/dismiss", Map.of("_csrf", csrf)).statusCode()).isEqualTo(404);
        assertThat(count("SELECT COUNT(*) FROM dbo.todo_dismissals WHERE todo_key LIKE N'%:s" + schoolB + "%'")).isZero();
        assertThat(signedIn("reg.b@a.test").get("/home").body()).contains("No guardian on file");

        List<String> rows = accessRows("/home/todos/" + key + "/dismiss");
        assertThat(rows).anyMatch(r -> r.startsWith("dismissed_todo|303|"));
        assertThat(accessRows("/home/todos/" + key + "/restore")).anyMatch(r -> r.startsWith("restored_todo|303|"));
        assertThat(accessRows("/home/todos/missing_guardian_contact:y1:s" + schoolB + ":c3/dismiss"))
                .anyMatch(r -> r.startsWith("dismissed_todo|404|"));
    }

    @Test
    void snoozingHidesAnItemForTwentyFourHoursAndDisplaysLocalDistrictTimeZone() throws Exception {
        Browser registrar = signedIn("reg.a@a.test");
        String csrf = extractCsrf(registrar.get("/home").body());
        String key = "missing_state_student_id:y1:s" + schoolA + ":c1";

        HttpResponse<String> snoozed = registrar.post("/home/todos/" + key + "/dismiss", Map.of("_csrf", csrf, "snooze", "true"));

        assertThat(snoozed.statusCode()).isEqualTo(303);
        assertThat(snoozed.headers().firstValue("Location")).hasValueSatisfying(l -> assertThat(l).endsWith("notice=snoozed"));
        assertThat(registrar.get("/home").body()).doesNotContain("Missing state student ID");
        String shown = registrar.get("/home?showDismissed=true").body();
        // M2: formatted in America/Detroit (10:30 AM EST), never raw UTC ISO "...Z".
        assertThat(shown).contains("Snoozed until Mar 11, 2027, 10:30 AM EST").doesNotContain("2027-03-11T");
        registrar.post("/home/todos/" + key + "/restore", Map.of("_csrf", csrf));
    }

    // ---- copy and accessibility -------------------------------------------------------------------------------

    @Test
    void noPageNamesAProductOrVendorWeNeverPrintAndEveryRowHasItsSeverityAsAWord() throws Exception {
        for (String email : List.of("reg.a@a.test", "reg.b@a.test", "clerk.a@a.test", "admin@a.test", "teacher@a.test")) {
            String html = signedIn(email).get("/home").body();
            String lower = html.toLowerCase(Locale.ROOT);
            for (String word : BANNED_WORDS) {
                assertThat(lower).as(email + " must not contain " + word).doesNotContain(word.toLowerCase(Locale.ROOT));
            }
        }
        String html = signedIn("reg.a@a.test").get("/home").body();
        // Each row is a count marker whose label begins with the severity word, and the word is printed in its line.
        assertThat(html).containsPattern("sis-todo-marker[^>]*aria-label=\"(Critical|Warning|Info): \\d+\"");
        assertThat(html).containsPattern("sis-todo-row__severity\">(Critical|Warning|Info)<");
        assertThat(html).contains("<button type=\"submit\" class=\"sis-todo-control");
    }

    // ---- helpers ------------------------------------------------------------------------------------------

    private static int countFor(String html, String title) {
        Matcher m = Pattern.compile("data-count=\"(\\d+)\"").matcher(rowFor(html, title));
        assertThat(m.find()).as("a count on the To-Do row titled '" + title + "'").isTrue();
        return Integer.parseInt(m.group(1));
    }

    /** The one To-Do row (an li of the To do panel) whose title is {@code title}. */
    private static String rowFor(String html, String title) {
        for (String part : html.split("(?=<li class=\"sis-todo-row)")) {
            if (part.startsWith("<li class=\"sis-todo-row") && part.contains(">" + title + "<")) {
                return part.substring(0, part.indexOf("</li>") + 5);
            }
        }
        throw new AssertionError("no To-Do row titled '" + title + "'");
    }

    private static String extractCsrf(String html) {
        Matcher m = Pattern.compile("name=\"_csrf\"[^>]*value=\"([^\"]+)\"").matcher(html);
        assertThat(m.find()).as("CSRF hidden input in HTML").isTrue();
        return m.group(1);
    }

    private Browser signedIn(String email) throws Exception {
        Browser browser = new Browser();
        browser.signInWithOtp(email);
        return browser;
    }

    private static List<String> accessRows(String path) throws SQLException {
        try (Connection c = DriverManager.getConnection(jdbcUrl(db), SharedSqlServer.username(), SharedSqlServer.password());
                var statement = c.prepareStatement("SELECT action, http_status, user_id FROM dbo.access_log_entries WHERE path = ? ORDER BY id DESC")) {
            statement.setString(1, path);
            List<String> rows = new ArrayList<>();
            try (ResultSet rs = statement.executeQuery()) {
                while (rs.next()) {
                    rows.add(rs.getString(1) + "|" + rs.getInt(2) + "|" + rs.getString(3));
                }
            }
            return rows;
        }
    }

    private static long count(String sql) throws SQLException {
        return queryLong(sql);
    }

    private static void student(String sisId, String first, String last, long school, String stateId, String entryCode)
            throws SQLException {
        execute(db, "INSERT INTO dbo.students (school_id, sis_id, first_name, last_name, grade_level, state_student_id) VALUES ("
                + school + ", N'" + sisId + "', N'" + first + "', N'" + last + "', N'09', " + (stateId == null ? "NULL" : "N'" + stateId + "'") + ");"
                + "INSERT INTO dbo.enrollments (student_id, school_id, school_year_id, grade_level, start_date, is_primary, enrollment_role, fte, entry_code) "
                + "SELECT id, school_id, 1, N'09', '2026-08-25', 1, N'home', 1.00, "
                + (entryCode == null ? "NULL" : "N'" + entryCode + "'")
                + " FROM dbo.students WHERE sis_id = N'" + sisId + "';");
    }

    private final class Browser {
        private final Map<String, String> cookies = new LinkedHashMap<>();
        private final HttpClient http = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();
        private final String clientIp = "198.51.100." + (int) (Math.random() * 200 + 10);

        void signInWithOtp(String email) throws Exception {
            HttpResponse<String> page = get("/sign-in");
            assertThat(page.statusCode()).isEqualTo(200);
            HttpResponse<String> requested = post("/sign-in/email", Map.of("_csrf", extractCsrf(page.body()), "email", email));
            assertThat(requested.statusCode()).isEqualTo(200);
            String code = OTP_CODES.get(email.toLowerCase(Locale.ROOT));
            assertThat(code).as("OTP code delivered for " + email).isNotBlank();
            HttpResponse<String> verified = post("/sign-in/email/verify", Map.of(
                    "_csrf", extractCsrf(requested.body()), "email", email, "code", code));
            assertThat(verified.statusCode()).isEqualTo(302);
        }

        HttpResponse<String> get(String path) throws Exception {
            return get(path, "text/html");
        }

        HttpResponse<String> get(String path, String accept) throws Exception {
            HttpRequest.Builder req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                    .header("X-Forwarded-Host", "district-a.test")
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
                    .append(URLEncoder.encode(k, StandardCharsets.UTF_8)).append('=')
                    .append(URLEncoder.encode(v, StandardCharsets.UTF_8)));
            HttpRequest.Builder req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                    .header("X-Forwarded-Host", "district-a.test")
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
                req.header("Cookie", cookies.entrySet().stream().map(e -> e.getKey() + "=" + e.getValue())
                        .reduce((a, b) -> a + "; " + b).orElse(""));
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

    private static long queryLong(String sql) throws SQLException {
        try (Connection c = DriverManager.getConnection(jdbcUrl(db), SharedSqlServer.username(), SharedSqlServer.password());
                Statement s = c.createStatement();
                ResultSet rs = s.executeQuery(sql)) {
            rs.next();
            return rs.getLong(1);
        }
    }

    private static void execute(String database, String sql) throws SQLException {
        String url = database == null ? SharedSqlServer.serverJdbcUrl() : jdbcUrl(database);
        try (Connection c = DriverManager.getConnection(url, SharedSqlServer.username(), SharedSqlServer.password());
                Statement s = c.createStatement()) {
            s.execute(sql);
        }
    }

    private static String jdbcUrl(String database) {
        return SharedSqlServer.jdbcUrl(database);
    }

    private static TenantDescriptor district() {
        return new TenantDescriptor("district-a", "District district-a", Set.of("district-a.test"), jdbcUrl(db), null,
                SharedSqlServer.username(), SharedSqlServer.password(), null, null, TenantDescriptor.STATUS_ACTIVE);
    }

    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration(excludeName = "org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration")
    @Import({
        HydrogenSecurityConfig.class, HydrogenSessionConfig.class, SignInController.class, RootController.class,
        StudentScopeService.class, HomeReachService.class, HomeController.class,
        PrivacyBlurController.class, PrivacyBlurFilter.class, AccessLogWebConfig.class, AccessLogRepository.class
    })
    static class TestApp {

        @Bean(destroyMethod = "close")
        TenantPoolManager tenantPoolManager() {
            testPools = new TenantPoolManager(16, 4);
            return testPools;
        }

        @Bean
        TenantRegistry tenantRegistry() {
            List<TenantDescriptor> tenants = List.of(district());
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
        OpsDataSourceProvider opsDataSourceProvider() {
            DataSource ops = new DriverManagerDataSource(jdbcUrl(dbOps), SharedSqlServer.username(), SharedSqlServer.password());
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

        @Bean
        TeacherNowService teacherNowService(HomeReachService reaches) {
            return new TeacherNowService(reaches, CLOCK);
        }

        @Bean
        StaffTodayService staffTodayService(HomeReachService reaches) {
            return new StaffTodayService(reaches, CLOCK);
        }

        @Bean
        TodoEngine todoEngine(HomeReachService reaches) {
            return new TodoEngine(reaches, "MI", CLOCK, HomeControllerTest.class.getClassLoader());
        }
    }
}
