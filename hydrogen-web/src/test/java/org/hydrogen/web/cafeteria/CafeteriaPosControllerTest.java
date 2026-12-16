package org.hydrogen.web.cafeteria;

import static org.assertj.core.api.Assertions.assertThat;

import com.zaxxer.hikari.HikariDataSource;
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
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.migration.HydrogenMigrator;
import org.hydrogen.db.ops.OpsDataSourceProvider;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.db.tenancy.TenantRegistry;
import org.hydrogen.db.test.SharedSqlServer;
import org.hydrogen.domain.audit.AccessLogRepository;
import org.hydrogen.domain.auth.AuthMethod;
import org.hydrogen.domain.auth.AuthUser;
import org.hydrogen.domain.cafeteria.CafeteriaDomainConfig;
import org.hydrogen.domain.enrollment.EnrollmentDomainConfig;
import org.hydrogen.domain.roles.StudentScopeService;
import org.hydrogen.web.audit.AccessLogInterceptor;
import org.hydrogen.web.audit.AccessLogWebConfig;
import org.hydrogen.web.security.HydrogenAuthentication;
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
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Live SQL Server HTTP test for {@link CafeteriaPosController} (Phase 2):
 * <ul>
 *   <li>{@code /cafeteria/pos} focus mode ({@code frame--focus}), zero overt-ID strings, {@code V017} allergy
 *       hard-stop {@code 409 Conflict} &amp; confirmed {@code 200 OK}, offline JSON batch sync;</li>
 *   <li>{@code /cafeteria/classroom-counts} &amp; Kitchen Prep totals;</li>
 *   <li>{@code /cafeteria/accounts}, manual deposit, and conflict resolution;</li>
 *   <li>{@code /cafeteria/shifts} true blind closeout;</li>
 *   <li>{@code /cafeteria/claims} and zero-egress {@code /cafeteria/claims.pdf} ({@code %PDF-});</li>
 *   <li>{@code POST /cafeteria/portal/prepay} CSP-safe {@code 303 See Other} redirect;</li>
 *   <li>Role {@code 403} isolation and zero banned words across all rendered screens.</li>
 * </ul>
 */
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@SpringBootTest(
        classes = CafeteriaPosControllerTest.TestApp.class,
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "spring.flyway.enabled=false",
            "spring.main.banner-mode=off",
            "gg.jte.use-precompiled-templates=true",
            "hydrogen.cafeteria.eligibility.kek=AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA="
        })
class CafeteriaPosControllerTest {

    private static final List<String> BANNED_WORDS = List.of(
            "PowerSchool", "MISTAR", "Skyward", "Infinite Campus", "Synergy", "Aeries", "Metro", "SharePoint", "Office", "Windows");

    private static String dbName;
    private static HikariDataSource ds;
    private static TenantDescriptor tenant;
    private static long schoolA;
    private static long director;
    private static long cashier;
    private static long teacher;
    private static long guardianUser;
    private static long studentA;
    private static long menuLunchId;
    private static long menuCycleId;
    private static long sectionId;

    @Value("${local.server.port}")
    int port;

    @BeforeAll
    static void setUp() {
        dbName = SharedSqlServer.createDatabase("caf_pos_web");
        tenant = new TenantDescriptor(
                "caf-pw", "Oakridge POS Web District", Set.of("caf-pw.test"),
                SharedSqlServer.jdbcUrl(dbName), null,
                SharedSqlServer.username(), SharedSqlServer.password(),
                null, null, TenantDescriptor.STATUS_ACTIVE);
        new HydrogenMigrator().migrateAllDistricts(List.of(tenant), 1);

        ds = new HikariDataSource();
        ds.setJdbcUrl(SharedSqlServer.jdbcUrl(dbName));
        ds.setUsername(SharedSqlServer.username());
        ds.setPassword(SharedSqlServer.password());
        ds.setMaximumPoolSize(4);

        JdbcClient jdbc = JdbcClient.create(ds);
        long district = insert(jdbc, "INSERT INTO dbo.districts (slug, name) VALUES (N'caf-pw', N'Oakridge POS Web District')", "districts");
        schoolA = insert(jdbc, "INSERT INTO dbo.schools (district_id, name, state_school_code) VALUES ("
                + district + ", N'Oakridge Elementary', N'04610')", "schools");
        long year = insert(jdbc, "INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) "
                + "VALUES (N'2026-27', '2026-08-31', '2027-06-11', 1)", "school_years");

        jdbc.sql("""
                        INSERT INTO dbo.cafeteria_school_settings
                            (school_id, meal_program_mode, classroom_lunch_count_enabled, lunch_count_cutoff_time, attendance_factor_pct)
                        VALUES (?, N'standard_nslp', 1, '09:15:00', 93.00)
                        """).param(schoolA).update();

        director = userWithRole(jdbc, "director@pw.test", "food_service_director", null);
        cashier = userWithRole(jdbc, "cashier@pw.test", "cafeteria_cashier", schoolA);
        teacher = userWithRole(jdbc, "teacher@pw.test", "teacher", schoolA);

        studentA = insert(jdbc, "INSERT INTO dbo.students (school_id, sis_id, uic, state_student_id, first_name, last_name, birth_date, grade_level, status) VALUES ("
                + schoolA + ", N'PW-101', N'9960400001', N'9960400001', N'Maya', N'Patel', '2018-04-15', N'03', N'active')", "students");
        jdbc.sql("INSERT INTO dbo.enrollments (student_id, school_id, school_year_id, grade_level, start_date, is_primary) VALUES (?, ?, ?, N'03', '2026-08-31', 1)")
                .params(studentA, schoolA, year).update();
        jdbc.sql("""
                        INSERT INTO dbo.cafeteria_student_eligibility
                            (student_id, school_year_id, eligibility_status, basis_code, effective_from, active)
                        VALUES (?, ?, N'free', N'direct_cert_snap', '2026-09-01', 1)
                        """).params(studentA, year).update();
        jdbc.sql("""
                        INSERT INTO dbo.health_alerts
                            (student_id, school_id, alert_category, severity, chip_label, compact_chip_label,
                             action_summary, applies_to_cafeteria, allergen_tags_json, active)
                        VALUES (?, ?, N'severe_allergy', N'life_threatening', N'Severe Allergy - Peanuts',
                                N'Allergy: Peanuts', N'EpiPen in clinic', 1, N'["peanuts"]', 1)
                        """).params(studentA, schoolA).update();

        menuLunchId = insert(jdbc, "INSERT INTO dbo.cafeteria_menu_items "
                + "(school_id, item_code, display_name, category, is_reimbursable, meal_period, "
                + "paid_price_cents, reduced_price_cents, free_price_cents, allergen_tags_json, active) VALUES ("
                + schoolA + ", N'HOT-A', N'Hot A Lunch', N'reimbursable_lunch', 1, N'lunch', 325, 40, 0, N'[\"peanuts\"]', 1)",
                "cafeteria_menu_items");

        LocalDate today = LocalDate.now(java.time.ZoneId.of("America/Detroit"));
        menuCycleId = insert(jdbc, "INSERT INTO dbo.cafeteria_menu_cycles "
                + "(school_id, service_date, meal_period, menu_item_id, option_label, short_code, available_for_classroom_count, active) VALUES ("
                + schoolA + ", '" + today + "', N'lunch', " + menuLunchId + ", N'Hot A Lunch', N'Hot A', 1, 1)",
                "cafeteria_menu_cycles");

        long courseId = insert(jdbc, "INSERT INTO dbo.courses (district_id, school_id, course_code, title) VALUES ("
                + district + ", " + schoolA + ", N'HR-3', N'Homeroom 3')", "courses");
        sectionId = insert(jdbc, "INSERT INTO dbo.sections (school_year_id, school_id, course_id, section_number, room, active) VALUES ("
                + year + ", " + schoolA + ", " + courseId + ", N'01', N'104', 1)", "sections");
        jdbc.sql("INSERT INTO dbo.section_teachers (section_id, user_id, teacher_role, active) VALUES (?, ?, N'primary', 1)")
                .params(sectionId, teacher).update();
        jdbc.sql("INSERT INTO dbo.student_schedules (student_id, section_id, start_date, status) VALUES (?, ?, '2026-08-31', N'active')")
                .params(studentA, sectionId).update();
        jdbc.sql("INSERT INTO dbo.daily_attendances (student_id, home_school_id, attendance_date, daily_status) VALUES (?, ?, ?, N'present')")
                .params(studentA, schoolA, today).update();

        guardianUser = insert(jdbc, "INSERT INTO dbo.users (email, display_name, status) VALUES (N'parent@pw.test', N'Nadia Patel', N'active')", "users");
        long guardianId = insert(jdbc, "INSERT INTO dbo.guardians (user_id, first_name, last_name, email) VALUES ("
                + guardianUser + ", N'Nadia', N'Patel', N'parent@pw.test')", "guardians");
        jdbc.sql("INSERT INTO dbo.student_guardians (student_id, guardian_id, relationship, educational_rights, lives_with, flags_json) "
                        + "VALUES (?, ?, N'Mother', 1, 1, N'[]')")
                .params(studentA, guardianId).update();
    }

    @AfterAll
    static void tearDown() {
        if (ds != null) {
            ds.close();
        }
        SharedSqlServer.dropDatabaseQuietly(dbName);
    }

    @Test
    void exercisesPosFocusModeAllergyHardStopOfflineSyncClassroomCountsShiftsClaimsPdfPortalAndRbac() throws Exception {
        // 1. Role 403 checks: teacher denied POS/accounts/claims; cashier denied claims.
        assertThat(get(teacher, "/cafeteria/pos").statusCode()).isEqualTo(403);
        assertThat(get(teacher, "/cafeteria/accounts").statusCode()).isEqualTo(403);
        assertThat(get(teacher, "/cafeteria/claims").statusCode()).isEqualTo(403);
        assertThat(get(cashier, "/cafeteria/claims").statusCode()).isEqualTo(403);
        assertThat(get(cashier, "/cafeteria/claims.pdf").statusCode()).isEqualTo(403);

        // 2. Cashier opens shift -> GET /cafeteria/shifts omits expected totals while open!
        assertThat(postForm(cashier, "/cafeteria/shifts/open",
                "schoolId=" + schoolA + "&terminalLabel=Line+1&mealPeriod=lunch&openingFloatDollars=50.00&returnTo=shifts")
                .statusCode()).isEqualTo(302);
        long shiftId = JdbcClient.create(ds).sql("SELECT MAX(id) FROM dbo.cafeteria_pos_shifts").query(Long.class).single();

        HttpResponse<String> shiftsOpenPage = get(cashier, "/cafeteria/shifts");
        assertThat(shiftsOpenPage.statusCode()).isEqualTo(200);
        assertThat(shiftsOpenPage.body()).contains("Blind closeout").contains("Expected totals are hidden");
        assertNoTitlePiiAndNoBannedWords(shiftsOpenPage.body(), "Maya", "Patel");

        // 3. GET /cafeteria/pos: focusMode = true (.frame--focus), zero overt-ID markers (7 CFR 245.8), allergy banner!
        HttpResponse<String> posPage = get(cashier, "/cafeteria/pos?schoolId=" + schoolA + "&q=PW-101");
        assertThat(posPage.statusCode()).isEqualTo(200);
        assertThat(posPage.headers().firstValue("Cache-Control")).contains("private, no-store");
        assertThat(posPage.body())
                .contains("frame--focus")
                .contains("Allergy safety check required")
                .contains("Confirm tray checked safe")
                .contains("data-caf-bystander-privacy=\"true\"")
                .contains("cafeteria_pos.js")
                .doesNotContain("data-caf-tier");
        assertThat(posPage.body().toLowerCase(Locale.ROOT))
                .doesNotContain("free and reduced")
                .doesNotContain("direct_cert_snap");
        assertNoTitlePiiAndNoBannedWords(posPage.body(), "Maya", "Patel");

        // 4. GET /cafeteria/pos/lookup JSON: zero overt tierKey/breakfastPrice/lunchPrice or Free/Reduced/Paid strings!
        HttpResponse<String> lookupJson = get(cashier, "/cafeteria/pos/lookup?schoolId=" + schoolA + "&q=PW-101");
        assertThat(lookupJson.statusCode()).isEqualTo(200);
        assertThat(lookupJson.body())
                .contains("\"severeAllergyHardStop\":true")
                .doesNotContain("\"tierKey\"")
                .doesNotContain("\"breakfastPrice\"")
                .doesNotContain("\"lunchPrice\"");
        assertThat(lookupJson.body().toLowerCase(Locale.ROOT))
                .doesNotContain("\"free\"")
                .doesNotContain("\"reduced\"")
                .doesNotContain("\"paid\"");

        // 5. POST /cafeteria/pos/sale JSON: 409 Conflict without allergy confirmation, 200 OK with confirmation!
        String saleUuid = UUID.randomUUID().toString();
        String unconfirmedJson = """
                {"clientTxnUuid":"%s","schoolId":%d,"shiftId":%d,"studentId":%d,"mealPeriod":"lunch",
                 "tenderType":"account","allergyConfirmed":false,"items":[{"menuItemId":%d,"quantity":1}]}
                """.formatted(saleUuid, schoolA, shiftId, studentA, menuLunchId);
        HttpResponse<String> blockedSale = postJson(cashier, "/cafeteria/pos/sale", unconfirmedJson);
        assertThat(blockedSale.statusCode()).isEqualTo(409);
        assertThat(blockedSale.body()).contains("\"allergyConfirmationRequired\":true");

        String confirmedJson = """
                {"clientTxnUuid":"%s","schoolId":%d,"shiftId":%d,"studentId":%d,"mealPeriod":"lunch",
                 "tenderType":"account","allergyConfirmed":true,"items":[{"menuItemId":%d,"quantity":1}]}
                """.formatted(saleUuid, schoolA, shiftId, studentA, menuLunchId);
        HttpResponse<String> okSale = postJson(cashier, "/cafeteria/pos/sale", confirmedJson);
        assertThat(okSale.statusCode()).isEqualTo(200);
        assertThat(okSale.body()).contains("\"ok\":true").contains("\"allergyAcknowledged\":true");

        // 6. POST /cafeteria/pos/sync JSON offline batch (replay + duplicate meal conflict!).
        String dupUuid = UUID.randomUUID().toString();
        String syncPayload = """
                {"sales":[
                  {"clientTxnUuid":"%s","schoolId":%d,"shiftId":%d,"studentId":%d,"mealPeriod":"lunch",
                   "tenderType":"account","allergyConfirmed":true,"offlineCaptured":true,"items":[{"menuItemId":%d,"quantity":1}]},
                  {"clientTxnUuid":"%s","schoolId":%d,"shiftId":%d,"studentId":%d,"mealPeriod":"lunch",
                   "tenderType":"account","allergyConfirmed":true,"offlineCaptured":true,"items":[{"menuItemId":%d,"quantity":1}]}
                ]}
                """.formatted(saleUuid, schoolA, shiftId, studentA, menuLunchId,
                dupUuid, schoolA, shiftId, studentA, menuLunchId);
        HttpResponse<String> syncResp = postJson(cashier, "/cafeteria/pos/sync", syncPayload);
        assertThat(syncResp.statusCode()).isEqualTo(200);
        assertThat(syncResp.body()).contains("\"duplicateSkippedCount\":1").contains("\"conflictCount\":1");

        // 7. Accounts page, deposit, and conflict resolution (cashier 403, director 302).
        HttpResponse<String> accountsPage = get(director, "/cafeteria/accounts");
        assertThat(accountsPage.statusCode()).isEqualTo(200);
        assertThat(accountsPage.body()).contains("Student meal accounts").contains("duplicate_reimbursable_meal");
        assertNoTitlePiiAndNoBannedWords(accountsPage.body(), "Maya", "Patel");

        assertThat(postForm(cashier, "/cafeteria/accounts/" + studentA + "/deposit",
                "method=cash&amountDollars=15.00&shiftId=" + shiftId + "&memo=" + enc("Cash deposit")).statusCode())
                .isEqualTo(302);

        long conflictId = JdbcClient.create(ds).sql("SELECT MAX(id) FROM dbo.cafeteria_sync_conflicts").query(Long.class).single();
        assertThat(postForm(cashier, "/cafeteria/conflicts/" + conflictId + "/resolve", "action=reclassified_second_meal").statusCode())
                .isEqualTo(403);
        assertThat(postForm(director, "/cafeteria/conflicts/" + conflictId + "/resolve", "action=reclassified_second_meal").statusCode())
                .isEqualTo(302);

        // 8. Blind shift closeout!
        assertThat(postForm(cashier, "/cafeteria/shifts/" + shiftId + "/close",
                "countedCashDollars=65.00&countedCheckDollars=0.00&notes=Balanced").statusCode())
                .isEqualTo(302);

        // 9. Classroom Lunch Counts & Kitchen Prep Dashboard (accessible to teacher and director).
        HttpResponse<String> clcGet = get(teacher, "/cafeteria/classroom-counts?schoolId=" + schoolA + "&sectionId=" + sectionId);
        assertThat(clcGet.statusCode()).isEqualTo(200);
        assertThat(clcGet.body()).contains("Classroom lunch counts").contains("Hot A");
        assertNoTitlePiiAndNoBannedWords(clcGet.body(), "Maya", "Patel");

        assertThat(postForm(teacher, "/cafeteria/classroom-counts",
                "schoolId=" + schoolA + "&sectionId=" + sectionId + "&choice_" + studentA + "=cycle:" + menuCycleId).statusCode())
                .isEqualTo(302);

        // 10. USDA Monthly Claims HTML & zero-egress PDF (%PDF-).
        HttpResponse<String> claimsPage = get(director, "/cafeteria/claims?schoolId=" + schoolA);
        assertThat(claimsPage.statusCode()).isEqualTo(200);
        assertThat(claimsPage.body()).contains("Audit packet preview").contains("7 CFR 210.23(c)");
        assertNoTitlePiiAndNoBannedWords(claimsPage.body(), "Maya", "Patel");

        HttpResponse<byte[]> claimsPdf = getBytes(director, "/cafeteria/claims.pdf?schoolId=" + schoolA);
        assertThat(claimsPdf.statusCode()).isEqualTo(200);
        assertThat(new String(claimsPdf.body(), 0, 5, StandardCharsets.US_ASCII)).isEqualTo("%PDF-");

        // 11. Parent Portal Online Prepayment: CSP-safe 303 See Other for guardian, 403 for unlinked teacher!
        HttpResponse<String> prepayResp = postForm(guardianUser, "/cafeteria/portal/prepay",
                "studentId=" + studentA + "&amountDollars=25.00");
        assertThat(prepayResp.statusCode()).isEqualTo(303);
        assertThat(prepayResp.headers().firstValue("Location")).isPresent();
        assertThat(postForm(teacher, "/cafeteria/portal/prepay",
                "studentId=" + studentA + "&amountDollars=25.00").statusCode()).isEqualTo(403);
    }

    private static void assertNoTitlePiiAndNoBannedWords(String html, String first, String last) {
        Matcher m = Pattern.compile("<title>(.*?)</title>", Pattern.DOTALL).matcher(html);
        assertThat(m.find()).isTrue();
        String title = m.group(1);
        assertThat(title).doesNotContain(first).doesNotContain(last);
        String lower = html.toLowerCase(Locale.ROOT);
        for (String banned : BANNED_WORDS) {
            assertThat(lower)
                    .as("HTML must not contain banned word '%s'", banned)
                    .doesNotContain(banned.toLowerCase(Locale.ROOT));
        }
    }

    private HttpResponse<String> get(long actorUserId, String path) throws Exception {
        HttpClient client = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();
        HttpRequest req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("X-Forwarded-Host", "caf-pw.test")
                .header("X-Test-User", Long.toString(actorUserId))
                .GET()
                .build();
        return client.send(req, HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<byte[]> getBytes(long actorUserId, String path) throws Exception {
        HttpClient client = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();
        HttpRequest req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("X-Forwarded-Host", "caf-pw.test")
                .header("X-Test-User", Long.toString(actorUserId))
                .GET()
                .build();
        return client.send(req, HttpResponse.BodyHandlers.ofByteArray());
    }

    private HttpResponse<String> postForm(long actorUserId, String path, String formBody) throws Exception {
        HttpClient client = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();
        HttpRequest req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("X-Forwarded-Host", "caf-pw.test")
                .header("X-Test-User", Long.toString(actorUserId))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(formBody))
                .build();
        return client.send(req, HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> postJson(long actorUserId, String path, String jsonBody) throws Exception {
        HttpClient client = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();
        HttpRequest req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("X-Forwarded-Host", "caf-pw.test")
                .header("X-Test-User", Long.toString(actorUserId))
                .header("Content-Type", "application/json")
                .header("Accept", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(jsonBody))
                .build();
        return client.send(req, HttpResponse.BodyHandlers.ofString());
    }

    private static String enc(String s) {
        return URLEncoder.encode(s, StandardCharsets.UTF_8);
    }

    private static long userWithRole(JdbcClient jdbc, String email, String roleKey, Long schoolId) {
        long uid = insert(jdbc, "INSERT INTO dbo.users (email, display_name, status) VALUES (N'"
                + email + "', N'" + email + "', N'active')", "users");
        jdbc.sql("INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id, active) "
                        + "SELECT ?, r.id, ?, 1 FROM dbo.roles r WHERE r.role_key = ?")
                .params(uid, schoolId, roleKey).update();
        return uid;
    }

    private static long insert(JdbcClient jdbc, String sql, String table) {
        jdbc.sql(sql).update();
        return jdbc.sql("SELECT MAX(id) FROM dbo." + table).query(Long.class).single();
    }

    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration(excludeName = {
        "org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration",
        "org.springframework.boot.security.autoconfigure.SecurityAutoConfiguration",
        "org.springframework.boot.security.autoconfigure.web.servlet.ServletWebSecurityAutoConfiguration"
    })
    @Import({
        EnrollmentDomainConfig.class,
        CafeteriaDomainConfig.class,
        CafeteriaPosController.class,
        AccessLogWebConfig.class,
        PrivacyBlurFilter.class,
        StudentScopeService.class,
        AccessLogRepository.class
    })
    static class TestApp {

        @Bean
        TenantRegistry tenantRegistry() {
            return new TenantRegistry() {
                @Override public Optional<TenantDescriptor> findByHost(String h) { return "caf-pw.test".equals(h) ? Optional.of(tenant) : Optional.empty(); }
                @Override public Optional<TenantDescriptor> findBySlug(String s) { return "caf-pw".equals(s) ? Optional.of(tenant) : Optional.empty(); }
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
        DistrictRoutingFilter districtRoutingFilter(TenantRegistry registry) {
            return new DistrictRoutingFilter(registry, new TrustedProxyMatcher(List.of("127.0.0.1/32")));
        }

        @Bean
        OncePerRequestFilter testActorFilter() {
            return new OncePerRequestFilter() {
                @Override
                protected void doFilterInternal(
                        HttpServletRequest req, HttpServletResponse res, FilterChain chain)
                        throws ServletException, IOException {
                    String hdr = req.getHeader("X-Test-User");
                    if (hdr != null && !hdr.isBlank()) {
                        long uid = Long.parseLong(hdr.trim());
                        req.setAttribute(AccessLogInterceptor.USER_ID_ATTRIBUTE, uid);
                        var ctx = SecurityContextHolder.createEmptyContext();
                        ctx.setAuthentication(new HydrogenAuthentication(new AuthUser(
                                uid, "caf-pw", "u" + uid + "@pw.test", "User " + uid,
                                AuthMethod.EMAIL_OTP, true, Instant.now())));
                        SecurityContextHolder.setContext(ctx);
                    }
                    try {
                        chain.doFilter(req, res);
                    } finally {
                        SecurityContextHolder.clearContext();
                    }
                }
            };
        }
    }
}
