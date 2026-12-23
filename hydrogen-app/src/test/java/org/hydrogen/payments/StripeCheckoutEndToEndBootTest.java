package org.hydrogen.payments;

import static org.assertj.core.api.Assertions.assertThat;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.sql.DataSource;
import org.hydrogen.HydrogenApplication;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.db.tenancy.TenantRegistry;
import org.hydrogen.db.test.SharedSqlServer;
import org.hydrogen.domain.cafeteria.CafeteriaAccountAndShiftService;
import org.hydrogen.domain.cafeteria.CafeteriaAccountAndShiftService.CafeteriaGatewayView;
import org.hydrogen.domain.cafeteria.CafeteriaAccountAndShiftService.SaveCafeteriaGatewayRequest;
import org.hydrogen.domain.fees.FeeGatewayConfigService;
import org.hydrogen.domain.fees.FeePhase2Models.GatewayProfileView;
import org.hydrogen.domain.fees.FeePhase2Models.SaveGatewayProfileRequest;
import org.hydrogen.payments.stripe.StripeCheckoutGatewayProvider;
import org.hydrogen.payments.stripe.StripeWebhookVerifier;
import org.hydrogen.spi.payments.PaymentGatewayProvider;
import org.hydrogen.spi.payments.PaymentGatewayProvider.ConnectionCheckResult;
import org.hydrogen.web.audit.AccessLogRouteSweep;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Full-application {@link SpringBootTest} proving end-to-end Stripe Hosted Checkout and signed
 * webhook settlement across both Student Fees and Cafeteria against live {@link SharedSqlServer}
 * and a loopback Stripe mock {@link HttpServer}.
 */
@ActiveProfiles("conformance")
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@SpringBootTest(
        classes = HydrogenApplication.class,
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "spring.main.banner-mode=off",
            "hydrogen.worker.scheduler.polling-interval-ms=60000",
            "hydrogen.payments.stripe.allow-loopback-api-base=true"
        })
class StripeCheckoutEndToEndBootTest {

    private static final String HOST_A = "district-a.localtest.me";
    private static final String FEES_API_KEY = "sk_test_e2e_fees_key_001";
    private static final String FEES_WEBHOOK_SECRET = "whsec_e2e_fees_secret_001";
    private static final String CAF_API_KEY = "sk_test_e2e_caf_key_002";
    private static final String CAF_WEBHOOK_SECRET = "whsec_e2e_caf_secret_002";
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private static String dbPrefix;
    private static AutoCloseable devSeedRunner;
    private static TenantPoolManager appPools;
    private static HttpServer stripeServer;
    private static String stripeBaseUrl;

    private static final AtomicInteger balanceCalls = new AtomicInteger();
    private static final AtomicInteger sessionSeq = new AtomicInteger();
    private static final AtomicReference<String> lastStripeAuth = new AtomicReference<>();
    private static final AtomicReference<String> lastIdempotencyKey = new AtomicReference<>();
    private static final AtomicReference<String> lastSessionFormBody = new AtomicReference<>();

    @Value("${local.server.port}")
    int port;

    @Autowired
    TenantRegistry tenantRegistry;

    @Autowired
    TenantPoolManager tenantPools;

    @Autowired
    FeeGatewayConfigService feeGatewayConfigService;

    @Autowired
    CafeteriaAccountAndShiftService cafeteriaAccountAndShiftService;

    @Autowired
    List<PaymentGatewayProvider> paymentGatewayProviders;

    @Autowired
    @Qualifier("requestMappingHandlerMapping")
    RequestMappingHandlerMapping handlerMapping;

    @Autowired
    void captureLifecycleBeans(ApplicationContext context, TenantPoolManager pools) {
        devSeedRunner = context.getBean("devSeedRunner", AutoCloseable.class);
        appPools = pools;
    }

    @DynamicPropertySource
    static void registerProperties(DynamicPropertyRegistry registry) {
        if (dbPrefix == null) {
            dbPrefix = SharedSqlServer.uniqueIdentifier("stripe_e2e") + "_";
        }
        registry.add("HYDROGEN_SQL_URL", SharedSqlServer::serverJdbcUrl);
        registry.add("HYDROGEN_SQL_USER", SharedSqlServer::username);
        registry.add("HYDROGEN_SQL_PASSWORD", SharedSqlServer::password);
        registry.add("hydrogen.conformance.db-prefix", () -> dbPrefix);
        registry.add("hydrogen.conformance.seed-count", () -> "0");
    }

    @BeforeAll
    static void setUpStripeMockAndSqlServer() throws IOException {
        SharedSqlServer.serverJdbcUrl();
        stripeServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        stripeServer.createContext("/v1/balance", exchange -> {
            balanceCalls.incrementAndGet();
            lastStripeAuth.set(exchange.getRequestHeaders().getFirst("Authorization"));
            byte[] payload = "{\"object\":\"balance\",\"livemode\":false}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, payload.length);
            exchange.getResponseBody().write(payload);
            exchange.close();
        });
        stripeServer.createContext("/v1/checkout/sessions", exchange -> {
            lastStripeAuth.set(exchange.getRequestHeaders().getFirst("Authorization"));
            lastIdempotencyKey.set(exchange.getRequestHeaders().getFirst("Idempotency-Key"));
            lastSessionFormBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            int seq = sessionSeq.incrementAndGet();
            String sessionId = "cs_test_e2e_" + seq;
            String checkoutUrl = "https://checkout.stripe.com/c/pay/" + sessionId;
            String json = """
                    {"id":"%s","url":"%s","expires_at":1893456000}
                    """.formatted(sessionId, checkoutUrl);
            byte[] payload = json.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, payload.length);
            exchange.getResponseBody().write(payload);
            exchange.close();
        });
        stripeServer.start();
        stripeBaseUrl = "http://127.0.0.1:" + stripeServer.getAddress().getPort();
    }

    @AfterAll
    static void tearDown() throws Exception {
        if (stripeServer != null) {
            stripeServer.stop(0);
            stripeServer = null;
        }
        if (appPools != null) {
            appPools.close();
            appPools = null;
        }
        if (devSeedRunner != null) {
            devSeedRunner.close();
            devSeedRunner = null;
        }
        if (dbPrefix != null) {
            SharedSqlServer.dropDatabaseQuietly(dbPrefix + "hydrogen_control");
            SharedSqlServer.dropDatabaseQuietly(dbPrefix + "hydrogen_ops");
            SharedSqlServer.dropDatabaseQuietly(dbPrefix + "district_a");
            SharedSqlServer.dropDatabaseQuietly(dbPrefix + "district_b");
        }
    }

    @Test
    @Order(1)
    void feesEndToEndCheckoutAndSignedStripeWebhookSettledIdempotently() throws Exception {
        assertThat(paymentGatewayProviders)
                .extracting(PaymentGatewayProvider::providerKey)
                .contains(StripeCheckoutGatewayProvider.PROVIDER_KEY);

        DataSource ds = districtADataSource();
        JdbcClient jdbc = JdbcClient.create(ds);

        long adminUserId = userIdByEmail(jdbc, "admin@a.test");
        long obligationId = jdbc.sql("""
                        SELECT id FROM dbo.fee_student_obligations
                        WHERE idempotency_key = N'DEMO-OB-A1001-AP'
                        """)
                .query(Long.class)
                .single();

        // 1. Configure Stripe Checkout gateway for Fees and test /v1/balance
        GatewayProfileView gw = feeGatewayConfigService.saveGateway(
                ds,
                "district-a",
                adminUserId,
                new SaveGatewayProfileRequest(
                        null,
                        StripeCheckoutGatewayProvider.PROVIDER_KEY,
                        "Stripe Checkout (Fees)",
                        "all",
                        "sandbox",
                        Map.of(
                                StripeCheckoutGatewayProvider.CRED_API_KEY, FEES_API_KEY,
                                StripeCheckoutGatewayProvider.CRED_WEBHOOK_SECRET, FEES_WEBHOOK_SECRET,
                                StripeCheckoutGatewayProvider.CRED_API_BASE_URL, stripeBaseUrl),
                        BigDecimal.ZERO,
                        0,
                        "district",
                        new BigDecimal("1.00"),
                        true));
        assertThat(gw.spiAdapterAvailable()).isTrue();

        int balancesBefore = balanceCalls.get();
        ConnectionCheckResult check = feeGatewayConfigService.testGatewayConnection(
                ds, "district-a", adminUserId, gw.id());
        assertThat(check.ok()).isTrue();
        assertThat(check.mode()).isEqualTo("sandbox");
        assertThat(balanceCalls.get()).isEqualTo(balancesBefore + 1);
        assertThat(lastStripeAuth.get()).isEqualTo("Bearer " + FEES_API_KEY);

        // 2. Family Portal checkout hits /v1/checkout/sessions with Idempotency-Key and returns 303 See Other
        TestBrowser parent = new TestBrowser(port, HOST_A);
        parent.quickSignIn("parent.a@a.test");

        Map<String, String> checkoutForm = new LinkedHashMap<>();
        checkoutForm.put("gatewayId", Long.toString(gw.id()));
        checkoutForm.put("ob", Long.toString(obligationId));
        checkoutForm.put("amt-" + obligationId, "50.00");

        HttpResponse<String> checkoutResp = parent.postWithTokenFrom("/portal/fees", "/portal/fees/checkout", checkoutForm);
        assertThat(checkoutResp.statusCode()).isEqualTo(303);
        String checkoutLocation = checkoutResp.headers().firstValue("Location").orElseThrow();
        assertThat(checkoutLocation).startsWith("https://checkout.stripe.com/c/pay/cs_test_e2e_");

        String intentUuid = jdbc.sql("""
                        SELECT TOP (1) intent_uuid FROM dbo.fee_payment_intents
                        WHERE gateway_id = ? ORDER BY id DESC
                        """)
                .param(gw.id())
                .query(String.class)
                .single();
        long intentId = jdbc.sql("SELECT id FROM dbo.fee_payment_intents WHERE intent_uuid = ?")
                .param(intentUuid)
                .query(Long.class)
                .single();
        String providerSessionId = jdbc.sql("SELECT provider_session_id FROM dbo.fee_payment_intents WHERE id = ?")
                .param(intentId)
                .query(String.class)
                .single();

        assertThat(lastIdempotencyKey.get()).isEqualTo(intentUuid);
        Map<String, String> sentForm = parseForm(lastSessionFormBody.get());
        assertThat(sentForm.get("mode")).isEqualTo("payment");
        assertThat(sentForm.get("client_reference_id")).isEqualTo(intentUuid);
        assertThat(sentForm.get("line_items[0][price_data][unit_amount]")).isEqualTo("5000");
        assertThat(sentForm.get("metadata[module_key]")).isEqualTo(PaymentGatewayProvider.MODULE_FEES);
        assertThat(sentForm.get("metadata[district_slug]")).isEqualTo("district-a");

        // 3. Forged and expired Stripe-Signature webhooks return 401 with zero DB mutations
        byte[] webhookBody = """
                {
                  "id": "evt_fees_e2e_001",
                  "type": "checkout.session.completed",
                  "created": %d,
                  "data": {
                    "object": {
                      "id": "%s",
                      "client_reference_id": "%s",
                      "payment_intent": "pi_fees_e2e_001",
                      "amount_total": 5000,
                      "metadata": {
                        "intent_uuid": "%s",
                        "module_key": "fees",
                        "district_slug": "district-a"
                      }
                    }
                  }
                }
                """.formatted(Instant.now().getEpochSecond(), providerSessionId, intentUuid, intentUuid)
                .getBytes(StandardCharsets.UTF_8);

        String forgedSig = StripeWebhookVerifier.signHeader("whsec_wrong_secret", Instant.now().getEpochSecond(), webhookBody);
        HttpResponse<String> forgedResp = postWebhook(
                "/api/webhooks/fees/stripe-checkout", Map.of("Stripe-Signature", forgedSig), webhookBody);
        assertThat(forgedResp.statusCode()).isEqualTo(401);

        String expiredSig = StripeWebhookVerifier.signHeader(
                FEES_WEBHOOK_SECRET, Instant.now().getEpochSecond() - 600, webhookBody);
        HttpResponse<String> expiredResp = postWebhook(
                "/api/webhooks/fees/stripe-checkout", Map.of("Stripe-Signature", expiredSig), webhookBody);
        assertThat(expiredResp.statusCode()).isEqualTo(401);

        assertThat(jdbc.sql("SELECT status FROM dbo.fee_payment_intents WHERE id = ?")
                .param(intentId).query(String.class).single()).isEqualTo("pending");
        assertThat(jdbc.sql("SELECT remaining_balance FROM dbo.fee_student_obligations WHERE id = ?")
                .param(obligationId).query(BigDecimal.class).single()).isEqualByComparingTo("50.00");
        assertThat(jdbc.sql("SELECT COUNT(*) FROM dbo.fee_payment_webhook_events WHERE gateway_id = ?")
                .param(gw.id()).query(Integer.class).single()).isZero();

        // 4. Validly signed Stripe webhook settles receipt, append-only ledger, and balanced MPSAM GL lines
        String validSig = StripeWebhookVerifier.signHeader(
                FEES_WEBHOOK_SECRET, Instant.now().getEpochSecond(), webhookBody);
        HttpResponse<String> okResp = postWebhook(
                "/api/webhooks/fees/stripe-checkout", Map.of("Stripe-Signature", validSig), webhookBody);
        assertThat(okResp.statusCode()).isEqualTo(200);
        JsonNode okJson = JSON.readTree(okResp.body());
        assertThat(okJson.path("accepted").asBoolean()).isTrue();
        assertThat(okJson.path("duplicateIgnored").asBoolean()).isFalse();
        assertThat(okJson.path("receiptNumber").asString("")).startsWith("RCPT-");

        assertThat(jdbc.sql("SELECT status FROM dbo.fee_payment_intents WHERE id = ?")
                .param(intentId).query(String.class).single()).isEqualTo("succeeded");
        assertThat(jdbc.sql("SELECT remaining_balance FROM dbo.fee_student_obligations WHERE id = ?")
                .param(obligationId).query(BigDecimal.class).single()).isEqualByComparingTo("0.00");
        assertThat(jdbc.sql("SELECT status FROM dbo.fee_student_obligations WHERE id = ?")
                .param(obligationId).query(String.class).single()).isEqualTo("paid");

        long ledgerTxnId = jdbc.sql("""
                        SELECT id FROM dbo.fee_ledger_transactions
                        WHERE payment_intent_id = ? AND txn_type = N'payment'
                        """)
                .param(intentId)
                .query(Long.class)
                .single();
        BigDecimal totalDebits = jdbc.sql("""
                        SELECT ISNULL(SUM(debit_amount), 0.00) FROM dbo.fee_gl_journal_lines
                        WHERE ledger_txn_id = ?
                        """)
                .param(ledgerTxnId)
                .query(BigDecimal.class)
                .single();
        BigDecimal totalCredits = jdbc.sql("""
                        SELECT ISNULL(SUM(credit_amount), 0.00) FROM dbo.fee_gl_journal_lines
                        WHERE ledger_txn_id = ?
                        """)
                .param(ledgerTxnId)
                .query(BigDecimal.class)
                .single();
        assertThat(totalDebits).isEqualByComparingTo("50.00");
        assertThat(totalCredits).isEqualByComparingTo(totalDebits);

        int receiptCountAfterFirst = jdbc.sql("SELECT COUNT(*) FROM dbo.fee_receipts WHERE payment_intent_id = ?")
                .param(intentId).query(Integer.class).single();
        assertThat(receiptCountAfterFirst).isEqualTo(1);

        // 5. Duplicate replay is ignored idempotently
        HttpResponse<String> replayResp = postWebhook(
                "/api/webhooks/fees/stripe-checkout", Map.of("Stripe-Signature", validSig), webhookBody);
        assertThat(replayResp.statusCode()).isEqualTo(200);
        JsonNode replayJson = JSON.readTree(replayResp.body());
        assertThat(replayJson.path("accepted").asBoolean()).isTrue();
        assertThat(replayJson.path("duplicateIgnored").asBoolean()).isTrue();
        assertThat(jdbc.sql("SELECT COUNT(*) FROM dbo.fee_receipts WHERE payment_intent_id = ?")
                .param(intentId).query(Integer.class).single()).isEqualTo(1);
    }

    @Test
    @Order(2)
    void cafeteriaEndToEndPortalPrepayAndSignedStripeWebhookSettledIdempotently() throws Exception {
        DataSource ds = districtADataSource();
        JdbcClient jdbc = JdbcClient.create(ds);

        long cafeteriaDirectorId = userIdByEmail(jdbc, "cafeteria@a.test");
        long mayaStudentId = jdbc.sql("SELECT id FROM dbo.students WHERE sis_id = N'A-1001'")
                .query(Long.class)
                .single();
        long startingBalanceCents = jdbc.sql("""
                        SELECT balance_cents FROM dbo.cafeteria_accounts
                        WHERE student_id = ? AND account_type = N'student'
                        """)
                .param(mayaStudentId)
                .query(Long.class)
                .single();

        // 1. Configure Stripe Checkout gateway for Cafeteria (write-only AES-256-GCM) and verify /v1/balance
        CafeteriaGatewayView gw = cafeteriaAccountAndShiftService.saveCafeteriaGateway(
                ds,
                "district-a",
                cafeteriaDirectorId,
                new SaveCafeteriaGatewayRequest(
                        StripeCheckoutGatewayProvider.PROVIDER_KEY,
                        "Stripe Checkout (Cafeteria)",
                        "sandbox",
                        Map.of(
                                StripeCheckoutGatewayProvider.CRED_API_KEY, CAF_API_KEY,
                                StripeCheckoutGatewayProvider.CRED_WEBHOOK_SECRET, CAF_WEBHOOK_SECRET,
                                StripeCheckoutGatewayProvider.CRED_API_BASE_URL, stripeBaseUrl),
                        0,
                        0,
                        "district",
                        500,
                        50000,
                        true));
        assertThat(gw.spiAdapterInstalled()).isTrue();
        assertThat(gw.hasCredentials()).isTrue();

        ConnectionCheckResult check = cafeteriaAccountAndShiftService.testCafeteriaGatewayConnection(
                ds, "district-a", cafeteriaDirectorId, gw.id());
        assertThat(check.ok()).isTrue();
        assertThat(check.mode()).isEqualTo("sandbox");
        assertThat(lastStripeAuth.get()).isEqualTo("Bearer " + CAF_API_KEY);

        // 2. Guardian submits POST /cafeteria/portal/prepay -> hits /v1/checkout/sessions and redirects 303 See Other
        TestBrowser parent = new TestBrowser(port, HOST_A);
        parent.quickSignIn("parent.a@a.test");

        HttpResponse<String> prepayResp = parent.postWithTokenFrom(
                "/portal/fees",
                "/cafeteria/portal/prepay",
                Map.of("studentId", Long.toString(mayaStudentId), "amountDollars", "20.00"));
        assertThat(prepayResp.statusCode()).isEqualTo(303);
        String checkoutLocation = prepayResp.headers().firstValue("Location").orElseThrow();
        assertThat(checkoutLocation).startsWith("https://checkout.stripe.com/c/pay/cs_test_e2e_");

        String intentUuid = jdbc.sql("""
                        SELECT TOP (1) intent_uuid FROM dbo.cafeteria_payment_intents
                        WHERE gateway_id = ? ORDER BY id DESC
                        """)
                .param(gw.id())
                .query(String.class)
                .single();
        long intentId = jdbc.sql("SELECT id FROM dbo.cafeteria_payment_intents WHERE intent_uuid = ?")
                .param(intentUuid)
                .query(Long.class)
                .single();
        String providerSessionId = jdbc.sql("SELECT provider_session_id FROM dbo.cafeteria_payment_intents WHERE id = ?")
                .param(intentId)
                .query(String.class)
                .single();

        assertThat(lastIdempotencyKey.get()).isEqualTo(intentUuid);
        Map<String, String> sentForm = parseForm(lastSessionFormBody.get());
        assertThat(sentForm.get("line_items[0][price_data][unit_amount]")).isEqualTo("2000");
        assertThat(sentForm.get("metadata[module_key]")).isEqualTo(PaymentGatewayProvider.MODULE_CAFETERIA);
        assertThat(sentForm.get("metadata[district_slug]")).isEqualTo("district-a");
        assertThat(lastSessionFormBody.get()).doesNotContain("Hernandez").doesNotContain("Maya");

        // Balance is NOT credited before signed webhook settles
        assertThat(jdbc.sql("""
                        SELECT balance_cents FROM dbo.cafeteria_accounts
                        WHERE student_id = ? AND account_type = N'student'
                        """).param(mayaStudentId).query(Long.class).single())
                .isEqualTo(startingBalanceCents);

        // 3. Forged / expired signatures return 401; signed malformed JSON returns 400; zero DB mutations
        byte[] webhookBody = """
                {
                  "id": "evt_caf_e2e_001",
                  "type": "checkout.session.completed",
                  "created": %d,
                  "data": {
                    "object": {
                      "id": "%s",
                      "client_reference_id": "%s",
                      "payment_intent": "pi_caf_e2e_001",
                      "amount_total": 2000,
                      "metadata": {
                        "intent_uuid": "%s",
                        "module_key": "cafeteria",
                        "district_slug": "district-a"
                      }
                    }
                  }
                }
                """.formatted(Instant.now().getEpochSecond(), providerSessionId, intentUuid, intentUuid)
                .getBytes(StandardCharsets.UTF_8);

        String forgedSig = StripeWebhookVerifier.signHeader("whsec_bad", Instant.now().getEpochSecond(), webhookBody);
        assertThat(postWebhook("/api/webhooks/cafeteria/stripe-checkout",
                Map.of("Stripe-Signature", forgedSig), webhookBody).statusCode()).isEqualTo(401);

        String expiredSig = StripeWebhookVerifier.signHeader(
                CAF_WEBHOOK_SECRET, Instant.now().getEpochSecond() - 600, webhookBody);
        assertThat(postWebhook("/api/webhooks/cafeteria/stripe-checkout",
                Map.of("Stripe-Signature", expiredSig), webhookBody).statusCode()).isEqualTo(401);

        byte[] malformedBody = "{not-valid-json".getBytes(StandardCharsets.UTF_8);
        String malformedSig = StripeWebhookVerifier.signHeader(
                CAF_WEBHOOK_SECRET, Instant.now().getEpochSecond(), malformedBody);
        assertThat(postWebhook("/api/webhooks/cafeteria/stripe-checkout",
                Map.of("Stripe-Signature", malformedSig), malformedBody).statusCode()).isEqualTo(400);

        assertThat(jdbc.sql("SELECT COUNT(*) FROM dbo.cafeteria_webhook_events WHERE gateway_id = ?")
                .param(gw.id()).query(Integer.class).single()).isZero();

        // 4. Valid signed Stripe webhook credits balance, appends deposit_online ledger row, and records deduplication
        String validSig = StripeWebhookVerifier.signHeader(
                CAF_WEBHOOK_SECRET, Instant.now().getEpochSecond(), webhookBody);
        HttpResponse<String> okResp = postWebhook(
                "/api/webhooks/cafeteria/stripe-checkout", Map.of("Stripe-Signature", validSig), webhookBody);
        assertThat(okResp.statusCode()).isEqualTo(200);
        assertThat(okResp.headers().firstValue("Cache-Control")).contains("private, no-store");
        JsonNode okJson = JSON.readTree(okResp.body());
        assertThat(okJson.path("accepted").asBoolean()).isTrue();
        assertThat(okJson.path("duplicateIgnored").asBoolean()).isFalse();
        assertThat(okJson.path("creditedCents").asInt()).isEqualTo(2000);

        long expectedNewBalance = startingBalanceCents + 2000L;
        assertThat(jdbc.sql("""
                        SELECT balance_cents FROM dbo.cafeteria_accounts
                        WHERE student_id = ? AND account_type = N'student'
                        """).param(mayaStudentId).query(Long.class).single())
                .isEqualTo(expectedNewBalance);
        assertThat(jdbc.sql("SELECT status FROM dbo.cafeteria_payment_intents WHERE id = ?")
                .param(intentId).query(String.class).single()).isEqualTo("succeeded");
        assertThat(jdbc.sql("""
                        SELECT COUNT(*) FROM dbo.cafeteria_ledger_transactions
                        WHERE payment_intent_id = ? AND entry_type = N'deposit_online' AND amount_cents = 2000
                        """).param(intentId).query(Integer.class).single()).isEqualTo(1);
        assertThat(jdbc.sql("""
                        SELECT COUNT(*) FROM dbo.cafeteria_webhook_events
                        WHERE gateway_id = ? AND provider_event_id = N'evt_caf_e2e_001'
                        """).param(gw.id()).query(Integer.class).single()).isEqualTo(1);

        // 5. Replay is ignored idempotently with zero balance double-credit
        HttpResponse<String> replayResp = postWebhook(
                "/api/webhooks/cafeteria/stripe-checkout", Map.of("Stripe-Signature", validSig), webhookBody);
        assertThat(replayResp.statusCode()).isEqualTo(200);
        JsonNode replayJson = JSON.readTree(replayResp.body());
        assertThat(replayJson.path("accepted").asBoolean()).isTrue();
        assertThat(replayJson.path("duplicateIgnored").asBoolean()).isTrue();
        assertThat(replayJson.path("creditedCents").asInt()).isZero();
        assertThat(jdbc.sql("""
                        SELECT balance_cents FROM dbo.cafeteria_accounts
                        WHERE student_id = ? AND account_type = N'student'
                        """).param(mayaStudentId).query(Long.class).single())
                .isEqualTo(expectedNewBalance);
    }

    @Test
    @Order(3)
    void allMappedRoutesIncludingCafeteriaAndFeesWebhooksPassAccessLogRouteSweep() {
        assertThat(AccessLogRouteSweep.protectedHandlerCount(handlerMapping)).isGreaterThanOrEqualTo(1);
        AccessLogRouteSweep.assertNoViolations(handlerMapping);

        List<String> patterns = handlerMapping.getHandlerMethods().keySet().stream()
                .flatMap(info -> info.getPatternValues().stream())
                .toList();
        assertThat(patterns).contains(
                "/api/webhooks/fees/{providerKey}",
                "/api/webhooks/cafeteria/{providerKey}");
    }

    // ---- Internal Helpers ------------------------------------------------------------------------------

    private DataSource districtADataSource() {
        TenantDescriptor tenant = tenantRegistry.findBySlug("district-a").orElseThrow();
        return tenantPools.primaryFor(tenant);
    }

    private static long userIdByEmail(JdbcClient jdbc, String email) {
        return jdbc.sql("SELECT id FROM dbo.users WHERE email = ?")
                .param(email)
                .query(Long.class)
                .single();
    }

    private HttpResponse<String> postWebhook(String path, Map<String, String> headers, byte[] rawBody)
            throws Exception {
        HttpClient client = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();
        HttpRequest.Builder req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("X-Forwarded-Host", HOST_A)
                .header("Content-Type", "application/json")
                .header("Accept", "application/json");
        for (var entry : headers.entrySet()) {
            req.header(entry.getKey(), entry.getValue());
        }
        return client.send(req.POST(HttpRequest.BodyPublishers.ofByteArray(rawBody)).build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private static Map<String, String> parseForm(String encoded) {
        Map<String, String> map = new LinkedHashMap<>();
        if (encoded == null || encoded.isEmpty()) {
            return map;
        }
        for (String pair : encoded.split("&")) {
            int eq = pair.indexOf('=');
            if (eq > 0) {
                String k = URLDecoder.decode(pair.substring(0, eq), StandardCharsets.UTF_8);
                String v = URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8);
                map.put(k, v);
            }
        }
        return map;
    }

    private static final class TestBrowser {

        private final int port;
        private final String host;
        private final HttpClient client = HttpClient.newBuilder()
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
        private final Map<String, String> cookies = new LinkedHashMap<>();

        TestBrowser(int port, String host) {
            this.port = port;
            this.host = host;
        }

        void quickSignIn(String email) throws Exception {
            HttpResponse<String> page = get("/sign-in");
            assertThat(page.statusCode()).isEqualTo(200);
            HttpResponse<String> posted = post(
                    "/_conformance/dev-sign-in",
                    Map.of("_csrf", csrf(page.body()), "email", email));
            assertThat(posted.statusCode()).isEqualTo(302);
            assertThat(posted.headers().firstValue("Location").orElse("")).doesNotContain("/sign-in");
        }

        HttpResponse<String> get(String path) throws Exception {
            HttpRequest.Builder req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                    .header("X-Forwarded-Host", host)
                    .header("Accept", "text/html");
            applyCookies(req);
            return send(req.GET().build());
        }

        HttpResponse<String> post(String path, Map<String, String> form) throws Exception {
            StringBuilder body = new StringBuilder();
            for (var entry : form.entrySet()) {
                if (!body.isEmpty()) {
                    body.append('&');
                }
                body.append(URLEncoder.encode(entry.getKey(), StandardCharsets.UTF_8))
                        .append('=')
                        .append(URLEncoder.encode(entry.getValue(), StandardCharsets.UTF_8));
            }
            HttpRequest.Builder req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                    .header("X-Forwarded-Host", host)
                    .header("Accept", "text/html")
                    .header("Content-Type", "application/x-www-form-urlencoded");
            applyCookies(req);
            return send(req.POST(HttpRequest.BodyPublishers.ofString(body.toString())).build());
        }

        HttpResponse<String> postWithTokenFrom(String pagePath, String postPath, Map<String, String> form)
                throws Exception {
            HttpResponse<String> page = get(pagePath);
            assertThat(page.statusCode()).as("GET %s", pagePath).isEqualTo(200);
            Map<String, String> withToken = new LinkedHashMap<>(form);
            withToken.put("_csrf", csrf(page.body()));
            return post(postPath, withToken);
        }

        private void applyCookies(HttpRequest.Builder req) {
            if (cookies.isEmpty()) {
                return;
            }
            StringBuilder header = new StringBuilder();
            for (var entry : cookies.entrySet()) {
                if (!header.isEmpty()) {
                    header.append("; ");
                }
                header.append(entry.getKey()).append('=').append(entry.getValue());
            }
            req.header("Cookie", header.toString());
        }

        private HttpResponse<String> send(HttpRequest request) throws Exception {
            HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());
            for (String setCookie : response.headers().allValues("Set-Cookie")) {
                String pair = setCookie.split(";", 2)[0];
                int eq = pair.indexOf('=');
                if (eq > 0) {
                    String name = pair.substring(0, eq).trim();
                    String value = pair.substring(eq + 1).trim();
                    if (value.isEmpty() || setCookie.contains("Max-Age=0")) {
                        cookies.remove(name);
                    } else {
                        cookies.put(name, value);
                    }
                }
            }
            return response;
        }

        private static String csrf(String html) {
            Matcher m = Pattern.compile("name=\"_csrf\"[^>]*value=\"([^\"]+)\"").matcher(html);
            assertThat(m.find()).as("hidden _csrf input").isTrue();
            return m.group(1);
        }
    }
}
