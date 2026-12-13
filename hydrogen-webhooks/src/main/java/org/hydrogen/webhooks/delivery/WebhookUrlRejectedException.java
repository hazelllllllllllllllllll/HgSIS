package org.hydrogen.webhooks.delivery;

/**
 * A webhook URL failed egress validation. The message is only the {@link Reason} code: it never echoes the URL,
 * which may carry credentials or tokens.
 */
public final class WebhookUrlRejectedException extends Exception {

    private static final long serialVersionUID = 1L;

    public enum Reason {
        MALFORMED_URL,
        SCHEME_NOT_HTTPS,
        USERINFO_PRESENT,
        FRAGMENT_PRESENT,
        INVALID_HOST,
        NON_CANONICAL_IP_LITERAL,
        PORT_NOT_ALLOWED,
        DNS_FAILURE,
        BLOCKED_ADDRESS
    }

    private final Reason reason;

    public WebhookUrlRejectedException(Reason reason) {
        super(reason.name(), null, false, false);
        this.reason = reason;
    }

    public Reason reason() {
        return reason;
    }
}
