package org.hydrogen.web.lottery;

import java.time.Clock;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import org.hydrogen.core.role.ConditionalOnHydrogenRole;
import org.hydrogen.core.role.HydrogenRole;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * Sliding-window per-IP rate limiter protecting the unauthenticated anonymized lottery waitlist status
 * lookup endpoint ({@code POST /lottery/status}).
 *
 * <p>Defaults to 20 lookups per 60-second sliding interval per client IP, returning HTTP {@code 429 Too Many Requests}
 * with {@code Retry-After: 60} when exceeded. Idle keys are pruned periodically so memory stays bounded.
 */
@Component
@ConditionalOnHydrogenRole(HydrogenRole.WEB)
public class LotteryPublicRateLimiter {

    public static final int DEFAULT_MAX_REQUESTS = 20;
    public static final Duration DEFAULT_WINDOW = Duration.ofMinutes(1);
    private static final int SWEEP_EVERY = 512;

    private final Clock clock;
    private final int maxRequests;
    private final long windowMillis;
    private final Map<String, Deque<Long>> attempts = new ConcurrentHashMap<>();
    private final AtomicInteger calls = new AtomicInteger();

    public LotteryPublicRateLimiter() {
        this(Clock.systemUTC(), DEFAULT_MAX_REQUESTS, DEFAULT_WINDOW);
    }

    @Autowired
    public LotteryPublicRateLimiter(ObjectProvider<Clock> clockProvider) {
        this(
                clockProvider != null ? clockProvider.getIfAvailable(Clock::systemUTC) : Clock.systemUTC(),
                DEFAULT_MAX_REQUESTS,
                DEFAULT_WINDOW);
    }

    public LotteryPublicRateLimiter(Clock clock, int maxRequests, Duration window) {
        this.clock = Objects.requireNonNull(clock, "clock");
        if (maxRequests < 1 || window == null || window.isNegative() || window.isZero()) {
            throw new IllegalArgumentException("Rate limit requires positive maxRequests and window.");
        }
        this.maxRequests = maxRequests;
        this.windowMillis = window.toMillis();
    }

    /**
     * Records a lookup attempt for {@code clientIp} when under the limit. Refused attempts are not recorded.
     *
     * @return {@code true} if the request is allowed; {@code false} when the per-IP limit is exceeded.
     */
    public boolean tryAcquire(String clientIp) {
        long now = clock.millis();
        long cutoff = now - windowMillis;
        String key = (clientIp == null || clientIp.isBlank()) ? "unknown" : clientIp.trim();
        boolean[] allowed = {false};
        attempts.compute(key, (k, existing) -> {
            Deque<Long> deque = existing == null ? new ArrayDeque<>() : existing;
            while (!deque.isEmpty() && deque.peekFirst() <= cutoff) {
                deque.pollFirst();
            }
            if (deque.size() < maxRequests) {
                deque.addLast(now);
                allowed[0] = true;
            }
            return deque;
        });
        if (calls.incrementAndGet() % SWEEP_EVERY == 0) {
            long staleCutoff = now - Math.max(windowMillis, Duration.ofHours(1).toMillis());
            attempts.keySet().forEach(k -> attempts.computeIfPresent(
                    k, (ignored, d) -> d.isEmpty() || d.peekLast() <= staleCutoff ? null : d));
        }
        return allowed[0];
    }

    /** Retry-After header value in whole seconds (60s for the default 1-minute sliding period). */
    public long retryAfterSeconds() {
        return Math.max(1L, (windowMillis + 999L) / 1000L);
    }

    public int maxRequests() {
        return maxRequests;
    }

    /** Clears all tracked IP buckets (intended for deterministic test isolation). */
    public void clear() {
        attempts.clear();
        calls.set(0);
    }
}
