package org.hydrogen.loadtest;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.within;

import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.Test;

class LatencyHistogramTest {

    private static final long MS = 1_000_000L;

    @Test
    void exactNearestRankPercentilesOverAShuffled1To100MsDistribution() {
        LatencyHistogram h = new LatencyHistogram(100);
        for (int i = 0; i < 100; i++) {
            h.recordSuccess((((i * 37L) % 100) + 1) * MS, 200); // a permutation of 1..100 ms
        }

        LatencyHistogram.Snapshot s = h.snapshot(2_000 * MS);

        assertThat(s.totalRequests()).isEqualTo(100);
        assertThat(s.minNanos()).isEqualTo(1 * MS);
        assertThat(s.p50Nanos()).isEqualTo(50 * MS);
        assertThat(s.p95Nanos()).isEqualTo(95 * MS);
        assertThat(s.p99Nanos()).isEqualTo(99 * MS);
        assertThat(s.maxNanos()).isEqualTo(100 * MS);
        assertThat(s.meanMs()).isCloseTo(50.5, within(1e-9));
        assertThat(s.throughputRps()).isCloseTo(50.0, within(1e-9));
        assertThat(s.errorRate()).isZero();
        assertThat(s.statusCounts()).containsExactlyEntriesOf(Map.of(200, 100L));
        assertThat(s.overflowCount()).isZero();
    }

    @Test
    void nearestRankOnTwentySingleAndEmptySamples() {
        LatencyHistogram twenty = new LatencyHistogram(20);
        for (int i = 20; i >= 1; i--) {
            twenty.recordSuccess(i * 10 * MS, 200);
        }
        LatencyHistogram.Snapshot s = twenty.snapshot(MS);
        // N=20: p50 -> rank 10 (100 ms), p95 -> rank 19 (190 ms), p99 -> rank 20 (200 ms)
        assertThat(s.p50Nanos()).isEqualTo(100 * MS);
        assertThat(s.p95Nanos()).isEqualTo(190 * MS);
        assertThat(s.p99Nanos()).isEqualTo(200 * MS);

        LatencyHistogram one = new LatencyHistogram(1);
        one.recordSuccess(42_500_000L, 200);
        LatencyHistogram.Snapshot single = one.snapshot(MS);
        assertThat(single.minNanos()).isEqualTo(42_500_000L);
        assertThat(single.p50Nanos()).isEqualTo(42_500_000L);
        assertThat(single.p99Nanos()).isEqualTo(42_500_000L);
        assertThat(single.maxNanos()).isEqualTo(42_500_000L);

        LatencyHistogram.Snapshot empty = new LatencyHistogram(4).snapshot(MS);
        assertThat(empty.totalRequests()).isZero();
        assertThat(empty.p99Nanos()).isZero();
        assertThat(empty.errorRate()).isZero();
    }

    @Test
    void concurrentVirtualThreadRecordingLosesNothing() throws Exception {
        int threads = 64;
        int perThread = 1_000;
        LatencyHistogram h = new LatencyHistogram(threads * perThread);
        CountDownLatch start = new CountDownLatch(1);
        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int t = 0; t < threads; t++) {
                executor.execute(() -> {
                    try {
                        start.await();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                    for (int i = 1; i <= perThread; i++) {
                        if (i % 100 == 0) {
                            h.record(i * 1_000L, 503, LatencyHistogram.ErrorCategory.HTTP_5XX, false);
                        } else if (i == 1) {
                            h.record(i * 1_000L, 200, null, true);
                        } else {
                            h.recordSuccess(i * 1_000L, 200);
                        }
                    }
                });
            }
            start.countDown();
        }

        LatencyHistogram.Snapshot s = h.snapshot(1_000 * MS);
        assertThat(s.totalRequests()).isEqualTo(64_000);
        assertThat(s.overflowCount()).isZero();
        // every thread recorded 1..1000 µs once; the leak (1) and the errors (multiples of 100) go to
        // the error histogram, so the exact percentiles are those of the 989 other values
        assertThat(s.minNanos()).isEqualTo(2_000L);
        assertThat(s.maxNanos()).isEqualTo(999_000L);
        assertThat(s.p50Nanos()).isEqualTo(501_000L);
        assertThat(s.p95Nanos()).isEqualTo(950_000L);
        assertThat(s.p99Nanos()).isEqualTo(990_000L);
        assertThat(s.meanNanos()).isCloseTo(500_504.55005055613, within(1e-3));
        assertThat(s.errorLatency().count()).isEqualTo(64L * 11);
        assertThat(s.errorLatency().maxNanos()).isEqualTo(1_000_000L);
        assertThat(s.errorCount()).isEqualTo(64L * 10);
        assertThat(s.errorBreakdown()).containsExactlyEntriesOf(Map.of("HTTP_5XX", 640L));
        assertThat(s.crossTenantLeakCount()).isEqualTo(64);
        assertThat(s.statusCounts()).containsEntry(503, 640L).containsEntry(200, 63_360L);
    }

    @Test
    void samplesBeyondCapacityAreCountedAsOverflowNotDropped() {
        LatencyHistogram h = new LatencyHistogram(3);
        for (int i = 1; i <= 5; i++) {
            h.record(i * MS, 0, LatencyHistogram.ErrorCategory.TIMEOUT, false);
        }
        LatencyHistogram.Snapshot s = h.snapshot(MS);
        assertThat(s.overflowCount()).isEqualTo(2);
        assertThat(s.totalRequests()).isEqualTo(5);
        assertThat(s.maxNanos()).isEqualTo(3 * MS); // timeouts stay in the percentiles
        assertThat(s.errorLatency().maxNanos()).isEqualTo(3 * MS);
        assertThat(s.errorBreakdown()).containsEntry("TIMEOUT", 5L);
        assertThat(s.statusCounts()).isEmpty();
        assertThat(h.count()).isEqualTo(5);
        assertThatThrownBy(() -> new LatencyHistogram(0)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void failedAndLeakingRequestsGoToTheirOwnLatencyHistogram() {
        LatencyHistogram h = new LatencyHistogram(10);
        h.recordSuccess(50 * MS, 200);
        h.recordSuccess(60 * MS, 200);
        h.record(MS, 0, LatencyHistogram.ErrorCategory.TRANSPORT, false);
        h.record(2 * MS, 503, LatencyHistogram.ErrorCategory.HTTP_5XX, false);
        h.record(3 * MS, 200, null, true);
        LatencyHistogram.Snapshot s = h.snapshot(MS);
        assertThat(s.totalRequests()).isEqualTo(5);
        assertThat(s.minNanos()).isEqualTo(50 * MS);
        assertThat(s.maxNanos()).isEqualTo(60 * MS);
        assertThat(s.p50Nanos()).isEqualTo(50 * MS);
        assertThat(s.errorLatency().count()).isEqualTo(3);
        assertThat(s.errorLatency().p50Nanos()).isEqualTo(2 * MS);
        assertThat(s.errorLatency().maxNanos()).isEqualTo(3 * MS);
        assertThat(s.errorCount()).isEqualTo(2);
        assertThat(s.crossTenantLeakCount()).isEqualTo(1);
    }
}
