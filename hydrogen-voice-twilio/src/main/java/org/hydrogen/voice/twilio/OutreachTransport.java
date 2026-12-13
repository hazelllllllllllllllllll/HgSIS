package org.hydrogen.voice.twilio;

public interface OutreachTransport {

    TransportResult send(OutreachMessage message);
}
