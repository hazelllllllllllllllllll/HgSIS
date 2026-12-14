package org.hydrogen.web.gradebook;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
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
import org.hydrogen.domain.audit.AccessLogRepository;
import org.hydrogen.domain.auth.OtpDelivery;
import org.hydrogen.domain.grading.gradebook.GradebookDomainConfig;
import org.hydrogen.domain.roles.StudentScopeService;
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
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * Gradebook POST CSRF verification with the real {@link HydrogenSecurityConfig} filter chain and SQL Server
 * Spring Session store: every POST under {@code /gradebook/sections/**} without a valid CSRF token is refused (403),
 * and valid form {@code _csrf} and JSON {@code X-CSRF-TOKEN} submissions succeed.
 */
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@SpringBootTest(
        classes = GradebookCsrfTest.TestApp.class,
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "spring.flyway.enabled=false",
            "spring.main.banner-mode=off",
            "hydrogen.auth.session.secure-cookie=false",
            "hydrogen.auth.otp.max-per-email=50",
            "hydrogen.auth.otp.max-per-ip=100",
            "spring.autoconfigure.exclude=org.springframework.boot.session.jdbc.autoconfigure.JdbcSessionAutoConfiguration"
        })
class GradebookCsrfTest {

    private static final String HOST = "gb-csrf.test";
    private static final String MASTER_KEY = Base64.getEncoder().encodeToString(
            "0123456789abcdef0123456789abcdef".getBytes(StandardCharsets.US_ASCII));
    static final Map<String, String> OTP_CODES = new ConcurrentHashMap<>();

    private static String db;
    private static String dbOps;
    private static TenantPoolManager testPools;

    private static long sectionId;
    private static long periodId;
    private static long studentId;
    private static long assignmentId;

    @Value("${local.server.port}")
    int port;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("hydrogen.auth.secret-key", () -> MASTER_KEY);
    }

    @BeforeAll
    static void migrateAndSeed() throws Exception {
        db = SharedSqlServer.createDatabase("gb_csrf");
        dbOps = SharedSqlServer.createDatabase("gb_csrf_ops");
        HydrogenMigrator migrator = new HydrogenMigrator();
        migrator.migrateAllDistricts(List.of(district()), 1);
        migrator.migrateOps(new DriverManagerDataSource(jdbcUrl(dbOps), SharedSqlServer.username(), SharedSqlServer.password()));

        execute(db, """
                INSERT INTO dbo.districts (slug, name) VALUES (N'gb-csrf', N'District CSRF');
                INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current)
                    VALUES (N'2026-27', '2026-08-25', '2027-06-12', 1);
                INSERT INTO dbo.schools (district_id, name) VALUES (1, N'Canton High');
                INSERT INTO dbo.terms (school_year_id, name, starts_on, ends_on, code, is_current)
                    SELECT id, N'Semester 1', '2026-09-01', '2027-01-20', N'S1', 1 FROM dbo.school_years;
                INSERT INTO dbo.grading_periods (school_year_id, term_id, code, name, starts_on, ends_on)
                    SELECT y.id, t.id, N'Q1', N'Quarter 1', '2026-09-01', '2026-11-06'
                    FROM dbo.school_years y, dbo.terms t;
                INSERT INTO dbo.users (email, display_name) VALUES (N'teacher@gbcsrf.test', N'Taylor Teacher');
                INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id)
                    SELECT u.id, r.id, s.id FROM dbo.users u, dbo.roles r, dbo.schools s
                    WHERE u.email = N'teacher@gbcsrf.test' AND r.role_key = N'teacher';
                INSERT INTO dbo.courses (district_id, school_id, course_code, title)
                    SELECT 1, id, N'ALG1', N'Algebra 1' FROM dbo.schools;
                INSERT INTO dbo.sections (school_year_id, term_id, school_id, course_id, section_number, active)
                    SELECT y.id, t.id, s.id, c.id, N'01', 1
                    FROM dbo.school_years y, dbo.terms t, dbo.schools s, dbo.courses c;
                INSERT INTO dbo.section_teachers (section_id, user_id, teacher_role, starts_on, active)
                    SELECT sec.id, u.id, N'primary', '2025-08-25', 1 FROM dbo.sections sec, dbo.users u;
                INSERT INTO dbo.students (school_id, sis_id, first_name, last_name, grade_level, status)
                    SELECT id, N'C-1001', N'Maya', N'Rivera', N'10', N'active' FROM dbo.schools;
                INSERT INTO dbo.enrollments (student_id, school_id, school_year_id, grade_level, start_date, status, is_primary, enrollment_role, fte)
                    SELECT st.id, st.school_id, y.id, N'10', '2026-08-25', N'active', 1, N'home', 1.00
                    FROM dbo.students st, dbo.school_years y;
                INSERT INTO dbo.student_schedules (student_id, section_id, start_date, status)
                    SELECT st.id, sec.id, '2026-08-25', N'active' FROM dbo.students st, dbo.sections sec;
                INSERT INTO dbo.assignments (section_id, grading_period_id, title, points_possible, active)
                    SELECT sec.id, gp.id, N'Quiz 1', 10.00, 1 FROM dbo.sections sec, dbo.grading_periods gp;
                """);
        sectionId = queryLong("SELECT id FROM dbo.sections");
        periodId = queryLong("SELECT id FROM dbo.grading_periods");
        studentId = queryLong("SELECT id FROM dbo.students");
        assignmentId = queryLong("SELECT id FROM dbo.assignments");
    }

    @AfterAll
    static void dropDatabases() {
        if (testPools != null) {
            testPools.close();
            testPools = null;
        }
        SharedSqlServer.dropDatabaseQuietly(db);
        SharedSqlServer.dropDatabaseQuietly(dbOps);
    }

    @Test
    void everyGradebookPostWithoutCsrfIsRefusedAndValidCsrfSucceeds() throws Exception {
        Browser teacher = new Browser("198.51.100.71");
        teacher.signInWithOtp("teacher@gbcsrf.test");

        HttpResponse<String> page = teacher.get("/gradebook/sections/" + sectionId);
        assertThat(page.statusCode()).isEqualTo(200);
        String csrf = extractCsrf(page.body());
        assertThat(csrf).isNotBlank();

        // Every POST without CSRF token must return 403 Forbidden
        Map<String, Map<String, String>> formPosts = new LinkedHashMap<>();
        formPosts.put("/gradebook/sections/" + sectionId + "/categories",
                Map.of("gradingPeriodId", Long.toString(periodId), "name", "Quizzes", "weightPercent", "40", "dropLowest", "0"));
        formPosts.put("/gradebook/sections/" + sectionId + "/assignments",
                Map.of("gradingPeriodId", Long.toString(periodId), "title", "Quiz 2", "pointsPossible", "15"));
        formPosts.put("/gradebook/sections/" + sectionId + "/scores",
                Map.of("gradingPeriodId", Long.toString(periodId),
                        "scores[" + studentId + "][" + assignmentId + "][value]", "9"));
        formPosts.put("/gradebook/sections/" + sectionId + "/sync-term-marks",
                Map.of("gradingPeriodId", Long.toString(periodId), "mode", "draft"));

        for (Map.Entry<String, Map<String, String>> entry : formPosts.entrySet()) {
            HttpResponse<String> noCsrf = teacher.postForm(entry.getKey(), entry.getValue());
            assertThat(noCsrf.statusCode()).as("POST %s without CSRF", entry.getKey()).isEqualTo(403);
        }

        // JSON POST without X-CSRF-TOKEN must also be refused 403
        String jsonBody = """
                {"gradingPeriodId": %d, "cells": [{"studentId": %d, "assignmentId": %d, "input": "9.5"}]}
                """.formatted(periodId, studentId, assignmentId);
        assertThat(teacher.postJson("/gradebook/sections/" + sectionId + "/scores", jsonBody, null).statusCode())
                .isEqualTo(403);

        // JSON POST WITH X-CSRF-TOKEN succeeds 200
        HttpResponse<String> jsonOk = teacher.postJson("/gradebook/sections/" + sectionId + "/scores", jsonBody, csrf);
        assertThat(jsonOk.statusCode()).isEqualTo(200);
        assertThat(jsonOk.body()).contains("\"ok\":true");

        // Form POST WITH _csrf succeeds 303
        Map<String, String> syncWithCsrf = new LinkedHashMap<>();
        syncWithCsrf.put("_csrf", csrf);
        syncWithCsrf.put("gradingPeriodId", Long.toString(periodId));
        syncWithCsrf.put("mode", "draft");
        HttpResponse<String> formOk = teacher.postForm("/gradebook/sections/" + sectionId + "/sync-term-marks", syncWithCsrf);
        assertThat(formOk.statusCode()).isEqualTo(303);
    }

    private static String extractCsrf(String html) {
        Matcher m = Pattern.compile("name=\"_csrf\"[^>]*value=\"([^\"]+)\"").matcher(html);
        assertThat(m.find()).as("_csrf hidden field in HTML").isTrue();
        return m.group(1);
    }

    private final class Browser {
        private final String clientIp;
        private final HttpClient http = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();
        private final Map<String, String> cookies = new LinkedHashMap<>();

        Browser(String clientIp) {
            this.clientIp = clientIp;
        }

        void signInWithOtp(String email) throws Exception {
            HttpResponse<String> signIn = get("/sign-in");
            assertThat(signIn.statusCode()).isEqualTo(200);
            String csrf = extractCsrf(signIn.body());

            HttpResponse<String> reqCode = postForm("/sign-in/email", Map.of("_csrf", csrf, "email", email));
            assertThat(reqCode.statusCode()).isEqualTo(200);
            String code = OTP_CODES.get(email.toLowerCase());
            assertThat(code).isNotBlank();

            HttpResponse<String> verify = postForm("/sign-in/email/verify",
                    Map.of("_csrf", extractCsrf(reqCode.body()), "email", email, "code", code));
            assertThat(verify.statusCode()).isEqualTo(302);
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

        HttpResponse<String> postForm(String path, Map<String, String> params) throws Exception {
            StringBuilder body = new StringBuilder();
            for (Map.Entry<String, String> e : params.entrySet()) {
                if (!body.isEmpty()) {
                    body.append('&');
                }
                body.append(URLEncoder.encode(e.getKey(), StandardCharsets.UTF_8))
                        .append('=')
                        .append(URLEncoder.encode(e.getValue(), StandardCharsets.UTF_8));
            }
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

        HttpResponse<String> postJson(String path, String json, String csrfToken) throws Exception {
            HttpRequest.Builder req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                    .header("X-Forwarded-Host", HOST)
                    .header("X-Forwarded-For", clientIp)
                    .header("Accept", "application/json")
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(json));
            if (csrfToken != null) {
                req.header("X-CSRF-TOKEN", csrfToken);
            }
            addCookies(req);
            HttpResponse<String> resp = http.send(req.build(), HttpResponse.BodyHandlers.ofString());
            storeCookies(resp);
            return resp;
        }

        private void addCookies(HttpRequest.Builder req) {
            if (!cookies.isEmpty()) {
                req.header("Cookie", String.join("; ", cookies.entrySet().stream()
                        .map(e -> e.getKey() + "=" + e.getValue()).toList()));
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
        try (Connection c = DriverManager.getConnection(jdbcUrl(db), SharedSqlServer.username(), SharedSqlServer.password());
                Statement s = c.createStatement();
                ResultSet rs = s.executeQuery(sql)) {
            rs.next();
            return rs.getLong(1);
        }
    }

    private static void execute(String database, String sql) throws SQLException {
        try (Connection c = DriverManager.getConnection(jdbcUrl(database), SharedSqlServer.username(), SharedSqlServer.password());
                Statement s = c.createStatement()) {
            s.execute(sql);
        }
    }

    private static String jdbcUrl(String database) {
        return SharedSqlServer.jdbcUrl(database);
    }

    private static TenantDescriptor district() {
        return new TenantDescriptor("gb-csrf", "District CSRF", Set.of(HOST), jdbcUrl(db), null,
                SharedSqlServer.username(), SharedSqlServer.password(), null, null, TenantDescriptor.STATUS_ACTIVE);
    }

    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration(excludeName = "org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration")
    @Import({
        HydrogenSecurityConfig.class, HydrogenSessionConfig.class, SignInController.class,
        StudentScopeService.class, GradebookDomainConfig.class,
        GradebookWeb.class, GradebookController.class,
        PrivacyBlurController.class, PrivacyBlurFilter.class, AccessLogWebConfig.class, AccessLogRepository.class
    })
    static class TestApp {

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
            DataSource ops = new DriverManagerDataSource(jdbcUrl(dbOps), SharedSqlServer.username(), SharedSqlServer.password());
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
            return (district, email, code) -> OTP_CODES.put(email.toLowerCase(), code);
        }
    }
}
