package org.hydrogen.loadtest;

import java.util.Arrays;
import java.util.Collections;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLongArray;
import java.util.concurrent.atomic.LongAdder;

/**
 * Bounded, lock-free collector of exact nanosecond latencies plus status and error counters.
 *
 * <p>Each {@link #record} claims one slot of a preallocated {@link AtomicLongArray} with a single
 * {@code getAndIncrement}; counters are {@link LongAdder}s. Nothing blocks, so thousands of
 * virtual threads can record at once. Samples beyond {@link #capacity()} are not stored but are
 * counted in {@link Snapshot#overflowCount()}, and the SLO verdict fails when that is non-zero, so
 * percentiles are never silently computed from a partial sample.
 *
 * <p>{@link #snapshot} sorts a copy of the stored samples and reports exact nearest-rank
 * percentiles: rank {@code ceil(p/100 * N)}, 1-indexed.
 */
public final class LatencyHistogram {

    /** Why a request counted as an error. Cross-district leaks are counted separately. */
    public enum ErrorCategory {
        HTTP_1XX_3XX,
        HTTP_4XX,
        HTTP_5XX,
        UNEXPECTED_PROBE_STATUS,
        TIMEOUT,
        TRANSPORT
    }

    private static final double NANOS_PER_MS = 1_000_000.0;
    private static final double NANOS_PER_SEC = 1_000_000_000.0;

    private final AtomicLongArray samples;
    private final AtomicInteger nextSlot = new AtomicInteger();
    private final LongAdder overflow = new LongAdder();
    private final LongAdder errors = new LongAdder();
    private final LongAdder leaks = new LongAdder();
    private final EnumMap<ErrorCategory, LongAdder> errorsByCategory = new EnumMap<>(ErrorCategory.class);
    private final ConcurrentHashMap<Integer, LongAdder> statusCounts = new ConcurrentHashMap<>();

    public LatencyHistogram(int capacity) {
        if (capacity < 1) {
            throw new IllegalArgumentException("capacity must be >= 1, got " + capacity);
        }
        this.samples = new AtomicLongArray(capacity);
        for (ErrorCategory category : ErrorCategory.values()) {
            errorsByCategory.put(category, new LongAdder());
        }
    }

    public int capacity() {
        return samples.length();
    }

    /** Records a successful, non-leaking response. */
    public void recordSuccess(long latencyNanos, int httpStatus) {
        record(latencyNanos, httpStatus, null, false);
    }

    /**
     * Records one completed (or failed) request.
     *
     * @param httpStatus HTTP status, or {@code 0} when no response arrived
     * @param error the error category, or {@code null} if the request succeeded
     * @param crossTenantLeak whether the response exposed another district's data
     */
    public void record(long latencyNanos, int httpStatus, ErrorCategory error, boolean crossTenantLeak) {
        int slot = nextSlot.getAndIncrement();
        if (slot >= 0 && slot < samples.length()) {
            samples.set(slot, Math.max(0L, latencyNanos));
        } else {
            nextSlot.set(samples.length()); // keep the counter from ever wrapping negative
            overflow.increment();
        }
        if (httpStatus > 0) {
            statusCounts.computeIfAbsent(httpStatus, k -> new LongAdder()).increment();
        }
        if (error != null) {
            errors.increment();
            errorsByCategory.get(error).increment();
        }
        if (crossTenantLeak) {
            leaks.increment();
        }
    }

    /** Stored + overflowed samples so far. */
    public long count() {
        return Math.min(nextSlot.get(), samples.length()) + overflow.sum();
    }

    /** Snapshot over all samples recorded so far; call once recording has finished for exact results. */
    public Snapshot snapshot(long elapsedWallNanos) {
        int stored = Math.min(nextSlot.get(), samples.length());
        long[] sorted = new long[stored];
        for (int i = 0; i < stored; i++) {
            sorted[i] = samples.get(i);
        }
        Arrays.sort(sorted);

        Map<String, Long> breakdown = new LinkedHashMap<>();
        errorsByCategory.forEach((category, adder) -> {
            long n = adder.sum();
            if (n > 0) {
                breakdown.put(category.name(), n);
            }
        });
        Map<Integer, Long> statuses = new TreeMap<>();
        statusCounts.forEach((status, adder) -> statuses.put(status, adder.sum()));

        long overflowCount = overflow.sum();
        long total = stored + overflowCount;
        long elapsed = Math.max(0L, elapsedWallNanos);
        if (stored == 0) {
            return new Snapshot(total, errors.sum(), leaks.sum(), overflowCount, elapsed,
                    0L, 0L, 0L, 0L, 0L, 0.0, 0.0, breakdown, statuses);
        }
        double sum = 0.0;
        for (long sample : sorted) {
            sum += sample;
        }
        double rps = elapsed > 0L ? total / (elapsed / NANOS_PER_SEC) : 0.0;
        return new Snapshot(
                total,
                errors.sum(),
                leaks.sum(),
                overflowCount,
                elapsed,
                sorted[0],
                nearestRank(sorted, 50),
                nearestRank(sorted, 95),
                nearestRank(sorted, 99),
                sorted[stored - 1],
                sum / stored,
                rps,
                breakdown,
                statuses);
    }

    /** Exact nearest-rank percentile of an ascending array; {@code 0} when empty. */
    public static long nearestRank(long[] sortedAscending, int percentile) {
        int n = sortedAscending.length;
        if (n == 0) {
            return 0L;
        }
        if (percentile <= 0) {
            return sortedAscending[0];
        }
        if (percentile >= 100) {
            return sortedAscending[n - 1];
        }
        int rank = (int) ((percentile * (long) n + 99L) / 100L);
        return sortedAscending[Math.clamp(rank - 1, 0, n - 1)];
    }

    /** Immutable result of {@link #snapshot}. */
    public record Snapshot(
            long totalRequests,
            long errorCount,
            long crossTenantLeakCount,
            long overflowCount,
            long elapsedWallNanos,
            long minNanos,
            long p50Nanos,
            long p95Nanos,
            long p99Nanos,
            long maxNanos,
            double meanNanos,
            double throughputRps,
            Map<String, Long> errorBreakdown,
            Map<Integer, Long> statusCounts) {

        public Snapshot {
            errorBreakdown = Collections.unmodifiableMap(new LinkedHashMap<>(errorBreakdown));
            statusCounts = Collections.unmodifiableMap(new TreeMap<>(statusCounts));
        }

        public static Snapshot empty() {
            return new Snapshot(0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0.0, 0.0, Map.of(), Map.of());
        }

        public double minMs() {
            return minNanos / NANOS_PER_MS;
        }

        public double p50Ms() {
            return p50Nanos / NANOS_PER_MS;
        }

        public double p95Ms() {
            return p95Nanos / NANOS_PER_MS;
        }

        public double p99Ms() {
            return p99Nanos / NANOS_PER_MS;
        }

        public double maxMs() {
            return maxNanos / NANOS_PER_MS;
        }

        public double meanMs() {
            return meanNanos / NANOS_PER_MS;
        }

        public double errorRate() {
            return totalRequests == 0L ? 0.0 : (double) errorCount / totalRequests;
        }
    }
}
