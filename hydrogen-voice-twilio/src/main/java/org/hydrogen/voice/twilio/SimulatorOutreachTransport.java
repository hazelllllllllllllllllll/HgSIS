package org.hydrogen.voice.twilio;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;

/**
 * In-memory {@link OutreachTransport} that records deliveries for development and conformance tests.
 */
public final class SimulatorOutreachTransport implements OutreachTransport {

    private final AtomicLong sequence = new AtomicLong(1);
    private final CopyOnWriteArrayList<OutreachMessage> deliveries = new CopyOnWriteArrayList<>();

    @Override
    public TransportResult send(OutreachMessage message) {
        deliveries.add(message);
        String sid = "SIM_" + sequence.getAndIncrement();
        String status = message.channel() == OutreachChannel.VOICE ? "ringing" : "delivered";
        return TransportResult.success(sid, status);
    }

    public List<OutreachMessage> recordedDeliveries() {
        return List.copyOf(deliveries);
    }

    public void clear() {
        deliveries.clear();
    }
}
