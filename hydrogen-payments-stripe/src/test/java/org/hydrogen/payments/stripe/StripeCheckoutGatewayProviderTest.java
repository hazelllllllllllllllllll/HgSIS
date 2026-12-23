package org.hydrogen.payments.stripe;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.hydrogen.spi.payments.PaymentGatewayProvider;
import org.hydrogen.spi.payments.PaymentGatewayProvider.CheckoutRequest;
import org.hydrogen.spi.payments.PaymentGatewayProvider.CheckoutSession;
import org.hydrogen.spi.payments.PaymentGatewayProvider.ConnectionCheckResult;
import org.hydrogen.spi.payments.PaymentGatewayProvider.LineAllocation;
import org.hydrogen.spi.payments.PaymentGatewayProvider.RefundRequest;
import org.hydrogen.spi.payments.PaymentGatewayProvider.RefundResult;
import org.hydrogen.spi.payments.PaymentGatewayProvider.VerifiedWebhookEvent;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Unit &amp; loopback HTTP tests for {@link StripeCheckoutGatewayProvider} and {@link StripeWebhookVerifier}:
 * hosted checkout creation with {@code Idempotency-Key} and convenience fee line item, webhook HMAC-SHA256
 * verification with secret rotation and replay rejection, programmatic refund, connection check, and
 * SSRF/HTTPS validation on {@code apiBaseUrl}.
 */
class StripeCheckoutGatewayProviderTest {

    private static final Instant NOW = Instant.parse("2026-11-15T18:00:00Z");
    private static final Clock FIXED_CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);
    private static final String API_KEY = "sk_test_hydrogen_51234567890";
    private static final String WEBHOOK_SECRET = "whsec_hydrogen_primary_secret_01";

    private HttpServer server;
    private String baseUrl;

    private final AtomicReference<String> lastPath = new AtomicReference<>();
    private final AtomicReference<String> lastMethod = new AtomicReference<>();
    private final AtomicReference<String> lastAuth = new AtomicReference<>();
    private final AtomicReference<String> lastIdempotencyKey = new AtomicReference<>();
    private final AtomicReference<String> lastBody = new AtomicReference<>();
    private final AtomicInteger responseStatus = new AtomicInteger(200);
    private final AtomicReference<String> responseJson = new AtomicReference<>("{}");

    @BeforeEach
    void startServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/", exchange -> {
            lastPath.set(exchange.getRequestURI().getPath());
            lastMethod.set(exchange.getRequestMethod());
            lastAuth.set(exchange.getRequestHeaders().getFirst("Authorization"));
            lastIdempotencyKey.set(exchange.getRequestHeaders().getFirst("Idempotency-Key"));
            lastBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] payload = responseJson.get().getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(responseStatus.get(), payload.length);
            exchange.getResponseBody().write(payload);
            exchange.close();
        });
        server.start();
        baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
    }

    @AfterEach
    void stopServer() {
        if (server != null) {
            server.stop(0);
        }
    }

    @Test
    void createCheckoutSessionSendsExactCentsIdempotencyKeyAndOptionalConvenienceFee() {
        responseJson.set("""
                {
                  "id": "cs_test_a1b2c3",
                  "url": "https://checkout.stripe.com/c/pay/cs_test_a1b2c3",
                  "expires_at": 1794769200
                }
                """);

        StripeCheckoutGatewayProvider provider = new StripeCheckoutGatewayProvider(
                StripeCheckoutGatewayProvider.DEFAULT_API_BASE, FIXED_CLOCK, true);

        CheckoutRequest request = new CheckoutRequest(
                PaymentGatewayProvider.MODULE_FEES,
                "intent-uuid-1234",
                "oakridge",
                42L,
                "guardian@example.org",
                "USD",
                List.of(
                        new LineAllocation("fee_obligation", 10L, "AP Exam Registration", 9800),
                        new LineAllocation("fee_obligation", 11L, "Device Protection", 2500)),
                175,
                "https://oakridge.example.org/portal/fees?payment=returned",
                "https://oakridge.example.org/portal/fees?payment=cancelled",
                Map.of("fundScope", "fund_11"));

        CheckoutSession session = provider.createCheckoutSession(
                request,
                Map.of(
                        StripeCheckoutGatewayProvider.CRED_API_KEY, API_KEY,
                        StripeCheckoutGatewayProvider.CRED_API_BASE_URL, baseUrl));

        assertThat(session.providerSessionId()).isEqualTo("cs_test_a1b2c3");
        assertThat(session.checkoutUrl()).isEqualTo("https://checkout.stripe.com/c/pay/cs_test_a1b2c3");
        assertThat(session.expiresAt()).isEqualTo(Instant.ofEpochSecond(1794769200L));

        assertThat(lastMethod.get()).isEqualTo("POST");
        assertThat(lastPath.get()).isEqualTo("/v1/checkout/sessions");
        assertThat(lastAuth.get()).isEqualTo("Bearer " + API_KEY);
        assertThat(lastIdempotencyKey.get()).isEqualTo("intent-uuid-1234");

        Map<String, String> form = parseForm(lastBody.get());
        assertThat(form.get("mode")).isEqualTo("payment");
        assertThat(form.get("client_reference_id")).isEqualTo("intent-uuid-1234");
        assertThat(form.get("customer_email")).isEqualTo("guardian@example.org");
        assertThat(form.get("line_items[0][price_data][currency]")).isEqualTo("usd");
        assertThat(form.get("line_items[0][price_data][unit_amount]")).isEqualTo("9800");
        assertThat(form.get("line_items[0][price_data][product_data][name]")).isEqualTo("AP Exam Registration");
        assertThat(form.get("line_items[1][price_data][unit_amount]")).isEqualTo("2500");
        assertThat(form.get("line_items[2][price_data][unit_amount]")).isEqualTo("175");
        assertThat(form.get("line_items[2][price_data][product_data][name]")).isEqualTo("Online Payment Processing Fee");
        assertThat(form.get("metadata[intent_uuid]")).isEqualTo("intent-uuid-1234");
        assertThat(form.get("metadata[module_key]")).isEqualTo("fees");
        assertThat(form.get("metadata[district_slug]")).isEqualTo("oakridge");
        assertThat(form.get("metadata[fundScope]")).isEqualTo("fund_11");
    }

    @Test
    void verifyWebhookHandlesValidSignatureSecretRotationReplayRejectionAndEventNormalization() {
        StripeCheckoutGatewayProvider provider = new StripeCheckoutGatewayProvider(
                StripeCheckoutGatewayProvider.DEFAULT_API_BASE, FIXED_CLOCK, true);
        Map<String, String> creds = Map.of(StripeCheckoutGatewayProvider.CRED_WEBHOOK_SECRET, WEBHOOK_SECRET);

        byte[] completedBody = """
                {
                  "id": "evt_completed_01",
                  "type": "checkout.session.completed",
                  "created": 1794765500,
                  "data": {
                    "object": {
                      "id": "cs_test_999",
                      "client_reference_id": "intent-abc",
                      "payment_intent": "pi_test_888",
                      "amount_total": 5000,
                      "metadata": {
                        "intent_uuid": "intent-abc",
                        "module_key": "cafeteria"
                      }
                    }
                  }
                }
                """.getBytes(StandardCharsets.UTF_8);

        // 1. Valid signature with lowercase header key + multiple v1 entries (secret rotation)
        String rotatedSig = StripeWebhookVerifier.signHeader("whsec_old_rotated", NOW.getEpochSecond(), completedBody);
        String validSig = StripeWebhookVerifier.signHeader(WEBHOOK_SECRET, NOW.getEpochSecond(), completedBody);
        String validV1 = validSig.substring(validSig.indexOf("v1="));
        String combinedHeader = rotatedSig + "," + validV1;

        VerifiedWebhookEvent verified = provider.verifyWebhook(
                Map.of("stripe-signature", combinedHeader), completedBody, creds);
        assertThat(verified.providerEventId()).isEqualTo("evt_completed_01");
        assertThat(verified.eventType()).isEqualTo(PaymentGatewayProvider.EVENT_CHECKOUT_COMPLETED);
        assertThat(verified.intentUuid()).isEqualTo("intent-abc");
        assertThat(verified.providerSessionId()).isEqualTo("cs_test_999");
        assertThat(verified.providerPaymentRef()).isEqualTo("pi_test_888");
        assertThat(verified.amountCents()).isEqualTo(5000);
        assertThat(verified.occurredAt()).isEqualTo(Instant.ofEpochSecond(1794765500L));

        // 2. Expired timestamp (> 300s old) fails closed
        String staleSig = StripeWebhookVerifier.signHeader(WEBHOOK_SECRET, NOW.getEpochSecond() - 301, completedBody);
        assertThatThrownBy(() -> provider.verifyWebhook(Map.of("Stripe-Signature", staleSig), completedBody, creds))
                .isInstanceOf(SecurityException.class)
                .hasMessageContaining("replay");

        // 3. Tampered body fails closed
        byte[] tamperedBody = new String(completedBody, StandardCharsets.UTF_8)
                .replace("5000", "9999")
                .getBytes(StandardCharsets.UTF_8);
        assertThatThrownBy(() -> provider.verifyWebhook(Map.of("Stripe-Signature", validSig), tamperedBody, creds))
                .isInstanceOf(SecurityException.class)
                .hasMessageContaining("signature");

        // 4. Event normalization for expired, refunded, and disputed events
        assertEventNormalization(provider, creds, "checkout.session.expired", PaymentGatewayProvider.EVENT_CHECKOUT_EXPIRED);
        assertEventNormalization(provider, creds, "charge.refunded", PaymentGatewayProvider.EVENT_REFUND_SUCCEEDED);
        assertEventNormalization(provider, creds, "refund.created", PaymentGatewayProvider.EVENT_REFUND_SUCCEEDED);
        assertEventNormalization(provider, creds, "charge.dispute.created", PaymentGatewayProvider.EVENT_DISPUTE_CREATED);
    }

    @Test
    void issueRefundSendsIdempotencyKeyAndMapsProviderResult() {
        responseJson.set("{\"id\":\"re_test_777\",\"status\":\"succeeded\"}");
        StripeCheckoutGatewayProvider provider = new StripeCheckoutGatewayProvider(
                StripeCheckoutGatewayProvider.DEFAULT_API_BASE, FIXED_CLOCK, true);

        RefundResult result = provider.issueRefund(
                new RefundRequest("intent-xyz", "pi_test_888", 2500, "requested_by_customer"),
                Map.of(
                        StripeCheckoutGatewayProvider.CRED_API_KEY, API_KEY,
                        StripeCheckoutGatewayProvider.CRED_API_BASE_URL, baseUrl));

        assertThat(result.succeeded()).isTrue();
        assertThat(result.providerRefundId()).isEqualTo("re_test_777");
        assertThat(lastMethod.get()).isEqualTo("POST");
        assertThat(lastPath.get()).isEqualTo("/v1/refunds");
        assertThat(lastIdempotencyKey.get()).isEqualTo("refund-intent-xyz-2500");

        Map<String, String> form = parseForm(lastBody.get());
        assertThat(form.get("payment_intent")).isEqualTo("pi_test_888");
        assertThat(form.get("amount")).isEqualTo("2500");
        assertThat(form.get("reason")).isEqualTo("requested_by_customer");
    }

    @Test
    void testConnectionReportsSandboxVsLiveAndNeverLeaksSecretOnError() {
        StripeCheckoutGatewayProvider provider = new StripeCheckoutGatewayProvider(
                StripeCheckoutGatewayProvider.DEFAULT_API_BASE, FIXED_CLOCK, true);

        responseStatus.set(200);
        responseJson.set("{\"object\":\"balance\",\"livemode\":false}");
        ConnectionCheckResult sandbox = provider.testConnection(Map.of(
                StripeCheckoutGatewayProvider.CRED_API_KEY, API_KEY,
                StripeCheckoutGatewayProvider.CRED_API_BASE_URL, baseUrl));
        assertThat(sandbox.ok()).isTrue();
        assertThat(sandbox.mode()).isEqualTo("sandbox");
        assertThat(lastMethod.get()).isEqualTo("GET");
        assertThat(lastPath.get()).isEqualTo("/v1/balance");

        responseJson.set("{\"object\":\"balance\",\"livemode\":true}");
        ConnectionCheckResult live = provider.testConnection(Map.of(
                StripeCheckoutGatewayProvider.CRED_API_KEY, API_KEY,
                StripeCheckoutGatewayProvider.CRED_API_BASE_URL, baseUrl));
        assertThat(live.ok()).isTrue();
        assertThat(live.mode()).isEqualTo("live");

        responseStatus.set(401);
        responseJson.set("{\"error\":{\"code\":\"api_key_invalid\",\"message\":\"Invalid API Key provided\"}}");
        ConnectionCheckResult failed = provider.testConnection(Map.of(
                StripeCheckoutGatewayProvider.CRED_API_KEY, API_KEY,
                StripeCheckoutGatewayProvider.CRED_API_BASE_URL, baseUrl));
        assertThat(failed.ok()).isFalse();
        assertThat(failed.message()).contains("401").doesNotContain(API_KEY);
    }

    @Test
    void rejectsNonHttpsOrPrivateApiBaseUrlInProductionMode() {
        StripeCheckoutGatewayProvider prodProvider = new StripeCheckoutGatewayProvider();

        assertThatThrownBy(() -> StripeCheckoutGatewayProvider.validateApiBaseUri(
                URI.create("http://127.0.0.1:8080"), false))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> StripeCheckoutGatewayProvider.validateApiBaseUri(
                URI.create("https://169.254.169.254"), false))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> StripeCheckoutGatewayProvider.validateApiBaseUri(
                URI.create("https://10.0.0.5"), false))
                .isInstanceOf(IllegalArgumentException.class);

        ConnectionCheckResult rejected = prodProvider.testConnection(Map.of(
                StripeCheckoutGatewayProvider.CRED_API_KEY, API_KEY,
                StripeCheckoutGatewayProvider.CRED_API_BASE_URL, baseUrl));
        assertThat(rejected.ok()).isFalse();
    }

    private void assertEventNormalization(
            StripeCheckoutGatewayProvider provider,
            Map<String, String> creds,
            String rawStripeType,
            String expectedNormalizedType) {
        byte[] body = """
                {
                  "id": "evt_%s",
                  "type": "%s",
                  "created": 1794765550,
                  "data": { "object": { "id": "obj_1", "amount": 1500, "metadata": { "intent_uuid": "intent-norm" } } }
                }
                """.formatted(rawStripeType.replace('.', '_'), rawStripeType).getBytes(StandardCharsets.UTF_8);
        String sig = StripeWebhookVerifier.signHeader(WEBHOOK_SECRET, NOW.getEpochSecond(), body);
        VerifiedWebhookEvent evt = provider.verifyWebhook(Map.of("Stripe-Signature", sig), body, creds);
        assertThat(evt.eventType()).isEqualTo(expectedNormalizedType);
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
}
