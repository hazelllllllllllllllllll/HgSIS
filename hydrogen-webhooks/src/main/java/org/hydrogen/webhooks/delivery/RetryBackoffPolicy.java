package org.hydrogen.webhooks.delivery;

import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.DoubleSupplier;

/**
 * Decides what to do after a delivery attempt: done, retry after a delay, or dead-letter.
 *
 * <p>Delay for attempt {@code n} (1-based, the attempt that just failed) is {@code base * multiplier^(n-1)}, capped
 * at {@code maxDelay}, then spread by +/- {@code jitterRatio} using an injectable unit-interval source so tests are
 * deterministic, and capped again. A receiver's {@code Retry-After} can only lengthen the delay and is itself
 * clamped to {@code maxRetryAfter}, so a hostile endpoint cannot park a delivery for days.
 *
 * <p>Classification: 2xx is done. Retry on network errors, timeouts, malformed responses, 5xx, 408 and 429. Dead-letter on other 4xx, on
 * 3xx (redirects are never followed and would not change on retry), on URLs the guard rejected, and once
 * {@code maxAttempts} is reached.
 */
public final class RetryBackoffPolicy {

    public enum Action { DONE, RETRY, DEAD_LETTER }

    public record RetryDecision(Action action, Duration delay, String reason) {}

    private final int maxAttempts;
    private final Duration baseDelay;
    private final double multiplier;
    private final Duration maxDelay;
    private final double jitterRatio;
    private final Duration maxRetryAfter;
    private final DoubleSupplier unitRandom;

    public RetryBackoffPolicy(int maxAttempts, Duration baseDelay, double multiplier, Duration maxDelay,
                              double jitterRatio, Duration maxRetryAfter, DoubleSupplier unitRandom) {
        if (maxAttempts < 1) {
            throw new IllegalArgumentException("maxAttempts must be >= 1");
        }
        if (multiplier < 1.0) {
            throw new IllegalArgumentException("multiplier must be >= 1");
        }
        if (jitterRatio < 0.0 || jitterRatio > 1.0) {
            throw new IllegalArgumentException("jitterRatio must be within [0, 1]");
        }
        this.maxAttempts = maxAttempts;
        this.baseDelay = requirePositive(baseDelay, "baseDelay");
        this.multiplier = multiplier;
        this.maxDelay = requirePositive(maxDelay, "maxDelay");
        this.jitterRatio = jitterRatio;
        this.maxRetryAfter = Objects.requireNonNull(maxRetryAfter, "maxRetryAfter");
        this.unitRandom = Objects.requireNonNull(unitRandom, "unitRandom");
    }

    /** 6 attempts; 30s, 2m, 8m, 32m, 1h between them; +/-20% jitter; Retry-After honoured up to 1h. */
    public static RetryBackoffPolicy defaults() {
        return new RetryBackoffPolicy(6, Duration.ofSeconds(30), 4.0, Duration.ofHours(1), 0.2,
                Duration.ofHours(1), () -> ThreadLocalRandom.current().nextDouble());
    }

    /** Same shape as the defaults but with no randomness (jitter source fixed at the midpoint), for tests. */
    public static RetryBackoffPolicy deterministic() {
        return new RetryBackoffPolicy(6, Duration.ofSeconds(30), 4.0, Duration.ofHours(1), 0.2,
                Duration.ofHours(1), () -> 0.5);
    }

    public int maxAttempts() {
        return maxAttempts;
    }

    /** Backoff before the next attempt, after attempt {@code failedAttempt} (1-based) failed. */
    public Duration backoffAfter(int failedAttempt) {
        if (failedAttempt < 1) {
            throw new IllegalArgumentException("failedAttempt is 1-based");
        }
        double seconds = baseDelay.toMillis() / 1000.0 * Math.pow(multiplier, failedAttempt - 1);
        double capped = Math.min(seconds, maxDelay.toMillis() / 1000.0);
        double unit = Math.min(1.0, Math.max(0.0, unitRandom.getAsDouble()));
        double jittered = capped * (1.0 + jitterRatio * (2.0 * unit - 1.0));
        double bounded = Math.min(jittered, maxDelay.toMillis() / 1000.0);
        return Duration.ofMillis(Math.max(0L, Math.round(bounded * 1000.0)));
    }

    public RetryDecision decide(int attemptNumber, DeliveryAttemptResult result) {
        Objects.requireNonNull(result, "result");
        if (result.delivered()) {
            return new RetryDecision(Action.DONE, Duration.ZERO, "delivered");
        }
        DeliveryAttemptResult.ErrorCode code = result.errorCode();
        if (!isRetryable(code)) {
            return new RetryDecision(Action.DEAD_LETTER, Duration.ZERO, "non_retryable:" + code);
        }
        if (attemptNumber >= maxAttempts) {
            return new RetryDecision(Action.DEAD_LETTER, Duration.ZERO, "attempts_exhausted:" + code);
        }
        Duration delay = backoffAfter(attemptNumber);
        Duration retryAfter = result.retryAfter();
        if (!retryAfter.isZero() && !retryAfter.isNegative()) {
            Duration honoured = retryAfter.compareTo(maxRetryAfter) > 0 ? maxRetryAfter : retryAfter;
            if (honoured.compareTo(delay) > 0) {
                delay = honoured;
            }
        }
        return new RetryDecision(Action.RETRY, delay, "retry:" + code);
    }

    private static boolean isRetryable(DeliveryAttemptResult.ErrorCode code) {
        return switch (code) {
            case DNS_FAILURE, CONNECT_FAILED, TLS_FAILURE, TIMEOUT, NETWORK_ERROR, INTERRUPTED,
                 HTTP_REQUEST_TIMEOUT, HTTP_RATE_LIMITED, HTTP_SERVER_ERROR, HTTP_UNEXPECTED_STATUS,
                 MALFORMED_RESPONSE -> true;
            case NONE, INVALID_REQUEST, URL_REJECTED, HTTP_REDIRECT_NOT_FOLLOWED, HTTP_CLIENT_ERROR -> false;
        };
    }

    private static Duration requirePositive(Duration d, String name) {
        Objects.requireNonNull(d, name);
        if (d.isZero() || d.isNegative()) {
            throw new IllegalArgumentException(name + " must be positive");
        }
        return d;
    }
}
