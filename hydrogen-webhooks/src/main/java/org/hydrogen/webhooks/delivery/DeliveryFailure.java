package org.hydrogen.webhooks.delivery;

/**
 * Internal signal that one delivery attempt failed. It carries only an {@link DeliveryAttemptResult.ErrorCode}:
 * no message, cause or stack trace, so no URL, hostname or address can leak through it.
 */
final class DeliveryFailure extends Exception {

    private static final long serialVersionUID = 1L;

    private final DeliveryAttemptResult.ErrorCode code;

    DeliveryFailure(DeliveryAttemptResult.ErrorCode code) {
        super(code.name(), null, false, false);
        this.code = code;
    }

    DeliveryAttemptResult.ErrorCode code() {
        return code;
    }
}
