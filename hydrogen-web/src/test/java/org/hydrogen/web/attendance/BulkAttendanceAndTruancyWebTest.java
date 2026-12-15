package org.hydrogen.web.attendance;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalTime;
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
import org.hydrogen.domain.attendance.AttendanceDomainConfig;
import org.hydrogen.domain.attendance.AttendanceProductivityDomainConfig;
import org.hydrogen.domain.attendance.AttendanceSettings;
import org.hydrogen.domain.audit.AccessLogRepository;
import org.hydrogen.domain.auth.OtpDelivery;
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

/**
 * End-to-end Spring Boot + Spring Security (CSRF + SQL Server Spring Session) + JTE + live SQL Server
 * tests for Pilot Wave 2 Track 2B ({@code V045}): {@link BulkAttendanceController} and {@link TruancyController}.
 */
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@SpringBootTest(
        classes = BulkAttendanceAndTruancyWebTest.TestApp.class,
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "spring.flyway.enabled=false",
            "spring.main.banner-mode=off",
            "hydrogen.auth.session.secure-cookie=false",
            "hydrogen.auth.otp.max-per-email=100",
            "hydrogen.auth.otp.max-per-ip=200",
            "spring.autoconfigure.exclude=org.springframework.boot.session.jdbc.autoconfigure.JdbcSessionAutoConfiguration"
        })
class BulkAttendanceAndTruancyWebTest {

    private static final String HOST = "att-2b.test";
    private static final LocalDate FIXED_TODAY = LocalDate.of(2026, 11, 16); // Monday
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

    static final Map<String, String> OTP_CODES = new ConcurrentHashMap<>();

    private static String dbName;
    private static String dbOpsName;
    private static TenantPoolManager testPools;
    private static DriverManagerDataSource ds;

    private static long schoolId;
    private static long schoolYearId;
    private static long routeId;
    private static long studentArabicId;
    private static long studentSpanishId;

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
    static void migrateAndSeed() throws SQLException {
        dbName = SharedSqlServer.createDatabase("att_2b_web");
        dbOpsName = SharedSqlServer.createDatabase("att_2b_ops");
        HydrogenMigrator migrator = new HydrogenMigrator();
        migrator.migrateAllDistricts(List.of(district()), 1);
        migrator.migrateOps(new DriverManagerDataSource(
                SharedSqlServer.jdbcUrl(dbOpsName), SharedSqlServer.username(), SharedSqlServer.password()));

        ds = new DriverManagerDataSource(
                SharedSqlServer.jdbcUrl(dbName), SharedSqlServer.username(), SharedSqlServer.password());
        JdbcClient jdbc = JdbcClient.create(ds);

        long districtId = insert(jdbc, "INSERT INTO dbo.districts (slug, name) VALUES (N'att-2b', N'Huron Valley Schools')");
        schoolId = insert(jdbc, "INSERT INTO dbo.schools (district_id, name) VALUES (" + districtId + ", N'Huron High School')");
        schoolYearId = insert(jdbc, "INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) "
                + "VALUES (N'2026-27', '2026-08-25', '2027-06-15', 1)");
        long termId = insert(jdbc, "INSERT INTO dbo.terms (school_year_id, school_id, name, code, term_kind, is_current, starts_on, ends_on) "
                + "VALUES (" + schoolYearId + ", NULL, N'Fall 2026', N'S1', N'semester', 1, '2026-08-25', '2027-01-22')");

        createUserWithRole(jdbc, "admin@att-2b.test", "Alex Admin", "district_admin", null);
        createUserWithRole(jdbc, "clerk@att-2b.test", "Casey Clerk", "attendance_clerk", schoolId);
        long counselorId = createUserWithRole(jdbc, "counselor@att-2b.test", "Jordan Counselor", "counselor", schoolId);
        createUserWithRole(jdbc, "teacher@att-2b.test", "Taylor Teacher", "teacher", schoolId);

        long bellId = insert(jdbc, "INSERT INTO dbo.bell_schedules (school_id, school_year_id, name, is_default) "
                + "VALUES (" + schoolId + ", " + schoolYearId + ", N'Regular', 1)");
        long p1Id = insert(jdbc, "INSERT INTO dbo.bell_periods (bell_schedule_id, period_number, code, name, starts_at, ends_at, instructional_minutes, is_attendance_period, sort_order) "
                + "VALUES (" + bellId + ", 1, N'P1', N'Period 1', '08:00:00', '08:50:00', 50, 1, 10)");
        long courseId = insert(jdbc, "INSERT INTO dbo.courses (district_id, school_id, course_code, title) "
                + "VALUES (" + districtId + ", " + schoolId + ", N'ENG101', N'English 10')");
        long sectionId = insert(jdbc, "INSERT INTO dbo.sections (school_year_id, term_id, school_id, course_id, section_number, bell_period_id, takes_attendance, active) "
                + "VALUES (" + schoolYearId + ", " + termId + ", " + schoolId + ", " + courseId + ", N'01', " + p1Id + ", 1, 1)");

        studentArabicId = createStudent(jdbc, schoolId, schoolYearId, "W2B-101", "Layla", "Mansour", "10");
        studentSpanishId = createStudent(jdbc, schoolId, schoolYearId, "W2B-102", "Mateo", "Cruz", "11");

        jdbc.sql("INSERT INTO dbo.student_schedules (student_id, section_id, start_date, status) VALUES (?, ?, '2026-08-25', N'active')")
                .params(studentArabicId, sectionId).update();
        jdbc.sql("INSERT INTO dbo.student_schedules (student_id, section_id, start_date, status) VALUES (?, ?, '2026-08-25', N'active')")
                .params(studentSpanishId, sectionId).update();

        // Bus route with both students riding Monday (days_mask = 31)
        routeId = insert(jdbc, "INSERT INTO dbo.transport_routes (school_year_id, school_id, route_code, route_name, leg_type, active) "
                + "VALUES (" + schoolYearId + ", " + schoolId + ", N'R14', N'North Loop', N'am', 1)");
        jdbc.sql("INSERT INTO dbo.student_transport_assignments (student_id, school_year_id, leg_type, route_id, days_mask, effective_from, active) "
                + "VALUES (?, ?, N'am', ?, 31, '2026-08-25', 1)").params(studentArabicId, schoolYearId, routeId).update();
        jdbc.sql("INSERT INTO dbo.student_transport_assignments (student_id, school_year_id, leg_type, route_id, days_mask, effective_from, active) "
                + "VALUES (?, ?, N'am', ?, 31, '2026-08-25', 1)").params(studentSpanishId, schoolYearId, routeId).update();

        // Assign ONLY studentArabicId to counselor caseload.
        jdbc.sql("INSERT INTO dbo.student_counselor_assignments (student_id, school_id, school_year_id, counselor_user_id, is_primary, assignment_reason, effective_from, active) "
                + "VALUES (?, ?, ?, ?, 1, N'manual_override', '2026-08-25', 1)")
                .params(studentArabicId, schoolId, schoolYearId, counselorId).update();

        // Link guardians with preferred languages.
        linkGuardian(jdbc, studentArabicId, "Nadia", "Mansour", "Arabic");
        linkGuardian(jdbc, studentSpanishId, "Elena", "Cruz", "Spanish");

        // Seed daily attendances so both students exceed truancy thresholds.
        seedDailyDays(jdbc, studentArabicId, schoolId, LocalDate.of(2026, 9, 1), 7, "present");
        seedDailyDays(jdbc, studentArabicId, schoolId, LocalDate.of(2026, 9, 15), 4, "absent_unexcused");
        seedDailyDays(jdbc, studentSpanishId, schoolId, LocalDate.of(2026, 9, 1), 6, "present");
        seedDailyDays(jdbc, studentSpanishId, schoolId, LocalDate.of(2026, 9, 15), 6, "absent_unexcused");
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
    void allTrack2bRoutesPassAccessLogRouteSweep() {
        AccessLogRouteSweep.assertNoViolations(handlerMapping);
    }

    @Test
    void track2bCssAndJteTemplatesPassStrictHygieneChecks() throws Exception {
        Path cssPath = Path.of("src/main/resources/static/css/attendance_bulk_truancy.css");
        String css = Files.readString(cssPath, StandardCharsets.UTF_8);
        String cssLower = css.toLowerCase(Locale.ROOT);
        assertThat(RAW_HEX_COLOR.matcher(css).find()).as("zero raw hex colors in attendance_bulk_truancy.css").isFalse();
        assertThat(cssLower)
                .doesNotContain("007278")
                .doesNotContain("077568")
                .doesNotContain("--ui-teal")
                .doesNotContain("tier--3")
                .doesNotContain("box-shadow")
                .doesNotContain("gradient")
                .doesNotContain("http://")
                .doesNotContain("https://");
        for (String banned : BANNED_WORDS) {
            assertThat(cssLower).as("CSS must not contain banned word '%s'", banned)
                    .doesNotContain(banned.toLowerCase(Locale.ROOT));
        }

        for (String name : List.of("bulk_entry.jte", "truancy.jte", "truancy_notice_print.jte")) {
            Path p = Path.of("src/main/jte/attendance", name);
            String src = Files.readString(p, StandardCharsets.UTF_8);
            String lower = src.toLowerCase(Locale.ROOT);
            assertThat(INLINE_STYLE_ATTR.matcher(src).find()).as("zero inline style= in %s", name).isFalse();
            assertThat(INLINE_EVENT_ATTR.matcher(src).find()).as("zero inline on*= in %s", name).isFalse();
            assertThat(INLINE_SCRIPT_TAG.matcher(src).find()).as("zero inline <script> in %s", name).isFalse();
            assertThat(TD_VISIBLE_INPUT.matcher(src).find()).as("zero bare visible inputs in <td> in %s", name).isFalse();
            assertThat(lower)
                    .doesNotContain("app-button--raised")
                    .doesNotContain("app-button--outlined")
                    .doesNotContain("app-button--quiet")
                    .doesNotContain("sx-button")
                    .doesNotContain("007278")
                    .doesNotContain("077568")
                    .doesNotContain("--ui-teal")
                    .doesNotContain("<svg")
                    .doesNotContain("http://")
                    .doesNotContain("https://");
            for (String banned : BANNED_WORDS) {
                assertThat(lower).as("%s must not contain banned word '%s'", name, banned)
                        .doesNotContain(banned.toLowerCase(Locale.ROOT));
            }
        }
    }

    @Test
    void endToEndBulkEntryTruancyCaseloadRtlPrintAndPdfExports() throws Exception {
        Browser admin = signedIn("admin@att-2b.test");
        Browser clerk = signedIn("clerk@att-2b.test");
        Browser counselor = signedIn("counselor@att-2b.test");
        Browser teacher = signedIn("teacher@att-2b.test");

        // 1. RBAC: teacher is 403 on both screens; counselor is 403 on bulk entry & policy update.
        assertThat(teacher.get("/attendance/clerk/bulk").statusCode()).isEqualTo(403);
        assertThat(teacher.get("/attendance/truancy").statusCode()).isEqualTo(403);
        assertThat(counselor.get("/attendance/clerk/bulk").statusCode()).isEqualTo(403);

        // 2. Bulk Entry GET -> Preview -> Commit (with CSRF enforcement).
        HttpResponse<String> bulkPage = clerk.get("/attendance/clerk/bulk?date=" + FIXED_TODAY);
        assertThat(bulkPage.statusCode()).isEqualTo(200);
        assertNoStoreHeaders(bulkPage);
        assertRenderedHtmlHygiene(bulkPage.body(), false);
        String clerkCsrf = extractCsrf(bulkPage.body());

        // Missing CSRF is rejected with 403.
        assertThat(clerk.post("/attendance/clerk/bulk/preview", Map.of(
                "schoolId", String.valueOf(schoolId),
                "targetKind", "bus_route",
                "routeId", String.valueOf(routeId),
                "startDate", FIXED_TODAY.toString(),
                "endDate", FIXED_TODAY.toString(),
                "attendanceCode", "T")).statusCode()).isEqualTo(403);

        // Preview Bus Route 14 on Monday
        HttpResponse<String> previewResp = clerk.post("/attendance/clerk/bulk/preview", Map.ofEntries(
                Map.entry("_csrf", clerkCsrf),
                Map.entry("schoolId", String.valueOf(schoolId)),
                Map.entry("targetKind", "bus_route"),
                Map.entry("routeId", String.valueOf(routeId)),
                Map.entry("startDate", FIXED_TODAY.toString()),
                Map.entry("endDate", FIXED_TODAY.toString()),
                Map.entry("periodScope", "full_day"),
                Map.entry("attendanceCode", "T"),
                Map.entry("lockMarks", "true"),
                Map.entry("overwriteLocked", "false"),
                Map.entry("comment", "Route 14 late arrival")));
        assertThat(previewResp.statusCode()).isEqualTo(200);
        assertNoStoreHeaders(previewResp);
        assertRenderedHtmlHygiene(previewResp.body(), false);
        assertThat(previewResp.body()).contains("W2B-101").contains("W2B-102").contains("Apply bulk marks (2)");

        // Commit bulk marks
        HttpResponse<String> commitResp = clerk.post("/attendance/clerk/bulk/commit", Map.ofEntries(
                Map.entry("_csrf", clerkCsrf),
                Map.entry("schoolId", String.valueOf(schoolId)),
                Map.entry("targetKind", "bus_route"),
                Map.entry("routeId", String.valueOf(routeId)),
                Map.entry("startDate", FIXED_TODAY.toString()),
                Map.entry("endDate", FIXED_TODAY.toString()),
                Map.entry("periodScope", "full_day"),
                Map.entry("attendanceCode", "T"),
                Map.entry("lockMarks", "true"),
                Map.entry("overwriteLocked", "false"),
                Map.entry("comment", "Route 14 late arrival")));
        assertThat(commitResp.statusCode()).isEqualTo(303);

        HttpResponse<String> afterCommit = clerk.get("/attendance/clerk/bulk?date=" + FIXED_TODAY);
        assertThat(afterCommit.statusCode()).isEqualTo(200);
        assertThat(afterCommit.body()).contains("Applied 2 bulk marks").contains("Route 14 late arrival");

        // 3. Counselor caseload scoping on /attendance/truancy (sees Layla Mansour, NOT Mateo Cruz).
        HttpResponse<String> counselorTruancy = counselor.get("/attendance/truancy");
        assertThat(counselorTruancy.statusCode()).isEqualTo(200);
        assertNoStoreHeaders(counselorTruancy);
        assertRenderedHtmlHygiene(counselorTruancy.body(), false);
        assertThat(counselorTruancy.body()).contains("W2B-101").doesNotContain("W2B-102");

        String counselorCsrf = extractCsrf(counselorTruancy.body());
        assertThat(counselor.post("/attendance/truancy/policy", Map.of(
                "_csrf", counselorCsrf,
                "tier1UnexcusedDays", "4",
                "tier2UnexcusedDays", "6",
                "tier3UnexcusedDays", "12",
                "chronicAbsenteeismPct", "10",
                "minEnrolledDays", "10",
                "noticeLanguageFallback", "en")).statusCode()).isEqualTo(403);

        // 4. Clerk issues Arabic notice for Layla Mansour -> /print renders byte-0 RTL, /pdf redirects to /print?scriptNotice=1.
        HttpResponse<String> clerkTruancy = clerk.get("/attendance/truancy");
        assertThat(clerkTruancy.statusCode()).isEqualTo(200);
        assertRenderedHtmlHygiene(clerkTruancy.body(), false);
        assertThat(clerkTruancy.body()).contains("W2B-101").contains("W2B-102");

        HttpResponse<String> arIssue = clerk.post("/attendance/truancy/notices", Map.of(
                "_csrf", clerkCsrf,
                "studentId", String.valueOf(studentArabicId),
                "schoolYearId", String.valueOf(schoolYearId),
                "tier", "tier_1",
                "languageCode", "ar",
                "deliveryChannel", "print_letter"));
        assertThat(arIssue.statusCode()).isEqualTo(303);

        long arNoticeId = JdbcClient.create(ds)
                .sql("SELECT id FROM dbo.attendance_truancy_notices WHERE student_id = ? AND tier = N'tier_1'")
                .param(studentArabicId).query(Long.class).single();

        HttpResponse<String> arPrint = clerk.get("/attendance/truancy/notices/" + arNoticeId + "/print");
        assertThat(arPrint.statusCode()).isEqualTo(200);
        assertNoStoreHeaders(arPrint);
        assertThat(arPrint.body()).startsWith("<!DOCTYPE html>");
        assertThat(arPrint.body()).contains("<html lang=\"ar\" dir=\"rtl\">");
        assertRenderedHtmlHygiene(arPrint.body(), true);

        // Non-Latin /pdf redirects cleanly to /print?scriptNotice=1.
        HttpResponse<String> arPdfRedirect = clerk.get("/attendance/truancy/notices/" + arNoticeId + "/pdf");
        assertThat(arPdfRedirect.statusCode()).isEqualTo(303);
        assertThat(arPdfRedirect.headers().firstValue("Location"))
                .hasValue("/attendance/truancy/notices/" + arNoticeId + "/print?scriptNotice=1");

        // 5. Clerk issues Spanish notice for Mateo Cruz -> Latin /pdf returns application/pdf, conference log, ISD PDF stamps SHA-256.
        HttpResponse<String> esIssue = clerk.post("/attendance/truancy/notices", Map.of(
                "_csrf", clerkCsrf,
                "studentId", String.valueOf(studentSpanishId),
                "schoolYearId", String.valueOf(schoolYearId),
                "tier", "tier_2",
                "languageCode", "es",
                "deliveryChannel", "certified_mail"));
        assertThat(esIssue.statusCode()).isEqualTo(303);

        long esNoticeId = JdbcClient.create(ds)
                .sql("SELECT id FROM dbo.attendance_truancy_notices WHERE student_id = ? AND tier = N'tier_2'")
                .param(studentSpanishId).query(Long.class).single();

        HttpResponse<byte[]> esPdf = clerk.getBytes("/attendance/truancy/notices/" + esNoticeId + "/pdf");
        assertThat(esPdf.statusCode()).isEqualTo(200);
        assertNoStoreHeaders(esPdf);
        assertThat(esPdf.headers().firstValue("Content-Type")).hasValueSatisfying(ct -> assertThat(ct).startsWith("application/pdf"));
        assertThat(esPdf.headers().firstValue("Content-Disposition")).hasValueSatisfying(cd -> assertThat(cd).contains("attachment"));
        assertThat(new String(esPdf.body(), 0, 5, StandardCharsets.US_ASCII)).isEqualTo("%PDF-");

        // Log parent conference
        assertThat(clerk.post("/attendance/truancy/notices/" + esNoticeId + "/conference", Map.of(
                "_csrf", clerkCsrf,
                "conferenceDate", FIXED_TODAY.toString(),
                "conferenceNotes", "Met with family to set up morning check-in support.")).statusCode()).isEqualTo(303);

        // Export English Michigan County ISD Referral Packet PDF
        HttpResponse<byte[]> isdPdf = clerk.getBytes(
                "/attendance/truancy/notices/" + esNoticeId + "/isd-referral-pdf?markReferred=true");
        assertThat(isdPdf.statusCode()).isEqualTo(200);
        assertNoStoreHeaders(isdPdf);
        assertThat(isdPdf.headers().firstValue("Content-Type")).hasValueSatisfying(ct -> assertThat(ct).startsWith("application/pdf"));
        assertThat(new String(isdPdf.body(), 0, 5, StandardCharsets.US_ASCII)).isEqualTo("%PDF-");

        String persistedSha = JdbcClient.create(ds)
                .sql("SELECT referral_packet_sha256 FROM dbo.attendance_truancy_notices WHERE id = ?")
                .param(esNoticeId).query(String.class).single();
        assertThat(persistedSha).matches("^[0-9a-f]{64}$");

        // 6. District admin updates truancy policy.
        HttpResponse<String> adminTruancy = admin.get("/attendance/truancy");
        assertThat(adminTruancy.statusCode()).isEqualTo(200);
        String adminCsrf = extractCsrf(adminTruancy.body());
        assertThat(admin.post("/attendance/truancy/policy", Map.of(
                "_csrf", adminCsrf,
                "tier1UnexcusedDays", "3.00",
                "tier2UnexcusedDays", "6.00",
                "tier3UnexcusedDays", "10.00",
                "chronicAbsenteeismPct", "10.00",
                "minEnrolledDays", "10",
                "noticeLanguageFallback", "en")).statusCode()).isEqualTo(303);
    }

    private static void assertRenderedHtmlHygiene(String html, boolean standalonePrint) {
        String lower = html.toLowerCase(Locale.ROOT);
        assertThat(Pattern.compile("<header[\\s>]").matcher(html).results().count()).isEqualTo(1);
        assertThat(Pattern.compile("<h1[\\s>]").matcher(html).results().count()).isEqualTo(1);
        assertThat(INLINE_STYLE_ATTR.matcher(html).find()).as("zero inline style=").isFalse();
        assertThat(INLINE_EVENT_ATTR.matcher(html).find()).as("zero inline on*=").isFalse();
        assertThat(INLINE_SCRIPT_TAG.matcher(html).find()).as("zero inline <script>").isFalse();
        assertThat(TD_VISIBLE_INPUT.matcher(html).find()).as("zero visible inputs in <td>").isFalse();
        assertThat(lower)
                .doesNotContain("007278")
                .doesNotContain("077568")
                .doesNotContain("--ui-teal");
        if (standalonePrint) {
            assertThat(lower).doesNotContain("<script");
        }
        for (String banned : BANNED_WORDS) {
            assertThat(lower).as("rendered HTML must not contain banned word '%s'", banned)
                    .doesNotContain(banned.toLowerCase(Locale.ROOT));
        }
    }

    private static void assertNoStoreHeaders(HttpResponse<?> resp) {
        assertThat(resp.headers().firstValue("Cache-Control")).hasValue("private, no-store");
        assertThat(resp.headers().allValues("Vary"))
                .anyMatch(v -> v.toLowerCase(Locale.ROOT).contains("cookie"));
        assertThat(resp.headers().firstValue("X-Content-Type-Options")).hasValue("nosniff");
    }

    private static String extractCsrf(String html) {
        Matcher m = Pattern.compile("name=\"_csrf\"[^>]*value=\"([^\"]+)\"|value=\"([^\"]+)\"[^>]*name=\"_csrf\"")
                .matcher(html);
        assertThat(m.find()).as("CSRF hidden field present").isTrue();
        return m.group(1) != null ? m.group(1) : m.group(2);
    }

    private Browser signedIn(String email) throws Exception {
        Browser browser = new Browser();
        HttpResponse<String> signIn = browser.get("/sign-in");
        assertThat(signIn.statusCode()).isEqualTo(200);
        OTP_CODES.remove(email.toLowerCase(Locale.ROOT));
        HttpResponse<String> sent = browser.post("/sign-in/email",
                Map.of("_csrf", extractCsrf(signIn.body()), "email", email));
        assertThat(sent.statusCode()).isEqualTo(200);
        String code = OTP_CODES.get(email.toLowerCase(Locale.ROOT));
        assertThat(code).as("OTP for %s", email).isNotBlank();
        HttpResponse<String> verified = browser.post("/sign-in/email/verify",
                Map.of("_csrf", extractCsrf(sent.body()), "email", email, "code", code));
        assertThat(verified.statusCode()).isIn(302, 303);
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

        HttpResponse<byte[]> getBytes(String path) throws Exception {
            HttpRequest.Builder req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                    .header("X-Forwarded-Host", HOST)
                    .header("X-Forwarded-For", clientIp)
                    .header("Accept", "application/pdf");
            applyCookies(req);
            HttpResponse<byte[]> resp = http.send(req.GET().build(), HttpResponse.BodyHandlers.ofByteArray());
            captureCookies(resp);
            return resp;
        }

        HttpResponse<String> post(String path, Map<String, String> form) throws Exception {
            StringBuilder body = new StringBuilder();
            for (Map.Entry<String, String> entry : form.entrySet()) {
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

    private static long createStudent(
            JdbcClient jdbc, long schoolId, long yearId, String sisId, String first, String last, String grade) {
        long sid = insert(jdbc, "INSERT INTO dbo.students (school_id, sis_id, first_name, last_name, grade_level, status) "
                + "VALUES (" + schoolId + ", N'" + sisId + "', N'" + first + "', N'" + last + "', N'" + grade + "', N'active')");
        jdbc.sql("INSERT INTO dbo.enrollments (student_id, school_id, school_year_id, grade_level, is_primary, enrollment_role, fte, start_date, status) "
                + "VALUES (?, ?, ?, ?, 1, N'home', 1.00, '2026-08-25', N'active')")
                .params(sid, schoolId, yearId, grade).update();
        return sid;
    }

    private static void linkGuardian(JdbcClient jdbc, long studentId, String first, String last, String lang) {
        long gid = insert(jdbc, "INSERT INTO dbo.guardians (first_name, last_name, preferred_language) "
                + "VALUES (N'" + first + "', N'" + last + "', N'" + lang + "')");
        jdbc.sql("INSERT INTO dbo.student_guardians (student_id, guardian_id, relationship, emergency_priority) "
                + "VALUES (?, ?, N'Parent', 1)").params(studentId, gid).update();
    }

    private static void seedDailyDays(
            JdbcClient jdbc, long studentId, long schoolId, LocalDate start, int count, String status) {
        int minsPresent = "present".equals(status) ? 300 : 0;
        String ratio = "present".equals(status) ? "1.0000" : "0.0000";
        LocalDate d = start;
        int written = 0;
        while (written < count) {
            if (d.getDayOfWeek().getValue() <= 5) {
                jdbc.sql("""
                                INSERT INTO dbo.daily_attendances
                                    (student_id, home_school_id, attendance_date, daily_status,
                                     minutes_present, minutes_scheduled, attendance_ratio, clerk_override)
                                VALUES (?, ?, ?, ?, ?, 300, CAST(? AS DECIMAL(5,4)), 0)
                                """)
                        .params(studentId, schoolId, java.sql.Date.valueOf(d), status, minsPresent, ratio)
                        .update();
                written++;
            }
            d = d.plusDays(1);
        }
    }

    private static long insert(JdbcClient jdbc, String sql) {
        return jdbc.sql(sql + "; SELECT CAST(SCOPE_IDENTITY() AS BIGINT);").query(Long.class).single();
    }

    private static TenantDescriptor district() {
        return new TenantDescriptor(
                "att-2b",
                "Huron Valley Schools",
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
        AttendanceDomainConfig.class,
        AttendanceProductivityDomainConfig.class,
        AttendanceWeb.class,
        BulkAttendanceController.class,
        TruancyController.class,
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

        @Bean(AttendanceDomainConfig.CLOCK_BEAN)
        @org.springframework.context.annotation.Primary
        Clock attendanceClock() {
            return Clock.fixed(
                    FIXED_TODAY.atTime(LocalTime.of(9, 0)).atZone(AttendanceSettings.DEFAULT_ZONE).toInstant(),
                    AttendanceSettings.DEFAULT_ZONE);
        }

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
