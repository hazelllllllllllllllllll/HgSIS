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
     * @param probeControls positive-control fetches sent: each probe's student asked of its own district
     * @param probeControlFailures controls that did not get the student record's expected status, which
     *     makes their probe inconclusive
     * @param controlLeaks leaks seen in control responses (controls are not timed)
     * @param warmupErrors warm-up requests that failed (reported; they are not timed)
     * @param warmup5xx warm-up requests that got a 5xx, which fails the run
     * @param successfulPerDistrict measured normal requests each district (by slug) answered with the
     *     endpoint's expected success; {@code null} only in unit tests that do not track districts, which
     *     skips the per-district checks
     * @param conclusiveProbesPerDistrict probes aimed at each district that got a conclusive refusal (an
     *     expected 403/404 with a passing positive control); {@code null} as above
     * @param unscannedResponses responses, warm-up included, that could not be fully leak-checked (body
     *     over the cap, or a non-identity Content-Encoding); any one fails the run
     */
    public record RunCompletion(
            int plannedWarmup,
            int executedWarmup,
            int plannedMeasured,
            int executedMeasured,
            long warmupLeaks,
            boolean abortedOnLeak,
            boolean deadlineReached,
            long probeControls,
            long probeControlFailures,
            long controlLeaks,
            long warmupErrors,
            long warmup5xx,
            Map<String, Long> successfulPerDistrict,
            Map<String, Long> conclusiveProbesPerDistrict,
            long unscannedResponses) {

        public RunCompletion {
            successfulPerDistrict = successfulPerDistrict == null ? null
                    : Collections.unmodifiableMap(new java.util.LinkedHashMap<>(successfulPerDistrict));
            conclusiveProbesPerDistrict = conclusiveProbesPerDistrict == null ? null
                    : Collections.unmodifiableMap(new java.util.LinkedHashMap<>(conclusiveProbesPerDistrict));
        }

        /** A completion that does not track districts (unit tests). */
        public RunCompletion(int plannedWarmup, int executedWarmup, int plannedMeasured, int executedMeasured,
                long warmupLeaks, boolean abortedOnLeak, boolean deadlineReached, long probeControls,
                long probeControlFailures, long controlLeaks, long warmupErrors, long warmup5xx) {
            this(plannedWarmup, executedWarmup, plannedMeasured, executedMeasured, warmupLeaks, abortedOnLeak,
                    deadlineReached, probeControls, probeControlFailures, controlLeaks, warmupErrors, warmup5xx,
                    null, null, 0L);
        }

        /** A completion with no probe controls (for runs without probes, and tests). */
        public RunCompletion(int plannedWarmup, int executedWarmup, int plannedMeasured, int executedMeasured,
                long warmupLeaks, boolean abortedOnLeak, boolean deadlineReached) {
            this(plannedWarmup, executedWarmup, plannedMeasured, executedMeasured, warmupLeaks, abortedOnLeak,
                    deadlineReached, 0L, 0L, 0L, 0L, 0L, null, null, 0L);
        }
    }

    /** The settings that shaped the run, without secrets. */
    public record ConfigSummary(
            String sanitizedBaseUrl,
            List<String> districtHostnames,
            int totalStudents,
            int concurrency,
            int warmupRequests,
            int measuredRequests,
            long maxDurationMillis,
            long requestTimeoutMillis,
            long seed,
            int maxRequestsPerSecond,
            String hostRoutingMode,
            boolean requireOwnMarker,
            boolean failFastOnLeak,
            String credentials,
            Map<String, List<Integer>> expectedStatuses,
            Map<String, String> expectedLocationPrefixes,
            Map<String, String> pathTemplates,
            String studentIds,
            boolean offline,
            int maxBodyBytes) {

        public ConfigSummary {
            districtHostnames = List.copyOf(districtHostnames);
            expectedStatuses = Collections.unmodifiableMap(new java.util.LinkedHashMap<>(expectedStatuses));
            expectedLocationPrefixes = Collections.unmodifiableMap(new java.util.LinkedHashMap<>(expectedLocationPrefixes));
            pathTemplates = Collections.unmodifiableMap(new java.util.LinkedHashMap<>(pathTemplates));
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
                    config.requestTimeout().toMillis(),
                    config.seed(),
                    config.maxRequestsPerSecond(),
                    config.hostRoutingMode().name(),
                    config.requireOwnMarker(),
                    config.failFastOnLeak(),
                    config.describeCredentials(),
                    LoadTestConfig.statusesByKey(config.expectedStatuses()),
                    LoadTestConfig.pathsByKey(config.expectedLocationPrefixes()),
                    config.pathTemplatesByKey(),
                    config.studentIdSource(),
                    config.offline(),
                    config.maxBodyBytes());
        }
    }
}
