package org.hydrogen.web.home;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.sql.Date;
import java.sql.PreparedStatement;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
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
import org.awaitility.Awaitility;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.audit.ActorContextConnection;
import org.hydrogen.db.migration.HydrogenMigrator;
import org.hydrogen.db.ops.OpsDataSourceProvider;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.db.tenancy.TenantRegistry;
import org.hydrogen.db.test.SharedSqlServer;
import org.hydrogen.domain.audit.AccessLogRepository;
import org.hydrogen.domain.auth.OtpDelivery;
import org.hydrogen.domain.health.HealthClinicalNoteService;
import org.hydrogen.domain.health.HealthDomainConfig;
import org.hydrogen.domain.home.HomeReachService;
import org.hydrogen.domain.home.PrincipalBriefingService;
import org.hydrogen.domain.roles.StudentScopeService;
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
 * Full Spring Security + SQL Server Spring Session + JTE HTTP integration test for Principal Morning Briefing
 * ({@code T2-04}, {@code V088}):
 * <ul>
 *   <li>{@link AccessLogRouteSweep#assertNoViolations} and {@link AuditsStudentAccess} audit coverage on
 *       {@link PrincipalBriefingController};</li>
 *   <li>{@code 401} unauthenticated refusal for JSON and redirect to {@code /sign-in} for HTML;</li>
 *   <li>{@code 403} out-of-scope school and unauthorized role refusal;</li>
 *   <li>CSRF enforcement on {@code POST /home/briefing/nudge} and {@code POST /home/briefing/snapshot}, plus
 *       15-minute nudge cooldown and idempotent snapshot capture;</li>
 *   <li>{@code Cache-Control: private, no-store}, {@code Vary: Cookie}, strict nonce-based CSP, {@code data-pii-blur},
 *       single {@code <h1>}, zero student names in {@code <title>}, zero inline {@code style=}/{@code on*=}/{@code <svg>},
 *       zero teal tokens, zero banned words, and zero clinical note or USDA eligibility leakage.</li>
 * </ul>
 */
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@SpringBootTest(
        classes = PrincipalBriefingWebTest.TestApp.class,
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "spring.flyway.enabled=false",
            "spring.main.banner-mode=off",
            "gg.jte.use-precompiled-templates=true",
            "hydrogen.auth.session.secure-cookie=false",
            "hydrogen.auth.otp.max-per-email=50",
            "hydrogen.auth.otp.max-per-ip=100",
            "hydrogen.health.clinical-notes.kek=AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=",
            "spring.autoconfigure.exclude=org.springframework.boot.session.jdbc.autoconfigure.JdbcSessionAutoConfiguration"
        })
class PrincipalBriefingWebTest {

    private static final String HOST = "briefing-web.test";
    private static final String SLUG = "briefing-web";
    private static final String MASTER_KEY = Base64.getEncoder().encodeToString(
            "0123456789abcdef0123456789abcdef".getBytes(StandardCharsets.US_ASCII));
    private static final ZoneId DISTRICT_ZONE = ZoneId.of("America/Detroit");
    private static final LocalDate BRIEFING_DATE = LocalDate.of(2026, 11, 18);
    private static final Instant FIXED_0845_EST = Instant.parse("2026-11-18T13:45:00Z");

    private static final List<String> BANNED_WORDS = List.of(
            "PowerSchool", "MISTAR", "Skyward", "Infinite Campus", "Synergy", "Aeries",
            "Metro", "SharePoint", "Office", "Windows");
    private static final String SECRET_CLINIC_ASSESSMENT = "CONFIDENTIAL_PB_WEB_ASSESSMENT_9102";
    private static final String SECRET_TIER3_NOTE = "TIER3_PB_WEB_CLINICAL_SECRET_9922";
    private static final String SECRET_USDA_BASIS = "direct_cert_snap";

    static final Map<String, String> OTP_CODES = new ConcurrentHashMap<>();

    private static String db;
    private static String dbOps;
    private static DriverManagerDataSource ds;
    private static JdbcClient jdbc;
    private static TenantPoolManager testPools;

    private static long schoolA;
    private static long schoolB;
    private static long sectionA1;
    private static long sectionB1;
    private static long nurse;
    private static long studentA1;

    @Value("${local.server.port}")
    int port;

    @Autowired
    @Qualifier("requestMappingHandlerMapping")
    RequestMappingHandlerMapping handlerMapping;

    @Autowired
    HealthClinicalNoteService clinicalNoteService;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("hydrogen.auth.secret-key", () -> MASTER_KEY);
    }

    @BeforeAll
    static void migrateAndSeed() throws Exception {
        db = SharedSqlServer.createDatabase("t204_pb_web");
        dbOps = SharedSqlServer.createDatabase("t204_pb_web_ops");
        HydrogenMigrator migrator = new HydrogenMigrator();
        migrator.migrateAllDistricts(List.of(district()), 1);
        migrator.migrateOps(new DriverManagerDataSource(
                SharedSqlServer.jdbcUrl(dbOps), SharedSqlServer.username(), SharedSqlServer.password()));

        ds = new DriverManagerDataSource(
                SharedSqlServer.jdbcUrl(db), SharedSqlServer.username(), SharedSqlServer.password());
        jdbc = JdbcClient.create(ds);

        long districtId = insert("INSERT INTO dbo.districts (slug, name) VALUES (N'" + SLUG + "', N'Riverbend Schools')");
        schoolA = insert(
                "INSERT INTO dbo.schools (district_id, name, state_school_code, attendance_mode, am_rollcall_cutoff, pm_rollcall_cutoff, lunch_count_enabled) "
                        + "VALUES (" + districtId + ", N'Riverbend Elementary', N'08301', N'elementary_ampm', '08:30:00', '13:00:00', 1)");
        schoolB = insert(
                "INSERT INTO dbo.schools (district_id, name, state_school_code, attendance_mode, lunch_count_enabled) "
                        + "VALUES (" + districtId + ", N'Riverbend High', N'08302', N'period', 0)");
        long yearId = insert("INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) "
                + "VALUES (N'2026-27', '2026-08-25', '2027-06-15', 1)");
        long termId = insert("INSERT INTO dbo.terms (school_year_id, name, starts_on, ends_on) "
                + "VALUES (" + yearId + ", N'Full Year', '2026-08-25', '2027-06-15')");

        long principalA = userWithRole("principal.a@pb-web.test", "Principal Rivera", "school_admin", schoolA);
        userWithRole("principal.b@pb-web.test", "Principal Ortiz", "school_admin", schoolB);
        long teacherA = userWithRole("teacher.a@pb-web.test", "Ms. Alvarez", "teacher", schoolA);
        long teacherB = userWithRole("teacher.b@pb-web.test", "Mr. Chen", "teacher", schoolB);
        nurse = userWithRole("nurse@pb-web.test", "RN Kim", "school_nurse", null);

        long bellA = insert("INSERT INTO dbo.bell_schedules (school_id, school_year_id, name, is_default) VALUES ("
                + schoolA + ", " + yearId + ", N'Regular', 1)");
        long pA1 = insert("INSERT INTO dbo.bell_periods (bell_schedule_id, period_number, code, name, starts_at, ends_at, instructional_minutes, is_homeroom, sort_order) VALUES ("
                + bellA + ", 1, N'HR', N'Homeroom', '08:00:00', '08:45:00', 45, 1, 1)");
        long courseA = insert("INSERT INTO dbo.courses (district_id, school_id, course_code, title, credits) VALUES ("
                + districtId + ", " + schoolA + ", N'HR4', N'Grade 4 Homeroom', 0.00)");
        long courseB = insert("INSERT INTO dbo.courses (district_id, school_id, course_code, title, credits) VALUES ("
                + districtId + ", " + schoolB + ", N'BIO1', N'Biology I', 1.00)");

        sectionA1 = insert(
                "INSERT INTO dbo.sections (school_year_id, term_id, school_id, course_id, section_number, bell_period_id, room, takes_attendance, active) VALUES ("
                        + yearId + ", " + termId + ", " + schoolA + ", " + courseA + ", N'01', " + pA1 + ", N'102', 1, 1)");
        sectionB1 = insert(
                "INSERT INTO dbo.sections (school_year_id, term_id, school_id, course_id, section_number, room, takes_attendance, active) VALUES ("
                        + yearId + ", " + termId + ", " + schoolB + ", " + courseB + ", N'01', N'208', 1, 1)");

        jdbc.sql("INSERT INTO dbo.section_teachers (section_id, user_id, teacher_role, active) VALUES (?, ?, N'primary', 1)")
                .params(sectionA1, teacherA).update();
        jdbc.sql("INSERT INTO dbo.section_teachers (section_id, user_id, teacher_role, active) VALUES (?, ?, N'primary', 1)")
                .params(sectionB1, teacherB).update();

        studentA1 = insert(
                "INSERT INTO dbo.students (school_id, sis_id, uic, state_student_id, first_name, last_name, birth_date, grade_level, status) VALUES ("
                        + schoolA + ", N'PBW-101', N'9970300101', N'9970300101', N'Maya', N'Quill', '2016-05-14', N'04', N'active')");
        jdbc.sql("INSERT INTO dbo.enrollments (student_id, school_id, school_year_id, grade_level, start_date, is_primary, status) "
                        + "VALUES (?, ?, ?, N'04', '2026-08-25', 1, N'active')")
                .params(studentA1, schoolA, yearId).update();
        jdbc.sql("INSERT INTO dbo.student_schedules (student_id, section_id, start_date, status) VALUES (?, ?, '2026-08-25', N'active')")
                .params(studentA1, sectionA1).update();

        // Seed overnight chronic mover so data-pii-blur renders on student name in Panel 3.
        LocalDate d = BRIEFING_DATE.minusDays(1);
        int seeded = 0;
        while (seeded < 9) {
            if (d.getDayOfWeek().getValue() <= 5) {
                jdbc.sql("""
                        INSERT INTO dbo.daily_attendances (
                            student_id, home_school_id, attendance_date, daily_status,
                            minutes_present, minutes_scheduled, attendance_ratio, clerk_override
                        ) VALUES (?, ?, ?, N'present', 360, 360, 1.0000, 0)
                        """).params(studentA1, schoolA, Date.valueOf(d)).update();
                seeded++;
            }
            d = d.minusDays(1);
        }
        jdbc.sql("""
                INSERT INTO dbo.daily_attendances (
                    student_id, home_school_id, attendance_date, daily_status,
                    minutes_present, minutes_scheduled, attendance_ratio, clerk_override
                ) VALUES (?, ?, ?, N'absent_unexcused', 0, 360, 0.0000, 0)
                """).params(studentA1, schoolA, Date.valueOf(BRIEFING_DATE)).update();

        // Seed clinic visit with confidential assessment_summary + confidential USDA eligibility row.
        jdbc.sql("""
                INSERT INTO dbo.health_clinic_visits (
                    student_id, school_id, visit_date, checked_in_at, status,
                    chief_complaint_code, assessment_summary, recorded_by_user_id
                ) VALUES (?, ?, ?, SYSUTCDATETIME(), N'returned_to_class', N'migraine', ?, ?)
                """).params(studentA1, schoolA, Date.valueOf(BRIEFING_DATE), SECRET_CLINIC_ASSESSMENT, nurse).update();

        jdbc.sql("""
                INSERT INTO dbo.cafeteria_student_eligibility (
                    student_id, school_year_id, eligibility_status, basis_code,
                    is_cep_identified, effective_from, active, determined_by_user_id
                ) VALUES (?, ?, N'free', ?, 1, '2026-08-25', 1, ?)
                """).params(studentA1, yearId, SECRET_USDA_BASIS, principalA).update();

        new ActorContextConnection(ds).runAs(teacherA, conn -> {
            try (PreparedStatement ps = conn.prepareStatement("""
                    INSERT INTO dbo.daily_lunch_counts (
                        school_id, section_id, service_date, hot_count, cold_count,
                        sack_count, milk_count, home_count, excluded_absent_count, submitted_by_user_id
                    ) VALUES (?, ?, ?, 5, 3, 1, 2, 4, 1, ?)
                    """)) {
                ps.setLong(1, schoolA);
                ps.setLong(2, sectionA1);
                ps.setDate(3, Date.valueOf(BRIEFING_DATE));
                ps.setLong(4, teacherA);
                ps.executeUpdate();
            }
        });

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
    void routeSweepAndAuditsStudentAccessCoverPrincipalBriefingController() {
        AccessLogRouteSweep.assertNoViolations(handlerMapping);

        int audited = 0;
        for (var entry : handlerMapping.getHandlerMethods().entrySet()) {
            var hm = entry.getValue();
            if (hm.getBeanType().equals(PrincipalBriefingController.class)) {
                AuditsStudentAccess marker = AnnotatedElementUtils.findMergedAnnotation(
                        hm.getMethod(), AuditsStudentAccess.class);
                if (marker == null) {
                    marker = AnnotatedElementUtils.findMergedAnnotation(
                            hm.getBeanType(), AuditsStudentAccess.class);
                }
                assertThat(marker)
                        .as("@AuditsStudentAccess on %s#%s", hm.getBeanType().getSimpleName(), hm.getMethod().getName())
                        .isNotNull();
                assertThat(marker.action()).isEqualTo("principal_morning_briefing");
                audited++;
            }
        }
        assertThat(audited).isEqualTo(3);
    }

    @Test
    @Order(2)
    void unauthenticatedRequestsAreRefusedWith401ForJsonAndRedirectForHtml() throws Exception {
        Browser anon = new Browser("198.51.100.40");

        HttpResponse<String> jsonResp = anon.get("/home/briefing?schoolId=" + schoolA, "application/json");
        assertThat(jsonResp.statusCode()).isEqualTo(401);

        HttpResponse<String> htmlResp = anon.get("/home/briefing?schoolId=" + schoolA);
        assertThat(htmlResp.statusCode()).isEqualTo(302);
        assertThat(location(htmlResp)).endsWith("/sign-in");
        assertThat(htmlResp.body()).doesNotContain("Riverbend Elementary").doesNotContain("Quill");

        assertThat(anon.post("/home/briefing/nudge", Map.of(
                "schoolId", Long.toString(schoolA),
                "sectionId", Long.toString(sectionA1))).statusCode()).isIn(401, 403);
        assertThat(anon.post("/home/briefing/snapshot", Map.of(
                "schoolId", Long.toString(schoolA))).statusCode()).isIn(401, 403);
    }

    @Test
    @Order(3)
    void scopeRoleCsrfHeadersPrivacyBlurAndZeroClinicalOrUsdaLeaksWorkEndToEnd() throws Exception {
        // Seed an encrypted Tier-3 clinical note that must NEVER surface in briefing HTML.
        clinicalNoteService.createNote(
                ds, SLUG, nurse, studentA1, "nurse_assessment", "RN Private Note", SECRET_TIER3_NOTE);

        // 1. Unauthorized teacher role receives 403.
        Browser teacherBrowser = new Browser("198.51.100.41");
        teacherBrowser.signInWithOtp("teacher.a@pb-web.test");
        assertThat(teacherBrowser.get("/home/briefing?schoolId=" + schoolA + "&date=" + BRIEFING_DATE).statusCode())
                .isEqualTo(403);

        // 2. Principal A signs in -> 403 on out-of-scope schoolB, 200 on schoolA.
        Browser principalBrowser = new Browser("198.51.100.42");
        principalBrowser.signInWithOtp("principal.a@pb-web.test");

        assertThat(principalBrowser.get("/home/briefing?schoolId=" + schoolB + "&date=" + BRIEFING_DATE).statusCode())
                .isEqualTo(403);

        HttpResponse<String> page = principalBrowser.get(
                "/home/briefing?schoolId=" + schoolA + "&date=" + BRIEFING_DATE);
        assertThat(page.statusCode()).isEqualTo(200);
        assertSecurityHeaders("GET /home/briefing", page);
        assertPageHygiene("GET /home/briefing", page.body());

        assertThat(page.body())
                .contains("Riverbend Elementary")
                .contains("Grade 4 Homeroom")
                .contains("Maya Quill")
                .contains("data-pii-blur")
                .contains("/js/principal_briefing.js")
                .doesNotContain(SECRET_CLINIC_ASSESSMENT)
                .doesNotContain(SECRET_TIER3_NOTE)
                .doesNotContain(SECRET_USDA_BASIS)
                .doesNotContainIgnoringCase("free_reduced")
                .doesNotContainIgnoringCase("7 cfr 245.6");

        String csrf = extractCsrf(page.body());

        // 3. Out-of-scope POSTs return 403 even with valid CSRF.
        assertThat(principalBrowser.post("/home/briefing/nudge", Map.of(
                "_csrf", csrf,
                "schoolId", Long.toString(schoolB),
                "sectionId", Long.toString(sectionB1),
                "date", BRIEFING_DATE.toString())).statusCode()).isEqualTo(403);
        assertThat(principalBrowser.post("/home/briefing/snapshot", Map.of(
                "_csrf", csrf,
                "schoolId", Long.toString(schoolB),
                "date", BRIEFING_DATE.toString())).statusCode()).isEqualTo(403);

        // 4. Missing CSRF token on nudge & snapshot is rejected with 403.
        assertThat(principalBrowser.post("/home/briefing/nudge", Map.of(
                "schoolId", Long.toString(schoolA),
                "sectionId", Long.toString(sectionA1),
                "date", BRIEFING_DATE.toString())).statusCode()).isEqualTo(403);
        assertThat(principalBrowser.post("/home/briefing/snapshot", Map.of(
                "schoolId", Long.toString(schoolA),
                "date", BRIEFING_DATE.toString())).statusCode()).isEqualTo(403);

        // 5. Valid CSRF nudge -> 303 See Other -> notice=nudged; immediate retry -> error=nudge_cooldown.
        HttpResponse<String> nudge1 = principalBrowser.post("/home/briefing/nudge", Map.of(
                "_csrf", csrf,
                "schoolId", Long.toString(schoolA),
                "sectionId", Long.toString(sectionA1),
                "date", BRIEFING_DATE.toString()));
        assertThat(nudge1.statusCode()).isEqualTo(303);
        assertThat(location(nudge1)).contains("notice=nudged");

        HttpResponse<String> afterNudge1 = principalBrowser.get(location(nudge1));
        assertThat(afterNudge1.statusCode()).isEqualTo(200);
        assertSecurityHeaders("GET /home/briefing (after nudge)", afterNudge1);
        assertPageHygiene("GET /home/briefing (after nudge)", afterNudge1.body());

        HttpResponse<String> nudge2 = principalBrowser.post("/home/briefing/nudge", Map.of(
                "_csrf", extractCsrf(afterNudge1.body()),
                "schoolId", Long.toString(schoolA),
                "sectionId", Long.toString(sectionA1),
                "date", BRIEFING_DATE.toString()));
        assertThat(nudge2.statusCode()).isEqualTo(303);
        assertThat(location(nudge2)).contains("error=nudge_cooldown");

        // 6. Valid CSRF snapshot capture -> 303 snapshot_created, then 303 snapshot_updated.
        HttpResponse<String> snap1 = principalBrowser.post("/home/briefing/snapshot", Map.of(
                "_csrf", extractCsrf(afterNudge1.body()),
                "schoolId", Long.toString(schoolA),
                "date", BRIEFING_DATE.toString()));
        assertThat(snap1.statusCode()).isEqualTo(303);
        assertThat(location(snap1)).contains("notice=snapshot_created");

        HttpResponse<String> afterSnap1 = principalBrowser.get(location(snap1));
        assertThat(afterSnap1.statusCode()).isEqualTo(200);
        assertThat(afterSnap1.body()).contains("data-pb-snapshot-stamp");
        assertPageHygiene("GET /home/briefing (after snapshot)", afterSnap1.body());

        HttpResponse<String> snap2 = principalBrowser.post("/home/briefing/snapshot", Map.of(
                "_csrf", extractCsrf(afterSnap1.body()),
                "schoolId", Long.toString(schoolA),
                "date", BRIEFING_DATE.toString()));
        assertThat(snap2.statusCode()).isEqualTo(303);
        assertThat(location(snap2)).contains("notice=snapshot_updated");

        // 7. FERPA access log captured principal_morning_briefing requests.
        Awaitility.await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> {
            int logged = jdbc.sql("""
                    SELECT COUNT(*)
                    FROM dbo.access_log_entries
                    WHERE action = N'principal_morning_briefing'
                    """).query(Integer.class).single();
            assertThat(logged).isGreaterThanOrEqualTo(4);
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
        for (String namePart : List.of("Maya", "Quill")) {
            assertThat(title).as(label + " <title> omits student name '%s'", namePart).doesNotContain(namePart);
        }

        assertThat(Pattern.compile("<h1[\\s>]").matcher(html).results().count())
                .as(label + " single <h1>")
                .isEqualTo(1);

        assertThat(html).as(label + " zero inline style=").doesNotContainPattern("(?i)\\sstyle\\s*=");
        assertThat(html).as(label + " zero inline event handlers").doesNotContainPattern("(?i)\\son[a-z]+\\s*=");
        assertThat(html).as(label + " zero inline <svg>").doesNotContainPattern("(?i)<svg[\\s>]");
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

    private static long insert(String sql) {
        return jdbc.sql(sql + "; SELECT CAST(SCOPE_IDENTITY() AS BIGINT);").query(Long.class).single();
    }

    private static TenantDescriptor district() {
        return new TenantDescriptor(
                SLUG, "Riverbend Schools", Set.of(HOST),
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
            URI target = path.startsWith("http://") || path.startsWith("https://")
                    ? URI.create(path)
                    : URI.create("http://127.0.0.1:" + port + path);
            StringBuilder body = new StringBuilder();
            form.forEach((k, v) -> body.append(body.isEmpty() ? "" : "&")
                    .append(URLEncoder.encode(k, StandardCharsets.UTF_8))
                    .append('=')
                    .append(URLEncoder.encode(v, StandardCharsets.UTF_8)));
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
        StudentScopeService.class,
        HomeReachService.class,
        HealthDomainConfig.class,
        PrincipalBriefingController.class,
        PrivacyBlurController.class,
        PrivacyBlurFilter.class,
        AccessLogWebConfig.class,
        AccessLogRepository.class
    })
    static class TestApp {

        @Bean
        PrincipalBriefingService principalBriefingService(HomeReachService reaches) {
            return new PrincipalBriefingService(reaches, Clock.fixed(FIXED_0845_EST, DISTRICT_ZONE));
        }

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
