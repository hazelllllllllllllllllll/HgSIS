package org.hydrogen.comms;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.net.URI;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.sql.DataSource;
import org.hydrogen.HydrogenApplication;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.db.tenancy.TenantRegistry;
import org.hydrogen.db.test.SharedSqlServer;
import org.hydrogen.domain.outreach.ContactOptOutService;
import org.hydrogen.domain.outreach.OutreachAccessDeniedException;
import org.hydrogen.domain.outreach.provider.CommsDeliveryEventService;
import org.hydrogen.domain.outreach.provider.CommsProviderConfigService;
import org.hydrogen.domain.outreach.provider.CommsProviderModels.SaveTwilioConfigCommand;
import org.hydrogen.domain.outreach.provider.TwilioWebhookSignatureVerifier;
import org.hydrogen.domain.outreach.provider.VoiceRelayTokenPort;
import org.hydrogen.voice.relay.ConversationRelaySessionListener;
import org.hydrogen.voice.relay.RelayReply;
import org.hydrogen.voice.relay.RelayTokenService;
import org.hydrogen.voice.relay.RelayTokenService.RelayTokenClaims;
import org.hydrogen.voice.twilio.DispatchResult;
import org.hydrogen.voice.twilio.OutreachDispatcher;
import org.hydrogen.voice.twilio.OutreachMessage;
import org.hydrogen.voice.twilio.Priority;
import org.hydrogen.voice.twilio.QuietHoursGuard;
import org.hydrogen.voice.twilio.SimulatorOutreachTransport;
import org.hydrogen.voice.twilio.SmsOptOutStore;
import org.hydrogen.voice.twilio.StopHelpProcessor;
import org.hydrogen.web.outreach.TwilioWebhookController;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.json.JsonMapper;

/**
 * Full Spring Boot + live {@link SharedSqlServer} integration test verifying Track 5B:
 * <ol>
 *   <li>{@link DistrictDatabaseSmsOptOutStore} persists {@code STOP} across restarts, suppresses
 *       {@link Priority#EMERGENCY} SMS in {@link OutreachDispatcher}, preserves staff-lift prohibition
 *       on carrier {@code STOP}, re-enables on subscriber {@code START}, and fails closed on unknown
 *       districts.</li>
 *   <li>{@code POST /webhooks/twilio/voice} and {@code POST /webhooks/twilio/conversation-relay/twiml}
 *       reject missing/forged signatures with {@code 403 Forbidden} and succeed with compliant TwiML
 *       when HMAC-SHA1 signed (exercising {@code TwilioVoiceSecurityConfig} at {@code @Order(5)}).</li>
 *   <li>{@link DistrictConversationRelayListener} handles {@code setup}, DTMF {@code 9} opt-out,
 *       spoken {@code "please stop calling"} opt-out, and free-text review queue insertion in
 *       {@code dbo.comms_inbound_review_queue}.</li>
 * </ol>
 */
@ActiveProfiles("conformance")
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@SpringBootTest(
        classes = HydrogenApplication.class,
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "spring.main.banner-mode=off",
            "hydrogen.worker.scheduler.polling-interval-ms=60000",
            "hydrogen.voice.relay-token-secret=t5b-live-relay-hmac-secret-key-32-bytes!"
        })
class TwilioDbOptOutAndRelayIntegrationTest {

    private static final String DISTRICT_SLUG = "district-a";
    private static final String HOST_A = "district-a.localtest.me";
    private static final String TWILIO_SID = "AC11223344556677889900aabbccddeeff";
    private static final String TWILIO_AUTH_TOKEN = "t5b-twilio-auth-token-secret-998877";
    private static final ZoneId DETROIT = ZoneId.of("America/Detroit");
    private static final Instant DAYTIME =
            ZonedDateTime.of(2026, 10, 15, 11, 0, 0, 0, DETROIT).toInstant();
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private static String dbPrefix;
    private static TenantPoolManager appPools;
    private static ConfigurableApplicationContext appContext;

    @Value("${local.server.port}")
    int port;

    @Autowired
    TenantRegistry registry;

    @Autowired
    TenantPoolManager pools;

    @Autowired
    SmsOptOutStore smsOptOutStore;

    @Autowired
    StopHelpProcessor stopHelpProcessor;

    @Autowired
    ConversationRelaySessionListener relayListener;

    @Autowired
    RelayTokenService relayTokenService;

    @Autowired
    VoiceRelayTokenPort relayTokenPort;

    @Autowired
    CommsProviderConfigService commsConfigService;

    @Autowired
    ContactOptOutService contactOptOutService;

    @Autowired
    TwilioWebhookSignatureVerifier signatureVerifier;

    @Autowired
    void captureLifecycleBeans(TenantPoolManager pools, ConfigurableApplicationContext context) {
        appPools = pools;
        appContext = context;
    }

    @DynamicPropertySource
    static void registerProperties(DynamicPropertyRegistry registry) {
        if (dbPrefix == null) {
            dbPrefix = SharedSqlServer.uniqueIdentifier("t5btw") + "_";
        }
        registry.add("HYDROGEN_SQL_URL", SharedSqlServer::serverJdbcUrl);
        registry.add("HYDROGEN_SQL_USER", SharedSqlServer::username);
        registry.add("HYDROGEN_SQL_PASSWORD", SharedSqlServer::password);
        registry.add("hydrogen.conformance.db-prefix", () -> dbPrefix);
        registry.add("hydrogen.conformance.seed-count", () -> "0");
    }

    @BeforeAll
    static void ensureSqlServerReady() {
        SharedSqlServer.serverJdbcUrl();
    }

    @AfterAll
    static void dropPrefixedDatabases() {
        if (appPools != null) {
            appPools.close();
            appPools = null;
        }
        if (appContext != null) {
            try {
                if (appContext.containsBean("devSeedRunner")) {
                    Object runner = appContext.getBean("devSeedRunner");
                    if (runner instanceof AutoCloseable closeable) {
                        closeable.close();
                    }
                }
            } catch (Exception ignored) {
                // Best-effort close before dropping prefixed databases
            }
            appContext = null;
        }
        if (dbPrefix != null) {
            SharedSqlServer.dropDatabaseQuietly(dbPrefix + "hydrogen_control");
            SharedSqlServer.dropDatabaseQuietly(dbPrefix + "hydrogen_ops");
            SharedSqlServer.dropDatabaseQuietly(dbPrefix + "district_a");
            SharedSqlServer.dropDatabaseQuietly(dbPrefix + "district_b");
        }
    }

    @Test
    void databaseSmsOptOutStorePersistsAcrossRestartsBlocksEmergencySmsAndReEnablesOnStart() {
        assertThat(smsOptOutStore).isInstanceOf(DistrictDatabaseSmsOptOutStore.class);

        TenantDescriptor tenantA = registry.findBySlug(DISTRICT_SLUG).orElseThrow();
        DataSource dsA = pools.primaryFor(tenantA);
        JdbcClient jdbc = JdbcClient.create(dsA);

        long adminId = jdbc.sql("SELECT id FROM dbo.users WHERE email = N'admin@a.test'")
                .query(Long.class)
                .single();

        String guardianPhone = "+17345550161";
        long guardianId = jdbc.sql("""
                        INSERT INTO dbo.guardians (first_name, last_name, email, phone_mobile, preferred_phone_kind)
                        VALUES (N'Casey', N'Optout', N'casey.optout@example.test', ?, N'mobile');
                        SELECT CAST(SCOPE_IDENTITY() AS BIGINT)""")
                .param(guardianPhone)
                .query(Long.class)
                .single();

        // Fail closed on unknown district slug.
        assertThatThrownBy(() -> smsOptOutStore.isOptedOut("unknown-district", guardianPhone))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> smsOptOutStore.optOut("unknown-district", guardianPhone, DAYTIME))
                .isInstanceOf(IllegalStateException.class);

        // Process inbound STOP via wired StopHelpProcessor -> writes dbo.sms_opt_outs + guardians.sms_opted_out_at.
        StopHelpProcessor.ProcessResult stopRes =
                stopHelpProcessor.process(DISTRICT_SLUG, guardianPhone, "STOP", null);
        assertThat(stopRes.action()).isEqualTo(StopHelpProcessor.Action.OPT_OUT);

        // Simulate restart: construct a brand-new DistrictDatabaseSmsOptOutStore with zero in-memory state.
        DistrictDatabaseSmsOptOutStore restartedStore =
                new DistrictDatabaseSmsOptOutStore(registry, pools, contactOptOutService);
        assertThat(restartedStore.isOptedOut(DISTRICT_SLUG, guardianPhone)).isTrue();

        Timestamp guardianOptOutAt = jdbc.sql("SELECT sms_opted_out_at FROM dbo.guardians WHERE id = ?")
                .param(guardianId)
                .query(Timestamp.class)
                .optional()
                .orElse(null);
        assertThat(guardianOptOutAt).isNotNull();

        // Carrier STOP blocks even Priority.EMERGENCY SMS in OutreachDispatcher!
        QuietHoursGuard quietHours = new QuietHoursGuard(LocalTime.of(21, 0), LocalTime.of(7, 0), DETROIT);
        SimulatorOutreachTransport transport = new SimulatorOutreachTransport();
        OutreachDispatcher dispatcher = new OutreachDispatcher(
                quietHours, restartedStore, transport, Clock.fixed(DAYTIME, DETROIT));

        DispatchResult suppressed = dispatcher.dispatch(new OutreachMessage(
                DISTRICT_SLUG,
                org.hydrogen.voice.twilio.OutreachChannel.SMS,
                Priority.EMERGENCY,
                guardianPhone,
                "Emergency weather dismissal"));
        assertThat(suppressed.status()).isEqualTo(DispatchResult.Status.SUPPRESSED_STOP_OPT_OUT);
        assertThat(transport.recordedDeliveries()).isEmpty();

        // Staff-lift prohibition on carrier STOP remains intact.
        assertThatThrownBy(() -> contactOptOutService.revokeOptOut(
                dsA,
                adminId,
                org.hydrogen.domain.outreach.OutreachChannel.SMS,
                guardianPhone,
                "staff_override",
                "OVERRIDE"))
                .isInstanceOf(OutreachAccessDeniedException.class);

        // Subscriber START re-enables SMS delivery and clears guardians.sms_opted_out_at.
        StopHelpProcessor.ProcessResult startRes =
                stopHelpProcessor.process(DISTRICT_SLUG, guardianPhone, "START", null);
        assertThat(startRes.action()).isEqualTo(StopHelpProcessor.Action.OPT_IN);
        assertThat(restartedStore.isOptedOut(DISTRICT_SLUG, guardianPhone)).isFalse();

        Timestamp clearedOptOutAt = jdbc.sql("SELECT sms_opted_out_at FROM dbo.guardians WHERE id = ?")
                .param(guardianId)
                .query(Timestamp.class)
                .optional()
                .orElse(null);
        assertThat(clearedOptOutAt).isNull();

        DispatchResult sentAfterStart = dispatcher.dispatch(new OutreachMessage(
                DISTRICT_SLUG,
                org.hydrogen.voice.twilio.OutreachChannel.SMS,
                Priority.EMERGENCY,
                guardianPhone,
                "Emergency weather update"));
        assertThat(sentAfterStart.status()).isEqualTo(DispatchResult.Status.SENT);
        assertThat(transport.recordedDeliveries()).hasSize(1);
    }

    @Test
    void voiceAndConversationRelayTwimlEndpointsFailClosedOnUnsignedAndReturnSignedTwiml() throws Exception {
        TenantDescriptor tenantA = registry.findBySlug(DISTRICT_SLUG).orElseThrow();
        DataSource dsA = pools.primaryFor(tenantA);
        long adminId = JdbcClient.create(dsA)
                .sql("SELECT id FROM dbo.users WHERE email = N'admin@a.test'")
                .query(Long.class)
                .single();

        var savedTwilio = commsConfigService.saveTwilioConfig(
                dsA,
                DISTRICT_SLUG,
                adminId,
                new SaveTwilioConfigCommand(
                        true,
                        TWILIO_SID,
                        "+17345550100",
                        "https://" + HOST_A,
                        TWILIO_AUTH_TOKEN));
        assertThat(savedTwilio.ok()).isTrue();
        assertThat(relayTokenPort.isRelayEnabled()).isTrue();

        // 1. POST /webhooks/twilio/voice rejects unsigned & forged signatures with 403.
        Map<String, String> voiceParams = Map.of(
                "CallSid", "CA-T5B-VOICE-01",
                "From", "+17345550100",
                "To", "+17345550162",
                "Direction", "outbound-api",
                "Digits", "9");
        assertThat(postTwilioWebhook("/webhooks/twilio/voice", voiceParams, null).statusCode()).isEqualTo(403);
        assertThat(postTwilioWebhook("/webhooks/twilio/voice", voiceParams, "forged-sig").statusCode()).isEqualTo(403);
        assertThat(contactOptOutService.isOptedOut(
                dsA, org.hydrogen.domain.outreach.OutreachChannel.VOICE, "+17345550162")).isFalse();

        String validVoiceSig = signatureVerifier.computeSignature(
                "https://" + HOST_A + "/webhooks/twilio/voice", voiceParams, TWILIO_AUTH_TOKEN);
        HttpResponse<String> signedVoice = postTwilioWebhook("/webhooks/twilio/voice", voiceParams, validVoiceSig);
        assertThat(signedVoice.statusCode()).isEqualTo(200);
        assertThat(signedVoice.headers().firstValue("Content-Type"))
                .hasValueSatisfying(v -> assertThat(v).contains("xml"));
        assertThat(signedVoice.headers().firstValue("Cache-Control")).hasValue("private, no-store");
        assertThat(signedVoice.headers().firstValue("X-Content-Type-Options")).hasValue("nosniff");
        assertThat(signedVoice.body()).contains("<Say>").contains("unsubscribed");
        assertThat(contactOptOutService.isOptedOut(
                dsA, org.hydrogen.domain.outreach.OutreachChannel.VOICE, "+17345550162")).isTrue();

        // 2. POST /webhooks/twilio/conversation-relay/twiml rejects unsigned & forged with 403.
        Map<String, String> relayParams = Map.of(
                "CallSid", "CA-T5B-RELAY-01",
                "From", "+17345550163",
                "To", "+17345550100",
                "Direction", "inbound");
        assertThat(postTwilioWebhook("/webhooks/twilio/conversation-relay/twiml", relayParams, null).statusCode())
                .isEqualTo(403);
        assertThat(postTwilioWebhook("/webhooks/twilio/conversation-relay/twiml", relayParams, "bad-sig").statusCode())
                .isEqualTo(403);

        String validRelaySig = signatureVerifier.computeSignature(
                "https://" + HOST_A + "/webhooks/twilio/conversation-relay/twiml", relayParams, TWILIO_AUTH_TOKEN);
        HttpResponse<String> signedRelay =
                postTwilioWebhook("/webhooks/twilio/conversation-relay/twiml", relayParams, validRelaySig);
        assertThat(signedRelay.statusCode()).isEqualTo(200);
        assertThat(signedRelay.headers().firstValue("Content-Type"))
                .hasValueSatisfying(v -> assertThat(v).contains("xml"));
        assertThat(signedRelay.headers().firstValue("Cache-Control")).hasValue("private, no-store");
        assertThat(signedRelay.headers().firstValue("X-Content-Type-Options")).hasValue("nosniff");
        assertThat(signedRelay.body())
                .contains("<Response><Connect><ConversationRelay url=\"wss://" + HOST_A
                        + "/webhooks/twilio/conversation-relay?token=");

        Matcher tokenMatcher = Pattern.compile("token=([^\"&<]+)").matcher(signedRelay.body());
        assertThat(tokenMatcher.find()).isTrue();
        String rawToken = URLDecoder.decode(tokenMatcher.group(1), StandardCharsets.UTF_8);
        Optional<RelayTokenClaims> verifiedClaims = relayTokenService.verify(rawToken);
        assertThat(verifiedClaims).isPresent();
        assertThat(verifiedClaims.get().districtSlug()).isEqualTo(DISTRICT_SLUG);
        assertThat(verifiedClaims.get().callSid()).isEqualTo("CA-T5B-RELAY-01");
    }

    @Test
    void conversationRelayListenerHandlesSetupDtmf9SpokenStopAndFreeTextReviewQueue() {
        assertThat(relayListener).isInstanceOf(DistrictConversationRelayListener.class);

        TenantDescriptor tenantA = registry.findBySlug(DISTRICT_SLUG).orElseThrow();
        DataSource dsA = pools.primaryFor(tenantA);
        JdbcClient jdbc = JdbcClient.create(dsA);

        // 1. Setup + DTMF 9 voice opt-out
        String dtmfCallSid = "CA-T5B-DTMF-9";
        String dtmfPhone = "+17345550164";
        RelayTokenClaims dtmfClaims = relayTokenService
                .verify(relayTokenPort.issueRelayToken(DISTRICT_SLUG, dtmfCallSid))
                .orElseThrow();

        relayListener.onSetup(
                dtmfClaims,
                dtmfCallSid,
                JSON.readTree("{\"type\":\"setup\",\"callSid\":\"" + dtmfCallSid + "\",\"from\":\"" + dtmfPhone + "\"}"));

        String dtmfHash = CommsDeliveryEventService.sha256Hex(dtmfPhone);
        int setupEvents = jdbc.sql("""
                        SELECT COUNT(*)
                        FROM dbo.comms_delivery_events
                        WHERE channel = N'voice'
                          AND external_message_id = ?
                          AND error_code = N'voice_relay_setup'
                          AND recipient_hash_sha256 = ?
                        """)
                .params(dtmfCallSid, dtmfHash)
                .query(Integer.class)
                .single();
        assertThat(setupEvents).isEqualTo(1);

        Optional<RelayReply> dtmfReply = relayListener.onDtmf(
                dtmfClaims, "9", JSON.readTree("{\"type\":\"dtmf\",\"digit\":\"9\"}"));
        assertThat(dtmfReply).isPresent();
        assertThat(dtmfReply.get().endSession()).isTrue();
        assertThat(dtmfReply.get().text()).isEqualTo("You have been unsubscribed from automated voice calls. Goodbye.");
        assertThat(contactOptOutService.isOptedOut(
                dsA, org.hydrogen.domain.outreach.OutreachChannel.VOICE, dtmfPhone)).isTrue();

        int dtmfStopEvents = jdbc.sql("""
                        SELECT COUNT(*)
                        FROM dbo.comms_delivery_events
                        WHERE channel = N'voice'
                          AND status = N'inbound_stop'
                          AND external_message_id = ?
                          AND recipient_hash_sha256 = ?
                        """)
                .params(dtmfCallSid, dtmfHash)
                .query(Integer.class)
                .single();
        assertThat(dtmfStopEvents).isEqualTo(1);

        // 2. Spoken "please stop calling" -> immediate voice opt-out + end session
        String spokenStopCallSid = "CA-T5B-SPOKEN-STOP";
        String spokenStopPhone = "+17345550165";
        RelayTokenClaims spokenStopClaims = relayTokenService
                .verify(relayTokenPort.issueRelayToken(DISTRICT_SLUG, spokenStopCallSid))
                .orElseThrow();

        relayListener.onSetup(
                spokenStopClaims,
                spokenStopCallSid,
                JSON.readTree("{\"type\":\"setup\",\"callSid\":\"" + spokenStopCallSid
                        + "\",\"from\":\"" + spokenStopPhone + "\"}"));

        Optional<RelayReply> spokenStopReply = relayListener.onPrompt(
                spokenStopClaims,
                "please stop calling",
                JSON.readTree("{\"type\":\"prompt\",\"voicePrompt\":\"please stop calling\"}"));
        assertThat(spokenStopReply).isPresent();
        assertThat(spokenStopReply.get().endSession()).isTrue();
        assertThat(spokenStopReply.get().text()).contains("unsubscribed");
        assertThat(contactOptOutService.isOptedOut(
                dsA, org.hydrogen.domain.outreach.OutreachChannel.VOICE, spokenStopPhone)).isTrue();

        // 3. Free-text spoken callback request -> inserted into dbo.comms_inbound_review_queue (14-day SLA)
        String callbackCallSid = "CA-T5B-CALLBACK-01";
        String callbackPhone = "+17345550166";
        String spokenRequest = "Please have the attendance desk call me back about tomorrow";
        RelayTokenClaims callbackClaims = relayTokenService
                .verify(relayTokenPort.issueRelayToken(DISTRICT_SLUG, callbackCallSid))
                .orElseThrow();

        relayListener.onSetup(
                callbackClaims,
                callbackCallSid,
                JSON.readTree("{\"type\":\"setup\",\"callSid\":\"" + callbackCallSid
                        + "\",\"from\":\"" + callbackPhone + "\"}"));

        Optional<RelayReply> callbackReply = relayListener.onPrompt(
                callbackClaims,
                spokenRequest,
                JSON.readTree("{\"type\":\"prompt\",\"voicePrompt\":\"" + spokenRequest + "\"}"));
        assertThat(callbackReply).isPresent();
        assertThat(callbackReply.get().endSession()).isFalse();
        assertThat(callbackReply.get().text())
                .doesNotContain("Maya")
                .doesNotContain("Hernandez")
                .doesNotContain("Noor")
                .doesNotContain("Plainwell");

        int queuedRows = jdbc.sql("""
                        SELECT COUNT(*)
                        FROM dbo.comms_inbound_review_queue
                        WHERE channel = N'voice'
                          AND from_address = ?
                          AND raw_body = ?
                          AND status = N'pending'
                          AND DATEDIFF(DAY, received_at, due_by_at) = 14
                        """)
                .params(callbackPhone, spokenRequest)
                .query(Integer.class)
                .single();
        assertThat(queuedRows).isEqualTo(1);
        assertThat(contactOptOutService.isOptedOut(
                dsA, org.hydrogen.domain.outreach.OutreachChannel.VOICE, callbackPhone)).isFalse();

        // Verify zero raw phone numbers ever appeared in comms_delivery_events error_summary.
        int leakedPhones = jdbc.sql("""
                        SELECT COUNT(*)
                        FROM dbo.comms_delivery_events
                        WHERE error_summary LIKE N'%734555%'
                        """)
                .query(Integer.class)
                .single();
        assertThat(leakedPhones).isZero();
    }

    private HttpResponse<String> postTwilioWebhook(
            String path, Map<String, String> form, String signature) throws Exception {
        StringBuilder body = new StringBuilder();
        form.forEach((k, v) -> body.append(body.isEmpty() ? "" : "&")
                .append(URLEncoder.encode(k, StandardCharsets.UTF_8))
                .append('=')
                .append(URLEncoder.encode(v, StandardCharsets.UTF_8)));
        HttpRequest.Builder req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("X-Forwarded-Host", HOST_A)
                .header("X-Forwarded-Proto", "https")
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(body.toString()));
        if (signature != null) {
            req.header(TwilioWebhookController.SIGNATURE_HEADER, signature);
        }
        return HttpClient.newHttpClient().send(req.build(), HttpResponse.BodyHandlers.ofString());
    }
}
