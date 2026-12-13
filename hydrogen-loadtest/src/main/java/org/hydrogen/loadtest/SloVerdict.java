package org.hydrogen.loadtest;

import java.util.List;
import java.util.Objects;

/**
 * Pass/fail verdict over every endpoint's p95/p99 budgets, the error-rate budget and the
 * zero-cross-district-leak rule.
 */
public record SloVerdict(
        boolean passed,
        boolean leakDetected,
        double maxErrorRateBudget,
        double observedErrorRate,
        long totalRequests,
        long totalErrors,
        long totalCrossTenantLeaks,
        List<EndpointSloResult> endpointResults,
        List<String> violations,
        List<String> warnings,
        String evidence) {

    /** {@link #evidence()} for a run against the built-in offline stand-in. */
    public static final String OFFLINE_EVIDENCE = "OFFLINE STAND-IN, not pilot evidence";
    /** {@link #evidence()} for a run against a live Hydrogen. */
    public static final String LIVE_EVIDENCE = "LIVE";

    public SloVerdict {
        warnings = warnings == null ? List.of() : List.copyOf(warnings);
        endpointResults = List.copyOf(Objects.requireNonNull(endpointResults, "endpointResults"));
        violations = List.copyOf(Objects.requireNonNull(violations, "violations"));
    }

    public record EndpointSloResult(
            EndpointKind endpoint,
            long requests,
            long errors,
            long crossTenantLeaks,
            double p50Ms,
            double p95Ms,
            double p99Ms,
            double maxMs,
            double meanMs,
            double budgetP95Ms,
            double budgetP99Ms,
            boolean passed,
            long latencySamples) {

        public String statusLabel() {
            if (requests == 0L) {
                return "NOT RUN";
            }
            return passed ? "PASS" : "FAIL";
        }
    }
}
