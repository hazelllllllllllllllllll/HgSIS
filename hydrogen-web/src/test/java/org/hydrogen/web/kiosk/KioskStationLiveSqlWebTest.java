package org.hydrogen.web.kiosk;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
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
import org.hydrogen.domain.enrollment.SchoolDirectory;
import org.hydrogen.domain.home.HomeReachService;
import org.hydrogen.domain.kiosk.KioskMode;
import org.hydrogen.domain.kiosk.KioskStationModels.PairingCodeIssued;
import org.hydrogen.domain.kiosk.KioskStationService;
import org.hydrogen.domain.roles.StudentScopeService;
import org.hydrogen.domain.visitors.VisitorAccessService;
import org.hydrogen.domain.visitors.VisitorService;
import org.hydrogen.web.audit.AccessLogRouteSweep;
import org.hydrogen.web.audit.AccessLogWebConfig;
import org.hydrogen.web.security.HydrogenSecurityConfig;
import org.hydrogen.web.security.HydrogenSessionConfig;
import org.hydrogen.web.security.SignInController;
import org.hydrogen.web.tenancy.DistrictRoutingFilter;
import org.hydrogen.web.tenancy.TrustedProxyMatcher;
import org.hydrogen.web.ui.PrivacyBlurController;
import org.hydrogen.web.ui.PrivacyBlurFilter;
import org.hydrogen.web.ui.shell.ShellNavigation;
import org.hydrogen.web.ui.shell.UiShellFilter;
import org.hydrogen.web.ui.shell.UiShellRegistry;
import org.hydrogen.web.ui.shell.UiShellRepository;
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
 * Live SQL Server + Spring Security + JTE integration tests for V096 Dedicated Kiosk Stations:
 * zero-login device pairing, strict isolation from SIS staff routes, single-mode enforcement,
 * visitor check-in without a personal staff login, remote pause/resume, exit PIN unpair, and route sweep.
 */
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@SpringBootTest(
        classes = KioskStationLiveSqlWebTest.TestApp.class,
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "spring.flyway.enabled=false",
            "spring.main.banner-mode=off",
            "hydrogen.auth.session.secure-cookie=false",
            "hydrogen.auth.otp.max-per-email=100",
            "hydrogen.auth.otp.max-per-ip=200",
            "spring.autoconfigure.exclude=org.springframework.boot.session.jdbc.autoconfigure.JdbcSessionAutoConfiguration"
        })
class KioskStationLiveSqlWebTest {

    private static final String HOST = "kiosk-web.test";
    private static final String MASTER_KEY = Base64.getEncoder().encodeToString(
            "hydrogen-kiosk-web-test-key-0032".getBytes(StandardCharsets.UTF_8));
    private static final Map<String, String> OTP_CODES = new ConcurrentHashMap<>();

    private static String dbName;
    private static String dbOpsName;
    private static TenantDescriptor tenant;
    private static TenantPoolManager testPools;
    private static long schoolId;
    private static long adminUserId;

    @Value("${local.server.port}")
    int port;

    @Autowired
    @Qualifier("requestMappingHandlerMapping")
    RequestMappingHandlerMapping handlerMapping;

    @Autowired
    KioskStationService kioskService;

    @BeforeAll
    static void initDb() {
        dbName = SharedSqlServer.createDatabase("kiosk_web");
        dbOpsName = SharedSqlServer.createDatabase("kiosk_web_ops");
        tenant = new TenantDescriptor(
                "oakridge",
                "Oakridge Public Schools",
                Set.of(HOST),
                SharedSqlServer.jdbcUrl(dbName),
                null,
                SharedSqlServer.username(),
                SharedSqlServer.password(),
                null,
                null,
                TenantDescriptor.STATUS_ACTIVE);

        HydrogenMigrator migrator = new HydrogenMigrator();
        migrator.migrateAllDistricts(List.of(tenant), 1);
        migrator.migrateOps(new DriverManagerDataSource(
                SharedSqlServer.jdbcUrl(dbOpsName), SharedSqlServer.username(), SharedSqlServer.password()));

        DataSource ds = new DriverManagerDataSource(
                SharedSqlServer.jdbcUrl(dbName), SharedSqlServer.username(), SharedSqlServer.password());
        JdbcClient db = JdbcClient.create(ds);
        db.sql("INSERT INTO dbo.districts (slug, name, state_district_code) VALUES (N'oakridge', N'Oakridge Public Schools', N'82099')")
                .update();
        long distId = db.sql("SELECT TOP (1) id FROM dbo.districts ORDER BY id ASC").query(Long.class).single();
        db.sql("INSERT INTO dbo.schools (district_id, name, state_school_code) VALUES (?, N'Oakridge High School', N'05401')")
                .param(distId).update();
        schoolId = db.sql("SELECT TOP (1) id FROM dbo.schools ORDER BY id ASC").query(Long.class).single();
        db.sql("UPDATE dbo.district_passkey_policies SET require_mfa_for_privileged = 0").update();
        db.sql("UPDATE dbo.district_modules SET enabled = 1 WHERE module_key = N'visitors'").update();

        adminUserId = seedUser(db, "admin@kiosk.test", "Dana Admin", "district_admin", null);
        seedUser(db, "teacher@kiosk.test", "Alex Teacher", "teacher", schoolId);
    }

    private static long seedUser(JdbcClient db, String email, String name, String roleKey, Long school) {
        db.sql("INSERT INTO dbo.users (email, display_name, status) VALUES (?, ?, N'active')")
                .params(email, name).update();
        long uid = db.sql("SELECT id FROM dbo.users WHERE email = ?").param(email).query(Long.class).single();
        long rid = db.sql("SELECT id FROM dbo.roles WHERE role_key = ?").param(roleKey).query(Long.class).single();
        if (school == null) {
            db.sql("INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id, active) VALUES (?, ?, NULL, 1)")
                    .params(uid, rid).update();
        } else {
            db.sql("INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id, active) VALUES (?, ?, ?, 1)")
                    .params(uid, rid, school).update();
        }
        db.sql("INSERT INTO dbo.auth_identities (user_id, provider, email) VALUES (?, N'email_otp', ?)")
                .params(uid, email).update();
        return uid;
    }

    @AfterAll
    static void tearDown() {
        if (testPools != null) {
            testPools.close();
            testPools = null;
        }
        SharedSqlServer.dropDatabaseQuietly(dbName);
        SharedSqlServer.dropDatabaseQuietly(dbOpsName);
    }

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry registry) {
        registry.add("hydrogen.auth.secret-key", () -> MASTER_KEY);
    }

    @Test
    void routeSweepAndRbacPassForKioskAndDistrictKiosks() throws Exception {
        AccessLogRouteSweep.assertNoViolations(handlerMapping);

        // Unauthenticated gets 302 to sign-in on /district/kiosks, but 200 on /kiosk pairing page
        Browser anon = new Browser();
        assertThat(anon.get("/district/kiosks").statusCode()).isIn(302, 401);
        HttpResponse<String> pairPage = anon.get("/kiosk");
        assertThat(pairPage.statusCode()).isEqualTo(200);
        assertThat(pairPage.headers().firstValue("Cache-Control")).hasValue("private, no-store");
        assertThat(pairPage.body())
                .contains("Pair this kiosk station")
                .doesNotContain("id=\"orbit-megamenu\"");

        // Teacher gets 403 on /district/kiosks
        Browser teacher = signedIn("teacher@kiosk.test");
        assertThat(teacher.get("/district/kiosks").statusCode()).isEqualTo(403);

        // District admin gets 200 on /district/kiosks inside the centralized District Settings sidebar
        Browser admin = signedIn("admin@kiosk.test");
        HttpResponse<String> adminPage = admin.get("/district/kiosks");
        assertThat(adminPage.statusCode()).isEqualTo(200);
        assertThat(adminPage.body())
                .contains("Kiosk stations")
                .contains("sis-admin-nav")
                .contains("Register a new kiosk station");
    }

    @Test
    void devicePairsWithoutStaffLoginIsStrictlyIsolatedAndSupportsLockAndPinUnpair() throws Exception {
        DataSource ds = testPools.primaryFor(tenant);
        PairingCodeIssued issued = kioskService.createStation(
                ds, adminUserId, schoolId, "Main Lobby iPad", KioskMode.VISITORS, null, "2468");

        // 1. Completely unauthenticated kiosk tablet opens /kiosk and enters the 6-char pairing code
        Browser kioskTablet = new Browser();
        HttpResponse<String> pairPage = kioskTablet.get("/kiosk");
        assertThat(pairPage.statusCode()).isEqualTo(200);
        String csrf = extractCsrf(pairPage.body());

        HttpResponse<String> pairPost = kioskTablet.post("/kiosk/pair", Map.of(
                "_csrf", csrf,
                "pairingCode", issued.formattedPairingCode()));
        assertThat(pairPost.statusCode()).isEqualTo(302);
        assertThat(pairPost.headers().firstValue("Location").orElse("")).contains("/kiosk/visitors");
        assertThat(kioskTablet.cookies).containsKey(KioskStationController.DEVICE_COOKIE_NAME);

        // 2. Paired device has ZERO access to normal SIS staff routes
        HttpResponse<String> staffRoute = kioskTablet.get("/district/kiosks");
        assertThat(staffRoute.statusCode()).isIn(302, 401);

        // 3. Paired Visitor station cannot jump to another kiosk mode (/kiosk/hall-pass -> redirected back)
        HttpResponse<String> wrongMode = kioskTablet.get("/kiosk/hall-pass");
        assertThat(wrongMode.statusCode()).isEqualTo(302);
        assertThat(wrongMode.headers().firstValue("Location").orElse("")).endsWith("/kiosk/visitors");

        // 4. Visitor Check-In works with zero staff login and zero SIS nav chrome
        HttpResponse<String> visitorsPage = kioskTablet.get("/kiosk/visitors");
        assertThat(visitorsPage.statusCode()).isEqualTo(200);
        assertThat(visitorsPage.body())
                .contains("Main Lobby iPad")
                .contains("Visitor sign-in")
                .doesNotContain("id=\"orbit-megamenu\"");

        HttpResponse<String> checkIn = kioskTablet.post("/kiosk/visitors/check-in", Map.of(
                "_csrf", extractCsrf(visitorsPage.body()),
                "firstName", "Jordan",
                "lastName", "Parent",
                "visitorType", "guardian",
                "destination", "Main Office"));
        assertThat(checkIn.statusCode()).isEqualTo(302);

        HttpResponse<String> afterCheckIn = kioskTablet.get("/kiosk/visitors");
        assertThat(afterCheckIn.body()).contains("Jordan Parent");

        // 5. Remote pause immediately hides visitor data on the kiosk device
        kioskService.setLocked(ds, issued.station().id(), true);
        HttpResponse<String> paused = kioskTablet.get("/kiosk/visitors");
        assertThat(paused.statusCode()).isEqualTo(200);
        assertThat(paused.body())
                .contains("This kiosk station is paused")
                .doesNotContain("Jordan Parent");

        // 6. Resume + wrong exit PIN is rejected, right exit PIN unpairs cleanly
        kioskService.setLocked(ds, issued.station().id(), false);
        HttpResponse<String> resumed = kioskTablet.get("/kiosk/visitors");
        assertThat(resumed.body()).contains("Jordan Parent");

        HttpResponse<String> badPin = kioskTablet.post("/kiosk/unpair", Map.of(
                "_csrf", extractCsrf(resumed.body()),
                "exitPin", "9999"));
        assertThat(badPin.statusCode()).isEqualTo(302);
        assertThat(kioskTablet.cookies).containsKey(KioskStationController.DEVICE_COOKIE_NAME);

        HttpResponse<String> goodPin = kioskTablet.post("/kiosk/unpair", Map.of(
                "_csrf", extractCsrf(resumed.body()),
                "exitPin", "2468"));
        assertThat(goodPin.statusCode()).isEqualTo(302);
        assertThat(kioskTablet.cookies).doesNotContainKey(KioskStationController.DEVICE_COOKIE_NAME);
        assertThat(kioskTablet.get("/kiosk").body()).contains("Pair this kiosk station");
    }

    private static String extractCsrf(String html) {
        Matcher m = Pattern.compile("name=\"_csrf\"[^>]*value=\"([^\"]+)\"|value=\"([^\"]+)\"[^>]*name=\"_csrf\"")
                .matcher(html);
        assertThat(m.find()).as("CSRF hidden field present").isTrue();
        return m.group(1) != null ? m.group(1) : m.group(2);
    }

    private Browser signedIn(String email) throws Exception {
        Browser browser = new Browser();
        HttpResponse<String> signIn = browser.get("/sign-in");
        assertThat(signIn.statusCode()).isEqualTo(200);
        OTP_CODES.remove(email.toLowerCase(Locale.ROOT));
        HttpResponse<String> sent = browser.post("/sign-in/email",
                Map.of("_csrf", extractCsrf(signIn.body()), "email", email));
        assertThat(sent.statusCode()).isEqualTo(200);
        String code = OTP_CODES.get(email.toLowerCase(Locale.ROOT));
        assertThat(code).isNotBlank();
        HttpResponse<String> verified = browser.post("/sign-in/email/verify",
                Map.of("_csrf", extractCsrf(sent.body()), "email", email, "code", code));
        assertThat(verified.statusCode()).isIn(302, 303);
        return browser;
    }

    private final class Browser {
        private final HttpClient http = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();
        private final Map<String, String> cookies = new LinkedHashMap<>();
        private final String clientIp = "198.51.100." + (int) (Math.random() * 200 + 10);

        HttpResponse<String> get(String path) throws Exception {
            HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                    .header("X-Forwarded-Host", HOST)
                    .header("X-Forwarded-For", clientIp)
                    .GET();
            applyCookies(b);
            HttpResponse<String> resp = http.send(b.build(), HttpResponse.BodyHandlers.ofString());
            captureCookies(resp);
            return resp;
        }

        HttpResponse<String> post(String path, Map<String, String> form) throws Exception {
            StringBuilder body = new StringBuilder();
            for (Map.Entry<String, String> e : form.entrySet()) {
                if (!body.isEmpty()) body.append('&');
                body.append(URLEncoder.encode(e.getKey(), StandardCharsets.UTF_8))
                        .append('=')
                        .append(URLEncoder.encode(e.getValue(), StandardCharsets.UTF_8));
            }
            HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                    .header("X-Forwarded-Host", HOST)
                    .header("X-Forwarded-For", clientIp)
                    .header("Content-Type", "application/x-www-form-urlencoded")
                    .POST(HttpRequest.BodyPublishers.ofString(body.toString()));
            applyCookies(b);
            HttpResponse<String> resp = http.send(b.build(), HttpResponse.BodyHandlers.ofString());
            captureCookies(resp);
            return resp;
        }

        private void applyCookies(HttpRequest.Builder req) {
            if (!cookies.isEmpty()) {
                List<String> pairs = new ArrayList<>();
                cookies.forEach((k, v) -> pairs.add(k + "=" + v));
                req.header("Cookie", String.join("; ", pairs));
            }
        }

        private void captureCookies(HttpResponse<?> resp) {
            for (String setCookie : resp.headers().allValues("Set-Cookie")) {
                String pair = setCookie.split(";", 2)[0].trim();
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

    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration(excludeName = "org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration")
    @Import({
        HydrogenSecurityConfig.class,
        KioskSecurityConfig.class,
        HydrogenSessionConfig.class,
        SignInController.class,
        KioskStationService.class,
        KioskStationController.class,
        DistrictKioskAdminController.class,
        VisitorAccessService.class,
        VisitorService.class,
        SchoolDirectory.class,
        StudentScopeService.class,
        HomeReachService.class,
        ShellNavigation.class,
        UiShellRegistry.class,
        UiShellRepository.class,
        UiShellFilter.class,
        PrivacyBlurController.class,
        PrivacyBlurFilter.class,
        AccessLogWebConfig.class,
        AccessLogRepository.class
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
                    SharedSqlServer.jdbcUrl(dbOpsName), SharedSqlServer.username(), SharedSqlServer.password());
            return OpsDataSourceProvider.multi(ops);
        }

        @Bean
        TenantRegistry tenantRegistry() {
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
        TrustedProxyMatcher trustedProxyMatcher() {
            return new TrustedProxyMatcher(List.of("127.0.0.1/32", "::1/128"));
        }

        @Bean
        DistrictRoutingFilter districtRoutingFilter(TenantRegistry registry, TrustedProxyMatcher proxies) {
            return new DistrictRoutingFilter(registry, proxies);
        }

        @Bean
        OtpDelivery otpDelivery() {
            return (districtSlug, email, code) -> OTP_CODES.put(email.toLowerCase(Locale.ROOT), code);
        }
    }
}
