package org.hydrogen.domain.outreach;

import java.util.Objects;

/**
 * Normalized outbound delivery request passed to pluggable email, SMS, or voice providers.
 */
public record OutreachSendRequest(
        long deliveryId,
        long broadcastId,
        OutreachChannel channel,
        String destination,
        String subject,
        String body,
        boolean emergency) {

    public OutreachSendRequest {
        Objects.requireNonNull(channel, "channel");
        Objects.requireNonNull(destination, "destination");
        Objects.requireNonNull(body, "body");
    }
}
