package org.hydrogen.loadtest;

import java.io.IOException;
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
 * <p>Each endpoint has an expected outcome ({@link ResponseClassifier}): a status set, and for an
 * expected redirect a same-host {@code Location} under an optional path. Redirects are not followed,
 * and a redirect to the sign-in page is always an error, so an unauthenticated run fails rather than
 * passing. A cross-district probe must get 403 or 404 by default; any 2xx is a leak and anything else
 * an error. Each probe is preceded by an untimed positive control that asks the student's own
 * district for the same path; if that does not get the student record's expected status, the probe
 * is {@code PROBE_INCONCLUSIVE}, because a 404 for a student who exists nowhere proves nothing.
 * Every failed request is timed into a separate error histogram; timeouts and failures slower than
 * the endpoint's p95 budget also stay in the percentiles, so they cannot vanish from p95/p99.
 */
public final class EightAmRushWorkload {

    private static final int MAX_DIAGNOSTICS = 24;
    private static final int MAX_DIAGNOSTICS_PER_KIND = 4;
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
        Diagnostics diagnostics = new Diagnostics(config::allSecrets);
        AtomicBoolean leakAbort = new AtomicBoolean(false);
        long deadline = System.nanoTime() + config.maxDuration().toNanos();

        try (HttpClient client = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(config.requestTimeout())
                .followRedirects(HttpClient.Redirect.NEVER)
                .build()) {

            Phase warm = new Phase(config, plan, client, verifier, diagnostics, leakAbort, deadline, null, null);
            warm.execute(warmup);

            LatencyHistogram overall = new LatencyHistogram(Math.max(1, measured.size()));
            EnumMap<EndpointKind, LatencyHistogram> perEndpoint = new EnumMap<>(EndpointKind.class);
            for (EndpointKind kind : EndpointKind.values()) {
                perEndpoint.put(kind, new LatencyHistogram(Math.max(1, measured.size())));
            }
            Phase rush = new Phase(config, plan, client, verifier, diagnostics, leakAbort, deadline, overall, perEndpoint);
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
                    warm.deadlineHit.get() || rush.deadlineHit.get(),
                    rush.probeControls.get(),
                    rush.probeControlFailures.get(),
                    warm.controlLeaks.get() + rush.controlLeaks.get(),
                    warm.errors.get(),
                    warm.serverErrors.get(),
                    rush.perDistrict(rush.successfulByDistrict),
                    rush.perDistrict(rush.conclusiveProbesByDistrict),
                    warm.unscanned.get() + rush.unscanned.get());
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

    /** True when {@code failure}, or anything in its cause chain, is a timeout. */
    static boolean isTimeout(Throwable failure) {
        for (Throwable t = failure; t != null; t = t.getCause()) {
            if (t instanceof HttpTimeoutException || t instanceof java.net.SocketTimeoutException
                    || t instanceof java.util.concurrent.TimeoutException) {
                return true;
            }
            if (t.getCause() == t) {
                break;
            }
        }
        return false;
    }

    /** A body read up to the cap. */
    private record CappedBody(String text, boolean tooLarge) {}

    /**
     * Collects at most {@code cap + 1} bytes and then cancels the subscription, so an oversized body is
     * never read in full.
     */
    private static final class CappedBodySubscriber implements HttpResponse.BodySubscriber<CappedBody> {
        private final int cap;
        private final java.io.ByteArrayOutputStream bytes = new java.io.ByteArrayOutputStream();
        private final java.util.concurrent.CompletableFuture<CappedBody> result = new java.util.concurrent.CompletableFuture<>();
        private java.util.concurrent.Flow.Subscription subscription;

        CappedBodySubscriber(int cap) {
            this.cap = cap;
        }

        @Override
        public java.util.concurrent.CompletionStage<CappedBody> getBody() {
            return result;
        }

        @Override
        public void onSubscribe(java.util.concurrent.Flow.Subscription s) {
            subscription = s;
            s.request(Long.MAX_VALUE);
        }

        @Override
        public void onNext(java.util.List<java.nio.ByteBuffer> items) {
            if (result.isDone()) {
                return;
            }
            for (java.nio.ByteBuffer item : items) {
                int take = Math.min(item.remaining(), cap + 1 - bytes.size());
                byte[] chunk = new byte[take];
                item.get(chunk);
                bytes.write(chunk, 0, take);
                if (bytes.size() > cap) {
                    // Complete before cancelling so a synchronous cancellation error from HttpClient
                    // cannot beat the BODY_TOO_LARGE completion.
                    complete(true);
                    subscription.cancel();
                    return;
                }
            }
        }

        @Override
        public void onError(Throwable error) {
            result.completeExceptionally(error);
        }

        @Override
        public void onComplete() {
            complete(false);
        }

        private void complete(boolean tooLarge) {
            byte[] all = bytes.toByteArray();
            result.complete(new CappedBody(new String(all, 0, Math.min(all.length, cap), StandardCharsets.UTF_8), tooLarge));
        }
    }

    /** A response with its body read up to the cap. */
    private record Fetched(int statusCode, java.net.http.HttpHeaders headers, String body, boolean tooLarge) {}

    /**
     * Whether a request's latency feeds the p50/p95/p99 percentiles: every success, every timeout, and
     * every other failure slower than its endpoint's p95 budget. Only fast failures stay out.
     */
    static boolean countsTowardLatency(LoadTestConfig config, EndpointKind kind,
            LatencyHistogram.ErrorCategory error, long latencyNanos) {
        if (error == null || error == LatencyHistogram.ErrorCategory.TIMEOUT) {
            return true;
        }
        return latencyNanos > config.p95BudgetMs(kind) * 1_000_000.0;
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
        private final SyntheticDistrictPlan plan;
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
        final AtomicLong probeControls = new AtomicLong();
        final AtomicLong probeControlFailures = new AtomicLong();
        final AtomicLong controlLeaks = new AtomicLong();
        final AtomicLong errors = new AtomicLong();
        /** Normal requests each district answered with the endpoint's expected success. */
        final java.util.concurrent.atomic.AtomicLongArray successfulByDistrict;
        /** Probes aimed at each district that got an expected refusal with a passing positive control. */
        final java.util.concurrent.atomic.AtomicLongArray conclusiveProbesByDistrict;
        /** Responses that could not be fully leak-checked (over the body cap, or compressed). */
        final AtomicLong unscanned = new AtomicLong();
        final AtomicLong serverErrors = new AtomicLong();

        Phase(LoadTestConfig config, SyntheticDistrictPlan plan, HttpClient client, CrossTenantLeakVerifier verifier, Diagnostics diagnostics,
                AtomicBoolean leakAbort, long deadline, LatencyHistogram overall,
                EnumMap<EndpointKind, LatencyHistogram> perEndpoint) {
            this.config = config;
            this.plan = plan;
            this.successfulByDistrict = new java.util.concurrent.atomic.AtomicLongArray(plan.districts().size());
            this.conclusiveProbesByDistrict = new java.util.concurrent.atomic.AtomicLongArray(plan.districts().size());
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
                            SyntheticDistrictPlan.LoadRequestSpec spec = schedule.get(index);
                            String failedControl = spec.endpointKind() == EndpointKind.CROSS_TENANT_PROBE
                                    ? sendControl(spec) : null;
                            boolean succeeded = send(spec, failedControl);
                            executed.incrementAndGet();
                            if (succeeded) {
                                // count outcomes, not sends: a district that is down must not look covered
                                int d = spec.targetDistrict().districtNumber() - 1;
                                (spec.endpointKind() == EndpointKind.CROSS_TENANT_PROBE
                                        ? conclusiveProbesByDistrict : successfulByDistrict).incrementAndGet(d);
                            }
                        }
                    });
                }
            } // close() waits for every user; that also publishes their writes to this thread
        }

        java.util.Map<String, Long> perDistrict(java.util.concurrent.atomic.AtomicLongArray counts) {
            java.util.Map<String, Long> out = new java.util.LinkedHashMap<>();
            for (SyntheticDistrictPlan.SyntheticDistrict d : plan.districts()) {
                out.put(d.slug(), counts.get(d.districtNumber() - 1));
            }
            return out;
        }

        /**
         * The probe's positive control: asks the student's own district for the same path, which must
         * get a 2xx that is also one of the student record's expected statuses. Untimed, but leak-checked. Returns why it failed,
         * or {@code null} when the control succeeded.
         */
        private String sendControl(SyntheticDistrictPlan.LoadRequestSpec probe) {
            probeControls.incrementAndGet();
            SyntheticDistrictPlan.SyntheticDistrict owner = plan.districtBySlug(probe.probedForeignDistrictSlug());
            SyntheticDistrictPlan.LoadRequestSpec control = new SyntheticDistrictPlan.LoadRequestSpec(
                    probe.sequence(), owner, EndpointKind.STUDENT_RECORD, EndpointKind.STUDENT_RECORD.method(),
                    probe.pathAndQuery(), null, null, null, -1L);
            String failure;
            try {
                Fetched response = fetch(buildRequest(control));
                String leak = verifier.check(control, response.statusCode(), response.headers(), response.body());
                if (leak != null) {
                    controlLeaks.incrementAndGet();
                    leakAbort.set(true);
                    diagnostics.add("LEAK", "[probe control] " + leak);
                    failure = "leaked";
                } else {
                    int status = response.statusCode();
                    LatencyHistogram.ErrorCategory error =
                            ResponseClassifier.classify(config, control, status, response.headers());
                    // a control must show the student exists: an expected status that is not 2xx (say a
                    // 404 someone allowed for student_record) never counts
                    if (response.tooLarge()) {
                        unscanned.incrementAndGet();
                        failure = "a body over " + config.maxBodyBytes() + " bytes";
                    } else if (error != null) {
                        if (error == LatencyHistogram.ErrorCategory.UNEXPECTED_ENCODING) {
                            unscanned.incrementAndGet();
                        }
                        failure = "HTTP " + status + " (" + error + ")";
                    } else if (status < 200 || status >= 300) {
                        failure = "HTTP " + status + " (not a 2xx)";
                    } else {
                        failure = null;
                    }
                }
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                failure = "interrupted";
            } catch (Exception transport) {
                failure = transport.getClass().getSimpleName();
            }
            if (failure != null) {
                probeControlFailures.incrementAndGet();
            }
            return failure;
        }

        /**
         * Sends a request and reads at most {@code maxBodyBytes + 1} bytes of the body, then stops reading,
         * so an enormous response can neither exhaust memory nor stall the leak scan. The whole exchange,
         * body included, must finish within the request timeout, or it is abandoned with a timeout.
         */
        private Fetched fetch(HttpRequest request) throws IOException, InterruptedException {
            int cap = config.maxBodyBytes();
            java.util.concurrent.CompletableFuture<HttpResponse<CappedBody>> future =
                    client.sendAsync(request, info -> new CappedBodySubscriber(cap));
            HttpResponse<CappedBody> response;
            try {
                response = future.get(config.requestTimeout().toNanos(), java.util.concurrent.TimeUnit.NANOSECONDS);
            } catch (java.util.concurrent.TimeoutException slow) {
                future.cancel(true);
                throw new HttpTimeoutException("no complete response within " + config.requestTimeout().toMillis() + " ms");
            } catch (java.util.concurrent.ExecutionException failed) {
                Throwable cause = failed.getCause() == null ? failed : failed.getCause();
                if (cause instanceof IOException io) {
                    throw io;
                }
                throw new IOException(cause);
            } catch (InterruptedException interrupted) {
                future.cancel(true);
                throw interrupted;
            }
            CappedBody body = response.body();
            return new Fetched(response.statusCode(), response.headers(), body.text(), body.tooLarge());
        }

        /** Sends one scheduled request; true when it succeeded cleanly (no error, no leak). */
        private boolean send(SyntheticDistrictPlan.LoadRequestSpec spec, String failedControl) {
            long start = System.nanoTime();
            try {
                HttpRequest request = buildRequest(spec);
                start = System.nanoTime();
                Fetched response = fetch(request);
                long latency = Math.max(1L, System.nanoTime() - start);
                int status = response.statusCode();

                // the part read so far is still leak-checked; an over-cap body is an error either way
                String leak = verifier.check(spec, status, response.headers(), response.body());
                LatencyHistogram.ErrorCategory error = leak != null ? null
                        : response.tooLarge() ? LatencyHistogram.ErrorCategory.BODY_TOO_LARGE
                        : ResponseClassifier.classify(config, spec, status, response.headers());
                if (leak == null && error == null && failedControl != null) {
                    error = LatencyHistogram.ErrorCategory.PROBE_INCONCLUSIVE;
                    diagnostics.add("PROBE_INCONCLUSIVE", "Probe inconclusive: " + spec.targetDistrict().slug() + " answered HTTP " + status
                            + " for student " + spec.probedForeignStudentId() + ", but the positive control asking "
                            + spec.probedForeignDistrictSlug() + " itself got " + failedControl);
                } else if (leak != null) {
                    leakAbort.set(true);
                    leaks.incrementAndGet();
                    diagnostics.add("LEAK", (overall == null ? "[warm-up] " : "") + leak);
                } else if (error != null) {
                    diagnostics.add(error.name(), (overall == null ? "[warm-up] " : "") + "HTTP " + status + " on " + spec.method()
                            + " " + spec.pathAndQuery() + " for " + spec.targetDistrict().slug());
                }
                if (error == LatencyHistogram.ErrorCategory.BODY_TOO_LARGE
                        || error == LatencyHistogram.ErrorCategory.UNEXPECTED_ENCODING) {
                    unscanned.incrementAndGet();
                }
                if (error != null) {
                    errors.incrementAndGet();
                    if (status >= 500) {
                        serverErrors.incrementAndGet();
                    }
                }
                if (overall != null) {
                    boolean timed = leak == null && countsTowardLatency(config, spec.endpointKind(), error, latency);
                    overall.record(latency, status, error, leak != null, timed);
                    perEndpoint.get(spec.endpointKind()).record(latency, status, error, leak != null, timed);
                }
                return leak == null && error == null;
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                recordFailure(spec, start, LatencyHistogram.ErrorCategory.TRANSPORT, interrupted);
            } catch (Exception failure) {
                recordFailure(spec, start, isTimeout(failure)
                        ? LatencyHistogram.ErrorCategory.TIMEOUT : LatencyHistogram.ErrorCategory.TRANSPORT, failure);
            }
            return false;
        }

        private void recordFailure(SyntheticDistrictPlan.LoadRequestSpec spec, long start,
                LatencyHistogram.ErrorCategory category, Exception failure) {
            long latency = Math.max(1L, System.nanoTime() - start);
            errors.incrementAndGet();
            if (overall != null) {
                boolean timed = countsTowardLatency(config, spec.endpointKind(), category, latency);
                overall.record(latency, 0, category, false, timed);
                perEndpoint.get(spec.endpointKind()).record(latency, 0, category, false, timed);
            }
            diagnostics.add(category.name(), (overall == null ? "[warm-up] " : "") + category + " on " + spec.method() + " "
                    + spec.pathAndQuery() + " for " + spec.targetDistrict().slug() + ": "
                    + failure.getClass().getSimpleName()
                    + (failure.getMessage() == null ? "" : " " + failure.getMessage()));
        }

        private HttpRequest buildRequest(SyntheticDistrictPlan.LoadRequestSpec spec) {
            URI target = resolve(config.baseUri(), spec, config.hostRoutingMode());
            HttpRequest.Builder builder = HttpRequest.newBuilder(target)
                    .timeout(config.requestTimeout())
                    .header("Accept", "application/json, text/html;q=0.9")
                    .header("Accept-Encoding", "identity")
                    .header("User-Agent", "hydrogen-loadtest/1.0");
            String hostname = spec.targetDistrict().hostname();
            switch (config.hostRoutingMode()) {
                case HOST_HEADER -> builder.header("Host", hostname);
                case X_FORWARDED_HOST -> builder.header("X-Forwarded-Host", hostname);
                case SUBDOMAIN_URI -> {
                    // the client derives Host from the rewritten URI
                }
            }
            // each district's own credential: a probe carries the asking district's, a control the owner's
            config.credentialsFor(spec.targetDistrict().hostname()).apply(builder, "POST".equals(spec.method()));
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

    /**
     * Bounded, redacted list of the first few problems seen: at most {@value #MAX_DIAGNOSTICS_PER_KIND}
     * per kind of problem, so a flood of one error cannot hide the first of another.
     */
    static final class Diagnostics {
        private final java.util.function.Supplier<? extends java.util.Collection<String>> secrets;
        private final List<String> messages = new ArrayList<>();
        private final java.util.Map<String, Integer> perKind = new java.util.HashMap<>();

        Diagnostics(java.util.function.Supplier<? extends java.util.Collection<String>> secrets) {
            this.secrets = secrets;
        }

        Diagnostics(CredentialProvider credentials) {
            this(credentials::currentSecrets);
        }

        synchronized void add(String kind, String message) {
            int seen = perKind.merge(kind, 1, Integer::sum);
            if (messages.size() < MAX_DIAGNOSTICS && seen <= MAX_DIAGNOSTICS_PER_KIND) {
                // redact against the secrets as they are now, not as they were when the run started
                messages.add(SecretRedactor.redact(message, secrets.get()));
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
