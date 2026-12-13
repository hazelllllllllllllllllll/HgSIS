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

    private static Map<EndpointKind, LatencyHistogram.Snapshot> all(LatencyHistogram.Snapshot each) {
        Map<EndpointKind, LatencyHistogram.Snapshot> m = new EnumMap<>(EndpointKind.class);
        for (EndpointKind k : EndpointKind.values()) {
            m.put(k, each);
        }
        return m;
    }

    @Test
    void anAllErrorRunFailsWhateverTheBudget() {
        LoadTestConfig loose = LoadTestConfig.builder().maxErrorRate(0.99).build();
        LatencyHistogram.Snapshot allErrors = uniform(100, MS, 100);
        SloVerdict v = SloEvaluator.evaluate(loose, complete(100), allErrors, all(allErrors));
        assertThat(v.passed()).isFalse();
        assertThat(v.violations()).anyMatch(s -> s.startsWith("Every measured request failed"));
        assertThat(v.violations()).anyMatch(s -> s.startsWith("smart_home: every request failed"));
        assertThat(v.endpointResults()).allMatch(r -> !r.passed());

        // one endpoint failing every request fails even when the overall rate fits the budget
        Map<EndpointKind, LatencyHistogram.Snapshot> m = allFast();
        m.put(EndpointKind.SMART_HOME, uniform(3, MS, 3));
        LoadTestConfig half = LoadTestConfig.builder().maxErrorRate(0.5).build();
        SloVerdict one = SloEvaluator.evaluate(half, complete(500), uniform(500, MS, 3), m);
        assertThat(one.passed()).isFalse();
        assertThat(one.violations()).anyMatch(s -> s.startsWith("smart_home: every request failed"));
    }

    @Test
    void errorBudgetComparesExactlyAtTheBoundary() {
        LoadTestConfig fivePercent = LoadTestConfig.builder().maxErrorRate(0.05).build();
        Map<EndpointKind, LatencyHistogram.Snapshot> atBudget = all(uniform(100, MS, 5));
        assertThat(SloEvaluator.evaluate(fivePercent, complete(100), uniform(100, MS, 5), atBudget).passed()).isTrue();
        Map<EndpointKind, LatencyHistogram.Snapshot> over = all(uniform(100, MS, 6));
        assertThat(SloEvaluator.evaluate(fivePercent, complete(100), uniform(100, MS, 6), over).passed()).isFalse();
        // 0.07 * 100 is 7.000000000000001 in binary floating point; 7 errors must still fit
        LoadTestConfig seven = LoadTestConfig.builder().maxErrorRate(0.07).build();
        assertThat(SloEvaluator.evaluate(seven, complete(100), uniform(100, MS, 7), all(uniform(100, MS, 7))).passed())
                .isTrue();
    }

    @Test
    void failedRequestsDoNotCountTowardsTheLatencyBudgets() {
        // a fast connection refusal on 10% of requests must not pull p95 down below a slow success
        LatencyHistogram h = new LatencyHistogram(100);
        for (int i = 0; i < 90; i++) {
            h.recordSuccess(400 * MS, 200);
        }
        for (int i = 0; i < 10; i++) {
            h.record(MS / 10, 0, LatencyHistogram.ErrorCategory.TRANSPORT, false);
        }
        LatencyHistogram.Snapshot s = h.snapshot(MS);
        assertThat(s.p50Ms()).isEqualTo(400.0);
        assertThat(s.minMs()).isEqualTo(400.0);
        assertThat(s.errorLatency().count()).isEqualTo(10);
        assertThat(s.errorLatency().maxNanos()).isEqualTo(MS / 10);
        Map<EndpointKind, LatencyHistogram.Snapshot> m = allFast();
        m.put(EndpointKind.SMART_HOME, s);
        LoadTestConfig loose = LoadTestConfig.builder().maxErrorRate(0.5).build();
        assertThat(SloEvaluator.evaluate(loose, complete(500), uniform(500, MS, 0), m).violations())
                .anyMatch(v -> v.startsWith("smart_home: p95"));
    }

    @Test
    void anEndpointWithNoMeasuredRequestsFails() {
        Map<EndpointKind, LatencyHistogram.Snapshot> m = allFast();
        m.remove(EndpointKind.SMART_HOME);
        SloVerdict v = SloEvaluator.evaluate(CONFIG, complete(400), uniform(400, MS, 0), m);
        assertThat(v.passed()).isFalse();
        assertThat(v.violations()).anyMatch(s -> s.startsWith("smart_home: no measured requests"));

        Map<EndpointKind, LatencyHistogram.Snapshot> noProbes = allFast();
        noProbes.remove(EndpointKind.CROSS_TENANT_PROBE);
        SloVerdict p = SloEvaluator.evaluate(CONFIG, complete(400), uniform(400, MS, 0), noProbes);
        assertThat(p.passed()).isFalse();
        assertThat(p.violations()).anyMatch(s -> s.startsWith("cross_tenant_probe: no measured requests"));
    }

    @Test
    void aSingleDistrictRunWarnsThatIsolationWasNotExercisedAndPassesOnlyOffline() {
        Map<EndpointKind, LatencyHistogram.Snapshot> noProbes = allFast();
        noProbes.remove(EndpointKind.CROSS_TENANT_PROBE);

        LoadTestConfig offline = LoadTestConfig.builder().districtCount(1).totalStudents(200).offline(true).build();
        SloVerdict o = SloEvaluator.evaluate(offline, complete(400), uniform(400, MS, 0), noProbes);
        assertThat(o.passed()).as(o.violations().toString()).isTrue();
        assertThat(o.warnings()).anyMatch(s -> s.contains("isolation was not exercised"));

        LoadTestConfig live = LoadTestConfig.builder().districtCount(1).totalStudents(200).build();
        SloVerdict l = SloEvaluator.evaluate(live, complete(400), uniform(400, MS, 0), noProbes);
        assertThat(l.passed()).isFalse();
        assertThat(l.warnings()).anyMatch(s -> s.contains("isolation was not exercised"));
        assertThat(l.violations()).anyMatch(s -> s.contains("one district"));
    }

    @Test
    void warmUpErrorsAreReportedAndAnyWarmUp5xxFails() {
        LoadRunResult.RunCompletion fourXx = new LoadRunResult.RunCompletion(50, 50, 500, 500, 0, false, false,
                0, 0, 0, 3, 0);
        SloVerdict reported = SloEvaluator.evaluate(CONFIG, fourXx, uniform(500, 10 * MS, 0), allFast());
        assertThat(reported.passed()).isTrue();
        assertThat(reported.warnings()).anyMatch(s -> s.contains("3 warm-up request(s) failed"));

        LoadRunResult.RunCompletion fiveXx = new LoadRunResult.RunCompletion(50, 50, 500, 500, 0, false, false,
                0, 0, 0, 4, 2);
        SloVerdict failed = SloEvaluator.evaluate(CONFIG, fiveXx, uniform(500, 10 * MS, 0), allFast());
        assertThat(failed.passed()).isFalse();
        assertThat(failed.violations()).anyMatch(s -> s.contains("2 warm-up request(s) got a 5xx"));
    }

    @Test
    void timeoutsStayInTheLatencyPercentilesSoTheyCannotVanish() {
        // the reviewer's example: 98 requests at 10 ms and 2 timeouts at 5 s, with a 2% error budget
        LatencyHistogram h = new LatencyHistogram(100);
        for (int i = 0; i < 98; i++) {
            h.recordSuccess(10 * MS, 200);
        }
        for (int i = 0; i < 2; i++) {
            h.record(5_000 * MS, 0, LatencyHistogram.ErrorCategory.TIMEOUT, false, true);
        }
        LatencyHistogram.Snapshot s = h.snapshot(MS);
        assertThat(s.p99Ms()).isEqualTo(5_000.0);
        assertThat(s.errorLatency().count()).isEqualTo(2);
        assertThat(s.totalRequests()).isEqualTo(100);

        Map<EndpointKind, LatencyHistogram.Snapshot> m = allFast();
        m.put(EndpointKind.SMART_HOME, s);
        LoadTestConfig twoPercent = LoadTestConfig.builder().maxErrorRate(0.02).build();
        SloVerdict v = SloEvaluator.evaluate(twoPercent, complete(500), uniform(500, MS, 0), m);
        assertThat(v.passed()).isFalse();
        assertThat(v.violations()).anyMatch(x -> x.startsWith("smart_home: p99"));
    }

    @Test
    void timeoutsAndFailuresSlowerThanTheBudgetCountTowardLatencyButFastFailuresDoNot() {
        LoadTestConfig c = LoadTestConfig.builder().build(); // smart_home p95 budget 150 ms
        assertThat(EightAmRushWorkload.countsTowardLatency(c, EndpointKind.SMART_HOME,
                LatencyHistogram.ErrorCategory.TIMEOUT, MS)).isTrue();
        assertThat(EightAmRushWorkload.countsTowardLatency(c, EndpointKind.SMART_HOME,
                LatencyHistogram.ErrorCategory.HTTP_5XX, 300 * MS)).isTrue();
        assertThat(EightAmRushWorkload.countsTowardLatency(c, EndpointKind.SMART_HOME,
                LatencyHistogram.ErrorCategory.TRANSPORT, 151 * MS)).isTrue();
        assertThat(EightAmRushWorkload.countsTowardLatency(c, EndpointKind.SMART_HOME,
                LatencyHistogram.ErrorCategory.TRANSPORT, MS)).isFalse();
        assertThat(EightAmRushWorkload.countsTowardLatency(c, EndpointKind.SMART_HOME,
                LatencyHistogram.ErrorCategory.HTTP_5XX, 2 * MS)).isFalse();
        assertThat(EightAmRushWorkload.countsTowardLatency(c, EndpointKind.SMART_HOME, null, 2 * MS)).isTrue();
    }

    @Test
    void expectingAnErrorStatusUnderTheUnsafeFlagIsLoudlyWarned() {
        LoadTestConfig unsafe = LoadTestConfig.builder()
                .expectedStatuses(EndpointKind.SMART_HOME, java.util.Set.of(404)).allowExpectErrorStatus(true).build();
        SloVerdict v = SloEvaluator.evaluate(unsafe, complete(500), uniform(500, MS, 0), allFast());
        assertThat(v.warnings()).anyMatch(s -> s.startsWith("UNSAFE") && s.contains("smart_home") && s.contains("404"));
    }

    @Test
    void aDistrictThatWasNeverServedOrNeverProbedFails() {
        Map<String, Long> served = new java.util.LinkedHashMap<>();
        Map<String, Long> probed = new java.util.LinkedHashMap<>();
        for (int d = 1; d <= 20; d++) {
            served.put(String.format("district-%02d", d), d == 7 ? 0L : 25L);
            probed.put(String.format("district-%02d", d), d == 9 ? 0L : 1L);
        }
        LoadRunResult.RunCompletion c = new LoadRunResult.RunCompletion(0, 0, 500, 500, 0, false, false,
                0, 0, 0, 0, 0, served, probed, 0);
        SloVerdict v = SloEvaluator.evaluate(CONFIG, c, uniform(500, MS, 0), allFast());
        assertThat(v.passed()).isFalse();
        assertThat(v.violations()).anyMatch(s -> s.contains("district-07") && s.contains("no successful measured requests"))
                .anyMatch(s -> s.contains("district-09") && s.contains("no conclusive probe"));
    }

    @Test
    void responsesThatCouldNotBeFullyLeakCheckedFailWhateverTheErrorBudget() {
        LoadTestConfig half = LoadTestConfig.builder().maxErrorRate(0.5).build();
        for (LatencyHistogram.ErrorCategory unscanned : new LatencyHistogram.ErrorCategory[] {
                LatencyHistogram.ErrorCategory.BODY_TOO_LARGE, LatencyHistogram.ErrorCategory.UNEXPECTED_ENCODING}) {
            LatencyHistogram h = new LatencyHistogram(100);
            for (int i = 0; i < 99; i++) {
                h.recordSuccess(MS, 200);
            }
            h.record(MS, 200, unscanned, false);
            SloVerdict v = SloEvaluator.evaluate(half, complete(100), h.snapshot(MS), all(h.snapshot(MS)));
            assertThat(v.passed()).as(unscanned.name()).isFalse();
            assertThat(v.violations()).anyMatch(s -> s.contains("could not be fully leak-checked"));
        }
        LoadRunResult.RunCompletion warmUnscanned = new LoadRunResult.RunCompletion(10, 10, 100, 100, 0, false, false,
                0, 0, 0, 1, 0, null, null, 1);
        assertThat(SloEvaluator.evaluate(half, warmUnscanned, uniform(100, MS, 0), allFast()).passed()).isFalse();
    }
}
