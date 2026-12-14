package org.hydrogen.web.schedulebuilder;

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
import org.hydrogen.domain.roles.StudentScopeService;
import org.hydrogen.domain.schedulebuilder.ScheduleBuilderDomainConfig;
import org.hydrogen.domain.scheduling.SchedulingDomainConfig;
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
 * End-to-end MVC + JTE + SQL Server tests for {@link ScheduleBuilderController}.
 */
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@SpringBootTest(
        classes = ScheduleBuilderControllerTest.TestApp.class,
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "spring.flyway.enabled=false",
            "spring.main.banner-mode=off",
            "gg.jte.use-precompiled-templates=true"
        })
class ScheduleBuilderControllerTest {

    private static final List<String> BANNED_WORDS = List.of(
            "PowerSchool", "MISTAR", "Skyward", "Infinite Campus", "Synergy", "Aeries",
            "Metro", "SharePoint", "Office", "Windows");

    private static String dbName;
    private static TenantDescriptor tenant;
    private static HikariDataSource ds;
    private static long schoolA;
    private static long registrarA;
    private static long counselorA;
    private static long teacherA;
    private static long courseAlg;
    private static long period1;
    private static long student1;

    @Value("${local.server.port}")
    int port;

    @BeforeAll
    static void setUp() {
        dbName = SharedSqlServer.createDatabase("schedbld_web");
        tenant = new TenantDescriptor(
                "sb-w", "Schedule Builder Web", Set.of("sb-w.test"),
                SharedSqlServer.jdbcUrl(dbName), null,
                SharedSqlServer.username(), SharedSqlServer.password(),
                null, null, TenantDescriptor.STATUS_ACTIVE);
        new HydrogenMigrator().migrateAllDistricts(List.of(tenant), 1);

        ds = new HikariDataSource();
        ds.setJdbcUrl(tenant.jdbcUrl());
        ds.setUsername(tenant.username());
        ds.setPassword(tenant.password());
        ds.setMaximumPoolSize(6);
        JdbcClient jdbc = JdbcClient.create(ds);

        long districtId = insert(jdbc, "INSERT INTO dbo.districts (slug, name) VALUES (N'sb-w', N'Schedule Builder Web')", "districts");
        long yearId = insert(jdbc, "INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) VALUES (N'2026-2027', '2026-08-25', '2027-06-15', 1)", "school_years");
        schoolA = insert(jdbc, "INSERT INTO dbo.schools (district_id, name) VALUES (" + districtId + ", N'Alder High')", "schools");

        registrarA = userWithRole(jdbc, "reg@sbw.test", "registrar", schoolA);
        counselorA = userWithRole(jdbc, "counselor@sbw.test", "counselor", schoolA);
        teacherA = userWithRole(jdbc, "teacher@sbw.test", "teacher", schoolA);

        long bellId = insert(jdbc, "INSERT INTO dbo.bell_schedules (school_id, school_year_id, name, is_default) VALUES (" + schoolA + ", " + yearId + ", N'Regular', 1)", "bell_schedules");
        period1 = insert(jdbc, "INSERT INTO dbo.bell_periods (bell_schedule_id, period_number, code, name, starts_at, ends_at, instructional_minutes, sort_order) VALUES (" + bellId + ", 1, N'P1', N'Period 1', '08:00', '08:55', 55, 1)", "bell_periods");
        courseAlg = insert(jdbc, "INSERT INTO dbo.courses (district_id, school_id, course_code, title) VALUES (" + districtId + ", " + schoolA + ", N'ALG1', N'Algebra I')", "courses");

        student1 = insert(jdbc, "INSERT INTO dbo.students (school_id, sis_id, first_name, last_name, grade_level) VALUES (" + schoolA + ", N'SBW-1', N'Maya', N'Solis', N'10')", "students");
        jdbc.sql("INSERT INTO dbo.enrollments (student_id, school_id, school_year_id, start_date, is_primary) VALUES (?, ?, ?, '2026-08-25', 1)")
                .params(student1, schoolA, yearId).update();
    }

    @AfterAll
    static void tearDown() {
        if (ds != null) {
            ds.close();
        }
        SharedSqlServer.dropDatabaseQuietly(dbName);
    }

    @Test
    void fullWorkflowEnforcesRbacAutoLoadsPublishesAndAudits() throws Exception {
        // Teacher denied; counselor can view read-only but cannot create scenario.
        assertThat(get(teacherA, "/scheduling/builder").statusCode()).isEqualTo(403);
        assertThat(get(counselorA, "/scheduling/builder").statusCode()).isEqualTo(200);
        assertThat(post(counselorA, "/scheduling/builder/scenarios", "schoolId=" + schoolA + "&name=Nope").statusCode()).isEqualTo(403);

        // Registrar adds course request, creates scenario, adds section, runs auto-loader, publishes!
        assertThat(post(registrarA, "/scheduling/builder/requests",
                "schoolId=" + schoolA + "&studentId=" + student1 + "&courseId=" + courseAlg + "&priority=primary").statusCode())
                .isEqualTo(302);

        HttpResponse<String> created = post(registrarA, "/scheduling/builder/scenarios",
                "schoolId=" + schoolA + "&name=" + encode("Fall 2026 Draft"));
        assertThat(created.statusCode()).isEqualTo(302);
        String scenPath = URI.create(created.headers().firstValue("Location").orElseThrow()).getPath();

        assertThat(post(registrarA, scenPath + "/sections",
                "courseId=" + courseAlg + "&sectionNumber=01&bellPeriodId=" + period1 + "&teacherUserId=" + teacherA + "&room=204&maxSeats=28").statusCode())
                .isEqualTo(302);
        assertThat(post(registrarA, scenPath + "/load", "").statusCode()).isEqualTo(302);
        assertThat(post(registrarA, scenPath + "/publish", "startDate=2026-09-01").statusCode()).isEqualTo(302);

        HttpResponse<String> show = get(registrarA, scenPath);
        assertThat(show.statusCode()).isEqualTo(200);
        assertThat(show.headers().firstValue("Cache-Control")).hasValue("private, no-store");
        assertThat(show.body()).contains("100.00%").contains("published").contains("ALG1");
        assertNoBannedWords(show.body());

        HttpResponse<String> reqPage = get(registrarA, "/scheduling/builder/requests");
        assertThat(reqPage.statusCode()).isEqualTo(200);
        assertThat(reqPage.body()).contains("data-pii-blur").contains("ALG1");
        assertNoBannedWords(reqPage.body());

        JdbcClient jdbc = JdbcClient.create(ds);
        Awaitility.await().atMost(Duration.ofSeconds(10)).until(() ->
                jdbc.sql("SELECT COUNT(*) FROM dbo.access_log_entries WHERE action = N'viewed_schedule_scenario' AND user_id = ?")
                        .param(registrarA).query(Integer.class).single() > 0);
    }

    private static void assertNoBannedWords(String html) {
        String lower = html.toLowerCase(Locale.ROOT);
        for (String w : BANNED_WORDS) {
            assertThat(lower).as("banned word: %s", w).doesNotContain(w.toLowerCase(Locale.ROOT));
        }
    }

    private HttpResponse<String> get(long userId, String path) throws Exception {
        HttpRequest req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("X-Forwarded-Host", "sb-w.test")
                .header("X-Test-User", Long.toString(userId))
                .GET().build();
        return HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build()
                .send(req, HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> post(long userId, String path, String body) throws Exception {
        HttpRequest req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("X-Forwarded-Host", "sb-w.test")
                .header("X-Test-User", Long.toString(userId))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(body)).build();
        return HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build()
                .send(req, HttpResponse.BodyHandlers.ofString());
    }

    private static String encode(String v) {
        return URLEncoder.encode(v, StandardCharsets.UTF_8);
    }

    private static long userWithRole(JdbcClient jdbc, String email, String roleKey, Long schoolId) {
        long uid = insert(jdbc, "INSERT INTO dbo.users (email, display_name) VALUES (N'" + email + "', N'" + email + "')", "users");
        jdbc.sql("INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id) SELECT ?, id, ? FROM dbo.roles WHERE role_key = ?")
                .params(uid, schoolId, roleKey).update();
        return uid;
    }

    private static long insert(JdbcClient jdbc, String sql, String table) {
        jdbc.sql(sql).update();
        return jdbc.sql("SELECT CAST(IDENT_CURRENT(?) AS BIGINT)").param("dbo." + table).query(Long.class).single();
    }

    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration(excludeName = {
        "org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration",
        "org.springframework.boot.security.autoconfigure.SecurityAutoConfiguration",
        "org.springframework.boot.security.autoconfigure.web.servlet.ServletWebSecurityAutoConfiguration"
    })
    @Import({
        ScheduleBuilderDomainConfig.class,
        SchedulingDomainConfig.class,
        EnrollmentDomainConfig.class,
        ScheduleBuilderController.class,
        AccessLogWebConfig.class,
        PrivacyBlurFilter.class,
        StudentScopeService.class,
        AccessLogRepository.class
    })
    static class TestApp {
        @Bean
        TenantRegistry tenantRegistry() {
            return new TenantRegistry() {
                @Override public Optional<TenantDescriptor> findByHost(String h) { return "sb-w.test".equals(h) ? Optional.of(tenant) : Optional.empty(); }
                @Override public Optional<TenantDescriptor> findBySlug(String s) { return "sb-w".equals(s) ? Optional.of(tenant) : Optional.empty(); }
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
        OncePerRequestFilter testUserFilter() {
            return new OncePerRequestFilter() {
                @Override
                protected void doFilterInternal(HttpServletRequest req, HttpServletResponse res, FilterChain chain)
                        throws ServletException, IOException {
                    String hdr = req.getHeader("X-Test-User");
                    if (hdr != null && !hdr.isBlank()) {
                        long uid = Long.parseLong(hdr);
                        req.setAttribute(AccessLogInterceptor.USER_ID_ATTRIBUTE, uid);
                        var ctx = SecurityContextHolder.createEmptyContext();
                        ctx.setAuthentication(new HydrogenAuthentication(new AuthUser(
                                uid, "sb-w", "u" + uid + "@sbw.test", "User " + uid, AuthMethod.EMAIL_OTP, true, Instant.now())));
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
