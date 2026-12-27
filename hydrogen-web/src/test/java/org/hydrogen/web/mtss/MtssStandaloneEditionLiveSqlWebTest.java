package org.hydrogen.web.mtss;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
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
import org.hydrogen.db.lock.AppLockService;
import org.hydrogen.db.migration.HydrogenMigrator;
import org.hydrogen.db.ops.OpsDataSourceProvider;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.db.tenancy.TenantRegistry;
import org.hydrogen.db.test.SharedSqlServer;
import org.hydrogen.domain.audit.AccessLogRepository;
import org.hydrogen.domain.auth.OtpDelivery;
import org.hydrogen.domain.counseling.CounselingAccessService;
import org.hydrogen.domain.counseling.CounselingCaseloadService;
import org.hydrogen.domain.counseling.CounselingDomainConfig;
import org.hydrogen.domain.counseling.EwsCalculationService;
import org.hydrogen.domain.counseling.MtssGroupModels;
import org.hydrogen.domain.counseling.MtssGroupService;
import org.hydrogen.domain.counseling.MtssInterventionService;
import org.hydrogen.domain.district.DistrictSettingsModels;
import org.hydrogen.domain.district.DistrictSettingsService;
import org.hydrogen.domain.enrollment.SchoolDirectory;
import org.hydrogen.domain.home.HomeReachService;
import org.hydrogen.domain.home.StaffTodayService;
import org.hydrogen.domain.home.TeacherNowService;
import org.hydrogen.domain.home.TodoEngine;
import org.hydrogen.domain.mtss.MtssHomeService;
import org.hydrogen.domain.mtss.MtssInboundSyncService;
import org.hydrogen.domain.mtss.MtssSyncModels;
import org.hydrogen.domain.roles.StudentScopeService;
import org.hydrogen.web.audit.AccessLogRouteSweep;
import org.hydrogen.web.audit.AccessLogWebConfig;
import org.hydrogen.web.counseling.MtssGroupController;
import org.hydrogen.web.district.DistrictSettingsController;
import org.hydrogen.web.home.HomeController;
import org.hydrogen.web.security.HydrogenSecurityConfig;
import org.hydrogen.web.security.HydrogenSessionConfig;
import org.hydrogen.web.security.SignInController;
import org.hydrogen.web.tenancy.DistrictRoutingFilter;
import org.hydrogen.web.tenancy.TrustedProxyMatcher;
import org.hydrogen.web.ui.PrivacyBlurController;
import org.hydrogen.web.ui.PrivacyBlurFilter;
import org.hydrogen.web.ui.shell.ShellNavigation;
import org.hydrogen.web.ui.shell.UiShellCache;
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
 * End-to-end live SQL Server + Spring Security + JTE integration tests for V097 Hydrogen MTSS Standalone Edition:
 * edition toggle, Hydrogen MTSS branding + Command Home + 5-area menu, small-group 20-second session & probe logging,
 * universal inbound CSV sync (dry-run & commit), RBAC, and {@link AccessLogRouteSweep}.
 */
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@SpringBootTest(
        classes = MtssStandaloneEditionLiveSqlWebTest.TestApp.class,
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "spring.flyway.enabled=false",
            "spring.main.banner-mode=off",
            "hydrogen.auth.session.secure-cookie=false",
            "hydrogen.auth.otp.max-per-email=100",
            "hydrogen.auth.otp.max-per-ip=200",
            "hydrogen.counseling.confidential-notes.kek=aHlkcm9nZW4tbXRzcy10ZXN0LWtlay0zMmJ5dGVzMDA=",
            "spring.autoconfigure.exclude=org.springframework.boot.session.jdbc.autoconfigure.JdbcSessionAutoConfiguration"
        })
class MtssStandaloneEditionLiveSqlWebTest {

    private static final String HOST = "mtss-web.test";
    private static final String MASTER_KEY = Base64.getEncoder().encodeToString(
            "hydrogen-mtss-web-test-key-00032".getBytes(StandardCharsets.UTF_8));
    private static final Map<String, String> OTP_CODES = new ConcurrentHashMap<>();

    private static String dbName;
    private static String dbOpsName;
    private static TenantDescriptor tenant;
    private static TenantPoolManager testPools;
    private static long schoolId;
    private static long schoolYearId;
    private static long adminUserId;
    private static long studentId;
    private static long mtssPlanId;

    @Value("${local.server.port}")
    int port;

    @Autowired
    @Qualifier("requestMappingHandlerMapping")
    RequestMappingHandlerMapping handlerMapping;

    @Autowired
    MtssGroupService groupService;

    @Autowired
    MtssInboundSyncService syncService;

    @BeforeAll
    static void initDb() {
        dbName = SharedSqlServer.createDatabase("mtss_web");
        dbOpsName = SharedSqlServer.createDatabase("mtss_web_ops");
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
        db.sql("INSERT INTO dbo.schools (district_id, name, state_school_code) VALUES (?, N'Oakridge Elementary', N'05401')")
                .param(distId).update();
        schoolId = db.sql("SELECT TOP (1) id FROM dbo.schools ORDER BY id ASC").query(Long.class).single();
        db.sql("INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) VALUES (N'2026-27', '2026-08-25', '2027-06-12', 1)")
                .update();
        schoolYearId = db.sql("SELECT TOP (1) id FROM dbo.school_years ORDER BY id ASC").query(Long.class).single();
        db.sql("UPDATE dbo.district_passkey_policies SET require_mfa_for_privileged = 0").update();
        db.sql("UPDATE dbo.district_modules SET enabled = 1 WHERE module_key = N'counseling'").update();

        adminUserId = seedUser(db, "admin@mtss.test", "Dana Admin", "district_admin", null);
        seedUser(db, "teacher@mtss.test", "Alex Teacher", "teacher", schoolId);

        db.sql("""
                INSERT INTO dbo.students (sis_id, school_id, first_name, last_name, birth_date, grade_level, status)
                VALUES (N'S-1001', ?, N'Maya', N'Patel', '2017-04-12', N'03', N'active')
                """).param(schoolId).update();
        studentId = db.sql("SELECT TOP (1) id FROM dbo.students WHERE sis_id = N'S-1001'").query(Long.class).single();
        db.sql("""
                INSERT INTO dbo.enrollments (student_id, school_id, start_date, status)
                VALUES (?, ?, '2026-09-01', N'active')
                """).params(studentId, schoolId).update();

        db.sql("""
                INSERT INTO dbo.mtss_intervention_plans (
                    student_id, school_id, school_year_id, tier, domain, status,
                    goal_statement, strategy_summary, metric_name, metric_unit,
                    baseline_score, target_score, monitoring_cadence_days, starts_on, target_end_on, lead_user_id
                ) VALUES (
                    ?, ?, ?, N'tier_2', N'reading_irip', N'active',
                    N'Increase oral reading fluency to 95 WCPM', N'Small-group phonics 3x/week',
                    N'ORF', N'WCPM', 62.00, 95.00, 14, '2026-09-15', '2027-05-15', ?
                )
                """).params(studentId, schoolId, schoolYearId, adminUserId).update();
        mtssPlanId = db.sql("SELECT TOP (1) id FROM dbo.mtss_intervention_plans ORDER BY id DESC").query(Long.class).single();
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
    void mtssStandaloneEditionGroupsAndInboundSyncWorkEndToEnd() throws Exception {
        AccessLogRouteSweep.assertNoViolations(handlerMapping);

        // 1. RBAC on /district/mtss-sync: teacher gets 403, admin gets 200
        Browser teacher = signedIn("teacher@mtss.test");
        assertThat(teacher.get("/district/mtss-sync").statusCode()).isEqualTo(403);

        Browser admin = signedIn("admin@mtss.test");
        HttpResponse<String> syncPage = admin.get("/district/mtss-sync");
        assertThat(syncPage.statusCode()).isEqualTo(200);
        assertThat(syncPage.headers().firstValue("Cache-Control")).hasValue("private, no-store");
        assertThat(syncPage.body())
                .contains("sis-admin-nav")
                .contains("NWEA MAP Growth Screener CSV");

        // Sample CSV template download
        HttpResponse<String> sampleCsv = admin.get("/district/mtss-sync/templates/screener_nwea.csv");
        assertThat(sampleCsv.statusCode()).isEqualTo(200);
        assertThat(sampleCsv.body()).contains("sis_id");

        // 2. Inbound CSV Sync: dry-run preview + committed screener import
        DataSource ds = testPools.primaryFor(tenant);
        String nweaCsv = "sis_id,test_date,subject,rit_score,percentile\nS-1001,2026-10-15,Reading,198,42\n";
        MtssSyncModels.SyncPreviewResult dry = syncService.runCsvImport(
                ds, adminUserId, MtssSyncModels.SyncSourceKind.SCREENER_NWEA, "fall_nwea.csv",
                new java.io.ByteArrayInputStream(nweaCsv.getBytes(StandardCharsets.UTF_8)),
                true, false, schoolId);
        assertThat(dry.dryRun()).isTrue();
        assertThat(dry.rowsMatched()).isEqualTo(1);
        assertThat(dry.rowsUpserted()).isEqualTo(0);

        MtssSyncModels.SyncPreviewResult committed = syncService.runCsvImport(
                ds, adminUserId, MtssSyncModels.SyncSourceKind.SCREENER_NWEA, "fall_nwea.csv",
                new java.io.ByteArrayInputStream(nweaCsv.getBytes(StandardCharsets.UTF_8)),
                false, true, schoolId);
        assertThat(committed.dryRun()).isFalse();
        assertThat(committed.rowsMatched()).isEqualTo(1);
        assertThat(committed.rowsUpserted()).isEqualTo(1);

        // 2b. Opening /counseling/mtss/groups with no schoolId and 0 groups renders 200 cleanly (no NPE)
        HttpResponse<String> emptyGroupsPage = admin.get("/counseling/mtss/groups");
        assertThat(emptyGroupsPage.statusCode()).isEqualTo(200);
        assertThat(emptyGroupsPage.body()).contains("Intervention groups");

        // 3. Small-Group Intervention + 20-Second Bulk Session & Progress Probe Logger
        long groupId = groupService.createGroup(
                ds, adminUserId, schoolId, "Grade 3 Phonics Group", "tier_2", "reading_irip",
                "Mon/Wed/Fri 10:15", "Room 108", 30, adminUserId);
        groupService.addMember(ds, adminUserId, groupId, mtssPlanId);

        MtssGroupModels.LogGroupSessionResult logRes = groupService.logGroupSession(
                ds, adminUserId, groupId, LocalDate.of(2026, 10, 20), 30,
                "Decodable fluency drills",
                List.of(new MtssGroupModels.MemberSessionEntry(
                        mtssPlanId, "present", new BigDecimal("74.50"), "Strong vowel-team blending")));
        assertThat(logRes.fidelityRowsWritten()).isEqualTo(1);
        assertThat(logRes.probeRowsWritten()).isEqualTo(1);

        HttpResponse<String> groupsPage = admin.get("/counseling/mtss/groups?schoolId=" + schoolId + "&groupId=" + groupId);
        assertThat(groupsPage.statusCode()).isEqualTo(200);
        assertThat(groupsPage.body())
                .contains("Grade 3 Phonics Group")
                .contains("74.50");

        // 4. Switch district to Hydrogen MTSS Standalone Edition via District Settings
        HttpResponse<String> profilePage = admin.get("/district/settings");
        assertThat(profilePage.statusCode()).isEqualTo(200);
        assertThat(profilePage.body()).contains("mtss_standalone");

        Map<String, String> saveForm = new LinkedHashMap<>();
        saveForm.put("_csrf", extractCsrf(profilePage.body()));
        saveForm.put("name", "Oakridge Public Schools");
        saveForm.put("shortName", "Oakridge");
        saveForm.put("stateDistrictCode", "82099");
        saveForm.put("accentColor", "blue");
        saveForm.put("timeZone", "America/Detroit");
        saveForm.put("productEdition", DistrictSettingsModels.EDITION_MTSS_STANDALONE);
        saveForm.put("hostSisLabel", "District SIS Nightly Feed");
        HttpResponse<String> saved = admin.post("/district/settings/profile", saveForm);
        assertThat(saved.statusCode()).isIn(302, 303);

        // 5. Verify /home now renders dedicated Hydrogen MTSS Command Home with focused branding & zero SIS clutter
        HttpResponse<String> mtssHome = admin.get("/home");
        assertThat(mtssHome.statusCode()).isEqualTo(200);
        assertThat(mtssHome.body())
                .contains("MTSS Command Home")
                .doesNotContain("Hydrogen MTSS")
                .doesNotContain("Hydrogen SIS")
                .contains("Grade 3 Phonics Group")
                .contains("District SIS Nightly Feed")
                .contains("/counseling/mtss/groups")
                .contains("/district/mtss-sync");

        // 6. Verify District Settings sidebar & Enabled Features in MTSS mode omit full-SIS clutter
        HttpResponse<String> mtssSettings = admin.get("/district/settings");
        assertThat(mtssSettings.statusCode()).isEqualTo(200);
        assertThat(mtssSettings.body())
                .contains("Data Sync Hub")
                .contains("Profile + branding")
                .doesNotContain("Attendance codes")
                .doesNotContain("Grading scales + periods")
                .doesNotContain("Kiosk stations")
                .doesNotContain("Historical migration");

        HttpResponse<String> mtssModules = admin.get("/district/settings/modules");
        assertThat(mtssModules.statusCode()).isEqualTo(200);
        assertThat(mtssModules.body())
                .contains("MTSS Standalone mode")
                .doesNotContain("Hydrogen MTSS")
                .contains("MTSS, Early Warning &amp; Roster Sync")
                .contains("Counseling Caseloads")
                .doesNotContain("Cafeteria POS")
                .doesNotContain("Transportation &amp; Live Dismissal");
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
        HydrogenSessionConfig.class,
        SignInController.class,
        CounselingDomainConfig.class,
        AppLockService.class,
        DistrictSettingsService.class,
        DistrictSettingsController.class,
        MtssHomeService.class,
        MtssGroupService.class,
        MtssGroupController.class,
        MtssInboundSyncService.class,
        MtssSyncController.class,
        HomeController.class,
        TeacherNowService.class,
        StaffTodayService.class,
        TodoEngine.class,
        SchoolDirectory.class,
        StudentScopeService.class,
        HomeReachService.class,
        ShellNavigation.class,
        UiShellCache.class,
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
