package org.hydrogen.webhooks.delivery;

import java.io.ByteArrayOutputStream;
import java.net.ConnectException;
import java.net.ProxySelector;
import java.net.http.HttpClient;
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import javax.net.ssl.SSLException;

/**
 * Executes a single signed webhook delivery. It never retries; {@link RetryBackoffPolicy} decides that.
 *
 * <p>Hardening: the URL is validated by {@link WebhookUrlGuard} (including a fresh DNS resolution) immediately
 * before the request is built; redirects are never followed ({@code Redirect.NEVER}) so a public endpoint cannot
 * bounce the worker to {@code 169.254.169.254}; the system proxy is disabled; the response is streamed through a
 * subscriber that cancels the exchange after {@link #MAX_RESPONSE_BYTES}; and a hard total deadline covers slow
 * body trickling (which {@code HttpRequest.timeout} does not).
 *
 * <p><b>Residual gap:</b> {@code java.net.http} resolves the hostname itself when it connects, so DNS rebinding
 * between the guard's lookup and the connect cannot be excluded in-process; the re-check narrows the window (the JVM
 * positive-DNS cache normally makes both lookups agree). Keep a network-level egress deny for private ranges as
 * defence in depth.
 */
public final class HttpWebhookDispatcher implements AutoCloseable {

    public static final int MAX_RESPONSE_BYTES = 16 * 1024;
    public static final int MAX_REQUEST_BYTES = 256 * 1024;
    static final String USER_AGENT = "Hydrogen-Webhooks/1";
    static final String HEADER_EVENT = "X-Hydrogen-Event";
    static final String HEADER_DELIVERY = "X-Hydrogen-Delivery";

    /** Timeouts. {@code requestTimeout} bounds time to response headers; {@code totalTimeout} bounds everything. */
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
    private final HttpClient client;

    public HttpWebhookDispatcher(WebhookUrlGuard guard, Clock clock, Config config) {
        this.guard = Objects.requireNonNull(guard, "guard");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.config = Objects.requireNonNull(config, "config");
        this.client = HttpClient.newBuilder()
                .followRedirects(HttpClient.Redirect.NEVER)
                .proxy(ProxySelector.of(null)) // null address means always connect directly, ignoring system proxies
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(config.connectTimeout())
                .build();
    }

    public DeliveryAttemptResult deliver(OutboundWebhook webhook) {
        long started = System.nanoTime();
        Objects.requireNonNull(webhook, "webhook");
        byte[] body = webhook.body().getBytes(StandardCharsets.UTF_8);
        if (!webhook.hasSafeHeaderValues() || body.length > MAX_REQUEST_BYTES) {
            return DeliveryAttemptResult.failure(DeliveryAttemptResult.ErrorCode.INVALID_REQUEST, elapsed(started));
        }

        ValidatedTarget target;
        try {
            target = guard.validate(webhook.url());
        } catch (WebhookUrlRejectedException e) {
            return DeliveryAttemptResult.urlRejected(e.reason(), elapsed(started));
        }

        Instant now = clock.instant();
        CompletableFuture<HttpResponse<BoundedBody>> future = null;
        try {
            WebhookSigner.SignedHeaders signed = WebhookSigner.sign(webhook.secret(), now.getEpochSecond(), body);
            HttpRequest request = HttpRequest.newBuilder(target.uri())
                    .timeout(config.requestTimeout())
                    .header("Content-Type", "application/json")
                    .header("User-Agent", USER_AGENT)
                    .header(HEADER_EVENT, webhook.eventName())
                    .header(HEADER_DELIVERY, webhook.deliveryId())
                    .header(WebhookSigner.HEADER_TIMESTAMP, signed.timestamp())
                    .header(WebhookSigner.HEADER_SIGNATURE, signed.signature())
                    .POST(HttpRequest.BodyPublishers.ofByteArray(body))
                    .build();
            future = client.sendAsync(request, info -> new BoundedBodySubscriber(MAX_RESPONSE_BYTES));
            HttpResponse<BoundedBody> response = future.get(config.totalTimeout().toMillis(), TimeUnit.MILLISECONDS);
            return classify(response, now, elapsed(started));
        } catch (TimeoutException e) {
            future.cancel(true);
            return DeliveryAttemptResult.failure(DeliveryAttemptResult.ErrorCode.TIMEOUT, elapsed(started));
        } catch (InterruptedException e) {
            future.cancel(true);
            Thread.currentThread().interrupt();
            return DeliveryAttemptResult.failure(DeliveryAttemptResult.ErrorCode.INTERRUPTED, elapsed(started));
        } catch (ExecutionException e) {
            return DeliveryAttemptResult.failure(errorCodeFor(e), elapsed(started));
        } catch (RuntimeException e) {
            // Never let a request-building or client failure escape deliver(); it carries URLs in its message.
            if (future != null) {
                future.cancel(true);
            }
            return DeliveryAttemptResult.failure(DeliveryAttemptResult.ErrorCode.NETWORK_ERROR, elapsed(started));
        }
    }

    /** The underlying client, for posture tests in this package only. */
    HttpClient client() {
        return client;
    }

    @Override
    public void close() {
        client.close();
    }

    private static DeliveryAttemptResult classify(HttpResponse<BoundedBody> response, Instant now, long millis) {
        int status = response.statusCode();
        BoundedBody body = response.body();
        String text = new String(body.bytes(), StandardCharsets.UTF_8);
        Duration retryAfter = response.headers().firstValue("Retry-After")
                .map(value -> parseRetryAfter(value, now)).orElse(Duration.ZERO);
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
                text, body.truncated(), null, millis);
    }

    /** Delta-seconds or HTTP-date; anything else (or negative) is treated as absent. */
    static Duration parseRetryAfter(String value, Instant now) {
        String v = value.trim();
        if (v.isEmpty()) {
            return Duration.ZERO;
        }
        if (v.length() <= 10 && v.chars().allMatch(c -> c >= '0' && c <= '9')) {
            return Duration.ofSeconds(Long.parseLong(v));
        }
        try {
            ZonedDateTime when = ZonedDateTime.parse(v, DateTimeFormatter.RFC_1123_DATE_TIME.withZone(ZoneOffset.UTC));
            Duration d = Duration.between(now, when.toInstant());
            return d.isNegative() ? Duration.ZERO : d;
        } catch (DateTimeParseException e) {
            return Duration.ZERO;
        }
    }

    private static DeliveryAttemptResult.ErrorCode errorCodeFor(ExecutionException e) {
        Throwable t = e;
        for (int depth = 0; t != null && depth < 6; depth++, t = t.getCause()) {
            if (t instanceof HttpConnectTimeoutException || t instanceof ConnectException) {
                return DeliveryAttemptResult.ErrorCode.CONNECT_FAILED;
            }
            if (t instanceof HttpTimeoutException) {
                return DeliveryAttemptResult.ErrorCode.TIMEOUT;
            }
            if (t instanceof SSLException) {
                return DeliveryAttemptResult.ErrorCode.TLS_FAILURE;
            }
        }
        return DeliveryAttemptResult.ErrorCode.NETWORK_ERROR;
    }

    private static long elapsed(long startedNanos) {
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNanos);
    }

    record BoundedBody(byte[] bytes, boolean truncated) {}

    /** Accumulates at most {@code limit} bytes, then cancels the exchange so the rest is never read. */
    private static final class BoundedBodySubscriber implements HttpResponse.BodySubscriber<BoundedBody> {
        private final int limit;
        private final ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        private final CompletableFuture<BoundedBody> result = new CompletableFuture<>();
        private Flow.Subscription subscription;
        private boolean truncated;
        private boolean finished;

        BoundedBodySubscriber(int limit) {
            this.limit = limit;
        }

        @Override
        public void onSubscribe(Flow.Subscription subscription) {
            this.subscription = subscription;
            subscription.request(Long.MAX_VALUE);
        }

        @Override
        public void onNext(List<ByteBuffer> items) {
            if (finished) {
                return;
            }
            for (ByteBuffer item : items) {
                int available = item.remaining();
                int room = limit - buffer.size();
                if (available > room) {
                    byte[] part = new byte[room];
                    item.get(part);
                    buffer.write(part, 0, room);
                    truncated = true;
                    finish();
                    subscription.cancel();
                    return;
                }
                byte[] part = new byte[available];
                item.get(part);
                buffer.write(part, 0, available);
            }
        }

        @Override
        public void onError(Throwable throwable) {
            if (!finished) {
                finished = true;
                result.completeExceptionally(throwable);
            }
        }

        @Override
        public void onComplete() {
            finish();
        }

        private void finish() {
            if (!finished) {
                finished = true;
                result.complete(new BoundedBody(buffer.toByteArray(), truncated));
            }
        }

        @Override
        public CompletableFuture<BoundedBody> getBody() {
            return result;
        }
    }
}
