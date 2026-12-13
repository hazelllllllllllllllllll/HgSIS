package org.hydrogen.web.security;

import java.time.Clock;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Sliding-window limits on sign-in attempts, per key (a client address, or an address plus an account), kept in
 * this node's memory.
 *
 * <p>This is the fast first line on every sign-in post: password, email code and second-factor checks. The limit
 * that must hold across all nodes, on how many email codes are sent, is enforced in the database by
 * {@link org.hydrogen.domain.auth.EmailOtpService}; an email code also stops after five wrong guesses, and a TOTP
 * code can be used once. Keys idle for an hour are forgotten, so memory stays bounded by recent traffic.
 */
public final class SignInRateLimiter {

    /** One limit: at most {@code max} attempts in any {@code window}. */
    public record Limit(int max, Duration window) {

        public Limit {
            if (max < 1 || window == null || window.isNegative() || window.isZero()) {
                throw new IllegalArgumentException("A rate limit needs max >= 1 and a positive window");
            }
        }
    }

    private static final int SWEEP_EVERY = 1024;

    private final Clock clock;
    private final Map<String, Deque<Long>> attempts = new ConcurrentHashMap<>();
    private final java.util.concurrent.atomic.AtomicInteger calls = new java.util.concurrent.atomic.AtomicInteger();

    public SignInRateLimiter(Clock clock) {
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    /** Counts an attempt and says whether it is within the limit. A refused attempt is not counted. */
    public boolean tryAcquire(String bucket, String key, Limit limit) {
        long now = clock.millis();
        long since = now - limit.window().toMillis();
        String id = bucket + "|" + (key == null ? "?" : key);
        boolean[] allowed = {false};
        attempts.compute(id, (k, times) -> {
            Deque<Long> deque = times == null ? new ArrayDeque<>() : times;
            while (!deque.isEmpty() && deque.peekFirst() <= since) {
                deque.pollFirst();
            }
            if (deque.size() < limit.max()) {
                deque.addLast(now);
                allowed[0] = true;
            }
            return deque;
        });
        if (calls.incrementAndGet() % SWEEP_EVERY == 0) {
            long oldest = now - Duration.ofHours(1).toMillis();
            // Each deque is only touched inside compute, so a stale key is dropped the same way.
            attempts.keySet().forEach(k -> attempts.computeIfPresent(k,
                    (key2, d) -> d.isEmpty() || d.peekLast() <= oldest ? null : d));
        }
        return allowed[0];
    }
}
