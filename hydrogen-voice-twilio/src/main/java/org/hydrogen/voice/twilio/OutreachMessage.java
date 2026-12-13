package org.hydrogen.voice.twilio;

import java.util.Objects;

public record OutreachMessage(
        String districtSlug,
        OutreachChannel channel,
        Priority priority,
        String destination,
        String body) {

    public OutreachMessage {
        if (districtSlug == null || districtSlug.isBlank()) {
            throw new IllegalArgumentException("districtSlug is required");
        }
        Objects.requireNonNull(channel, "channel is required");
        Objects.requireNonNull(priority, "priority is required");
        body = body == null ? "" : body;
    }

    public OutreachMessage withDestination(String normalizedDestination) {
        return new OutreachMessage(districtSlug, channel, priority, normalizedDestination, body);
    }
}
