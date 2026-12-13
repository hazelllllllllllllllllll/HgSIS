package org.hydrogen.voice.relay;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Tracks active ConversationRelay call sessions and load-balancer drain state on {@code roles=voice} nodes.
 */
public final class VoiceDrainCoordinator {

    private final AtomicInteger activeCalls = new AtomicInteger(0);
    private final AtomicBoolean draining = new AtomicBoolean(false);

    public void beginDrain() {
        draining.set(true);
    }

    public boolean isDraining() {
        return draining.get();
    }

    public int activeCalls() {
        return activeCalls.get();
    }

    /**
     * Atomically reserves a call slot if the node is not draining.
     *
     * @return {@code true} if the call was admitted, {@code false} if draining has begun.
     */
    public boolean tryAcquireCall() {
        if (draining.get()) {
            return false;
        }
        activeCalls.incrementAndGet();
        if (draining.get()) {
            activeCalls.decrementAndGet();
            return false;
        }
        return true;
    }

    public void releaseCall() {
        activeCalls.updateAndGet(current -> current > 0 ? current - 1 : 0);
    }
}
