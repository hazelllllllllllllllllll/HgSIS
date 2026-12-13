package org.hydrogen.spi;

import java.util.Objects;
import java.util.Set;

/** Delivers family outreach over SMS / voice / email, shipped as its own {@code hydrogen-voice-*} JAR. */
public interface OutreachProvider extends SpiComponent {

    String providerId();

    Set<Channel> channels();

    /**
     * Sends one message. The host has already applied opt-out suppression (a {@code STOP} suppresses every SMS,
     * including emergency texts), so a provider must send exactly what it is given.
     */
    OutreachReceipt send(OutreachMessage message);

    enum Channel { SMS, VOICE, EMAIL }

    enum DeliveryStatus { QUEUED, SENT, FAILED }

    record OutreachMessage(Channel channel, String recipientRef, String body, boolean emergency) {
        public OutreachMessage {
            Objects.requireNonNull(channel, "channel");
            Objects.requireNonNull(recipientRef, "recipientRef");
            Objects.requireNonNull(body, "body");
        }
    }

    record OutreachReceipt(String providerMessageId, DeliveryStatus status) {
        public OutreachReceipt {
            Objects.requireNonNull(status, "status");
        }
    }
}
