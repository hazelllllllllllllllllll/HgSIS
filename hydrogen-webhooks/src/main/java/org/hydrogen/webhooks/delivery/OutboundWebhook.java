package org.hydrogen.webhooks.delivery;

import java.util.Objects;
import java.util.regex.Pattern;

/**
 * One delivery to send. {@code body} is serialised JSON; it is signed and sent as the same UTF-8 bytes.
 * {@code toString()} omits the URL (it may carry tokens), the secret and the body.
 */
public record OutboundWebhook(String url, SigningSecret secret, String eventName, String deliveryId, String body) {

    private static final Pattern HEADER_SAFE = Pattern.compile("[A-Za-z0-9._:\\-]{1,128}");

    public OutboundWebhook {
        Objects.requireNonNull(url, "url");
        Objects.requireNonNull(secret, "secret");
        Objects.requireNonNull(eventName, "eventName");
        Objects.requireNonNull(deliveryId, "deliveryId");
        Objects.requireNonNull(body, "body");
    }

    boolean hasSafeHeaderValues() {
        return HEADER_SAFE.matcher(eventName).matches() && HEADER_SAFE.matcher(deliveryId).matches();
    }

    @Override
    public String toString() {
        return "OutboundWebhook[eventName=" + eventName + ", deliveryId=" + deliveryId + "]";
    }
}
