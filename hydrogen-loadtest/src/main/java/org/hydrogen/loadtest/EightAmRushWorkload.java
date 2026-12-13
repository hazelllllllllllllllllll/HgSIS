package org.hydrogen.loadtest;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.LockSupport;

/**
 * Drives the 8:00 a.m. K-12 bell rush: many districts' teachers submitting attendance, opening
 * the smart home page, quick-jumping to students and opening student records, all at once.
 *
 * <p>One virtual thread per simulated user ({@code concurrency} of them) pulls requests from a
 * deterministic shared schedule, sends each to its district (by {@code Host} header by default)
 * over one shared JDK {@link HttpClient}, records the exact latency in a {@link LatencyHistogram}
 * and checks the response with {@link CrossTenantLeakVerifier}. Warm-up requests run first and are
 * not timed, but are still leak-checked. With {@code failFastOnLeak} (the default) the first leak
 * stops every user, and the verdict fails.
 *
 * <p>A normal request is an error unless it gets a 2xx; redirects are not followed, so an
 * unauthenticated run that is bounced to sign-in fails rather than passing. A cross-district probe
 * must get 403 or 404; any 2xx is a leak and anything else an error.
 */
public final class EightAmRushWorkload {

    private static final int MAX_DIAGNOSTICS = 12;
    private static final String RESTRICTED_HEADERS_PROPERTY = "jdk.httpclient.allowRestrictedHeaders";

    public LoadRunResult run(LoadTestConfig config) {
        Objects.requireNonNull(config, "config");
        return run(config, SyntheticDistrictPlan.generate(config));
    }

    public LoadRunResult run(LoadTestConfig config, SyntheticDistrictPlan plan) {
        Objects.requireNonNull(config, "config");
        Objects.requireNonNull(plan, "plan");
        if (config.hostRoutingMode() == HostRoutingMode.HOST_HEADER) {
            ensureHostHeaderAllowed();
        }

        List<SyntheticDistrictPlan.LoadRequestSpec> warmup = plan.buildWarmupSchedule(config.warmupRequests());
        List<SyntheticDistrictPlan.LoadRequestSpec> measured = plan.buildMeasuredSchedule(config.measuredRequests());
        CrossTenantLeakVerifier verifier = new CrossTenantLeakVerifier(plan, config.requireOwnMarker());
        Diagnostics diagnostics = new Diagnostics(config.credentials().currentSecret());
        AtomicBoolean leakAbort = new AtomicBoolean(false);
        long deadline = System.nanoTime() + config.maxDuration().toNanos();

        try (HttpClient client = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(config.requestTimeout())
                .followRedirects(HttpClient.Redirect.NEVER)
                .build()) {

            Phase warm = new Phase(config, client, verifier, diagnostics, leakAbort, deadline, null, null);
            warm.execute(warmup);

            LatencyHistogram overall = new LatencyHistogram(Math.max(1, measured.size()));
            EnumMap<EndpointKind, LatencyHistogram> perEndpoint = new EnumMap<>(EndpointKind.class);
            for (EndpointKind kind : EndpointKind.values()) {
                perEndpoint.put(kind, new LatencyHistogram(Math.max(1, measured.size())));
            }
            Phase rush = new Phase(config, client, verifier, diagnostics, leakAbort, deadline, overall, perEndpoint);
            long start = System.nanoTime();
            boolean stopped = leakAbort.get() && config.failFastOnLeak();
            if (!stopped) {
                rush.execute(measured);
            }
            long elapsed = Math.max(1L, System.nanoTime() - start);

            LatencyHistogram.Snapshot overallSnapshot = overall.snapshot(elapsed);
            EnumMap<EndpointKind, LatencyHistogram.Snapshot> endpointSnapshots = new EnumMap<>(EndpointKind.class);
            perEndpoint.forEach((kind, histogram) -> endpointSnapshots.put(kind, histogram.snapshot(elapsed)));

            LoadRunResult.RunCompletion completion = new LoadRunResult.RunCompletion(
                    warmup.size(),
                    warm.executed.get(),
                    measured.size(),
                    rush.executed.get(),
                    warm.leaks.get(),
                    leakAbort.get() && config.failFastOnLeak(),
                    warm.deadlineHit.get() || rush.deadlineHit.get());
            SloVerdict verdict = SloEvaluator.evaluate(config, completion, overallSnapshot, endpointSnapshots);
            return new LoadRunResult(
                    LoadRunResult.ConfigSummary.from(config, plan),
                    completion,
                    overallSnapshot,
                    endpointSnapshots,
                    verdict,
                    diagnostics.snapshot());
        }
    }

    /** Fails early, with a clear message, when the JDK client would refuse to send a Host header. */
    static void ensureHostHeaderAllowed() {
        try {
            HttpRequest.newBuilder(URI.create("http://127.0.0.1/")).header("Host", "probe.invalid");
        } catch (IllegalArgumentException restricted) {
            throw new IllegalStateException("Host-header routing needs the JVM started with -D"
                    + RESTRICTED_HEADERS_PROPERTY + "=host (LoadTestCli.main sets it); "
                    + "or use --host-mode x-forwarded-host");
        }
    }

    private static final class Phase {
        private final LoadTestConfig config;
        private final HttpClient client;
        private final CrossTenantLeakVerifier verifier;
        private final Diagnostics diagnostics;
        private final AtomicBoolean leakAbort;
        private final long deadline;
        private final LatencyHistogram overall; // null during warm-up
        private final EnumMap<EndpointKind, LatencyHistogram> perEndpoint;
        private final RatePacer pacer;
        final AtomicInteger executed = new AtomicInteger();
        final AtomicLong leaks = new AtomicLong();
        final AtomicBoolean deadlineHit = new AtomicBoolean();

        Phase(LoadTestConfig config, HttpClient client, CrossTenantLeakVerifier verifier, Diagnostics diagnostics,
                AtomicBoolean leakAbort, long deadline, LatencyHistogram overall,
                EnumMap<EndpointKind, LatencyHistogram> perEndpoint) {
            this.config = config;
            this.client = client;
            this.verifier = verifier;
            this.diagnostics = diagnostics;
            this.leakAbort = leakAbort;
            this.deadline = deadline;
            this.overall = overall;
            this.perEndpoint = perEndpoint;
            this.pacer = config.maxRequestsPerSecond() > 0 ? new RatePacer(config.maxRequestsPerSecond()) : null;
        }

        void execute(List<SyntheticDistrictPlan.LoadRequestSpec> schedule) {
            if (schedule.isEmpty()) {
                return;
            }
            AtomicInteger cursor = new AtomicInteger();
            int users = Math.min(config.concurrency(), schedule.size());
            try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
                for (int u = 0; u < users; u++) {
                    executor.execute(() -> {
                        while (true) {
                            if (leakAbort.get() && config.failFastOnLeak()) {
                                return;
                            }
                            if (System.nanoTime() - deadline > 0) {
                                deadlineHit.set(true);
                                return;
                            }
                            int index = cursor.getAndIncrement();
                            if (index >= schedule.size()) {
                                return;
                            }
                            if (pacer != null) {
                                pacer.awaitSlot();
                            }
                            send(schedule.get(index));
                            executed.incrementAndGet();
                        }
                    });
                }
            } // close() waits for every user; that also publishes their writes to this thread
        }

        private void send(SyntheticDistrictPlan.LoadRequestSpec spec) {
            long start = System.nanoTime();
            try {
                HttpRequest request = buildRequest(spec);
                start = System.nanoTime();
                HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
                long latency = Math.max(1L, System.nanoTime() - start);
                int status = response.statusCode();

                String leak = verifier.check(spec, status, response.headers(), response.body());
                LatencyHistogram.ErrorCategory error = leak == null ? classify(spec.endpointKind(), status) : null;
                if (leak != null) {
                    leakAbort.set(true);
                    leaks.incrementAndGet();
                    diagnostics.add((overall == null ? "[warm-up] " : "") + leak);
                } else if (error != null) {
                    diagnostics.add((overall == null ? "[warm-up] " : "") + "HTTP " + status + " on " + spec.method()
                            + " " + spec.pathAndQuery() + " for " + spec.targetDistrict().slug());
                }
                if (overall != null) {
                    overall.record(latency, status, error, leak != null);
                    perEndpoint.get(spec.endpointKind()).record(latency, status, error, leak != null);
                }
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                recordFailure(spec, start, LatencyHistogram.ErrorCategory.TRANSPORT, interrupted);
            } catch (Exception failure) {
                LatencyHistogram.ErrorCategory category = failure instanceof HttpTimeoutException
                        ? LatencyHistogram.ErrorCategory.TIMEOUT
                        : LatencyHistogram.ErrorCategory.TRANSPORT;
                recordFailure(spec, start, category, failure);
            }
        }

        private void recordFailure(SyntheticDistrictPlan.LoadRequestSpec spec, long start,
                LatencyHistogram.ErrorCategory category, Exception failure) {
            long latency = Math.max(1L, System.nanoTime() - start);
            if (overall != null) {
                overall.record(latency, 0, category, false);
                perEndpoint.get(spec.endpointKind()).record(latency, 0, category, false);
            }
            diagnostics.add((overall == null ? "[warm-up] " : "") + category + " on " + spec.method() + " "
                    + spec.pathAndQuery() + " for " + spec.targetDistrict().slug() + ": "
                    + failure.getClass().getSimpleName()
                    + (failure.getMessage() == null ? "" : " " + failure.getMessage()));
        }

        private HttpRequest buildRequest(SyntheticDistrictPlan.LoadRequestSpec spec) {
            URI target = resolve(config.baseUri(), spec, config.hostRoutingMode());
            HttpRequest.Builder builder = HttpRequest.newBuilder(target)
                    .timeout(config.requestTimeout())
                    .header("Accept", "application/json, text/html;q=0.9")
                    .header("User-Agent", "hydrogen-loadtest/1.0");
            String hostname = spec.targetDistrict().hostname();
            switch (config.hostRoutingMode()) {
                case HOST_HEADER -> builder.header("Host", hostname);
                case X_FORWARDED_HOST -> builder.header("X-Forwarded-Host", hostname);
                case SUBDOMAIN_URI -> {
                    // the client derives Host from the rewritten URI
                }
            }
            config.credentials().apply(builder);
            if ("POST".equals(spec.method())) {
                if (spec.contentType() != null) {
                    builder.header("Content-Type", spec.contentType());
                }
                builder.POST(HttpRequest.BodyPublishers.ofString(
                        spec.requestBody() == null ? "" : spec.requestBody(), StandardCharsets.UTF_8));
            } else {
                builder.GET();
            }
            return builder.build();
        }
    }

    static LatencyHistogram.ErrorCategory classify(EndpointKind kind, int status) {
        if (kind == EndpointKind.CROSS_TENANT_PROBE) {
            return status == 403 || status == 404 ? null : LatencyHistogram.ErrorCategory.UNEXPECTED_PROBE_STATUS;
        }
        if (status >= 200 && status < 300) {
            return null;
        }
        if (status >= 500) {
            return LatencyHistogram.ErrorCategory.HTTP_5XX;
        }
        if (status >= 400) {
            return LatencyHistogram.ErrorCategory.HTTP_4XX;
        }
        return LatencyHistogram.ErrorCategory.HTTP_1XX_3XX;
    }

    static URI resolve(URI baseUri, SyntheticDistrictPlan.LoadRequestSpec spec, HostRoutingMode mode) {
        String basePath = baseUri.getRawPath() == null ? "" : baseUri.getRawPath();
        if (basePath.endsWith("/")) {
            basePath = basePath.substring(0, basePath.length() - 1);
        }
        String host = mode == HostRoutingMode.SUBDOMAIN_URI ? spec.targetDistrict().hostname() : baseUri.getHost();
        int port = baseUri.getPort();
        String authority = port > 0 ? host + ":" + port : host;
        return URI.create(baseUri.getScheme() + "://" + authority + basePath + spec.pathAndQuery());
    }

    /** Bounded, redacted list of the first few problems seen. */
    private static final class Diagnostics {
        private final String secret;
        private final List<String> messages = new ArrayList<>();

        Diagnostics(String secret) {
            this.secret = secret;
        }

        synchronized void add(String message) {
            if (messages.size() < MAX_DIAGNOSTICS) {
                messages.add(SecretRedactor.redact(message, secret));
            }
        }

        synchronized List<String> snapshot() {
            return List.copyOf(messages);
        }
    }

    private static final class RatePacer {
        private final long intervalNanos;
        private final AtomicLong nextSlotNanos;

        RatePacer(int requestsPerSecond) {
            this.intervalNanos = Math.max(1L, 1_000_000_000L / requestsPerSecond);
            this.nextSlotNanos = new AtomicLong(System.nanoTime());
        }

        void awaitSlot() {
            long now = System.nanoTime();
            long target = nextSlotNanos.getAndUpdate(prev -> Math.max(now, prev) + intervalNanos);
            long wait = target - now;
            if (wait > 0L) {
                LockSupport.parkNanos(wait);
            }
        }
    }
}
