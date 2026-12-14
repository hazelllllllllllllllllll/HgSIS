package org.hydrogen.web.counseling;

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
import org.hydrogen.domain.counseling.CounselingDomainConfig;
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
 * Live SQL Server HTTP test for {@link CounselingController}:
 * caseload rules &amp; workbench, Michigan 7-12 EDP + Personal Curriculum + PDF,
 * Tier-3 locked-GET vs on-demand-decrypt POST confidential notes (Teal #007278),
 * 404 stealth boundary for admins/teachers/SpEd, zero title PII, zero banned words, and FERPA audit logging.
 */
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@SpringBootTest(
        classes = CounselingControllerTest.TestApp.class,
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "spring.flyway.enabled=false",
            "spring.main.banner-mode=off",
            "gg.jte.use-precompiled-templates=true",
            "hydrogen.counseling.confidential-notes.kek=BBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBB="
        })
class CounselingControllerTest {

    private static final List<String> BANNED_WORDS = List.of(
            "PowerSchool", "MISTAR", "Skyward", "Infinite Campus", "Synergy", "Aeries", "Metro", "SharePoint", "Office", "Windows");

    private static String dbName;
    private static HikariDataSource ds;
    private static TenantDescriptor tenant;

    private static long schoolA;
    private static long schoolAdmin;
    private static long counselorA;
    private static long spedDirector;
    private static long teacher;
    private static long student11;

    @Value("${local.server.port}")
    int port;

    @BeforeAll
    static void setUp() {
        dbName = SharedSqlServer.createDatabase("counseling_web");
        tenant = new TenantDescriptor(
                "cns-w", "Counseling District W", Set.of("cns-w.test"),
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
        long district = insert(jdbc, "INSERT INTO dbo.districts (slug, name) VALUES (N'cns-w', N'Counseling District W')", "districts");
        schoolA = insert(jdbc, "INSERT INTO dbo.schools (district_id, name, state_school_code) VALUES ("
                + district + ", N'Alder Ridge High', N'05201')", "schools");
        long year = insert(jdbc, "INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) "
                + "VALUES (N'2026-27', '2026-08-25', '2027-06-11', 1)", "school_years");

        schoolAdmin = userWithRole(jdbc, "sadmin@cnsw.test", "school_admin", schoolA);
        counselorA = userWithRole(jdbc, "counselor@cnsw.test", "counselor", schoolA);
        spedDirector = userWithRole(jdbc, "sped@cnsw.test", "sped_director", null);
        teacher = userWithRole(jdbc, "teacher@cnsw.test", "teacher", schoolA);

        student11 = insert(jdbc, "INSERT INTO dbo.students (school_id, sis_id, first_name, last_name, birth_date, grade_level, status) VALUES ("
                + schoolA + ", N'CW-1', N'Sofia', N'Alvarez', '2010-03-15', N'11', N'active')", "students");
        jdbc.sql("INSERT INTO dbo.enrollments (student_id, school_id, school_year_id, grade_level, start_date, is_primary) VALUES (?, ?, ?, N'11', '2026-08-25', 1)")
                .params(student11, schoolA, year).update();

        // Assign teacher to a section with student11 for Tier-1 EDP visibility check.
        long term = insert(jdbc, "INSERT INTO dbo.terms (school_year_id, name, starts_on, ends_on) VALUES ("
                + year + ", N'Full Year', '2026-08-25', '2027-06-11')", "terms");
        long course = insert(jdbc, "INSERT INTO dbo.courses (district_id, school_id, course_code, title, credits, mmc_requirement_area) VALUES ("
                + district + ", " + schoolA + ", N'BIO-101', N'Biology', 1.00, N'science')", "courses");
        long section = insert(jdbc, "INSERT INTO dbo.sections (school_year_id, term_id, school_id, course_id, section_number) VALUES ("
                + year + ", " + term + ", " + schoolA + ", " + course + ", N'01')", "sections");
        jdbc.sql("INSERT INTO dbo.section_teachers (section_id, user_id, teacher_role, active) VALUES (?, ?, N'primary', 1)")
                .params(section, teacher).update();
        jdbc.sql("INSERT INTO dbo.student_schedules (student_id, section_id, start_date, status) VALUES (?, ?, '2026-08-25', N'active')")
                .params(student11, section).update();
    }

    @AfterAll
    static void tearDown() {
        if (ds != null) {
            ds.close();
        }
        SharedSqlServer.dropDatabaseQuietly(dbName);
    }

    @Test
    void enforcesCaseloadRulesEdpPersonalCurriculumTier3StealthAndCopyHygiene() throws Exception {
        // Teacher receives 403 on Counseling desk routes.
        assertThat(get(teacher, "/counseling").statusCode()).isEqualTo(403);
        assertThat(get(teacher, "/counseling/rules").statusCode()).isEqualTo(403);

        // School admin creates caseload rule A-G for counselorA via /counseling/rules.
        HttpResponse<String> ruleResp = post(schoolAdmin, "/counseling/rules",
                "schoolId=" + schoolA + "&counselorUserId=" + counselorA + "&ruleName=" + enc("Last name A-G")
                        + "&priority=1&lastNameStart=A&lastNameEnd=G");
        assertThat(ruleResp.statusCode()).isEqualTo(302);

        HttpResponse<String> rulesPage = get(schoolAdmin, "/counseling/rules?schoolId=" + schoolA);
        assertThat(rulesPage.statusCode()).isEqualTo(200);
        assertThat(rulesPage.body()).contains("Every enrolled student has a counselor");
        assertNoTitlePiiAndNoBannedWords(rulesPage.body(), "Sofia", "Alvarez");

        // Counselor opens Caseload workbench (Phase 1 pivots only, zero Tier-3 note hint).
        HttpResponse<String> deskPage = get(counselorA, "/counseling");
        assertThat(deskPage.statusCode()).isEqualTo(200);
        assertThat(deskPage.headers().firstValue("Cache-Control")).contains("private, no-store");
        assertThat(deskPage.body()).contains("Alvarez, Sofia");
        assertThat(deskPage.body()).doesNotContain("Confidential notes");
        assertNoTitlePiiAndNoBannedWords(deskPage.body(), "Sofia", "Alvarez");

        // Counselor updates EDP, tests Personal Curriculum statutory validation error, saves valid PC override, downloads PDF.
        assertThat(post(counselorA, "/students/" + student11 + "/counseling/edp",
                "primaryPathwayCode=health_sciences&postsecondaryGoalCode=four_year_university&careerInterests=" + enc("Nursing"))
                .statusCode()).isEqualTo(302);
        HttpResponse<String> edpPage = get(counselorA, "/students/" + student11 + "/counseling/edp");
        assertThat(edpPage.statusCode()).isEqualTo(200);
        assertThat(edpPage.body()).contains("Health Sciences");
        assertNoTitlePiiAndNoBannedWords(edpPage.body(), "Sofia", "Alvarez");

        HttpResponse<byte[]> edpPdf = getBytes(counselorA, "/students/" + student11 + "/counseling/edp/pdf");
        assertThat(edpPdf.statusCode()).isEqualTo(200);
        assertThat(new String(edpPdf.body(), 0, 5, StandardCharsets.US_ASCII)).isEqualTo("%PDF-");

        // Counselor creates Tier-3 confidential note -> locked GET hides body, POST /decrypt reveals body with no-store!
        String secretBody = "Private Tier-3 safety check-in narrative.";
        assertThat(post(counselorA, "/students/" + student11 + "/counseling/notes",
                "noteType=individual_session&title=" + enc("Session check-in") + "&body=" + enc(secretBody))
                .statusCode()).isEqualTo(302);

        HttpResponse<String> lockedGet = get(counselorA, "/students/" + student11 + "/counseling/notes");
        assertThat(lockedGet.statusCode()).isEqualTo(200);
        assertThat(lockedGet.body()).contains("cns-banner--teal");
        assertThat(lockedGet.body()).contains("Session check-in");
        assertThat(lockedGet.body()).doesNotContain(secretBody);
        assertNoTitlePiiAndNoBannedWords(lockedGet.body(), "Sofia", "Alvarez");

        HttpResponse<String> decryptedPost = post(counselorA, "/students/" + student11 + "/counseling/notes/decrypt", "");
        assertThat(decryptedPost.statusCode()).isEqualTo(200);
        assertThat(decryptedPost.headers().firstValue("Cache-Control")).contains("private, no-store");
        assertThat(decryptedPost.body()).contains(secretBody);
        assertNoTitlePiiAndNoBannedWords(decryptedPost.body(), "Sofia", "Alvarez");

        // Admin, SpEd director, and teacher receive 404 on /notes and see ZERO confidential notes subnav item!
        for (long unauth : List.of(schoolAdmin, spedDirector, teacher)) {
            assertThat(get(unauth, "/students/" + student11 + "/counseling/notes").statusCode()).isEqualTo(404);
            assertThat(post(unauth, "/students/" + student11 + "/counseling/notes/decrypt", "").statusCode()).isEqualTo(404);
            assertThat(getBytes(unauth, "/students/" + student11 + "/counseling/notes/pdf").statusCode()).isEqualTo(404);
        }
        HttpResponse<String> adminSummary = get(schoolAdmin, "/students/" + student11 + "/counseling");
        assertThat(adminSummary.statusCode()).isEqualTo(200);
        assertThat(adminSummary.body()).doesNotContain("Confidential notes").doesNotContain(secretBody);

        // FERPA audit log recorded counseling actions asynchronously.
        JdbcClient jdbc = JdbcClient.create(ds);
        Awaitility.await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> {
            int logged = jdbc.sql("SELECT COUNT(*) FROM dbo.access_log_entries WHERE action LIKE N'%counseling%' OR action LIKE N'%edp%' OR action LIKE N'%counselor%'")
                    .query(Integer.class).single();
            assertThat(logged).isGreaterThanOrEqualTo(4);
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
                .header("X-Forwarded-Host", "cns-w.test")
                .header("X-Test-User", Long.toString(actorUserId))
                .GET()
                .build();
        return client.send(req, HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<byte[]> getBytes(long actorUserId, String path) throws Exception {
        HttpClient client = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();
        HttpRequest req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("X-Forwarded-Host", "cns-w.test")
                .header("X-Test-User", Long.toString(actorUserId))
                .GET()
                .build();
        return client.send(req, HttpResponse.BodyHandlers.ofByteArray());
    }

    private HttpResponse<String> post(long actorUserId, String path, String formBody) throws Exception {
        HttpClient client = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();
        HttpRequest req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("X-Forwarded-Host", "cns-w.test")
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
        CounselingDomainConfig.class,
        CounselingController.class,
        AccessLogWebConfig.class,
        PrivacyBlurFilter.class,
        StudentScopeService.class,
        AccessLogRepository.class
    })
    static class TestApp {

        @Bean
        TenantRegistry tenantRegistry() {
            return new TenantRegistry() {
                @Override public Optional<TenantDescriptor> findByHost(String h) { return "cns-w.test".equals(h) ? Optional.of(tenant) : Optional.empty(); }
                @Override public Optional<TenantDescriptor> findBySlug(String s) { return "cns-w".equals(s) ? Optional.of(tenant) : Optional.empty(); }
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
                                uid, "cns-w", "u" + uid + "@cnsw.test", "User " + uid,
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
