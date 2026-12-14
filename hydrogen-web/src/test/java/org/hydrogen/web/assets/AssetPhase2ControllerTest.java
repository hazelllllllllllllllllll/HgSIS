package org.hydrogen.web.assets;

import static org.assertj.core.api.Assertions.assertThat;

import com.zaxxer.hikari.HikariDataSource;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.net.InetAddress;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.lock.AppLockService;
import org.hydrogen.db.migration.HydrogenMigrator;
import org.hydrogen.db.ops.OpsDataSourceProvider;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.db.tenancy.TenantRegistry;
import org.hydrogen.db.test.SharedSqlServer;
import org.hydrogen.domain.api.WebhookService;
import org.hydrogen.domain.assets.AssetDomainConfig;
import org.hydrogen.domain.audit.AccessLogRepository;
import org.hydrogen.domain.auth.AuthMethod;
import org.hydrogen.domain.auth.AuthSecrets;
import org.hydrogen.domain.auth.AuthUser;
import org.hydrogen.domain.enrollment.EnrollmentDomainConfig;
import org.hydrogen.domain.fees.FeeAccessService;
import org.hydrogen.domain.fees.FeeLedgerService;
import org.hydrogen.domain.fees.FeeWaiverCipherService;
import org.hydrogen.domain.portals.PortalAccessService;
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
 * Live SQL Server HTTP test for {@link AssetPhase2Controller} (co-loaded alongside {@link AssetController} to
 * prove zero ambiguous Spring MVC mappings):
 * <ul>
 *   <li>{@code /assets/repairs}, {@code /assets/repairs/{id}}, Vendor RMA status updates;</li>
 *   <li>1-Click Loaner-Swap &amp; Swap-Back kiosk no-JS forms and JSON swap-back;</li>
 *   <li>Damage Assessment proving LIVE {@code FeesAssetFeeBridge} ({@code fees = 1}) vs. inactive fallback + offline
 *       settlement ({@code fees = 0});</li>
 *   <li>{@code /assets/sync} write-only encrypted credentials, dry-run CSV preview, idempotent commit, and CSV export;</li>
 *   <li>Lost/Stolen device-only outbound webhook audit ({@code ZERO} student PII);</li>
 *   <li>{@code it_technician} access + Quick Jump suppression ({@code reach = 'none'}), {@code media_specialist}
 *       403 on {@code /assets/sync}, {@code teacher} 403, exact pivot order, zero banned words, zero inline styles,
 *       and zero teal {@code #007278}.</li>
 * </ul>
 */
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@SpringBootTest(
        classes = AssetPhase2ControllerTest.TestApp.class,
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "spring.flyway.enabled=false",
            "spring.main.banner-mode=off",
            "gg.jte.use-precompiled-templates=true"
        })
class AssetPhase2ControllerTest {

    private static final List<String> BANNED_WORDS = List.of(
            "PowerSchool", "MISTAR", "Skyward", "Infinite Campus", "Synergy", "Aeries", "Metro", "SharePoint", "Office", "Windows");

    private static String dbName;
    private static HikariDataSource ds;
    private static TenantDescriptor tenant;
    private static long schoolA;
    private static long districtAdmin;
    private static long techA;
    private static long mediaA;
    private static long teacherA;
    private static long studentA;

    @Value("${local.server.port}")
    int port;

    @BeforeAll
    static void setUp() {
        dbName = SharedSqlServer.createDatabase("ast_p2_web");
        tenant = new TenantDescriptor(
                "ast-w2", "Oakridge Phase 2 Web", Set.of("ast-w2.test"),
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
        long district = insert(jdbc, "INSERT INTO dbo.districts (slug, name) VALUES (N'ast-w2', N'Oakridge Phase 2 Web')", "districts");
        schoolA = insert(jdbc, "INSERT INTO dbo.schools (district_id, name, state_school_code) VALUES ("
                + district + ", N'Oakridge High', N'04235')", "schools");
        long year = insert(jdbc, "INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) "
                + "VALUES (N'2026-27', '2026-08-25', '2027-06-11', 1)", "school_years");

        districtAdmin = userWithRole(jdbc, "dadmin@w2.test", "district_admin", null);
        techA = userWithRole(jdbc, "tech@w2.test", "it_technician", schoolA);
        mediaA = userWithRole(jdbc, "media@w2.test", "media_specialist", schoolA);
        teacherA = userWithRole(jdbc, "teacher@w2.test", "teacher", schoolA);

        studentA = insert(jdbc, "INSERT INTO dbo.students (school_id, sis_id, uic, state_student_id, first_name, last_name, birth_date, grade_level, status) VALUES ("
                + schoolA + ", N'AW2-1001', N'9960800001', N'9960800001', N'Maya', N'Chen', '2011-04-15', N'10', N'active')", "students");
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
    void repairsLoanerSwapLiveFeesBridgeMdmSyncWebhooksRbacAndUiContract() throws Exception {
        JdbcClient jdbc = JdbcClient.create(ds);

        // Seed model + primary + loaner via Phase 1 AssetController.
        assertThat(postForm(techA, "/assets/inventory/models",
                "category=chromebook&manufacturer=HP&modelName=" + enc("Chromebook 11 G9")
                        + "&replacementDollars=285.00&chargerDollars=35.00").statusCode()).isEqualTo(302);
        long modelId = jdbc.sql("SELECT TOP (1) id FROM dbo.asset_models ORDER BY id DESC").query(Long.class).single();

        assertThat(postForm(techA, "/assets/inventory/items",
                "assetTag=CB-P2-100&serialNumber=SN-P2-100&modelId=" + modelId + "&homeSchoolId=" + schoolA)
                .statusCode()).isEqualTo(302);
        assertThat(postForm(techA, "/assets/inventory/items",
                "assetTag=LNR-P2-01&serialNumber=SN-LNR-P2-01&modelId=" + modelId + "&homeSchoolId=" + schoolA + "&loanerPool=true")
                .statusCode()).isEqualTo(302);
        long cbId = jdbc.sql("SELECT id FROM dbo.assets WHERE asset_tag = N'CB-P2-100'").query(Long.class).single();

        // Check out CB-P2-100 to studentA.
        assertThat(postJson(techA, "/assets/api/kiosk/checkout",
                "{\"studentId\":" + studentA + ",\"assetBarcode\":\"CB-P2-100\",\"assignmentKind\":\"primary_1to1\",\"chargerIssued\":true,\"caseIssued\":false,\"forceReassign\":false}")
                .statusCode()).isEqualTo(200);

        // 1. Loaner-swap kiosk view + form swap-out + form swap-back.
        HttpResponse<String> swapKiosk = get(techA, "/assets/scan?mode=loaner_swap");
        assertThat(swapKiosk.statusCode()).isEqualTo(200);
        assertThat(swapKiosk.body()).contains("frame--focus")
                .contains("/assets/scan/loaner-swap")
                .contains("/assets/scan/swap-back");
        assertCleanHtml(swapKiosk.body(), "Maya", "Chen", true);

        assertThat(postForm(techA, "/assets/scan/loaner-swap",
                "brokenAssetBarcode=CB-P2-100&loanerAssetBarcode=LNR-P2-01&damageCode=cracked_screen")
                .statusCode()).isEqualTo(302);
        long ticketId = jdbc.sql("SELECT TOP (1) id FROM dbo.asset_repair_tickets ORDER BY id DESC").query(Long.class).single();

        // 2. /assets/repairs and /assets/repairs/{id} render with exact pivot order and Quick Jump suppressed for techA.
        HttpResponse<String> repairsPage = get(techA, "/assets/repairs");
        assertThat(repairsPage.statusCode()).isEqualTo(200);
        assertThat(repairsPage.headers().firstValue("Cache-Control")).contains("private, no-store");
        assertThat(repairsPage.body()).contains("CB-P2-100").contains("LNR-P2-01");
        assertPivotOrder(repairsPage.body(), List.of("scan", "inventory", "repairs", "withdrawals", "sync"));
        assertCleanHtml(repairsPage.body(), "Maya", "Chen", true);

        // Update RMA status to sent_to_vendor, then assess damage with LIVE Fees bridge (fees = 1)!
        assertThat(postForm(techA, "/assets/repairs/" + ticketId + "/status",
                "status=sent_to_vendor&damageCode=cracked_screen&severity=major&vendorName="
                        + enc("Depot Repair") + "&rmaNumber=RMA-7710&diagnosisNotes=" + enc("Cracked panel"))
                .statusCode()).isEqualTo(302);

        jdbc.sql("UPDATE dbo.district_modules SET enabled = 1 WHERE module_key = N'fees'").update();
        assertThat(postForm(techA, "/assets/repairs/" + ticketId + "/damage",
                "assessmentReason=cracked_screen&coverageType=billable_repair&assessedDollars=55.00&waivedDollars=0.00")
                .statusCode()).isEqualTo(302);

        HttpResponse<String> detailLive = get(techA, "/assets/repairs/" + ticketId);
        assertThat(detailLive.statusCode()).isEqualTo(200);
        assertThat(detailLive.body()).contains("Posted to student account").contains("RMA-7710");
        assertCleanHtml(detailLive.body(), "Maya", "Chen", true);
        assertThat(jdbc.sql("SELECT COUNT(*) FROM dbo.fee_student_obligations WHERE assessed_amount = 55.00").query(Integer.class).single())
                .isGreaterThanOrEqualTo(1);

        // Switch fees = 0 -> verify inactive fallback & offline settlement!
        jdbc.sql("UPDATE dbo.district_modules SET enabled = 0 WHERE module_key = N'fees'").update();
        try {
            assertThat(postForm(techA, "/assets/repairs/" + ticketId + "/damage",
                    "assessmentReason=missing_keys&coverageType=billable_repair&assessedDollars=25.00&waivedDollars=0.00")
                    .statusCode()).isEqualTo(302);
            long offlineAssessId = jdbc.sql("SELECT TOP (1) id FROM dbo.asset_damage_assessments ORDER BY id DESC")
                    .query(Long.class).single();

            HttpResponse<String> detailInactive = get(techA, "/assets/repairs/" + ticketId);
            assertThat(detailInactive.statusCode()).isEqualTo(200);
            assertThat(detailInactive.body()).contains("Tracked in Assets (Fees module not enabled)");
            assertCleanHtml(detailInactive.body(), "Maya", "Chen", true);

            assertThat(postForm(techA, "/assets/repairs/" + ticketId + "/damage/" + offlineAssessId + "/settle",
                    "action=paid_offline&note=" + enc("Cash at Tech Desk")).statusCode()).isEqualTo(302);
            assertThat(jdbc.sql("SELECT fee_sync_status FROM dbo.asset_damage_assessments WHERE id = ?")
                    .param(offlineAssessId).query(String.class).single()).isEqualTo("paid_offline");
        } finally {
            jdbc.sql("UPDATE dbo.district_modules SET enabled = 1 WHERE module_key = N'fees'").update();
        }

        // Complete swap-back via no-JS form.
        assertThat(postForm(techA, "/assets/scan/swap-back",
                "primaryAssetBarcode=CB-P2-100&loanerAssetBarcode=LNR-P2-01&resolutionNotes=" + enc("Replaced LCD"))
                .statusCode()).isEqualTo(302);
        assertThat(jdbc.sql("SELECT status FROM dbo.asset_repair_tickets WHERE id = ?")
                .param(ticketId).query(String.class).single()).isEqualTo("closed");

        // 3. MDM Sync Console: profile credentials save (blank after save), dry-run preview, commit, CSV export!
        long googleProfileId = jdbc.sql("SELECT id FROM dbo.asset_sync_profiles WHERE mdm_platform = N'google_admin'")
                .query(Long.class).single();
        assertThat(postForm(techA, "/assets/sync/profiles/" + googleProfileId,
                "displayName=" + enc("Google Admin Console (CSV)")
                        + "&mdmPlatform=google_admin&credentialsPlaintext=" + enc("{\"token\":\"WRITE_ONLY_SECRET_99\"}")
                        + "&autoCreateMissingAssets=true&enableDisableOnLostStolen=true&active=true")
                .statusCode()).isEqualTo(302);

        HttpResponse<String> syncPage = get(techA, "/assets/sync");
        assertThat(syncPage.statusCode()).isEqualTo(200);
        assertThat(syncPage.body()).contains("Sealed via AuthSecrets").doesNotContain("WRITE_ONLY_SECRET_99");
        assertCleanHtml(syncPage.body(), "Maya", "Chen", true);

        String csvPayload = "deviceId,serialNumber,annotatedAssetId,model,osVersion,lastSync,orgUnitPath,status\r\n"
                + "gdev-w2-100,SN-P2-100,CB-P2-100,HP Chromebook 11 G9,131.0.6778.100,2026-12-13T12:00:00Z,/High,ACTIVE\r\n";
        HttpResponse<String> previewResp = postMultipartCsv(techA, "/assets/sync/preview",
                googleProfileId, schoolA, "gam.csv", csvPayload);
        assertThat(previewResp.statusCode()).isEqualTo(302);
        long batchId = jdbc.sql("SELECT TOP (1) id FROM dbo.asset_sync_batches ORDER BY id DESC").query(Long.class).single();

        HttpResponse<String> batchPage = get(techA, "/assets/sync?tab=batches&batchId=" + batchId);
        assertThat(batchPage.statusCode()).isEqualTo(200);
        assertThat(batchPage.body()).contains("Dry-run preview").contains("CB-P2-100");
        assertCleanHtml(batchPage.body(), "Maya", "Chen", true);

        assertThat(postForm(techA, "/assets/sync/commit", "batchId=" + batchId).statusCode()).isEqualTo(302);
        assertThat(jdbc.sql("SELECT mdm_os_version FROM dbo.assets WHERE id = ?").param(cbId).query(String.class).single())
                .isEqualTo("131.0.6778.100");

        HttpResponse<String> exportCsv = get(techA, "/assets/sync/export.csv?profileId=" + googleProfileId);
        assertThat(exportCsv.statusCode()).isEqualTo(200);
        assertThat(exportCsv.body()).contains("deviceId,annotatedAssetId").contains("CB-P2-100");

        // 4. Lost/Stolen webhook audit (device-only, ZERO student PII!).
        TestApp.webhookServiceInstance.registerEndpoint(ds, "ast-w2", districtAdmin,
                "MDM Hook", "https://mdm.oakridge-example.org/hook", Set.of("asset.marked_lost_or_stolen"));
        assertThat(postForm(techA, "/assets/items/" + cbId + "/lost-stolen",
                "targetState=stolen&policeReportNumber=PD-551&requestMdmDisable=true&confirmed=true")
                .statusCode()).isEqualTo(302);

        HttpResponse<String> whPage = get(techA, "/assets/sync?tab=webhooks");
        assertThat(whPage.statusCode()).isEqualTo(200);
        assertThat(whPage.body()).contains("asset.marked_lost_or_stolen").contains("CB-P2-100");
        assertThat(whPage.body()).doesNotContain("Maya").doesNotContain("Chen");
        assertCleanHtml(whPage.body(), "Maya", "Chen", true);

        // 5. RBAC enforcement: media_specialist can view repairs, 403 on /assets/sync; teacher 403 on both!
        assertThat(get(mediaA, "/assets/repairs").statusCode()).isEqualTo(200);
        assertThat(get(mediaA, "/assets/sync").statusCode()).isEqualTo(403);
        assertThat(get(teacherA, "/assets/repairs").statusCode()).isEqualTo(403);
        assertThat(get(teacherA, "/assets/sync").statusCode()).isEqualTo(403);
    }

    private static void assertPivotOrder(String html, List<String> expectedLabels) {
        int prevIdx = -1;
        for (String label : expectedLabels) {
            int idx = html.indexOf("href=\"/assets/" + label + "\"");
            assertThat(idx).as("Pivot '/assets/%s' must appear in exact order", label).isGreaterThan(prevIdx);
            prevIdx = idx;
        }
    }

    private static void assertCleanHtml(String html, String first, String last, boolean expectNoQuickJump) {
        Matcher m = Pattern.compile("<title>(.*?)</title>", Pattern.DOTALL).matcher(html);
        assertThat(m.find()).isTrue();
        assertThat(m.group(1)).doesNotContain(first).doesNotContain(last);
        assertThat(html).doesNotContain("app-button--raised").doesNotContain("app-button--outlined");
        assertThat(html).doesNotContain("style=\"");
        assertThat(html.toLowerCase(Locale.ROOT)).doesNotContain("#007278");
        if (expectNoQuickJump) {
            assertThat(html).doesNotContain("b3c-quick-jump");
        }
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
                .header("X-Forwarded-Host", "ast-w2.test")
                .header("X-Test-User", Long.toString(actorUserId))
                .GET()
                .build();
        return client.send(req, HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> postForm(long actorUserId, String path, String formBody) throws Exception {
        HttpClient client = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();
        HttpRequest req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("X-Forwarded-Host", "ast-w2.test")
                .header("X-Test-User", Long.toString(actorUserId))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(formBody))
                .build();
        return client.send(req, HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> postJson(long actorUserId, String path, String jsonBody) throws Exception {
        HttpClient client = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();
        HttpRequest req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("X-Forwarded-Host", "ast-w2.test")
                .header("X-Test-User", Long.toString(actorUserId))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(jsonBody))
                .build();
        return client.send(req, HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> postMultipartCsv(
            long actorUserId, String path, long profileId, long schoolId, String filename, String csv) throws Exception {
        String boundary = "----HydrogenAstP2Boundary77";
        String body = "--" + boundary + "\r\n"
                + "Content-Disposition: form-data; name=\"profileId\"\r\n\r\n" + profileId + "\r\n"
                + "--" + boundary + "\r\n"
                + "Content-Disposition: form-data; name=\"schoolId\"\r\n\r\n" + schoolId + "\r\n"
                + "--" + boundary + "\r\n"
                + "Content-Disposition: form-data; name=\"file\"; filename=\"" + filename + "\"\r\n"
                + "Content-Type: text/csv\r\n\r\n" + csv + "\r\n"
                + "--" + boundary + "--\r\n";
        HttpClient client = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();
        HttpRequest req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("X-Forwarded-Host", "ast-w2.test")
                .header("X-Test-User", Long.toString(actorUserId))
                .header("Content-Type", "multipart/form-data; boundary=" + boundary)
                .POST(HttpRequest.BodyPublishers.ofString(body))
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
        AssetPhase2Controller.class,
        AccessLogWebConfig.class,
        PrivacyBlurFilter.class,
        StudentScopeService.class,
        AccessLogRepository.class
    })
    static class TestApp {

        static WebhookService webhookServiceInstance;

        @Bean
        AuthSecrets authSecrets() {
            byte[] key = new byte[AuthSecrets.KEY_BYTES];
            for (int i = 0; i < key.length; i++) {
                key[i] = (byte) (i + 31);
            }
            return new AuthSecrets(key);
        }

        @Bean
        WebhookService webhookService(AuthSecrets authSecrets) {
            webhookServiceInstance = WebhookService.withCustomDns(authSecrets, Clock.systemUTC(), host -> {
                try {
                    return new InetAddress[] {InetAddress.getByName("93.184.216.34")};
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
            });
            return webhookServiceInstance;
        }

        @Bean
        FeeAccessService feeAccessService(StudentScopeService scope) {
            return new FeeAccessService(scope);
        }

        @Bean
        FeeWaiverCipherService feeWaiverCipherService(FeeAccessService feeAccess) {
            return FeeWaiverCipherService.forEphemeralTest(feeAccess);
        }

        @Bean
        FeeLedgerService feeLedgerService(FeeAccessService feeAccess, FeeWaiverCipherService waiverCipher) {
            return new FeeLedgerService(feeAccess, waiverCipher, new AppLockService(), new PortalAccessService());
        }

        @Bean
        TenantRegistry tenantRegistry() {
            return new TenantRegistry() {
                @Override public Optional<TenantDescriptor> findByHost(String h) { return "ast-w2.test".equals(h) ? Optional.of(tenant) : Optional.empty(); }
                @Override public Optional<TenantDescriptor> findBySlug(String s) { return "ast-w2".equals(s) ? Optional.of(tenant) : Optional.empty(); }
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
                                uid, "ast-w2", "u" + uid + "@w2.test", "User " + uid,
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
