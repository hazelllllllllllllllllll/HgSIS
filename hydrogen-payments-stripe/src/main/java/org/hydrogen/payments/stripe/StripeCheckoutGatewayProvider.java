package org.hydrogen.payments.stripe;

import java.io.IOException;
import java.net.InetAddress;
import java.net.URI;
import java.net.URLEncoder;
import java.net.UnknownHostException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.hydrogen.spi.payments.PaymentGatewayProvider;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

/**
 * Pure-JVM, PCI-free {@link PaymentGatewayProvider} adapter for Stripe Hosted Checkout.
 *
 * <p>Uses {@link HttpClient} directly against Stripe's REST API ({@code https://api.stripe.com})
 * with exact integer-cent amounts, mandatory {@code Idempotency-Key} headers, and constant-time
 * {@code Stripe-Signature} HMAC-SHA256 webhook verification. Never accepts, stores, or transmits
 * raw cardholder PANs, CVVs, or bank routing numbers.
 */
public final class StripeCheckoutGatewayProvider implements PaymentGatewayProvider {

    public static final String PROVIDER_KEY = "stripe-checkout";
    public static final String DISPLAY_NAME = "Stripe Checkout";
    public static final URI DEFAULT_API_BASE = URI.create("https://api.stripe.com");

    public static final String CRED_API_KEY = "apiKey";
    public static final String CRED_WEBHOOK_SECRET = "webhookSecret";
    public static final String CRED_API_BASE_URL = "apiBaseUrl";

    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(10);
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(15);
    private static final Set<String> STRIPE_REFUND_REASONS = Set.of(
            "duplicate", "fraudulent", "requested_by_customer");

    private final URI defaultApiBase;
    private final HttpClient httpClient;
    private final Clock clock;
    private final ObjectMapper objectMapper;
    private final boolean allowLoopbackApiBase;

    public StripeCheckoutGatewayProvider() {
        this(DEFAULT_API_BASE, Clock.systemUTC(), JsonMapper.builder().build(), false);
    }

    public StripeCheckoutGatewayProvider(URI defaultApiBase, Clock clock, boolean allowLoopbackApiBase) {
        this(defaultApiBase, clock, JsonMapper.builder().build(), allowLoopbackApiBase);
    }

    public StripeCheckoutGatewayProvider(
            URI defaultApiBase,
            Clock clock,
            ObjectMapper objectMapper,
            boolean allowLoopbackApiBase) {
        this(
                defaultApiBase,
                HttpClient.newBuilder()
                        .connectTimeout(CONNECT_TIMEOUT)
                        .followRedirects(HttpClient.Redirect.NEVER)
                        .build(),
                clock,
                objectMapper,
                allowLoopbackApiBase);
    }

    public StripeCheckoutGatewayProvider(
            URI defaultApiBase,
            HttpClient httpClient,
            Clock clock,
            ObjectMapper objectMapper,
            boolean allowLoopbackApiBase) {
        this.defaultApiBase = validateApiBaseUri(
                Objects.requireNonNull(defaultApiBase, "defaultApiBase"), allowLoopbackApiBase);
        this.httpClient = Objects.requireNonNull(httpClient, "httpClient");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper");
        this.allowLoopbackApiBase = allowLoopbackApiBase;
    }

    @Override
    public String providerKey() {
        return PROVIDER_KEY;
    }

    @Override
    public String displayName() {
        return DISPLAY_NAME;
    }

    @Override
    public CheckoutSession createCheckoutSession(
            CheckoutRequest request, Map<String, String> decryptedCredentials) {
        Objects.requireNonNull(request, "request");
        String apiKey = requireApiKey(decryptedCredentials);
        URI baseUri = resolveApiBase(decryptedCredentials);

        String currency = request.currencyCode().trim().toLowerCase(Locale.ROOT);
        Map<String, String> form = new LinkedHashMap<>();
        form.put("mode", "payment");
        form.put("client_reference_id", request.intentUuid());
        form.put("success_url", request.successReturnUrl());
        form.put("cancel_url", request.cancelReturnUrl());
        if (request.payerEmail() != null && !request.payerEmail().isBlank()) {
            form.put("customer_email", request.payerEmail().trim());
        }

        int idx = 0;
        for (LineAllocation line : request.allocations()) {
            form.put("line_items[" + idx + "][price_data][currency]", currency);
            form.put("line_items[" + idx + "][price_data][unit_amount]", Integer.toString(line.amountCents()));
            form.put("line_items[" + idx + "][price_data][product_data][name]", line.description());
            form.put("line_items[" + idx + "][quantity]", "1");
            idx++;
        }
        if (request.convenienceFeeCents() > 0) {
            form.put("line_items[" + idx + "][price_data][currency]", currency);
            form.put("line_items[" + idx + "][price_data][unit_amount]",
                    Integer.toString(request.convenienceFeeCents()));
            form.put("line_items[" + idx + "][price_data][product_data][name]", "Online Payment Processing Fee");
            form.put("line_items[" + idx + "][quantity]", "1");
        }

        for (var entry : request.metadata().entrySet()) {
            if (entry.getKey() != null && !entry.getKey().isBlank() && entry.getValue() != null) {
                form.put("metadata[" + entry.getKey().trim() + "]", entry.getValue());
            }
        }
        form.put("metadata[intent_uuid]", request.intentUuid());
        form.put("metadata[module_key]", request.moduleKey());
        form.put("metadata[district_slug]", request.districtSlug());

        HttpRequest httpRequest = HttpRequest.newBuilder(endpoint(baseUri, "/v1/checkout/sessions"))
                .timeout(REQUEST_TIMEOUT)
                .header("Authorization", "Bearer " + apiKey)
                .header("Content-Type", "application/x-www-form-urlencoded")
                .header("Accept", "application/json")
                .header("Idempotency-Key", request.intentUuid())
                .POST(HttpRequest.BodyPublishers.ofString(encodeForm(form), StandardCharsets.UTF_8))
                .build();

        HttpResponse<String> response = send(httpRequest, "checkout session creation");
        if (response.statusCode() < 200 || response.statusCode() >= 300) {
            throw new IllegalStateException(
                    "Stripe checkout session creation failed (HTTP " + response.statusCode() + "): "
                            + extractSafeErrorMessage(response.body()));
        }

        JsonNode root = parseJsonResponse(response.body(), "checkout session");
        String sessionId = root.path("id").asString("").trim();
        String checkoutUrl = root.path("url").asString("").trim();
        if (sessionId.isEmpty() || checkoutUrl.isEmpty()) {
            throw new IllegalStateException("Stripe checkout session response missing 'id' or 'url'.");
        }
        long expiresAtEpoch = root.path("expires_at").asLong(0L);
        Instant expiresAt = expiresAtEpoch > 0 ? Instant.ofEpochSecond(expiresAtEpoch) : null;
        return new CheckoutSession(sessionId, checkoutUrl, expiresAt);
    }

    @Override
    public VerifiedWebhookEvent verifyWebhook(
            Map<String, String> headers,
            byte[] rawBody,
            Map<String, String> decryptedCredentials) {
        String webhookSecret = credential(decryptedCredentials, CRED_WEBHOOK_SECRET);
        if (webhookSecret == null || webhookSecret.isBlank()) {
            throw new SecurityException("Stripe webhookSecret credential is not configured.");
        }
        return StripeWebhookVerifier.verifyAndParse(headers, rawBody, webhookSecret, clock, objectMapper);
    }

    @Override
    public RefundResult issueRefund(RefundRequest request, Map<String, String> decryptedCredentials) {
        Objects.requireNonNull(request, "request");
        String apiKey = requireApiKey(decryptedCredentials);
        URI baseUri = resolveApiBase(decryptedCredentials);

        Map<String, String> form = new LinkedHashMap<>();
        form.put("payment_intent", request.providerPaymentRef());
        form.put("amount", Integer.toString(request.amountCents()));
        if (request.reason() != null && !request.reason().isBlank()) {
            String trimmedReason = request.reason().trim();
            String lower = trimmedReason.toLowerCase(Locale.ROOT);
            if (STRIPE_REFUND_REASONS.contains(lower)) {
                form.put("reason", lower);
            } else {
                form.put("reason", "requested_by_customer");
                form.put("metadata[reason_detail]", trimmedReason);
            }
        }
        form.put("metadata[intent_uuid]", request.intentUuid());

        String idempotencyKey = "refund-" + request.intentUuid() + "-" + request.amountCents();
        HttpRequest httpRequest = HttpRequest.newBuilder(endpoint(baseUri, "/v1/refunds"))
                .timeout(REQUEST_TIMEOUT)
                .header("Authorization", "Bearer " + apiKey)
                .header("Content-Type", "application/x-www-form-urlencoded")
                .header("Accept", "application/json")
                .header("Idempotency-Key", idempotencyKey)
                .POST(HttpRequest.BodyPublishers.ofString(encodeForm(form), StandardCharsets.UTF_8))
                .build();

        HttpResponse<String> response = send(httpRequest, "refund");
        if (response.statusCode() < 200 || response.statusCode() >= 300) {
            return new RefundResult(
                    false,
                    null,
                    "Stripe refund failed (HTTP " + response.statusCode() + "): "
                            + extractSafeErrorMessage(response.body()));
        }

        JsonNode root = parseJsonResponse(response.body(), "refund");
        String refundId = root.path("id").asString("").trim();
        String status = root.path("status").asString("succeeded").trim();
        boolean ok = !refundId.isEmpty()
                && !"failed".equalsIgnoreCase(status)
                && !"canceled".equalsIgnoreCase(status);
        return new RefundResult(ok, refundId.isEmpty() ? null : refundId, "Stripe refund " + status);
    }

    @Override
    public ConnectionCheckResult testConnection(Map<String, String> decryptedCredentials) {
        String apiKey = credential(decryptedCredentials, CRED_API_KEY);
        if (apiKey == null || apiKey.isBlank()) {
            return new ConnectionCheckResult(false, "unknown", "Stripe API key is not configured.");
        }
        URI baseUri;
        try {
            baseUri = resolveApiBase(decryptedCredentials);
        } catch (IllegalArgumentException e) {
            return new ConnectionCheckResult(false, "unknown", e.getMessage());
        }

        HttpRequest httpRequest = HttpRequest.newBuilder(endpoint(baseUri, "/v1/balance"))
                .timeout(REQUEST_TIMEOUT)
                .header("Authorization", "Bearer " + apiKey)
                .header("Accept", "application/json")
                .GET()
                .build();

        try {
            HttpResponse<String> response = httpClient.send(httpRequest, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() != 200) {
                return new ConnectionCheckResult(
                        false,
                        "unknown",
                        "Stripe balance check failed (HTTP " + response.statusCode() + "): "
                                + extractSafeErrorMessage(response.body()));
            }
            JsonNode root = parseJsonResponse(response.body(), "balance");
            boolean liveMode = root.path("livemode").asBoolean(false);
            String mode = liveMode ? "live" : "sandbox";
            return new ConnectionCheckResult(true, mode, "Stripe Checkout API verified (" + mode + " mode).");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new ConnectionCheckResult(false, "unknown", "Stripe connection test was interrupted.");
        } catch (IOException | IllegalStateException e) {
            return new ConnectionCheckResult(false, "unknown", "Stripe connection test failed: " + e.getMessage());
        }
    }

    // ---- Internal Helpers ------------------------------------------------------------------------------

    private HttpResponse<String> send(HttpRequest request, String operation) {
        try {
            return httpClient.send(request, HttpResponse.BodyHandlers.ofString());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Stripe " + operation + " was interrupted.", e);
        } catch (IOException e) {
            throw new IllegalStateException("Stripe " + operation + " network error: " + e.getMessage(), e);
        }
    }

    private JsonNode parseJsonResponse(String body, String label) {
        if (body == null || body.isBlank()) {
            throw new IllegalStateException("Stripe " + label + " returned an empty response body.");
        }
        try {
            return objectMapper.readTree(body);
        } catch (JacksonException e) {
            throw new IllegalStateException("Stripe " + label + " returned malformed JSON.", e);
        }
    }

    private String extractSafeErrorMessage(String body) {
        if (body == null || body.isBlank()) {
            return "empty error response";
        }
        try {
            JsonNode root = objectMapper.readTree(body);
            String msg = root.path("error").path("message").asString("").trim();
            String code = root.path("error").path("code").asString("").trim();
            if (!msg.isEmpty() && !code.isEmpty()) {
                return code + ": " + msg;
            }
            if (!msg.isEmpty()) {
                return msg;
            }
        } catch (JacksonException ignored) {
            // Fall through to generic description without echoing arbitrary raw response text
        }
        return "provider rejected request";
    }

    private URI resolveApiBase(Map<String, String> creds) {
        String rawOverride = credential(creds, CRED_API_BASE_URL);
        if (rawOverride == null || rawOverride.isBlank()) {
            return defaultApiBase;
        }
        URI candidate;
        try {
            candidate = URI.create(rawOverride.trim());
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("Invalid Stripe apiBaseUrl.", e);
        }
        return validateApiBaseUri(candidate, allowLoopbackApiBase);
    }

    static URI validateApiBaseUri(URI uri, boolean allowLoopback) {
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        String host = uri.getHost();
        if (host == null || host.isBlank()) {
            throw new IllegalArgumentException("Stripe apiBaseUrl must include a host.");
        }
        if (uri.getRawUserInfo() != null) {
            throw new IllegalArgumentException("Stripe apiBaseUrl must not embed userinfo credentials.");
        }
        boolean isLoopbackHost = isLoopbackHostname(host);
        if ("http".equals(scheme)) {
            if (!allowLoopback || !isLoopbackHost) {
                throw new IllegalArgumentException(
                        "Stripe apiBaseUrl must use HTTPS (loopback HTTP is permitted only in test mode).");
            }
            return uri;
        }
        if (!"https".equals(scheme)) {
            throw new IllegalArgumentException("Stripe apiBaseUrl scheme must be https.");
        }
        if (!allowLoopback && isPrivateOrLocalLiteral(host)) {
            throw new IllegalArgumentException(
                    "Stripe apiBaseUrl must not target loopback, link-local, or private addresses.");
        }
        return uri;
    }

    private static boolean isLoopbackHostname(String host) {
        String clean = host.toLowerCase(Locale.ROOT);
        if (clean.startsWith("[") && clean.endsWith("]")) {
            clean = clean.substring(1, clean.length() - 1);
        }
        return "127.0.0.1".equals(clean) || "localhost".equals(clean) || "::1".equals(clean);
    }

    private static boolean isPrivateOrLocalLiteral(String host) {
        if (isLoopbackHostname(host)) {
            return true;
        }
        String clean = host.startsWith("[") && host.endsWith("]")
                ? host.substring(1, host.length() - 1)
                : host;
        if (clean.endsWith(".local") || clean.endsWith(".internal")) {
            return true;
        }
        // Check numeric IP literals directly without triggering unnecessary DNS for normal API hostnames
        if (looksLikeIpLiteral(clean)) {
            try {
                InetAddress addr = InetAddress.getByName(clean);
                return addr.isLoopbackAddress()
                        || addr.isAnyLocalAddress()
                        || addr.isLinkLocalAddress()
                        || addr.isSiteLocalAddress()
                        || addr.isMulticastAddress()
                        || isUniqueLocalIpv6(addr);
            } catch (UnknownHostException e) {
                return true;
            }
        }
        return false;
    }

    private static boolean looksLikeIpLiteral(String host) {
        if (host.indexOf(':') >= 0) {
            return true;
        }
        for (int i = 0; i < host.length(); i++) {
            char c = host.charAt(i);
            if ((c < '0' || c > '9') && c != '.') {
                return false;
            }
        }
        return !host.isEmpty();
    }

    private static boolean isUniqueLocalIpv6(InetAddress addr) {
        byte[] bytes = addr.getAddress();
        return bytes.length == 16 && (bytes[0] & 0xFE) == 0xFC;
    }

    private static URI endpoint(URI baseUri, String path) {
        String base = baseUri.toString();
        while (base.endsWith("/")) {
            base = base.substring(0, base.length() - 1);
        }
        return URI.create(base + path);
    }

    private static String encodeForm(Map<String, String> params) {
        StringBuilder sb = new StringBuilder();
        for (var entry : params.entrySet()) {
            if (!sb.isEmpty()) {
                sb.append('&');
            }
            sb.append(URLEncoder.encode(entry.getKey(), StandardCharsets.UTF_8))
                    .append('=')
                    .append(URLEncoder.encode(entry.getValue(), StandardCharsets.UTF_8));
        }
        return sb.toString();
    }

    private static String requireApiKey(Map<String, String> creds) {
        String apiKey = credential(creds, CRED_API_KEY);
        if (apiKey == null || apiKey.isBlank()) {
            throw new IllegalArgumentException("Stripe apiKey credential is required.");
        }
        return apiKey;
    }

    private static String credential(Map<String, String> creds, String key) {
        if (creds == null) {
            return null;
        }
        String val = creds.get(key);
        return val == null ? null : val.trim();
    }
}
