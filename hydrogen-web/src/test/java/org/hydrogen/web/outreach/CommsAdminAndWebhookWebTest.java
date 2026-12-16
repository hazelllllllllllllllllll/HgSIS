package org.hydrogen.web.outreach;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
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
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.migration.HydrogenMigrator;
import org.hydrogen.db.ops.OpsDataSourceProvider;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.db.tenancy.TenantRegistry;
import org.hydrogen.db.test.SharedSqlServer;
import org.hydrogen.domain.audit.AccessLogRepository;
import org.hydrogen.domain.auth.OtpDelivery;
import org.hydrogen.domain.enrollment.EnrollmentDomainConfig;
import org.hydrogen.domain.outreach.OutreachDomainConfig;
import org.hydrogen.domain.outreach.provider.CommsProviderDomainConfig;
import org.hydrogen.domain.outreach.provider.CommsProviderModels.TwilioRuntimeConfig;
import org.hydrogen.domain.outreach.provider.CommsProviderModels.TwilioSendOutcome;
import org.hydrogen.domain.outreach.provider.TwilioTransportPort;
import org.hydrogen.domain.outreach.provider.TwilioWebhookSignatureVerifier;
import org.hydrogen.domain.roles.RoleRepository;
import org.hydrogen.domain.roles.RoleService;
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

/**
 * Full Spring Boot HTTP + Spring Security + CSRF + JTE + real SQL Server E2E integration tests for
 * {@link CommsAdminController} and {@link TwilioWebhookController}:
 * <ul>
 *   <li>Write-only secret round-trip (raw SMTP password &amp; Twilio auth token NEVER appear in HTML
 *       or {@code dbo.record_changes}).</li>
 *   <li>Loopback {@link ServerSocket} fake SMTP test-email dispatch &amp; anonymized {@code comms_delivery_events}.</li>
 *   <li>Twilio HMAC-SHA1 webhook fail-closed 403 on missing/forged signatures, valid {@code STOP} opt-out
 *       writing {@code dbo.sms_opt_outs} + {@code dbo.guardians.sms_opted_out_at}, and status reconciliation.</li>
 *   <li>{@link AccessLogRouteSweep}, CSP/banned-word/zero-teal/zero-hex/zero-{@code <td>}-input hygiene.</li>
 * </ul>
 */
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@SpringBootTest(
        classes = CommsAdminAndWebhookWebTest.TestApp.class,
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "spring.flyway.enabled=false",
            "spring.main.banner-mode=off",
            "hydrogen.auth.session.secure-cookie=false",
            "hydrogen.auth.otp.max-per-email=100",
            "hydrogen.auth.otp.max-per-ip=200",
            "hydrogen.comms.smtp.allow-loopback-plaintext=true",
            "spring.autoconfigure.exclude=org.springframework.boot.session.jdbc.autoconfigure.JdbcSessionAutoConfiguration"
        })
class CommsAdminAndWebhookWebTest {

    private static final String HOST = "comms-web.test";
    private static final ZoneId DETROIT = ZoneId.of("America/Detroit");
    private static final Instant DAYTIME =
            ZonedDateTime.of(2026, 10, 15, 10, 0, 0, 0, DETROIT).toInstant();

    private static final String AUTH_MASTER_KEY = Base64.getEncoder().encodeToString(
            "0123456789abcdef0123456789abcdef".getBytes(StandardCharsets.US_ASCII));
    private static final String COMMS_KEK = Base64.getEncoder().encodeToString(
            "comms-web-kek-32-bytes-987654321".getBytes(StandardCharsets.US_ASCII));

    private static final List<String> BANNED_WORDS = List.of(
                    "UG93ZXJTY2hvb2w=", "TUlTVEFS", "U2t5d2FyZA==", "SW5maW5pdGUgQ2FtcHVz",
                    "U3luZXJneQ==", "QWVyaWVz", "TWV0cm8=", "U2hhcmVQb2ludA==", "T2ZmaWNl", "V2luZG93cw==")
            .stream()
            .map(b64 -> new String(Base64.getDecoder().decode(b64), StandardCharsets.UTF_8))
            .toList();

    static final Map<String, String> OTP_CODES = new ConcurrentHashMap<>();
    static final CopyOnWriteArrayList<String> STUB_TWILIO_SENT = new CopyOnWriteArrayList<>();

    private static String dbDistrict;
    private static String dbOps;
    private static TenantPoolManager testPools;

    private static long districtAdminId;
    private static long itTechId;
    private static long teacherId;
    private static long guardianId;
    private static long deliveryId;

    @Value("${local.server.port}")
    int port;

    @Autowired
    @Qualifier("requestMappingHandlerMapping")
    RequestMappingHandlerMapping handlerMapping;

    @DynamicPropertySource
    static void registerProperties(DynamicPropertyRegistry registry) {
        registry.add("hydrogen.auth.secret-key", () -> AUTH_MASTER_KEY);
        registry.add("hydrogen.comms.provider-secrets.kek", () -> COMMS_KEK);
    }

    @BeforeAll
    static void migrateAndSeed() throws Exception {
        dbDistrict = SharedSqlServer.createDatabase("comms_admin_web");
        dbOps = SharedSqlServer.createDatabase("comms_admin_web_ops");
        HydrogenMigrator migrator = new HydrogenMigrator();
        migrator.migrateDistrict(district(), new DriverManagerDataSource(
                jdbcUrl(dbDistrict), SharedSqlServer.username(), SharedSqlServer.password()));
        migrator.migrateOps(new DriverManagerDataSource(
                jdbcUrl(dbOps), SharedSqlServer.username(), SharedSqlServer.password()));

        long distId = insert("INSERT INTO dbo.districts (slug, name) VALUES (N'comms-web', N'Oakridge Public Schools')");
        long schoolId = insert("INSERT INTO dbo.schools (district_id, name) VALUES (" + distId + ", N'Oakridge High')");

        districtAdminId = insert("INSERT INTO dbo.users (email, display_name) VALUES (N'dadmin@comms-web.test', N'Dana Admin')");
        itTechId = insert("INSERT INTO dbo.users (email, display_name) VALUES (N'tech@comms-web.test', N'Theo Tech')");
        teacherId = insert("INSERT INTO dbo.users (email, display_name) VALUES (N'teacher@comms-web.test', N'Tara Teacher')");

        assignRole(districtAdminId, "district_admin", null);
        assignRole(itTechId, "it_technician", null);
        assignRole(teacherId, "teacher", schoolId);

        guardianId = insert("""
                INSERT INTO dbo.guardians (first_name, last_name, email, phone_mobile, preferred_phone_kind)
                VALUES (N'Morgan', N'Ellis', N'morgan.ellis@example.org', N'+17345550177', N'mobile')
                """);
        long broadcastId = insert("""
                INSERT INTO dbo.outreach_broadcasts
                    (school_id, title, body_text, channels_json, priority, status, created_by_user_id)
                VALUES (%d, N'Early dismissal', N'Dismissal at 1pm today.', N'["sms"]', N'routine', N'sending', %d)
                """.formatted(schoolId, districtAdminId));
        deliveryId = insert("""
                INSERT INTO dbo.outreach_deliveries
                    (broadcast_id, guardian_id, channel, destination_e164_or_email, status, provider_message_id)
                VALUES (%d, %d, N'sms', N'+17345550177', N'sent', N'SM-WEB-STATUS-1001')
                """.formatted(broadcastId, guardianId));

        try (Connection c = connect(); Statement s = c.createStatement()) {
            s.execute("UPDATE dbo.district_passkey_policies SET require_mfa_for_privileged = 0 WHERE id = 1");
        }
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
    void rbacWriteOnlySecretsLoopbackSmtpTestSendAndTwilioWebhookEndToEnd() throws Exception {
        // 1. Teacher cannot access /district/communications (403).
        Browser teacher = new Browser("10.10.0.11");
        teacher.signInWithOtp("teacher@comms-web.test");
        assertThat(teacher.get("/district/communications").statusCode()).isEqualTo(403);

        // 2. IT technician can view dashboard (200) but cannot modify SMTP/Twilio settings (403).
        Browser tech = new Browser("10.10.0.12");
        tech.signInWithOtp("tech@comms-web.test");
        HttpResponse<String> techView = tech.get("/district/communications");
        assertThat(techView.statusCode()).isEqualTo(200);
        assertThat(techView.headers().firstValue("Cache-Control")).hasValue("private, no-store");
        assertThat(techView.headers().firstValue("Vary")).hasValue("Cookie");
        assertThat(techView.headers().firstValue("X-Content-Type-Options")).hasValue("nosniff");

        String techCsrf = extractCsrf(techView.body());
        HttpResponse<String> techPost = tech.post("/district/communications/smtp", Map.of(
                "_csrf", techCsrf,
                "enabled", "true",
                "host", "127.0.0.1",
                "port", "2525",
                "tlsMode", "starttls",
                "fromAddress", "noreply@oakridge.test"));
        assertThat(techPost.statusCode()).isEqualTo(403);

        // 3. District admin saves SMTP + Twilio secrets and dispatches test email via loopback fake SMTP.
        Browser admin = new Browser("10.10.0.10");
        admin.signInWithOtp("dadmin@comms-web.test");
        HttpResponse<String> initialPage = admin.get("/district/communications");
        assertThat(initialPage.statusCode()).isEqualTo(200);
        assertThat(initialPage.body()).contains("Live delivery is currently in preview and log-only mode");

        // Missing CSRF token on POST -> 403.
        assertThat(admin.post("/district/communications/smtp", Map.of(
                "enabled", "true", "host", "127.0.0.1")).statusCode()).isEqualTo(403);

        String rawSmtpPassword = "UltraSecret-Smtp-Password-8811!";
        String rawTwilioToken = "ultra-secret-twilio-token-992233";
        String twilioSid = "AC99887766554433221100abcdef123456";

        try (LoopbackSmtp smtp = new LoopbackSmtp()) {
            HttpResponse<String> saveSmtp = admin.post("/district/communications/smtp", Map.of(
                    "_csrf", extractCsrf(initialPage.body()),
                    "enabled", "true",
                    "host", "127.0.0.1",
                    "port", Integer.toString(smtp.port()),
                    "tlsMode", "starttls",
                    "username", "oakridge-mailer",
                    "fromAddress", "noreply@oakridge.test",
                    "fromName", "Oakridge Public Schools",
                    "password", rawSmtpPassword));
            assertThat(saveSmtp.statusCode()).isEqualTo(303);

            HttpResponse<String> afterSmtp = admin.get("/district/communications?notice=smtp_saved");
            assertThat(afterSmtp.statusCode()).isEqualTo(200);
            assertThat(afterSmtp.body()).contains("Configured (AES-256-GCM encrypted)");
            assertThat(afterSmtp.body()).doesNotContain(rawSmtpPassword);

            HttpResponse<String> saveTwilio = admin.post("/district/communications/twilio", Map.of(
                    "_csrf", extractCsrf(afterSmtp.body()),
                    "enabled", "true",
                    "accountSid", twilioSid,
                    "fromPhoneE164", "+17345550100",
                    "webhookBaseUrl", "https://comms-web.test",
                    "authToken", rawTwilioToken));
            assertThat(saveTwilio.statusCode()).isEqualTo(303);

            HttpResponse<String> afterTwilio = admin.get("/district/communications?notice=twilio_saved");
            assertThat(afterTwilio.statusCode()).isEqualTo(200);
            assertThat(afterTwilio.body()).doesNotContain(rawSmtpPassword).doesNotContain(rawTwilioToken);

            // Send real test email through loopback fake SMTP!
            String testRecipient = "verify.admin@oakridge.test";
            HttpResponse<String> testEmailResp = admin.post("/district/communications/test-email", Map.of(
                    "_csrf", extractCsrf(afterTwilio.body()),
                    "recipientEmail", testRecipient));
            assertThat(testEmailResp.statusCode()).isEqualTo(303);
            assertThat(smtp.receivedRcpts()).contains("RCPT TO:<" + testRecipient + ">");

            // Send test SMS through stub TwilioTransportPort!
            HttpResponse<String> pageForSms = admin.get("/district/communications?notice=test_email_ok");
            assertThat(pageForSms.statusCode()).isEqualTo(200);
            assertThat(pageForSms.body()).doesNotContain(testRecipient); // Table shows SHA-256 prefix only!

            HttpResponse<String> testSmsResp = admin.post("/district/communications/test-sms", Map.of(
                    "_csrf", extractCsrf(pageForSms.body()),
                    "recipientPhone", "+17345550199"));
            assertThat(testSmsResp.statusCode()).isEqualTo(303);
            assertThat(STUB_TWILIO_SENT).contains("+17345550199");

            // Verify dbo.record_changes NEVER contains raw password or auth token!
            try (Connection c = connect();
                    Statement s = c.createStatement();
                    ResultSet rs = s.executeQuery("""
                            SELECT column_name, old_value, new_value
                            FROM dbo.record_changes
                            WHERE table_name = N'comms_provider_configs'
                            """)) {
                while (rs.next()) {
                    assertThat(rs.getString("column_name")).isNotEqualTo("secret_ciphertext");
                    String o = rs.getString("old_value");
                    String n = rs.getString("new_value");
                    assertThat(o == null ? "" : o).doesNotContain(rawSmtpPassword).doesNotContain(rawTwilioToken);
                    assertThat(n == null ? "" : n).doesNotContain(rawSmtpPassword).doesNotContain(rawTwilioToken);
                }
            }

            // 4. Twilio inbound webhook: missing or forged signature MUST return 403 with zero DB writes!
            Map<String, String> stopParams = Map.of(
                    "From", "+17345550177",
                    "Body", "STOP",
                    "MessageSid", "SM-WEB-STOP-001");
            HttpResponse<String> missingSig = postWebhook("/webhooks/twilio/sms-inbound", stopParams, null);
            assertThat(missingSig.statusCode()).isEqualTo(403);
            assertThat(isPhoneOptedOut("+17345550177")).isFalse();

            HttpResponse<String> forgedSig = postWebhook("/webhooks/twilio/sms-inbound", stopParams, "invalid-sig");
            assertThat(forgedSig.statusCode()).isEqualTo(403);
            assertThat(isPhoneOptedOut("+17345550177")).isFalse();

            // 5. Valid HMAC-SHA1 STOP -> 200 TwiML XML + inserts opted-out row into dbo.sms_opt_outs!
            TwilioWebhookSignatureVerifier verifier = new TwilioWebhookSignatureVerifier();
            String validStopSig = verifier.computeSignature(
                    "https://comms-web.test/webhooks/twilio/sms-inbound", stopParams, rawTwilioToken);
            HttpResponse<String> validStop = postWebhook("/webhooks/twilio/sms-inbound", stopParams, validStopSig);
            assertThat(validStop.statusCode()).isEqualTo(200);
            assertThat(validStop.headers().firstValue("Content-Type")).hasValueSatisfying(v -> assertThat(v).contains("xml"));
            assertThat(validStop.body()).contains("<Response><Message>").contains("unsubscribed");
            assertThat(isPhoneOptedOut("+17345550177")).isTrue();
            assertThat(guardianOptedOut(guardianId)).isTrue();

            // 6. Twilio status callback: forged 403, valid 204 + updates dbo.outreach_deliveries!
            Map<String, String> statusParams = Map.of(
                    "MessageSid", "SM-WEB-STATUS-1001",
                    "MessageStatus", "delivered",
                    "To", "+17345550177");
            assertThat(postWebhook("/webhooks/twilio/status", statusParams, "bad-sig").statusCode()).isEqualTo(403);

            String validStatusSig = verifier.computeSignature(
                    "https://comms-web.test/webhooks/twilio/status", statusParams, rawTwilioToken);
            HttpResponse<String> validStatus = postWebhook("/webhooks/twilio/status", statusParams, validStatusSig);
            assertThat(validStatus.statusCode()).isEqualTo(204);
            assertThat(deliveryStatus(deliveryId)).isEqualTo("delivered");

            // 6b. P0-29 & P1-32: Signed POST /webhooks/twilio/voice DTMF 9 opt-out + REVOKE / free-text queue!
            Map<String, String> voiceParams = Map.of(
                    "CallSid", "CA-WEB-9001",
                    "From", "+17345550100",
                    "To", "+17345550177",
                    "Direction", "outbound-api",
                    "Digits", "9");
            assertThat(postWebhook("/webhooks/twilio/voice", voiceParams, "bad-sig").statusCode()).isEqualTo(403);
            String validVoiceSig = verifier.computeSignature(
                    "https://comms-web.test/webhooks/twilio/voice", voiceParams, rawTwilioToken);
            HttpResponse<String> validVoice = postWebhook("/webhooks/twilio/voice", voiceParams, validVoiceSig);
            assertThat(validVoice.statusCode()).isEqualTo(200);
            assertThat(validVoice.headers().firstValue("Content-Type")).hasValueSatisfying(v -> assertThat(v).contains("xml"));
            assertThat(validVoice.body()).contains("<Say>").contains("unsubscribed");
            assertThat(isPhoneOptedOut("voice:+17345550177")).isTrue();

            Map<String, String> freeTextParams = Map.of(
                    "From", "+17345550144",
                    "Body", "Please check why I am getting these messages",
                    "MessageSid", "SM-WEB-FT-1");
            String validFtSig = verifier.computeSignature(
                    "https://comms-web.test/webhooks/twilio/sms-inbound", freeTextParams, rawTwilioToken);
            HttpResponse<String> ftResp = postWebhook("/webhooks/twilio/sms-inbound", freeTextParams, validFtSig);
            assertThat(ftResp.statusCode()).isEqualTo(200);
            try (Connection c = connect();
                    PreparedStatement ps = c.prepareStatement(
                            "SELECT COUNT(*) FROM dbo.comms_inbound_review_queue WHERE from_address = N'+17345550144' AND status = N'pending'");
                    ResultSet rs = ps.executeQuery()) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getInt(1)).isEqualTo(1);
            }

            // 7. Rendered page hygiene: single <header>, single <h1>, zero inline style/on*/<script>,
            //    zero teal, zero <td> inputs, zero banned words, zero plaintext phone/email PII!
            HttpResponse<String> finalPage = admin.get("/district/communications");
            assertThat(finalPage.statusCode()).isEqualTo(200);
            String html = finalPage.body();
            assertThat(Pattern.compile("<header[\\s>]").matcher(html).results().count()).isEqualTo(1);
            assertThat(Pattern.compile("<h1[\\s>]").matcher(html).results().count()).isEqualTo(1);
            assertThat(html).doesNotContain("style=").doesNotContain("onclick=").doesNotContain("onchange=");
            assertThat(html).doesNotContain("--ui-teal").doesNotContain("#007278").doesNotContain("tier--3");
            assertThat(html).doesNotContain(rawSmtpPassword).doesNotContain(rawTwilioToken);
            assertThat(html).doesNotContain("+17345550177").doesNotContain(testRecipient);
            assertThat(html).doesNotContainPattern("(?s)<td[^>]*>(?:(?!</td).)*<(input|select|textarea)[\\s>]");
            assertThat(html).doesNotContainPattern("<script(?![^>]*\\bsrc=)");
            assertThat(bannedWordsIn("GET /district/communications", html)).isEmpty();
        }
    }

    @Test
    void staticAssetsSatisfyTokenOnlyZeroHexZeroTealAndCopyHygiene() throws IOException {
        Path cssPath = Path.of("src/main/resources/static/css/comms_admin.css");
        Path jsPath = Path.of("src/main/resources/static/js/comms_admin.js");
        Path jtePath = Path.of("src/main/jte/outreach/communications.jte");

        String css = Files.readString(cssPath);
        String js = Files.readString(jsPath);
        String jte = Files.readString(jtePath);

        assertThat(css).doesNotContainPattern("#[0-9a-fA-F]{3,8}");
        assertThat(css).doesNotContain("--ui-teal").doesNotContain("tier--3")
                .doesNotContain("box-shadow").doesNotContain("gradient")
                .doesNotContain("http://").doesNotContain("https://");
        assertThat(js).doesNotContain(".style.").doesNotContain("http://").doesNotContain("https://");
        assertThat(jte).doesNotContain("style=").doesNotContain("onclick=")
                .doesNotContain("--ui-teal").doesNotContain("tier--3").doesNotContain("#007278");

        assertThat(bannedWordsIn("comms_admin.css", css)).isEmpty();
        assertThat(bannedWordsIn("comms_admin.js", js)).isEmpty();
        assertThat(bannedWordsIn("communications.jte", jte)).isEmpty();
    }

    private HttpResponse<String> postWebhook(String path, Map<String, String> form, String signature) throws Exception {
        StringBuilder body = new StringBuilder();
        form.forEach((k, v) -> body.append(body.isEmpty() ? "" : "&")
                .append(URLEncoder.encode(k, StandardCharsets.UTF_8))
                .append('=')
                .append(URLEncoder.encode(v, StandardCharsets.UTF_8)));
        HttpRequest.Builder req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("X-Forwarded-Host", HOST)
                .header("X-Forwarded-Proto", "https")
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(body.toString()));
        if (signature != null) {
            req.header(TwilioWebhookController.SIGNATURE_HEADER, signature);
        }
        return HttpClient.newHttpClient().send(req.build(), HttpResponse.BodyHandlers.ofString());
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

    /** Minimal loopback SMTP server capturing RCPT TO addresses for E2E test-email verification. */
    private static final class LoopbackSmtp implements AutoCloseable {
        private final ServerSocket server;
        private final CopyOnWriteArrayList<String> rcpts = new CopyOnWriteArrayList<>();
        private final Thread thread;
        private volatile boolean running = true;

        LoopbackSmtp() throws IOException {
            this.server = new ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"));
            this.thread = Thread.ofVirtual().start(() -> {
                while (running) {
                    try {
                        Socket s = server.accept();
                        Thread.ofVirtual().start(() -> serve(s));
                    } catch (IOException ignored) {
                        break;
                    }
                }
            });
        }

        int port() {
            return server.getLocalPort();
        }

        List<String> receivedRcpts() {
            return rcpts;
        }

        private void serve(Socket socket) {
            try (socket;
                    BufferedReader in = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
                    BufferedWriter out = new BufferedWriter(new OutputStreamWriter(socket.getOutputStream(), StandardCharsets.UTF_8))) {
                send(out, "220 loopback ESMTP");
                String line;
                while ((line = in.readLine()) != null) {
                    if (line.startsWith("EHLO")) {
                        send(out, "250-loopback");
                        send(out, "250 AUTH PLAIN");
                    } else if (line.startsWith("AUTH PLAIN")) {
                        send(out, "235 OK");
                    } else if (line.startsWith("MAIL FROM:")) {
                        send(out, "250 OK");
                    } else if (line.startsWith("RCPT TO:")) {
                        rcpts.add(line);
                        send(out, "250 OK");
                    } else if (line.equals("DATA")) {
                        send(out, "354 Go");
                        String d;
                        while ((d = in.readLine()) != null && !".".equals(d)) {
                            // consume body
                        }
                        send(out, "250 Queued");
                    } else if (line.equals("QUIT")) {
                        send(out, "221 Bye");
                        break;
                    }
                }
            } catch (IOException ignored) {
                // Closed
            }
        }

        private static void send(BufferedWriter out, String line) throws IOException {
            out.write(line);
            out.write("\r\n");
            out.flush();
        }

        @Override
        public void close() throws IOException {
            running = false;
            server.close();
            thread.interrupt();
        }
    }

    private static boolean isPhoneOptedOut(String e164) throws SQLException {
        try (Connection c = connect();
                PreparedStatement ps = c.prepareStatement("SELECT opted_out FROM dbo.sms_opt_outs WHERE phone_e164 = ?")) {
            ps.setString(1, e164);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() && rs.getBoolean(1);
            }
        }
    }

    private static boolean guardianOptedOut(long gId) throws SQLException {
        try (Connection c = connect();
                PreparedStatement ps = c.prepareStatement("SELECT sms_opted_out_at FROM dbo.guardians WHERE id = ?")) {
            ps.setLong(1, gId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() && rs.getTimestamp(1) != null;
            }
        }
    }

    private static String deliveryStatus(long dId) throws SQLException {
        try (Connection c = connect();
                PreparedStatement ps = c.prepareStatement("SELECT status FROM dbo.outreach_deliveries WHERE id = ?")) {
            ps.setLong(1, dId);
            try (ResultSet rs = ps.executeQuery()) {
                assertThat(rs.next()).isTrue();
                return rs.getString(1);
            }
        }
    }

    private static void assignRole(long userId, String roleKey, Long schoolId) throws SQLException {
        try (Connection c = connect();
                PreparedStatement ps = c.prepareStatement("""
                        INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id, active)
                        SELECT ?, id, ?, 1 FROM dbo.roles WHERE role_key = ?
                        """)) {
            ps.setLong(1, userId);
            if (schoolId == null) {
                ps.setNull(2, java.sql.Types.BIGINT);
            } else {
                ps.setLong(2, schoolId);
            }
            ps.setString(3, roleKey);
            ps.executeUpdate();
        }
    }

    private static Connection connect() throws SQLException {
        return DriverManager.getConnection(
                jdbcUrl(dbDistrict), SharedSqlServer.username(), SharedSqlServer.password());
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
                "comms-web", "Oakridge Public Schools", Set.of(HOST),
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
        OutreachDomainConfig.class,
        CommsProviderDomainConfig.class,
        CommsAdminController.class,
        TwilioWebhookController.class,
        PrivacyBlurController.class,
        PrivacyBlurFilter.class,
        AccessLogWebConfig.class,
        AccessLogRepository.class
    })
    static class TestApp {

        /** Test-scoped webhook security matcher mirroring Wave 1 §4.1 without modifying HydrogenSecurityConfig. */
        @Bean
        @Order(1)
        SecurityFilterChain testTwilioWebhookSecurityFilterChain(HttpSecurity http) throws Exception {
            return http
                    .securityMatcher("/webhooks/twilio/**")
                    .csrf(c -> c.disable())
                    .authorizeHttpRequests(a -> a
                            .requestMatchers(HttpMethod.POST,
                                    "/webhooks/twilio/sms-inbound",
                                    "/webhooks/twilio/voice",
                                    "/webhooks/twilio/status")
                            .permitAll()
                            .anyRequest().denyAll())
                    .build();
        }

        @Bean
        OutreachDomainConfig.OutreachClockSupplier outreachClockSupplier() {
            return () -> Clock.fixed(DAYTIME, DETROIT);
        }

        @Bean
        TwilioTransportPort testTwilioTransportPort() {
            return new TwilioTransportPort() {
                @Override
                public TwilioSendOutcome sendSms(
                        TwilioRuntimeConfig config, String districtSlug, String toE164, String body, boolean emergency) {
                    STUB_TWILIO_SENT.add(toE164);
                    return TwilioSendOutcome.success("SM-TEST-WEB-1", 201);
                }

                @Override
                public TwilioSendOutcome placeVoiceCall(
                        TwilioRuntimeConfig config, String districtSlug, String toE164, String body, boolean emergency) {
                    return TwilioSendOutcome.success("CA-TEST-WEB-1", 201);
                }
            };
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
