package org.hydrogen.web.attendance;

import static org.assertj.core.api.Assertions.assertThat;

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
import org.hydrogen.db.migration.HydrogenMigrator;
import org.hydrogen.db.ops.OpsDataSourceProvider;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.db.tenancy.TenantRegistry;
import org.hydrogen.db.test.SharedSqlServer;
import org.hydrogen.domain.attendance.AttendanceDomainConfig;
import org.hydrogen.domain.attendance.ElementaryRollCallDomainConfig;
import org.hydrogen.domain.audit.AccessLogRepository;
import org.hydrogen.domain.auth.OtpDelivery;
import org.hydrogen.domain.cafeteria.CafeteriaAccessService;
import org.hydrogen.domain.enrollment.EnrollmentDomainConfig;
import org.hydrogen.domain.roles.StudentScopeService;
import org.hydrogen.web.audit.AccessLogRouteSweep;
import org.hydrogen.web.audit.AccessLogWebConfig;
import org.hydrogen.web.audit.AuditsStudentAccess;
import org.hydrogen.web.cafeteria.KitchenLunchRollupController;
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
 * Full Spring Security + SQL Server Spring Session + JTE HTTP integration test for Elementary AM/PM Roll-Call
 * + 1-Click Lunch Count ({@code /attendance/elementary/{sectionId}}) and Kitchen Lunch Rollup
 * ({@code /cafeteria/kitchen-rollup}) ({@code T2-04}, {@code V088}):
 * <ul>
 *   <li>{@link AccessLogRouteSweep#assertNoViolations} and {@link AuditsStudentAccess} audit coverage on
 *       {@link ElementaryRollCallController} and {@link KitchenLunchRollupController};</li>
 *   <li>Teacher section-scope enforcement ({@code 403} on unassigned section) and school-scope enforcement on
 *       {@code /cafeteria/kitchen-rollup};</li>
 *   <li>Combined AM/PM + 1-click lunch form submission with CSRF enforcement, automatic AM-absent exclusion, and
 *       database persistence;</li>
 *   <li>{@code /cafeteria/kitchen-rollup} building totals without confidential USDA eligibility leaks;</li>
 *   <li>{@code Cache-Control: private, no-store}, {@code Vary: Cookie}, strict nonce-based CSP, {@code data-pii-blur},
 *       single {@code <h1>}, zero student names in {@code <title>}, zero inline {@code style=}/{@code on*=}/{@code <svg>},
 *       zero teal tokens, and zero banned words.</li>
 * </ul>
 */
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@SpringBootTest(
        classes = ElementaryRollCallWebTest.TestApp.class,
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
class ElementaryRollCallWebTest {

    private static final String HOST = "elem-rc-web.test";
    private static final String SLUG = "elem-rc-web";
    private static final String MASTER_KEY = Base64.getEncoder().encodeToString(
            "fedcba9876543210fedcba9876543210".getBytes(StandardCharsets.US_ASCII));
    private static final ZoneId DISTRICT_ZONE = ZoneId.of("America/Detroit");
    private static final LocalDate SERVICE_DATE = LocalDate.of(2026, 11, 18);
    private static final Instant FIXED_0845_EST = Instant.parse("2026-11-18T13:45:00Z");

    private static final List<String> BANNED_WORDS = List.of(
            "PowerSchool", "MISTAR", "Skyward", "Infinite Campus", "Synergy", "Aeries",
            "Metro", "SharePoint", "Office", "Windows");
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
    private static long sectionA2;

    private static long stu1;
    private static long stu2;
    private static long stu3;
    private static long stu4;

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
        db = SharedSqlServer.createDatabase("t204_erc_web");
        dbOps = SharedSqlServer.createDatabase("t204_erc_web_ops");
        HydrogenMigrator migrator = new HydrogenMigrator();
        migrator.migrateAllDistricts(List.of(district()), 1);
        migrator.migrateOps(new DriverManagerDataSource(
                SharedSqlServer.jdbcUrl(dbOps), SharedSqlServer.username(), SharedSqlServer.password()));

        ds = new DriverManagerDataSource(
                SharedSqlServer.jdbcUrl(db), SharedSqlServer.username(), SharedSqlServer.password());
        jdbc = JdbcClient.create(ds);

        long districtId = insert("INSERT INTO dbo.districts (slug, name) VALUES (N'" + SLUG + "', N'Willow Creek Schools')");
        schoolA = insert(
                "INSERT INTO dbo.schools (district_id, name, state_school_code, attendance_mode, am_rollcall_cutoff, pm_rollcall_cutoff, lunch_count_enabled) "
                        + "VALUES (" + districtId + ", N'Willow Creek Elementary', N'08401', N'elementary_ampm', '08:30:00', '13:00:00', 1)");
        schoolB = insert(
                "INSERT INTO dbo.schools (district_id, name, state_school_code, attendance_mode, lunch_count_enabled) "
                        + "VALUES (" + districtId + ", N'Aspen Elementary', N'08402', N'elementary_ampm', 1)");
        long yearId = insert("INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) "
                + "VALUES (N'2026-27', '2026-08-25', '2027-06-15', 1)");
        long termId = insert("INSERT INTO dbo.terms (school_year_id, name, starts_on, ends_on) "
                + "VALUES (" + yearId + ", N'Full Year', '2026-08-25', '2027-06-15')");

        long principalA = userWithRole("principal.a@erc-web.test", "Principal Willow", "school_admin", schoolA);
        userWithRole("caf.mgr@erc-web.test", "Chef Morales", "cafeteria_manager", schoolA);
        long teacherA1 = userWithRole("teacher1@erc-web.test", "Ms. Patel", "teacher", schoolA);
        long teacherA2 = userWithRole("teacher2@erc-web.test", "Mr. Brooks", "teacher", schoolA);

        long bellA = insert("INSERT INTO dbo.bell_schedules (school_id, school_year_id, name, is_default) VALUES ("
                + schoolA + ", " + yearId + ", N'Elementary Regular', 1)");
        long hrPeriod = insert("INSERT INTO dbo.bell_periods (bell_schedule_id, period_number, code, name, starts_at, ends_at, instructional_minutes, is_homeroom, sort_order) VALUES ("
                + bellA + ", 1, N'HR', N'Homeroom', '08:00:00', '08:45:00', 45, 1, 1)");
        long courseA = insert("INSERT INTO dbo.courses (district_id, school_id, course_code, title, credits) VALUES ("
                + districtId + ", " + schoolA + ", N'HR3', N'Grade 3 Homeroom', 0.00)");

        sectionA1 = insert(
                "INSERT INTO dbo.sections (school_year_id, term_id, school_id, course_id, section_number, bell_period_id, room, takes_attendance, active) VALUES ("
                        + yearId + ", " + termId + ", " + schoolA + ", " + courseA + ", N'01', " + hrPeriod + ", N'Room 104', 1, 1)");
        sectionA2 = insert(
                "INSERT INTO dbo.sections (school_year_id, term_id, school_id, course_id, section_number, bell_period_id, room, takes_attendance, active) VALUES ("
                        + yearId + ", " + termId + ", " + schoolA + ", " + courseA + ", N'02', " + hrPeriod + ", N'Room 105', 1, 1)");

        jdbc.sql("INSERT INTO dbo.section_teachers (section_id, user_id, teacher_role, active) VALUES (?, ?, N'primary', 1)")
                .params(sectionA1, teacherA1).update();
        jdbc.sql("INSERT INTO dbo.section_teachers (section_id, user_id, teacher_role, active) VALUES (?, ?, N'primary', 1)")
                .params(sectionA2, teacherA2).update();

        stu1 = studentInSection(schoolA, yearId, sectionA1, "ERCW-101", "9970400101", "Aria", "Chen");
        stu2 = studentInSection(schoolA, yearId, sectionA1, "ERCW-102", "9970400102", "Noah", "Diaz");
        stu3 = studentInSection(schoolA, yearId, sectionA1, "ERCW-103", "9970400103", "Liam", "Grant");
        stu4 = studentInSection(schoolA, yearId, sectionA1, "ERCW-104", "9970400104", "Zoe", "Haddad");

        // Confidential USDA eligibility row (must NEVER leak in roll-call or kitchen rollup HTML).
        jdbc.sql("""
                INSERT INTO dbo.cafeteria_student_eligibility (
                    student_id, school_year_id, eligibility_status, basis_code,
                    is_cep_identified, effective_from, active, determined_by_user_id
                ) VALUES (?, ?, N'free', ?, 1, '2026-08-25', 1, ?)
                """).params(stu1, yearId, SECRET_USDA_BASIS, principalA).update();

        // Seed V026 cafeteria settings and menu cycles for SERVICE_DATE.
        jdbc.sql("""
                INSERT INTO dbo.cafeteria_school_settings (
                    school_id, classroom_lunch_count_enabled, lunch_count_cutoff_time
                ) VALUES (?, 1, '09:15:00')
                """).param(schoolA).update();
        long hotItem = insert("INSERT INTO dbo.cafeteria_menu_items (school_id, item_code, display_name, category, is_reimbursable, meal_period, paid_price_cents) VALUES ("
                + schoolA + ", N'HOT-W', N'Hot Lunch', N'reimbursable_lunch', 1, N'lunch', 325)");
        long coldItem = insert("INSERT INTO dbo.cafeteria_menu_items (school_id, item_code, display_name, category, is_reimbursable, meal_period, paid_price_cents) VALUES ("
                + schoolA + ", N'COLD-W', N'Cold Lunch', N'reimbursable_lunch', 1, N'lunch', 325)");
        insert("INSERT INTO dbo.cafeteria_menu_cycles (school_id, service_date, meal_period, menu_item_id, option_label, short_code, available_for_classroom_count, sort_order, active) VALUES ("
                + schoolA + ", '" + SERVICE_DATE + "', N'lunch', " + hotItem + ", N'Hot Pasta', N'hot', 1, 10, 1)");
        insert("INSERT INTO dbo.cafeteria_menu_cycles (school_id, service_date, meal_period, menu_item_id, option_label, short_code, available_for_classroom_count, sort_order, active) VALUES ("
                + schoolA + ", '" + SERVICE_DATE + "', N'lunch', " + coldItem + ", N'Cold Wrap', N'cold', 1, 20, 1)");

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
    void routeSweepAndAuditsStudentAccessCoverElementaryRollCallAndKitchenRollup() {
        AccessLogRouteSweep.assertNoViolations(handlerMapping);

        Set<Class<?>> controllers = Set.of(
                ElementaryRollCallController.class,
                KitchenLunchRollupController.class);
        int audited = 0;
        for (var entry : handlerMapping.getHandlerMethods().entrySet()) {
            var hm = entry.getValue();
            if (controllers.contains(hm.getBeanType())) {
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
        assertThat(audited).isGreaterThanOrEqualTo(4);
    }

    @Test
    @Order(2)
    void unauthenticatedRequestsAndSectionAndSchoolScopeAreEnforced() throws Exception {
        Browser anon = new Browser("198.51.100.50");
        assertThat(anon.get("/attendance/elementary/" + sectionA1, "application/json").statusCode()).isEqualTo(401);
        assertThat(anon.get("/cafeteria/kitchen-rollup?schoolId=" + schoolA, "application/json").statusCode())
                .isEqualTo(401);
        HttpResponse<String> anonHtml = anon.get("/attendance/elementary/" + sectionA1);
        assertThat(anonHtml.statusCode()).isEqualTo(302);
        assertThat(location(anonHtml)).endsWith("/sign-in");

        // Teacher 1 (assigned ONLY to sectionA1) is refused 403 on unassigned sectionA2 and on kitchen rollup.
        Browser teacher1 = new Browser("198.51.100.51");
        teacher1.signInWithOtp("teacher1@erc-web.test");

        assertThat(teacher1.get("/attendance/elementary/" + sectionA2 + "?date=" + SERVICE_DATE).statusCode())
                .isEqualTo(403);
        assertThat(teacher1.get("/cafeteria/kitchen-rollup?schoolId=" + schoolA + "&date=" + SERVICE_DATE).statusCode())
                .isEqualTo(403);

        HttpResponse<String> ownSheet = teacher1.get(
                "/attendance/elementary/" + sectionA1 + "?date=" + SERVICE_DATE + "&session=AM");
        assertThat(ownSheet.statusCode()).isEqualTo(200);
        String csrf = extractCsrf(ownSheet.body());

        // POST to unassigned sectionA2 returns 403 even with a valid CSRF token.
        assertThat(teacher1.postEntries("/attendance/elementary/" + sectionA2, List.of(
                Map.entry("_csrf", csrf),
                Map.entry("date", SERVICE_DATE.toString()),
                Map.entry("session", "AM"))).statusCode()).isEqualTo(403);

        // Principal A (scoped to schoolA) cannot open schoolB kitchen rollup -> 403.
        Browser principal = new Browser("198.51.100.52");
        principal.signInWithOtp("principal.a@erc-web.test");
        assertThat(principal.get("/cafeteria/kitchen-rollup?schoolId=" + schoolB + "&date=" + SERVICE_DATE).statusCode())
                .isEqualTo(403);
    }

    @Test
    @Order(3)
    void combinedAmPmLunchSubmissionAndKitchenRollupRenderTotalsWithoutUsdaLeaks() throws Exception {
        Browser teacher1 = new Browser("198.51.100.53");
        teacher1.signInWithOtp("teacher1@erc-web.test");

        // 1. Load elementary roll-call sheet: verify headers, strict CSP, privacy blur, and hygiene.
        HttpResponse<String> sheetResp = teacher1.get(
                "/attendance/elementary/" + sectionA1 + "?date=" + SERVICE_DATE + "&session=AM");
        assertThat(sheetResp.statusCode()).isEqualTo(200);
        assertSecurityHeaders("GET /attendance/elementary/{id}", sheetResp);
        assertPageHygiene("GET /attendance/elementary/{id}", sheetResp.body());
        assertThat(sheetResp.body())
                .contains("Grade 3 Homeroom")
                .contains("Aria Chen")
                .contains("data-pii-blur")
                .contains("/js/elementary_rollcall.js")
                .doesNotContain(SECRET_USDA_BASIS)
                .doesNotContainIgnoringCase("free_reduced");

        // 2. Missing CSRF token on POST is refused with 403.
        assertThat(teacher1.postEntries("/attendance/elementary/" + sectionA1, List.of(
                Map.entry("date", SERVICE_DATE.toString()),
                Map.entry("session", "BOTH"),
                Map.entry("am[" + stu1 + "]", "P"))).statusCode()).isEqualTo(403);

        // 3. Submit combined AM/PM marks + 1-click lunch chips (stu3 is AM absent so 'sack' must be auto-excluded).
        String csrf = extractCsrf(sheetResp.body());
        List<Map.Entry<String, String>> formEntries = new ArrayList<>();
        formEntries.add(Map.entry("_csrf", csrf));
        formEntries.add(Map.entry("date", SERVICE_DATE.toString()));
        formEntries.add(Map.entry("session", "BOTH"));
        formEntries.add(Map.entry("studentIds", Long.toString(stu1)));
        formEntries.add(Map.entry("studentIds", Long.toString(stu2)));
        formEntries.add(Map.entry("studentIds", Long.toString(stu3)));
        formEntries.add(Map.entry("studentIds", Long.toString(stu4)));
        formEntries.add(Map.entry("am[" + stu1 + "]", "P"));
        formEntries.add(Map.entry("pm[" + stu1 + "]", "P"));
        formEntries.add(Map.entry("lunch[" + stu1 + "]", "hot"));
        formEntries.add(Map.entry("am[" + stu2 + "]", "P"));
        formEntries.add(Map.entry("pm[" + stu2 + "]", "A"));
        formEntries.add(Map.entry("lunch[" + stu2 + "]", "cold"));
        formEntries.add(Map.entry("am[" + stu3 + "]", "A"));
        formEntries.add(Map.entry("pm[" + stu3 + "]", "A"));
        formEntries.add(Map.entry("lunch[" + stu3 + "]", "sack"));
        formEntries.add(Map.entry("am[" + stu4 + "]", "P"));
        formEntries.add(Map.entry("pm[" + stu4 + "]", "P"));
        formEntries.add(Map.entry("lunch[" + stu4 + "]", "home"));
        formEntries.add(Map.entry("notes", "Room 104 early lunch"));

        HttpResponse<String> submitResp = teacher1.postEntries("/attendance/elementary/" + sectionA1, formEntries);
        assertThat(submitResp.statusCode()).isEqualTo(303);

        HttpResponse<String> afterSubmit = teacher1.get(location(submitResp));
        assertThat(afterSubmit.statusCode()).isEqualTo(200);
        assertSecurityHeaders("GET /attendance/elementary/{id} (after submit)", afterSubmit);
        assertPageHygiene("GET /attendance/elementary/{id} (after submit)", afterSubmit.body());
        assertThat(afterSubmit.body())
                .contains("We saved roll-call and lunch counts")
                .contains("Room 104 early lunch");

        // Verify persisted daily_lunch_counts & daily_attendances.
        String persistedCounts = jdbc.sql("""
                SELECT CONCAT(hot_count, N'|', cold_count, N'|', sack_count, N'|',
                              milk_count, N'|', home_count, N'|', excluded_absent_count)
                FROM dbo.daily_lunch_counts
                WHERE school_id = ? AND section_id = ? AND service_date = ?
                """).params(schoolA, sectionA1, Date.valueOf(SERVICE_DATE)).query(String.class).single();
        assertThat(persistedCounts).isEqualTo("1|1|0|0|1|1");

        String daily1 = jdbc.sql("SELECT daily_status FROM dbo.daily_attendances WHERE student_id = ? AND attendance_date = ?")
                .params(stu1, Date.valueOf(SERVICE_DATE)).query(String.class).single();
        String daily2 = jdbc.sql("SELECT daily_status FROM dbo.daily_attendances WHERE student_id = ? AND attendance_date = ?")
                .params(stu2, Date.valueOf(SERVICE_DATE)).query(String.class).single();
        String daily3 = jdbc.sql("SELECT daily_status FROM dbo.daily_attendances WHERE student_id = ? AND attendance_date = ?")
                .params(stu3, Date.valueOf(SERVICE_DATE)).query(String.class).single();
        assertThat(daily1).isEqualTo("present");
        assertThat(daily2).isEqualTo("half_day_present");
        assertThat(daily3).isEqualTo("absent_unexcused");

        // 4. Cafeteria manager opens /cafeteria/kitchen-rollup and sees building totals with ZERO USDA eligibility leaks
        //    and ZERO student names.
        Browser cafBrowser = new Browser("198.51.100.54");
        cafBrowser.signInWithOtp("caf.mgr@erc-web.test");

        HttpResponse<String> rollupResp = cafBrowser.get(
                "/cafeteria/kitchen-rollup?schoolId=" + schoolA + "&date=" + SERVICE_DATE);
        assertThat(rollupResp.statusCode()).isEqualTo(200);
        assertSecurityHeaders("GET /cafeteria/kitchen-rollup", rollupResp);
        assertPageHygiene("GET /cafeteria/kitchen-rollup", rollupResp.body());

        String rollupHtml = rollupResp.body();
        assertThat(rollupHtml)
                .contains("Willow Creek Elementary")
                .contains("Room 104")
                .contains("Room 104 early lunch")
                .contains("1 / 2")
                .doesNotContain("Aria")
                .doesNotContain("Chen")
                .doesNotContain("Noah")
                .doesNotContain("Diaz")
                .doesNotContain(SECRET_USDA_BASIS)
                .doesNotContainIgnoringCase("direct_cert")
                .doesNotContainIgnoringCase("free_reduced")
                .doesNotContainIgnoringCase("7 cfr 245.6")
                .doesNotContainIgnoringCase("cep_identified");

        // 5. FERPA access log captured both elementary roll-call and kitchen rollup routes.
        Awaitility.await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> {
            int rollCallLogs = jdbc.sql("""
                    SELECT COUNT(*) FROM dbo.access_log_entries
                    WHERE action = N'elementary_homeroom_rollcall'
                    """).query(Integer.class).single();
            int rollupLogs = jdbc.sql("""
                    SELECT COUNT(*) FROM dbo.access_log_entries
                    WHERE action = N'cafeteria_kitchen_lunch_rollup'
                    """).query(Integer.class).single();
            assertThat(rollCallLogs).isGreaterThanOrEqualTo(3);
            assertThat(rollupLogs).isGreaterThanOrEqualTo(1);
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
        for (String namePart : List.of("Aria", "Chen", "Noah", "Diaz", "Liam", "Grant", "Zoe", "Haddad")) {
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

    private static long studentInSection(
            long schoolId, long yearId, long sectionId, String sisId, String uic, String first, String last) {
        long sid = insert(
                "INSERT INTO dbo.students (school_id, sis_id, uic, state_student_id, first_name, last_name, birth_date, grade_level, status) VALUES ("
                        + schoolId + ", N'" + sisId + "', N'" + uic + "', N'" + uic + "', N'"
                        + first + "', N'" + last + "', '2017-09-10', N'03', N'active')");
        jdbc.sql("INSERT INTO dbo.enrollments (student_id, school_id, school_year_id, grade_level, start_date, is_primary, status) "
                        + "VALUES (?, ?, ?, N'03', '2026-08-25', 1, N'active')")
                .params(sid, schoolId, yearId).update();
        jdbc.sql("INSERT INTO dbo.student_schedules (student_id, section_id, start_date, status) VALUES (?, ?, '2026-08-25', N'active')")
                .params(sid, sectionId).update();
        return sid;
    }

    private static long insert(String sql) {
        return jdbc.sql(sql + "; SELECT CAST(SCOPE_IDENTITY() AS BIGINT);").query(Long.class).single();
    }

    private static TenantDescriptor district() {
        return new TenantDescriptor(
                SLUG, "Willow Creek Schools", Set.of(HOST),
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
        AttendanceDomainConfig.class,
        ElementaryRollCallDomainConfig.class,
        ElementaryRollCallController.class,
        KitchenLunchRollupController.class,
        PrivacyBlurController.class,
        PrivacyBlurFilter.class,
        AccessLogWebConfig.class,
        AccessLogRepository.class
    })
    static class TestApp {

        @Bean
        @org.springframework.context.annotation.Primary
        org.hydrogen.domain.attendance.AttendanceSettings elementaryTestAttendanceSettings(
                org.springframework.core.env.Environment environment) {
            return org.hydrogen.domain.attendance.AttendanceSettings.from(
                    environment, Clock.fixed(FIXED_0845_EST, DISTRICT_ZONE));
        }

        @Bean
        CafeteriaAccessService cafeteriaAccessService(StudentScopeService studentScopeService) {
            return new CafeteriaAccessService(studentScopeService);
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
