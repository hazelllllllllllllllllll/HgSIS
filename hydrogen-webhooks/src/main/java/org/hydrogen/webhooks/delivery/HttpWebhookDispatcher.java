package org.hydrogen.webhooks.delivery;

import java.nio.charset.StandardCharsets;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocketFactory;

/**
 * Executes a single signed webhook delivery. It never retries; {@link RetryBackoffPolicy} decides that.
 *
 * <p>Hardening:
 * <ul>
 *   <li>The URL is validated by {@link WebhookUrlGuard}, including a fresh DNS resolution, immediately before the
 *       send, and that resolution runs inside the hard total deadline.</li>
 *   <li>The connection is pinned to the addresses the guard vetted ({@link PinnedHttpClient}): the hostname is never
 *       resolved a second time, so a DNS answer that changes between the check and the connect (rebinding) cannot
 *       steer the connection inward. TLS still verifies the certificate against the hostname and sends it as SNI.</li>
 *   <li>A strict HTTP/1.1 exchange ({@link Http11Exchange}): no redirects are followed, no proxy is used, header and
 *       body sizes are bounded, and the response body is cut at {@link #MAX_RESPONSE_BYTES}.</li>
 *   <li>A hard total deadline covers DNS, connect, TLS and the whole exchange; a watchdog closes the socket when it
 *       passes, so a trickled body cannot outlive it.</li>
 * </ul>
 *
 * <p>Use {@link DnsResolver#system()} in production. Deployment must also deny egress to private ranges at the
 * network layer (see the module README); that is a stated requirement, not an optional extra.
 */
public final class HttpWebhookDispatcher implements AutoCloseable {

    public static final int MAX_RESPONSE_BYTES = 16 * 1024;
    public static final int MAX_REQUEST_BYTES = 256 * 1024;
    /** Upper bound on a parsed {@code Retry-After}, the same cap {@link RetryBackoffPolicy#defaults()} applies. */
    public static final Duration MAX_RETRY_AFTER = Duration.ofHours(1);
    static final String USER_AGENT = "Hydrogen-Webhooks/1";
    static final String HEADER_EVENT = "X-Hydrogen-Event";
    static final String HEADER_DELIVERY = "X-Hydrogen-Delivery";

    /**
     * Timeouts. {@code connectTimeout} bounds each TCP connect; {@code requestTimeout} bounds the time from sending
     * the request to the end of the response headers; {@code totalTimeout} bounds everything, DNS included.
     */
    public record Config(Duration connectTimeout, Duration requestTimeout, Duration totalTimeout) {
        public Config {
            for (Duration d : List.of(connectTimeout, requestTimeout, totalTimeout)) {
                if (d == null || d.isZero() || d.isNegative()) {
                    throw new IllegalArgumentException("timeouts must be positive");
                }
            }
        }

        public static Config defaults() {
            return new Config(Duration.ofSeconds(5), Duration.ofSeconds(10), Duration.ofSeconds(15));
        }
    }

    private final WebhookUrlGuard guard;
    private final Clock clock;
    private final Config config;
    private final PinnedHttpClient client;
    private final ExecutorService dnsExecutor;

    public HttpWebhookDispatcher(WebhookUrlGuard guard, Clock clock, Config config) {
        this(guard, clock, config, defaultTlsSocketFactory(), Connector.direct());
    }

    /** Package-private: tests substitute the trust source and record which address is dialled. */
    HttpWebhookDispatcher(WebhookUrlGuard guard, Clock clock, Config config, SSLSocketFactory tlsFactory,
                          Connector connector) {
        this.guard = Objects.requireNonNull(guard, "guard");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.config = Objects.requireNonNull(config, "config");
        this.client = new PinnedHttpClient(Objects.requireNonNull(tlsFactory, "tlsFactory"),
                Objects.requireNonNull(connector, "connector"));
        // DNS lookups are not interruptible, so a stuck one must not hold up later deliveries: a cached pool of
        // daemon threads, each lookup abandoned (not awaited) once the deadline passes.
        this.dnsExecutor = Executors.newCachedThreadPool(runnable -> {
            Thread thread = new Thread(runnable, "hydrogen-webhook-dns");
            thread.setDaemon(true);
            return thread;
        });
    }

    static SSLSocketFactory defaultTlsSocketFactory() {
        try {
            return SSLContext.getDefault().getSocketFactory();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("default TLS context unavailable", e);
        }
    }

    public DeliveryAttemptResult deliver(OutboundWebhook webhook) {
        long started = System.nanoTime();
        long deadline = started + config.totalTimeout().toNanos();
        Objects.requireNonNull(webhook, "webhook");
        byte[] body = webhook.body().getBytes(StandardCharsets.UTF_8);
        if (!webhook.hasSafeHeaderValues() || body.length > MAX_REQUEST_BYTES) {
            return DeliveryAttemptResult.failure(DeliveryAttemptResult.ErrorCode.INVALID_REQUEST, elapsed(started));
        }

        ValidatedTarget target;
        Future<ValidatedTarget> lookup = null;
        try {
            lookup = dnsExecutor.submit(() -> guard.validate(webhook.url()));
            target = lookup.get(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
        } catch (ExecutionException e) {
            if (e.getCause() instanceof WebhookUrlRejectedException rejected) {
                return DeliveryAttemptResult.urlRejected(rejected.reason(), elapsed(started));
            }
            return DeliveryAttemptResult.failure(DeliveryAttemptResult.ErrorCode.NETWORK_ERROR, elapsed(started));
        } catch (TimeoutException e) {
            lookup.cancel(true);
            return DeliveryAttemptResult.failure(DeliveryAttemptResult.ErrorCode.TIMEOUT, elapsed(started));
        } catch (InterruptedException e) {
            lookup.cancel(true);
            Thread.currentThread().interrupt();
            return DeliveryAttemptResult.failure(DeliveryAttemptResult.ErrorCode.INTERRUPTED, elapsed(started));
        } catch (RejectedExecutionException e) {
            return DeliveryAttemptResult.failure(DeliveryAttemptResult.ErrorCode.NETWORK_ERROR, elapsed(started));
        }

        Instant now = clock.instant();
        try {
            WebhookSigner.SignedHeaders signed = WebhookSigner.sign(webhook.secret(), now.getEpochSecond(), body);
            boolean tls = "https".equalsIgnoreCase(target.uri().getScheme());
            List<String[]> headers = new ArrayList<>();
            headers.add(new String[] {"Content-Type", "application/json"});
            headers.add(new String[] {"User-Agent", USER_AGENT});
            headers.add(new String[] {HEADER_EVENT, webhook.eventName()});
            headers.add(new String[] {HEADER_DELIVERY, webhook.deliveryId()});
            headers.add(new String[] {WebhookSigner.HEADER_TIMESTAMP, signed.timestamp()});
            headers.add(new String[] {WebhookSigner.HEADER_SIGNATURE_5B, signed.signature()});
            headers.add(new String[] {WebhookSigner.HEADER_SIGNATURE, signed.signature()});
            byte[] request = Http11Exchange.requestBytes(requestTarget(target), hostHeader(target, tls), headers, body);
            Http11Exchange.Response response = client.execute(target, tls, request, config.connectTimeout(),
                    config.requestTimeout(), MAX_RESPONSE_BYTES, deadline);
            return classify(response, now, elapsed(started));
        } catch (DeliveryFailure e) {
            return DeliveryAttemptResult.failure(e.code(), elapsed(started));
        } catch (RuntimeException e) {
            // Never let an unexpected failure escape deliver(); its message could carry the URL.
            return DeliveryAttemptResult.failure(DeliveryAttemptResult.ErrorCode.NETWORK_ERROR, elapsed(started));
        }
    }

    @Override
    public void close() {
        client.close();
        dnsExecutor.shutdownNow();
    }

    /** Origin-form request target: the raw path (or {@code /}) plus the raw query. */
    static String requestTarget(ValidatedTarget target) {
        String path = target.uri().getRawPath();
        String query = target.uri().getRawQuery();
        String origin = path == null || path.isEmpty() ? "/" : path;
        return query == null ? origin : origin + "?" + query;
    }

    /** The URL's host (IPv6 kept in brackets), with the port only when it is not the scheme default. */
    static String hostHeader(ValidatedTarget target, boolean tls) {
        int defaultPort = tls ? 443 : 80;
        return target.port() == defaultPort ? target.host() : target.host() + ":" + target.port();
    }

    private static DeliveryAttemptResult classify(Http11Exchange.Response response, Instant now, long millis) {
        int status = response.status();
        String text = new String(response.body(), StandardCharsets.UTF_8);
        Duration retryAfter = response.retryAfter() == null ? Duration.ZERO : parseRetryAfter(response.retryAfter(), now);
        DeliveryAttemptResult.ErrorCode code;
        if (status >= 200 && status < 300) {
            code = DeliveryAttemptResult.ErrorCode.NONE;
        } else if (status >= 300 && status < 400) {
            code = DeliveryAttemptResult.ErrorCode.HTTP_REDIRECT_NOT_FOLLOWED;
        } else if (status == 408) {
            code = DeliveryAttemptResult.ErrorCode.HTTP_REQUEST_TIMEOUT;
        } else if (status == 429) {
            code = DeliveryAttemptResult.ErrorCode.HTTP_RATE_LIMITED;
        } else if (status >= 400 && status < 500) {
            code = DeliveryAttemptResult.ErrorCode.HTTP_CLIENT_ERROR;
        } else if (status >= 500 && status < 600) {
            code = DeliveryAttemptResult.ErrorCode.HTTP_SERVER_ERROR;
        } else {
            code = DeliveryAttemptResult.ErrorCode.HTTP_UNEXPECTED_STATUS;
        }
        return new DeliveryAttemptResult(code == DeliveryAttemptResult.ErrorCode.NONE, code, status, retryAfter,
                text, response.truncated(), null, millis);
    }

    /**
     * Delta-seconds or HTTP-date, clamped to {@link #MAX_RETRY_AFTER}; anything else (or negative) is treated as
     * absent, so a hostile receiver can never park a delivery for longer than an hour.
     */
    static Duration parseRetryAfter(String value, Instant now) {
        String v = value.trim();
        if (v.isEmpty()) {
            return Duration.ZERO;
        }
        Duration parsed;
        if (v.length() <= 10 && v.chars().allMatch(c -> c >= '0' && c <= '9')) {
            parsed = Duration.ofSeconds(Long.parseLong(v));
        } else {
            try {
                ZonedDateTime when = ZonedDateTime.parse(v,
                        DateTimeFormatter.RFC_1123_DATE_TIME.withZone(ZoneOffset.UTC));
                parsed = Duration.between(now, when.toInstant());
            } catch (DateTimeParseException e) {
                return Duration.ZERO;
            }
        }
        if (parsed.isNegative()) {
            return Duration.ZERO;
        }
        return parsed.compareTo(MAX_RETRY_AFTER) > 0 ? MAX_RETRY_AFTER : parsed;
    }

    private static long elapsed(long startedNanos) {
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNanos);
    }
}
