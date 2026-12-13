package org.hydrogen.web.attendance;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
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
import org.hydrogen.domain.attendance.AttendanceDomainConfig;
import org.hydrogen.domain.audit.AccessLogRepository;
import org.hydrogen.domain.auth.OtpDelivery;
import org.hydrogen.domain.enrollment.EnrollmentDomainConfig;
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
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.mssqlserver.MSSQLServerContainer;

/**
 * Attendance POSTs with the real Spring Security chain and SQL Server-backed Spring Session: every POST under
 * {@code /attendance/**} without a CSRF token is refused, and the barcode notice that names a student reaches the
 * desk through the real (JSON-only) session store, never through the redirect URL.
 */
@SpringBootTest(
        classes = AttendanceCsrfTest.TestApp.class,
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "spring.flyway.enabled=false",
            "spring.main.banner-mode=off",
            "hydrogen.auth.session.secure-cookie=false",
            "hydrogen.auth.otp.max-per-email=50",
            "hydrogen.auth.otp.max-per-ip=100",
            "spring.autoconfigure.exclude=org.springframework.boot.session.jdbc.autoconfigure.JdbcSessionAutoConfiguration"
        })
class AttendanceCsrfTest {

    private static final String RUN = String.format("%08x", new SecureRandom().nextInt());
    private static final String DB = "att_csrf_" + RUN;
    private static final String DB_OPS = "att_csrf_ops_" + RUN;
    private static final String HOST = "district-c.test";
    private static final String DAY = "2026-09-15";
    private static final String MASTER_KEY = Base64.getEncoder().encodeToString(
            "0123456789abcdef0123456789abcdef".getBytes(StandardCharsets.US_ASCII));
    static final Map<String, String> OTP_CODES = new ConcurrentHashMap<>();

    /** Same definition as main's SharedSqlServer fixture: one reused warm container, never stopped here. */
    static final MSSQLServerContainer SQL_SERVER =
            new MSSQLServerContainer("mcr.microsoft.com/mssql/server:2022-latest").acceptLicense().withReuse(true);

    static {
        SQL_SERVER.start();
    }

    @Value("${local.server.port}")
    int port;

    private static long sectionId;
    private static long studentId;
    private static long schoolId;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("hydrogen.auth.secret-key", () -> MASTER_KEY);
    }

    @BeforeAll
    static void migrateAndSeed() throws Exception {
        for (String db : List.of(DB, DB_OPS)) {
            execute(null, "CREATE DATABASE [" + db + "]");
        }
        HydrogenMigrator migrator = new HydrogenMigrator();
        migrator.migrateAllDistricts(List.of(district()), 1);
        migrator.migrateOps(new DriverManagerDataSource(jdbcUrl(DB_OPS), SQL_SERVER.getUsername(), SQL_SERVER.getPassword()));
        execute(DB, """
                INSERT INTO dbo.districts (slug, name) VALUES (N'district-c', N'District C');
                INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) VALUES (N'2026-27', '2026-08-25', '2027-06-12', 1);
                INSERT INTO dbo.schools (district_id, name) VALUES (1, N'Canton High');
                INSERT INTO dbo.users (email, display_name) VALUES (N'clerk@c.test', N'Casey Clerk');
                INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id)
                    SELECT u.id, r.id, s.id FROM dbo.users u, dbo.roles r, dbo.schools s
                    WHERE u.email = N'clerk@c.test' AND r.role_key = N'attendance_clerk';
                INSERT INTO dbo.bell_schedules (school_id, school_year_id, name, is_default)
                    SELECT s.id, y.id, N'Regular', 1 FROM dbo.schools s, dbo.school_years y;
                INSERT INTO dbo.bell_periods (bell_schedule_id, period_number, code, name, starts_at, ends_at,
                                              instructional_minutes, is_attendance_period, sort_order)
                    SELECT id, 1, N'P1', N'Period 1', '08:00:00', '08:50:00', 50, 1, 10 FROM dbo.bell_schedules;
                INSERT INTO dbo.courses (district_id, school_id, course_code, title)
                    SELECT 1, id, N'ALG1', N'Algebra 1' FROM dbo.schools;
                INSERT INTO dbo.sections (school_year_id, school_id, course_id, section_number, bell_period_id, takes_attendance, active)
                    SELECT y.id, s.id, c.id, N'01', p.id, 1, 1
                    FROM dbo.school_years y, dbo.schools s, dbo.courses c, dbo.bell_periods p;
                INSERT INTO dbo.students (school_id, sis_id, first_name, last_name, grade_level, status)
                    SELECT id, N'C-1001', N'Maya', N'Rivera', N'10', N'active' FROM dbo.schools;
                INSERT INTO dbo.enrollments (student_id, school_id, school_year_id, grade_level, start_date, status, is_primary, enrollment_role, fte)
                    SELECT st.id, st.school_id, y.id, N'10', '2026-08-25', N'active', 1, N'home', 1.00
                    FROM dbo.students st, dbo.school_years y;
                INSERT INTO dbo.student_schedules (student_id, section_id, start_date, status)
                    SELECT st.id, s.id, '2026-08-25', N'active' FROM dbo.students st, dbo.sections s;
                """);
        sectionId = queryLong("SELECT id FROM dbo.sections");
        studentId = queryLong("SELECT id FROM dbo.students");
        schoolId = queryLong("SELECT id FROM dbo.schools");
    }

    @AfterAll
    static void dropDatabases() {
        for (String db : List.of(DB, DB_OPS)) {
            try {
                execute(null, "IF DB_ID(N'" + db + "') IS NOT NULL BEGIN ALTER DATABASE [" + db
                        + "] SET SINGLE_USER WITH ROLLBACK IMMEDIATE; DROP DATABASE [" + db + "]; END");
            } catch (SQLException e) {
                System.err.println("Could not drop test database " + db + ": " + e.getMessage());
            }
        }
    }

    @Test
    void everyAttendancePostWithoutACsrfTokenIsRefusedAndTheBarcodeNoticeRidesTheSession() throws Exception {
        Browser clerk = new Browser("198.51.100.70");
        clerk.signInWithOtp("clerk@c.test");
        HttpResponse<String> desk = clerk.get("/attendance/clerk?date=" + DAY);
        assertThat(desk.statusCode()).isEqualTo(200);
        String csrf = extractCsrf(desk.body());

        Map<String, Map<String, String>> posts = new LinkedHashMap<>();
        posts.put("/attendance/sections/" + sectionId, Map.of("date", DAY, "marks[" + studentId + "]", "A"));
        posts.put("/attendance/sections/" + sectionId + "/ids", Map.of("date", DAY, "show", "true"));
        posts.put("/attendance/clerk/mark", Map.of("studentId", Long.toString(studentId), "date", DAY, "attendanceCode", "E"));
        posts.put("/attendance/barcode", Map.of("sisId", "C-1001", "date", DAY, "scanTime", "08:05"));
        posts.put("/attendance/barcode/checkout", Map.of("sisId", "C-1001", "date", DAY, "scanTime", "08:30"));
        posts.put("/attendance/excuses", Map.of("studentId", Long.toString(studentId), "startDate", DAY));
        posts.put("/attendance/excuses/1/approve", Map.of());
        posts.put("/attendance/excuses/1/deny", Map.of());
        for (var post : posts.entrySet()) {
            assertThat(clerk.post(post.getKey(), post.getValue()).statusCode())
                    .as("POST %s without a CSRF token", post.getKey())
                    .isEqualTo(403);
        }
        Long marks = queryLong("SELECT COUNT(*) FROM dbo.attendance_records");
        assertThat(marks).isZero();

        // With the token the scan goes through; its notice names the student, so it is in the session, not the URL.
        Map<String, String> scan = new LinkedHashMap<>(posts.get("/attendance/barcode"));
        scan.put("_csrf", csrf);
        scan.put("schoolId", Long.toString(schoolId));
        HttpResponse<String> scanned = clerk.post("/attendance/barcode", scan);
        assertThat(scanned.statusCode()).isEqualTo(303);
        String location = scanned.headers().firstValue("Location").orElseThrow();
        assertThat(location).doesNotContain("notice").doesNotContain("Maya").doesNotContain("C-1001");
        assertThat(clerk.get(location).body()).contains("Barcode check-in: Maya Rivera (C-1001)");
    }

    // ---- helpers -----------------------------------------------------------------------------------

    private static String extractCsrf(String html) {
        Matcher m = Pattern.compile("name=\"_csrf\"[^>]*value=\"([^\"]+)\"").matcher(html);
        assertThat(m.find()).as("CSRF hidden input in HTML").isTrue();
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
            assertThat(page.statusCode()).isEqualTo(200);
            HttpResponse<String> requested = post("/sign-in/email", Map.of("_csrf", extractCsrf(page.body()), "email", email));
            assertThat(requested.statusCode()).isEqualTo(200);
            String code = OTP_CODES.get(email.toLowerCase());
            assertThat(code).as("OTP code delivered for " + email).isNotBlank();
            HttpResponse<String> verified = post("/sign-in/email/verify", Map.of(
                    "_csrf", extractCsrf(requested.body()), "email", email, "code", code));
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
        try (Connection c = DriverManager.getConnection(jdbcUrl(DB), SQL_SERVER.getUsername(), SQL_SERVER.getPassword());
                Statement s = c.createStatement();
                ResultSet rs = s.executeQuery(sql)) {
            rs.next();
            return rs.getLong(1);
        }
    }

    private static void execute(String database, String sql) throws SQLException {
        String url = database == null ? SQL_SERVER.getJdbcUrl() : jdbcUrl(database);
        try (Connection c = DriverManager.getConnection(url, SQL_SERVER.getUsername(), SQL_SERVER.getPassword());
                Statement s = c.createStatement()) {
            s.execute(sql);
        }
    }

    private static String jdbcUrl(String database) {
        return "jdbc:sqlserver://" + SQL_SERVER.getHost() + ":" + SQL_SERVER.getMappedPort(1433)
                + ";databaseName=" + database + ";encrypt=true;trustServerCertificate=true";
    }

    private static TenantDescriptor district() {
        return new TenantDescriptor("district-c", "District C", Set.of(HOST), jdbcUrl(DB), null,
                SQL_SERVER.getUsername(), SQL_SERVER.getPassword(), null, null, TenantDescriptor.STATUS_ACTIVE);
    }

    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration(excludeName = "org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration")
    @Import({
        HydrogenSecurityConfig.class, HydrogenSessionConfig.class, SignInController.class,
        StudentScopeService.class, EnrollmentDomainConfig.class, AttendanceDomainConfig.class,
        AttendanceWeb.class, TeacherAttendanceController.class, ClerkAttendanceController.class,
        StudentAttendanceController.class,
        PrivacyBlurController.class, PrivacyBlurFilter.class, AccessLogWebConfig.class, AccessLogRepository.class
    })
    static class TestApp {

        @Bean(destroyMethod = "close")
        TenantPoolManager tenantPoolManager() {
            return new TenantPoolManager(8, 4);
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
            DataSource ops = new DriverManagerDataSource(jdbcUrl(DB_OPS), SQL_SERVER.getUsername(), SQL_SERVER.getPassword());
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
