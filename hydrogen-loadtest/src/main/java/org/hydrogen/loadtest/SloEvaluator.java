package org.hydrogen.loadtest;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/**
 * Turns a run's measurements into a {@link SloVerdict}. The run fails when any of these hold:
 * <ul>
 *   <li>no measured request completed, or fewer ran than planned;</li>
 *   <li>any district answered no measured request successfully or, with two or more districts, got no
 *       conclusive probe;</li>
 *   <li>any response could not be fully leak-checked ({@code BODY_TOO_LARGE} or
 *       {@code UNEXPECTED_ENCODING}), whatever the error budget;</li>
 *   <li>any endpoint had no measured requests (the probe is exempt only with one district);</li>
 *   <li>only one district was configured and the run was not offline, because cross-district
 *       isolation was not exercised (offline single-district runs pass with a warning);</li>
 *   <li>any cross-district leak, in warm-up, measured or probe-control traffic;</li>
 *   <li>any probe whose positive control (the same student fetched from its own district) did not
 *       get the student record's expected status, because its 403/404 proves nothing;</li>
 *   <li>samples overflowed the histogram;</li>
 *   <li>any warm-up request got a 5xx (other warm-up errors are reported as a warning);</li>
 *   <li>the error rate, overall or for one endpoint, exceeds {@code maxErrorRate}
 *       (with the default {@code 0.0}, a single error fails), compared exactly in decimal;</li>
 *   <li>every request failed, overall or for one endpoint, whatever {@code maxErrorRate} allows
 *       ({@code maxErrorRate} is always below 1.0, and this rule holds even so);</li>
 *   <li>any endpoint's p95 or p99 exceeds its budget.</li>
 * </ul>
 */
public final class SloEvaluator {

    private SloEvaluator() {}

    public static SloVerdict evaluate(
            LoadTestConfig config,
            LoadRunResult.RunCompletion completion,
            LatencyHistogram.Snapshot overall,
            Map<EndpointKind, LatencyHistogram.Snapshot> perEndpoint) {
        Objects.requireNonNull(config, "config");
        Objects.requireNonNull(completion, "completion");
        Objects.requireNonNull(overall, "overall");
        Objects.requireNonNull(perEndpoint, "perEndpoint");

        List<String> violations = new ArrayList<>();
        List<String> warnings = new ArrayList<>();
        boolean singleDistrict = config.districtCount() < 2;
        Map<String, List<Integer>> unsafeExpectations = config.expectedErrorStatuses();
        if (!unsafeExpectations.isEmpty()) {
            warnings.add("UNSAFE: --unsafe-allow-expect-error-status let these error statuses count as success: "
                    + unsafeExpectations + ". A missing or refused route can pass; this is not pilot evidence.");
        }
        if (singleDistrict) {
            warnings.add("Only one district: cross-district isolation was not exercised (no probes ran).");
            if (!config.offline()) {
                violations.add("Only one district was configured, so cross-district isolation was not exercised; "
                        + "a live run needs at least two districts.");
            }
        }
        long totalLeaks = overall.crossTenantLeakCount() + completion.warmupLeaks() + completion.controlLeaks();

        if (totalLeaks > 0L) {
            violations.add(fmt("Cross-district leak: %d response(s) exposed another district's data (expected 0)%s.",
                    totalLeaks, completion.abortedOnLeak() ? "; run stopped at the first leak" : ""));
        }
        if (completion.warmupLeaks() > 0L) {
            violations.add(fmt("%d of those leaks happened during warm-up.", completion.warmupLeaks()));
        }
        long unscanned = Math.max(completion.unscannedResponses(),
                overall.errorBreakdown().getOrDefault(LatencyHistogram.ErrorCategory.BODY_TOO_LARGE.name(), 0L)
                        + overall.errorBreakdown().getOrDefault(LatencyHistogram.ErrorCategory.UNEXPECTED_ENCODING.name(), 0L));
        if (unscanned > 0L) {
            violations.add(fmt("%d response(s) could not be fully leak-checked (a body over the cap, or a compressed "
                    + "body); any one fails the run, whatever the error budget.", unscanned));
        }
        if (completion.warmup5xx() > 0L) {
            violations.add(fmt("%d warm-up request(s) got a 5xx; the server was failing before the measured rush.",
                    completion.warmup5xx()));
        }
        if (completion.warmupErrors() > 0L) {
            warnings.add(fmt("%d warm-up request(s) failed (warm-up is not timed; 5xx there fails the run).",
                    completion.warmupErrors()));
        }
        if (completion.controlLeaks() > 0L) {
            violations.add(fmt("%d of those leaks happened in probe positive-control responses.", completion.controlLeaks()));
        }
        if (completion.probeControlFailures() > 0L) {
            violations.add(fmt("%d of %d probe(s) were inconclusive: their positive control could not fetch the same "
                    + "student from its own district, so a 403/404 from the sibling proves nothing.",
                    completion.probeControlFailures(), completion.probeControls()));
        }
        if (!singleDistrict && !config.offline() && config.districtCredentials().isEmpty()
                && config.credentials().kind() != CredentialProvider.Kind.NONE) {
            warnings.add("UNSAFE: one credential is shared by every district, but a Hydrogen session is anonymous on "
                    + "any other district's host; expect sign-in redirects. Use --credentials <file>.");
        }
        if (!singleDistrict && !config.offline() && config.studentIdFixtures().isEmpty()) {
            warnings.add("Live run with synthetic student IDs: they do not exist on a real Hydrogen, so every probe's "
                    + "positive control will fail and the probes are inconclusive. Pass --student-ids <file>.");
        }
        boolean ranAll = completion.executedMeasured() >= completion.plannedMeasured();
        if (ranAll && completion.successfulPerDistrict() != null) {
            completion.successfulPerDistrict().forEach((district, n) -> {
                if (n == 0L) {
                    violations.add(fmt("%s: no successful measured requests, so the district was not shown to work.",
                            district));
                }
            });
        }
        if (ranAll && !singleDistrict && completion.conclusiveProbesPerDistrict() != null) {
            completion.conclusiveProbesPerDistrict().forEach((district, n) -> {
                if (n == 0L) {
                    violations.add(fmt("%s: no conclusive probe (an expected 403/404 with a passing positive control), "
                            + "so its isolation was not shown.", district));
                }
            });
        }
        if (overall.totalRequests() == 0L) {
            violations.add("No measured requests completed.");
        }
        if (completion.executedMeasured() < completion.plannedMeasured() && !completion.abortedOnLeak()) {
            violations.add(fmt("Only %d of %d measured requests ran%s.",
                    completion.executedMeasured(), completion.plannedMeasured(),
                    completion.deadlineReached() ? " before the duration limit" : ""));
        }
        if (overall.overflowCount() > 0L) {
            violations.add(fmt("%d sample(s) overflowed the latency histogram; percentiles would be partial.",
                    overall.overflowCount()));
        }
        if (allFailed(overall)) {
            violations.add(fmt("Every measured request failed (%d of %d); breakdown %s.",
                    overall.errorCount() + overall.crossTenantLeakCount(), overall.totalRequests(),
                    overall.errorBreakdown()));
        }
        if (errorBudgetBreached(config, overall)) {
            violations.add(fmt("Error rate %.4f (%d of %d requests) exceeds the %.4f budget; breakdown %s.",
                    overall.errorRate(), overall.errorCount(), overall.totalRequests(), config.maxErrorRate(),
                    overall.errorBreakdown()));
        }

        List<SloVerdict.EndpointSloResult> rows = new ArrayList<>();
        for (EndpointKind kind : EndpointKind.values()) {
            LatencyHistogram.Snapshot s = perEndpoint.getOrDefault(kind, LatencyHistogram.Snapshot.empty());
            double p95Budget = config.p95BudgetMs(kind);
            double p99Budget = config.p99BudgetMs(kind);
            boolean ok = true;
            boolean probeExempt = kind == EndpointKind.CROSS_TENANT_PROBE && singleDistrict;
            if (s.totalRequests() == 0L && !probeExempt) {
                ok = false;
                violations.add(fmt("%s: no measured requests, so it was not tested.", kind.key()));
            }
            if (s.crossTenantLeakCount() > 0L) {
                ok = false;
                violations.add(fmt("%s: %d cross-district leak(s).", kind.key(), s.crossTenantLeakCount()));
            }
            if (allFailed(s)) {
                ok = false;
                violations.add(fmt("%s: every request failed (%d of %d) %s.",
                        kind.key(), s.errorCount() + s.crossTenantLeakCount(), s.totalRequests(), s.errorBreakdown()));
            }
            if (errorBudgetBreached(config, s)) {
                ok = false;
                violations.add(fmt("%s: %d error(s) in %d request(s) %s.",
                        kind.key(), s.errorCount(), s.totalRequests(), s.errorBreakdown()));
            }
            if (s.totalRequests() > 0L && s.p95Ms() > p95Budget) {
                ok = false;
                violations.add(fmt("%s: p95 %.2f ms exceeds the %.2f ms budget.", kind.key(), s.p95Ms(), p95Budget));
            }
            if (s.totalRequests() > 0L && s.p99Ms() > p99Budget) {
                ok = false;
                violations.add(fmt("%s: p99 %.2f ms exceeds the %.2f ms budget.", kind.key(), s.p99Ms(), p99Budget));
            }
            rows.add(new SloVerdict.EndpointSloResult(kind, s.totalRequests(), s.errorCount(),
                    s.crossTenantLeakCount(), s.p50Ms(), s.p95Ms(), s.p99Ms(), s.maxMs(), s.meanMs(),
                    p95Budget, p99Budget, ok, s.latencySamples()));
        }

        return new SloVerdict(
                violations.isEmpty(),
                totalLeaks > 0L,
                config.maxErrorRate(),
                overall.errorRate(),
                overall.totalRequests(),
                overall.errorCount(),
                totalLeaks,
                rows,
                violations,
                warnings,
                config.offline() ? SloVerdict.OFFLINE_EVIDENCE : SloVerdict.LIVE_EVIDENCE);
    }

    /**
     * True when {@code errors / total > maxErrorRate}, compared as {@code errors > maxErrorRate * total}
     * in exact decimal, so a budget of 0.07 lets 7 errors in 100 through even though
     * {@code 0.07 * 100} is a hair above 7 in binary floating point.
     */
    static boolean errorBudgetBreached(LoadTestConfig config, LatencyHistogram.Snapshot s) {
        if (s.errorCount() <= 0L) {
            return false;
        }
        if (s.errorCount() >= s.totalRequests()) {
            return true;
        }
        BigDecimal allowed = BigDecimal.valueOf(config.maxErrorRate()).multiply(BigDecimal.valueOf(s.totalRequests()));
        return BigDecimal.valueOf(s.errorCount()).compareTo(allowed) > 0;
    }

    /** True when there were requests and none of them succeeded cleanly. */
    static boolean allFailed(LatencyHistogram.Snapshot s) {
        return s.totalRequests() > 0L && s.errorCount() + s.crossTenantLeakCount() >= s.totalRequests();
    }

    private static String fmt(String format, Object... args) {
        return String.format(Locale.ROOT, format, args);
    }
}
