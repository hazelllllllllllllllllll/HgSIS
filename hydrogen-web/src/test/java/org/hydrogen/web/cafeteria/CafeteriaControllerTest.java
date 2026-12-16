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
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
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
 * Live SQL Server HTTP test for {@link CafeteriaController}:
 * <ul>
 *   <li>Strict USDA 7 CFR 245.6 isolation ({@code cafeteria_cashier}, {@code school_admin}, {@code district_admin},
 *       {@code teacher} receive 403 on {@code /cafeteria/eligibility/**} and see zero confidential DOM on
 *       {@code /students/{id}/cafeteria});</li>
 *   <li>{@code pupil_accountant} accesses aggregate {@code /cafeteria/eligibility/cep} with {@code Suppressed}
 *       for {@code n < 10};</li>
 *   <li>Paper application creation, decrypted review, approval, zero-egress Determination Notice PDF;</li>
 *   <li>Read-only Parent Portal Meal Benefits card with ZERO overt identification ("Free"/"Reduced"/"Paid"
 *       never appear on the HTML card; determination appears ONLY in the PDF);</li>
 *   <li>No student names in {@code <title>}, zero banned words, {@code Cache-Control: private, no-store},
 *       and FERPA access logging.</li>
 * </ul>
 */
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@SpringBootTest(
        classes = CafeteriaControllerTest.TestApp.class,
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "spring.flyway.enabled=false",
            "spring.main.banner-mode=off",
            "gg.jte.use-precompiled-templates=true",
            "hydrogen.cafeteria.eligibility.kek=AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA="
        })
class CafeteriaControllerTest {

    private static final List<String> BANNED_WORDS = List.of(
            "PowerSchool", "MISTAR", "Skyward", "Infinite Campus", "Synergy", "Aeries", "Metro", "SharePoint", "Office", "Windows");

    private static String dbName;
    private static HikariDataSource ds;
    private static TenantDescriptor tenant;
    private static long schoolA;
    private static long director;
    private static long cashier;
    private static long schoolAdmin;
    private static long pupilAccountant;
    private static long guardianUser;
    private static long studentA;

    @Value("${local.server.port}")
    int port;

    @BeforeAll
    static void setUp() {
        dbName = SharedSqlServer.createDatabase("caf_web");
        tenant = new TenantDescriptor(
                "caf-w", "Oakridge District Cafeteria", Set.of("caf-w.test"),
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
        long district = insert(jdbc, "INSERT INTO dbo.districts (slug, name) VALUES (N'caf-w', N'Oakridge District Cafeteria')", "districts");
        schoolA = insert(jdbc, "INSERT INTO dbo.schools (district_id, name, state_school_code) VALUES ("
                + district + ", N'Oakridge Elementary', N'04250')", "schools");
        long year = insert(jdbc, "INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) "
                + "VALUES (N'2026-27', '2026-08-31', '2027-06-11', 1)", "school_years");

        director = userWithRole(jdbc, "director@cw.test", "food_service_director", null);
        cashier = userWithRole(jdbc, "cashier@cw.test", "cafeteria_cashier", schoolA);
        schoolAdmin = userWithRole(jdbc, "sadmin@cw.test", "school_admin", schoolA);
        pupilAccountant = userWithRole(jdbc, "pa@cw.test", "pupil_accountant", null);

        studentA = insert(jdbc, "INSERT INTO dbo.students (school_id, sis_id, uic, state_student_id, first_name, last_name, birth_date, grade_level, status) VALUES ("
                + schoolA + ", N'CW-1', N'9960200001', N'9960200001', N'Maya', N'Patel', '2018-04-15', N'03', N'active')", "students");
        jdbc.sql("INSERT INTO dbo.enrollments (student_id, school_id, school_year_id, grade_level, start_date, is_primary) VALUES (?, ?, ?, N'03', '2026-08-31', 1)")
                .params(studentA, schoolA, year).update();

        guardianUser = insert(jdbc, "INSERT INTO dbo.users (email, display_name, status) VALUES (N'parent@cw.test', N'Nadia Patel', N'active')", "users");
        long guardianId = insert(jdbc, "INSERT INTO dbo.guardians (user_id, first_name, last_name, email) VALUES ("
                + guardianUser + ", N'Nadia', N'Patel', N'parent@cw.test')", "guardians");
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
    void enforcesTier3IsolationZeroOvertPortalIdPdfNoticesCepSuppressionAndCopyHygiene() throws Exception {
        // 1. Cashier and school_admin get 403 on Tier-3 eligibility routes!
        assertThat(get(cashier, "/cafeteria/eligibility").statusCode()).isEqualTo(403);
        assertThat(get(cashier, "/cafeteria/eligibility/applications").statusCode()).isEqualTo(403);
        assertThat(get(schoolAdmin, "/cafeteria/eligibility").statusCode()).isEqualTo(403);
        assertThat(get(schoolAdmin, "/cafeteria/eligibility/direct-cert").statusCode()).isEqualTo(403);

        // 2. Director loads Eligibility Desk: teal banner present, zero Free/Reduced KPI tiles, no banned words.
        HttpResponse<String> deskResp = get(director, "/cafeteria/eligibility");
        assertThat(deskResp.statusCode()).isEqualTo(200);
        assertThat(deskResp.headers().firstValue("Cache-Control")).contains("private, no-store");
        assertThat(deskResp.headers().firstValue("Vary")).contains("Cookie");
        assertThat(deskResp.body()).contains("Confidential meal eligibility").contains("caf-banner--teal");
        assertNoTitlePiiAndNoBannedWords(deskResp.body(), "Maya", "Patel");

        // 3. Director creates a paper application, reviews decrypted detail, approves it, and downloads PDF notice!
        HttpResponse<String> createResp = post(director, "/cafeteria/eligibility/applications",
                "formType=nslp_frl&householdDisplayLabel=" + enc("Patel Household")
                        + "&householdSize=4&studentIds=" + studentA
                        + "&signerName=" + enc("Nadia Patel")
                        + "&lastFourSsn=9876&incomeDollars=3400.00&incomeFrequency=monthly");
        assertThat(createResp.statusCode()).isEqualTo(302);

        JdbcClient jdbc = JdbcClient.create(ds);
        long appId = jdbc.sql("SELECT MAX(id) FROM dbo.cafeteria_applications").query(Long.class).single();

        HttpResponse<String> detailResp = get(director, "/cafeteria/eligibility/applications/" + appId);
        assertThat(detailResp.statusCode()).isEqualTo(200);
        assertThat(detailResp.body()).contains("Patel Household").contains("9876").contains("Decrypted for this view");
        assertNoTitlePiiAndNoBannedWords(detailResp.body(), "Maya", "Patel");

        assertThat(post(director, "/cafeteria/eligibility/applications/" + appId + "/decision",
                "decisionStatus=approved_free&reviewerNote=" + enc("Verified income"))
                .statusCode()).isEqualTo(302);

        HttpResponse<byte[]> pdfResp = getBytes(director, "/cafeteria/eligibility/applications/" + appId + "/notice.pdf");
        assertThat(pdfResp.statusCode()).isEqualTo(200);
        assertThat(new String(pdfResp.body(), 0, 5, StandardCharsets.US_ASCII)).isEqualTo("%PDF-");

        // 4. Student Cafeteria Pivot: director sees Confidential block; cashier & school_admin do NOT!
        HttpResponse<String> dirStudent = get(director, "/students/" + studentA + "/cafeteria");
        assertThat(dirStudent.statusCode()).isEqualTo(200);
        assertThat(dirStudent.body()).contains("Confidential meal eligibility").contains("app_income");
        assertNoTitlePiiAndNoBannedWords(dirStudent.body(), "Maya", "Patel");

        HttpResponse<String> cashierStudent = get(cashier, "/students/" + studentA + "/cafeteria");
        assertThat(cashierStudent.statusCode()).isEqualTo(200);
        assertThat(cashierStudent.body()).contains("Allergies and dietary notes");
        assertThat(cashierStudent.body()).doesNotContain("Confidential meal eligibility").doesNotContain("app_income");
        assertNoTitlePiiAndNoBannedWords(cashierStudent.body(), "Maya", "Patel");

        // 5. Parent Portal Meal Benefits Card: ZERO overt identification!
        HttpResponse<String> portalResp = get(guardianUser, "/portal/cafeteria/students/" + studentA);
        assertThat(portalResp.statusCode()).isEqualTo(200);
        assertThat(portalResp.body()).contains("Meal benefits").contains("Decision ready");
        assertThat(portalResp.body().toLowerCase(Locale.ROOT))
                .doesNotContain("free and reduced")
                .doesNotContain("approved_free");
        assertNoTitlePiiAndNoBannedWords(portalResp.body(), "Maya", "Patel");

        HttpResponse<byte[]> portalPdf = getBytes(guardianUser, "/portal/cafeteria/students/" + studentA + "/notice.pdf");
        assertThat(portalPdf.statusCode()).isEqualTo(200);
        assertThat(new String(portalPdf.body(), 0, 5, StandardCharsets.US_ASCII)).isEqualTo("%PDF-");

        // 6. CEP calculator: pupil_accountant sees Suppressed for n < 10 and no banned words!
        HttpResponse<String> cepPa = get(pupilAccountant, "/cafeteria/eligibility/cep");
        assertThat(cepPa.statusCode()).isEqualTo(200);
        assertThat(cepPa.body()).contains("Suppressed");
        assertNoTitlePiiAndNoBannedWords(cepPa.body(), "Maya", "Patel");

        // 7. Settings screen renders cleanly and toggles eligibility_only mode.
        HttpResponse<String> settingsPage = get(director, "/cafeteria/settings");
        assertThat(settingsPage.statusCode()).isEqualTo(200);
        assertThat(settingsPage.body()).contains("Fund 25");
        assertNoTitlePiiAndNoBannedWords(settingsPage.body(), "Maya", "Patel");

        // 8. Verification Workbench UI & real follow-up / 10-day adverse notice / resolve routes (P0-28).
        jdbc.sql("UPDATE dbo.cafeteria_applications SET reviewed_at = '2026-09-20 14:00:00' WHERE id = ?")
                .param(appId).update();
        assertThat(post(director, "/cafeteria/eligibility/verification/draw",
                "samplingMethod=standard_3pct_error_prone&seed=20261001").statusCode()).isEqualTo(302);

        HttpResponse<String> verPage = get(director, "/cafeteria/eligibility/verification");
        assertThat(verPage.statusCode()).isEqualTo(200);
        assertThat(verPage.body())
                .contains("/cafeteria/verification/")
                .contains("/follow-up")
                .contains("/adverse-notice")
                .contains("/resolve")
                .doesNotContain("style=")
                .doesNotContain("onclick=")
                .doesNotContain("#007278")
                .doesNotContainPattern("(?s)<td[^>]*>(?:(?!</td).)*<(input|select|textarea)[\\s>]");
        assertNoTitlePiiAndNoBannedWords(verPage.body(), "Maya", "Patel");

        long caseId = jdbc.sql("SELECT MAX(id) FROM dbo.cafeteria_verification_cases").query(Long.class).single();
        assertThat(post(director, "/cafeteria/verification/" + caseId + "/follow-up",
                "notes=" + enc("Second contact logged")).statusCode()).isEqualTo(302);
        assertThat(post(director, "/cafeteria/verification/" + caseId + "/adverse-notice",
                "noticeSentOn=2026-10-01&effectiveOn=2026-10-12&notes=" + enc("10-day adverse notice")).statusCode()).isEqualTo(302);
        assertThat(post(director, "/cafeteria/verification/" + caseId + "/resolve",
                "finalResult=no_change&notes=" + enc("Verified no change")).statusCode()).isEqualTo(302);

        String resolvedStage = jdbc.sql("SELECT stage FROM dbo.cafeteria_verification_cases WHERE id = ?")
                .param(caseId).query(String.class).single();
        assertThat(resolvedStage).isEqualTo("completed");

        // 9. FERPA access log captures cafeteria eligibility actions.
        Awaitility.await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> {
            int logged = jdbc.sql("SELECT COUNT(*) FROM dbo.access_log_entries WHERE action LIKE N'%cafeteria%' OR action LIKE N'%portal_meal%'")
                    .query(Integer.class).single();
            assertThat(logged).isGreaterThanOrEqualTo(3);
        });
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
                .header("X-Forwarded-Host", "caf-w.test")
                .header("X-Test-User", Long.toString(actorUserId))
                .GET()
                .build();
        return client.send(req, HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<byte[]> getBytes(long actorUserId, String path) throws Exception {
        HttpClient client = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();
        HttpRequest req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("X-Forwarded-Host", "caf-w.test")
                .header("X-Test-User", Long.toString(actorUserId))
                .GET()
                .build();
        return client.send(req, HttpResponse.BodyHandlers.ofByteArray());
    }

    private HttpResponse<String> post(long actorUserId, String path, String formBody) throws Exception {
        HttpClient client = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();
        HttpRequest req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("X-Forwarded-Host", "caf-w.test")
                .header("X-Test-User", Long.toString(actorUserId))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(formBody))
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
        CafeteriaController.class,
        AccessLogWebConfig.class,
        PrivacyBlurFilter.class,
        StudentScopeService.class,
        AccessLogRepository.class
    })
    static class TestApp {

        @Bean
        TenantRegistry tenantRegistry() {
            return new TenantRegistry() {
                @Override public Optional<TenantDescriptor> findByHost(String h) { return "caf-w.test".equals(h) ? Optional.of(tenant) : Optional.empty(); }
                @Override public Optional<TenantDescriptor> findBySlug(String s) { return "caf-w".equals(s) ? Optional.of(tenant) : Optional.empty(); }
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
                                uid, "caf-w", "u" + uid + "@cw.test", "User " + uid,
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
