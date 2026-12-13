package org.hydrogen.domain.outreach;

/**
 * Outcome returned by a pluggable email, SMS, or voice provider.
 */
public record OutreachSendResult(
        boolean sent,
        String providerMessageId,
        String errorCode,
        boolean retryable) {

    public static OutreachSendResult success(String providerMessageId) {
        return new OutreachSendResult(true, providerMessageId, null, false);
    }

    public static OutreachSendResult retryableFailure(String errorCode) {
        return new OutreachSendResult(false, null, sanitizeCode(errorCode, "transport_error"), true);
    }

    public static OutreachSendResult permanentFailure(String errorCode) {
        return new OutreachSendResult(false, null, sanitizeCode(errorCode, "delivery_failed"), false);
    }

    private static String sanitizeCode(String code, String fallback) {
        if (code == null || code.isBlank()) {
            return fallback;
        }
        String trimmed = code.trim();
        return trimmed.length() <= 64 ? trimmed : trimmed.substring(0, 64);
    }
}
