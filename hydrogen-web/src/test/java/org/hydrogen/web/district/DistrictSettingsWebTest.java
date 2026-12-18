package org.hydrogen.web.district;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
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
import org.hydrogen.domain.district.DistrictSettingsDomainConfig;
import org.hydrogen.domain.home.HomeReachService;
import org.hydrogen.domain.roles.StudentScopeService;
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

/** End-to-end web, CSRF, RBAC, live-branding, and UI hygiene tests for {@link DistrictSettingsController}. */
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@SpringBootTest(
        classes = DistrictSettingsWebTest.TestApp.class,
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "spring.flyway.enabled=false",
            "spring.main.banner-mode=off",
            "hydrogen.auth.session.secure-cookie=false",
            "hydrogen.auth.otp.max-per-email=100",
            "hydrogen.auth.otp.max-per-ip=200",
            "spring.autoconfigure.exclude=org.springframework.boot.session.jdbc.autoconfigure.JdbcSessionAutoConfiguration"
        })
class DistrictSettingsWebTest {

    private static final String HOST = "dist-settings.test";
    private static final String MASTER_KEY = Base64.getEncoder().encodeToString(
            "hydrogen-district-settings-web-k".getBytes(StandardCharsets.UTF_8));
    private static final Pattern CSRF_INPUT =
            Pattern.compile("name=\"_csrf\"\\s+value=\"([^\"]+)\"");
    private static final List<String> BANNED_WORDS = List.of(
            "powerschool", "mistar", "skyward", "infinite campus", "synergy",
            "aeries", "metro", "sharepoint", "office", "windows");

    private static String dbName;
    private static TenantDescriptor tenant;
    private static final ConcurrentHashMap<String, String> LAST_OTP = new ConcurrentHashMap<>();

    @Value("${local.server.port}")
    int port;

    @Autowired
    @Qualifier("requestMappingHandlerMapping")
    RequestMappingHandlerMapping handlerMapping;

    @BeforeAll
    static void setUpDatabase() throws Exception {
        dbName = SharedSqlServer.createDatabase("dist_settings_web");
        tenant = new TenantDescriptor(
                "oakridge",
                "Initial District",
                Set.of(HOST),
                SharedSqlServer.jdbcUrl(dbName),
                null,
                SharedSqlServer.username(),
                SharedSqlServer.password(),
                null,
                null,
                TenantDescriptor.STATUS_ACTIVE);
        DataSource ds = new DriverManagerDataSource(
                SharedSqlServer.jdbcUrl(dbName), SharedSqlServer.username(), SharedSqlServer.password());
        HydrogenMigrator migrator = new HydrogenMigrator();
        migrator.migrateAllDistricts(List.of(tenant), 1);
        migrator.migrateOps(ds);

        JdbcClient db = JdbcClient.create(ds);
        db.sql("INSERT INTO dbo.districts (slug, name) VALUES (N'oakridge', N'Initial District')").update();
        long distId = db.sql("SELECT TOP (1) id FROM dbo.districts ORDER BY id ASC").query(Long.class).single();
        db.sql("INSERT INTO dbo.schools (district_id, name, state_school_code) VALUES (?, N'Oakridge High', N'01101')")
                .param(distId).update();
        long schoolId = db.sql("SELECT TOP (1) id FROM dbo.schools ORDER BY id ASC").query(Long.class).single();
        db.sql("INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) VALUES (N'2026-27', '2026-08-25', '2027-06-12', 1)")
                .update();

        seedUser(db, "admin@oak.test", "Dana Admin", "district_admin", null);
        seedUser(db, "teacher@oak.test", "Morgan Teacher", "teacher", schoolId);
        // Allow email OTP sign-in for privileged test fixtures (V063 defaults require_mfa_for_privileged = 1).
        db.sql("UPDATE dbo.district_passkey_policies SET require_mfa_for_privileged = 0 WHERE id = 1").update();
    }

    private static void seedUser(JdbcClient db, String email, String name, String roleKey, Long schoolId) {
        db.sql("INSERT INTO dbo.users (email, display_name, status) VALUES (?, ?, N'active')")
                .params(email, name).update();
        long uid = db.sql("SELECT id FROM dbo.users WHERE email = ?").param(email).query(Long.class).single();
        long rid = db.sql("SELECT id FROM dbo.roles WHERE role_key = ?").param(roleKey).query(Long.class).single();
        if (schoolId == null) {
            db.sql("INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id, active) VALUES (?, ?, NULL, 1)")
                    .params(uid, rid).update();
        } else {
            db.sql("INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id, active) VALUES (?, ?, ?, 1)")
                    .params(uid, rid, schoolId).update();
        }
        db.sql("INSERT INTO dbo.auth_identities (user_id, provider, email) VALUES (?, N'email_otp', ?)")
                .params(uid, email).update();
    }

    @AfterAll
    static void tearDown() {
        SharedSqlServer.dropDatabaseQuietly(dbName);
    }

    @DynamicPropertySource
    static void registerProps(DynamicPropertyRegistry registry) {
        registry.add("hydrogen.auth.secret-key", () -> MASTER_KEY);
    }

    @Test
    void routeSweepPassesAndCssHasZeroTealOrBannedWords() throws Exception {
        AccessLogRouteSweep.assertNoViolations(handlerMapping);

        Path cssPath = Path.of("src/main/resources/static/css/district_settings.css");
        String css = Files.readString(cssPath, StandardCharsets.UTF_8).toLowerCase(Locale.ROOT);
        assertThat(css).doesNotContain("#007278", "#077568", "--ui-teal", "border-radius", "box-shadow", "gradient");
        for (String banned : BANNED_WORDS) {
            assertThat(css).doesNotContain(banned);
        }
    }

    @Test
    void endToEndDistrictProfileBrandingSchoolsCampusesAndModules() throws Exception {
        // 1. Unauthenticated denied (401 or redirect to /sign-in)
        SessionClient anon = new SessionClient(port);
        HttpResponse<String> unauth = anon.get("/district/settings");
        assertThat(unauth.statusCode()).isIn(302, 401);

        // 2. Teacher gets 403 Forbidden
        SessionClient teacher = signIn("teacher@oak.test");
        assertThat(teacher.get("/district/settings").statusCode()).isEqualTo(403);
        assertThat(teacher.get("/district/settings/schools").statusCode()).isEqualTo(403);
        assertThat(teacher.get("/district/settings/modules").statusCode()).isEqualTo(403);

        // 3. District admin loads profile, rejects teal, saves new name + indigo accent
        SessionClient admin = signIn("admin@oak.test");
        HttpResponse<String> profileGet = admin.get("/district/settings");
        assertThat(profileGet.statusCode()).isEqualTo(200);
        assertCleanHtml(profileGet.body());
        assertThat(profileGet.body()).contains("school-color--blue", "Initial District");

        String csrf = extractCsrf(profileGet.body());
        HttpResponse<String> tealTry = admin.postForm("/district/settings/profile", Map.of(
                "_csrf", csrf,
                "name", "Oakridge Public Schools",
                "accentColor", "teal",
                "timeZone", "America/Detroit"));
        assertThat(tealTry.statusCode()).isEqualTo(422);
        assertThat(tealTry.body()).contains("reserved exclusively for Tier-3");

        HttpResponse<String> saveOk = admin.postForm("/district/settings/profile", Map.of(
                "_csrf", extractCsrf(tealTry.body()),
                "name", "Oakridge Public Schools",
                "shortName", "Oakridge Schools",
                "stateDistrictCode", "82010",
                "accentColor", "indigo",
                "timeZone", "America/Detroit",
                "city", "Ann Arbor",
                "stateCode", "MI",
                "websiteUrl", "https://oakridge.example"));
        assertThat(saveOk.statusCode()).isEqualTo(303);

        // Live branding & renamed district immediately appear on app pages AND /sign-in!
        HttpResponse<String> reloaded = admin.get("/district/settings");
        assertThat(reloaded.statusCode()).isEqualTo(200);
        assertThat(reloaded.body()).contains("school-color--indigo", "Oakridge Schools", "82010");

        HttpResponse<String> signInPage = new SessionClient(port).get("/sign-in");
        assertThat(signInPage.statusCode()).isEqualTo(200);
        assertThat(signInPage.body()).contains("school-color--indigo", "Oakridge Schools");

        // 4. Schools & Campuses CRUD + archive guard
        HttpResponse<String> schoolsGet = admin.get("/district/settings/schools");
        assertThat(schoolsGet.statusCode()).isEqualTo(200);
        assertCleanHtml(schoolsGet.body());
        String sCsrf = extractCsrf(schoolsGet.body());

        HttpResponse<String> campusCreate = admin.postForm("/district/settings/campuses", Map.of(
                "_csrf", sCsrf,
                "name", "North Campus",
                "passingMinutes", "6",
                "tsdlReportingMode", "single_entry_pepe"));
        assertThat(campusCreate.statusCode()).isEqualTo(303);

        HttpResponse<String> schoolCreate = admin.postForm("/district/settings/schools", Map.of(
                "_csrf", sCsrf,
                "name", "Oakridge Elementary",
                "entityType", "lea_school",
                "stateSchoolCode", "01102"));
        assertThat(schoolCreate.statusCode()).isEqualTo(303);

        HttpResponse<String> schoolsAfter = admin.get("/district/settings/schools");
        assertThat(schoolsAfter.body()).contains("North Campus", "Oakridge Elementary", "01102");

        // 5. Module switches toggle
        HttpResponse<String> modsGet = admin.get("/district/settings/modules");
        assertThat(modsGet.statusCode()).isEqualTo(200);
        assertCleanHtml(modsGet.body());
        String mCsrf = extractCsrf(modsGet.body());

        HttpResponse<String> modOn = admin.postForm("/district/settings/modules/county_hub/toggle", Map.of(
                "_csrf", mCsrf,
                "enabled", "true"));
        assertThat(modOn.statusCode()).isEqualTo(303);
    }

    private static void assertCleanHtml(String html) {
        assertThat(html).doesNotContain("style=\"");
        String lower = html.toLowerCase(Locale.ROOT);
        for (String banned : BANNED_WORDS) {
            assertThat(lower).doesNotContain(banned);
        }
    }

    private static String extractCsrf(String html) {
        Matcher m = CSRF_INPUT.matcher(html);
        assertThat(m.find()).as("CSRF hidden input present").isTrue();
        return m.group(1);
    }

    private SessionClient signIn(String email) throws Exception {
        SessionClient client = new SessionClient(port);
        HttpResponse<String> page = client.get("/sign-in");
        String csrf = extractCsrf(page.body());
        LAST_OTP.remove(email.toLowerCase(Locale.ROOT));
        HttpResponse<String> reqOtp = client.postForm("/sign-in/email", Map.of("_csrf", csrf, "email", email));
        assertThat(reqOtp.statusCode()).isIn(200, 302, 303);
        String code = LAST_OTP.get(email.toLowerCase(Locale.ROOT));
        assertThat(code).isNotBlank();
        HttpResponse<String> codePage = client.get("/sign-in?step=code&email=" + URLEncoder.encode(email, StandardCharsets.UTF_8));
        String csrf2 = extractCsrf(codePage.body());
        HttpResponse<String> verify = client.postForm("/sign-in/email/verify",
                Map.of("_csrf", csrf2, "email", email, "code", code));
        assertThat(verify.statusCode()).isIn(302, 303);
        return client;
    }

    private static final class SessionClient {
        private final int port;
        private final HttpClient http = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();
        private final Map<String, String> cookies = new LinkedHashMap<>();

        SessionClient(int port) {
            this.port = port;
        }

        HttpResponse<String> get(String path) throws Exception {
            HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                    .header("X-Forwarded-Host", HOST)
                    .GET();
            applyCookies(b);
            HttpResponse<String> resp = http.send(b.build(), HttpResponse.BodyHandlers.ofString());
            captureCookies(resp);
            return resp;
        }

        HttpResponse<String> postForm(String path, Map<String, String> params) throws Exception {
            StringBuilder form = new StringBuilder();
            for (var e : params.entrySet()) {
                if (!form.isEmpty()) {
                    form.append('&');
                }
                form.append(URLEncoder.encode(e.getKey(), StandardCharsets.UTF_8))
                        .append('=')
                        .append(URLEncoder.encode(e.getValue(), StandardCharsets.UTF_8));
            }
            HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                    .header("X-Forwarded-Host", HOST)
                    .header("Content-Type", "application/x-www-form-urlencoded")
                    .POST(HttpRequest.BodyPublishers.ofString(form.toString()));
            applyCookies(b);
            HttpResponse<String> resp = http.send(b.build(), HttpResponse.BodyHandlers.ofString());
            captureCookies(resp);
            return resp;
        }

        private void applyCookies(HttpRequest.Builder b) {
            if (!cookies.isEmpty()) {
                StringBuilder sb = new StringBuilder();
                for (var e : cookies.entrySet()) {
                    if (!sb.isEmpty()) {
                        sb.append("; ");
                    }
                    sb.append(e.getKey()).append('=').append(e.getValue());
                }
                b.header("Cookie", sb.toString());
            }
        }

        private void captureCookies(HttpResponse<?> resp) {
            for (String header : resp.headers().allValues("Set-Cookie")) {
                String pair = header.split(";", 2)[0];
                int eq = pair.indexOf('=');
                if (eq > 0) {
                    cookies.put(pair.substring(0, eq).trim(), pair.substring(eq + 1).trim());
                }
            }
        }
    }

    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration(excludeName = "org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration")
    @Import({
        HydrogenSecurityConfig.class,
        HydrogenSessionConfig.class,
        AccessLogWebConfig.class,
        DistrictSettingsDomainConfig.class,
        DistrictSettingsController.class,
        SignInController.class,
        PrivacyBlurFilter.class,
        PrivacyBlurController.class,
        UiShellRegistry.class,
        UiShellRepository.class,
        ShellNavigation.class,
        UiShellFilter.class
    })
    static class TestApp {
        @Bean(destroyMethod = "close")
        TenantPoolManager tenantPoolManager() {
            return new TenantPoolManager(10, 4);
        }

        @Bean
        TenantRegistry tenantRegistry() {
            return new TenantRegistry() {
                @Override
                public Optional<TenantDescriptor> findByHost(String normalizedHost) {
                    return HOST.equalsIgnoreCase(normalizedHost) ? Optional.of(tenant) : Optional.empty();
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
        OpsDataSourceProvider opsDataSourceProvider(TenantPoolManager pools) {
            return OpsDataSourceProvider.single(pools, tenant);
        }

        @Bean
        TrustedProxyMatcher trustedProxyMatcher() {
            return new TrustedProxyMatcher(List.of("127.0.0.1/32", "::1/128"));
        }

        @Bean
        DistrictRoutingFilter districtRoutingFilter(TenantRegistry registry, TrustedProxyMatcher proxies) {
            return new DistrictRoutingFilter(registry, proxies, false);
        }

        @Bean
        AccessLogRepository accessLogRepository() {
            return new AccessLogRepository();
        }

        @Bean
        StudentScopeService studentScopeService() {
            return new StudentScopeService();
        }

        @Bean
        HomeReachService homeReachService(StudentScopeService studentScopeService) {
            return new HomeReachService(studentScopeService);
        }

        @Bean
        OtpDelivery otpDelivery() {
            return (slug, email, code) -> LAST_OTP.put(email.toLowerCase(Locale.ROOT), code);
        }
    }
}
