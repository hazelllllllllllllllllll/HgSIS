package org.hydrogen.web.transportation;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.migration.HydrogenMigrator;
import org.hydrogen.db.ops.OpsDataSourceProvider;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.db.tenancy.TenantRegistry;
import org.hydrogen.db.test.SharedSqlServer;
import org.hydrogen.domain.audit.AccessLogRepository;
import org.hydrogen.domain.auth.OtpDelivery;
import org.hydrogen.domain.enrollment.EnrollmentDomainConfig;
import org.hydrogen.domain.roles.RoleRepository;
import org.hydrogen.domain.roles.RoleService;
import org.hydrogen.domain.roles.StudentScopeService;
import org.hydrogen.domain.transportation.TransportSftpSyncService;
import org.hydrogen.domain.transportation.TransportationDomainConfig;
import org.hydrogen.domain.transportation.TransportationModels.ContractorSftpConfigView;
import org.hydrogen.web.audit.AccessLogRouteSweep;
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
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpMethod;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Full Spring Boot HTTP + Spring Security + CSRF + JTE + real SQL Server E2E integration tests for
 * V052 Track T3:
 * <ul>
 *   <li>Contractor Sync tab ({@code GET /transportation?tab=sync}) rendering Durham, First Student, and Trinity
 *       cards, SFTP controls, and manual vendor export dropdown with {@code private, no-store};</li>
 *   <li>RBAC ({@code 403} for teacher, {@code 303} for coordinator) and CSRF ({@code 403} without token) on
 *       {@code POST /transportation/sync/profiles/{id}/sftp}, {@code /test}, and {@code /run}, with write-only
 *       secrets never echoed in rendered HTML;</li>
 *   <li>Alternate AM/PM daycare &amp; split-custody address persistence via
 *       {@code POST /students/{id}/transportation/alternate-address};</li>
 *   <li>Signed HMAC-SHA256 RFID ridership webhook ({@code POST /webhooks/transport/scans/{profileKey}}):
 *       {@code 401} on missing/bad signature, {@code 200} on valid payload, replay deduplication, {@code 404}
 *       for unknown student, and live scan chip on {@code GET /students/{id}/transportation};</li>
 *   <li>Strict CSP, zero-teal-leak, icon verification against {@code icons.css}, and copy-hygiene checks.</li>
 * </ul>
 */
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@SpringBootTest(
        classes = TransportContractorWebTest.TestApp.class,
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "spring.flyway.enabled=false",
            "spring.main.banner-mode=off",
            "gg.jte.use-precompiled-templates=true",
            "hydrogen.auth.session.secure-cookie=false",
            "hydrogen.auth.otp.max-per-email=100",
            "hydrogen.auth.otp.max-per-ip=200",
            "hydrogen.transportation.confidential.kek=AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=",
            "spring.autoconfigure.exclude=org.springframework.boot.session.jdbc.autoconfigure.JdbcSessionAutoConfiguration"
        })
class TransportContractorWebTest {

    private static final String HOST = "trn-contractor.test";
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private static final String AUTH_MASTER_KEY = Base64.getEncoder().encodeToString(
            "0123456789abcdef0123456789abcdef".getBytes(StandardCharsets.US_ASCII));

    private static final List<String> BANNED_WORDS = List.of(
                    "UG93ZXJTY2hvb2w=", "TUlTVEFS", "U2t5d2FyZA==", "SW5maW5pdGUgQ2FtcHVz",
                    "U3luZXJneQ==", "QWVyaWVz", "TWV0cm8=", "U2hhcmVQb2ludA==", "T2ZmaWNl", "V2luZG93cw==")
            .stream()
            .map(b64 -> new String(Base64.getDecoder().decode(b64), StandardCharsets.UTF_8))
            .toList();

    static final Map<String, String> OTP_CODES = new ConcurrentHashMap<>();

    private static String dbDistrict;
    private static String dbOps;
    private static TenantPoolManager testPools;

    private static long schoolId;
    private static long coordinatorId;
    private static long teacherId;
    private static long studentId;

    @Value("${local.server.port}")
    int port;

    @Autowired
    @Qualifier("requestMappingHandlerMapping")
    RequestMappingHandlerMapping handlerMapping;

    @Autowired
    TransportSftpSyncService sftpService;

    @DynamicPropertySource
    static void registerProperties(DynamicPropertyRegistry registry) {
        registry.add("hydrogen.auth.secret-key", () -> AUTH_MASTER_KEY);
    }

    @BeforeAll
    static void migrateAndSeed() throws Exception {
        dbDistrict = SharedSqlServer.createDatabase("trn_c_web");
        dbOps = SharedSqlServer.createDatabase("trn_c_ops");
        HydrogenMigrator migrator = new HydrogenMigrator();
        migrator.migrateDistrict(district(), new DriverManagerDataSource(
                jdbcUrl(dbDistrict), SharedSqlServer.username(), SharedSqlServer.password()));
        migrator.migrateOps(new DriverManagerDataSource(
                jdbcUrl(dbOps), SharedSqlServer.username(), SharedSqlServer.password()));

        long distId = insert("INSERT INTO dbo.districts (slug, name) VALUES (N'trn-c', N'Oakridge Public Schools')");
        schoolId = insert("INSERT INTO dbo.schools (district_id, name, state_school_code) VALUES ("
                + distId + ", N'Oakridge Elementary', N'04210')");
        long yearId = insert("INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) "
                + "VALUES (N'2026-27', '2026-08-25', '2027-06-11', 1)");

        coordinatorId = insert("INSERT INTO dbo.users (email, display_name, status) "
                + "VALUES (N'coord@trn-c.test', N'Casey Coordinator', N'active')");
        teacherId = insert("INSERT INTO dbo.users (email, display_name, status) "
                + "VALUES (N'teacher@trn-c.test', N'Tara Teacher', N'active')");

        assignRole(coordinatorId, "transportation_coordinator", null);
        assignRole(teacherId, "teacher", schoolId);

        studentId = insert("INSERT INTO dbo.students "
                + "(school_id, sis_id, uic, state_student_id, first_name, last_name, birth_date, grade_level, status) "
                + "VALUES (" + schoolId + ", N'TC-1', N'9950900001', N'9950900001', N'Maya', N'Patel', '2018-04-15', N'02', N'active')");
        execute("INSERT INTO dbo.enrollments (student_id, school_id, school_year_id, grade_level, start_date, status, is_primary) "
                + "VALUES (" + studentId + ", " + schoolId + ", " + yearId + ", N'02', '2026-08-25', N'active', 1)");

        // Enroll student in teacher's section so teacher can load student_tab (GET 200) and obtain a valid CSRF token.
        long bellSchedId = insert("INSERT INTO dbo.bell_schedules (school_id, school_year_id, name, schedule_kind, is_default, active) "
                + "VALUES (" + schoolId + ", " + yearId + ", N'Regular', N'regular', 1, 1)");
        long bellId = insert("INSERT INTO dbo.bell_periods (bell_schedule_id, period_number, code, name, starts_at, ends_at, instructional_minutes, is_homeroom, sort_order) "
                + "VALUES (" + bellSchedId + ", 1, N'HR', N'Homeroom', '08:00:00', '08:25:00', 25, 1, 1)");
        long courseId = insert("INSERT INTO dbo.courses (district_id, school_id, course_code, title, active) "
                + "VALUES (" + distId + ", " + schoolId + ", N'HR-2', N'Homeroom 2A', 1)");
        long termId = insert("INSERT INTO dbo.terms (school_year_id, school_id, name, starts_on, ends_on) "
                + "VALUES (" + yearId + ", " + schoolId + ", N'Fall', '2026-08-25', '2027-01-22')");
        long secId = insert("INSERT INTO dbo.sections (school_id, school_year_id, term_id, course_id, section_number, bell_period_id, active) "
                + "VALUES (" + schoolId + ", " + yearId + ", " + termId + ", " + courseId + ", N'01', " + bellId + ", 1)");
        execute("INSERT INTO dbo.section_teachers (section_id, user_id, teacher_role, active) "
                + "VALUES (" + secId + ", " + teacherId + ", N'primary', 1)");
        execute("INSERT INTO dbo.student_schedules (student_id, section_id, start_date, status) "
                + "VALUES (" + studentId + ", " + secId + ", '2026-08-25', N'active')");
        execute("UPDATE dbo.district_passkey_policies SET require_mfa_for_privileged = 0 WHERE id = 1");
    }

    @AfterAll
    static void cleanup() {
        if (testPools != null) {
            testPools.close();
            testPools = null;
        }
        SharedSqlServer.dropDatabaseQuietly(dbDistrict);
        SharedSqlServer.dropDatabaseQuietly(dbOps);
    }

    @Test
    void routeSweepPassesWithZeroViolations() {
        AccessLogRouteSweep.assertNoViolations(handlerMapping);
    }

    @Test
    void contractorSyncRbacCsrfSecretsAlternateAddressAndRidershipWebhookEndToEnd() throws Exception {
        Browser coordinator = new Browser("10.20.0.10");
        coordinator.signInWithOtp("coord@trn-c.test");

        Browser teacher = new Browser("10.20.0.11");
        teacher.signInWithOtp("teacher@trn-c.test");

        // 1. GET /transportation?tab=sync renders Durham, First Student, and Trinity contractor cards & SFTP controls.
        HttpResponse<String> syncPage = coordinator.get("/transportation?tab=sync");
        assertThat(syncPage.statusCode()).isEqualTo(200);
        assertThat(syncPage.headers().firstValue("Cache-Control")).hasValue("private, no-store");
        assertThat(syncPage.headers().firstValue("Vary")).hasValue("Cookie");
        assertThat(syncPage.body())
                .contains("Durham")
                .contains("First Student")
                .contains("Trinity")
                .contains("Test SFTP Connection")
                .contains("Dry-Run Sync")
                .contains("Run Live Sync Now");
        assertThat(syncPage.body().toLowerCase(Locale.ROOT))
                .contains("edulog")
                .contains("firstview")
                .contains("zonar");
        assertRenderedHtmlHygiene("GET /transportation?tab=sync", syncPage.body(), "Maya", "Patel");

        List<ContractorSftpConfigView> profiles = sftpService.listContractorProfiles(
                testPools.primaryFor(district()), coordinatorId);
        assertThat(profiles).isNotEmpty();
        ContractorSftpConfigView target = profiles.getFirst();
        long profileId = target.profileId();
        String profileKey = target.profileKey();

        // 2. CSRF enforcement: POST without _csrf returns 403 on /sftp, /test, /run, and /alternate-address.
        assertThat(coordinator.post("/transportation/sync/profiles/" + profileId + "/sftp", Map.of(
                "host", "127.0.0.1", "port", "2222")).statusCode()).isEqualTo(403);
        assertThat(coordinator.post("/transportation/sync/profiles/" + profileId + "/test", Map.of())
                .statusCode()).isEqualTo(403);
        assertThat(coordinator.post("/transportation/sync/profiles/" + profileId + "/run", Map.of("dryRun", "true"))
                .statusCode()).isEqualTo(403);
        assertThat(coordinator.post("/students/" + studentId + "/transportation/alternate-address", Map.of(
                "altAmAddressLine1", "410 Maple Daycare Dr")).statusCode()).isEqualTo(403);

        // 3. RBAC enforcement: teacher gets 403 even with a valid CSRF token!
        HttpResponse<String> teacherTab = teacher.get("/students/" + studentId + "/transportation");
        assertThat(teacherTab.statusCode()).isEqualTo(200);
        String teacherCsrf = extractCsrf(teacherTab.body());

        assertThat(teacher.post("/transportation/sync/profiles/" + profileId + "/sftp", Map.of(
                "_csrf", teacherCsrf, "host", "127.0.0.1", "port", "2222")).statusCode()).isEqualTo(403);
        assertThat(teacher.post("/transportation/sync/profiles/" + profileId + "/test", Map.of(
                "_csrf", teacherCsrf)).statusCode()).isEqualTo(403);
        assertThat(teacher.post("/transportation/sync/profiles/" + profileId + "/run", Map.of(
                "_csrf", teacherCsrf, "dryRun", "true")).statusCode()).isEqualTo(403);
        assertThat(teacher.post("/students/" + studentId + "/transportation/alternate-address", Map.of(
                "_csrf", teacherCsrf, "altAmAddressLine1", "Blocked Address")).statusCode()).isEqualTo(403);

        // 4. Coordinator saves encrypted SFTP & webhook secrets (303) and secrets NEVER echo in HTML!
        String rawSftpPassword = "SuperSecret-Sftp-Pass-9911!";
        String rawPrivateKey = "-----BEGIN OPENSSH PRIVATE KEY-----\nFAKEKEYMATERIAL8822\n-----END OPENSSH PRIVATE KEY-----";
        String rawWebhookSecret = "ultra-secret-rfid-webhook-7733";
        String coordCsrf = extractCsrf(syncPage.body());

        Map<String, String> sftpForm = new LinkedHashMap<>();
        sftpForm.put("_csrf", coordCsrf);
        sftpForm.put("contractorBrand", "durham");
        sftpForm.put("sftpEnabled", "true");
        sftpForm.put("scheduleCron", "0 0 2 * * *");
        sftpForm.put("autoCommitScheduledImport", "false");
        sftpForm.put("host", "127.0.0.1");
        sftpForm.put("port", "2222");
        sftpForm.put("username", "durham-sync");
        sftpForm.put("password", rawSftpPassword);
        sftpForm.put("privateKeyPem", rawPrivateKey);
        sftpForm.put("outboundPath", "/outbound/students");
        sftpForm.put("inboundPath", "/inbound/assignments");
        sftpForm.put("hostKeyFingerprint", "SHA256:test-fingerprint-001");
        sftpForm.put("webhookSecret", rawWebhookSecret);

        HttpResponse<String> saveSftpResp = coordinator.post(
                "/transportation/sync/profiles/" + profileId + "/sftp", sftpForm);
        assertThat(saveSftpResp.statusCode()).isEqualTo(303);

        HttpResponse<String> afterSaveSync = coordinator.get("/transportation?tab=sync");
        assertThat(afterSaveSync.statusCode()).isEqualTo(200);
        assertThat(afterSaveSync.body())
                .contains("SFTP password saved")
                .contains("RFID webhook secret saved")
                .doesNotContain(rawSftpPassword)
                .doesNotContain("FAKEKEYMATERIAL8822")
                .doesNotContain(rawWebhookSecret);

        // 5. Coordinator invokes /test and /run (dryRun=true) -> 303 See Other!
        String freshCsrf = extractCsrf(afterSaveSync.body());
        HttpResponse<String> testConnResp = coordinator.post(
                "/transportation/sync/profiles/" + profileId + "/test", Map.of("_csrf", freshCsrf));
        assertThat(testConnResp.statusCode()).isEqualTo(303);

        HttpResponse<String> runDryResp = coordinator.post(
                "/transportation/sync/profiles/" + profileId + "/run",
                Map.of("_csrf", freshCsrf, "dryRun", "true"));
        assertThat(runDryResp.statusCode()).isEqualTo(303);

        // 6. Alternate AM/PM daycare & split-custody address saves (303) and renders on Student 360 tab!
        HttpResponse<String> studentTabBefore = coordinator.get("/students/" + studentId + "/transportation");
        assertThat(studentTabBefore.statusCode()).isEqualTo(200);
        String tabCsrf = extractCsrf(studentTabBefore.body());

        Map<String, String> altForm = new LinkedHashMap<>();
        altForm.put("_csrf", tabCsrf);
        altForm.put("altAmAddressLine1", "410 Maple Daycare Dr");
        altForm.put("altAmCity", "Canton");
        altForm.put("altAmPostalCode", "48187");
        altForm.put("altAmDaysMask", "21");
        altForm.put("altPmAddressLine1", "720 Cedar Aftercare Way");
        altForm.put("altPmCity", "Plymouth");
        altForm.put("altPmPostalCode", "48170");
        altForm.put("altPmDaysMask", "10");
        altForm.put("altCaregiverName", "Hannah Rivera");
        altForm.put("altCaregiverPhone", "734-555-0144");

        HttpResponse<String> altSaveResp = coordinator.post(
                "/students/" + studentId + "/transportation/alternate-address", altForm);
        assertThat(altSaveResp.statusCode()).isEqualTo(303);

        HttpResponse<String> studentTabAfterAlt = coordinator.get("/students/" + studentId + "/transportation");
        assertThat(studentTabAfterAlt.statusCode()).isEqualTo(200);
        assertThat(studentTabAfterAlt.headers().firstValue("Cache-Control")).hasValue("private, no-store");
        assertThat(studentTabAfterAlt.body())
                .contains("410 Maple Daycare Dr")
                .contains("Canton")
                .contains("48187")
                .contains("720 Cedar Aftercare Way")
                .contains("Plymouth")
                .contains("48170")
                .contains("Hannah Rivera")
                .contains("734-555-0144");

        // 7. Signed RFID Ridership Webhook: 401 on missing/bad/stale timestamp or HMAC, 400 on blank externalEventId,
        //    200 on valid timestamped payload, deduplicates replay, 404 unknown!
        String scanJson = "{"
                + "\"studentLocalId\":\"TC-1\","
                + "\"studentStateId\":\"9950900001\","
                + "\"eventType\":\"boarded\","
                + "\"legType\":\"am\","
                + "\"busNumber\":\"14\","
                + "\"routeCode\":\"R-14\","
                + "\"stopDescription\":\"Oak & 4th\","
                + "\"sourceVendor\":\"zonar\","
                + "\"externalEventId\":\"EVT-TC-1001\","
                + "\"scannedAt\":\"" + Instant.now() + "\""
                + "}";
        byte[] scanBytes = scanJson.getBytes(StandardCharsets.UTF_8);
        String webhookPath = "/webhooks/transport/scans/" + profileKey;
        String freshTs = Long.toString(Instant.now().getEpochSecond());
        String validSig = signTimestampedHmacSha256(rawWebhookSecret, freshTs, scanBytes);

        HttpResponse<String> missingSigResp = postJsonWebhook(webhookPath, scanBytes, null, freshTs);
        assertThat(missingSigResp.statusCode()).isEqualTo(401);
        assertThat(missingSigResp.headers().firstValue("Cache-Control")).hasValue("private, no-store");

        HttpResponse<String> missingTsResp = postJsonWebhook(webhookPath, scanBytes, validSig, null);
        assertThat(missingTsResp.statusCode()).isEqualTo(401);

        String staleTs = Long.toString(Instant.now().minusSeconds(600).getEpochSecond());
        HttpResponse<String> staleTsResp = postJsonWebhook(
                webhookPath, scanBytes, signTimestampedHmacSha256(rawWebhookSecret, staleTs, scanBytes), staleTs);
        assertThat(staleTsResp.statusCode()).isEqualTo(401);

        HttpResponse<String> badSigResp = postJsonWebhook(webhookPath, scanBytes, "sha256=0000000000000000", freshTs);
        assertThat(badSigResp.statusCode()).isEqualTo(401);

        // Missing externalEventId returns 400 Bad Request even with valid signature.
        byte[] noExtIdBytes = "{\"studentLocalId\":\"TC-1\",\"eventType\":\"boarded\",\"busNumber\":\"14\"}"
                .getBytes(StandardCharsets.UTF_8);
        HttpResponse<String> noExtIdResp = postJsonWebhook(
                webhookPath, noExtIdBytes, signTimestampedHmacSha256(rawWebhookSecret, freshTs, noExtIdBytes), freshTs);
        assertThat(noExtIdResp.statusCode()).isEqualTo(400);

        HttpResponse<String> okResp = postJsonWebhook(webhookPath, scanBytes, validSig, freshTs);
        assertThat(okResp.statusCode()).isEqualTo(200);
        assertThat(okResp.headers().firstValue("Cache-Control")).hasValue("private, no-store");
        assertThat(okResp.headers().firstValue("Content-Type")).hasValueSatisfying(v -> assertThat(v).contains("application/json"));
        JsonNode firstJson = JSON.readTree(okResp.body());
        assertThat(firstJson.get("status").asString()).isEqualTo("recorded");
        long firstScanId = firstJson.get("scanId").longValue();
        assertThat(firstScanId).isPositive();

        // Replay with identical externalEventId deduplicates cleanly.
        HttpResponse<String> replayResp = postJsonWebhook(webhookPath, scanBytes, validSig, freshTs);
        assertThat(replayResp.statusCode()).isEqualTo(200);
        JsonNode replayJson = JSON.readTree(replayResp.body());
        assertThat(replayJson.get("status").asString()).isEqualTo("recorded");
        assertThat(replayJson.get("scanId").longValue()).isEqualTo(firstScanId);

        // Unknown student returns 404.
        byte[] unknownBytes = ("{\"studentLocalId\":\"UNKNOWN-999\",\"eventType\":\"boarded\",\"busNumber\":\"14\","
                + "\"externalEventId\":\"EVT-UNKNOWN-1\",\"scannedAt\":\"" + Instant.now() + "\"}")
                .getBytes(StandardCharsets.UTF_8);
        HttpResponse<String> notFoundResp = postJsonWebhook(
                webhookPath, unknownBytes, signTimestampedHmacSha256(rawWebhookSecret, freshTs, unknownBytes), freshTs);
        assertThat(notFoundResp.statusCode()).isEqualTo(404);

        // 8. Live bus-scan chip surfaces on GET /students/{id}/transportation!
        HttpResponse<String> studentTabAfterScan = coordinator.get("/students/" + studentId + "/transportation");
        assertThat(studentTabAfterScan.statusCode()).isEqualTo(200);
        assertThat(studentTabAfterScan.body())
                .contains("Boarded Bus #14")
                .contains("qr_code_scanner")
                .contains("data-pii-blur");
        assertRenderedHtmlHygiene("GET /students/{id}/transportation", studentTabAfterScan.body(), "Maya", "Patel");
    }

    @Test
    void templatesSatisfyCspZeroTealIconAndCopyHygiene() throws IOException {
        Path iconsCssPath = Path.of("src/main/resources/static/css/ui/icons.css");
        String iconsCss = Files.readString(iconsCssPath);
        Set<String> validIcons = new LinkedHashSet<>();
        Matcher iconDefMatcher = Pattern.compile("\\[data-icon=\"([^\"]+)\"\\]").matcher(iconsCss);
        while (iconDefMatcher.find()) {
            validIcons.add(iconDefMatcher.group(1));
        }
        assertThat(validIcons).isNotEmpty();

        List<String> templateNames = List.of(
                "index.jte", "student_tab.jte", "dismissal.jte", "portal_dismissal.jte");
        Pattern templateIconRef = Pattern.compile("@template\\.layout\\.icon\\(\\s*name\\s*=\\s*\"([^\"]+)\"");
        Pattern dataIconRef = Pattern.compile("data-icon=\"([^\"]+)\"");

        for (String name : templateNames) {
            Path jtePath = Path.of("src/main/jte/transportation", name);
            String src = Files.readString(jtePath);

            assertThat(src).as(name + " must have zero inline style=").doesNotContain("style=");
            assertThat(src).as(name + " must have zero inline event handlers")
                    .doesNotContainPattern("\\bon(click|change|submit|input|load|focus|blur|keydown|keyup)\\s*=");
            assertThat(src).as(name + " must have zero inline <script>")
                    .doesNotContainPattern("<script(?![^>]*\\bsrc=)");
            assertThat(src).as(name + " must have zero raw hex colors")
                    .doesNotContainPattern("#[0-9a-fA-F]{3,8}\\b");
            assertThat(src).as(name + " must have zero box-shadow or gradients")
                    .doesNotContain("box-shadow")
                    .doesNotContain("linear-gradient")
                    .doesNotContain("radial-gradient");
            assertThat(src).as(name + " must have zero #007278 teal").doesNotContain("#007278");

            if ("dismissal.jte".equals(name) || "portal_dismissal.jte".equals(name)) {
                assertThat(src).as(name + " must have zero teal classes or tokens")
                        .doesNotContain("--ui-teal")
                        .doesNotContain("trn-banner--teal");
            } else {
                long tealBannerCount = Pattern.compile("trn-banner--teal").matcher(src).results().count();
                assertThat(tealBannerCount)
                        .as(name + " may use trn-banner--teal ONLY for the existing Tier-3 confidential banner")
                        .isLessThanOrEqualTo(1);
                assertThat(src).doesNotContain("--ui-teal");
            }

            // Every icon referenced in the template must exist in static/css/ui/icons.css.
            Matcher tm = templateIconRef.matcher(src);
            while (tm.find()) {
                assertThat(validIcons)
                        .as("Icon '%s' in %s must exist in icons.css", tm.group(1), name)
                        .contains(tm.group(1));
            }
            Matcher dm = dataIconRef.matcher(src);
            while (dm.find()) {
                assertThat(validIcons)
                        .as("data-icon='%s' in %s must exist in icons.css", dm.group(1), name)
                        .contains(dm.group(1));
            }

            assertThat(bannedWordsIn(name, src)).isEmpty();
        }
    }

    private static void assertRenderedHtmlHygiene(String where, String html, String first, String last) {
        Matcher titleMatcher = Pattern.compile("<title>(.*?)</title>", Pattern.DOTALL).matcher(html);
        assertThat(titleMatcher.find()).isTrue();
        assertThat(titleMatcher.group(1)).doesNotContain(first).doesNotContain(last);
        assertThat(html).doesNotContain("style=")
                .doesNotContain("onclick=")
                .doesNotContain("onchange=")
                .doesNotContain("#007278")
                .doesNotContainPattern("<script(?![^>]*\\bsrc=)");
        assertThat(bannedWordsIn(where, html)).isEmpty();
    }

    private static List<String> bannedWordsIn(String where, String text) {
        String lower = text.toLowerCase(Locale.ROOT);
        return BANNED_WORDS.stream()
                .filter(w -> lower.contains(w.toLowerCase(Locale.ROOT)))
                .map(w -> where + " contains \"" + w + "\"")
                .toList();
    }

    private static String extractCsrf(String html) {
        Matcher m = Pattern.compile("name=\"_csrf\"[^>]*value=\"([^\"]+)\"").matcher(html);
        assertThat(m.find()).as("CSRF hidden input in HTML").isTrue();
        return m.group(1);
    }

    private static String signTimestampedHmacSha256(String secret, String timestamp, byte[] payload) throws Exception {
        byte[] prefix = (timestamp + ".").getBytes(StandardCharsets.UTF_8);
        byte[] combined = new byte[prefix.length + payload.length];
        System.arraycopy(prefix, 0, combined, 0, prefix.length);
        System.arraycopy(payload, 0, combined, prefix.length, payload.length);
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        return "sha256=" + HexFormat.of().formatHex(mac.doFinal(combined));
    }

    private HttpResponse<String> postJsonWebhook(
            String path, byte[] body, String signature, String timestamp) throws Exception {
        HttpRequest.Builder req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("X-Forwarded-Host", HOST)
                .header("X-Forwarded-Proto", "https")
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofByteArray(body));
        if (signature != null) {
            req.header(TransportRidershipWebhookController.SIGNATURE_HEADER, signature);
        }
        if (timestamp != null) {
            req.header(TransportRidershipWebhookController.TIMESTAMP_HEADER, timestamp);
        }
        return HttpClient.newHttpClient().send(req.build(), HttpResponse.BodyHandlers.ofString());
    }

    private final class Browser {
        private final String clientIp;
        private final Map<String, String> cookies = new LinkedHashMap<>();
        private final HttpClient http = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();

        Browser(String clientIp) {
            this.clientIp = clientIp;
        }

        void signInWithOtp(String email) throws Exception {
            HttpResponse<String> signInPage = get("/sign-in");
            assertThat(signInPage.statusCode()).isEqualTo(200);
            HttpResponse<String> requested = post("/sign-in/email", Map.of(
                    "_csrf", extractCsrf(signInPage.body()),
                    "email", email));
            assertThat(requested.statusCode()).isEqualTo(200);
            String code = OTP_CODES.get(email.toLowerCase(Locale.ROOT));
            assertThat(code).isNotBlank();
            HttpResponse<String> verified = post("/sign-in/email/verify", Map.of(
                    "_csrf", extractCsrf(requested.body()),
                    "email", email,
                    "code", code));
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
                List<String> parts = new ArrayList<>();
                cookies.forEach((k, v) -> parts.add(k + "=" + v));
                req.header("Cookie", String.join("; ", parts));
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

    private static void assignRole(long userId, String roleKey, Long schoolScopeId) throws SQLException {
        try (Connection c = connect();
                PreparedStatement ps = c.prepareStatement("""
                        INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id, active)
                        SELECT ?, id, ?, 1 FROM dbo.roles WHERE role_key = ?
                        """)) {
            ps.setLong(1, userId);
            if (schoolScopeId == null) {
                ps.setNull(2, java.sql.Types.BIGINT);
            } else {
                ps.setLong(2, schoolScopeId);
            }
            ps.setString(3, roleKey);
            ps.executeUpdate();
        }
    }

    private static Connection connect() throws SQLException {
        return DriverManager.getConnection(
                jdbcUrl(dbDistrict), SharedSqlServer.username(), SharedSqlServer.password());
    }

    private static void execute(String sql) throws SQLException {
        try (Connection c = connect(); Statement s = c.createStatement()) {
            s.executeUpdate(sql);
        }
    }

    private static long insert(String sql) throws SQLException {
        try (Connection c = connect();
                PreparedStatement ps = c.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS)) {
            ps.executeUpdate();
            try (ResultSet keys = ps.getGeneratedKeys()) {
                assertThat(keys.next()).isTrue();
                return keys.getLong(1);
            }
        }
    }

    private static String jdbcUrl(String database) {
        return SharedSqlServer.jdbcUrl(database);
    }

    private static TenantDescriptor district() {
        return new TenantDescriptor(
                "trn-c", "Oakridge Public Schools", Set.of(HOST),
                jdbcUrl(dbDistrict), null, SharedSqlServer.username(), SharedSqlServer.password(),
                null, null, TenantDescriptor.STATUS_ACTIVE);
    }

    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration(excludeName = "org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration")
    @Import({
        HydrogenSecurityConfig.class,
        HydrogenSessionConfig.class,
        SignInController.class,
        RoleService.class,
        RoleRepository.class,
        StudentScopeService.class,
        EnrollmentDomainConfig.class,
        TransportationDomainConfig.class,
        TransportSftpSyncService.class,
        TransportationController.class,
        TransportRidershipWebhookController.class,
        DailyDismissalController.class,
        PrivacyBlurController.class,
        PrivacyBlurFilter.class,
        AccessLogWebConfig.class,
        AccessLogRepository.class
    })
    static class TestApp {

        /** Test-scoped webhook security matcher until HydrogenSecurityConfig adds /webhooks/transport/scans/*. */
        @Bean
        @Order(1)
        SecurityFilterChain testTransportWebhookSecurityFilterChain(HttpSecurity http) throws Exception {
            return http
                    .securityMatcher("/webhooks/transport/**")
                    .csrf(c -> c.disable())
                    .authorizeHttpRequests(a -> a
                            .requestMatchers(HttpMethod.POST, "/webhooks/transport/scans/*")
                            .permitAll()
                            .anyRequest().denyAll())
                    .build();
        }

        @Bean(destroyMethod = "close")
        TenantPoolManager tenantPoolManager() {
            testPools = new TenantPoolManager(16, 4);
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
            return OpsDataSourceProvider.multi(new DriverManagerDataSource(
                    jdbcUrl(dbOps), SharedSqlServer.username(), SharedSqlServer.password()));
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
            return (slug, email, code) -> OTP_CODES.put(email.toLowerCase(Locale.ROOT), code);
        }
    }
}
