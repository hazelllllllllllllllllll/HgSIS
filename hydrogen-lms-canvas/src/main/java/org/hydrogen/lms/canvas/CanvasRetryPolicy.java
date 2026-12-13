package org.hydrogen.lms.canvas;

import java.time.Duration;
import java.util.Objects;

/**
 * Bounded retry and timeout policy for Canvas LMS HTTP grade passback requests.
 */
public record CanvasRetryPolicy(
        int maxRetries,
        Duration initialBackoff,
        Duration maxRetryDelay,
        Duration requestTimeout) {

    public static final int MAX_ALLOWED_RETRIES = 10;

    public static final CanvasRetryPolicy DEFAULT = new CanvasRetryPolicy(
            3,
            Duration.ofMillis(250),
            Duration.ofSeconds(5),
            Duration.ofSeconds(15));

    public CanvasRetryPolicy {
        if (maxRetries < 0 || maxRetries > MAX_ALLOWED_RETRIES) {
            throw new IllegalArgumentException("maxRetries must be between 0 and " + MAX_ALLOWED_RETRIES);
        }
        Objects.requireNonNull(initialBackoff, "initialBackoff");
        Objects.requireNonNull(maxRetryDelay, "maxRetryDelay");
        Objects.requireNonNull(requestTimeout, "requestTimeout");
        if (initialBackoff.isNegative() || initialBackoff.isZero()) {
            throw new IllegalArgumentException("initialBackoff must be positive");
        }
        if (maxRetryDelay.isNegative() || maxRetryDelay.isZero()) {
            throw new IllegalArgumentException("maxRetryDelay must be positive");
        }
        if (requestTimeout.isNegative() || requestTimeout.isZero()) {
            throw new IllegalArgumentException("requestTimeout must be positive");
        }
    }
}
