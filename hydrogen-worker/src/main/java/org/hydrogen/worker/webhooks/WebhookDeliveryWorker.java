package org.hydrogen.worker.webhooks;

import java.sql.Types;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import javax.sql.DataSource;
import org.hydrogen.core.tenant.TenantContext;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.db.tenancy.TenantRegistry;
import org.hydrogen.domain.api.WebhookService;
import org.hydrogen.domain.api.WebhookService.UnlockedSigningSecret;
import org.hydrogen.webhooks.delivery.DeliveryAttemptResult;
import org.hydrogen.webhooks.delivery.DnsResolver;
import org.hydrogen.webhooks.delivery.HttpWebhookDispatcher;
import org.hydrogen.webhooks.delivery.OutboundWebhook;
import org.hydrogen.webhooks.delivery.RetryBackoffPolicy;
import org.hydrogen.webhooks.delivery.RetryBackoffPolicy.RetryDecision;
import org.hydrogen.webhooks.delivery.SigningSecret;
import org.hydrogen.webhooks.delivery.WebhookEgressPolicy;
import org.hydrogen.webhooks.delivery.WebhookSigner;
import org.hydrogen.webhooks.delivery.WebhookUrlGuard;
import org.hydrogen.webhooks.delivery.WebhookUrlRejectedException;
import org.hydrogen.worker.DistrictTaskPayload;
import org.hydrogen.worker.DistrictTaskRunner;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.SqlParameterValue;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Claims pending and due webhook deliveries from {@code dbo.webhook_deliveries}, signs them with HMAC-SHA256,
 * enforces SSRF egress validation via {@code hydrogen-webhooks}, and applies exponential backoff retries with
 * max-attempt dead-lettering.
 *
 * <p>Security &amp; operational invariants:
 * <ul>
 *   <li>Claims rows in a short transaction using {@code WITH (UPDLOCK, READPAST, ROWLOCK)} and a lease horizon on
 *       {@code next_attempt_at}, releasing the JDBC connection before any network I/O runs.</li>
 *   <li>Never logs or persists signing secrets, raw URLs, request payloads, or receiver response bodies in
 *       {@code last_error_code} or log lines — only bounded enum codes and numeric identifiers.</li>
 * </ul>
 */
public final class WebhookDeliveryWorker implements AutoCloseable {

    public static final int DEFAULT_BATCH_SIZE = 25;
    private static final Duration CLAIM_LEASE = Duration.ofSeconds(60);
    private static final Logger log = LoggerFactory.getLogger(WebhookDeliveryWorker.class);

    /** Signed HTTP envelope handed to a transport. {@code toString()} omits URL, secret, and body. */
    public record SignedRequest(
            String url,
            String eventName,
            String deliveryHeaderId,
            String timestampHeader,
            String signatureHeader,
            String signature256Header,
            String rawJsonBody) {
        @Override
        public String toString() {
            return "SignedRequest[eventName=" + eventName + ", deliveryHeaderId=" + deliveryHeaderId + "]";
        }
    }

    /** Pluggable outbound transport; production wraps {@link HttpWebhookDispatcher}. */
    @FunctionalInterface
    public interface Transport extends AutoCloseable {
        DeliveryAttemptResult deliver(OutboundWebhook webhook, SignedRequest signedRequest);

        @Override
        default void close() {}
    }

    /** Outcome summary of one district batch run. */
    public record BatchOutcome(int claimed, int delivered, int scheduledForRetry, int deadLettered) {}

    private final TenantPoolManager pools;
    private final TenantRegistry registry;
    private final WebhookService webhookService;
    private final Clock clock;
    private final RetryBackoffPolicy retryPolicy;
    private final Transport transport;
    private final int batchSize;

    public WebhookDeliveryWorker(
            TenantPoolManager pools,
            TenantRegistry registry,
            WebhookService webhookService,
            Clock clock) {
        this(
                pools,
                registry,
                webhookService,
                clock,
                RetryBackoffPolicy.defaults(),
                defaultDispatcherTransport(clock, DnsResolver.system()),
                DEFAULT_BATCH_SIZE);
    }

    public WebhookDeliveryWorker(
            TenantPoolManager pools,
            TenantRegistry registry,
            WebhookService webhookService,
            Clock clock,
            RetryBackoffPolicy retryPolicy,
            Transport transport,
            int batchSize) {
        this.pools = Objects.requireNonNull(pools, "pools");
        this.registry = Objects.requireNonNull(registry, "registry");
        this.webhookService = Objects.requireNonNull(webhookService, "webhookService");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.retryPolicy = Objects.requireNonNull(retryPolicy, "retryPolicy");
        this.transport = Objects.requireNonNull(transport, "transport");
        if (batchSize < 1) {
            throw new IllegalArgumentException("batchSize must be >= 1");
        }
        this.batchSize = batchSize;
    }

    /** Builds a real {@link HttpWebhookDispatcher} transport using {@link WebhookEgressPolicy#production()}. */
    public static Transport defaultDispatcherTransport(Clock clock, DnsResolver dnsResolver) {
        WebhookUrlGuard guard = new WebhookUrlGuard(WebhookEgressPolicy.production(), dnsResolver);
        HttpWebhookDispatcher dispatcher =
                new HttpWebhookDispatcher(guard, clock, HttpWebhookDispatcher.Config.defaults());
        return new Transport() {
            @Override
            public DeliveryAttemptResult deliver(OutboundWebhook webhook, SignedRequest signedRequest) {
                return dispatcher.deliver(webhook);
            }

            @Override
            public void close() {
                dispatcher.close();
            }
        };
    }

    /**
     * Wraps a receiver delegate with {@link WebhookUrlGuard} SSRF validation first, so tests using an
     * in-memory/mock HTTP exchange still enforce identical SSRF URL &amp; DNS blocking before delivery.
     */
    public static Transport guardedTransport(
            WebhookUrlGuard guard,
            java.util.function.Function<SignedRequest, DeliveryAttemptResult> sender) {
        Objects.requireNonNull(guard, "guard");
        Objects.requireNonNull(sender, "sender");
        return (webhook, signed) -> {
            try {
                guard.validate(webhook.url());
            } catch (WebhookUrlRejectedException rejected) {
                DeliveryAttemptResult.ErrorCode code =
                        rejected.reason() == WebhookUrlRejectedException.Reason.DNS_FAILURE
                                ? DeliveryAttemptResult.ErrorCode.DNS_FAILURE
                                : DeliveryAttemptResult.ErrorCode.URL_REJECTED;
                return new DeliveryAttemptResult(false, code, 0, Duration.ZERO, "", false, rejected.reason(), 0L);
            }
            return sender.apply(signed);
        };
    }

    /** Processes one batch of due deliveries for the district currently bound in {@link TenantContext}. */
    public BatchOutcome processBoundDistrict() {
        TenantDescriptor tenant = TenantContext.requireCurrent();
        return processDistrict(pools.primaryFor(tenant), tenant.slug());
    }

    /** Sweeps all active districts in {@link TenantRegistry} via {@link DistrictTaskRunner}. */
    public int sweepAllActiveDistricts(DistrictTaskRunner runner) {
        Objects.requireNonNull(runner, "runner");
        int totalClaimed = 0;
        for (TenantDescriptor tenant : registry.listActive()) {
            if (!tenant.isActive()) {
                continue;
            }
            int[] count = {0};
            try {
                runner.runUnchecked(new DistrictTaskPayload(tenant.slug(), "{}"), payload -> {
                    BatchOutcome out = processBoundDistrict();
                    count[0] = out.claimed();
                });
                totalClaimed += count[0];
            } catch (RuntimeException e) {
                // Log only district slug and exception class — never connection strings, secrets, or payloads.
                log.error("Webhook delivery sweep failed for district={} errorType={}",
                        tenant.slug(), e.getClass().getSimpleName());
            }
        }
        return totalClaimed;
    }

    /** Claims and dispatches up to {@code batchSize} due deliveries on {@code ds} for {@code districtSlug}. */
    public BatchOutcome processDistrict(DataSource ds, String districtSlug) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(districtSlug, "districtSlug");

        List<ClaimedDelivery> claimedRows = claimDueDeliveries(ds);
        if (claimedRows.isEmpty()) {
            return new BatchOutcome(0, 0, 0, 0);
        }

        int deliveredCount = 0;
        int retryCount = 0;
        int deadLetterCount = 0;

        for (ClaimedDelivery row : claimedRows) {
            OutcomeKind kind = dispatchOne(ds, districtSlug, row);
            switch (kind) {
                case DELIVERED -> deliveredCount++;
                case RETRYING -> retryCount++;
                case DEAD_LETTER -> deadLetterCount++;
            }
        }

        return new BatchOutcome(claimedRows.size(), deliveredCount, retryCount, deadLetterCount);
    }

    @Override
    public void close() {
        transport.close();
    }

    // ---- Internals --------------------------------------------------------------------------------------

    private enum OutcomeKind { DELIVERED, RETRYING, DEAD_LETTER }

    private record ClaimedDelivery(
            long id,
            long endpointId,
            String eventId,
            String eventType,
            String payloadJson,
            int attemptCount) {}

    private record EndpointRecord(
            long id,
            String url,
            String secretCiphertext,
            boolean active,
            boolean disabled) {}

    private List<ClaimedDelivery> claimDueDeliveries(DataSource ds) {
        Instant now = nowMillis();
        LocalDateTime nowUtc = toUtcDateTime(now);
        LocalDateTime leaseUntilUtc = toUtcDateTime(now.plus(CLAIM_LEASE));

        List<ClaimedDelivery> claimed = new TransactionTemplate(new DataSourceTransactionManager(ds))
                .execute(status -> JdbcClient.create(ds).sql("""
                        ;WITH due AS (
                            SELECT TOP (?) id
                            FROM dbo.webhook_deliveries WITH (UPDLOCK, READPAST, ROWLOCK)
                            WHERE status IN (N'pending', N'retrying')
                              AND (next_attempt_at IS NULL OR next_attempt_at <= ?)
                            ORDER BY COALESCE(next_attempt_at, created_at) ASC, id ASC
                        )
                        UPDATE d
                        SET d.status = N'retrying',
                            d.attempt_count = d.attempt_count + 1,
                            d.next_attempt_at = ?
                        OUTPUT inserted.id, inserted.webhook_endpoint_id, inserted.event_id,
                               inserted.event_type, inserted.payload_json, inserted.attempt_count
                        FROM dbo.webhook_deliveries AS d
                        JOIN due ON due.id = d.id
                        """)
                        .params(batchSize, nowUtc, leaseUntilUtc)
                        .query((rs, n) -> new ClaimedDelivery(
                                rs.getLong("id"),
                                rs.getLong("webhook_endpoint_id"),
                                rs.getString("event_id"),
                                rs.getString("event_type"),
                                rs.getString("payload_json"),
                                rs.getInt("attempt_count")))
                        .list());
        return claimed == null ? List.of() : new ArrayList<>(claimed);
    }

    private OutcomeKind dispatchOne(DataSource ds, String districtSlug, ClaimedDelivery delivery) {
        JdbcClient jdbc = JdbcClient.create(ds);
        Optional<EndpointRecord> endpointOpt = jdbc.sql("""
                SELECT id, url, secret_ciphertext, active,
                       CASE WHEN disabled_at IS NOT NULL THEN 1 ELSE 0 END AS is_disabled
                FROM dbo.webhook_endpoints
                WHERE id = ?
                """)
                .param(delivery.endpointId())
                .query((rs, n) -> new EndpointRecord(
                        rs.getLong("id"),
                        rs.getString("url"),
                        rs.getString("secret_ciphertext"),
                        rs.getBoolean("active"),
                        rs.getInt("is_disabled") == 1))
                .optional();

        if (endpointOpt.isEmpty() || !endpointOpt.get().active() || endpointOpt.get().disabled()) {
            markDeadLetter(jdbc, delivery.id(), delivery.endpointId(), 0, "ENDPOINT_DISABLED", false);
            return OutcomeKind.DEAD_LETTER;
        }

        EndpointRecord endpoint = endpointOpt.get();
        SigningSecret signingSecret;
        try {
            UnlockedSigningSecret unlocked = webhookService.unlockSecret(districtSlug, endpoint.secretCiphertext());
            signingSecret = SigningSecret.of(unlocked.rawSecret());
        } catch (RuntimeException badCiphertext) {
            log.warn("Webhook secret unlock failed: district={} endpointId={} deliveryId={}",
                    districtSlug, endpoint.id(), delivery.id());
            markDeadLetter(jdbc, delivery.id(), endpoint.id(), 0, "SECRET_DECRYPT_FAILED", true);
            return OutcomeKind.DEAD_LETTER;
        }

        String deliveryHeaderId = "dlv_" + delivery.id();
        long epochSeconds = clock.instant().getEpochSecond();
        WebhookSigner.SignedHeaders headers =
                WebhookSigner.sign(signingSecret, epochSeconds, delivery.payloadJson());
        SignedRequest signed = new SignedRequest(
                endpoint.url(),
                delivery.eventType(),
                deliveryHeaderId,
                headers.timestamp(),
                headers.signature(),
                headers.signature(),
                delivery.payloadJson());
        OutboundWebhook outbound = new OutboundWebhook(
                endpoint.url(),
                signingSecret,
                delivery.eventType(),
                deliveryHeaderId,
                delivery.payloadJson());

        DeliveryAttemptResult attemptResult;
        try {
            attemptResult = transport.deliver(outbound, signed);
        } catch (RuntimeException unexpected) {
            attemptResult = new DeliveryAttemptResult(
                    false, DeliveryAttemptResult.ErrorCode.NETWORK_ERROR, 0, Duration.ZERO, "", false, null, 0L);
        }

        RetryDecision decision = retryPolicy.decide(delivery.attemptCount(), attemptResult);
        Instant finishedAt = nowMillis();

        return switch (decision.action()) {
            case DONE -> {
                markDelivered(jdbc, delivery.id(), endpoint.id(), attemptResult.httpStatus(), finishedAt);
                yield OutcomeKind.DELIVERED;
            }
            case RETRY -> {
                Instant nextAttemptAt = finishedAt.plus(decision.delay());
                String code = safeErrorCode(attemptResult, false);
                markRetrying(jdbc, delivery.id(), endpoint.id(), attemptResult.httpStatus(), code, nextAttemptAt);
                log.info("Webhook delivery scheduled for retry: district={} deliveryId={} attempt={} code={}",
                        districtSlug, delivery.id(), delivery.attemptCount(), code);
                yield OutcomeKind.RETRYING;
            }
            case DEAD_LETTER -> {
                boolean exhausted = delivery.attemptCount() >= retryPolicy.maxAttempts();
                String code = safeErrorCode(attemptResult, exhausted);
                markDeadLetter(jdbc, delivery.id(), endpoint.id(), attemptResult.httpStatus(), code, true);
                log.warn("Webhook delivery dead-lettered: district={} deliveryId={} attempt={} code={}",
                        districtSlug, delivery.id(), delivery.attemptCount(), code);
                yield OutcomeKind.DEAD_LETTER;
            }
        };
    }

    private static void markDelivered(
            JdbcClient jdbc, long deliveryId, long endpointId, int httpStatus, Instant deliveredAt) {
        jdbc.sql("""
                UPDATE dbo.webhook_deliveries
                SET status = N'delivered',
                    last_http_status = ?,
                    last_error_code = NULL,
                    next_attempt_at = NULL,
                    delivered_at = ?
                WHERE id = ?
                """)
                .params(
                        httpStatus > 0 ? httpStatus : new SqlParameterValue(Types.INTEGER, null),
                        toUtcDateTime(deliveredAt),
                        deliveryId)
                .update();
        jdbc.sql("""
                UPDATE dbo.webhook_endpoints
                SET consecutive_failures = 0,
                    updated_at = SYSUTCDATETIME()
                WHERE id = ?
                """)
                .param(endpointId)
                .update();
    }

    private static void markRetrying(
            JdbcClient jdbc,
            long deliveryId,
            long endpointId,
            int httpStatus,
            String errorCode,
            Instant nextAttemptAt) {
        jdbc.sql("""
                UPDATE dbo.webhook_deliveries
                SET status = N'retrying',
                    last_http_status = ?,
                    last_error_code = ?,
                    next_attempt_at = ?
                WHERE id = ?
                """)
                .params(
                        httpStatus > 0 ? httpStatus : new SqlParameterValue(Types.INTEGER, null),
                        errorCode,
                        toUtcDateTime(nextAttemptAt),
                        deliveryId)
                .update();
        incrementEndpointFailures(jdbc, endpointId);
    }

    private static void markDeadLetter(
            JdbcClient jdbc,
            long deliveryId,
            long endpointId,
            int httpStatus,
            String errorCode,
            boolean bumpEndpointFailures) {
        jdbc.sql("""
                UPDATE dbo.webhook_deliveries
                SET status = N'dead_letter',
                    last_http_status = ?,
                    last_error_code = ?,
                    next_attempt_at = NULL
                WHERE id = ?
                """)
                .params(
                        httpStatus > 0 ? httpStatus : new SqlParameterValue(Types.INTEGER, null),
                        errorCode,
                        deliveryId)
                .update();
        if (bumpEndpointFailures) {
            incrementEndpointFailures(jdbc, endpointId);
        }
    }

    private static void incrementEndpointFailures(JdbcClient jdbc, long endpointId) {
        jdbc.sql("""
                UPDATE dbo.webhook_endpoints
                SET consecutive_failures = consecutive_failures + 1,
                    updated_at = SYSUTCDATETIME()
                WHERE id = ?
                """)
                .param(endpointId)
                .update();
    }

    private static String safeErrorCode(DeliveryAttemptResult result, boolean exhausted) {
        StringBuilder code = new StringBuilder();
        if (exhausted) {
            code.append("ATTEMPTS_EXHAUSTED:");
        }
        code.append(result.errorCode().name());
        if (result.urlRejection() != null) {
            code.append(':').append(result.urlRejection().name());
        }
        String built = code.toString();
        return built.length() > 100 ? built.substring(0, 100) : built;
    }

    private Instant nowMillis() {
        return clock.instant().truncatedTo(ChronoUnit.MILLIS);
    }

    private static LocalDateTime toUtcDateTime(Instant instant) {
        return LocalDateTime.ofInstant(instant.truncatedTo(ChronoUnit.MILLIS), ZoneOffset.UTC);
    }
}
