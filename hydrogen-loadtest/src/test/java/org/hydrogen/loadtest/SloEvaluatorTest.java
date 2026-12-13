package org.hydrogen.loadtest;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.EnumMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

class SloEvaluatorTest {

    private static final long MS = 1_000_000L;
    private static final LoadTestConfig CONFIG = LoadTestConfig.builder().build();

    private static LatencyHistogram.Snapshot uniform(int n, long eachNanos, int errors) {
        LatencyHistogram h = new LatencyHistogram(n);
        for (int i = 0; i < n; i++) {
            if (i < errors) {
                h.record(eachNanos, 500, LatencyHistogram.ErrorCategory.HTTP_5XX, false);
            } else {
                h.recordSuccess(eachNanos, 200);
            }
        }
        return h.snapshot(1_000 * MS);
    }

    private static Map<EndpointKind, LatencyHistogram.Snapshot> allFast() {
        Map<EndpointKind, LatencyHistogram.Snapshot> m = new EnumMap<>(EndpointKind.class);
        for (EndpointKind k : EndpointKind.values()) {
            m.put(k, uniform(100, 10 * MS, 0));
        }
        return m;
    }

    private static LoadRunResult.RunCompletion complete(int n) {
        return new LoadRunResult.RunCompletion(0, 0, n, n, 0, false, false);
    }

    @Test
    void fastCleanCompleteRunPasses() {
        SloVerdict v = SloEvaluator.evaluate(CONFIG, complete(500), uniform(500, 10 * MS, 0), allFast());
        assertThat(v.passed()).isTrue();
        assertThat(v.violations()).isEmpty();
        assertThat(v.endpointResults()).allMatch(r -> "PASS".equals(r.statusLabel()));
    }

    @Test
    void p95OverBudgetFails() {
        Map<EndpointKind, LatencyHistogram.Snapshot> m = allFast();
        m.put(EndpointKind.ATTENDANCE_SUBMIT, uniform(100, 120 * MS, 0)); // budget 100 ms
        SloVerdict v = SloEvaluator.evaluate(CONFIG, complete(500), uniform(500, 10 * MS, 0), m);
        assertThat(v.passed()).isFalse();
        assertThat(v.violations()).anyMatch(s -> s.contains("attendance_submit: p95"));
    }

    @Test
    void p99OnlyBreachFailsEvenWhenP95IsWithinBudget() {
        // 97 fast samples + 3 slow: p95 stays at 10 ms, p99 jumps to 400 ms (> 300 ms smart_home p99 budget)
        LatencyHistogram h = new LatencyHistogram(100);
        for (int i = 0; i < 97; i++) {
            h.recordSuccess(10 * MS, 200);
        }
        for (int i = 0; i < 3; i++) {
            h.recordSuccess(400 * MS, 200);
        }
        Map<EndpointKind, LatencyHistogram.Snapshot> m = allFast();
        m.put(EndpointKind.SMART_HOME, h.snapshot(MS));

        SloVerdict v = SloEvaluator.evaluate(CONFIG, complete(500), uniform(500, 10 * MS, 0), m);

        assertThat(v.passed()).isFalse();
        assertThat(v.violations()).anyMatch(s -> s.contains("smart_home: p99"))
                .noneMatch(s -> s.contains("smart_home: p95"));
    }

    @Test
    void anyErrorFailsWithTheDefaultZeroBudgetButFitsALooserOne() {
        Map<EndpointKind, LatencyHistogram.Snapshot> m = allFast();
        m.put(EndpointKind.STUDENT_RECORD, uniform(100, 10 * MS, 1));
        LatencyHistogram.Snapshot overall = uniform(500, 10 * MS, 1);
        assertThat(SloEvaluator.evaluate(CONFIG, complete(500), overall, m).violations())
                .anyMatch(s -> s.contains("Error rate")).anyMatch(s -> s.contains("HTTP_5XX"));

        LoadTestConfig loose = LoadTestConfig.builder().maxErrorRate(0.05).build();
        assertThat(SloEvaluator.evaluate(loose, complete(500), overall, m).passed()).isTrue();
    }

    @Test
    void anyLeakIncludingWarmUpFailsAndIsFlagged() {
        LatencyHistogram h = new LatencyHistogram(10);
        h.record(MS, 200, null, true);
        SloVerdict measured = SloEvaluator.evaluate(CONFIG, complete(1), h.snapshot(MS), allFast());
        assertThat(measured.passed()).isFalse();
        assertThat(measured.leakDetected()).isTrue();

        SloVerdict warm = SloEvaluator.evaluate(CONFIG,
                new LoadRunResult.RunCompletion(5, 5, 500, 0, 1, true, false),
                LatencyHistogram.Snapshot.empty(), Map.of());
        assertThat(warm.passed()).isFalse();
        assertThat(warm.leakDetected()).isTrue();
        assertThat(warm.violations()).anyMatch(s -> s.contains("warm-up"));
    }

    @Test
    void incompleteRunsAndHistogramOverflowFail() {
        SloVerdict partial = SloEvaluator.evaluate(CONFIG,
                new LoadRunResult.RunCompletion(0, 0, 600, 500, 0, false, true),
                uniform(500, 10 * MS, 0), allFast());
        assertThat(partial.passed()).isFalse();
        assertThat(partial.violations()).anyMatch(s -> s.contains("Only 500 of 600") && s.contains("duration limit"));

        LatencyHistogram tiny = new LatencyHistogram(1);
        tiny.recordSuccess(MS, 200);
        tiny.recordSuccess(MS, 200);
        SloVerdict overflow = SloEvaluator.evaluate(CONFIG, complete(2), tiny.snapshot(MS), allFast());
        assertThat(overflow.violations()).anyMatch(s -> s.contains("overflowed"));

        SloVerdict none = SloEvaluator.evaluate(CONFIG, complete(0), LatencyHistogram.Snapshot.empty(), Map.of());
        assertThat(none.passed()).isFalse();
    }
}
