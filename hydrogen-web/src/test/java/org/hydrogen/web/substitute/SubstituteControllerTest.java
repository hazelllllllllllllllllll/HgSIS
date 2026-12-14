package org.hydrogen.web.substitute;

import static org.assertj.core.api.Assertions.assertThat;

import com.zaxxer.hikari.HikariDataSource;
import jakarta.servlet.DispatcherType;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.net.CookieManager;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.sql.Date;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.awaitility.Awaitility;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.migration.HydrogenMigrator;
import org.hydrogen.db.ops.OpsDataSourceProvider;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.db.tenancy.TenantRegistry;
import org.hydrogen.db.test.SharedSqlServer;
import org.hydrogen.domain.attendance.AttendanceDomainConfig;
import org.hydrogen.domain.audit.AccessLogRepository;
import org.hydrogen.domain.auth.AuthMethod;
import org.hydrogen.domain.auth.AuthSecrets;
import org.hydrogen.domain.auth.AuthUser;
import org.hydrogen.domain.enrollment.EnrollmentDomainConfig;
import org.hydrogen.domain.roles.StudentScopeService;
import org.hydrogen.domain.scheduling.SchedulingClock;
import org.hydrogen.domain.substitute.SubstituteAccessService;
import org.hydrogen.domain.substitute.SubstituteCoverageService;
import org.hydrogen.domain.substitute.SubstituteDayPassService;
import org.hydrogen.domain.substitute.SubstituteDomainConfig;
import org.hydrogen.domain.substitute.SubstituteModels.AssignmentRequest;
import org.hydrogen.domain.substitute.SubstituteModels.IssuedPass;
import org.hydrogen.web.audit.AccessLogWebConfig;
import org.hydrogen.web.security.AuthUserSecurityContextRepository;
import org.hydrogen.web.security.AuthenticatedUserAttributeFilter;
import org.hydrogen.web.security.HydrogenAuthentication;
import org.hydrogen.web.security.HydrogenSecurityConfig;
import org.hydrogen.web.security.SessionCsrfTokenRepository;
import org.hydrogen.web.security.SignInRateLimiter;
import org.hydrogen.web.security.SubPassValidationFilter;
import org.hydrogen.web.security.SubstituteOnlyAccountFilter;
import org.hydrogen.web.tenancy.DistrictRoutingFilter;
import org.hydrogen.web.tenancy.TrustedProxyMatcher;
import org.hydrogen.web.ui.PrivacyBlurFilter;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.AnonymousAuthenticationFilter;
import org.springframework.security.web.savedrequest.NullRequestCache;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Live SQL Server HTTP test for the Substitute Console and Coverage Desk. The security chain under test uses the same
 * route rules as {@link HydrogenSecurityConfig} ({@code applySubstituteRules}, {@code anyRequest()} needs
 * {@code ROLE_USER}), the real {@link AuthUserSecurityContextRepository}, {@link SubPassValidationFilter} and
 * {@link SubstituteOnlyAccountFilter}, with CSRF on.
 *
 * <p>It proves: a Day Pass redeems only by CSRF-protected POST (the QR page never redeems), a redeemed pass is
 * sandboxed to {@code /sub/console/**} (403 everywhere else), live revocation ends the session at once, roll-call is
 * written as {@code source = 'substitute'} with the pass attributed, life-safety chips and a neutral "In Clinic" show
 * with no clinical note, the desk issues a slip whose plaintext never reaches the database, a substitute-only account
 * is confined, and no page puts a person in {@code <title>}, uses a banned word, or lacks {@code no-store}.
 */
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@SpringBootTest(
        classes = SubstituteControllerTest.TestApp.class,
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "spring.flyway.enabled=false",
            "spring.main.banner-mode=off",
            "gg.jte.use-precompiled-templates=true",
            "spring.autoconfigure.exclude=org.springframework.boot.session.jdbc.autoconfigure.JdbcSessionAutoConfiguration"
        })
class SubstituteControllerTest {

    // Assembled from fragments so the banned vendor / wording list never appears literally in source.
    private static final List<String> BANNED_WORDS = List.of(
            "Power" + "School", "MIS" + "TAR", "Sky" + "ward", "Infinite " + "Campus", "Syn" + "ergy", "Aer" + "ies",
            "Met" + "ro", "Share" + "Point", "Off" + "ice", "Win" + "dows");

    private static final byte[] KEY = new byte[AuthSecrets.KEY_BYTES];

    static {
        for (int i = 0; i < KEY.length; i++) {
            KEY[i] = (byte) (i * 3 + 1);
        }
    }

    private static String dbName;
    private static HikariDataSource ds;
    private static TenantDescriptor tenant;
    private static JdbcClient jdbc;
    private static SubstituteCoverageService coverage;
    private static SubstituteDayPassService passService;
    private static LocalDate today;
    private static long district;
    private static long schoolA;
    private static long year;
    private static long course;
    private static long schoolAdmin;
    private static long clerk;
    private static long absentTeacher;
    private static long otherTeacher;
    private static long subAccount;
    private static int sectionCounter;

    @Value("${local.server.port}")
    int port;

    @BeforeAll
    static void setUp() {
        dbName = SharedSqlServer.createDatabase("sub_web");
        tenant = new TenantDescriptor(
                "sub-w", "District W", Set.of("sub-w.test"),
                SharedSqlServer.jdbcUrl(dbName), null,
                SharedSqlServer.username(), SharedSqlServer.password(),
                null, null, TenantDescriptor.STATUS_ACTIVE);
        new HydrogenMigrator().migrateAllDistricts(List.of(tenant), 1);

        ds = new HikariDataSource();
        ds.setJdbcUrl(SharedSqlServer.jdbcUrl(dbName));
        ds.setUsername(SharedSqlServer.username());
        ds.setPassword(SharedSqlServer.password());
        ds.setMaximumPoolSize(6);
        jdbc = JdbcClient.create(ds);
        today = SchedulingClock.today();

        SubstituteAccessService access = new SubstituteAccessService();
        passService = new SubstituteDayPassService(new AuthSecrets(KEY), access);
        coverage = new SubstituteCoverageService(access, passService);

        district = insert("INSERT INTO dbo.districts (slug, name) VALUES (N'sub-w', N'District W')", "districts");
        schoolA = insert("INSERT INTO dbo.schools (district_id, name) VALUES (" + district + ", N'Alder High')", "schools");
        year = insert("INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) "
                + "VALUES (N'2026-27', '2026-08-25', '2027-06-11', 1)", "school_years");
        course = insert("INSERT INTO dbo.courses (district_id, school_id, course_code, title) VALUES ("
                + district + ", " + schoolA + ", N'ALG1', N'Algebra I')", "courses");

        schoolAdmin = userWithRole("admin@w.test", "school_admin");
        clerk = userWithRole("clerk@w.test", "attendance_clerk");
        absentTeacher = userWithRole("absent@w.test", "teacher");
        otherTeacher = userWithRole("other@w.test", "teacher");
        subAccount = userWithRole("sub.account@w.test", "substitute");
    }

    @AfterAll
    static void tearDown() {
        if (ds != null) {
            ds.close();
        }
        SharedSqlServer.dropDatabaseQuietly(dbName);
    }

    // ---- Day Pass: sandbox, redeem, console, roll-call, revocation ---------------------------------------------

    @Test
    void dayPassRedeemsOnlyByCsrfPostIsSandboxedToTheConsoleAndDiesOnRevocation() throws Exception {
        long section = coveredSection(absentTeacher);
        long maya = student("Maya", "Solis", "Sammy", section, "A-03");
        long liam = student("Liam", "Carter", null, section, "B-01");
        jdbc.sql("""
                        INSERT INTO dbo.health_alerts (student_id, school_id, alert_category, severity, chip_label,
                                                       compact_chip_label, action_summary, rescue_med_location)
                        VALUES (?, ?, N'severe_allergy', N'life_threatening', N'Severe Allergy EpiPen', N'Allergy',
                                N'Give the EpiPen and call 911', N'Front pocket of backpack')
                        """).params(maya, schoolA).update();
        jdbc.sql("""
                        INSERT INTO dbo.health_clinic_visits (student_id, school_id, visit_date, checked_in_at,
                                                              chief_complaint_code, assessment_summary)
                        VALUES (?, ?, ?, SYSUTCDATETIME(), N'headache', N'SECRET-CLINIC-NOTE')
                        """).params(liam, schoolA, Date.valueOf(today)).update();
        long plan = insert("INSERT INTO dbo.support_plans (student_id, school_id, plan_type, status, primary_disability_code) "
                + "VALUES (" + maya + ", " + schoolA + ", N'iep', N'active', N'ZZQ9')", "support_plans");
        jdbc.sql("INSERT INTO dbo.plan_accommodations (support_plan_id, category, description) VALUES (?, N'testing', N'Extended time')")
                .param(plan).update();

        AssignmentRequestHolder holder = dayPassAssignment(section, "Jane", "Doe");
        IssuedPass pass = holder.pass;

        Browser sub = new Browser(null);

        // The code-entry page is public; the QR page only shows a confirmation and never redeems.
        HttpResponse<String> entry = sub.get("/sub");
        assertThat(entry.statusCode()).isEqualTo(200);
        assertNoStore(entry);
        assertThat(entry.body()).contains("Substitute sign-in");
        assertNoPiiInTitle(entry.body());
        assertNoBannedWords(entry.body());

        HttpResponse<String> qrPage = sub.get("/sub/pass/" + pass.qrToken());
        assertThat(qrPage.statusCode()).isEqualTo(200);
        assertThat(qrPage.body()).contains("Start Sub Session").contains("Alder High");
        assertThat(jdbc.sql("SELECT COUNT(*) FROM dbo.substitute_day_passes WHERE id = ? AND redeemed_at IS NOT NULL")
                .param(pass.passId()).query(Integer.class).single()).isZero();
        assertThat(sub.get("/sub/pass/not-a-real-token").statusCode()).isEqualTo(404);

        // A POST without the CSRF token is refused; a wrong code is refused; neither starts a session.
        String csrf = csrf(entry.body());
        assertThat(sub.post("/sub/redeem", Map.of("code", pass.formattedCode())).statusCode()).isEqualTo(403);
        HttpResponse<String> wrong = sub.post("/sub/redeem", Map.of("_csrf", csrf, "code", "ZZZZ-ZZZZ"));
        assertThat(wrong.statusCode()).isEqualTo(400);
        assertThat(wrong.body()).contains("not valid");
        assertThat(sub.get("/sub/console").statusCode()).isIn(401, 403);

        // The right code from the QR confirmation starts a sandboxed session.
        String qrCsrf = csrf(qrPage.body());
        HttpResponse<String> redeemed = sub.post("/sub/redeem", Map.of("_csrf", qrCsrf, "token", pass.qrToken()));
        assertThat(redeemed.statusCode()).isEqualTo(302);
        assertThat(pathOf(redeemed)).isEqualTo("/sub/console");

        HttpResponse<String> home = sub.get("/sub/console");
        assertThat(home.statusCode()).isEqualTo(302);
        String sheetPath = pathOf(home);
        assertThat(sheetPath).isEqualTo("/sub/console/sections/" + section);

        HttpResponse<String> sheet = sub.get(sheetPath);
        assertThat(sheet.statusCode()).isEqualTo(200);
        assertNoStore(sheet);
        assertThat(sheet.body())
                .contains("Roll-call")
                .contains("Solis, Maya")
                .contains("Sammy")
                .contains("A-03")
                .contains("Severe Allergy EpiPen")
                .contains("In Clinic (since")
                .contains("Accommodations (1)")
                .contains("Extended time")
                .contains("data-pii-blur=\"true\"")
                .contains("Submit Roll-Call")
                .doesNotContain("SECRET-CLINIC-NOTE")
                .doesNotContain("headache")
                .doesNotContain("ZZQ9")
                .doesNotContain("href=\"/students")
                .doesNotContain("/gradebook/sections");
        assertNoPiiInTitle(sheet.body(), "Maya", "Solis", "Liam", "Carter", "Sammy");
        assertNoBannedWords(sheet.body());

        // Hard sandbox at the filter chain: everything else is 403 for a Day Pass, GET or POST.
        String sheetCsrf = csrf(sheet.body());
        for (String path : List.of("/home", "/students", "/students/1", "/attendance/clerk", "/attendance/sections/1",
                "/gradebook", "/gradebook/sections/1", "/health", "/health/mcir", "/sped", "/discipline", "/outreach",
                "/visitors", "/data", "/district", "/district/roles", "/api/v1/students", "/substitutes")) {
            assertThat(sub.get(path).statusCode()).as("GET " + path).isEqualTo(403);
        }
        for (String path : List.of("/visitors/check-in", "/substitutes/assignments", "/students")) {
            assertThat(sub.post(path, Map.of("_csrf", sheetCsrf)).statusCode()).as("POST " + path).isEqualTo(403);
        }

        // Roll-call: written as the substitute, never the absent teacher.
        Map<String, String> marks = new LinkedHashMap<>();
        marks.put("_csrf", sheetCsrf);
        marks.put("mark_" + maya, "A");
        marks.put("mark_" + liam, "T");
        HttpResponse<String> submit = sub.post("/sub/console/sections/" + section + "/attendance", marks);
        assertThat(submit.statusCode()).isEqualTo(302);
        HttpResponse<String> after = sub.get(pathOf(submit) + "?" + queryOf(submit));
        assertThat(after.statusCode()).isEqualTo(200);
        assertThat(after.body()).contains("Saved 2 marks");
        assertThat(jdbc.sql("""
                        SELECT COUNT(*) FROM dbo.attendance_records
                        WHERE section_id = ? AND source = N'substitute' AND recorded_by_user_id IS NULL
                          AND substitute_assignment_id = ?
                        """).params(section, pass.assignmentId()).query(Integer.class).single()).isEqualTo(2);
        assertThat(jdbc.sql("""
                        SELECT COUNT(*) FROM dbo.attendance_submissions
                        WHERE section_id = ? AND submitted_by_pass_id = ? AND submitted_by_user_id IS NULL
                          AND submitted_by_display_name = N'Jane Doe'
                        """).params(section, pass.passId()).query(Integer.class).single()).isEqualTo(1);

        // A substitute cannot open a section they are not covering.
        long otherSection = coveredSection(absentTeacher);
        assertThat(sub.get("/sub/console/sections/" + otherSection).statusCode()).isEqualTo(403);

        // FERPA access log: a Day Pass request is recorded with no user.
        Awaitility.await().atMost(Duration.ofSeconds(10)).until(() ->
                jdbc.sql("SELECT COUNT(*) FROM dbo.access_log_entries WHERE action = N'viewed_sub_console' AND user_id IS NULL")
                        .query(Integer.class).single() > 0
                        && jdbc.sql("SELECT COUNT(*) FROM dbo.access_log_entries WHERE action = N'submitted_sub_attendance' AND user_id IS NULL")
                                .query(Integer.class).single() > 0);

        // Live revocation: the very next request ends the session and sends the substitute back to /sub.
        assertThat(passService.revoke(ds, schoolAdmin, pass.passId(), "manual")).isTrue();
        HttpResponse<String> revoked = sub.get("/sub/console/sections/" + section);
        assertThat(revoked.statusCode()).isEqualTo(302);
        assertThat(revoked.headers().firstValue("Location").orElse("")).contains("/sub?expired=1");
        assertThat(sub.get("/sub/console").statusCode()).isIn(401, 403);

        HttpResponse<String> expiredPage = sub.get("/sub?expired=1");
        assertThat(expiredPage.body()).contains("session ended");
        assertNoBannedWords(expiredPage.body());
    }

    // ---- Tier 2 substitute-only account ------------------------------------------------------------------------

    @Test
    void substituteOnlyAccountsAreConfinedToTheConsoleAndStaffAreNot() throws Exception {
        long section = coveredSection(absentTeacher);
        student("Ivy", "Nguyen", null, section, "C-01");
        coverage.createAssignment(ds, schoolAdmin, new AssignmentRequest(
                schoolA, absentTeacher, "sub_account", "full_day", subAccount, null, null, null, today, today,
                List.of(section), false, null, null, null));

        Browser account = new Browser(subAccount);
        assertThat(account.get("/home").statusCode()).isEqualTo(302);
        assertThat(pathOf(account.get("/home"))).isEqualTo("/sub/console");
        assertThat(pathOf(account.get("/"))).isEqualTo("/sub/console");
        for (String path : List.of("/students", "/students/1", "/students/1/attendance", "/students/1/health",
                "/students/1/sped", "/scheduling/sections/1", "/attendance/sections/1", "/attendance/clerk", "/health",
                "/sped", "/discipline", "/data", "/district", "/visitors", "/substitutes", "/api/v1/students")) {
            assertThat(account.get(path).statusCode()).as("GET " + path).isEqualTo(403);
        }
        HttpResponse<String> console = account.get("/sub/console");
        assertThat(console.statusCode()).isEqualTo(302);
        HttpResponse<String> sheet = account.get(pathOf(console));
        assertThat(sheet.statusCode()).isEqualTo(200);
        assertThat(sheet.body()).contains("Nguyen, Ivy").contains("Submit Roll-Call").doesNotContain("href=\"/students");
        assertNoPiiInTitle(sheet.body(), "Ivy", "Nguyen");
        assertNoBannedWords(sheet.body());

        // A regular teacher is not confined: the console simply has nothing for them.
        Browser teacher = new Browser(otherTeacher);
        HttpResponse<String> none = teacher.get("/sub/console");
        assertThat(none.statusCode()).isEqualTo(200);
        assertThat(none.body()).contains("No classes to cover");
    }

    // ---- Coverage Desk ------------------------------------------------------------------------------------------

    @Test
    void coverageDeskEnforcesRbacIssuesAOneTimeSlipAndRevokes() throws Exception {
        long section = coveredSection(absentTeacher);
        student("Noah", "Brooks", null, section, "D-02");

        assertThat(new Browser(otherTeacher).get("/substitutes").statusCode()).isEqualTo(403);
        assertThat(new Browser(subAccount).get("/substitutes").statusCode()).isEqualTo(403);

        Browser desk = new Browser(clerk);
        HttpResponse<String> page = desk.get("/substitutes");
        assertThat(page.statusCode()).isEqualTo(200);
        assertNoStore(page);
        assertThat(page.body())
                .contains("Coverage Desk")
                .contains("Absent teachers")
                .contains("Uncovered sections")
                .contains("Assign coverage")
                .contains("data-pii-blur=\"true\"");
        assertNoPiiInTitle(page.body(), "absent@w.test", "Noah", "Brooks");
        assertNoBannedWords(page.body());

        // Assign coverage for a walk-in substitute: the response is the printable slip, shown exactly once.
        String csrf = csrf(page.body());
        Map<String, String> form = new LinkedHashMap<>();
        form.put("_csrf", csrf);
        form.put("schoolId", Long.toString(schoolA));
        form.put("absentTeacherUserId", Long.toString(absentTeacher));
        form.put("coverageTier", "day_pass");
        form.put("coverageSpan", "full_day");
        form.put("substituteFirstName", "Pat");
        form.put("substituteLastName", "Lee");
        form.put("externalVendor", "edustaff");
        form.put("startsOn", today.toString());
        form.put("endsOn", today.toString());
        form.put("sectionIds", Long.toString(section));
        HttpResponse<String> slip = desk.post("/substitutes/assignments", form);
        assertThat(slip.statusCode()).isEqualTo(200);
        assertNoStore(slip);
        Matcher code = Pattern.compile("([A-Z2-9]{4}-[A-Z2-9]{4})").matcher(slip.body());
        assertThat(code.find()).as("printed sign-in code").isTrue();
        String printed = code.group(1);
        assertThat(slip.body()).contains("<svg").contains("SUB DAY PASS").contains("Pat Lee")
                .doesNotContain("href=\"http").doesNotContain("<image");
        assertNoPiiInTitle(slip.body(), "Pat", "Lee");
        assertNoBannedWords(slip.body());

        long passId = jdbc.sql("SELECT TOP (1) id FROM dbo.substitute_day_passes ORDER BY id DESC").query(Long.class).single();
        byte[] stored = jdbc.sql("SELECT code_hash FROM dbo.substitute_day_passes WHERE id = ?")
                .param(passId).query(byte[].class).single();
        assertThat(stored).hasSize(32).isNotEqualTo(printed.replace("-", "").getBytes(StandardCharsets.UTF_8));
        assertThat(jdbc.sql("SELECT COUNT(*) FROM dbo.record_changes WHERE table_name = N'substitute_day_passes' AND new_value LIKE ?")
                .param("%" + printed.replace("-", "") + "%").query(Integer.class).single()).isZero();

        // The desk now shows the pass state without ever showing the code again.
        HttpResponse<String> board = desk.get("/substitutes");
        assertThat(board.body()).contains("Pat Lee").contains("Active").contains("Re-issue Pass").doesNotContain(printed);

        // A teacher cannot revoke; the clerk can; the code stops working at once.
        String boardCsrf = csrf(board.body());
        assertThat(new Browser(otherTeacher).post("/substitutes/passes/" + passId + "/revoke", Map.of()).statusCode())
                .isEqualTo(403);
        HttpResponse<String> revoke = desk.post("/substitutes/passes/" + passId + "/revoke", Map.of("_csrf", boardCsrf));
        assertThat(revoke.statusCode()).isEqualTo(302);
        assertThat(passService.redeemCode(ds, printed).ok()).isFalse();
        assertThat(desk.get("/substitutes").body()).contains("Revoked");
    }

    // ---- helpers ------------------------------------------------------------------------------------------------

    private record AssignmentRequestHolder(IssuedPass pass) {}

    private static AssignmentRequestHolder dayPassAssignment(long section, String first, String last) {
        IssuedPass pass = coverage.createAssignment(ds, schoolAdmin, new AssignmentRequest(
                schoolA, absentTeacher, "day_pass", "full_day", null, first, last, null, today, today,
                List.of(section), false, "edustaff", null, null)).pass();
        return new AssignmentRequestHolder(pass);
    }

    /** One HTTP session: cookies kept, redirects not followed, optionally signed in as a staff user. */
    private final class Browser {
        private final HttpClient client = HttpClient.newBuilder()
                .cookieHandler(new CookieManager())
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
        private final Long userId;

        Browser(Long userId) {
            this.userId = userId;
        }

        HttpResponse<String> get(String path) throws Exception {
            HttpRequest.Builder req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                    .header("X-Forwarded-Host", "sub-w.test")
                    .header("Accept", "text/html")
                    .GET();
            if (userId != null) {
                req.header("X-Test-User", Long.toString(userId));
            }
            return client.send(req.build(), HttpResponse.BodyHandlers.ofString());
        }

        HttpResponse<String> post(String path, Map<String, String> form) throws Exception {
            StringBuilder body = new StringBuilder();
            for (Map.Entry<String, String> e : form.entrySet()) {
                if (body.length() > 0) {
                    body.append('&');
                }
                body.append(encode(e.getKey())).append('=').append(encode(e.getValue()));
            }
            HttpRequest.Builder req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                    .header("X-Forwarded-Host", "sub-w.test")
                    .header("Accept", "text/html")
                    .header("Content-Type", "application/x-www-form-urlencoded")
                    .POST(HttpRequest.BodyPublishers.ofString(body.toString()));
            if (userId != null) {
                req.header("X-Test-User", Long.toString(userId));
            }
            return client.send(req.build(), HttpResponse.BodyHandlers.ofString());
        }
    }

    private static String encode(String v) {
        return URLEncoder.encode(v, StandardCharsets.UTF_8);
    }

    private static String csrf(String html) {
        Matcher m = Pattern.compile("name=\"_csrf\" value=\"([^\"]+)\"").matcher(html);
        assertThat(m.find()).as("a CSRF field in the page").isTrue();
        return m.group(1);
    }

    private static String pathOf(HttpResponse<?> response) {
        return URI.create(response.headers().firstValue("Location").orElseThrow()).getPath();
    }

    private static String queryOf(HttpResponse<?> response) {
        String raw = URI.create(response.headers().firstValue("Location").orElseThrow()).getRawQuery();
        return raw == null ? "" : raw;
    }

    private static void assertNoStore(HttpResponse<?> response) {
        assertThat(response.headers().firstValue("Cache-Control")).hasValue("private, no-store");
        assertThat(response.headers().firstValue("Vary").orElse("")).contains("Cookie");
    }

    private static void assertNoPiiInTitle(String html, String... names) {
        Matcher title = Pattern.compile("<title>(.*?)</title>", Pattern.DOTALL).matcher(html);
        assertThat(title.find()).isTrue();
        for (String name : names) {
            assertThat(title.group(1)).doesNotContain(name);
        }
    }

    private static void assertNoBannedWords(String html) {
        String lower = html.toLowerCase(Locale.ROOT);
        for (String w : BANNED_WORDS) {
            assertThat(lower).as("banned word: %s", w).doesNotContain(w.toLowerCase(Locale.ROOT));
        }
    }

    private static long coveredSection(long teacher) {
        long section = insert("INSERT INTO dbo.sections (school_year_id, school_id, course_id, section_number) VALUES ("
                + year + ", " + schoolA + ", " + course + ", N'W" + (++sectionCounter) + "')", "sections");
        jdbc.sql("INSERT INTO dbo.section_teachers (section_id, user_id, teacher_role) VALUES (?, ?, N'primary')")
                .params(section, teacher).update();
        return section;
    }

    private static long student(String first, String last, String preferred, long section, String seat) {
        long sid = insert("INSERT INTO dbo.students (school_id, sis_id, first_name, last_name, grade_level, preferred_first_name) VALUES ("
                + schoolA + ", N'SW-" + first + last + "', N'" + first + "', N'" + last + "', N'10', "
                + (preferred == null ? "NULL" : "N'" + preferred + "'") + ")", "students");
        jdbc.sql("INSERT INTO dbo.enrollments (student_id, school_id, school_year_id, start_date, is_primary) VALUES (?, ?, ?, '2026-08-25', 1)")
                .params(sid, schoolA, year).update();
        jdbc.sql("INSERT INTO dbo.student_schedules (student_id, section_id, start_date, seat_number, status) "
                        + "VALUES (?, ?, '2020-01-01', ?, N'active')")
                .params(sid, section, seat).update();
        return sid;
    }

    private static long userWithRole(String email, String roleKey) {
        long uid = insert("INSERT INTO dbo.users (email, display_name) VALUES (N'" + email + "', N'" + email + "')", "users");
        jdbc.sql("INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id) SELECT ?, id, ? FROM dbo.roles WHERE role_key = ?")
                .params(uid, schoolA, roleKey).update();
        return uid;
    }

    private static long insert(String sql, String table) {
        jdbc.sql(sql).update();
        return jdbc.sql("SELECT CAST(IDENT_CURRENT(?) AS BIGINT)").param("dbo." + table).query(Long.class).single();
    }

    // ---- application under test --------------------------------------------------------------------------------

    @Configuration(proxyBeanMethods = false)
    @EnableWebSecurity
    @EnableAutoConfiguration(excludeName = {"org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration"})
    @Import({
        SubstituteDomainConfig.class,
        AttendanceDomainConfig.class,
        EnrollmentDomainConfig.class,
        SubstituteDeskController.class,
        SubstituteConsoleController.class,
        AccessLogWebConfig.class,
        PrivacyBlurFilter.class,
        StudentScopeService.class,
        AccessLogRepository.class
    })
    static class TestApp {

        @Bean
        TenantRegistry tenantRegistry() {
            return new TenantRegistry() {
                @Override public Optional<TenantDescriptor> findByHost(String h) { return "sub-w.test".equals(h) ? Optional.of(tenant) : Optional.empty(); }
                @Override public Optional<TenantDescriptor> findBySlug(String s) { return "sub-w".equals(s) ? Optional.of(tenant) : Optional.empty(); }
                @Override public List<TenantDescriptor> listActive() { return List.of(tenant); }
            };
        }

        @Bean(destroyMethod = "close")
        TenantPoolManager tenantPoolManager() {
            return new TenantPoolManager(10, 4);
        }

        @Bean
        OpsDataSourceProvider opsDataSourceProvider() {
            return OpsDataSourceProvider.multi(ds);
        }

        @Bean
        TrustedProxyMatcher trustedProxyMatcher() {
            return new TrustedProxyMatcher(List.of("127.0.0.1/32"));
        }

        @Bean
        DistrictRoutingFilter districtRoutingFilter(TenantRegistry registry, TrustedProxyMatcher proxies) {
            return new DistrictRoutingFilter(registry, proxies);
        }

        @Bean
        AuthSecrets authSecrets() {
            return new AuthSecrets(KEY);
        }

        @Bean
        AuthUserSecurityContextRepository authUserSecurityContextRepository() {
            return new AuthUserSecurityContextRepository(Clock.systemUTC(), Duration.ofHours(12));
        }

        @Bean
        SignInRateLimiter signInRateLimiter() {
            return new SignInRateLimiter(Clock.systemUTC());
        }

        @Bean
        SecurityFilterChain testSecurityChain(
                HttpSecurity http,
                AuthUserSecurityContextRepository contexts,
                TenantPoolManager pools,
                SubstituteDayPassService passes,
                SubstituteAccessService access) throws Exception {
            http
                    .securityContext(c -> c.securityContextRepository(contexts))
                    .requestCache(c -> c.requestCache(new NullRequestCache()))
                    .csrf(c -> c.csrfTokenRepository(new SessionCsrfTokenRepository()))
                    .sessionManagement(s -> s.sessionFixation(f -> f.newSession()))
                    .authorizeHttpRequests(a -> {
                        a.dispatcherTypeMatchers(DispatcherType.ASYNC, DispatcherType.ERROR).permitAll();
                        a.requestMatchers("/css/**", "/js/**", "/error").permitAll();
                        HydrogenSecurityConfig.applySubstituteRules(a);
                        a.anyRequest().hasAuthority("ROLE_USER");
                    })
                    .formLogin(f -> f.disable())
                    .httpBasic(b -> b.disable())
                    .addFilterBefore(new TestUserFilter(), AnonymousAuthenticationFilter.class)
                    .addFilterAfter(new AuthenticatedUserAttributeFilter(), AnonymousAuthenticationFilter.class)
                    .addFilterAfter(new SubPassValidationFilter(pools, passes), AuthenticatedUserAttributeFilter.class)
                    .addFilterAfter(new SubstituteOnlyAccountFilter(pools, access, Clock.systemUTC()),
                            SubPassValidationFilter.class);
            return http.build();
        }
    }

    /** Signs in the staff user named by {@code X-Test-User}, in place of a real sign-in. */
    static final class TestUserFilter extends OncePerRequestFilter {
        @Override
        protected void doFilterInternal(HttpServletRequest req, HttpServletResponse res, FilterChain chain)
                throws ServletException, IOException {
            String hdr = req.getHeader("X-Test-User");
            if (hdr != null && !hdr.isBlank()) {
                long uid = Long.parseLong(hdr);
                org.springframework.security.core.context.SecurityContextHolder.getContextHolderStrategy().getContext()
                        .setAuthentication(new HydrogenAuthentication(new AuthUser(
                                uid, "sub-w", "u" + uid + "@w.test", "User " + uid, AuthMethod.EMAIL_OTP, true,
                                Instant.now())));
            }
            chain.doFilter(req, res);
        }
    }
}
