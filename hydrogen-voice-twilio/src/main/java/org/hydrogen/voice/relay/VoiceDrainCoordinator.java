package org.hydrogen.voice.relay;

import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Tracks active ConversationRelay call sessions and load-balancer drain state on {@code roles=voice} nodes.
 */
public final class VoiceDrainCoordinator {

    private final AtomicInteger activeCalls = new AtomicInteger(0);
    private final AtomicBoolean draining = new AtomicBoolean(false);
    private final Object drainMonitor = new Object();

    public void beginDrain() {
        draining.set(true);
        synchronized (drainMonitor) {
            drainMonitor.notifyAll();
        }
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
            releaseCall();
            return false;
        }
        return true;
    }

    public void releaseCall() {
        int remaining = activeCalls.updateAndGet(current -> current > 0 ? current - 1 : 0);
        if (remaining == 0) {
            synchronized (drainMonitor) {
                drainMonitor.notifyAll();
            }
        }
    }

    /**
     * Waits up to {@code timeout} for all active calls to finish after draining begins.
     *
     * @return {@code true} if active calls reached zero before the timeout elapsed.
     */
    public boolean awaitDrained(Duration timeout) throws InterruptedException {
        Objects.requireNonNull(timeout, "timeout is required");
        long deadlineNanos = System.nanoTime() + Math.max(0L, timeout.toNanos());
        synchronized (drainMonitor) {
            while (activeCalls.get() > 0) {
                long remainingNanos = deadlineNanos - System.nanoTime();
                if (remainingNanos <= 0L) {
                    return false;
                }
                long millis = remainingNanos / 1_000_000L;
                int nanos = (int) (remainingNanos % 1_000_000L);
                drainMonitor.wait(millis, nanos);
            }
            return true;
        }
    }
}
