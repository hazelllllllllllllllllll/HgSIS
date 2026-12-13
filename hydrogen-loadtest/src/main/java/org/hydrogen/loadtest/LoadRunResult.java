package org.hydrogen.loadtest;

import java.util.Collections;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Everything one run produced, safe to serialize: credentials are never included and the base
 * URL has its userinfo and query stripped.
 */
public record LoadRunResult(
        ConfigSummary config,
        RunCompletion completion,
        LatencyHistogram.Snapshot overall,
        Map<EndpointKind, LatencyHistogram.Snapshot> perEndpoint,
        SloVerdict verdict,
        List<String> diagnostics) {

    public LoadRunResult {
        Objects.requireNonNull(config, "config");
        Objects.requireNonNull(completion, "completion");
        Objects.requireNonNull(overall, "overall");
        Objects.requireNonNull(verdict, "verdict");
        EnumMap<EndpointKind, LatencyHistogram.Snapshot> copy = new EnumMap<>(EndpointKind.class);
        for (EndpointKind kind : EndpointKind.values()) {
            LatencyHistogram.Snapshot s = perEndpoint == null ? null : perEndpoint.get(kind);
            copy.put(kind, s == null ? LatencyHistogram.Snapshot.empty() : s);
        }
        perEndpoint = Collections.unmodifiableMap(copy);
        diagnostics = diagnostics == null ? List.of() : List.copyOf(diagnostics);
    }

    /**
     * How much of the plan ran.
     *
     * @param warmupLeaks leaks seen in warm-up responses (warm-up latencies are not measured)
     * @param abortedOnLeak whether the run stopped early because a leak was found
     * @param deadlineReached whether {@code maxDuration} cut the run short
     */
    public record RunCompletion(
            int plannedWarmup,
            int executedWarmup,
            int plannedMeasured,
            int executedMeasured,
            long warmupLeaks,
            boolean abortedOnLeak,
            boolean deadlineReached) {}

    /** The settings that shaped the run, without secrets. */
    public record ConfigSummary(
            String sanitizedBaseUrl,
            List<String> districtHostnames,
            int totalStudents,
            int concurrency,
            int warmupRequests,
            int measuredRequests,
            long maxDurationMillis,
            int maxRequestsPerSecond,
            String hostRoutingMode,
            boolean requireOwnMarker,
            boolean failFastOnLeak,
            String credentials,
            Map<String, List<Integer>> expectedStatuses,
            Map<String, String> expectedLocationPrefixes) {

        public ConfigSummary {
            districtHostnames = List.copyOf(districtHostnames);
            expectedStatuses = Collections.unmodifiableMap(new java.util.LinkedHashMap<>(expectedStatuses));
            expectedLocationPrefixes = Collections.unmodifiableMap(new java.util.LinkedHashMap<>(expectedLocationPrefixes));
        }

        static ConfigSummary from(LoadTestConfig config, SyntheticDistrictPlan plan) {
            return new ConfigSummary(
                    SecretRedactor.sanitizeUri(config.baseUri()),
                    plan.districts().stream().map(SyntheticDistrictPlan.SyntheticDistrict::hostname).toList(),
                    config.totalStudents(),
                    config.concurrency(),
                    config.warmupRequests(),
                    config.measuredRequests(),
                    config.maxDuration().toMillis(),
                    config.maxRequestsPerSecond(),
                    config.hostRoutingMode().name(),
                    config.requireOwnMarker(),
                    config.failFastOnLeak(),
                    config.credentials().describe(),
                    LoadTestConfig.statusesByKey(config.expectedStatuses()),
                    LoadTestConfig.pathsByKey(config.expectedLocationPrefixes()));
        }
    }
}
