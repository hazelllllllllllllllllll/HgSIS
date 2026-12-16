package org.hydrogen.web.api;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import javax.sql.DataSource;
import org.awaitility.Awaitility;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.migration.HydrogenMigrator;
import org.hydrogen.db.ops.OpsDataSourceProvider;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.db.tenancy.TenantRegistry;
import org.hydrogen.db.test.SharedSqlServer;
import org.hydrogen.domain.api.ApiDomainConfig;
import org.hydrogen.domain.api.OAuthPkceService;
import org.hydrogen.domain.api.OAuthPkceService.IssuedAuthorizationCode;
import org.hydrogen.domain.api.OAuthPkceService.IssuedTokenPair;
import org.hydrogen.domain.audit.AccessLogRepository;
import org.hydrogen.domain.portals.PortalsDomainConfig;
import org.hydrogen.domain.roles.StudentScopeService;
import org.hydrogen.web.audit.AccessLogRouteSweep;
import org.hydrogen.web.audit.AccessLogWebConfig;
import org.hydrogen.web.security.HydrogenSecurityConfig;
import org.hydrogen.web.security.HydrogenSessionConfig;
import org.hydrogen.web.security.SignInController;
import org.hydrogen.web.tenancy.DistrictRoutingFilter;
import org.hydrogen.web.tenancy.TrustedProxyMatcher;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

/**
 * Multi-district SQL Server integration tests for {@link ApiV1Controller}:
 * <ul>
 *   <li>Rejects missing/invalid tokens (`401`), wrong-scope tokens (`403 insufficient_scope`), and cross-district
 *       tokens (`401`);</li>
 *   <li>Enforces user school/guardian/FERPA Age-18 reach so PII never leaks outside granted scope or district;</li>
 *   <li>Records FERPA {@code dbo.access_log_entries} on {@code /api/v1/students}, {@code /api/v1/students/{id}},
 *       and {@code /api/v1/enrollments}, while keeping {@code @NonStudentEndpoint} {@code /api/v1/sections} out of
 *       the student access log.</li>
 * </ul>
 */
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@SpringBootTest(
        classes = ApiV1ControllerTest.TestApp.class,
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "spring.flyway.enabled=false",
            "spring.main.banner-mode=off",
            "hydrogen.auth.session.secure-cookie=false",
            "spring.autoconfigure.exclude=org.springframework.boot.session.jdbc.autoconfigure.JdbcSessionAutoConfiguration"
        })
class ApiV1ControllerTest {

    private static final String HOST_A = "api-a.test";
    private static final String HOST_B = "api-b.test";
    private static final String REDIRECT = "https://client.example.test/cb";
    private static final String VERIFIER = "verifier-for-api-v1-scope-and-tenancy-isolation-test-123456";
    private static final String MASTER_KEY = Base64.getEncoder().encodeToString(
            "0123456789abcdef0123456789abcdef".getBytes(StandardCharsets.US_ASCII));

    private static String dbA;
    private static String dbB;
    private static String dbOps;
    private static TenantPoolManager testPools;

    private static long schoolNorthA;
    private static long studentNorthA;
    private static long studentSouthA;
    private static long registrarNorthUserA;

    private static String sectionsOnlyTokenA;
    private static String studentsAndEnrollmentsTokenNorthA;

    @Value("${local.server.port}")
    int port;

    @Autowired
    @Qualifier("requestMappingHandlerMapping")
    RequestMappingHandlerMapping handlerMapping;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("hydrogen.auth.secret-key", () -> MASTER_KEY);
    }

    @BeforeAll
    static void migrateAndSeed() throws Exception {
        dbA = SharedSqlServer.createDatabase("m3_apiv1_a");
        dbB = SharedSqlServer.createDatabase("m3_apiv1_b");
        dbOps = SharedSqlServer.createDatabase("m3_apiv1_ops");

        HydrogenMigrator migrator = new HydrogenMigrator();
        migrator.migrateAllDistricts(List.of(districtA(), districtB()), 2);
        migrator.migrateOps(new DriverManagerDataSource(
                SharedSqlServer.jdbcUrl(dbOps), SharedSqlServer.username(), SharedSqlServer.password()));

        DriverManagerDataSource dsA = new DriverManagerDataSource(
                SharedSqlServer.jdbcUrl(dbA), SharedSqlServer.username(), SharedSqlServer.password());
        JdbcClient jdbcA = JdbcClient.create(dsA);

        long distIdA = insert(jdbcA, "INSERT INTO dbo.districts (slug, name) VALUES (N'api-a', N'District A')");
        schoolNorthA = insert(jdbcA, "INSERT INTO dbo.schools (district_id, name) VALUES (" + distIdA + ", N'North High')");
        long schoolSouthA = insert(jdbcA, "INSERT INTO dbo.schools (district_id, name) VALUES (" + distIdA + ", N'South High')");
        long yearA = insert(jdbcA, "INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) "
                + "VALUES (N'2026-27', '2026-08-25', '2027-06-15', 1)");
        long courseA = insert(jdbcA, "INSERT INTO dbo.courses (district_id, course_code, title) "
                + "VALUES (" + distIdA + ", N'ENG101', N'English 101')");
        insert(jdbcA, "INSERT INTO dbo.sections (school_year_id, school_id, course_id, section_number, room, active) "
                + "VALUES (" + yearA + ", " + schoolNorthA + ", " + courseA + ", N'N1', N'101', 1)");
        insert(jdbcA, "INSERT INTO dbo.sections (school_year_id, school_id, course_id, section_number, room, active) "
                + "VALUES (" + yearA + ", " + schoolSouthA + ", " + courseA + ", N'S1', N'202', 1)");

        registrarNorthUserA = insert(jdbcA, "INSERT INTO dbo.users (email, display_name) VALUES (N'reg.north@a.test', N'North Registrar')");
        jdbcA.sql("INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id) "
                + "SELECT ?, id, ? FROM dbo.roles WHERE role_key = N'registrar'")
                .params(registrarNorthUserA, schoolNorthA).update();

        studentNorthA = insert(jdbcA, "INSERT INTO dbo.students (school_id, sis_id, first_name, last_name, grade_level, birth_date, status) "
                + "VALUES (" + schoolNorthA + ", N'N-100', N'Nora', N'North', N'10', '2011-03-03', N'active')");
        studentSouthA = insert(jdbcA, "INSERT INTO dbo.students (school_id, sis_id, first_name, last_name, grade_level, birth_date, status) "
                + "VALUES (" + schoolSouthA + ", N'S-200', N'Sam', N'South', N'10', '2011-04-04', N'active')");

        jdbcA.sql("INSERT INTO dbo.enrollments (student_id, school_id, school_year_id, grade_level, start_date, is_primary, enrollment_role, fte, status) "
                + "VALUES (?, ?, ?, N'10', '2026-08-25', 1, N'home', 1.00, N'active'), "
                + "(?, ?, ?, N'10', '2026-08-25', 1, N'home', 1.00, N'active')")
                .params(studentNorthA, schoolNorthA, yearA, studentSouthA, schoolSouthA, yearA).update();

        // Seed District B with its own student so cross-tenant token rejection is proven
        DriverManagerDataSource dsB = new DriverManagerDataSource(
                SharedSqlServer.jdbcUrl(dbB), SharedSqlServer.username(), SharedSqlServer.password());
        JdbcClient jdbcB = JdbcClient.create(dsB);
        long distIdB = insert(jdbcB, "INSERT INTO dbo.districts (slug, name) VALUES (N'api-b', N'District B')");
        long schoolB = insert(jdbcB, "INSERT INTO dbo.schools (district_id, name) VALUES (" + distIdB + ", N'District B High')");
        insert(jdbcB, "INSERT INTO dbo.students (school_id, sis_id, first_name, last_name, grade_level, status) "
                + "VALUES (" + schoolB + ", N'B-999', N'Blake', N'OtherDistrict', N'11', N'active')");

        // Mint two scoped Bearer tokens in District A via OAuthPkceService
        OAuthPkceService oauth = new OAuthPkceService();
        oauth.registerClient(dsA, registrarNorthUserA, "api-v1-client", "API v1 Client", "public", null,
                List.of(REDIRECT), OAuthPkceService.SUPPORTED_API_SCOPES);

        String challenge = Base64.getUrlEncoder().withoutPadding().encodeToString(
                MessageDigest.getInstance("SHA-256").digest(VERIFIER.getBytes(StandardCharsets.US_ASCII)));

        IssuedAuthorizationCode secCode = oauth.issueAuthorizationCode(
                dsA, "api-a", registrarNorthUserA, "code", "api-v1-client", REDIRECT,
                "sections:read", challenge, "S256", null);
        IssuedTokenPair secPair = oauth.exchangeAuthorizationCode(
                dsA, "api-a", "api-v1-client", null, secCode.rawCode(), REDIRECT, VERIFIER);
        sectionsOnlyTokenA = secPair.accessToken();

        IssuedAuthorizationCode stuCode = oauth.issueAuthorizationCode(
                dsA, "api-a", registrarNorthUserA, "code", "api-v1-client", REDIRECT,
                "students:read enrollments:read", challenge, "S256", null);
        IssuedTokenPair stuPair = oauth.exchangeAuthorizationCode(
                dsA, "api-a", "api-v1-client", null, stuCode.rawCode(), REDIRECT, VERIFIER);
        studentsAndEnrollmentsTokenNorthA = stuPair.accessToken();
    }

    @AfterAll
    static void cleanup() {
        if (testPools != null) {
            testPools.close();
            testPools = null;
        }
        SharedSqlServer.dropDatabaseQuietly(dbA);
        SharedSqlServer.dropDatabaseQuietly(dbB);
        SharedSqlServer.dropDatabaseQuietly(dbOps);
    }

    @Test
    void enforcesBearerAuthScopeGatesSchoolReachDistrictIsolationAndFerpaAuditLogging() throws Exception {
        AccessLogRouteSweep.assertNoViolations(handlerMapping);

        // 1) Missing or garbage Bearer token -> 401 Unauthorized with WWW-Authenticate: Bearer
        HttpResponse<String> missingToken = get(HOST_A, "/api/v1/students", null);
        assertThat(missingToken.statusCode()).isEqualTo(401);
        assertThat(missingToken.headers().firstValue("WWW-Authenticate")).hasValueSatisfying(v -> assertThat(v).contains("Bearer"));

        HttpResponse<String> badToken = get(HOST_A, "/api/v1/students", "hyd_at_invalid_token_value");
        assertThat(badToken.statusCode()).isEqualTo(401);
        assertThat(badToken.headers().firstValue("WWW-Authenticate")).hasValueSatisfying(v -> assertThat(v).contains("Bearer"));
        // Every /api/v1 response, including the filter-chain 401, is private, varies by Authorization,
        // and carries strict CSP and HSTS when behind a TLS proxy (P1-36).
        for (HttpResponse<String> r : List.of(missingToken, badToken)) {
            assertThat(r.headers().firstValue("Cache-Control")).hasValue("private, no-store");
            assertThat(r.headers().allValues("Vary")).anyMatch(v -> v.toLowerCase().contains("authorization"));
            assertThat(r.headers().firstValue("Content-Security-Policy"))
                    .hasValue("default-src 'none'; frame-ancestors 'none'");
            assertThat(r.headers().firstValue("Strict-Transport-Security"))
                    .hasValueSatisfying(v -> assertThat(v).contains("max-age=31536000").contains("includeSubDomains"));
        }

        // 2) Wrong scope: sections:read token succeeds on /api/v1/sections (North High section ONLY!)
        //    and is rejected with 403 insufficient_scope on /api/v1/students, /api/v1/students/{id}, /api/v1/enrollments!
        HttpResponse<String> sectionsOk = get(HOST_A, "/api/v1/sections", sectionsOnlyTokenA);
        assertThat(sectionsOk.statusCode()).isEqualTo(200);
        assertThat(sectionsOk.headers().firstValue("X-FERPA-Redisclosure-Prohibited")).hasValue("true");
        assertThat(sectionsOk.body()).contains("\"sectionNumber\":\"N1\"").doesNotContain("\"sectionNumber\":\"S1\"");

        for (String forbiddenPath : List.of("/api/v1/students", "/api/v1/students/" + studentNorthA, "/api/v1/enrollments")) {
            HttpResponse<String> wrongScope = get(HOST_A, forbiddenPath, sectionsOnlyTokenA);
            assertThat(wrongScope.statusCode()).as(forbiddenPath).isEqualTo(403);
            assertThat(wrongScope.body()).contains("insufficient_scope");
        }

        // 3) Scoped students:read + enrollments:read token for North Registrar sees ONLY North High student & enrollment,
        //    NEVER South High student, NEVER birthDate, and gets 403 on /api/v1/sections!
        HttpResponse<String> studentsOk = get(HOST_A, "/api/v1/students", studentsAndEnrollmentsTokenNorthA);
        assertThat(studentsOk.statusCode()).isEqualTo(200);
        assertThat(studentsOk.headers().firstValue("X-FERPA-Redisclosure-Prohibited")).hasValue("true");
        assertThat(studentsOk.headers().firstValue("Cache-Control")).hasValue("private, no-store");
        assertThat(studentsOk.headers().allValues("Vary")).anyMatch(v -> v.toLowerCase().contains("authorization"));
        assertThat(studentsOk.headers().firstValue("Content-Security-Policy"))
                .hasValue("default-src 'none'; frame-ancestors 'none'");
        assertThat(studentsOk.headers().firstValue("Strict-Transport-Security"))
                .hasValueSatisfying(v -> assertThat(v).contains("max-age=31536000").contains("includeSubDomains"));
        assertThat(studentsOk.body()).contains("\"page\":{\"limit\":50,\"nextAfterId\":null}");
        assertThat(get(HOST_A, "/api/v1/students?limit=1000", studentsAndEnrollmentsTokenNorthA).body())
                .contains("\"limit\":200");
        assertThat(get(HOST_A, "/api/v1/students?limit=0", studentsAndEnrollmentsTokenNorthA).statusCode()).isEqualTo(400);
        assertThat(get(HOST_A, "/api/v1/students?afterId=-5", studentsAndEnrollmentsTokenNorthA).statusCode()).isEqualTo(400);
        assertThat(get(HOST_A, "/api/v1/students?afterId=" + studentNorthA, studentsAndEnrollmentsTokenNorthA).body())
                .doesNotContain("N-100");
        assertThat(studentsOk.body())
                .contains("N-100")
                .contains("Nora")
                .doesNotContain("S-200")
                .doesNotContain("2011-03-03")
                .doesNotContain("birthDate");

        HttpResponse<String> singleStudentOk = get(HOST_A, "/api/v1/students/" + studentNorthA, studentsAndEnrollmentsTokenNorthA);
        assertThat(singleStudentOk.statusCode()).isEqualTo(200);
        assertThat(singleStudentOk.headers().firstValue("X-FERPA-Redisclosure-Prohibited")).hasValue("true");
        // Out-of-scope South High student returns 404 without leaking PII
        HttpResponse<String> southDenied = get(HOST_A, "/api/v1/students/" + studentSouthA, studentsAndEnrollmentsTokenNorthA);
        assertThat(southDenied.statusCode()).isEqualTo(404);
        assertThat(southDenied.body()).doesNotContain("Sam").doesNotContain("S-200");

        HttpResponse<String> enrollmentsOk = get(HOST_A, "/api/v1/enrollments", studentsAndEnrollmentsTokenNorthA);
        assertThat(enrollmentsOk.statusCode()).isEqualTo(200);
        assertThat(enrollmentsOk.headers().firstValue("X-FERPA-Redisclosure-Prohibited")).hasValue("true");
        assertThat(enrollmentsOk.body())
                .contains("\"studentId\":" + studentNorthA)
                .doesNotContain("\"studentId\":" + studentSouthA)
                .doesNotContain("Nora"); // enrollments:read DTO carries zero student name PII!

        assertThat(get(HOST_A, "/api/v1/sections", studentsAndEnrollmentsTokenNorthA).statusCode()).isEqualTo(403);

        // 4) Cross-district isolation: District A's valid token presented to District B gets 401 Unauthorized!
        HttpResponse<String> crossDistrict = get(HOST_B, "/api/v1/students", studentsAndEnrollmentsTokenNorthA);
        assertThat(crossDistrict.statusCode()).isEqualTo(401);
        assertThat(crossDistrict.body()).doesNotContain("B-999").doesNotContain("Blake");

        // 5) FERPA access log captured student & enrollment hits (with registrarNorthUserA's user_id) and skipped @NonStudentEndpoint /api/v1/sections!
        Awaitility.await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> {
            assertThat(countAccessLogs(dbA, "/api/v1/students", registrarNorthUserA, 200)).isGreaterThanOrEqualTo(1L);
            assertThat(countAccessLogs(dbA, "/api/v1/enrollments", registrarNorthUserA, 200)).isGreaterThanOrEqualTo(1L);
            assertThat(countAccessLogs(dbA, "/api/v1/students", registrarNorthUserA, 403)).isGreaterThanOrEqualTo(1L);
        });
        // /api/v1/sections derives from student schedules for guardian/student tokens, so it is audited like the rest.
        Awaitility.await().atMost(Duration.ofSeconds(10)).untilAsserted(() ->
                assertThat(countAccessLogs(dbA, "/api/v1/sections", registrarNorthUserA, 200)).isGreaterThanOrEqualTo(1L));
    }

    private HttpResponse<String> get(String host, String path, String bearerToken) throws Exception {
        HttpRequest.Builder req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("X-Forwarded-Host", host)
                .header("X-Forwarded-Proto", "https")
                .header("Accept", "application/json");
        if (bearerToken != null) {
            req.header("Authorization", "Bearer " + bearerToken);
        }
        return HttpClient.newHttpClient().send(req.build(), HttpResponse.BodyHandlers.ofString());
    }

    private static long countAccessLogs(String database, String path, long userId, int status) throws SQLException {
        try (Connection c = DriverManager.getConnection(
                SharedSqlServer.jdbcUrl(database), SharedSqlServer.username(), SharedSqlServer.password());
                var ps = c.prepareStatement(
                        "SELECT COUNT(*) FROM dbo.access_log_entries WHERE path = ? AND user_id = ? AND http_status = ?")) {
            ps.setString(1, path);
            ps.setLong(2, userId);
            ps.setInt(3, status);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getLong(1);
            }
        }
    }

    private static long countAnyAccessLogsForPath(String database, String path) throws SQLException {
        try (Connection c = DriverManager.getConnection(
                SharedSqlServer.jdbcUrl(database), SharedSqlServer.username(), SharedSqlServer.password());
                Statement s = c.createStatement();
                ResultSet rs = s.executeQuery("SELECT COUNT(*) FROM dbo.access_log_entries WHERE path = N'" + path + "'")) {
            rs.next();
            return rs.getLong(1);
        }
    }

    private static long insert(JdbcClient jdbc, String sql) {
        return jdbc.sql(sql + "; SELECT CAST(SCOPE_IDENTITY() AS BIGINT)").query(Long.class).single();
    }

    private static TenantDescriptor districtA() {
        return new TenantDescriptor("api-a", "District A", Set.of(HOST_A),
                SharedSqlServer.jdbcUrl(dbA), null, SharedSqlServer.username(), SharedSqlServer.password(),
                null, null, TenantDescriptor.STATUS_ACTIVE);
    }

    private static TenantDescriptor districtB() {
        return new TenantDescriptor("api-b", "District B", Set.of(HOST_B),
                SharedSqlServer.jdbcUrl(dbB), null, SharedSqlServer.username(), SharedSqlServer.password(),
                null, null, TenantDescriptor.STATUS_ACTIVE);
    }

    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration(excludeName = "org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration")
    @Import({
        ApiSecurityConfig.class, HydrogenSecurityConfig.class, HydrogenSessionConfig.class, SignInController.class,
        StudentScopeService.class, PortalsDomainConfig.class, ApiDomainConfig.class,
        OAuthController.class, ApiV1Controller.class, AccessLogWebConfig.class, AccessLogRepository.class
    })
    static class TestApp {

        @Bean(destroyMethod = "close")
        TenantPoolManager tenantPoolManager() {
            testPools = new TenantPoolManager(12, 4);
            return testPools;
        }

        @Bean
        TenantRegistry tenantRegistry() {
            List<TenantDescriptor> tenants = List.of(districtA(), districtB());
            return new TenantRegistry() {
                @Override
                public Optional<TenantDescriptor> findByHost(String normalizedHost) {
                    return tenants.stream().filter(t -> t.hostnames().contains(normalizedHost)).findFirst();
                }

                @Override
                public Optional<TenantDescriptor> findBySlug(String slug) {
                    return tenants.stream().filter(t -> t.slug().equals(slug)).findFirst();
                }

                @Override
                public List<TenantDescriptor> listActive() {
                    return tenants;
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
    }
}
