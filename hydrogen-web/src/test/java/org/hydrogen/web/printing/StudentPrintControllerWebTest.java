package org.hydrogen.web.printing;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Types;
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
import org.hydrogen.domain.audit.AccessLogRepository;
import org.hydrogen.domain.auth.OtpDelivery;
import org.hydrogen.domain.home.HomeReachService;
import org.hydrogen.domain.printing.StudentPrintPacketService;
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
import org.hydrogen.web.ui.shell.UiShellContext;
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
import org.springframework.jdbc.core.SqlParameterValue;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

/**
 * Full Spring Boot + Spring Security (CSRF + SQL Server Spring Session) + JTE + PDF renderer integration
 * tests for Print Center Track P3 ({@link StudentPrintController}).
 */
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@SpringBootTest(
        classes = StudentPrintControllerWebTest.TestApp.class,
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "spring.flyway.enabled=false",
            "spring.main.banner-mode=off",
            "hydrogen.auth.session.secure-cookie=false",
            "hydrogen.auth.otp.max-per-email=100",
            "hydrogen.auth.otp.max-per-ip=200",
            "spring.autoconfigure.exclude=org.springframework.boot.session.jdbc.autoconfigure.JdbcSessionAutoConfiguration"
        })
class StudentPrintControllerWebTest {

    private static final String SLUG = "prt-p3";
    private static final String HOST = "prt-p3.test";
    private static final String MASTER_KEY = Base64.getEncoder().encodeToString(
            "0123456789abcdef0123456789abcdef".getBytes(StandardCharsets.US_ASCII));

    private static final List<String> BANNED_WORDS = List.of(
            "PowerSchool", "MISTAR", "Skyward", "Infinite Campus", "Synergy", "Aeries",
            "Metro", "SharePoint", "Office", "Windows");
    private static final Pattern INLINE_STYLE_ATTR = Pattern.compile("\\sstyle\\s*=", Pattern.CASE_INSENSITIVE);
    private static final Pattern INLINE_EVENT_ATTR = Pattern.compile("\\son[a-z]+\\s*=", Pattern.CASE_INSENSITIVE);
    private static final Pattern INLINE_SCRIPT_TAG =
            Pattern.compile("<script(?![^>]*\\bsrc=)[^>]*>", Pattern.CASE_INSENSITIVE);
    private static final Pattern RAW_HEX_COLOR = Pattern.compile("#[0-9a-fA-F]{3,8}\\b");
    private static final Pattern TD_VISIBLE_INPUT = Pattern.compile(
            "<td[^>]*>(?:(?!</td).)*(<select\\b|<textarea\\b|<input\\b(?![^>]*type\\s*=\\s*\"hidden\"))",
            Pattern.CASE_INSENSITIVE | Pattern.DOTALL);
    private static final Pattern CSRF_INPUT = Pattern.compile(
            "name=\"_csrf\"\\s+value=\"([^\"]+)\"|value=\"([^\"]+)\"\\s+name=\"_csrf\"");

    static final Map<String, String> OTP_CODES = new ConcurrentHashMap<>();

    private static String dbName;
    private static String dbOpsName;
    private static TenantPoolManager testPools;
    private static DriverManagerDataSource ds;
    private static DriverManagerDataSource opsDs;

    private static long schoolAId;
    private static long schoolBId;
    private static long schoolYearId;
    private static long term1Id;
    private static long studentOneId;
    private static long studentTwoId;
    private static long studentSchoolBId;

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
        dbName = SharedSqlServer.createDatabase("prt_p3_web");
        dbOpsName = SharedSqlServer.createDatabase("prt_p3_web_ops");
        HydrogenMigrator migrator = new HydrogenMigrator();
        migrator.migrateAllDistricts(List.of(district()), 1);
        opsDs = new DriverManagerDataSource(
                SharedSqlServer.jdbcUrl(dbOpsName), SharedSqlServer.username(), SharedSqlServer.password());
        migrator.migrateOps(opsDs);

        ds = new DriverManagerDataSource(
                SharedSqlServer.jdbcUrl(dbName), SharedSqlServer.username(), SharedSqlServer.password());
        JdbcClient jdbc = JdbcClient.create(ds);

        long districtId = insert(jdbc,
                "INSERT INTO dbo.districts (slug, name, phone) VALUES (N'prt-p3', N'Cedar Lakes Public Schools', N'555-010-2000')");
        schoolAId = insert(jdbc,
                "INSERT INTO dbo.schools (district_id, name, state_school_code) VALUES ("
                        + districtId + ", N'Northview High', N'05501')");
        schoolBId = insert(jdbc,
                "INSERT INTO dbo.schools (district_id, name, state_school_code) VALUES ("
                        + districtId + ", N'Lakewood Middle', N'05502')");

        schoolYearId = insert(jdbc,
                "INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) "
                        + "VALUES (N'2026-27', '2026-08-24', '2027-06-11', 1)");
        term1Id = insert(jdbc,
                "INSERT INTO dbo.terms (school_year_id, school_id, name, starts_on, ends_on, code, term_kind, is_current) "
                        + "VALUES (" + schoolYearId + ", NULL, N'Semester 1', '2026-08-24', '2027-01-22', N'S1', N'semester', 1)");

        long adminId = createUserWithRole(jdbc, "admin@prt-p3.test", "Taylor Admin", "district_admin", null);
        createUserWithRole(jdbc, "registrar-a@prt-p3.test", "Morgan Registrar", "registrar", schoolAId);
        createUserWithRole(jdbc, "driver@prt-p3.test", "Casey Driver", "bus_driver", schoolAId);
        long teacherId = createUser(jdbc, "rivera@prt-p3.test", "Ms. Rivera");

        long bellId = insert(jdbc,
                "INSERT INTO dbo.bell_schedules (school_id, school_year_id, name, schedule_kind, is_default, active) "
                        + "VALUES (" + schoolAId + ", " + schoolYearId + ", N'Regular Bell', N'regular', 1, 1)");
        long hrPeriodId = insert(jdbc,
                "INSERT INTO dbo.bell_periods (bell_schedule_id, period_number, code, name, starts_at, ends_at, instructional_minutes, is_homeroom, is_attendance_period, sort_order) "
                        + "VALUES (" + bellId + ", 0, N'HR', N'Homeroom', '08:00:00', '08:25:00', 25, 1, 1, 10)");
        long p1PeriodId = insert(jdbc,
                "INSERT INTO dbo.bell_periods (bell_schedule_id, period_number, code, name, starts_at, ends_at, instructional_minutes, is_homeroom, is_attendance_period, sort_order) "
                        + "VALUES (" + bellId + ", 1, N'P1', N'Period 1', '08:30:00', '09:20:00', 50, 0, 1, 20)");

        long hrCourseId = insert(jdbc,
                "INSERT INTO dbo.courses (district_id, school_id, course_code, title) VALUES ("
                        + districtId + ", " + schoolAId + ", N'HR100', N'Advisory Homeroom')");
        long mathCourseId = insert(jdbc,
                "INSERT INTO dbo.courses (district_id, school_id, course_code, title) VALUES ("
                        + districtId + ", " + schoolAId + ", N'MATH101', N'Algebra I')");

        long hrSectionId = insert(jdbc,
                "INSERT INTO dbo.sections (school_year_id, term_id, school_id, course_id, section_number, bell_period_id, rotation_day_code, room, active, is_homeroom) "
                        + "VALUES (" + schoolYearId + ", NULL, " + schoolAId + ", " + hrCourseId + ", N'01', " + hrPeriodId + ", NULL, N'204', 1, 1)");
        long mathSectionId = insert(jdbc,
                "INSERT INTO dbo.sections (school_year_id, term_id, school_id, course_id, section_number, bell_period_id, rotation_day_code, room, active, is_homeroom) "
                        + "VALUES (" + schoolYearId + ", " + term1Id + ", " + schoolAId + ", " + mathCourseId + ", N'01', " + p1PeriodId + ", N'A', N'110', 1, 0)");

        jdbc.sql("INSERT INTO dbo.section_teachers (section_id, user_id, teacher_role, active) VALUES (?, ?, N'primary', 1)")
                .params(hrSectionId, teacherId).update();
        jdbc.sql("INSERT INTO dbo.section_teachers (section_id, user_id, teacher_role, active) VALUES (?, ?, N'primary', 1)")
                .params(mathSectionId, teacherId).update();

        studentOneId = createStudentWithEnrollment(jdbc, schoolAId, "P3-1001", "Zoe", "Alvarez", "10");
        studentTwoId = createStudentWithEnrollment(jdbc, schoolAId, "P3-1002", "Liam", "Bennett", "09");
        studentSchoolBId = createStudentWithEnrollment(jdbc, schoolBId, "P3-2001", "Ethan", "Evans", "08");

        enrollSchedule(jdbc, studentOneId, hrSectionId);
        enrollSchedule(jdbc, studentOneId, mathSectionId);
        enrollSchedule(jdbc, studentTwoId, hrSectionId);

        long studentPortalUserId = createUser(jdbc, "zoe.student@prt-p3.test", "Zoe Alvarez");
        jdbc.sql("""
                INSERT INTO dbo.student_portal_accounts (student_id, user_id, email, enabled, provisioned_by_user_id)
                VALUES (?, ?, N'zoe.student@prt-p3.test', 1, ?)
                """).params(studentOneId, studentPortalUserId, adminId).update();
    }

    @AfterAll
    static void cleanup() {
        if (testPools != null) {
            testPools.close();
            testPools = null;
        }
        SharedSqlServer.dropDatabaseQuietly(dbName);
        SharedSqlServer.dropDatabaseQuietly(dbOpsName);
    }

    @Test
    void accessLogRouteSweepStaticHygieneAndNavigationWiringPass() throws Exception {
        AccessLogRouteSweep.assertNoViolations(handlerMapping);

        // Static CSS hygiene: zero raw hex, zero teal, zero shadows/gradients, zero external URLs, zero banned words
        Path cssPath = Path.of("src/main/resources/static/css/printing.css");
        String css = Files.readString(cssPath);
        assertThat(RAW_HEX_COLOR.matcher(css).find()).as("zero raw hex colors in printing.css").isFalse();
        assertThat(css.toLowerCase(Locale.ROOT))
                .doesNotContain("teal", "tier--3", "#007278", "#077568", "box-shadow", "gradient", "http://", "https://");
        assertNoBannedWords("printing.css", css);

        // Static JS hygiene
        Path jsPath = Path.of("src/main/resources/static/js/printing_preview.js");
        String js = Files.readString(jsPath);
        assertThat(js).doesNotContain(".style.", "http://", "https://");
        assertNoBannedWords("printing_preview.js", js);

        // JTE templates hygiene
        for (String rel : List.of(
                "src/main/jte/printing/pivots.jte",
                "src/main/jte/printing/schedules.jte",
                "src/main/jte/printing/first_day.jte",
                "src/main/jte/printing/schedule_print.jte",
                "src/main/jte/printing/first_day_print.jte")) {
            String src = Files.readString(Path.of(rel));
            assertNoBannedWords(rel, src);
            assertThat(src.toLowerCase(Locale.ROOT)).doesNotContain("--ui-teal", "tier--3", "#007278", "#077568");
            assertThat(src).doesNotContain("app-button--raised", "app-button--outlined", "app-button--quiet", "sx-button");
            assertThat(src).doesNotContain("<svg");
            assertThat(INLINE_STYLE_ATTR.matcher(src).find()).as("zero inline style in " + rel).isFalse();
            assertThat(INLINE_EVENT_ATTR.matcher(src).find()).as("zero inline event in " + rel).isFalse();
            assertThat(INLINE_SCRIPT_TAG.matcher(src).find()).as("zero inline script in " + rel).isFalse();
        }

        // ShellNavigation & UiShellContext wiring
        ShellNavigation.NavigationView baseline = ShellNavigation.baseline();
        ShellNavigation.NavArea enrollment = baseline.areas().stream()
                .filter(a -> "enrollment".equals(a.id()))
                .findFirst()
                .orElseThrow();
        assertThat(enrollment.reports()).extracting(ShellNavigation.NavLink::href)
                .contains("/printing");
        assertThat(enrollment.reports()).extracting(ShellNavigation.NavLink::label)
                .contains("Print Center");

        assertThat(UiShellContext.moduleHref("Print Center")).isEqualTo("/printing");
        assertThat(UiShellContext.moduleHref("Bulk Print Center")).isEqualTo("/printing");
        assertThat(UiShellContext.moduleHref("First Day Sheets")).isEqualTo("/printing?tab=first-day");
    }

    @Test
    void rbacForbidsStudentsAndNoScopeUsersAndEnforcesBuildingScopeAndCsrf() throws Exception {
        // Student portal account has NO staff student scope -> 403 everywhere
        SessionClient studentUser = signIn("zoe.student@prt-p3.test");
        assertThat(studentUser.get("/printing").statusCode()).isEqualTo(403);
        assertThat(studentUser.get("/printing?tab=first-day").statusCode()).isEqualTo(403);
        assertThat(studentUser.getBytes("/students/" + studentOneId + "/schedule/pdf").statusCode()).isEqualTo(403);
        assertThat(studentUser.get("/students/" + studentOneId + "/schedule/print").statusCode()).isEqualTo(403);
        assertThat(studentUser.getBytes("/students/" + studentOneId + "/first-day-sheet/pdf").statusCode()).isEqualTo(403);
        assertThat(studentUser.get("/students/" + studentOneId + "/first-day-sheet/print").statusCode()).isEqualTo(403);

        // Staff role with NO_STUDENTS scope -> 403
        SessionClient driver = signIn("driver@prt-p3.test");
        assertThat(driver.get("/printing").statusCode()).isEqualTo(403);
        assertThat(driver.getBytes("/students/" + studentOneId + "/schedule/pdf").statusCode()).isEqualTo(403);

        // Building-scoped registrar: allowed for School A, forbidden for School B
        SessionClient registrarA = signIn("registrar-a@prt-p3.test");
        assertThat(registrarA.get("/printing").statusCode()).isEqualTo(200);
        assertThat(registrarA.getBytes("/students/" + studentOneId + "/schedule/pdf").statusCode()).isEqualTo(200);
        assertThat(registrarA.getBytes("/students/" + studentSchoolBId + "/schedule/pdf").statusCode()).isEqualTo(403);
        assertThat(registrarA.get("/students/" + studentSchoolBId + "/first-day-sheet/print").statusCode()).isEqualTo(403);

        // Missing CSRF on POST returns 403
        SessionClient admin = signIn("admin@prt-p3.test");
        assertThat(admin.postBytes("/printing/schedules/pdf", Map.of("layoutMode", "ONE_PER_PAGE")).statusCode())
                .isEqualTo(403);
        assertThat(admin.post("/printing/schedules/preview", Map.of("layoutMode", "ONE_PER_PAGE")).statusCode())
                .isEqualTo(403);
        assertThat(admin.postBytes("/printing/first-day/pdf", Map.of("welcomeHeading", "Welcome")).statusCode())
                .isEqualTo(403);
        assertThat(admin.post("/printing/first-day/preview", Map.of("welcomeHeading", "Welcome")).statusCode())
                .isEqualTo(403);
    }

    @Test
    void bulkPrintCenterSchedulesAndFirstDayPdfsAndPreviewsWork() throws Exception {
        SessionClient admin = signIn("admin@prt-p3.test");

        // Schedules tab GET
        HttpResponse<String> schedTab = admin.get("/printing");
        assertThat(schedTab.statusCode()).isEqualTo(200);
        assertSecurityHeaders(schedTab);
        assertRenderedHtmlHygiene("/printing", schedTab.body());
        assertThat(schedTab.body())
                .contains("Bulk Print Center")
                .contains("Download PDF Packet")
                .contains("Browser Print Preview")
                .contains("Zoe Alvarez")
                .contains("P3-1001");

        String csrf = extractCsrf(schedTab.body());

        // Bulk Schedules PDF (ONE_PER_PAGE)
        HttpResponse<byte[]> bulkSchedPdf = admin.postBytes("/printing/schedules/pdf", Map.of(
                "_csrf", csrf,
                "schoolId", Long.toString(schoolAId),
                "schoolYearId", Long.toString(schoolYearId),
                "termId", Long.toString(term1Id),
                "layoutMode", "ONE_PER_PAGE",
                "includeHomeroomDividers", "true",
                "includeBusSummary", "true"));
        assertPdfResponse(bulkSchedPdf, "student-schedules-packet.pdf");

        // Bulk Schedules PDF (TWO_UP)
        HttpResponse<byte[]> bulkSchedTwoUpPdf = admin.postBytes("/printing/schedules/pdf", Map.of(
                "_csrf", csrf,
                "schoolId", Long.toString(schoolAId),
                "layoutMode", "TWO_UP",
                "includeHomeroomDividers", "true"));
        assertPdfResponse(bulkSchedTwoUpPdf, "student-schedules-packet.pdf");

        // Bulk Schedules HTML Preview
        HttpResponse<String> bulkSchedPreview = admin.post("/printing/schedules/preview", Map.of(
                "_csrf", csrf,
                "schoolId", Long.toString(schoolAId),
                "layoutMode", "TWO_UP",
                "includeHomeroomDividers", "true",
                "includeBusSummary", "true"));
        assertThat(bulkSchedPreview.statusCode()).isEqualTo(200);
        assertSecurityHeaders(bulkSchedPreview);
        assertRenderedHtmlHygiene("/printing/schedules/preview", bulkSchedPreview.body());
        assertThat(bulkSchedPreview.body())
                .contains("data-print-now")
                .contains("/js/printing_preview.js")
                .contains("Zoe Alvarez")
                .contains("MATH101");

        // First Day Sheets tab GET
        HttpResponse<String> firstDayTab = admin.get("/printing?tab=first-day");
        assertThat(firstDayTab.statusCode()).isEqualTo(200);
        assertSecurityHeaders(firstDayTab);
        assertRenderedHtmlHygiene("/printing?tab=first-day", firstDayTab.body());
        assertThat(firstDayTab.body())
                .contains("Download First Day PDFs")
                .contains("Portal logins ready")
                .contains("Provisioned")
                .contains("Pending")
                .contains("/sign-in");

        String fdCsrf = extractCsrf(firstDayTab.body());

        // Bulk First Day PDF
        HttpResponse<byte[]> bulkFirstDayPdf = admin.postBytes("/printing/first-day/pdf", Map.of(
                "_csrf", fdCsrf,
                "schoolId", Long.toString(schoolAId),
                "includeSchedule", "true",
                "includeBusSummary", "true",
                "includeLoginGuide", "true",
                "includeAppBox", "true",
                "welcomeHeading", "Welcome Back · First Day Sheet",
                "welcomeMessage", "Have a great start to the school year!"));
        assertPdfResponse(bulkFirstDayPdf, "first-day-sheets-packet.pdf");

        // Bulk First Day HTML Preview
        HttpResponse<String> bulkFirstDayPreview = admin.post("/printing/first-day/preview", Map.of(
                "_csrf", fdCsrf,
                "schoolId", Long.toString(schoolAId),
                "includeSchedule", "true",
                "includeBusSummary", "true",
                "includeLoginGuide", "true",
                "includeAppBox", "true",
                "welcomeHeading", "Welcome Back · First Day Sheet"));
        assertThat(bulkFirstDayPreview.statusCode()).isEqualTo(200);
        assertSecurityHeaders(bulkFirstDayPreview);
        assertRenderedHtmlHygiene("/printing/first-day/preview", bulkFirstDayPreview.body());
        assertThat(bulkFirstDayPreview.body())
                .contains("data-print-now")
                .contains("How to Log In to the Student Portal")
                .contains("Coming Soon")
                .contains("zoe.student@prt-p3.test")
                .contains("Pre-provisioning notice");
    }

    @Test
    void individualStudentPrintEndpointsWorkAndReturn404ForMissingStudent() throws Exception {
        SessionClient admin = signIn("admin@prt-p3.test");

        HttpResponse<byte[]> singleSchedPdf = admin.getBytes("/students/" + studentOneId + "/schedule/pdf");
        assertPdfResponse(singleSchedPdf, "student-schedule-P3-1001.pdf");

        HttpResponse<String> singleSchedPrint = admin.get("/students/" + studentOneId + "/schedule/print");
        assertThat(singleSchedPrint.statusCode()).isEqualTo(200);
        assertSecurityHeaders(singleSchedPrint);
        assertRenderedHtmlHygiene("/students/{id}/schedule/print", singleSchedPrint.body());
        assertThat(singleSchedPrint.body()).contains("Zoe Alvarez").contains("MATH101").contains("data-print-now");

        HttpResponse<byte[]> singleFirstDayPdf = admin.getBytes("/students/" + studentOneId + "/first-day-sheet/pdf");
        assertPdfResponse(singleFirstDayPdf, "first-day-sheet-P3-1001.pdf");

        HttpResponse<String> singleFirstDayPrint = admin.get("/students/" + studentOneId + "/first-day-sheet/print");
        assertThat(singleFirstDayPrint.statusCode()).isEqualTo(200);
        assertSecurityHeaders(singleFirstDayPrint);
        assertRenderedHtmlHygiene("/students/{id}/first-day-sheet/print", singleFirstDayPrint.body());
        assertThat(singleFirstDayPrint.body())
                .contains("Zoe Alvarez")
                .contains("zoe.student@prt-p3.test")
                .contains("Coming Soon")
                .contains("data-print-now");

        // Missing student -> 404
        assertThat(admin.getBytes("/students/99999999/schedule/pdf").statusCode()).isEqualTo(404);
        assertThat(admin.getBytes("/students/99999999/first-day-sheet/pdf").statusCode()).isEqualTo(404);
    }

    // ---- Assertions & HTTP Helpers ---------------------------------------------------------------------

    private static void assertPdfResponse(HttpResponse<byte[]> resp, String expectedFilename) {
        assertThat(resp.statusCode()).isEqualTo(200);
        assertSecurityHeaders(resp);
        assertThat(resp.headers().firstValue("Content-Type"))
                .hasValueSatisfying(v -> assertThat(v).startsWith("application/pdf"));
        assertThat(resp.headers().firstValue("Content-Disposition"))
                .hasValueSatisfying(v -> assertThat(v).contains("attachment").contains(expectedFilename));
        byte[] bytes = resp.body();
        assertThat(bytes).isNotNull().hasSizeGreaterThan(100);
        assertThat(new String(bytes, 0, 5, StandardCharsets.US_ASCII)).isEqualTo("%PDF-");
    }

    private static void assertSecurityHeaders(HttpResponse<?> resp) {
        assertThat(resp.headers().firstValue("Cache-Control")).hasValue("private, no-store");
        assertThat(resp.headers().firstValue("Vary")).hasValueSatisfying(v -> assertThat(v).contains("Cookie"));
        assertThat(resp.headers().firstValue("X-Content-Type-Options")).hasValue("nosniff");
    }

    private static void assertRenderedHtmlHygiene(String path, String html) {
        assertNoBannedWords(path, html);
        assertThat(html.toLowerCase(Locale.ROOT)).doesNotContain("--ui-teal", "tier--3", "#007278", "#077568");
        assertThat(INLINE_STYLE_ATTR.matcher(html).find()).as("zero inline style on " + path).isFalse();
        assertThat(INLINE_EVENT_ATTR.matcher(html).find()).as("zero inline events on " + path).isFalse();
        assertThat(INLINE_SCRIPT_TAG.matcher(html).find()).as("zero inline script on " + path).isFalse();
        assertThat(TD_VISIBLE_INPUT.matcher(html).find()).as("zero bare inputs in <td> on " + path).isFalse();
    }

    private static void assertNoBannedWords(String where, String content) {
        String lower = content.toLowerCase(Locale.ROOT);
        for (String banned : BANNED_WORDS) {
            assertThat(lower).as("%s must not contain banned word %s", where, banned)
                    .doesNotContain(banned.toLowerCase(Locale.ROOT));
        }
    }

    private static String extractCsrf(String html) {
        Matcher m = CSRF_INPUT.matcher(html);
        assertThat(m.find()).as("CSRF hidden input present").isTrue();
        return m.group(1) != null ? m.group(1) : m.group(2);
    }

    private SessionClient signIn(String email) throws Exception {
        SessionClient client = new SessionClient("127.0.0.1");
        HttpResponse<String> signInGet = client.get("/sign-in");
        String csrf = extractCsrf(signInGet.body());
        HttpResponse<String> reqOtp = client.post("/sign-in/email", Map.of("_csrf", csrf, "email", email));
        assertThat(reqOtp.statusCode()).isIn(200, 302, 303);
        String code = OTP_CODES.get(email.toLowerCase(Locale.ROOT));
        assertThat(code).as("OTP code issued for " + email).isNotNull();
        String verifyCsrf = extractCsrf(reqOtp.body());
        HttpResponse<String> verifyResp = client.post("/sign-in/email/verify", Map.of(
                "_csrf", verifyCsrf, "email", email, "code", code));
        assertThat(verifyResp.statusCode()).isIn(302, 303);
        return client;
    }

    private final class SessionClient {
        private final HttpClient http = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();
        private final Map<String, String> cookies = new LinkedHashMap<>();
        private final String forwardedFor;

        SessionClient(String forwardedFor) {
            this.forwardedFor = forwardedFor;
        }

        HttpResponse<String> get(String path) throws Exception {
            HttpRequest.Builder req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                    .header("X-Forwarded-Host", HOST)
                    .header("X-Forwarded-For", forwardedFor)
                    .header("Accept", "text/html")
                    .GET();
            applyCookies(req);
            HttpResponse<String> resp = http.send(req.build(), HttpResponse.BodyHandlers.ofString());
            captureCookies(resp);
            return resp;
        }

        HttpResponse<byte[]> getBytes(String path) throws Exception {
            HttpRequest.Builder req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                    .header("X-Forwarded-Host", HOST)
                    .header("X-Forwarded-For", forwardedFor)
                    .header("Accept", "application/pdf, text/html, */*")
                    .GET();
            applyCookies(req);
            HttpResponse<byte[]> resp = http.send(req.build(), HttpResponse.BodyHandlers.ofByteArray());
            captureCookies(resp);
            return resp;
        }

        HttpResponse<String> post(String path, Map<String, String> form) throws Exception {
            HttpRequest.Builder req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                    .header("X-Forwarded-Host", HOST)
                    .header("X-Forwarded-For", forwardedFor)
                    .header("Accept", "text/html")
                    .header("Content-Type", "application/x-www-form-urlencoded")
                    .POST(HttpRequest.BodyPublishers.ofString(encodeForm(form)));
            applyCookies(req);
            HttpResponse<String> resp = http.send(req.build(), HttpResponse.BodyHandlers.ofString());
            captureCookies(resp);
            return resp;
        }

        HttpResponse<byte[]> postBytes(String path, Map<String, String> form) throws Exception {
            HttpRequest.Builder req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                    .header("X-Forwarded-Host", HOST)
                    .header("X-Forwarded-For", forwardedFor)
                    .header("Accept", "application/pdf, */*")
                    .header("Content-Type", "application/x-www-form-urlencoded")
                    .POST(HttpRequest.BodyPublishers.ofString(encodeForm(form)));
            applyCookies(req);
            HttpResponse<byte[]> resp = http.send(req.build(), HttpResponse.BodyHandlers.ofByteArray());
            captureCookies(resp);
            return resp;
        }

        private String encodeForm(Map<String, String> form) {
            StringBuilder body = new StringBuilder();
            for (var e : form.entrySet()) {
                if (!body.isEmpty()) {
                    body.append('&');
                }
                body.append(URLEncoder.encode(e.getKey(), StandardCharsets.UTF_8))
                        .append('=')
                        .append(URLEncoder.encode(e.getValue(), StandardCharsets.UTF_8));
            }
            return body.toString();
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

    // ---- Database Seed Helpers -------------------------------------------------------------------------

    private static long createUser(JdbcClient jdbc, String email, String displayName) {
        return insert(jdbc, "INSERT INTO dbo.users (email, display_name, status) VALUES (N'"
                + email + "', N'" + displayName + "', N'active')");
    }

    private static long createUserWithRole(
            JdbcClient jdbc, String email, String displayName, String roleKey, Long schoolId) {
        long userId = createUser(jdbc, email, displayName);
        long roleId = jdbc.sql("SELECT id FROM dbo.roles WHERE role_key = ?")
                .param(roleKey)
                .query(Long.class)
                .single();
        jdbc.sql("INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id, active) VALUES (?, ?, ?, 1)")
                .params(userId, roleId, new SqlParameterValue(Types.BIGINT, schoolId))
                .update();
        return userId;
    }

    private static long createStudentWithEnrollment(
            JdbcClient jdbc, long schoolId, String sisId, String firstName, String lastName, String gradeLevel) {
        long studentId = insert(jdbc,
                "INSERT INTO dbo.students (school_id, sis_id, first_name, last_name, grade_level, status) "
                        + "VALUES (" + schoolId + ", N'" + sisId + "', N'" + firstName + "', N'" + lastName
                        + "', N'" + gradeLevel + "', N'active')");
        jdbc.sql("""
                INSERT INTO dbo.enrollments
                    (student_id, school_id, school_year_id, grade_level, start_date, is_primary, status)
                VALUES (?, ?, ?, ?, '2026-08-24', 1, N'active')
                """).params(studentId, schoolId, schoolYearId, gradeLevel).update();
        return studentId;
    }

    private static void enrollSchedule(JdbcClient jdbc, long studentId, long sectionId) {
        jdbc.sql("""
                INSERT INTO dbo.student_schedules (student_id, section_id, start_date, status)
                VALUES (?, ?, '2026-08-24', N'active')
                """).params(studentId, sectionId).update();
    }

    private static long insert(JdbcClient jdbc, String sql) {
        return jdbc.sql(sql + "; SELECT CAST(SCOPE_IDENTITY() AS BIGINT);").query(Long.class).single();
    }

    private static TenantDescriptor district() {
        return new TenantDescriptor(
                SLUG,
                "Cedar Lakes Public Schools",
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
        HydrogenSecurityConfig.class,
        HydrogenSessionConfig.class,
        SignInController.class,
        StudentScopeService.class,
        StudentPrintPacketService.class,
        HomeReachService.class,
        ShellNavigation.class,
        UiShellRegistry.class,
        UiShellRepository.class,
        UiShellFilter.class,
        StudentPrintController.class,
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
