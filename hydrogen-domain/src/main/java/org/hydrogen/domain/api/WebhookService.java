package org.hydrogen.domain.api;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.sql.SQLException;
import java.sql.Types;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import javax.sql.DataSource;
import org.hydrogen.db.audit.ActorContextConnection;
import org.hydrogen.domain.auth.AuthSecrets;
import org.hydrogen.webhooks.delivery.DnsResolver;
import org.hydrogen.webhooks.delivery.SigningSecret;
import org.hydrogen.webhooks.delivery.WebhookEgressPolicy;
import org.hydrogen.webhooks.delivery.WebhookSigner;
import org.hydrogen.webhooks.delivery.WebhookUrlGuard;
import org.hydrogen.webhooks.delivery.WebhookUrlRejectedException;
import org.springframework.jdbc.UncategorizedSQLException;
import org.springframework.jdbc.core.SqlParameterValue;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/**
 * District outbound webhook endpoint registry and event delivery outbox ({@code dbo.webhook_endpoints} and
 * {@code dbo.webhook_deliveries}), delegating SSRF validation and HMAC-SHA256 signing directly to
 * {@code hydrogen-webhooks}.
 *
 * <p>Security invariants:
 * <ul>
 *   <li>Every endpoint URL passes {@link WebhookUrlGuard#validate(String)} before persistence, blocking plain
 *       HTTP, loopback ({@code 127.0.0.0/8}, {@code ::1}), RFC 1918 ({@code 10/8}, {@code 172.16/12},
 *       {@code 192.168/16}), link-local &amp; cloud metadata ({@code 169.254.169.254}, {@code fe80::/10}),
 *       CGNAT, and IPv6 ULA ({@code fc00::/7}) addresses.</li>
 *   <li>Plaintext signing secrets are NEVER stored in SQL Server: {@code secret_ciphertext} stores ONLY
 *       AES-256-GCM ciphertext ({@link AuthSecrets}) plus the SHA-256 hex digest of the secret
 *       ({@code aes256gcm:v1:sha256=<64-hex>:<base64url>}), bound via GCM AAD to the district and digest.</li>
 *   <li>Exceptions and {@code toString()} representations never echo URLs, signing secrets, or event payloads.</li>
 * </ul>
 */
public final class WebhookService {

    private static final String CIPHERTEXT_PREFIX = "aes256gcm:v1:sha256=";
    private static final int SHA256_HEX_LEN = 64;
    private static final Pattern SAFE_HEADER_TOKEN = Pattern.compile("[A-Za-z0-9._:\\-]{1,128}");
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final TypeReference<List<String>> STRING_LIST = new TypeReference<>() {};

    /** Thrown when an endpoint URL fails SSRF / egress policy validation. Never echoes the rejected URL. */
    public static final class WebhookEndpointRejectedException extends RuntimeException {
        private static final long serialVersionUID = 1L;
        private final String reasonCode;

        public WebhookEndpointRejectedException(String reasonCode) {
            super("WEBHOOK_URL_REJECTED:" + reasonCode, null, false, false);
            this.reasonCode = Objects.requireNonNull(reasonCode, "reasonCode");
        }

        public String reasonCode() {
            return reasonCode;
        }
    }

    /** Metadata view of a stored webhook endpoint (carries SHA-256 digest only, never plaintext secret). */
    public record WebhookEndpointView(
            long id,
            String name,
            String url,
            String secretSha256,
            Set<String> events,
            boolean active,
            int consecutiveFailures) {
        public WebhookEndpointView {
            events = Set.copyOf(events);
        }

        @Override
        public String toString() {
            return "WebhookEndpointView[id=" + id + ", name=" + name + ", active=" + active
                    + ", secretSha256=" + secretSha256 + "]";
        }
    }

    /** Returned once on endpoint creation so the district admin can copy the {@code whsec_...} secret. */
    public record CreatedWebhookEndpoint(WebhookEndpointView endpoint, String oneTimeRawSecret) {
        @Override
        public String toString() {
            return "CreatedWebhookEndpoint[endpoint=" + endpoint + ", oneTimeRawSecret=<redacted>]";
        }
    }

    /** Decrypted signing secret handle for the background worker; {@code toString()} is strictly redacted. */
    public record UnlockedSigningSecret(String rawSecret, String secretSha256) {
        public UnlockedSigningSecret {
            Objects.requireNonNull(rawSecret, "rawSecret");
            Objects.requireNonNull(secretSha256, "secretSha256");
        }

        @Override
        public String toString() {
            return "UnlockedSigningSecret[<redacted>, sha256=" + secretSha256 + "]";
        }
    }

    /** Signed HTTP header pair computed via {@code hydrogen-webhooks}'s {@link WebhookSigner}. */
    public record SignedWebhookHeaders(String timestampHeader, String signatureHeader) {
        public static final String HEADER_TIMESTAMP = WebhookSigner.HEADER_TIMESTAMP;
        public static final String HEADER_SIGNATURE = WebhookSigner.HEADER_SIGNATURE_5B;
        public static final String HEADER_SIGNATURE_256 = WebhookSigner.HEADER_SIGNATURE;
    }

    /** Enqueued row in {@code dbo.webhook_deliveries}. */
    public record QueuedWebhookDelivery(
            long deliveryId,
            long endpointId,
            String eventId,
            String eventType,
            String status) {}

    private final AuthSecrets secrets;
    private final Clock clock;
    private final SecureRandom random;
    private final WebhookUrlGuard urlGuard;

    public WebhookService(AuthSecrets secrets) {
        this(secrets, Clock.systemUTC(), new SecureRandom(),
                new WebhookUrlGuard(WebhookEgressPolicy.production(), DnsResolver.system()));
    }

    public WebhookService(AuthSecrets secrets, Clock clock) {
        this(secrets, clock, new SecureRandom(),
                new WebhookUrlGuard(WebhookEgressPolicy.production(), DnsResolver.system()));
    }

    WebhookService(AuthSecrets secrets, Clock clock, SecureRandom random, WebhookUrlGuard urlGuard) {
        this.secrets = Objects.requireNonNull(secrets, "secrets");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.random = Objects.requireNonNull(random, "random");
        this.urlGuard = Objects.requireNonNull(urlGuard, "urlGuard");
    }

    /** Factory accepting a custom DNS resolver list/function for deterministic tests without live external DNS. */
    public static WebhookService withCustomDns(
            AuthSecrets secrets,
            Clock clock,
            java.util.function.Function<String, java.net.InetAddress[]> resolverFn) {
        Objects.requireNonNull(resolverFn, "resolverFn");
        DnsResolver resolver = host -> {
            java.net.InetAddress[] answers = resolverFn.apply(host);
            if (answers == null || answers.length == 0) {
                throw new java.net.UnknownHostException("no answer");
            }
            return answers;
        };
        return new WebhookService(secrets, clock, new SecureRandom(),
                new WebhookUrlGuard(WebhookEgressPolicy.production(), resolver));
    }

    /** Validates {@code url} against SSRF egress rules without persisting anything. */
    public void validateEndpointUrl(String url) {
        try {
            urlGuard.validate(url);
        } catch (WebhookUrlRejectedException e) {
            throw new WebhookEndpointRejectedException(e.reason().name());
        }
    }

    /**
     * Validates {@code url} against SSRF rules, generates a 256-bit {@code whsec_...} secret, encrypts it with
     * {@link AuthSecrets} + SHA-256 digest, and persists the endpoint in {@code dbo.webhook_endpoints}.
     */
    public CreatedWebhookEndpoint registerEndpoint(
            DataSource ds,
            String districtSlug,
            Long actorUserId,
            String name,
            String url,
            Set<String> subscribedEvents) {
        String generated = SigningSecret.generate(random);
        return registerEndpointWithSecret(ds, districtSlug, actorUserId, name, url, subscribedEvents, generated);
    }

    /** Same as {@link #registerEndpoint}, allowing an explicit validated {@code whsec_...} secret. */
    public CreatedWebhookEndpoint registerEndpointWithSecret(
            DataSource ds,
            String districtSlug,
            Long actorUserId,
            String name,
            String url,
            Set<String> subscribedEvents,
            String rawSecret) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(districtSlug, "districtSlug");
        if (name == null || name.isBlank()) {
            throw new IllegalArgumentException("Endpoint name is required");
        }
        if (subscribedEvents == null || subscribedEvents.isEmpty()) {
            throw new IllegalArgumentException("At least one subscribed event is required");
        }
        for (String ev : subscribedEvents) {
            if (ev == null || (!"*".equals(ev) && !SAFE_HEADER_TOKEN.matcher(ev).matches())) {
                throw new IllegalArgumentException("Invalid event type name");
            }
        }

        validateEndpointUrl(url);
        // Validate secret entropy/shape via hydrogen-webhooks SigningSecret.
        SigningSecret.of(rawSecret);

        String secretSha256 = sha256Hex(rawSecret);
        String sealed = sealSecret(districtSlug, rawSecret, secretSha256);
        List<String> orderedEvents = new ArrayList<>(new LinkedHashSet<>(subscribedEvents));

        long id = inAuditedTx(ds, actorUserId, jdbc -> jdbc.sql("""
                INSERT INTO dbo.webhook_endpoints
                    (name, url, secret_ciphertext, events_json, active, consecutive_failures, created_by_user_id)
                VALUES (?, ?, ?, ?, 1, 0, ?);
                SELECT CAST(SCOPE_IDENTITY() AS BIGINT)
                """)
                .params(
                        name.trim(),
                        url.trim(),
                        sealed,
                        JSON.writeValueAsString(orderedEvents),
                        actorUserId == null ? new SqlParameterValue(Types.BIGINT, null) : actorUserId)
                .query(Long.class)
                .single());

        WebhookEndpointView view = new WebhookEndpointView(
                id, name.trim(), url.trim(), secretSha256, new LinkedHashSet<>(orderedEvents), true, 0);
        return new CreatedWebhookEndpoint(view, rawSecret);
    }

    /** Reads endpoint metadata (exposing the SHA-256 secret digest without decrypting). */
    public Optional<WebhookEndpointView> findEndpoint(DataSource ds, long endpointId) {
        Objects.requireNonNull(ds, "ds");
        return JdbcClient.create(ds).sql("""
                SELECT id, name, url, secret_ciphertext, events_json, active, consecutive_failures
                FROM dbo.webhook_endpoints
                WHERE id = ?
                """)
                .param(endpointId)
                .query((rs, n) -> new WebhookEndpointView(
                        rs.getLong("id"),
                        rs.getString("name"),
                        rs.getString("url"),
                        extractDigest(rs.getString("secret_ciphertext")),
                        new LinkedHashSet<>(JSON.readValue(rs.getString("events_json"), STRING_LIST)),
                        rs.getBoolean("active"),
                        rs.getInt("consecutive_failures")))
                .optional();
    }

    /**
     * Enqueues signed-delivery outbox rows in {@code dbo.webhook_deliveries} for every active endpoint in
     * the district subscribed to {@code eventType}.
     */
    public List<QueuedWebhookDelivery> enqueueEvent(
            DataSource ds,
            String eventType,
            Map<String, Object> eventData) {
        return enqueueEvent(ds, "evt_" + UUID.randomUUID().toString().replace("-", ""), eventType, eventData);
    }

    /** Enqueues an event with a caller-supplied {@code eventId} (for idempotent domain event correlation). */
    public List<QueuedWebhookDelivery> enqueueEvent(
            DataSource ds,
            String eventId,
            String eventType,
            Map<String, Object> eventData) {
        Objects.requireNonNull(ds, "ds");
        if (eventId == null || !SAFE_HEADER_TOKEN.matcher(eventId).matches()) {
            throw new IllegalArgumentException("Invalid eventId format");
        }
        if (eventType == null || !SAFE_HEADER_TOKEN.matcher(eventType).matches()) {
            throw new IllegalArgumentException("Invalid eventType format");
        }

        Instant now = clock.instant().truncatedTo(ChronoUnit.MILLIS);
        Map<String, Object> envelope = new LinkedHashMap<>();
        envelope.put("id", eventId);
        envelope.put("event", eventType);
        envelope.put("occurred_at", now.toString());
        envelope.put("data", eventData == null ? Map.of() : new LinkedHashMap<>(eventData));
        String payloadJson = JSON.writeValueAsString(envelope);

        JdbcClient jdbc = JdbcClient.create(ds);
        record EndpointCandidate(long id, List<String> events) {}
        List<EndpointCandidate> activeEndpoints = jdbc.sql("""
                SELECT id, events_json
                FROM dbo.webhook_endpoints
                WHERE active = 1 AND disabled_at IS NULL
                ORDER BY id
                """)
                .query((rs, n) -> new EndpointCandidate(
                        rs.getLong("id"),
                        JSON.readValue(rs.getString("events_json"), STRING_LIST)))
                .list();

        List<QueuedWebhookDelivery> queued = new ArrayList<>();
        LocalDateTime dueAt = LocalDateTime.ofInstant(now, ZoneOffset.UTC);
        for (EndpointCandidate ep : activeEndpoints) {
            if (!ep.events().contains(eventType) && !ep.events().contains("*")) {
                continue;
            }
            long deliveryId = jdbc.sql("""
                    INSERT INTO dbo.webhook_deliveries
                        (webhook_endpoint_id, event_id, event_type, payload_json, status, attempt_count, next_attempt_at, created_at)
                    VALUES (?, ?, ?, ?, N'pending', 0, ?, ?);
                    SELECT CAST(SCOPE_IDENTITY() AS BIGINT)
                    """)
                    .params(ep.id(), eventId, eventType, payloadJson, dueAt, dueAt)
                    .query(Long.class)
                    .single();
            queued.add(new QueuedWebhookDelivery(deliveryId, ep.id(), eventId, eventType, "pending"));
        }
        return List.copyOf(queued);
    }

    /** Decrypts and integrity-checks {@code secret_ciphertext} for the district's delivery worker. */
    public UnlockedSigningSecret unlockSecret(String districtSlug, String secretCiphertext) {
        Objects.requireNonNull(districtSlug, "districtSlug");
        Objects.requireNonNull(secretCiphertext, "secretCiphertext");
        String expectedSha256 = extractDigest(secretCiphertext);
        int sep = CIPHERTEXT_PREFIX.length() + SHA256_HEX_LEN;
        if (secretCiphertext.length() <= sep + 1 || secretCiphertext.charAt(sep) != ':') {
            throw new IllegalArgumentException("Malformed webhook secret ciphertext envelope");
        }
        byte[] rawCiphertext = Base64.getUrlDecoder().decode(secretCiphertext.substring(sep + 1));
        byte[] plaintextBytes = secrets.decrypt(rawCiphertext, aadContext(districtSlug, expectedSha256));
        String rawSecret = new String(plaintextBytes, StandardCharsets.UTF_8);
        String actualSha256 = sha256Hex(rawSecret);
        if (!MessageDigest.isEqual(
                expectedSha256.getBytes(StandardCharsets.US_ASCII),
                actualSha256.getBytes(StandardCharsets.US_ASCII))) {
            throw new IllegalArgumentException("Webhook secret digest mismatch");
        }
        SigningSecret.of(rawSecret);
        return new UnlockedSigningSecret(rawSecret, actualSha256);
    }

    /** Signs {@code rawBody} using the endpoint's decrypted secret via {@link WebhookSigner}. */
    public SignedWebhookHeaders signPayload(
            DataSource ds, String districtSlug, long endpointId, long epochSeconds, String rawBody) {
        Objects.requireNonNull(ds, "ds");
        String ciphertext = JdbcClient.create(ds)
                .sql("SELECT secret_ciphertext FROM dbo.webhook_endpoints WHERE id = ?")
                .param(endpointId)
                .query(String.class)
                .optional()
                .orElseThrow(() -> new IllegalArgumentException("Webhook endpoint not found"));
        UnlockedSigningSecret unlocked = unlockSecret(districtSlug, ciphertext);
        WebhookSigner.SignedHeaders signed =
                WebhookSigner.sign(SigningSecret.of(unlocked.rawSecret()), epochSeconds, rawBody);
        return new SignedWebhookHeaders(signed.timestamp(), signed.signature());
    }

    /** Verifies an {@code X-Hydrogen-Signature-256} header against a raw secret using {@link WebhookSigner}. */
    public static boolean verifySignature(
            String rawSecret, String timestampHeader, String signatureHeader, String rawBody, Instant now, Duration tolerance) {
        return WebhookSigner.verify(SigningSecret.of(rawSecret), timestampHeader, signatureHeader, rawBody, now, tolerance)
                == WebhookSigner.Verification.VALID;
    }

    /** Extracts the stored SHA-256 hex digest from {@code secret_ciphertext} without decrypting. */
    public static String extractDigest(String secretCiphertext) {
        if (secretCiphertext == null || !secretCiphertext.startsWith(CIPHERTEXT_PREFIX)
                || secretCiphertext.length() <= CIPHERTEXT_PREFIX.length() + SHA256_HEX_LEN) {
            throw new IllegalArgumentException("Malformed webhook secret ciphertext envelope");
        }
        String hex = secretCiphertext.substring(CIPHERTEXT_PREFIX.length(), CIPHERTEXT_PREFIX.length() + SHA256_HEX_LEN);
        for (int i = 0; i < hex.length(); i++) {
            char c = hex.charAt(i);
            if (!((c >= '0' && c <= '9') || (c >= 'a' && c <= 'f'))) {
                throw new IllegalArgumentException("Malformed webhook secret SHA-256 digest");
            }
        }
        return hex;
    }

    public static String sha256Hex(String value) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    private String sealSecret(String districtSlug, String rawSecret, String sha256Hex) {
        byte[] encrypted = secrets.encrypt(rawSecret.getBytes(StandardCharsets.UTF_8), aadContext(districtSlug, sha256Hex));
        return CIPHERTEXT_PREFIX + sha256Hex + ":" + Base64.getUrlEncoder().withoutPadding().encodeToString(encrypted);
    }

    private static String aadContext(String districtSlug, String sha256Hex) {
        return "webhook_endpoints|" + districtSlug + "|" + sha256Hex;
    }

    private static <T> T inAuditedTx(DataSource ds, Long actorUserId, java.util.function.Function<JdbcClient, T> work) {
        if (!TransactionSynchronizationManager.isActualTransactionActive()) {
            return new TransactionTemplate(new DataSourceTransactionManager(ds))
                    .execute(status -> inAuditedTx(ds, actorUserId, work));
        }
        Supplier<T> action = () -> work.apply(JdbcClient.create(ds));
        if (actorUserId == null || actorUserId <= 0) {
            return action.get();
        }
        try {
            return new ActorContextConnection(ds).callAs(actorUserId, c -> action.get());
        } catch (SQLException e) {
            throw new UncategorizedSQLException("Setting audit actor context", null, e);
        }
    }
}
