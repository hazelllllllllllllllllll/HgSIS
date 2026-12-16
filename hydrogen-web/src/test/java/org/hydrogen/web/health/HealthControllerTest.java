package org.hydrogen.web.health;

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
import org.hydrogen.domain.health.HealthDomainConfig;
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

/** Live SQL Server HTTP test for {@link SchoolHealthController}: 3-tier RBAC, MCIR CSV export, no-title PII &amp; FERPA audit. */
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@SpringBootTest(
        classes = HealthControllerTest.TestApp.class,
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "spring.flyway.enabled=false",
            "spring.main.banner-mode=off",
            "gg.jte.use-precompiled-templates=true",
            "hydrogen.health.clinical-notes.kek=AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA="
        })
class HealthControllerTest {

    private static final List<String> BANNED_WORDS = List.of(
            "PowerSchool", "MISTAR", "Skyward", "Infinite Campus", "Synergy", "Aeries", "Metro", "SharePoint", "Office", "Windows");

    private static String dbName;
    private static HikariDataSource ds;
    private static TenantDescriptor tenant;
    private static long schoolA;
    private static long nurse;
    private static long aide;
    private static long registrar;
    private static long teacher;
    private static long studentK;

    @Value("${local.server.port}")
    int port;

    @BeforeAll
    static void setUp() {
        dbName = SharedSqlServer.createDatabase("health_web");
        tenant = new TenantDescriptor(
                "hlth-w", "Health District W", Set.of("hlth-w.test"),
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
        long district = insert(jdbc, "INSERT INTO dbo.districts (slug, name) VALUES (N'hlth-w', N'Health District W')", "districts");
        schoolA = insert(jdbc, "INSERT INTO dbo.schools (district_id, name, state_school_code) VALUES ("
                + district + ", N'Cedar Elementary', N'04123')", "schools");
        long year = insert(jdbc, "INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) "
                + "VALUES (N'2026-27', '2026-08-25', '2027-06-11', 1)", "school_years");

        nurse = userWithRole(jdbc, "nurse@w.test", "school_nurse", null);
        aide = userWithRole(jdbc, "aide@w.test", "health_aide", schoolA);
        registrar = userWithRole(jdbc, "reg@w.test", "registrar", schoolA);
        teacher = userWithRole(jdbc, "teacher@w.test", "teacher", schoolA);

        studentK = insert(jdbc, "INSERT INTO dbo.students (school_id, sis_id, uic, state_student_id, first_name, last_name, birth_date, grade_level, status) VALUES ("
                + schoolA + ", N'HW-1', N'9940200001', N'9940200001', N'Maya', N'Solis', '2020-04-15', N'K', N'active')", "students");
        jdbc.sql("INSERT INTO dbo.enrollments (student_id, school_id, school_year_id, grade_level, start_date, is_primary) VALUES (?, ?, ?, N'K', '2026-08-25', 1)")
                .params(studentK, schoolA, year).update();

        // Assign teacher to a section with studentK so teacher can view Tier 1 on student chart.
        long term = insert(jdbc, "INSERT INTO dbo.terms (school_year_id, name, starts_on, ends_on) VALUES ("
                + year + ", N'Full Year', '2026-08-25', '2027-06-11')", "terms");
        long course = insert(jdbc, "INSERT INTO dbo.courses (district_id, school_id, course_code, title, credits) VALUES ("
                + district + ", " + schoolA + ", N'K-HR', N'Kindergarten Homeroom', 0.00)", "courses");
        long section = insert(jdbc, "INSERT INTO dbo.sections (school_year_id, term_id, school_id, course_id, section_number) VALUES ("
                + year + ", " + term + ", " + schoolA + ", " + course + ", N'01')", "sections");
        jdbc.sql("INSERT INTO dbo.section_teachers (section_id, user_id, teacher_role, active) VALUES (?, ?, N'primary', 1)")
                .params(section, teacher).update();
        jdbc.sql("INSERT INTO dbo.student_schedules (student_id, section_id, start_date, status) VALUES (?, ?, '2026-08-25', N'active')")
                .params(studentK, section).update();
    }

    @AfterAll
    static void tearDown() {
        if (ds != null) {
            ds.close();
        }
        SharedSqlServer.dropDatabaseQuietly(dbName);
    }

    @Test
    void enforcesThreeTierRbacMcirCsvExportNoTitlePiiNoBannedWordsAndFerpaAudit() throws Exception {
        // Teacher receives 403 on Health desk routes.
        assertThat(get(teacher, "/health").statusCode()).isEqualTo(403);
        assertThat(get(teacher, "/health/mcir").statusCode()).isEqualTo(403);
        assertThat(get(teacher, "/health/screenings").statusCode()).isEqualTo(403);

        // Nurse creates Tier-1 alert + Tier-3 encrypted clinical note.
        HttpResponse<String> alertResp = post(nurse, "/students/" + studentK + "/health/alerts",
                "alertCategory=severe_allergy&severity=life_threatening&chipLabel=" + enc("Severe Allergy · EpiPen")
                        + "&actionSummary=" + enc("Use EpiPen and call 911.") + "&appliesToHostSchools=true");
        assertThat(alertResp.statusCode()).isEqualTo(302);

        HttpResponse<String> noteResp = post(nurse, "/students/" + studentK + "/health/clinical-notes",
                "noteType=nurse_assessment&title=" + enc("Initial Assessment")
                        + "&body=" + enc("Private clinical narrative only for the school nurse."));
        assertThat(noteResp.statusCode()).isEqualTo(302);

        // Health aide and registrar get 403 trying to post Tier-3 clinical notes.
        assertThat(post(aide, "/students/" + studentK + "/health/clinical-notes",
                "noteType=nurse_assessment&title=Nope&body=Blocked").statusCode()).isEqualTo(403);
        assertThat(post(registrar, "/students/" + studentK + "/health/clinical-notes",
                "noteType=nurse_assessment&title=Nope&body=Blocked").statusCode()).isEqualTo(403);

        // Nurse views full student health chart (Tier 1 + Tier 2A + Tier 3).
        HttpResponse<String> nurseChart = get(nurse, "/students/" + studentK + "/health");
        assertThat(nurseChart.statusCode()).isEqualTo(200);
        assertThat(nurseChart.headers().firstValue("Cache-Control")).contains("private, no-store");
        assertThat(nurseChart.body()).contains("Severe Allergy · EpiPen");
        assertThat(nurseChart.body()).contains("data-pii-blur=\"true\"");
        assertThat(nurseChart.body()).contains("name=\"physicianName\"");
        assertThat(nurseChart.body()).contains("name=\"physicianLicense\"");
        assertThat(nurseChart.body()).contains("name=\"lhdCertificateNumber\"");
        assertThat(nurseChart.body()).contains("name=\"cohortMilestone\"");
        assertThat(nurseChart.body()).contains("Private clinical narrative only for the school nurse.");
        assertNoTitlePiiAndNoBannedWords(nurseChart.body(), "Maya", "Solis");

        // Record certified waiver with lhdCertificateNumber and cohortMilestone via HTTP POST.
        HttpResponse<String> waiverResp = post(nurse, "/students/" + studentK + "/health/waivers",
                "waiverType=nonmedical_religious&cohortMilestone=kindergarten&exemptedGroups=ALL"
                        + "&effectiveOn=2026-08-25&lhdCertified=true&lhdJurisdictionCode=MI-82"
                        + "&lhdCertifiedOn=2026-08-20&lhdCertificateNumber=MCIR-W-2026-00777");
        assertThat(waiverResp.statusCode()).isEqualTo(302);
        String savedCert = JdbcClient.create(ds)
                .sql("SELECT TOP (1) lhd_certificate_number FROM dbo.health_immunization_waivers WHERE student_id = ? ORDER BY id DESC")
                .param(studentK).query(String.class).single();
        assertThat(savedCert).isEqualTo("MCIR-W-2026-00777");

        // Health aide sees Tier 1 & Tier 2A, NEVER Tier 3!
        HttpResponse<String> aideChart = get(aide, "/students/" + studentK + "/health");
        assertThat(aideChart.statusCode()).isEqualTo(200);
        assertThat(aideChart.body()).contains("Severe Allergy · EpiPen");
        assertThat(aideChart.body()).contains("MCIR immunization compliance");
        assertThat(aideChart.body()).doesNotContain("Private clinical narrative only for the school nurse.");
        assertNoTitlePiiAndNoBannedWords(aideChart.body(), "Maya", "Solis");

        // Teacher sees Tier 1 ONLY (zero Tier 2A MCIR or Tier 3 clinical notes!).
        HttpResponse<String> teacherChart = get(teacher, "/students/" + studentK + "/health");
        assertThat(teacherChart.statusCode()).isEqualTo(200);
        assertThat(teacherChart.body()).contains("Severe Allergy · EpiPen");
        assertThat(teacherChart.body()).doesNotContain("MCIR immunization compliance");
        assertThat(teacherChart.body()).doesNotContain("Private clinical narrative only for the school nurse.");

        // MCIR dashboard + screenings console render cleanly with zero banned words.
        HttpResponse<String> mcirPage = get(registrar, "/health/mcir");
        assertThat(mcirPage.statusCode()).isEqualTo(200);
        assertThat(mcirPage.body()).contains("School Health &amp; Clinic");
        assertNoTitlePiiAndNoBannedWords(mcirPage.body(), "Maya", "Solis");

        HttpResponse<String> scrPage = get(registrar, "/health/screenings");
        assertThat(scrPage.statusCode()).isEqualTo(200);
        assertNoTitlePiiAndNoBannedWords(scrPage.body(), "Maya", "Solis");

        // Export strict 4-column headerless MCIR CSV.
        HttpResponse<String> exportCsv = get(registrar, "/health/mcir/export?format=mi_mcir_csv");
        assertThat(exportCsv.statusCode()).isEqualTo(200);
        assertThat(exportCsv.headers().firstValue("Cache-Control")).contains("private, no-store");
        assertThat(exportCsv.headers().firstValue("Content-Disposition").orElse("")).contains("mcir-roster.csv");
        assertThat(exportCsv.body()).contains("20200415,Solis,Maya,HW-1\r\n");

        // FERPA access log captured health actions asynchronously.
        JdbcClient jdbc = JdbcClient.create(ds);
        Awaitility.await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> {
            int logged = jdbc.sql("SELECT COUNT(*) FROM dbo.access_log_entries WHERE action LIKE N'%health%'")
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
                .header("X-Forwarded-Host", "hlth-w.test")
                .header("X-Test-User", Long.toString(actorUserId))
                .GET()
                .build();
        return client.send(req, HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> post(long actorUserId, String path, String formBody) throws Exception {
        HttpClient client = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();
        HttpRequest req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("X-Forwarded-Host", "hlth-w.test")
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
        HealthDomainConfig.class,
        SchoolHealthController.class,
        AccessLogWebConfig.class,
        PrivacyBlurFilter.class,
        StudentScopeService.class,
        AccessLogRepository.class
    })
    static class TestApp {

        @Bean
        TenantRegistry tenantRegistry() {
            return new TenantRegistry() {
                @Override public Optional<TenantDescriptor> findByHost(String h) { return "hlth-w.test".equals(h) ? Optional.of(tenant) : Optional.empty(); }
                @Override public Optional<TenantDescriptor> findBySlug(String s) { return "hlth-w".equals(s) ? Optional.of(tenant) : Optional.empty(); }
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
                                uid, "hlth-w", "u" + uid + "@w.test", "User " + uid,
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
