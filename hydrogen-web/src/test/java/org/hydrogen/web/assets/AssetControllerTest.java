package org.hydrogen.web.assets;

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
import org.hydrogen.domain.assets.AssetDomainConfig;
import org.hydrogen.domain.audit.AccessLogRepository;
import org.hydrogen.domain.auth.AuthMethod;
import org.hydrogen.domain.auth.AuthUser;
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
 * Live SQL Server HTTP test for {@link AssetController}: {@code reach = 'none'} isolation on
 * {@code /students/{id}/assets}, {@code .frame--focus} Barcode Kiosk JSON &amp; form flows,
 * inventory/detail/withdrawals/settings RBAC, 3 zero-egress PDFs, no-title PII, zero banned words,
 * and FERPA access logging.
 */
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@SpringBootTest(
        classes = AssetControllerTest.TestApp.class,
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "spring.flyway.enabled=false",
            "spring.main.banner-mode=off",
            "gg.jte.use-precompiled-templates=true"
        })
class AssetControllerTest {

    private static final List<String> BANNED_WORDS = List.of(
            "PowerSchool", "MISTAR", "Skyward", "Infinite Campus", "Synergy", "Aeries", "Metro", "SharePoint", "Office", "Windows");

    private static String dbName;
    private static HikariDataSource ds;
    private static TenantDescriptor tenant;
    private static long schoolA;
    private static long districtAdmin;
    private static long techA;
    private static long mediaA;
    private static long schoolAdminA;
    private static long teacherA;
    private static long studentA;

    @Value("${local.server.port}")
    int port;

    @BeforeAll
    static void setUp() {
        dbName = SharedSqlServer.createDatabase("ast_web");
        tenant = new TenantDescriptor(
                "ast-w", "Oakridge District W", Set.of("ast-w.test"),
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
        long district = insert(jdbc, "INSERT INTO dbo.districts (slug, name) VALUES (N'ast-w', N'Oakridge District W')", "districts");
        schoolA = insert(jdbc, "INSERT INTO dbo.schools (district_id, name, state_school_code) VALUES ("
                + district + ", N'Oakridge High', N'04215')", "schools");
        long year = insert(jdbc, "INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) "
                + "VALUES (N'2026-27', '2026-08-25', '2027-06-11', 1)", "school_years");

        districtAdmin = userWithRole(jdbc, "dadmin@w.test", "district_admin", null);
        techA = userWithRole(jdbc, "tech@w.test", "it_technician", schoolA);
        mediaA = userWithRole(jdbc, "media@w.test", "media_specialist", schoolA);
        schoolAdminA = userWithRole(jdbc, "sadmin@w.test", "school_admin", schoolA);
        teacherA = userWithRole(jdbc, "teacher@w.test", "teacher", schoolA);

        studentA = insert(jdbc, "INSERT INTO dbo.students (school_id, sis_id, uic, state_student_id, first_name, last_name, birth_date, grade_level, status) VALUES ("
                + schoolA + ", N'AW-1001', N'9960500001', N'9960500001', N'Maya', N'Chen', '2011-04-15', N'10', N'active')", "students");
        jdbc.sql("INSERT INTO dbo.enrollments (student_id, school_id, school_year_id, grade_level, start_date, is_primary) VALUES (?, ?, ?, N'10', '2026-08-25', 1)")
                .params(studentA, schoolA, year).update();
    }

    @AfterAll
    static void tearDown() {
        if (ds != null) {
            ds.close();
        }
        SharedSqlServer.dropDatabaseQuietly(dbName);
    }

    @Test
    void enforcesReachNoneIsolationKioskFocusModeInventoryWithdrawalsPdfsAndCopyHygiene() throws Exception {
        // 1. Add catalog model & two assets via controller POST.
        assertThat(postForm(techA, "/assets/inventory/models",
                "category=chromebook&manufacturer=HP&modelName=" + enc("Chromebook 11 G9")
                        + "&replacementDollars=285.00&chargerDollars=35.00").statusCode()).isEqualTo(302);
        JdbcClient jdbc = JdbcClient.create(ds);
        long modelId = jdbc.sql("SELECT TOP (1) id FROM dbo.asset_models ORDER BY id DESC").query(Long.class).single();

        assertThat(postForm(techA, "/assets/inventory/items",
                "assetTag=CB-W100&serialNumber=SN-W100&modelId=" + modelId + "&homeSchoolId=" + schoolA)
                .statusCode()).isEqualTo(302);
        assertThat(postForm(techA, "/assets/inventory/items",
                "assetTag=LNR-W01&serialNumber=SN-LNR1&modelId=" + modelId + "&homeSchoolId=" + schoolA + "&loanerPool=true")
                .statusCode()).isEqualTo(302);

        long cbId = jdbc.sql("SELECT id FROM dbo.assets WHERE asset_tag = N'CB-W100'").query(Long.class).single();

        // 2. Kiosk renders in .frame--focus mode with zero banned words & zero inline style attributes.
        HttpResponse<String> scanPage = get(techA, "/assets/scan");
        assertThat(scanPage.statusCode()).isEqualTo(200);
        assertThat(scanPage.headers().firstValue("Cache-Control")).contains("private, no-store");
        assertThat(scanPage.headers().firstValue("Vary")).contains("Cookie");
        assertThat(scanPage.body()).contains("frame--focus").contains("/js/islands/assets_kiosk.js");
        assertCleanHtml(scanPage.body(), "Maya", "Chen");

        // 3. Kiosk JSON borrower lookup + checkout + collection hotkeys.
        HttpResponse<String> lookup = get(techA, "/assets/api/lookup-borrower?q=AW-1001");
        assertThat(lookup.statusCode()).isEqualTo(200);
        assertThat(lookup.body()).contains("AW-1001").contains("Maya");

        HttpResponse<String> coJson = postJson(techA, "/assets/api/kiosk/checkout",
                "{\"studentId\":" + studentA + ",\"assetBarcode\":\"CB-W100\",\"assignmentKind\":\"primary_1to1\",\"chargerIssued\":true,\"caseIssued\":false,\"forceReassign\":false}");
        assertThat(coJson.statusCode()).isEqualTo(200);
        assertThat(coJson.body()).contains("\"ok\":true").contains("CB-W100");
        long assignId = jdbc.sql("SELECT TOP (1) id FROM dbo.asset_assignments WHERE asset_id = ? ORDER BY id DESC")
                .param(cbId).query(Long.class).single();

        // 4. reach = 'none' isolation: it_technician and media_specialist get 403 on /students/{id}/assets!
        assertThat(get(techA, "/students/" + studentA + "/assets").statusCode()).isEqualTo(403);
        assertThat(get(mediaA, "/students/" + studentA + "/assets").statusCode()).isEqualTo(403);
        assertThat(get(teacherA, "/assets/scan").statusCode()).isEqualTo(403);
        assertThat(get(mediaA, "/assets/settings").statusCode()).isEqualTo(403);

        // school_admin CAN open /students/{id}/assets and sees CB-W100 with zero title PII!
        HttpResponse<String> stuTab = get(schoolAdminA, "/students/" + studentA + "/assets");
        assertThat(stuTab.statusCode()).isEqualTo(200);
        assertThat(stuTab.body()).contains("CB-W100").contains("Devices and equipment");
        assertCleanHtml(stuTab.body(), "Maya", "Chen");

        // 5. Inventory, Asset Detail, Withdrawals, and District Settings pages render cleanly.
        HttpResponse<String> invPage = get(techA, "/assets/inventory");
        assertThat(invPage.statusCode()).isEqualTo(200);
        assertThat(invPage.body()).contains("CB-W100");
        assertCleanHtml(invPage.body(), "Maya", "Chen");

        HttpResponse<String> detailPage = get(techA, "/assets/items/" + cbId);
        assertThat(detailPage.statusCode()).isEqualTo(200);
        assertThat(detailPage.body()).contains("Chain of custody").contains("CB-W100");
        assertCleanHtml(detailPage.body(), "Maya", "Chen");

        HttpResponse<String> wdPage = get(techA, "/assets/withdrawals");
        assertThat(wdPage.statusCode()).isEqualTo(200);
        assertCleanHtml(wdPage.body(), "Maya", "Chen");

        HttpResponse<String> settingsPage = get(districtAdmin, "/assets/settings");
        assertThat(settingsPage.statusCode()).isEqualTo(200);
        assertCleanHtml(settingsPage.body(), "Maya", "Chen");

        // 6. All 3 zero-egress PDFs return 200 + application/pdf + %PDF-.
        assertThat(postForm(techA, "/assets/scan/sessions",
                "schoolId=" + schoolA + "&sessionKind=collection&title=" + enc("June Collection"))
                .statusCode()).isEqualTo(302);
        long sessionId = jdbc.sql("SELECT TOP (1) id FROM dbo.asset_collection_sessions ORDER BY id DESC")
                .query(Long.class).single();

        HttpResponse<byte[]> receiptPdf = getBytes(techA, "/assets/assignments/" + assignId + "/receipt/pdf");
        assertThat(receiptPdf.statusCode()).isEqualTo(200);
        assertThat(new String(receiptPdf.body(), 0, 5, StandardCharsets.US_ASCII)).isEqualTo("%PDF-");

        HttpResponse<byte[]> checklistPdf = getBytes(techA, "/assets/sessions/" + sessionId + "/checklist/pdf");
        assertThat(checklistPdf.statusCode()).isEqualTo(200);
        assertThat(new String(checklistPdf.body(), 0, 5, StandardCharsets.US_ASCII)).isEqualTo("%PDF-");

        HttpResponse<byte[]> slipPdf = getBytes(techA, "/assets/withdrawals/slip?student=" + studentA);
        assertThat(slipPdf.statusCode()).isEqualTo(200);
        assertThat(new String(slipPdf.body(), 0, 5, StandardCharsets.US_ASCII)).isEqualTo("%PDF-");

        // 7. FERPA access log records asset endpoints.
        Awaitility.await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> {
            int logged = jdbc.sql("SELECT COUNT(*) FROM dbo.access_log_entries WHERE action LIKE N'%asset%' OR action LIKE N'kiosk_%'")
                    .query(Integer.class).single();
            assertThat(logged).isGreaterThanOrEqualTo(3);
        });
    }

    private static void assertCleanHtml(String html, String first, String last) {
        Matcher m = Pattern.compile("<title>(.*?)</title>", Pattern.DOTALL).matcher(html);
        assertThat(m.find()).isTrue();
        assertThat(m.group(1)).doesNotContain(first).doesNotContain(last);
        assertThat(html).doesNotContain("app-button--raised").doesNotContain("app-button--outlined");
        assertThat(html).doesNotContain("style=\"");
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
                .header("X-Forwarded-Host", "ast-w.test")
                .header("X-Test-User", Long.toString(actorUserId))
                .GET()
                .build();
        return client.send(req, HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<byte[]> getBytes(long actorUserId, String path) throws Exception {
        HttpClient client = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();
        HttpRequest req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("X-Forwarded-Host", "ast-w.test")
                .header("X-Test-User", Long.toString(actorUserId))
                .GET()
                .build();
        return client.send(req, HttpResponse.BodyHandlers.ofByteArray());
    }

    private HttpResponse<String> postForm(long actorUserId, String path, String formBody) throws Exception {
        HttpClient client = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();
        HttpRequest req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("X-Forwarded-Host", "ast-w.test")
                .header("X-Test-User", Long.toString(actorUserId))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(formBody))
                .build();
        return client.send(req, HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> postJson(long actorUserId, String path, String jsonBody) throws Exception {
        HttpClient client = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();
        HttpRequest req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("X-Forwarded-Host", "ast-w.test")
                .header("X-Test-User", Long.toString(actorUserId))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(jsonBody))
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
        AssetDomainConfig.class,
        AssetController.class,
        AccessLogWebConfig.class,
        PrivacyBlurFilter.class,
        StudentScopeService.class,
        AccessLogRepository.class
    })
    static class TestApp {

        @Bean
        TenantRegistry tenantRegistry() {
            return new TenantRegistry() {
                @Override public Optional<TenantDescriptor> findByHost(String h) { return "ast-w.test".equals(h) ? Optional.of(tenant) : Optional.empty(); }
                @Override public Optional<TenantDescriptor> findBySlug(String s) { return "ast-w".equals(s) ? Optional.of(tenant) : Optional.empty(); }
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
                                uid, "ast-w", "u" + uid + "@w.test", "User " + uid,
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
