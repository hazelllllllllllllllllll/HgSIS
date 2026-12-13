package org.hydrogen.ai.bedrock.budget;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Thread-safe per-user sliding-window rate limiter for AI invocations.
 */
public final class UserRateLimiter {

    private final int maxRequestsPerWindow;
    private final Duration window;
    private final Clock clock;
    private final ConcurrentHashMap<String, Deque<Instant>> windows = new ConcurrentHashMap<>();

    public UserRateLimiter() {
        this(30, Duration.ofMinutes(1), Clock.systemUTC());
    }

    public UserRateLimiter(int maxRequestsPerWindow, Duration window, Clock clock) {
        if (maxRequestsPerWindow <= 0) {
            throw new IllegalArgumentException("maxRequestsPerWindow must be > 0");
        }
        this.maxRequestsPerWindow = maxRequestsPerWindow;
        this.window = Objects.requireNonNull(window, "window");
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    public void acquire(String userId) {
        String key = userId == null || userId.isBlank() ? "anonymous" : userId.trim();
        Instant now = clock.instant();
        Instant cutoff = now.minus(window);
        Deque<Instant> timestamps = windows.computeIfAbsent(key, k -> new ArrayDeque<>());

        synchronized (timestamps) {
            while (!timestamps.isEmpty() && !timestamps.peekFirst().isAfter(cutoff)) {
                timestamps.removeFirst();
            }
            if (timestamps.size() >= maxRequestsPerWindow) {
                throw new RateLimitExceededException(
                        "User '" + key + "' exceeded AI rate limit (" + maxRequestsPerWindow
                                + " requests per " + window.toSeconds() + "s).");
            }
            timestamps.addLast(now);
        }
    }
}
