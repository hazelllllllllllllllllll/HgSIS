package org.hydrogen.web.portals;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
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
import org.hydrogen.domain.portals.PortalAccessService;
import org.hydrogen.domain.portals.PortalsDomainConfig;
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
 * Full Spring Security + SQL Server Spring Session + JTE integration tests for {@link PortalController}:
 * <ul>
 *   <li>FERPA Age-18 Transfer of Rights gate blocks parent (`403`) until adult student grants consent, and
 *       revoking consent immediately re-blocks parent (`403`);</li>
 *   <li>Stateless What-If grade sandbox requires CSRF token and performs zero DB writes;</li>
 *   <li>Custody restrictions redact restricted guardian addresses/phones;</li>
 *   <li>{@code Cache-Control: private, no-store}, {@code Vary: Cookie}, FERPA access logs, and zero banned words.</li>
 * </ul>
 */
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@SpringBootTest(
        classes = PortalControllerTest.TestApp.class,
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "spring.flyway.enabled=false",
            "spring.main.banner-mode=off",
            "hydrogen.auth.session.secure-cookie=false",
            "hydrogen.auth.otp.max-per-email=50",
            "hydrogen.auth.otp.max-per-ip=100",
            "spring.autoconfigure.exclude=org.springframework.boot.session.jdbc.autoconfigure.JdbcSessionAutoConfiguration"
        })
class PortalControllerTest {

    private static final String HOST = "portal-web.test";
    private static final String MASTER_KEY = Base64.getEncoder().encodeToString(
            "0123456789abcdef0123456789abcdef".getBytes(StandardCharsets.US_ASCII));
    private static final List<String> BANNED_WORDS = List.of(
            "PowerSchool", "MISTAR", "Skyward", "Infinite Campus", "Synergy", "Aeries",
            "Metro", "SharePoint", "Office", "Windows");
    static final Map<String, String> OTP_CODES = new ConcurrentHashMap<>();

    private static String db;
    private static String dbOps;
    private static TenantPoolManager testPools;

    private static long adultStudentId;
    private static long minorStudentId;
    private static long parentGuardianId;
    private static long sectionId;
    private static long missingAssignmentId;

    @Value("${local.server.port}")
    int port;

    @Autowired
    @Qualifier("requestMappingHandlerMapping")
    RequestMappingHandlerMapping handlerMapping;

    @Autowired
    PortalAccessService portalService;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("hydrogen.auth.secret-key", () -> MASTER_KEY);
    }

    @BeforeAll
    static void migrateAndSeed() {
        db = SharedSqlServer.createDatabase("m3_portal_web");
        dbOps = SharedSqlServer.createDatabase("m3_portal_web_ops");
        HydrogenMigrator migrator = new HydrogenMigrator();
        migrator.migrateAllDistricts(List.of(district()), 1);
        migrator.migrateOps(new DriverManagerDataSource(
                SharedSqlServer.jdbcUrl(dbOps), SharedSqlServer.username(), SharedSqlServer.password()));

        DriverManagerDataSource ds = new DriverManagerDataSource(
                SharedSqlServer.jdbcUrl(db), SharedSqlServer.username(), SharedSqlServer.password());
        JdbcClient jdbc = JdbcClient.create(ds);

        long distId = insert(jdbc, "INSERT INTO dbo.districts (slug, name) VALUES (N'portal-web', N'Lakeshore District')");
        long schoolId = insert(jdbc, "INSERT INTO dbo.schools (district_id, name) VALUES (" + distId + ", N'Lakeshore High')");
        long yearId = insert(jdbc, "INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) "
                + "VALUES (N'2026-27', '2026-08-25', '2027-06-15', 1)");
        long periodId = insert(jdbc, "INSERT INTO dbo.grading_periods (school_year_id, code, name, starts_on, ends_on) "
                + "VALUES (" + yearId + ", N'Q2', N'Quarter 2', '2026-11-01', '2027-01-25')");
        long courseId = insert(jdbc, "INSERT INTO dbo.courses (district_id, school_id, course_code, title) "
                + "VALUES (" + distId + ", " + schoolId + ", N'BIO201', N'Honors Biology')");
        sectionId = insert(jdbc, "INSERT INTO dbo.sections (school_year_id, school_id, course_id, section_number, active) "
                + "VALUES (" + yearId + ", " + schoolId + ", " + courseId + ", N'02', 1)");

        long staffUser = insert(jdbc, "INSERT INTO dbo.users (email, display_name) VALUES (N'reg@portal-web.test', N'Registrar')");
        long parentUser = insert(jdbc, "INSERT INTO dbo.users (email, display_name) VALUES (N'parent@portal-web.test', N'Elena Parent')");
        long adultStudentUser = insert(jdbc, "INSERT INTO dbo.users (email, display_name) VALUES (N'noah18@portal-web.test', N'Noah Adult')");

        parentGuardianId = insert(jdbc, "INSERT INTO dbo.guardians (user_id, first_name, last_name, email, phone_mobile) "
                + "VALUES (" + parentUser + ", N'Elena', N'Parent', N'parent@portal-web.test', N'734-555-0111')");
        long restrictedGuardianId = insert(jdbc, "INSERT INTO dbo.guardians (first_name, last_name, email, phone_mobile) "
                + "VALUES (N'Hidden', N'Contact', N'never-leak@secret.test', N'734-555-9999')");

        adultStudentId = insert(jdbc, "INSERT INTO dbo.students (school_id, sis_id, first_name, last_name, grade_level, birth_date, status) "
                + "VALUES (" + schoolId + ", N'LW-1801', N'Noah', N'Adult', N'12', '2008-12-13', N'active')");
        minorStudentId = insert(jdbc, "INSERT INTO dbo.students (school_id, sis_id, first_name, last_name, grade_level, birth_date, status) "
                + "VALUES (" + schoolId + ", N'LW-1501', N'Sofia', N'Minor', N'10', '2011-04-10', N'active')");

        new PortalAccessService().linkStudentAccount(ds, staffUser, adultStudentId, adultStudentUser);

        for (long sid : new long[] {adultStudentId, minorStudentId}) {
            jdbc.sql("INSERT INTO dbo.enrollments (student_id, school_id, school_year_id, grade_level, start_date, is_primary, enrollment_role, fte, status) "
                    + "VALUES (?, ?, ?, N'12', '2026-08-25', 1, N'home', 1.00, N'active')")
                    .params(sid, schoolId, yearId).update();
            jdbc.sql("INSERT INTO dbo.student_schedules (student_id, section_id, start_date, status) VALUES (?, ?, '2026-08-25', N'active')")
                    .params(sid, sectionId).update();
        }

        jdbc.sql("INSERT INTO dbo.student_guardians (student_id, guardian_id, relationship, educational_rights, lives_with) VALUES "
                + "(?, ?, N'Mother', 1, 1), (?, ?, N'Mother', 1, 1)")
                .params(adultStudentId, parentGuardianId, minorStudentId, parentGuardianId).update();
        jdbc.sql("INSERT INTO dbo.student_guardians (student_id, guardian_id, relationship, educational_rights, lives_with, flags_json) "
                + "VALUES (?, ?, N'Father', 0, 0, N'[\"custody_restricted\",\"no_contact\"]')")
                .params(adultStudentId, restrictedGuardianId).update();

        long secretHome = insert(jdbc, "INSERT INTO dbo.households (street_line_1, city, state_code, postal_code) "
                + "VALUES (N'777 Restricted Safe Address', N'Detroit', N'MI', N'48201')");
        jdbc.sql("INSERT INTO dbo.household_members (household_id, student_id) VALUES (?, ?)").params(secretHome, adultStudentId).update();
        jdbc.sql("INSERT INTO dbo.household_members (household_id, guardian_id) VALUES (?, ?)").params(secretHome, restrictedGuardianId).update();

        long catId = insert(jdbc, "INSERT INTO dbo.assignment_categories (section_id, name, weight_percent) "
                + "VALUES (" + sectionId + ", N'Coursework', 100.000)");
        long examId = insert(jdbc, "INSERT INTO dbo.assignments (section_id, grading_period_id, category_id, title, points_possible, published) "
                + "VALUES (" + sectionId + ", " + periodId + ", " + catId + ", N'Genetics Midterm', 100.00, 1)");
        missingAssignmentId = insert(jdbc, "INSERT INTO dbo.assignments (section_id, grading_period_id, category_id, title, points_possible, published) "
                + "VALUES (" + sectionId + ", " + periodId + ", " + catId + ", N'Cell Respiration Lab', 100.00, 1)");
        long draftId = insert(jdbc, "INSERT INTO dbo.assignments (section_id, grading_period_id, category_id, title, points_possible, published) "
                + "VALUES (" + sectionId + ", " + periodId + ", " + catId + ", N'SECRET_DRAFT_EXAM', 100.00, 0)");

        for (long sid : new long[] {adultStudentId, minorStudentId}) {
            jdbc.sql("INSERT INTO dbo.gradebook_scores (assignment_id, student_id, raw_score, status_code) VALUES (?, ?, 90.00, N'scored')")
                    .params(examId, sid).update();
            jdbc.sql("INSERT INTO dbo.gradebook_scores (assignment_id, student_id, raw_score, status_code) VALUES (?, ?, NULL, N'missing')")
                    .params(missingAssignmentId, sid).update();
            jdbc.sql("INSERT INTO dbo.gradebook_scores (assignment_id, student_id, raw_score, status_code) VALUES (?, ?, 10.00, N'scored')")
                    .params(draftId, sid).update();
            jdbc.sql("INSERT INTO dbo.daily_attendances (student_id, home_school_id, attendance_date, daily_status, minutes_present, minutes_scheduled, attendance_ratio) "
                    + "VALUES (?, ?, '2026-12-11', N'present', 360, 360, 1.0000)")
                    .params(sid, schoolId).update();
        }
    }

    @AfterAll
    static void cleanup() {
        if (testPools != null) {
            testPools.close();
            testPools = null;
        }
        SharedSqlServer.dropDatabaseQuietly(db);
        SharedSqlServer.dropDatabaseQuietly(dbOps);
    }

    @Test
    void ferpaAge18BlocksParentUntilAdultStudentGrantsConsentAndRevokingReBlocksImmediately() throws Exception {
        AccessLogRouteSweep.assertNoViolations(handlerMapping);

        Browser parent = new Browser("198.51.100.10");
        parent.signInWithOtp("parent@portal-web.test");

        // 1) GET /portal lists minor (Active) and 18+ student (Age 18 · Adult Consent Required) with private, no-store headers
        HttpResponse<String> home = parent.get("/portal");
        assertThat(home.statusCode()).isEqualTo(200);
        assertNoStoreHeaders(home);
        assertThat(home.body())
                .contains("Sofia Minor")
                .contains("Noah Adult")
                .contains("Age 18 · Adult Consent Required")
                .doesNotContain("never-leak@secret.test")
                .doesNotContain("734-555-9999");
        assertCopyClean("GET /portal", home.body());
        // The locked Age-18 card is minimal: no SIS id and no "Open Portal" link for that student.
        assertThat(home.body())
                .doesNotContain("LW-1801")
                .doesNotContain("/portal/students/" + adultStudentId + "\"")
                .contains("LW-1501"); // the unlocked minor still shows its SIS id

        // An unknown student id and an unlinked one are indistinguishable: both 403 (no existence oracle).
        HttpResponse<String> unknownStudent = parent.get("/portal/students/987654321");
        assertThat(unknownStudent.statusCode()).isEqualTo(403);
        assertNoStoreHeaders(unknownStudent);

        // 2) Parent requesting 18+ student page gets 403 Forbidden with ZERO grades/assignments/attendance leaked!
        HttpResponse<String> blockedShow = parent.get("/portal/students/" + adultStudentId);
        assertThat(blockedShow.statusCode()).isEqualTo(403);
        assertNoStoreHeaders(blockedShow);
        assertThat(blockedShow.body())
                .contains("FERPA")
                .doesNotContain("Genetics Midterm")
                .doesNotContain("Honors Biology")
                .doesNotContain("777 Restricted Safe Address");
        assertCopyClean("GET /portal/students/adult (blocked)", blockedShow.body());

        // 3) Adult student signs into their own portal, sees redacted custody contact, and grants consent with CSRF!
        Browser adultStudent = new Browser("198.51.100.11");
        adultStudent.signInWithOtp("noah18@portal-web.test");
        HttpResponse<String> selfPage = adultStudent.get("/portal/students/" + adultStudentId);
        assertThat(selfPage.statusCode()).isEqualTo(200);
        // The student's name is blurrable PII and is never put in the browser tab title.
        assertThat(selfPage.body()).contains("data-pii-blur>Noah Adult");
        Matcher title = Pattern.compile("<title>([^<]*)</title>").matcher(selfPage.body());
        assertThat(title.find()).isTrue();
        assertThat(title.group(1)).doesNotContain("Noah").doesNotContain("Adult");
        assertThat(selfPage.body())
                .contains("Honors Biology")
                .contains("Genetics Midterm")
                .doesNotContain("SECRET_DRAFT_EXAM")
                .doesNotContain("never-leak@secret.test")
                .doesNotContain("734-555-9999")
                .doesNotContain("777 Restricted Safe Address");

        String studentCsrf = extractCsrf(selfPage.body());
        HttpResponse<String> granted = adultStudent.post("/portal/students/" + adultStudentId + "/ferpa-consent", Map.of(
                "_csrf", studentCsrf,
                "guardianId", Long.toString(parentGuardianId),
                "decision", "grant"));
        assertThat(granted.statusCode()).isEqualTo(303);

        // 4) Parent can now open 18+ student's portal (and still never sees restricted guardian address/phone)!
        HttpResponse<String> unblockedShow = parent.get("/portal/students/" + adultStudentId);
        assertThat(unblockedShow.statusCode()).isEqualTo(200);
        assertThat(unblockedShow.body())
                .contains("Genetics Midterm")
                .doesNotContain("SECRET_DRAFT_EXAM")
                .doesNotContain("never-leak@secret.test")
                .doesNotContain("777 Restricted Safe Address");

        // 5) Adult student revokes consent -> parent is IMMEDIATELY re-blocked (403)!
        String refreshedCsrf = extractCsrf(adultStudent.get("/portal/students/" + adultStudentId).body());
        HttpResponse<String> revoked = adultStudent.post("/portal/students/" + adultStudentId + "/ferpa-consent", Map.of(
                "_csrf", refreshedCsrf,
                "guardianId", Long.toString(parentGuardianId),
                "decision", "revoke"));
        assertThat(revoked.statusCode()).isEqualTo(303);

        HttpResponse<String> reblocked = parent.get("/portal/students/" + adultStudentId);
        assertThat(reblocked.statusCode()).isEqualTo(403);
        assertThat(reblocked.body()).doesNotContain("Genetics Midterm");
    }

    @Test
    void whatIfRequiresCsrfProjectsHypotheticalGradesAndPerformsZeroDatabaseWrites() throws Exception {
        Browser parent = new Browser("198.51.100.12");
        parent.signInWithOtp("parent@portal-web.test");

        HttpResponse<String> show = parent.get("/portal/students/" + minorStudentId);
        assertThat(show.statusCode()).isEqualTo(200);
        assertNoStoreHeaders(show);
        // Baseline: 90 / 200 = 45.00% (E)
        assertThat(show.body()).contains("45.00%").doesNotContain("SECRET_DRAFT_EXAM");
        String csrf = extractCsrf(show.body());

        long scoresBefore = queryLong("SELECT COUNT(*) FROM dbo.gradebook_scores");
        long recordChangesBefore = queryLong("SELECT COUNT(*) FROM dbo.record_changes");

        // POST without CSRF token is refused with 403 Forbidden!
        HttpResponse<String> noCsrf = parent.post("/portal/students/" + minorStudentId + "/what-if", Map.of(
                "sectionId", Long.toString(sectionId),
                "hypothetical_" + missingAssignmentId, "98.00"));
        assertThat(noCsrf.statusCode()).isEqualTo(403);

        // POST with CSRF token computes stateless projection: (90 + 98) / 200 = 94.00% (A)!
        HttpResponse<String> whatIf = parent.post("/portal/students/" + minorStudentId + "/what-if", Map.of(
                "_csrf", csrf,
                "sectionId", Long.toString(sectionId),
                "hypothetical_" + missingAssignmentId, "98.00"));
        assertThat(whatIf.statusCode()).isEqualTo(200);
        assertNoStoreHeaders(whatIf);
        assertThat(whatIf.body())
                .contains("45.00%")
                .contains("94.00%")
                .contains("+49.00%")
                .doesNotContain("SECRET_DRAFT_EXAM");
        assertCopyClean("POST what-if", whatIf.body());

        // Hostile numerics are refused instantly with a clean 422 (never an unbounded setScale), as are floods.
        long hostileStarted = System.nanoTime();
        for (String hostile : List.of("1e-100000000", "1e-2000000000", "1E+1000000000", "0.123456")) {
            HttpResponse<String> bad = parent.post("/portal/students/" + minorStudentId + "/what-if", Map.of(
                    "_csrf", csrf,
                    "sectionId", Long.toString(sectionId),
                    "hypothetical_" + missingAssignmentId, hostile));
            assertThat(bad.statusCode()).as(hostile).isEqualTo(422);
            assertThat(bad.body()).as(hostile).doesNotContain("Exception");
        }
        Map<String, String> flood = new java.util.LinkedHashMap<>();
        flood.put("_csrf", csrf);
        flood.put("sectionId", Long.toString(sectionId));
        for (int i = 1; i <= 201; i++) {
            flood.put("hypothetical_" + (5_000_000 + i), "1");
        }
        assertThat(parent.post("/portal/students/" + minorStudentId + "/what-if", flood).statusCode()).isEqualTo(422);
        assertThat(Duration.ofNanos(System.nanoTime() - hostileStarted)).isLessThan(Duration.ofSeconds(30));

        // ZERO writes to gradebook_scores or record_changes!
        assertThat(queryLong("SELECT COUNT(*) FROM dbo.gradebook_scores")).isEqualTo(scoresBefore);
        assertThat(queryLong("SELECT COUNT(*) FROM dbo.record_changes")).isEqualTo(recordChangesBefore);

        // FERPA access log recorded the What-If access!
        Awaitility.await().atMost(Duration.ofSeconds(10)).untilAsserted(() ->
                assertThat(queryLong("SELECT COUNT(*) FROM dbo.access_log_entries WHERE action = N'simulated_portal_what_if'"))
                        .isGreaterThanOrEqualTo(1L));

        // Verify every portals/*.jte and layout/portal_shell.jte template has zero <svg tags, zero teal, and zero banned words.
        for (String jte : List.of(
                "index.jte", "student.jte", "academics.jte", "attendance.jte",
                "household.jte", "support.jte", "nav.jte", "age_18_blocked.jte", "special_programs.jte")) {
            String src = Files.readString(Path.of("src/main/jte/portals/" + jte));
            assertThat(src).as(jte).doesNotContain("<svg");
            assertThat(src.toLowerCase(Locale.ROOT)).as("zero teal in " + jte)
                    .doesNotContain("--ui-teal").doesNotContain("007278").doesNotContain("teal");
            assertCopyClean(jte, src);
        }
        String shellSrc = Files.readString(Path.of("src/main/jte/layout/portal_shell.jte"));
        assertThat(shellSrc).as("portal_shell.jte").doesNotContain("<svg");
        assertThat(shellSrc.toLowerCase(Locale.ROOT)).as("zero teal in portal_shell.jte")
                .doesNotContain("--ui-teal").doesNotContain("007278").doesNotContain("teal");
        assertCopyClean("layout/portal_shell.jte", shellSrc);
    }

    @Test
    void dedicatedPortalChromeFiveTabNavigationAndChildSwitcherExcludeAllStaffChrome() throws Exception {
        Browser parent = new Browser("198.51.100.13");
        parent.signInWithOtp("parent@portal-web.test");

        // 1) Landing page /portal has dedicated portal chrome, zero staff chrome, and child switcher for 2+ children.
        HttpResponse<String> home = parent.get("/portal");
        assertThat(home.statusCode()).isEqualTo(200);
        assertNoStoreHeaders(home);
        assertDedicatedPortalChrome("GET /portal", home.body());
        assertThat(home.body())
                .contains("data-pt-switcher")
                .contains("Family Portal")
                .contains("href=\"/account/security\"");

        // 2) All 5 tabs render HTTP 200 for the minor child with unified 5-tab bar, active tab state, and zero staff chrome.
        Map<String, String> tabPaths = new LinkedHashMap<>();
        tabPaths.put("Overview", "/portal/students/" + minorStudentId);
        tabPaths.put("Academics", "/portal/students/" + minorStudentId + "/academics");
        tabPaths.put("Attendance &amp; Dismissal", "/portal/students/" + minorStudentId + "/attendance");
        tabPaths.put("Meals, Fees &amp; Devices", "/portal/students/" + minorStudentId + "/household");
        tabPaths.put("Health &amp; Support", "/portal/students/" + minorStudentId + "/support");

        for (var entry : tabPaths.entrySet()) {
            String path = entry.getValue();
            HttpResponse<String> resp = parent.get(path);
            assertThat(resp.statusCode()).as(path).isEqualTo(200);
            assertNoStoreHeaders(resp);
            assertDedicatedPortalChrome("GET " + path, resp.body());
            assertCopyClean("GET " + path, resp.body());
            assertThat(resp.body())
                    .as("5-tab nav on " + path)
                    .contains("aria-label=\"Student portal sections\"")
                    .contains("href=\"/portal/students/" + minorStudentId + "\"")
                    .contains("href=\"/portal/students/" + minorStudentId + "/academics\"")
                    .contains("href=\"/portal/students/" + minorStudentId + "/attendance\"")
                    .contains("href=\"/portal/students/" + minorStudentId + "/household\"")
                    .contains("href=\"/portal/students/" + minorStudentId + "/support\"")
                    .contains("data-pt-switcher")
                    .contains("data-pii-blur>Sofia Minor")
                    .doesNotContain("LW-1801");
            Matcher title = Pattern.compile("<title>([^<]*)</title>").matcher(resp.body());
            assertThat(title.find()).isTrue();
            assertThat(title.group(1)).doesNotContain("Sofia").doesNotContain("Minor");
        }

        // 3) All 4 new sub-tab routes enforce FERPA Age-18 blocking (403) for unwaived parent and render clean blocked chrome.
        for (String suffix : List.of("/academics", "/attendance", "/household", "/support")) {
            HttpResponse<String> blocked = parent.get("/portal/students/" + adultStudentId + suffix);
            assertThat(blocked.statusCode()).as("Age-18 block on " + suffix).isEqualTo(403);
            assertNoStoreHeaders(blocked);
            assertDedicatedPortalChrome("403 " + suffix, blocked.body());
            assertThat(blocked.body())
                    .contains("FERPA")
                    .doesNotContain("Noah Adult")
                    .doesNotContain("Genetics Midterm");
        }

        // 4) Student viewer sees Student Portal badge, zero child switcher, and FERPA sharing controls on Tab 5 Support.
        Browser adultStudent = new Browser("198.51.100.14");
        adultStudent.signInWithOtp("noah18@portal-web.test");
        HttpResponse<String> supportPage = adultStudent.get("/portal/students/" + adultStudentId + "/support");
        assertThat(supportPage.statusCode()).isEqualTo(200);
        assertNoStoreHeaders(supportPage);
        assertDedicatedPortalChrome("GET support (student)", supportPage.body());
        assertThat(supportPage.body())
                .contains("Student Portal")
                .contains("FERPA age-18 guardian sharing")
                .doesNotContain("data-pt-switcher")
                .doesNotContain("never-leak@secret.test");
    }

    private static void assertDedicatedPortalChrome(String label, String html) {
        assertThat(html).as(label + " byte-0 doctype").startsWith("<!DOCTYPE html>");
        assertThat(html).as(label + " zero staff chrome")
                .doesNotContain("orbit-deck2")
                .doesNotContain("orbit-megamenu")
                .doesNotContain("ADMINISTRATIVE PORTAL")
                .doesNotContain("b3c-quick-jump")
                .doesNotContain("frame-quick-launch")
                .doesNotContain("/ui/appearance")
                .doesNotContain("/css/skins/orbit.css")
                .doesNotContain("/js/skins/orbit.js");
        assertThat(Pattern.compile("<header[\\s>]").matcher(html).results().count())
                .as(label + " exactly one <header>").isEqualTo(1);
        assertThat(Pattern.compile("<main[\\s>]").matcher(html).results().count())
                .as(label + " exactly one <main>").isEqualTo(1);
        assertThat(Pattern.compile("<h1[\\s>]").matcher(html).results().count())
                .as(label + " exactly one <h1>").isEqualTo(1);
    }

    private static void assertNoStoreHeaders(HttpResponse<String> response) {
        assertThat(response.headers().firstValue("Cache-Control")).hasValue("private, no-store");
        assertThat(response.headers().allValues("Vary"))
                .anyMatch(v -> v.toLowerCase(Locale.ROOT).contains("cookie"));
    }

    private static void assertCopyClean(String label, String text) {
        String lower = text.toLowerCase(Locale.ROOT);
        for (String banned : BANNED_WORDS) {
            assertThat(lower).as(label + " must not contain " + banned).doesNotContain(banned.toLowerCase(Locale.ROOT));
        }
    }

    private static String extractCsrf(String html) {
        Matcher m = Pattern.compile("name=\"_csrf\"[^>]*value=\"([^\"]+)\"").matcher(html);
        assertThat(m.find()).as("CSRF hidden input in HTML").isTrue();
        return m.group(1);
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
            HttpRequest.Builder req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                    .header("X-Forwarded-Host", HOST)
                    .header("X-Forwarded-For", clientIp)
                    .header("Accept", "text/html");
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

    private static long queryLong(String sql) throws SQLException {
        try (Connection c = DriverManager.getConnection(
                SharedSqlServer.jdbcUrl(db), SharedSqlServer.username(), SharedSqlServer.password());
                Statement s = c.createStatement();
                ResultSet rs = s.executeQuery(sql)) {
            rs.next();
            return rs.getLong(1);
        }
    }

    private static long insert(JdbcClient jdbc, String sql) {
        return jdbc.sql(sql + "; SELECT CAST(SCOPE_IDENTITY() AS BIGINT)").query(Long.class).single();
    }

    private static TenantDescriptor district() {
        return new TenantDescriptor("portal-web", "Lakeshore District", Set.of(HOST),
                SharedSqlServer.jdbcUrl(db), null, SharedSqlServer.username(), SharedSqlServer.password(),
                null, null, TenantDescriptor.STATUS_ACTIVE);
    }

    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration(excludeName = "org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration")
    @Import({
        HydrogenSecurityConfig.class, HydrogenSessionConfig.class, SignInController.class,
        PortalsDomainConfig.class, PortalChromeLoader.class, PortalController.class,
        PrivacyBlurController.class, PrivacyBlurFilter.class, AccessLogWebConfig.class, AccessLogRepository.class
    })
    static class TestApp {

        @Bean
        PortalsDomainConfig.PortalClockOverride portalClockOverride() {
            return new PortalsDomainConfig.PortalClockOverride(
                    Clock.fixed(Instant.parse("2026-12-14T04:30:00Z"), PortalAccessService.DISTRICT_ZONE));
        }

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
