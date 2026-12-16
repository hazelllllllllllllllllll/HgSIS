package org.hydrogen.domain.outreach.provider;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import javax.net.ssl.SSLSocketFactory;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.lock.AppLockService;
import org.hydrogen.db.migration.HydrogenMigrator;
import org.hydrogen.db.test.SharedSqlServer;
import org.hydrogen.domain.outreach.ContactOptOutService;
import org.hydrogen.domain.outreach.OutreachChannel;
import org.hydrogen.domain.outreach.OutreachComplianceGuard;
import org.hydrogen.domain.outreach.OutreachSendRequest;
import org.hydrogen.domain.outreach.OutreachSendResult;
import org.hydrogen.domain.outreach.OutreachSettings;
import org.hydrogen.domain.outreach.provider.CommsProviderModels.CommsHealthSummary;
import org.hydrogen.domain.outreach.provider.CommsProviderModels.InboundSmsOutcome;
import org.hydrogen.domain.outreach.provider.CommsProviderModels.SaveSmtpConfigCommand;
import org.hydrogen.domain.outreach.provider.CommsProviderModels.SaveTwilioConfigCommand;
import org.hydrogen.domain.outreach.provider.CommsProviderModels.SmtpRuntimeConfig;
import org.hydrogen.domain.outreach.provider.CommsProviderModels.StatusCallbackOutcome;
import org.hydrogen.domain.outreach.provider.CommsProviderModels.TestDispatchResult;
import org.hydrogen.domain.outreach.provider.CommsProviderModels.TwilioRuntimeConfig;
import org.hydrogen.domain.outreach.provider.CommsProviderModels.TwilioSendOutcome;
import org.hydrogen.domain.outreach.provider.SmtpWireClient.SmtpMessage;
import org.hydrogen.domain.outreach.provider.SmtpWireClient.SmtpSendOutcome;
import org.hydrogen.domain.reports.CountOnlyReportEmail;
import org.hydrogen.dr.crypto.DistrictEnvelopeCipher;
import org.hydrogen.dr.crypto.KeyEncryptionKey;
import org.hydrogen.dr.crypto.KeyRing;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.mock.env.MockEnvironment;

/**
 * End-to-end integration tests for pure-JDK {@link SmtpWireClient} (over an in-process loopback
 * {@link ServerSocket} fake SMTP server), {@link SmtpCommsSender}, {@link TwilioCommsSender}, and
 * {@link CommsWebhookService} against real SQL Server.
 */
class SmtpAndWebhookCommsIntegrationTest {

    private static final String DISTRICT_SLUG = "comms-smtp-test";
    private static final String TWILIO_AUTH_TOKEN = "test-twilio-webhook-token-abcdef1234";
    private static final String TWILIO_SID = "ACabcdef1234567890abcdef1234567890";
    private static final ZoneId DETROIT = ZoneId.of("America/Detroit");
    private static final Instant DAYTIME =
            ZonedDateTime.of(2026, 10, 14, 11, 30, 0, 0, DETROIT).toInstant();

    private static String db;
    private static DriverManagerDataSource ds;
    private static long districtAdminId;
    private static long guardianId;
    private static long deliveryId;

    private static CommsAccessService accessService;
    private static CommsProviderConfigService configService;
    private static CommsDeliveryEventService eventService;
    private static ContactOptOutService optOutService;
    private static OutreachComplianceGuard complianceGuard;
    private static TwilioWebhookSignatureVerifier signatureVerifier;
    private static CommsWebhookService webhookService;

    @BeforeAll
    static void migrateAndSeed() throws SQLException {
        db = SharedSqlServer.createDatabase("comms_smtp_webhook");
        ds = new DriverManagerDataSource(
                SharedSqlServer.jdbcUrl(db), SharedSqlServer.username(), SharedSqlServer.password());
        new HydrogenMigrator().migrateDistrict(district(), ds);

        long districtId = insert("INSERT INTO dbo.districts (slug, name) VALUES (N'" + DISTRICT_SLUG + "', N'Lakeview Schools')");
        long schoolId = insert("INSERT INTO dbo.schools (district_id, name) VALUES (" + districtId + ", N'Lakeview Elementary')");
        districtAdminId = insert("INSERT INTO dbo.users (email, display_name) VALUES (N'admin@lakeview.test', N'Alex Admin')");
        assignRole(districtAdminId, "district_admin", null);

        guardianId = insert("""
                INSERT INTO dbo.guardians (first_name, last_name, email, phone_mobile, preferred_phone_kind)
                VALUES (N'Jordan', N'Rivera', N'jordan.rivera@example.org', N'+17345550188', N'mobile')
                """);

        long broadcastId = insert("""
                INSERT INTO dbo.outreach_broadcasts
                    (school_id, title, body_text, channels_json, priority, status, created_by_user_id)
                VALUES (%d, N'Bus delay', N'Bus 14 is running 10 minutes late.', N'["sms"]', N'routine', N'sending', %d)
                """.formatted(schoolId, districtAdminId));
        deliveryId = insert("""
                INSERT INTO dbo.outreach_deliveries
                    (broadcast_id, guardian_id, channel, destination_e164_or_email, status, provider_message_id)
                VALUES (%d, %d, N'sms', N'+17345550188', N'sent', N'SM99887766554433221100')
                """.formatted(broadcastId, guardianId));

        accessService = new CommsAccessService();
        byte[] kekBytes = "smtp-test-kek-32-bytes-012345678".getBytes(StandardCharsets.US_ASCII);
        DistrictEnvelopeCipher cipher = new DistrictEnvelopeCipher(KeyRing.of(new KeyEncryptionKey("kek-v1", kekBytes)));
        configService = new CommsProviderConfigService(accessService, cipher, new AppLockService(), new MockEnvironment());
        eventService = new CommsDeliveryEventService(accessService);
        optOutService = new ContactOptOutService();
        OutreachSettings settings = OutreachSettings.from(new MockEnvironment(), Clock.fixed(DAYTIME, DETROIT));
        complianceGuard = new OutreachComplianceGuard(optOutService, settings);
        signatureVerifier = new TwilioWebhookSignatureVerifier();
        webhookService = new CommsWebhookService(configService, eventService, optOutService, signatureVerifier);
    }

    @AfterAll
    static void cleanup() {
        SharedSqlServer.dropDatabaseQuietly(db);
    }

    @Test
    void pureJdkSmtpWireClientAndSenderHandleAuthDotStuffing4xx5xxHeaderInjectionAndZeroPiiEvents() throws Exception {
        try (FakeSmtpServer smtp = new FakeSmtpServer("PLAIN")) {
            configService.saveSmtpConfig(
                    ds, DISTRICT_SLUG, districtAdminId,
                    new SaveSmtpConfigCommand(
                            true, "127.0.0.1", smtp.port(), "starttls",
                            "relay-user", "noreply@lakeview.test", "Lakeview Schools", "relay-pass-42"));

            SmtpWireClient loopbackClient = new SmtpWireClient(
                    (SSLSocketFactory) SSLSocketFactory.getDefault(), 5_000, 5_000, true);
            SmtpCommsSender sender = new SmtpCommsSender(
                    accessService, configService, eventService, loopbackClient, null, null);

            // 1. Outreach email with dot-leading line (RFC 5321 dot-stuffing).
            String secretRecipient = "parent.private@example.org";
            OutreachSendResult outreachResult = sender.sendEmail(
                    ds, DISTRICT_SLUG,
                    new OutreachSendRequest(
                            101L, 1L, OutreachChannel.EMAIL, secretRecipient,
                            "School newsletter", "Line one\n.Dot-leading line\nLine three", false));
            assertThat(outreachResult.sent()).isTrue();
            assertThat(outreachResult.providerMessageId()).contains("@lakeview.test");

            FakeSmtpServer.CapturedEmail first = smtp.captured().get(0);
            assertThat(first.authLine()).startsWith("AUTH PLAIN ");
            assertThat(first.mailFrom()).isEqualTo("MAIL FROM:<noreply@lakeview.test>");
            assertThat(first.rcptTo()).isEqualTo("RCPT TO:<" + secretRecipient + ">");
            assertThat(first.rawData()).contains("\n..Dot-leading line\n");

            // 2. OTP email dispatch.
            String otpCode = "847291";
            SmtpSendOutcome otpOutcome = sender.sendOtp(ds, DISTRICT_SLUG, "Lakeview Schools", secretRecipient, otpCode);
            assertThat(otpOutcome.ok()).isTrue();

            // 3. Scheduled count-only report email.
            CountOnlyReportEmail report = new CountOnlyReportEmail(
                    DISTRICT_SLUG, 5L, 9L, "Daily Attendance Counts", districtAdminId,
                    "superintendent@lakeview.test",
                    List.of(new CountOnlyReportEmail.BlockSummary(
                            "b1", "Summary", List.of("Grade", "Count"),
                            List.of(Map.of("Grade", "10", "Count", 120)))),
                    DAYTIME);
            assertThat(sender.sendReportEmail(ds, report).ok()).isTrue();

            // 4. Test email updates last_test_status = 'succeeded'.
            TestDispatchResult testRes = sender.sendTestEmail(
                    ds, DISTRICT_SLUG, "Lakeview Schools", districtAdminId, "admin@lakeview.test");
            assertThat(testRes.ok()).isTrue();
            assertThat(configService.getSmtpConfigView(ds, districtAdminId).lastTestStatus())
                    .isEqualTo(CommsProviderModels.TEST_SUCCEEDED);

            // 5. CR/LF header injection MUST be rejected before touching the wire.
            SmtpRuntimeConfig runtimeCfg = configService.resolveEffectiveSmtpConfig(ds, DISTRICT_SLUG).orElseThrow();
            assertThatThrownBy(() -> loopbackClient.send(
                    runtimeCfg,
                    new SmtpMessage("noreply@lakeview.test", "Lakeview", "a@b.test", "Bad\r\nBcc: evil@attacker.test", "hi")))
                    .isInstanceOf(IllegalArgumentException.class);
            OutreachSendResult injected = sender.sendEmail(
                    ds, DISTRICT_SLUG,
                    new OutreachSendRequest(
                            102L, 1L, OutreachChannel.EMAIL, "a@b.test",
                            "Injected\nSubject: forged", "body", false));
            assertThat(injected.sent()).isFalse();
            assertThat(injected.retryable()).isFalse();
            assertThat(injected.errorCode()).isEqualTo("header_injection_rejected");

            // 6. 4xx reply -> retryable failure; 5xx reply -> permanent failure.
            smtp.setNextRcptCode(451);
            OutreachSendResult tempFail = sender.sendEmail(
                    ds, DISTRICT_SLUG,
                    new OutreachSendRequest(103L, 1L, OutreachChannel.EMAIL, "temp@example.org", "Hi", "Body", false));
            assertThat(tempFail.sent()).isFalse();
            assertThat(tempFail.retryable()).isTrue();
            assertThat(tempFail.errorCode()).isEqualTo("smtp_4xx");

            smtp.setNextRcptCode(550);
            OutreachSendResult permFail = sender.sendEmail(
                    ds, DISTRICT_SLUG,
                    new OutreachSendRequest(104L, 1L, OutreachChannel.EMAIL, "bad@example.org", "Hi", "Body", false));
            assertThat(permFail.sent()).isFalse();
            assertThat(permFail.retryable()).isFalse();
            assertThat(permFail.errorCode()).isEqualTo("smtp_5xx");

            // 7. Non-loopback host without STARTTLS MUST fail closed with smtp_tls_required even when loopback seam is on.
            SmtpWireClient strictClient = new SmtpWireClient();
            SmtpSendOutcome strictNoTls = strictClient.send(runtimeCfg, new SmtpMessage(
                    "noreply@lakeview.test", "Lakeview", "a@b.test", "Strict TLS", "Body"));
            assertThat(strictNoTls.ok()).isFalse();
            assertThat(strictNoTls.errorCode()).isEqualTo("smtp_tls_required");

            // 8. Verify dbo.comms_delivery_events contains ONLY SHA-256 hashes — ZERO plaintext emails or OTP codes!
            try (Connection c = connect();
                    Statement s = c.createStatement();
                    ResultSet rs = s.executeQuery("""
                            SELECT recipient_hash_sha256, error_summary, external_message_id
                            FROM dbo.comms_delivery_events
                            """)) {
                int count = 0;
                while (rs.next()) {
                    count++;
                    String hash = rs.getString("recipient_hash_sha256");
                    String summary = rs.getString("error_summary");
                    assertThat(hash).matches("^[0-9a-f]{64}$");
                    if (summary != null) {
                        assertThat(summary).doesNotContain(secretRecipient).doesNotContain(otpCode);
                    }
                }
                assertThat(count).isGreaterThanOrEqualTo(6);
            }

            CommsHealthSummary health = eventService.loadHealthSummary(ds, districtAdminId, null, null);
            assertThat(health.emailsDelivered7d()).isGreaterThanOrEqualTo(3);
            assertThat(health.failedOrBounced7d()).isGreaterThanOrEqualTo(3);
        }
    }

    @Test
    void twilioWebhookEnforcesHmacSha1ProcessesStopHelpStartAndReconcilesDeliveryStatus() throws SQLException {
        configService.saveTwilioConfig(
                ds, DISTRICT_SLUG, districtAdminId,
                new SaveTwilioConfigCommand(
                        true, TWILIO_SID, "+17345550100", "https://lakeview.test", TWILIO_AUTH_TOKEN));

        Map<String, String> stopParams = Map.of(
                "From", "+17345550188",
                "Body", "STOP",
                "MessageSid", "SM-INBOUND-STOP-01");

        // 1. Missing or forged signature -> fail-closed with ZERO DB writes!
        InboundSmsOutcome missingSig = webhookService.handleInboundSms(
                ds, DISTRICT_SLUG, "Lakeview Schools",
                "/webhooks/twilio/sms-inbound", "https://lakeview.test", null, stopParams, null);
        assertThat(missingSig.signatureValid()).isFalse();
        assertThat(optOutService.isOptedOut(ds, OutreachChannel.SMS, "+17345550188")).isFalse();

        InboundSmsOutcome forgedSig = webhookService.handleInboundSms(
                ds, DISTRICT_SLUG, "Lakeview Schools",
                "/webhooks/twilio/sms-inbound", "https://lakeview.test", null, stopParams, "Zm9yZ2Vk");
        assertThat(forgedSig.signatureValid()).isFalse();
        assertThat(optOutService.isOptedOut(ds, OutreachChannel.SMS, "+17345550188")).isFalse();

        // 2. Valid HMAC-SHA1 STOP -> writes opted-out row into dbo.sms_opt_outs + syncs guardians.sms_opted_out_at!
        String validStopSig = signatureVerifier.computeSignature(
                "https://lakeview.test/webhooks/twilio/sms-inbound", stopParams, TWILIO_AUTH_TOKEN);
        InboundSmsOutcome stopOutcome = webhookService.handleInboundSms(
                ds, DISTRICT_SLUG, "Lakeview Schools",
                "/webhooks/twilio/sms-inbound", "https://lakeview.test", null, stopParams, validStopSig);
        assertThat(stopOutcome.signatureValid()).isTrue();
        assertThat(stopOutcome.keywordAction()).isEqualTo("stop");
        assertThat(stopOutcome.twimlXml()).contains("<Response><Message>").contains("unsubscribed");

        assertThat(optOutService.isOptedOut(ds, OutreachChannel.SMS, "+17345550188")).isTrue();
        assertThat(guardianSmsOptOutSet(guardianId)).isTrue();

        // 3. TwilioCommsSender.sendTestSms MUST suppress an opted-out phone number!
        TwilioTransportPort stubPort = new TwilioTransportPort() {
            @Override
            public TwilioSendOutcome sendSms(TwilioRuntimeConfig c, String slug, String to, String body, boolean em) {
                return TwilioSendOutcome.success("SM-TEST-OK-1", 201);
            }

            @Override
            public TwilioSendOutcome placeVoiceCall(TwilioRuntimeConfig c, String slug, String to, String body, boolean em) {
                return TwilioSendOutcome.success("CA-TEST-OK-1", 201);
            }
        };
        TwilioCommsSender twilioSender = new TwilioCommsSender(
                accessService, configService, eventService, complianceGuard, singletonProvider(stubPort), null);

        TestDispatchResult suppressedTest = twilioSender.sendTestSms(
                ds, DISTRICT_SLUG, "Lakeview Schools", districtAdminId, "+17345550188");
        assertThat(suppressedTest.ok()).isFalse();
        assertThat(suppressedTest.status()).isEqualTo(CommsProviderModels.STATUS_SUPPRESSED_OPT_OUT);

        // 4. Valid HELP keyword -> returns compliant TwiML help message.
        Map<String, String> helpParams = Map.of("From", "+17345550188", "Body", "HELP", "MessageSid", "SM-HELP-1");
        String helpSig = signatureVerifier.computeSignature(
                "https://lakeview.test/webhooks/twilio/sms-inbound", helpParams, TWILIO_AUTH_TOKEN);
        InboundSmsOutcome helpOutcome = webhookService.handleInboundSms(
                ds, DISTRICT_SLUG, "Lakeview Schools",
                "/webhooks/twilio/sms-inbound", "https://lakeview.test", null, helpParams, helpSig);
        assertThat(helpOutcome.signatureValid()).isTrue();
        assertThat(helpOutcome.keywordAction()).isEqualTo("help");
        assertThat(helpOutcome.twimlXml()).contains("Lakeview Schools");

        // 5. Valid START keyword -> resubscribes and allows test SMS!
        Map<String, String> startParams = Map.of("From", "+17345550188", "Body", "START", "MessageSid", "SM-START-1");
        String startSig = signatureVerifier.computeSignature(
                "https://lakeview.test/webhooks/twilio/sms-inbound", startParams, TWILIO_AUTH_TOKEN);
        InboundSmsOutcome startOutcome = webhookService.handleInboundSms(
                ds, DISTRICT_SLUG, "Lakeview Schools",
                "/webhooks/twilio/sms-inbound", "https://lakeview.test", null, startParams, startSig);
        assertThat(startOutcome.signatureValid()).isTrue();
        assertThat(optOutService.isOptedOut(ds, OutreachChannel.SMS, "+17345550188")).isFalse();

        TestDispatchResult allowedTest = twilioSender.sendTestSms(
                ds, DISTRICT_SLUG, "Lakeview Schools", districtAdminId, "+17345550188");
        assertThat(allowedTest.ok()).isTrue();
        assertThat(allowedTest.externalMessageId()).isEqualTo("SM-TEST-OK-1");

        // 6. Valid status callback -> reconciles dbo.outreach_deliveries by provider_message_id!
        Map<String, String> statusParams = Map.of(
                "MessageSid", "SM99887766554433221100",
                "MessageStatus", "delivered",
                "To", "+17345550188");
        String statusSig = signatureVerifier.computeSignature(
                "https://lakeview.test/webhooks/twilio/status", statusParams, TWILIO_AUTH_TOKEN);
        StatusCallbackOutcome statusRes = webhookService.handleStatusCallback(
                ds, DISTRICT_SLUG, "/webhooks/twilio/status", "https://lakeview.test", null, statusParams, statusSig);
        assertThat(statusRes.signatureValid()).isTrue();
        assertThat(statusRes.matchedDelivery()).isTrue();
        assertThat(statusRes.mappedStatus()).isEqualTo(CommsProviderModels.STATUS_DELIVERED);
        assertThat(deliveryStatus(deliveryId)).isEqualTo("delivered");

        // 7. P0-29 (FCC 2025 TCPA): REVOKE, OPT OUT, OPT-OUT, and natural-language phrases immediately opt out!
        for (String phrase : List.of("REVOKE", "OPT OUT", "opt-out", "Please stop texting me", "Do not text", "Remove me")) {
            String phone = "+17345550166";
            Map<String, String> revParams = Map.of("From", phone, "Body", phrase, "MessageSid", "SM-REV-" + Math.abs(phrase.hashCode()));
            String revSig = signatureVerifier.computeSignature(
                    "https://lakeview.test/webhooks/twilio/sms-inbound", revParams, TWILIO_AUTH_TOKEN);
            InboundSmsOutcome revRes = webhookService.handleInboundSms(
                    ds, DISTRICT_SLUG, "Lakeview Schools",
                    "/webhooks/twilio/sms-inbound", "https://lakeview.test", null, revParams, revSig);
            assertThat(revRes.signatureValid()).isTrue();
            assertThat(revRes.keywordAction()).isEqualTo("stop");
            assertThat(optOutService.isOptedOut(ds, OutreachChannel.SMS, phone)).isTrue();
            // Reset via START for next phrase check
            optOutService.processInboundSmsKeyword(ds, phone, "START");
        }

        // 8. P0-29: Unmatched free-text reply is persisted into dbo.comms_inbound_review_queue (+14 calendar days SLA).
        Map<String, String> freeTextParams = Map.of(
                "From", "+17345550155",
                "Body", "Wrong number, please take my phone off your school list",
                "MessageSid", "SM-FREETEXT-1");
        String freeTextSig = signatureVerifier.computeSignature(
                "https://lakeview.test/webhooks/twilio/sms-inbound", freeTextParams, TWILIO_AUTH_TOKEN);
        InboundSmsOutcome freeTextOutcome = webhookService.handleInboundSms(
                ds, DISTRICT_SLUG, "Lakeview Schools",
                "/webhooks/twilio/sms-inbound", "https://lakeview.test", null, freeTextParams, freeTextSig);
        assertThat(freeTextOutcome.signatureValid()).isTrue();
        assertThat(freeTextOutcome.keywordAction()).isEqualTo("queued_review");
        try (Connection c = connect();
                PreparedStatement ps = c.prepareStatement("""
                        SELECT status, DATEDIFF(day, received_at, due_by_at) AS sla_days
                        FROM dbo.comms_inbound_review_queue
                        WHERE from_address = N'+17345550155'
                        """);
                ResultSet rs = ps.executeQuery()) {
            assertThat(rs.next()).isTrue();
            assertThat(rs.getString("status")).isEqualTo("pending");
            assertThat(rs.getInt("sla_days")).isEqualTo(14);
        }

        // 9. P1-32: Signed Twilio voice webhook prompt + DTMF 9 opt-out + 8:00 AM TCPA quiet-hours end!
        Map<String, String> voiceInitParams = Map.of(
                "CallSid", "CA-VOICE-1", "From", "+17345550100", "To", "+17345550188", "Direction", "outbound-api");
        String voiceInitSig = signatureVerifier.computeSignature(
                "https://lakeview.test/webhooks/twilio/voice", voiceInitParams, TWILIO_AUTH_TOKEN);
        InboundSmsOutcome gatherRes = webhookService.handleInboundVoice(
                ds, DISTRICT_SLUG, "Lakeview Schools",
                "/webhooks/twilio/voice", "https://lakeview.test", null, voiceInitParams, voiceInitSig);
        assertThat(gatherRes.signatureValid()).isTrue();
        assertThat(gatherRes.keywordAction()).isEqualTo("voice_gather");
        assertThat(gatherRes.twimlXml()).contains("<Gather").contains("press 9");

        Map<String, String> voiceDtmfParams = Map.of(
                "CallSid", "CA-VOICE-1", "From", "+17345550100", "To", "+17345550188",
                "Direction", "outbound-api", "Digits", "9");
        String voiceDtmfSig = signatureVerifier.computeSignature(
                "https://lakeview.test/webhooks/twilio/voice", voiceDtmfParams, TWILIO_AUTH_TOKEN);
        InboundSmsOutcome dtmfRes = webhookService.handleInboundVoice(
                ds, DISTRICT_SLUG, "Lakeview Schools",
                "/webhooks/twilio/voice", "https://lakeview.test", null, voiceDtmfParams, voiceDtmfSig);
        assertThat(dtmfRes.signatureValid()).isTrue();
        assertThat(dtmfRes.keywordAction()).isEqualTo("voice_opt_out");
        assertThat(dtmfRes.twimlXml()).contains("<Say>").contains("unsubscribed").contains("<Hangup/>");
        assertThat(optOutService.isOptedOut(ds, OutreachChannel.VOICE, "+17345550188")).isTrue();

        assertThat(OutreachSettings.DEFAULT_QUIET_END).isEqualTo(LocalTime.of(8, 0));
        OutreachSettings defaultSettings = OutreachSettings.defaults();
        assertThat(defaultSettings.isQuietHours(
                ZonedDateTime.of(2026, 10, 14, 7, 30, 0, 0, DETROIT).toInstant())).isTrue();
        assertThat(defaultSettings.isQuietHours(
                ZonedDateTime.of(2026, 10, 14, 8, 0, 0, 0, DETROIT).toInstant())).isFalse();
    }

    /** Minimal pure-JDK loopback SMTP server for wire-protocol integration testing. */
    static final class FakeSmtpServer implements AutoCloseable {

        record CapturedEmail(String authLine, String mailFrom, String rcptTo, String rawData) {}

        private final ServerSocket serverSocket;
        private final String authMethods;
        private final CopyOnWriteArrayList<CapturedEmail> captured = new CopyOnWriteArrayList<>();
        private final AtomicInteger nextRcptCode = new AtomicInteger(250);
        private final Thread acceptThread;
        private volatile boolean running = true;

        FakeSmtpServer(String authMethods) throws IOException {
            this.authMethods = authMethods;
            this.serverSocket = new ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"));
            this.acceptThread = Thread.ofVirtual().start(this::acceptLoop);
        }

        int port() {
            return serverSocket.getLocalPort();
        }

        List<CapturedEmail> captured() {
            return captured;
        }

        void setNextRcptCode(int code) {
            nextRcptCode.set(code);
        }

        private void acceptLoop() {
            while (running) {
                try {
                    Socket client = serverSocket.accept();
                    Thread.ofVirtual().start(() -> handleClient(client));
                } catch (IOException e) {
                    if (running) {
                        break;
                    }
                }
            }
        }

        private void handleClient(Socket client) {
            try (client;
                    BufferedReader in = new BufferedReader(new InputStreamReader(client.getInputStream(), StandardCharsets.UTF_8));
                    BufferedWriter out = new BufferedWriter(new OutputStreamWriter(client.getOutputStream(), StandardCharsets.UTF_8))) {
                write(out, "220 loopback-smtp.local ESMTP Ready");
                String authLine = null;
                String mailFrom = null;
                String rcptTo = null;

                String line;
                while ((line = in.readLine()) != null) {
                    if (line.startsWith("EHLO")) {
                        write(out, "250-loopback-smtp.local");
                        write(out, "250 AUTH " + authMethods);
                    } else if (line.startsWith("AUTH PLAIN")) {
                        authLine = line;
                        write(out, "235 2.7.0 Authentication successful");
                    } else if (line.startsWith("MAIL FROM:")) {
                        mailFrom = line;
                        write(out, "250 2.1.0 OK");
                    } else if (line.startsWith("RCPT TO:")) {
                        rcptTo = line;
                        int code = nextRcptCode.getAndSet(250);
                        if (code == 250) {
                            write(out, "250 2.1.5 OK");
                        } else {
                            write(out, code + " Simulated relay error");
                        }
                    } else if (line.equals("DATA")) {
                        write(out, "354 End data with <CR><LF>.<CR><LF>");
                        StringBuilder data = new StringBuilder();
                        String dLine;
                        while ((dLine = in.readLine()) != null) {
                            if (".".equals(dLine)) {
                                break;
                            }
                            data.append(dLine).append('\n');
                        }
                        captured.add(new CapturedEmail(authLine, mailFrom, rcptTo, data.toString()));
                        write(out, "250 2.0.0 Queued");
                    } else if (line.equals("QUIT")) {
                        write(out, "221 2.0.0 Bye");
                        break;
                    } else {
                        write(out, "500 Unknown command");
                    }
                }
            } catch (IOException ignored) {
                // Client disconnected
            }
        }

        private static void write(BufferedWriter out, String line) throws IOException {
            out.write(line);
            out.write("\r\n");
            out.flush();
        }

        @Override
        public void close() throws IOException {
            running = false;
            serverSocket.close();
            acceptThread.interrupt();
        }
    }

    private static <T> ObjectProvider<T> singletonProvider(T instance) {
        return new ObjectProvider<>() {
            @Override
            public T getObject() {
                return instance;
            }

            @Override
            public T getIfAvailable() {
                return instance;
            }

            @Override
            public T getIfUnique() {
                return instance;
            }
        };
    }

    private static boolean guardianSmsOptOutSet(long gId) throws SQLException {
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

    private static TenantDescriptor district() {
        return new TenantDescriptor(
                DISTRICT_SLUG, "Lakeview Schools", Set.of("lakeview.test"),
                SharedSqlServer.jdbcUrl(db), null,
                SharedSqlServer.username(), SharedSqlServer.password(),
                null, null, TenantDescriptor.STATUS_ACTIVE);
    }

    private static Connection connect() throws SQLException {
        return DriverManager.getConnection(
                SharedSqlServer.jdbcUrl(db), SharedSqlServer.username(), SharedSqlServer.password());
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
}
