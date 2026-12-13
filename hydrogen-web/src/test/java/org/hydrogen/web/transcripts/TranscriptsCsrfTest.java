package org.hydrogen.web.transcripts;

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
import org.hydrogen.domain.enrollment.EnrollmentDomainConfig;
import org.hydrogen.domain.grading.transcript.TranscriptDomainConfig;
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
 * Full Spring Security + SQL Server-backed Spring Session CSRF enforcement tests for transcript POST endpoints
 * ({@code POST /transcripts/posting} and {@code POST /students/{id}/transcript/entries/{entryId}/amend}).
 */
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@SpringBootTest(
        classes = TranscriptsCsrfTest.TestApp.class,
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "spring.flyway.enabled=false",
            "spring.main.banner-mode=off",
            "hydrogen.auth.session.secure-cookie=false",
            "hydrogen.auth.otp.max-per-email=50",
            "hydrogen.auth.otp.max-per-ip=100",
            "spring.autoconfigure.exclude=org.springframework.boot.session.jdbc.autoconfigure.JdbcSessionAutoConfiguration"
        })
class TranscriptsCsrfTest {

    private static final String HOST = "district-tx-csrf.test";
    private static final String MASTER_KEY = Base64.getEncoder().encodeToString(
            "0123456789abcdef0123456789abcdef".getBytes(StandardCharsets.US_ASCII));
    static final Map<String, String> OTP_CODES = new ConcurrentHashMap<>();

    private static String db;
    private static String dbOps;
    private static TenantPoolManager testPools;

    private static long schoolId;
    private static long gradingPeriodId;
    private static long studentId;

    @Value("${local.server.port}")
    int port;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("hydrogen.auth.secret-key", () -> MASTER_KEY);
    }

    @BeforeAll
    static void migrateAndSeed() throws Exception {
        db = SharedSqlServer.createDatabase("tx_csrf");
        dbOps = SharedSqlServer.createDatabase("tx_csrf_ops");
        HydrogenMigrator migrator = new HydrogenMigrator();
        migrator.migrateAllDistricts(List.of(district()), 1);
        migrator.migrateOps(new DriverManagerDataSource(
                SharedSqlServer.jdbcUrl(dbOps), SharedSqlServer.username(), SharedSqlServer.password()));

        execute(db, """
                INSERT INTO dbo.districts (slug, name) VALUES (N'district-tx-csrf', N'CSRF Test District');
                INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current)
                    VALUES (N'2026-27', '2026-08-25', '2027-06-15', 1);
                INSERT INTO dbo.schools (district_id, name) VALUES (1, N'Canton High');
                INSERT INTO dbo.terms (school_year_id, school_id, name, code, starts_on, ends_on, is_current)
                    SELECT id, NULL, N'Semester 1', N'S1', '2026-08-25', '2027-01-22', 1 FROM dbo.school_years;
                INSERT INTO dbo.grading_periods (school_year_id, school_id, term_id, code, name, starts_on, ends_on)
                    SELECT y.id, s.id, t.id, N'S1', N'Semester 1', '2026-08-25', '2027-01-22'
                    FROM dbo.school_years y, dbo.schools s, dbo.terms t;
                INSERT INTO dbo.users (email, display_name) VALUES (N'registrar@tx-csrf.test', N'Riley Registrar');
                INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id)
                    SELECT u.id, r.id, s.id FROM dbo.users u, dbo.roles r, dbo.schools s
                    WHERE u.email = N'registrar@tx-csrf.test' AND r.role_key = N'registrar';
                INSERT INTO dbo.courses (district_id, school_id, course_code, title, credits, gpa_weight_tier, mmc_requirement_area, high_school_credit)
                    SELECT 1, id, N'ENG11', N'English 11', 0.50, N'standard', N'ela', 1 FROM dbo.schools;
                INSERT INTO dbo.sections (school_year_id, term_id, school_id, course_id, section_number, active)
                    SELECT y.id, t.id, s.id, c.id, N'01', 1
                    FROM dbo.school_years y, dbo.terms t, dbo.schools s, dbo.courses c;
                INSERT INTO dbo.students (school_id, sis_id, first_name, last_name, grade_level, status)
                    SELECT id, N'CS-1001', N'Jordan', N'Lake', N'11', N'active' FROM dbo.schools;
                INSERT INTO dbo.enrollments (student_id, school_id, school_year_id, grade_level, start_date, status, is_primary, enrollment_role, fte)
                    SELECT st.id, st.school_id, y.id, N'11', '2026-08-25', N'active', 1, N'home', 1.00
                    FROM dbo.students st, dbo.school_years y;
                INSERT INTO dbo.term_marks (student_id, section_id, grading_period_id, school_year_id, school_id,
                                            percentage, letter_grade, credits_attempted, credits_earned, status)
                    SELECT st.id, sec.id, gp.id, y.id, s.id, 84.000, N'B', 0.50, 0.00, N'approved'
                    FROM dbo.students st, dbo.sections sec, dbo.grading_periods gp, dbo.school_years y, dbo.schools s;
                """);
        schoolId = queryLong("SELECT id FROM dbo.schools");
        gradingPeriodId = queryLong("SELECT id FROM dbo.grading_periods");
        studentId = queryLong("SELECT id FROM dbo.students");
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
    void transcriptPostsRequireValidCsrfTokenAndSucceedWhenProvided() throws Exception {
        Browser registrar = new Browser("198.51.100.77");
        registrar.signInWithOtp("registrar@tx-csrf.test");

        HttpResponse<String> postingGet = registrar.get("/transcripts/posting?schoolId=" + schoolId);
        assertThat(postingGet.statusCode()).isEqualTo(200);
        String csrf = extractCsrf(postingGet.body());

        // 1. POST /transcripts/posting without CSRF is rejected with 403.
        HttpResponse<String> noCsrfPost = registrar.post("/transcripts/posting", Map.of(
                "action", "post",
                "schoolId", Long.toString(schoolId),
                "gradingPeriodId", Long.toString(gradingPeriodId)));
        assertThat(noCsrfPost.statusCode()).isEqualTo(403);

        // 2. POST /transcripts/posting WITH CSRF succeeds (303) and creates the transcript entry.
        HttpResponse<String> okPost = registrar.post("/transcripts/posting", Map.of(
                "_csrf", csrf,
                "action", "post",
                "schoolId", Long.toString(schoolId),
                "gradingPeriodId", Long.toString(gradingPeriodId)));
        assertThat(okPost.statusCode()).isEqualTo(303);

        long entryId = queryLong("SELECT id FROM dbo.transcript_entries WHERE student_id = " + studentId);
        String amendPath = "/students/" + studentId + "/transcript/entries/" + entryId + "/amend";

        // 3. POST amendment without CSRF is rejected with 403.
        HttpResponse<String> noCsrfAmend = registrar.post(amendPath, Map.of(
                "letterGrade", "A",
                "reason", "Missing CSRF token"));
        assertThat(noCsrfAmend.statusCode()).isEqualTo(403);

        // 4. POST amendment WITH CSRF succeeds (303) and flash notice rides the session cleanly.
        HttpResponse<String> tabGet = registrar.get("/students/" + studentId + "/transcript");
        assertThat(tabGet.statusCode()).isEqualTo(200);
        String tabCsrf = extractCsrf(tabGet.body());

        HttpResponse<String> okAmend = registrar.post(amendPath, Map.of(
                "_csrf", tabCsrf,
                "letterGrade", "A",
                "percentage", "95.000",
                "reason", "Verified grade correction"));
        assertThat(okAmend.statusCode()).isEqualTo(303);
        assertThat(okAmend.headers().firstValue("Location")).hasValue("/students/" + studentId + "/transcript");

        HttpResponse<String> afterRedirect = registrar.get("/students/" + studentId + "/transcript");
        assertThat(afterRedirect.statusCode()).isEqualTo(200);
        assertThat(afterRedirect.body()).contains("Amended ENG11").contains("Verified grade correction");
    }

    private final class Browser {
        private final HttpClient client = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();
        private final Map<String, String> cookies = new LinkedHashMap<>();
        private final String forwardedFor;

        Browser(String forwardedFor) {
            this.forwardedFor = forwardedFor;
        }

        void signInWithOtp(String email) throws Exception {
            HttpResponse<String> signIn = get("/sign-in");
            assertThat(signIn.statusCode()).isEqualTo(200);
            HttpResponse<String> requested = post("/sign-in/email", Map.of("_csrf", extractCsrf(signIn.body()), "email", email));
            assertThat(requested.statusCode()).isEqualTo(200);
            String code = OTP_CODES.get(email.toLowerCase());
            assertThat(code).as("OTP code delivered for " + email).isNotBlank();
            HttpResponse<String> verify = post("/sign-in/email/verify", Map.of(
                    "_csrf", extractCsrf(requested.body()), "email", email, "code", code));
            assertThat(verify.statusCode()).isEqualTo(302);
        }

        HttpResponse<String> get(String path) throws Exception {
            HttpRequest.Builder req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                    .header("X-Forwarded-Host", HOST)
                    .header("X-Forwarded-For", forwardedFor)
                    .header("Accept", "text/html");
            attachCookies(req);
            HttpResponse<String> resp = client.send(req.build(), HttpResponse.BodyHandlers.ofString());
            captureCookies(resp);
            return resp;
        }

        HttpResponse<String> post(String path, Map<String, String> form) throws Exception {
            StringBuilder body = new StringBuilder();
            for (Map.Entry<String, String> e : form.entrySet()) {
                if (!body.isEmpty()) {
                    body.append('&');
                }
                body.append(URLEncoder.encode(e.getKey(), StandardCharsets.UTF_8))
                        .append('=')
                        .append(URLEncoder.encode(e.getValue(), StandardCharsets.UTF_8));
            }
            HttpRequest.Builder req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                    .header("X-Forwarded-Host", HOST)
                    .header("X-Forwarded-For", forwardedFor)
                    .header("Accept", "text/html")
                    .header("Content-Type", "application/x-www-form-urlencoded")
                    .POST(HttpRequest.BodyPublishers.ofString(body.toString()));
            attachCookies(req);
            HttpResponse<String> resp = client.send(req.build(), HttpResponse.BodyHandlers.ofString());
            captureCookies(resp);
            return resp;
        }

        private void attachCookies(HttpRequest.Builder req) {
            if (cookies.isEmpty()) {
                return;
            }
            String header = String.join("; ", cookies.entrySet().stream()
                    .map(e -> e.getKey() + "=" + e.getValue()).toList());
            req.header("Cookie", header);
        }

        private void captureCookies(HttpResponse<?> resp) {
            for (String setCookie : resp.headers().allValues("Set-Cookie")) {
                String pair = setCookie.split(";", 2)[0];
                int eq = pair.indexOf('=');
                if (eq > 0) {
                    String name = pair.substring(0, eq).trim();
                    String val = pair.substring(eq + 1).trim();
                    if (val.isEmpty() || setCookie.contains("Max-Age=0")) {
                        cookies.remove(name);
                    } else {
                        cookies.put(name, val);
                    }
                }
            }
        }
    }

    private static String extractCsrf(String html) {
        Matcher m = Pattern.compile("name=\"_csrf\"\\s+value=\"([^\"]+)\"|value=\"([^\"]+)\"\\s+name=\"_csrf\"")
                .matcher(html);
        assertThat(m.find()).as("CSRF hidden input in HTML").isTrue();
        return m.group(1) != null ? m.group(1) : m.group(2);
    }

    private static long queryLong(String sql) throws SQLException {
        try (Connection c = DriverManager.getConnection(
                SharedSqlServer.jdbcUrl(db), SharedSqlServer.username(), SharedSqlServer.password());
             Statement st = c.createStatement();
             ResultSet rs = st.executeQuery(sql)) {
            assertThat(rs.next()).isTrue();
            return rs.getLong(1);
        }
    }

    private static void execute(String database, String sql) throws SQLException {
        try (Connection c = DriverManager.getConnection(
                SharedSqlServer.jdbcUrl(database), SharedSqlServer.username(), SharedSqlServer.password());
             Statement st = c.createStatement()) {
            st.execute(sql);
        }
    }

    private static TenantDescriptor district() {
        return new TenantDescriptor(
                "district-tx-csrf", "CSRF Test District", Set.of(HOST),
                SharedSqlServer.jdbcUrl(db), null,
                SharedSqlServer.username(), SharedSqlServer.password(),
                null, null, TenantDescriptor.STATUS_ACTIVE);
    }

    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration(excludeName = "org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration")
    @Import({
            HydrogenSecurityConfig.class,
            HydrogenSessionConfig.class,
            SignInController.class,
            EnrollmentDomainConfig.class,
            TranscriptDomainConfig.class,
            StudentScopeService.class,
            AccessLogWebConfig.class,
            AccessLogRepository.class,
            PrivacyBlurController.class,
            PrivacyBlurFilter.class,
            TranscriptWeb.class,
            StudentTranscriptsController.class
    })
    static class TestApp {

        @Bean(destroyMethod = "close")
        TenantPoolManager tenantPoolManager() {
            testPools = new TenantPoolManager(16, 4);
            return testPools;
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
        TenantRegistry tenantRegistry() {
            TenantDescriptor tenant = district();
            return new TenantRegistry() {
                @Override
                public Optional<TenantDescriptor> findByHost(String normalizedHost) {
                    return HOST.equals(normalizedHost) ? Optional.of(tenant) : Optional.empty();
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
        DistrictRoutingFilter districtRoutingFilter(TenantRegistry registry, TrustedProxyMatcher proxies) {
            return new DistrictRoutingFilter(registry, proxies);
        }

        @Bean
        OtpDelivery otpDelivery() {
            return (districtSlug, email, code) -> OTP_CODES.put(email.toLowerCase(), code);
        }
    }
}
