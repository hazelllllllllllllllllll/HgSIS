package org.hydrogen.web.transportation;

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
import org.hydrogen.domain.roles.StudentScopeService;
import org.hydrogen.domain.transportation.TransportationDomainConfig;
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
 * Live SQL Server HTTP test for {@link TransportationController}: 3-tier RBAC, {@code bus_driver} route-only
 * isolation, confidential McKinney-Vento isolation, Traversa CSV export, Driver Safety Roster PDF,
 * SE-4159 compliance post, no-title PII, zero banned words, and FERPA access logging.
 */
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@SpringBootTest(
        classes = TransportationControllerTest.TestApp.class,
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "spring.flyway.enabled=false",
            "spring.main.banner-mode=off",
            "gg.jte.use-precompiled-templates=true",
            "hydrogen.transportation.confidential.kek=AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA="
        })
class TransportationControllerTest {

    private static final List<String> BANNED_WORDS = List.of(
            "PowerSchool", "MISTAR", "Skyward", "Infinite Campus", "Synergy", "Aeries", "Metro", "SharePoint", "Office", "Windows");

    private static String dbName;
    private static HikariDataSource ds;
    private static TenantDescriptor tenant;
    private static long schoolA;
    private static long coordinator;
    private static long liaison;
    private static long schoolAdmin;
    private static long driver1;
    private static long driver2;
    private static long studentA;
    private static long studentB;

    @Value("${local.server.port}")
    int port;

    @BeforeAll
    static void setUp() {
        dbName = SharedSqlServer.createDatabase("trn_web");
        tenant = new TenantDescriptor(
                "trn-w", "Oakridge District W", Set.of("trn-w.test"),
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
        long district = insert(jdbc, "INSERT INTO dbo.districts (slug, name) VALUES (N'trn-w', N'Oakridge District W')", "districts");
        schoolA = insert(jdbc, "INSERT INTO dbo.schools (district_id, name, state_school_code) VALUES ("
                + district + ", N'Oakridge Elementary', N'04210')", "schools");
        long year = insert(jdbc, "INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) "
                + "VALUES (N'2026-27', '2026-08-25', '2027-06-11', 1)", "school_years");

        coordinator = userWithRole(jdbc, "coord@w.test", "transportation_coordinator", null);
        liaison = userWithRole(jdbc, "liaison@w.test", "student_stability_liaison", null);
        schoolAdmin = userWithRole(jdbc, "sadmin@w.test", "school_admin", schoolA);
        driver1 = userWithRole(jdbc, "driver1@w.test", "bus_driver", null);
        driver2 = userWithRole(jdbc, "driver2@w.test", "bus_driver", null);

        studentA = insert(jdbc, "INSERT INTO dbo.students (school_id, sis_id, uic, state_student_id, first_name, last_name, birth_date, grade_level, status) VALUES ("
                + schoolA + ", N'TW-1', N'9950200001', N'9950200001', N'Maya', N'Patel', '2018-04-15', N'02', N'active')", "students");
        jdbc.sql("INSERT INTO dbo.enrollments (student_id, school_id, school_year_id, grade_level, start_date, is_primary) VALUES (?, ?, ?, N'02', '2026-08-25', 1)")
                .params(studentA, schoolA, year).update();

        studentB = insert(jdbc, "INSERT INTO dbo.students (school_id, sis_id, uic, state_student_id, first_name, last_name, birth_date, grade_level, status) VALUES ("
                + schoolA + ", N'TW-2', N'9950200002', N'9950200002', N'Liam', N'Brooks', '2017-03-10', N'03', N'active')", "students");
        jdbc.sql("INSERT INTO dbo.enrollments (student_id, school_id, school_year_id, grade_level, start_date, is_primary) VALUES (?, ?, ?, N'03', '2026-08-25', 1)")
                .params(studentB, schoolA, year).update();
    }

    @AfterAll
    static void tearDown() {
        if (ds != null) {
            ds.close();
        }
        SharedSqlServer.dropDatabaseQuietly(dbName);
    }

    @Test
    void enforcesDriverIsolationConfidentialPrivacyCsvPdfComplianceNoTitlePiiAndNoBannedWords() throws Exception {
        // Coordinator creates Route 14 (assigned to driver1) and Route 08 (assigned to driver2).
        assertThat(post(coordinator, "/transportation/routes",
                "routeCode=R-14&routeName=" + enc("Maple Run") + "&busNumber=14&legType=am&vehicleCategory=regular_vocational&capacity=48&driverUserId=" + driver1)
                .statusCode()).isEqualTo(302);
        assertThat(post(coordinator, "/transportation/routes",
                "routeCode=R-08&routeName=" + enc("Pine Run") + "&busNumber=08&legType=am&vehicleCategory=regular_vocational&capacity=48&driverUserId=" + driver2)
                .statusCode()).isEqualTo(302);

        JdbcClient jdbc = JdbcClient.create(ds);
        long r14Id = jdbc.sql("SELECT id FROM dbo.transport_routes WHERE route_code = N'R-14'").query(Long.class).single();
        long r08Id = jdbc.sql("SELECT id FROM dbo.transport_routes WHERE route_code = N'R-08'").query(Long.class).single();

        // Add stop to Route 14.
        assertThat(post(coordinator, "/transportation/stops",
                "routeId=" + r14Id + "&stopCode=S-1&stopSequence=1&description=" + enc("Oak & 4th") + "&scheduledTime=07:42")
                .statusCode()).isEqualTo(302);

        // Assign studentA to Route 14 and studentB to Route 08.
        assertThat(post(coordinator, "/students/" + studentA + "/transportation/assignments",
                "legType=am&routeId=" + r14Id + "&daysMask=31&effectiveFrom=2026-08-25")
                .statusCode()).isEqualTo(302);
        assertThat(post(coordinator, "/students/" + studentB + "/transportation/assignments",
                "legType=am&routeId=" + r08Id + "&daysMask=31&effectiveFrom=2026-08-25")
                .statusCode()).isEqualTo(302);

        // student_stability_liaison creates Tier-3 confidential McKinney-Vento arrangement on studentA;
        // transportation_coordinator is DENIED (403) since V062 revoked confidential_eligible from coordinator.
        String secretText = "Confidential shelter pickup at 900 Harbor Ln.";
        assertThat(post(coordinator, "/students/" + studentA + "/transportation/confidential",
                "programType=mckinney_vento&schoolOfOriginId=" + schoolA + "&arrangementType=rideshare_cab&notes=" + enc(secretText))
                .statusCode()).isEqualTo(403);
        assertThat(post(liaison, "/students/" + studentA + "/transportation/confidential",
                "programType=mckinney_vento&schoolOfOriginId=" + schoolA + "&arrangementType=rideshare_cab&notes=" + enc(secretText))
                .statusCode()).isEqualTo(302);

        // bus_driver gets 403 on /transportation desk, /students/{id}/transportation, confidential POST, and unassigned route!
        assertThat(get(driver1, "/transportation").statusCode()).isEqualTo(403);
        assertThat(get(driver1, "/students/" + studentA + "/transportation").statusCode()).isEqualTo(403);
        assertThat(post(driver1, "/students/" + studentA + "/transportation/confidential",
                "programType=mckinney_vento&arrangementType=district_bus&notes=Blocked").statusCode()).isEqualTo(403);
        assertThat(get(driver1, "/transportation/driver?routeId=" + r08Id).statusCode()).isEqualTo(403);

        // bus_driver sees ONLY studentA (R-14) on /transportation/driver — never studentB (R-08) and never McKinney-Vento notes!
        HttpResponse<String> drvView = get(driver1, "/transportation/driver");
        assertThat(drvView.statusCode()).isEqualTo(200);
        assertThat(drvView.headers().firstValue("Cache-Control")).contains("private, no-store");
        assertThat(drvView.headers().firstValue("Vary")).contains("Cookie");
        assertThat(drvView.body()).contains("Patel, Maya").contains("R-14");
        assertThat(drvView.body()).doesNotContain("Brooks, Liam").doesNotContain("Harbor Ln").doesNotContain("mckinney");
        assertNoTitlePiiAndNoBannedWords(drvView.body(), "Maya", "Patel");

        // school_admin gets 403 posting confidential notes and NEVER sees confidential notes on student tab!
        assertThat(post(schoolAdmin, "/students/" + studentA + "/transportation/confidential",
                "programType=mckinney_vento&arrangementType=district_bus&notes=Blocked").statusCode()).isEqualTo(403);
        HttpResponse<String> adminTab = get(schoolAdmin, "/students/" + studentA + "/transportation");
        assertThat(adminTab.statusCode()).isEqualTo(200);
        assertThat(adminTab.body()).contains("R-14");
        assertThat(adminTab.body()).doesNotContain("Harbor Ln").doesNotContain("Confidential McKinney-Vento");
        assertNoTitlePiiAndNoBannedWords(adminTab.body(), "Maya", "Patel");

        // Coordinator views operational student tab (NEVER sees Tier-3 shelter notes) and desk tabs (routes, compliance).
        HttpResponse<String> coordTab = get(coordinator, "/students/" + studentA + "/transportation");
        assertThat(coordTab.statusCode()).isEqualTo(200);
        assertThat(coordTab.body()).doesNotContain("Harbor Ln");
        assertNoTitlePiiAndNoBannedWords(coordTab.body(), "Maya", "Patel");

        // student_stability_liaison (reach = 'none') views Tier-3 confidential notes on student tab!
        HttpResponse<String> liaisonTab = get(liaison, "/students/" + studentA + "/transportation");
        assertThat(liaisonTab.statusCode()).isEqualTo(200);
        assertThat(liaisonTab.body()).contains("Harbor Ln");
        assertNoTitlePiiAndNoBannedWords(liaisonTab.body(), "Maya", "Patel");

        HttpResponse<String> deskPage = get(coordinator, "/transportation?tab=routes");
        assertThat(deskPage.statusCode()).isEqualTo(200);
        assertThat(deskPage.body()).contains("R-14").contains("Maple Run");
        assertNoTitlePiiAndNoBannedWords(deskPage.body(), "Maya", "Patel");

        // SE-4159 Count Week POST & Compliance tab render cleanly.
        assertThat(post(coordinator, "/transportation/compliance/se4159",
                "routeId=" + r14Id + "&logDate=2026-10-05&morningRiderCount=25&startOdometer=100.0&endOdometer=112.5&certify=true")
                .statusCode()).isEqualTo(302);
        HttpResponse<String> compPage = get(coordinator, "/transportation?tab=compliance");
        assertThat(compPage.statusCode()).isEqualTo(200);
        assertNoTitlePiiAndNoBannedWords(compPage.body(), "Maya", "Patel");

        // Driver Safety Roster PDF starts with %PDF-.
        HttpResponse<byte[]> pdfResp = getBytes(coordinator, "/transportation/routes/" + r14Id + "/roster.pdf");
        assertThat(pdfResp.statusCode()).isEqualTo(200);
        assertThat(pdfResp.headers().firstValue("Cache-Control")).contains("private, no-store");
        assertThat(new String(pdfResp.body(), 0, 5, StandardCharsets.US_ASCII)).isEqualTo("%PDF-");

        // Bus Delay Alert POST succeeds cleanly.
        assertThat(post(coordinator, "/transportation/routes/" + r14Id + "/delay-alert",
                "presetCode=delay&delayMinutes=15").statusCode()).isEqualTo(302);

        // Traversa CSV export succeeds and NEVER leaks McKinney-Vento / shelter text or ELIG_SPEC!
        HttpResponse<String> csvResp = get(coordinator, "/transportation/sync/export?profile=traversa-v1");
        assertThat(csvResp.statusCode()).isEqualTo(200);
        assertThat(csvResp.body()).contains("TW-1").doesNotContain("ELIG_SPEC");
        assertThat(csvResp.body().toLowerCase(Locale.ROOT))
                .doesNotContain("mckinney").doesNotContain("homeless").doesNotContain("harbor ln");

        // FERPA access log captures transportation actions.
        Awaitility.await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> {
            int logged = jdbc.sql("SELECT COUNT(*) FROM dbo.access_log_entries WHERE action LIKE N'%transport%' OR action LIKE N'%driver%'")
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
                .header("X-Forwarded-Host", "trn-w.test")
                .header("X-Test-User", Long.toString(actorUserId))
                .GET()
                .build();
        return client.send(req, HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<byte[]> getBytes(long actorUserId, String path) throws Exception {
        HttpClient client = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();
        HttpRequest req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("X-Forwarded-Host", "trn-w.test")
                .header("X-Test-User", Long.toString(actorUserId))
                .GET()
                .build();
        return client.send(req, HttpResponse.BodyHandlers.ofByteArray());
    }

    private HttpResponse<String> post(long actorUserId, String path, String formBody) throws Exception {
        HttpClient client = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();
        HttpRequest req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("X-Forwarded-Host", "trn-w.test")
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
        TransportationDomainConfig.class,
        TransportationController.class,
        DailyDismissalController.class,
        AccessLogWebConfig.class,
        PrivacyBlurFilter.class,
        StudentScopeService.class,
        AccessLogRepository.class
    })
    static class TestApp {

        @Bean
        TenantRegistry tenantRegistry() {
            return new TenantRegistry() {
                @Override public Optional<TenantDescriptor> findByHost(String h) { return "trn-w.test".equals(h) ? Optional.of(tenant) : Optional.empty(); }
                @Override public Optional<TenantDescriptor> findBySlug(String s) { return "trn-w".equals(s) ? Optional.of(tenant) : Optional.empty(); }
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
                                uid, "trn-w", "u" + uid + "@w.test", "User " + uid,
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
