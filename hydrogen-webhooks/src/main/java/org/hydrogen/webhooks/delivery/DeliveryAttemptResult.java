package org.hydrogen.webhooks.delivery;

import java.time.Duration;
import java.util.Objects;

/**
 * Immutable outcome of one delivery attempt. It carries enum codes and numbers only, never an exception message
 * (those embed URLs and hostnames). {@code responseBody} is the untrusted receiver's reply, bounded to
 * {@link HttpWebhookDispatcher#MAX_RESPONSE_BYTES}; it is kept out of {@code toString()}.
 *
 * @param httpStatus   0 when no HTTP response was received
 * @param retryAfter   parsed {@code Retry-After}, or {@link Duration#ZERO} when absent/unparseable, clamped to
 *                     {@link HttpWebhookDispatcher#MAX_RETRY_AFTER}
 * @param urlRejection set only for {@link ErrorCode#URL_REJECTED} and {@link ErrorCode#DNS_FAILURE}
 */
public record DeliveryAttemptResult(
        boolean delivered,
        ErrorCode errorCode,
        int httpStatus,
        Duration retryAfter,
        String responseBody,
        boolean responseTruncated,
        WebhookUrlRejectedException.Reason urlRejection,
        long durationMillis) {

    public enum ErrorCode {
        NONE,
        INVALID_REQUEST,
        URL_REJECTED,
        DNS_FAILURE,
        CONNECT_FAILED,
        TLS_FAILURE,
        TIMEOUT,
        NETWORK_ERROR,
        INTERRUPTED,
        HTTP_REDIRECT_NOT_FOLLOWED,
        HTTP_REQUEST_TIMEOUT,
        HTTP_RATE_LIMITED,
        HTTP_CLIENT_ERROR,
        HTTP_SERVER_ERROR,
        HTTP_UNEXPECTED_STATUS,
        /** The receiver's response did not parse as strict HTTP/1.1 (bad status line, framing or header limits). */
        MALFORMED_RESPONSE
    }

    public DeliveryAttemptResult {
        Objects.requireNonNull(errorCode, "errorCode");
        retryAfter = retryAfter == null ? Duration.ZERO : retryAfter;
        responseBody = responseBody == null ? "" : responseBody;
    }

    static DeliveryAttemptResult failure(ErrorCode code, long durationMillis) {
        return new DeliveryAttemptResult(false, code, 0, Duration.ZERO, "", false, null, durationMillis);
    }

    static DeliveryAttemptResult urlRejected(WebhookUrlRejectedException.Reason reason, long durationMillis) {
        ErrorCode code = reason == WebhookUrlRejectedException.Reason.DNS_FAILURE
                ? ErrorCode.DNS_FAILURE : ErrorCode.URL_REJECTED;
        return new DeliveryAttemptResult(false, code, 0, Duration.ZERO, "", false, reason, durationMillis);
    }

    @Override
    public String toString() {
        return "DeliveryAttemptResult[delivered=" + delivered + ", errorCode=" + errorCode
                + ", httpStatus=" + httpStatus + ", retryAfter=" + retryAfter
                + ", responseBodyBytes=" + responseBody.length() + ", responseTruncated=" + responseTruncated
                + ", urlRejection=" + urlRejection + ", durationMillis=" + durationMillis + "]";
    }
}
