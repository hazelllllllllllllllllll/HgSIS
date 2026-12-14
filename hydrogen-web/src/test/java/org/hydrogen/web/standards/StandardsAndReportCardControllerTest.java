package org.hydrogen.web.standards;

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
import org.hydrogen.domain.enrollment.EnrollmentDomainConfig;
import org.hydrogen.domain.grading.gradebook.GradebookDomainConfig;
import org.hydrogen.domain.reportcards.ReportCardDomainConfig;
import org.hydrogen.domain.roles.StudentScopeService;
import org.hydrogen.domain.standards.StandardsDomainConfig;
import org.hydrogen.web.audit.AccessLogInterceptor;
import org.hydrogen.web.audit.AccessLogWebConfig;
import org.hydrogen.web.reportcards.ReportCardController;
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
 * Live SQL Server HTTP test for {@link StandardsController} and {@link ReportCardController}:
 * RBAC on catalog, gradebook, and publishing desk; Michigan K-5 pack import and CSV export;
 * report card snapshot publishing, Latin PDF vs. Arabic RTL print redirect, zero title PII,
 * zero banned words, and FERPA access logging.
 */
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@SpringBootTest(
        classes = StandardsAndReportCardControllerTest.TestApp.class,
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "spring.flyway.enabled=false",
            "spring.main.banner-mode=off",
            "gg.jte.use-precompiled-templates=true"
        })
class StandardsAndReportCardControllerTest {

    private static final List<String> BANNED_WORDS = List.of(
            "PowerSchool", "MISTAR", "Skyward", "Infinite Campus", "Synergy", "Aeries", "Metro", "SharePoint", "Office", "Windows");

    private static String dbName;
    private static HikariDataSource ds;
    private static TenantDescriptor tenant;
    private static long schoolA;
    private static long yearId;
    private static long periodId;
    private static long courseId;
    private static long sectionId;
    private static long districtAdmin;
    private static long schoolAdmin;
    private static long teacherA;
    private static long otherTeacher;
    private static long studentA;

    @Value("${local.server.port}")
    int port;

    @BeforeAll
    static void setUp() {
        dbName = SharedSqlServer.createDatabase("sbg_web");
        tenant = new TenantDescriptor(
                "sbg-w", "Maple Grove District", Set.of("sbg-w.test"),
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
        long district = insert(jdbc, "INSERT INTO dbo.districts (slug, name) VALUES (N'sbg-w', N'Maple Grove District')", "districts");
        schoolA = insert(jdbc, "INSERT INTO dbo.schools (district_id, name, state_school_code) VALUES ("
                + district + ", N'Cedar Elementary', N'04111')", "schools");
        yearId = insert(jdbc, "INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) "
                + "VALUES (N'2026-27', '2026-08-25', '2027-06-11', 1)", "school_years");
        long termId = insert(jdbc, "INSERT INTO dbo.terms (school_year_id, name, starts_on, ends_on) VALUES ("
                + yearId + ", N'Full Year', '2026-08-25', '2027-06-11')", "terms");
        periodId = insert(jdbc, "INSERT INTO dbo.grading_periods (school_id, school_year_id, term_id, code, name, starts_on, ends_on, status) "
                + "VALUES (" + schoolA + ", " + yearId + ", " + termId + ", N'T1', N'Trimester 1', '2026-08-25', '2026-11-20', N'open')", "grading_periods");

        districtAdmin = userWithRole(jdbc, "dadmin@sbg.test", "district_admin", null);
        schoolAdmin = userWithRole(jdbc, "sadmin@sbg.test", "school_admin", schoolA);
        teacherA = userWithRole(jdbc, "teacherA@sbg.test", "teacher", schoolA);
        otherTeacher = userWithRole(jdbc, "teacherB@sbg.test", "teacher", schoolA);

        courseId = insert(jdbc, "INSERT INTO dbo.courses (district_id, school_id, course_code, title, credits) VALUES ("
                + district + ", " + schoolA + ", N'ELA-3', N'Grade 3 ELA', 1.00)", "courses");
        sectionId = insert(jdbc, "INSERT INTO dbo.sections (school_year_id, term_id, school_id, course_id, section_number) VALUES ("
                + yearId + ", " + termId + ", " + schoolA + ", " + courseId + ", N'01')", "sections");
        jdbc.sql("INSERT INTO dbo.section_teachers (section_id, user_id, teacher_role, active) VALUES (?, ?, N'primary', 1)")
                .params(sectionId, teacherA).update();

        studentA = insert(jdbc, "INSERT INTO dbo.students (school_id, sis_id, uic, state_student_id, first_name, last_name, birth_date, grade_level, status) VALUES ("
                + schoolA + ", N'SBG-1', N'9960100001', N'9960100001', N'Elena', N'Morales', '2017-05-12', N'3', N'active')", "students");
        jdbc.sql("INSERT INTO dbo.enrollments (student_id, school_id, school_year_id, grade_level, start_date, is_primary) VALUES (?, ?, ?, N'3', '2026-08-25', 1)")
                .params(studentA, schoolA, yearId).update();
        jdbc.sql("INSERT INTO dbo.student_schedules (student_id, section_id, start_date, status) VALUES (?, ?, '2026-08-25', N'active')")
                .params(studentA, sectionId).update();
    }

    @AfterAll
    static void tearDown() {
        if (ds != null) {
            ds.close();
        }
        SharedSqlServer.dropDatabaseQuietly(dbName);
    }

    @Test
    void enforcesCatalogGradebookAndReportCardWorkflowPrivacyAndAudit() throws Exception {
        JdbcClient jdbc = JdbcClient.create(ds);

        // Teacher cannot open district standards catalog; district_admin can.
        assertThat(get(teacherA, "/district/standards").statusCode()).isEqualTo(403);
        HttpResponse<String> catalogPage = get(districtAdmin, "/district/standards");
        assertThat(catalogPage.statusCode()).isEqualTo(200);
        assertThat(catalogPage.headers().firstValue("Cache-Control")).contains("private, no-store");
        assertNoTitlePiiAndNoBannedWords(catalogPage.body(), "Elena", "Morales");

        // Import Michigan K-5 starter pack & verify CSV export.
        assertThat(post(districtAdmin, "/district/standards/import-pack", "schoolYearId=" + yearId).statusCode())
                .isEqualTo(302);
        HttpResponse<String> csvResp = get(districtAdmin, "/district/standards/export.csv");
        assertThat(csvResp.statusCode()).isEqualTo(200);
        assertThat(csvResp.body()).contains("grade_level,domain_code,domain_name_en,standard_code");

        // Map Grade 3 ELA course to a Grade 3 domain.
        long g3DomainId = jdbc.sql("""
                        SELECT TOP 1 d.id
                        FROM dbo.standards_domains d
                        JOIN dbo.standards_frameworks f ON f.id = d.framework_id
                        WHERE f.grade_level = N'3'
                        ORDER BY d.sort_order
                        """).query(Long.class).single();
        assertThat(post(districtAdmin, "/district/standards/mappings",
                "courseId=" + courseId + "&domainId=" + g3DomainId + "&gradeLevel=3").statusCode())
                .isEqualTo(302);

        // Assigned teacher opens K-5 standards gradebook, saves & posts a mark; unassigned teacher gets 403.
        assertThat(get(otherTeacher, "/standards/sections/" + sectionId).statusCode()).isEqualTo(403);
        HttpResponse<String> gbPage = get(teacherA, "/standards/sections/" + sectionId);
        assertThat(gbPage.statusCode()).isEqualTo(200);
        assertThat(gbPage.headers().firstValue("Cache-Control")).contains("private, no-store");
        assertThat(gbPage.body()).contains("Morales").contains("SBG-1");
        assertNoTitlePiiAndNoBannedWords(gbPage.body(), "Elena", "Morales");

        long g3StandardId = jdbc.sql("SELECT TOP 1 id FROM dbo.reporting_standards WHERE domain_id = ? ORDER BY sort_order")
                .param(g3DomainId).query(Long.class).single();
        assertThat(post(teacherA, "/standards/sections/" + sectionId + "/marks",
                "periodId=" + periodId + "&domainId=" + g3DomainId + "&m_" + studentA + "_" + g3StandardId + "=3").statusCode())
                .isEqualTo(302);
        assertThat(post(teacherA, "/standards/sections/" + sectionId + "/post",
                "periodId=" + periodId + "&domainId=" + g3DomainId).statusCode())
                .isEqualTo(302);

        // Report Card desk: teacher gets 403; school_admin opens desk and publishes snapshots.
        assertThat(get(teacherA, "/report-cards").statusCode()).isEqualTo(403);
        HttpResponse<String> desk = get(schoolAdmin, "/report-cards?schoolId=" + schoolA + "&periodId=" + periodId);
        assertThat(desk.statusCode()).isEqualTo(200);
        assertNoTitlePiiAndNoBannedWords(desk.body(), "Elena", "Morales");

        assertThat(post(schoolAdmin, "/report-cards/publish",
                "schoolId=" + schoolA + "&periodId=" + periodId + "&runLabel=" + enc("Trimester 1 Run") + "&release=hold")
                .statusCode()).isEqualTo(302);

        long snapshotId = jdbc.sql("SELECT TOP 1 id FROM dbo.report_card_snapshots WHERE student_id = ? ORDER BY id DESC")
                .param(studentA).query(Long.class).single();

        // English PDF returns %PDF-; Arabic PDF redirects 303 to UTF-8 RTL print view.
        HttpResponse<byte[]> pdfEn = getBytes(schoolAdmin, "/report-cards/snapshots/" + snapshotId + "/pdf?lang=en");
        assertThat(pdfEn.statusCode()).isEqualTo(200);
        assertThat(pdfEn.headers().firstValue("Cache-Control")).contains("private, no-store");
        assertThat(new String(pdfEn.body(), 0, 5, StandardCharsets.US_ASCII)).isEqualTo("%PDF-");

        HttpResponse<String> pdfAr = get(schoolAdmin, "/report-cards/snapshots/" + snapshotId + "/pdf?lang=ar");
        assertThat(pdfAr.statusCode()).isEqualTo(303);
        assertThat(pdfAr.headers().firstValue("Location")).contains("/report-cards/snapshots/" + snapshotId + "/print?lang=ar");

        HttpResponse<String> printAr = get(schoolAdmin, "/report-cards/snapshots/" + snapshotId + "/print?lang=ar");
        assertThat(printAr.statusCode()).isEqualTo(200);
        assertThat(printAr.body()).contains("dir=\"rtl\"");
        assertNoTitlePiiAndNoBannedWords(printAr.body(), "Elena", "Morales");

        // FERPA access log captures standards and report card requests.
        Awaitility.await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> {
            int logged = jdbc.sql("SELECT COUNT(*) FROM dbo.access_log_entries WHERE action LIKE N'%standards%' OR action LIKE N'%report_card%'")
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
                .header("X-Forwarded-Host", "sbg-w.test")
                .header("X-Test-User", Long.toString(actorUserId))
                .GET()
                .build();
        return client.send(req, HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<byte[]> getBytes(long actorUserId, String path) throws Exception {
        HttpClient client = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();
        HttpRequest req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("X-Forwarded-Host", "sbg-w.test")
                .header("X-Test-User", Long.toString(actorUserId))
                .GET()
                .build();
        return client.send(req, HttpResponse.BodyHandlers.ofByteArray());
    }

    private HttpResponse<String> post(long actorUserId, String path, String formBody) throws Exception {
        HttpClient client = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();
        HttpRequest req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("X-Forwarded-Host", "sbg-w.test")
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
        GradebookDomainConfig.class,
        StandardsDomainConfig.class,
        ReportCardDomainConfig.class,
        StandardsController.class,
        ReportCardController.class,
        AccessLogWebConfig.class,
        PrivacyBlurFilter.class,
        StudentScopeService.class,
        AccessLogRepository.class
    })
    static class TestApp {

        @Bean
        TenantRegistry tenantRegistry() {
            return new TenantRegistry() {
                @Override public Optional<TenantDescriptor> findByHost(String h) { return "sbg-w.test".equals(h) ? Optional.of(tenant) : Optional.empty(); }
                @Override public Optional<TenantDescriptor> findBySlug(String s) { return "sbg-w".equals(s) ? Optional.of(tenant) : Optional.empty(); }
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
                                uid, "sbg-w", "u" + uid + "@sbg.test", "User " + uid,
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
