package org.hydrogen.web.reports;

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
import java.util.Locale;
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
import org.hydrogen.domain.reports.BlockReportService;
import org.hydrogen.domain.reports.ScheduledReportEmailService;
import org.hydrogen.domain.roles.RoleRepository;
import org.hydrogen.domain.roles.RoleService;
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
 * Full Spring MVC + Spring Security + JTE + FERPA access log test for {@link ReportsController}.
 */
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@SpringBootTest(
        classes = ReportsControllerWebTest.TestApp.class,
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "spring.flyway.enabled=false",
            "spring.main.banner-mode=off",
            "hydrogen.auth.session.secure-cookie=false",
            "hydrogen.auth.otp.max-per-email=50",
            "hydrogen.auth.otp.max-per-ip=100",
            "spring.autoconfigure.exclude=org.springframework.boot.session.jdbc.autoconfigure.JdbcSessionAutoConfiguration"
        })
class ReportsControllerWebTest {

    private static final String HOST = "reports-web.test";
    private static final String MASTER_KEY = Base64.getEncoder()
            .encodeToString("11223344556677889900aabbccddeeff".getBytes(StandardCharsets.US_ASCII));
    private static final List<String> BANNED_WORDS = List.of(
            "PowerSchool", "MISTAR", "Skyward", "Infinite Campus", "Synergy", "Aeries", "Metro", "SharePoint",
            "Office", "Windows");

    static final Map<String, String> OTP_CODES = new ConcurrentHashMap<>();

    private static String db;
    private static String dbOps;
    private static TenantPoolManager testPools;

    @Value("${local.server.port}")
    int port;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("hydrogen.auth.secret-key", () -> MASTER_KEY);
    }

    @BeforeAll
    static void migrateAndSeed() throws Exception {
        db = SharedSqlServer.createDatabase("m4_reports_web");
        dbOps = SharedSqlServer.createDatabase("m4_reports_web_ops");
        HydrogenMigrator migrator = new HydrogenMigrator();
        migrator.migrateAllDistricts(List.of(district()), 1);
        migrator.migrateOps(new DriverManagerDataSource(
                SharedSqlServer.jdbcUrl(dbOps), SharedSqlServer.username(), SharedSqlServer.password()));

        execute(db, """
                INSERT INTO dbo.districts (slug, name) VALUES (N'reports-web', N'Reports District');
                INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current)
                    VALUES (N'2026-27', '2026-08-25', '2027-06-12', 1);
                INSERT INTO dbo.schools (district_id, name) VALUES (1, N'North High'), (1, N'South High');
                INSERT INTO dbo.users (email, display_name) VALUES
                    (N'admin@repweb.test', N'Dana Admin'),
                    (N'reg.north@repweb.test', N'North Registrar'),
                    (N'teacher@repweb.test', N'Terry Teacher');
                INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id)
                    SELECT 1, id, NULL FROM dbo.roles WHERE role_key = N'district_admin';
                INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id)
                    SELECT 2, id, 1 FROM dbo.roles WHERE role_key = N'registrar';
                INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id)
                    SELECT 3, id, 1 FROM dbo.roles WHERE role_key = N'teacher';

                INSERT INTO dbo.students (school_id, sis_id, first_name, last_name, grade_level, status) VALUES
                    (1, N'RW-N1', N'Maya', N'North', N'10', N'active'),
                    (2, N'RW-S1', N'Owen', N'South', N'11', N'active');
                INSERT INTO dbo.enrollments (student_id, school_id, school_year_id, start_date, is_primary, enrollment_role, fte) VALUES
                    (1, 1, 1, '2026-09-01', 1, N'home', 1.00),
                    (2, 2, 1, '2026-09-01', 1, N'home', 1.00);
                """);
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
    void createsExecutesScopedBlockReportsRejectsPiiSchedulesAndAuditsStudentAccess() throws Exception {
        Browser admin = new Browser("198.51.100.31");
        admin.signInWithOtp("admin@repweb.test");

        Browser northRegistrar = new Browser("198.51.100.32");
        northRegistrar.signInWithOtp("reg.north@repweb.test");

        Browser teacher = new Browser("198.51.100.33");
        teacher.signInWithOtp("teacher@repweb.test");

        // Teacher without data.query gets 403 on /reports.
        assertThat(teacher.get("/reports").statusCode()).isEqualTo(403);

        HttpResponse<String> index = admin.get("/reports");
        assertThat(index.statusCode()).isEqualTo(200);
        assertNoBannedWords("GET /reports", index.body());
        String csrf = extractCsrf(index.body());

        // POST /reports without CSRF -> 403.
        assertThat(admin.post("/reports", Map.of("title", "No CSRF")).statusCode()).isEqualTo(403);

        // 1. Create a student-level table report (contains first_name, sis_id) shared district-wide.
        HttpResponse<String> createdRoster = admin.post(
                "/reports",
                Map.of(
                        "_csrf", csrf,
                        "title", "Student Roster",
                        "blockKind", "table",
                        "blockTitle", "Students",
                        "blockSql", "SELECT sis_id, first_name FROM reporting.students_v ORDER BY sis_id",
                        "sharedWithDistrict", "true"));
        assertThat(createdRoster.statusCode()).isEqualTo(303);
        String rosterPath = createdRoster.headers().firstValue("Location").orElseThrow().split("\\?")[0];

        // Admin sees both RW-N1 and RW-S1; North Registrar sees ONLY RW-N1!
        HttpResponse<String> adminRosterView = admin.get(rosterPath);
        assertThat(adminRosterView.statusCode()).isEqualTo(200);
        assertThat(adminRosterView.body()).contains("RW-N1").contains("RW-S1");
        assertNoBannedWords("GET " + rosterPath, adminRosterView.body());

        HttpResponse<String> northRosterView = northRegistrar.get(rosterPath);
        assertThat(northRosterView.statusCode()).isEqualTo(200);
        assertThat(northRosterView.body()).contains("RW-N1").doesNotContain("RW-S1");

        // Scheduling email delivery on the PII roster report MUST be rejected with 400 Bad Request!
        String showCsrf = extractCsrf(adminRosterView.body());
        HttpResponse<String> rejectedSchedule = admin.post(
                rosterPath + "/schedules",
                Map.of("_csrf", showCsrf, "cronExpr", "0 7 * * 1-5", "recipientRoles", "district_admin"));
        assertThat(rejectedSchedule.statusCode()).isEqualTo(400);
        assertThat(rejectedSchedule.body()).contains("student PII");
        assertThat(queryLong("SELECT COUNT(*) FROM dbo.report_schedules")).isZero();

        // 2. Create a count-only aggregate metric report -> schedule creation succeeds (303)!
        String csrf2 = extractCsrf(admin.get("/reports").body());
        HttpResponse<String> createdCounts = admin.post(
                "/reports",
                Map.of(
                        "_csrf", csrf2,
                        "title", "Headcount Summary",
                        "blockKind", "metric",
                        "blockTitle", "Total Enrolled",
                        "blockSql", "SELECT COUNT(*) AS student_count FROM reporting.students_v",
                        "sharedWithDistrict", "true"));
        assertThat(createdCounts.statusCode()).isEqualTo(303);
        String countPath = createdCounts.headers().firstValue("Location").orElseThrow().split("\\?")[0];

        String countShowCsrf = extractCsrf(admin.get(countPath).body());
        HttpResponse<String> acceptedSchedule = admin.post(
                countPath + "/schedules",
                Map.of("_csrf", countShowCsrf, "cronExpr", "0 7 * * 1-5", "recipientRoles", "district_admin"));
        assertThat(acceptedSchedule.statusCode()).isEqualTo(303);
        assertThat(queryLong("SELECT COUNT(*) FROM dbo.report_schedules WHERE count_only_verified = 1"))
                .isEqualTo(1L);

        // A schedule that would fire more than hourly, or a malformed recipient list, is a clean 400 with the form
        // shown again, never a 500.
        HttpResponse<String> tooOften = admin.post(
                countPath + "/schedules",
                Map.of("_csrf", countShowCsrf, "cronExpr", "* * * * *", "recipientRoles", "district_admin"));
        assertThat(tooOften.statusCode()).isEqualTo(400);
        assertThat(tooOften.body()).contains("at most once an hour");
        HttpResponse<String> badRoles = admin.post(
                countPath + "/schedules",
                Map.of("_csrf", countShowCsrf, "cronExpr", "0 7 * * 1-5", "recipientRolesJson", "{not json"));
        assertThat(badRoles.statusCode()).isEqualTo(400);
        assertThat(queryLong("SELECT COUNT(*) FROM dbo.report_schedules")).isEqualTo(1L);

        // Turning the schedule off: CSRF-protected, owner-only, and idempotent-refusing the second time.
        long scheduleId = queryLong("SELECT id FROM dbo.report_schedules WHERE active = 1");
        String offPath = countPath + "/schedules/" + scheduleId + "/deactivate";
        assertThat(admin.post(offPath, Map.of()).statusCode()).isEqualTo(403);
        assertThat(northRegistrar.post(offPath, Map.of("_csrf", extractCsrf(northRegistrar.get("/reports").body())))
                .statusCode()).isEqualTo(403);
        assertThat(queryLong("SELECT COUNT(*) FROM dbo.report_schedules WHERE active = 1")).isEqualTo(1L);
        HttpResponse<String> turnedOff = admin.post(offPath, Map.of("_csrf", extractCsrf(admin.get(countPath).body())));
        assertThat(turnedOff.statusCode()).isEqualTo(303);
        assertThat(queryLong("SELECT COUNT(*) FROM dbo.report_schedules WHERE active = 1")).isZero();
        assertThat(admin.post(offPath, Map.of("_csrf", extractCsrf(admin.get(countPath).body()))).statusCode())
                .isEqualTo(404);

        assertThat(queryLong("SELECT COUNT(*) FROM dbo.access_log_entries WHERE action LIKE N'reports.%'"))
                .isGreaterThanOrEqualTo(4L);
    }

    // ---- Test client & setup ----------------------------------------------------------------------------

    private static void assertNoBannedWords(String where, String html) {
        String lower = html.toLowerCase(Locale.ROOT);
        for (String banned : BANNED_WORDS) {
            assertThat(lower).as(where + " must not contain " + banned).doesNotContain(banned.toLowerCase(Locale.ROOT));
        }
    }

    private static String extractCsrf(String html) {
        Matcher m = Pattern.compile("name=\"_csrf\"[^>]*value=\"([^\"]+)\"").matcher(html);
        assertThat(m.find()).as("CSRF hidden input").isTrue();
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
            HttpResponse<String> requested =
                    post("/sign-in/email", Map.of("_csrf", extractCsrf(page.body()), "email", email));
            String code = OTP_CODES.get(email.toLowerCase(Locale.ROOT));
            HttpResponse<String> verified = post(
                    "/sign-in/email/verify",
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
        try (Connection c = DriverManager.getConnection(
                        SharedSqlServer.jdbcUrl(db), SharedSqlServer.username(), SharedSqlServer.password());
                Statement s = c.createStatement();
                ResultSet rs = s.executeQuery(sql)) {
            rs.next();
            return rs.getLong(1);
        }
    }

    private static void execute(String database, String sql) throws SQLException {
        try (Connection c = DriverManager.getConnection(
                        SharedSqlServer.jdbcUrl(database), SharedSqlServer.username(), SharedSqlServer.password());
                Statement s = c.createStatement()) {
            s.execute(sql);
        }
    }

    private static TenantDescriptor district() {
        return new TenantDescriptor(
                "reports-web",
                "Reports District",
                Set.of(HOST),
                SharedSqlServer.jdbcUrl(db),
                null,
                SharedSqlServer.username(),
                SharedSqlServer.password(),
                null,
                null,
                TenantDescriptor.STATUS_ACTIVE);
    }

    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration(excludeName = "org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration")
    @Import({
        HydrogenSecurityConfig.class,
        HydrogenSessionConfig.class,
        SignInController.class,
        RoleRepository.class,
        RoleService.class,
        BlockReportService.class,
        ScheduledReportEmailService.class,
        ReportsController.class,
        PrivacyBlurController.class,
        PrivacyBlurFilter.class,
        AccessLogWebConfig.class,
        AccessLogRepository.class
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
