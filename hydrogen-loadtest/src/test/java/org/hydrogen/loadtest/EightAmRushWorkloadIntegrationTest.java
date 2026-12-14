package org.hydrogen.loadtest;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.time.Duration;
import org.junit.jupiter.api.Test;

/** Runs the real virtual-thread workload against a live local multi-district {@code HttpServer}. */
class EightAmRushWorkloadIntegrationTest {

    /** Budgets loose enough that a busy CI machine never flakes the happy path. */
    private static LoadTestConfig.Builder generous(URI baseUri) {
        return LoadTestConfig.builder(baseUri)
                .districtCount(20)
                .totalStudents(50_000)
                .concurrency(64)
                .warmupRequests(100)
                .measuredRequests(2_000)
                .requireOwnMarker(true)
                .allP95BudgetsMs(5_000)
                .allP99BudgetsMs(10_000);
    }

    @Test
    void twentyDistrictRushRoutedByHostHeaderPassesWithNoErrorsOrLeaks() {
        LoadTestConfig config = generous(URI.create("http://127.0.0.1:1")).build();
        SyntheticDistrictPlan plan = SyntheticDistrictPlan.generate(config);
        try (OfflineDistrictServer server = new OfflineDistrictServer(plan)) {
            LoadTestConfig live = config.withBaseUri(server.baseUri());

            LoadRunResult result = new EightAmRushWorkload().run(live, plan);

            assertThat(result.verdict().violations()).isEmpty();
            assertThat(result.verdict().passed()).isTrue();
            assertThat(result.overall().totalRequests()).isEqualTo(2_000);
            assertThat(result.completion().successfulPerDistrict()).hasSize(20).allSatisfy((d, n) -> assertThat(n).isPositive());
            assertThat(result.completion().conclusiveProbesPerDistrict()).hasSize(20).allSatisfy((d, n) -> assertThat(n).isPositive());
            assertThat(result.overall().errorCount()).isZero();
            assertThat(result.overall().crossTenantLeakCount()).isZero();
            assertThat(result.completion().executedWarmup()).isEqualTo(100);
            assertThat(result.completion().executedMeasured()).isEqualTo(2_000);
            assertThat(result.overall().p50Nanos()).isPositive();
            assertThat(result.overall().p95Nanos()).isGreaterThanOrEqualTo(result.overall().p50Nanos());
            assertThat(result.overall().p99Nanos()).isGreaterThanOrEqualTo(result.overall().p95Nanos());
            for (EndpointKind kind : EndpointKind.values()) {
                assertThat(result.perEndpoint().get(kind).totalRequests()).as(kind.key()).isPositive();
            }
            // probes were refused with 404 by every district; quick-jump answered 303 like main; the rest 200
            assertThat(result.overall().statusCounts()).containsOnlyKeys(200, 303, 404);
            assertThat(result.perEndpoint().get(EndpointKind.QUICK_JUMP_SEARCH).statusCounts()).containsOnlyKeys(303);
            assertThat(result.perEndpoint().get(EndpointKind.CROSS_TENANT_PROBE).statusCounts()).containsOnlyKeys(404);
            // the server saw all 20 districts through the Host header alone
            assertThat(server.hostsSeen()).hasSize(20);
            // 100 warm-up + 2,000 measured + one untimed positive control per probe
            long probes = result.perEndpoint().get(EndpointKind.CROSS_TENANT_PROBE).totalRequests();
            assertThat(result.completion().probeControls()).isEqualTo(probes);
            assertThat(server.handledRequests()).isEqualTo(2_100 + probes);
        }
    }

    @Test
    void xForwardedHostModeAlsoRoutesEveryDistrict() {
        LoadTestConfig config = generous(URI.create("http://127.0.0.1:1"))
                .hostRoutingMode(HostRoutingMode.X_FORWARDED_HOST)
                .measuredRequests(300)
                .warmupRequests(0)
                .build();
        SyntheticDistrictPlan plan = SyntheticDistrictPlan.generate(config);
        // like DistrictRoutingFilter, the stand-in only honours X-Forwarded-Host from a trusted proxy
        try (OfflineDistrictServer server = new OfflineDistrictServer(plan).trustForwardedHostFrom("127.0.0.1")) {
            LoadRunResult result = new EightAmRushWorkload().run(config.withBaseUri(server.baseUri()), plan);
            assertThat(result.verdict().passed()).isTrue();
            assertThat(server.hostsSeen()).hasSize(20);
        }
        // without that trust the header is ignored, every request reaches no district, and the run fails
        try (OfflineDistrictServer server = new OfflineDistrictServer(plan)) {
            LoadRunResult result = new EightAmRushWorkload().run(config.withBaseUri(server.baseUri()), plan);
            assertThat(result.verdict().passed()).isFalse();
            assertThat(server.hostsSeen()).isEmpty();
        }
    }

    @Test
    void aSingleCrossDistrictLeakFailsClosedAndStopsTheRush() {
        LoadTestConfig config = generous(URI.create("http://127.0.0.1:1")).warmupRequests(0).build();
        SyntheticDistrictPlan plan = SyntheticDistrictPlan.generate(config);
        try (OfflineDistrictServer server = new OfflineDistrictServer(plan).injectCrossTenantLeak(true)) {
            LoadRunResult result = new EightAmRushWorkload().run(config.withBaseUri(server.baseUri()), plan);

            assertThat(result.verdict().passed()).isFalse();
            assertThat(result.verdict().leakDetected()).isTrue();
            assertThat(result.overall().crossTenantLeakCount()).isPositive();
            assertThat(result.completion().abortedOnLeak()).isTrue();
            assertThat(result.completion().executedMeasured()).isLessThan(2_000);
            assertThat(result.verdict().violations()).anyMatch(v -> v.startsWith("Cross-district leak"));
            assertThat(result.diagnostics()).anyMatch(d -> d.contains("sibling district") || d.contains("probe"));
        }
    }

    @Test
    void withoutFailFastEveryLeakIsCounted() {
        LoadTestConfig config = generous(URI.create("http://127.0.0.1:1"))
                .warmupRequests(0).measuredRequests(400).failFastOnLeak(false).build();
        SyntheticDistrictPlan plan = SyntheticDistrictPlan.generate(config);
        try (OfflineDistrictServer server = new OfflineDistrictServer(plan).injectCrossTenantLeak(true)) {
            LoadRunResult result = new EightAmRushWorkload().run(config.withBaseUri(server.baseUri()), plan);
            assertThat(result.completion().executedMeasured()).isEqualTo(400);
            assertThat(result.completion().abortedOnLeak()).isFalse();
            // every probe (400 / 20 = 20) is served a sibling's student
            assertThat(result.perEndpoint().get(EndpointKind.CROSS_TENANT_PROBE).crossTenantLeakCount()).isEqualTo(20);
            assertThat(result.verdict().passed()).isFalse();
        }
    }

    @Test
    void leaksDuringWarmUpAreCaughtEvenThoughWarmUpIsNotTimed() {
        // warm-up has no probes, but quick-jump in district-01 names a sibling while leaking
        LoadTestConfig config = generous(URI.create("http://127.0.0.1:1")).warmupRequests(1_000).measuredRequests(100).build();
        SyntheticDistrictPlan plan = SyntheticDistrictPlan.generate(config);
        try (OfflineDistrictServer server = new OfflineDistrictServer(plan).injectCrossTenantLeak(true)) {
            LoadRunResult result = new EightAmRushWorkload().run(config.withBaseUri(server.baseUri()), plan);
            assertThat(result.completion().warmupLeaks()).isPositive();
            assertThat(result.completion().executedMeasured()).isZero();
            assertThat(result.verdict().passed()).isFalse();
            assertThat(result.verdict().violations()).anyMatch(v -> v.contains("warm-up"));
        }
    }

    @Test
    void slowAttendanceSubmitBreachesItsBudgetWhileOtherEndpointsPass() {
        LoadTestConfig config = LoadTestConfig.builder(URI.create("http://127.0.0.1:1"))
                .districtCount(20)
                .totalStudents(10_000)
                .concurrency(64)
                .warmupRequests(0)
                .measuredRequests(200)
                .allP95BudgetsMs(2_000)
                .allP99BudgetsMs(4_000)
                .p95BudgetMs(EndpointKind.ATTENDANCE_SUBMIT, 50)
                .p99BudgetMs(EndpointKind.ATTENDANCE_SUBMIT, 100)
                .build();
        SyntheticDistrictPlan plan = SyntheticDistrictPlan.generate(config);
        try (OfflineDistrictServer server = new OfflineDistrictServer(plan).delay(EndpointKind.ATTENDANCE_SUBMIT, 150)) {
            LoadRunResult result = new EightAmRushWorkload().run(config.withBaseUri(server.baseUri()), plan);

            assertThat(result.verdict().passed()).isFalse();
            assertThat(result.verdict().leakDetected()).isFalse();
            assertThat(result.perEndpoint().get(EndpointKind.ATTENDANCE_SUBMIT).p95Ms()).isGreaterThanOrEqualTo(150.0);
            assertThat(result.verdict().violations())
                    .anyMatch(v -> v.startsWith("attendance_submit: p95"))
                    .anyMatch(v -> v.startsWith("attendance_submit: p99"))
                    .noneMatch(v -> v.startsWith("smart_home"));
        }
    }

    @Test
    void credentialsReachTheServerButNeverTheReport() {
        String token = "h2sis_live_secret_token_99887766";
        LoadTestConfig config = generous(URI.create("http://127.0.0.1:1"))
                .warmupRequests(0).measuredRequests(100)
                .credentials(CredentialProvider.bearer(token))
                .build();
        SyntheticDistrictPlan plan = SyntheticDistrictPlan.generate(config);
        try (OfflineDistrictServer server = new OfflineDistrictServer(plan)) {
            LoadRunResult result = new EightAmRushWorkload().run(config.withBaseUri(server.baseUri()), plan);
            assertThat(server.credentialsSeen()).containsExactly("Bearer " + token);
            assertThat(BenchmarkReportWriter.toJson(result)).doesNotContain(token).contains("bearer [REDACTED]");
            assertThat(BenchmarkReportWriter.toMarkdown(result)).doesNotContain(token);
        }

        String cookie = "c00kie-v4lue-abc";
        LoadTestConfig cookieConfig = generous(URI.create("http://127.0.0.1:1"))
                .warmupRequests(0).measuredRequests(100)
                .credentials(CredentialProvider.sessionCookie("HYDROGEN_SESSION", cookie))
                .build();
        try (OfflineDistrictServer server = new OfflineDistrictServer(plan)) {
            LoadRunResult result = new EightAmRushWorkload().run(cookieConfig.withBaseUri(server.baseUri()), plan);
            assertThat(server.credentialsSeen()).containsExactly("HYDROGEN_SESSION=" + cookie);
            assertThat(BenchmarkReportWriter.toJson(result)).doesNotContain(cookie);
        }
    }

    @Test
    void unreachableTargetIsRecordedAsTransportErrorsWithSecretsRedacted() {
        String token = "h2sis_live_secret_token_55554444";
        LoadTestConfig config = LoadTestConfig.builder(URI.create("http://admin:topSecretPass123@127.0.0.1:1?token=" + token))
                .districtCount(2)
                .totalStudents(300)
                .concurrency(4)
                .warmupRequests(0)
                .measuredRequests(10)
                .requestTimeout(Duration.ofSeconds(2))
                .credentials(CredentialProvider.bearer(token))
                .build();

        LoadRunResult result = new EightAmRushWorkload().run(config);

        assertThat(result.verdict().passed()).isFalse();
        assertThat(result.overall().errorCount()).isEqualTo(10);
        // a refused connection is TRANSPORT on most systems, but Windows can report it as a TIMEOUT
        assertThat(result.overall().errorBreakdown().keySet()).isNotEmpty().isSubsetOf("TRANSPORT", "TIMEOUT");
        assertThat(BenchmarkReportWriter.toMarkdown(result)).doesNotContain(token).doesNotContain("topSecretPass123");
        assertThat(BenchmarkReportWriter.toJson(result)).doesNotContain(token).doesNotContain("topSecretPass123");
    }

    @Test
    void bouncingEveryRequestToSignInFailsEvenWhenTheRedirectStatusIsExpected() {
        LoadTestConfig config = generous(URI.create("http://127.0.0.1:1"))
                .warmupRequests(0).measuredRequests(200).maxErrorRate(0.99)
                .expectedStatuses(EndpointKind.SMART_HOME, java.util.Set.of(302))
                .build();
        SyntheticDistrictPlan plan = SyntheticDistrictPlan.generate(config);
        try (OfflineDistrictServer server = new OfflineDistrictServer(plan).requireSignIn(true)) {
            LoadRunResult result = new EightAmRushWorkload().run(config.withBaseUri(server.baseUri()), plan);
            assertThat(result.verdict().passed()).isFalse();
            assertThat(result.perEndpoint().get(EndpointKind.SMART_HOME).errorBreakdown()).containsKey("AUTH_REDIRECT");
            assertThat(result.verdict().violations()).anyMatch(v -> v.startsWith("Every measured request failed"));
        }
    }

    @Test
    void allRequestsRefusedFailsWithTheLooseBudgetAndReportsFailedRequestLatency() {
        LoadTestConfig config = LoadTestConfig.builder(URI.create("http://127.0.0.1:1"))
                .districtCount(2).totalStudents(300).concurrency(4).warmupRequests(0).measuredRequests(20)
                .maxErrorRate(0.99).requestTimeout(Duration.ofSeconds(2)).build();
        LoadRunResult result = new EightAmRushWorkload().run(config);
        assertThat(result.verdict().passed()).isFalse();
        assertThat(result.overall().errorLatency().count()).isEqualTo(20);
        assertThat(result.overall().p95Nanos()).isZero();
        String md = BenchmarkReportWriter.toMarkdown(result);
        assertThat(md).contains("Failed-request latency");
        // no successful samples: latency is unknown, not zero
        assertThat(result.overall().latencySamples()).isZero();
        assertThat(md).contains("p50 n/a").doesNotContain("p95 0.00").contains("| n/a / ");
        assertThat(md).doesNotContain("OFFLINE STAND-IN");
        assertThat(result.verdict().evidence()).isEqualTo("LIVE");
    }

    @Test
    void aProbeRefusedOnlyBecauseTheStudentIsMissingEverywhereIsInconclusiveAndFails() {
        LoadTestConfig config = generous(URI.create("http://127.0.0.1:1"))
                .warmupRequests(0).measuredRequests(200).maxErrorRate(0.99).build();
        SyntheticDistrictPlan plan = SyntheticDistrictPlan.generate(config);
        try (OfflineDistrictServer server = new OfflineDistrictServer(plan).studentRecordsMissing(true)) {
            LoadRunResult result = new EightAmRushWorkload().run(config.withBaseUri(server.baseUri()), plan);
            LatencyHistogram.Snapshot probes = result.perEndpoint().get(EndpointKind.CROSS_TENANT_PROBE);
            assertThat(probes.statusCounts()).containsOnlyKeys(404);
            assertThat(probes.errorBreakdown()).containsEntry("PROBE_INCONCLUSIVE", probes.totalRequests());
            assertThat(result.completion().probeControls()).isEqualTo(probes.totalRequests());
            assertThat(result.completion().probeControlFailures()).isEqualTo(probes.totalRequests());
            assertThat(result.verdict().passed()).isFalse();
            assertThat(result.verdict().violations()).anyMatch(v -> v.contains("positive control"));
            assertThat(result.diagnostics()).anyMatch(d -> d.contains("inconclusive"));
        }
    }

    @Test
    void probeControlsFetchTheSameStudentFromItsOwnDistrictAndStayOutOfTheMeasurements() {
        LoadTestConfig config = generous(URI.create("http://127.0.0.1:1")).warmupRequests(0).measuredRequests(400).build();
        SyntheticDistrictPlan plan = SyntheticDistrictPlan.generate(config);
        try (OfflineDistrictServer server = new OfflineDistrictServer(plan)) {
            LoadRunResult result = new EightAmRushWorkload().run(config.withBaseUri(server.baseUri()), plan);
            assertThat(result.verdict().violations()).isEmpty();
            long probes = result.perEndpoint().get(EndpointKind.CROSS_TENANT_PROBE).totalRequests();
            assertThat(probes).isEqualTo(20);
            assertThat(result.completion().probeControls()).isEqualTo(probes);
            assertThat(result.completion().probeControlFailures()).isZero();
            assertThat(result.overall().totalRequests()).isEqualTo(400);
            assertThat(server.handledRequests()).isEqualTo(400 + probes);
        }
    }

    @Test
    void aServerErrorDuringWarmUpFailsTheRunAndIsCounted() {
        LoadTestConfig config = generous(URI.create("http://127.0.0.1:1")).warmupRequests(50).measuredRequests(200).build();
        SyntheticDistrictPlan plan = SyntheticDistrictPlan.generate(config);
        try (OfflineDistrictServer server = new OfflineDistrictServer(plan).failFirst(3)) {
            LoadRunResult result = new EightAmRushWorkload().run(config.withBaseUri(server.baseUri()), plan);
            assertThat(result.completion().warmupErrors()).isEqualTo(3);
            assertThat(result.completion().warmup5xx()).isEqualTo(3);
            assertThat(result.overall().errorCount()).isZero();
            assertThat(result.verdict().passed()).isFalse();
            assertThat(BenchmarkReportWriter.toMarkdown(result)).contains("warm-up 50/50 (3 failed, 3 with 5xx)");
        }
    }

    @Test
    void compressedResponsesAreErrorsBecauseTheyCannotBeLeakChecked() {
        LoadTestConfig config = generous(URI.create("http://127.0.0.1:1")).warmupRequests(0).measuredRequests(100)
                .maxErrorRate(0.99).build();
        SyntheticDistrictPlan plan = SyntheticDistrictPlan.generate(config);
        try (OfflineDistrictServer server = new OfflineDistrictServer(plan).contentEncoding("gzip")) {
            LoadRunResult result = new EightAmRushWorkload().run(config.withBaseUri(server.baseUri()), plan);
            assertThat(result.overall().errorBreakdown()).containsKey("UNEXPECTED_ENCODING");
            assertThat(result.verdict().passed()).isFalse();
            assertThat(server.acceptEncodingsSeen()).containsExactly("identity");
        }
        try (OfflineDistrictServer server = new OfflineDistrictServer(plan).contentEncoding("identity")) {
            LoadRunResult result = new EightAmRushWorkload().run(config.withBaseUri(server.baseUri()), plan);
            assertThat(result.verdict().violations()).isEmpty();
        }
    }

    @Test
    void theCsrfTokenGoesOnPostsOnlyAndNeverIntoTheReport() {
        String csrf = "csrf-masked-token-abc123";
        LoadTestConfig withToken = generous(URI.create("http://127.0.0.1:1")).warmupRequests(0).measuredRequests(200)
                .credentials(CredentialProvider.sessionCookie("HYDROGEN_SESSION", "sess-1").withCsrfToken("X-CSRF-TOKEN", () -> csrf))
                .build();
        SyntheticDistrictPlan plan = SyntheticDistrictPlan.generate(withToken);
        try (OfflineDistrictServer server = new OfflineDistrictServer(plan).requireCsrf(true)) {
            LoadRunResult result = new EightAmRushWorkload().run(withToken.withBaseUri(server.baseUri()), plan);
            assertThat(result.verdict().violations()).isEmpty();
            assertThat(server.csrfSeen()).containsExactly("POST " + csrf);
            assertThat(BenchmarkReportWriter.toJson(result)).doesNotContain(csrf).contains("csrf X-CSRF-TOKEN=[REDACTED]");
            assertThat(BenchmarkReportWriter.toMarkdown(result)).doesNotContain(csrf);
        }
        LoadTestConfig without = generous(URI.create("http://127.0.0.1:1")).warmupRequests(0).measuredRequests(200).build();
        try (OfflineDistrictServer server = new OfflineDistrictServer(plan).requireCsrf(true)) {
            LoadRunResult result = new EightAmRushWorkload().run(without.withBaseUri(server.baseUri()), plan);
            assertThat(result.perEndpoint().get(EndpointKind.ATTENDANCE_SUBMIT).statusCounts()).containsOnlyKeys(403);
            assertThat(result.verdict().passed()).isFalse();
        }
    }

    @Test
    void diagnosticsRedactTheSecretAsItIsWhenTheyAreWritten() {
        java.util.concurrent.atomic.AtomicReference<String> secret = new java.util.concurrent.atomic.AtomicReference<>("first-secret-1111");
        EightAmRushWorkload.Diagnostics diagnostics = new EightAmRushWorkload.Diagnostics(
                CredentialProvider.bearer(secret::get).withCsrfToken("X-CSRF-TOKEN", () -> "csrf-value-2222"));
        diagnostics.add("A", "saw first-secret-1111 and csrf-value-2222");
        secret.set("rotated-secret-3333");
        diagnostics.add("B", "saw rotated-secret-3333");
        assertThat(String.join("\n", diagnostics.snapshot()))
                .doesNotContain("first-secret-1111").doesNotContain("rotated-secret-3333").doesNotContain("csrf-value-2222");
    }

    @Test
    void aControlThatIsOnlyAllowedToBe404StillCannotProveIsolation() {
        // even if student_record is told 404 is fine, a control needs a 2xx to show the student exists
        LoadTestConfig config = generous(URI.create("http://127.0.0.1:1"))
                .warmupRequests(0).measuredRequests(200)
                .expectedStatuses(EndpointKind.STUDENT_RECORD, java.util.Set.of(200, 404)).allowExpectErrorStatus(true)
                .build();
        SyntheticDistrictPlan plan = SyntheticDistrictPlan.generate(config);
        try (OfflineDistrictServer server = new OfflineDistrictServer(plan).studentRecordsMissing(true)) {
            LoadRunResult result = new EightAmRushWorkload().run(config.withBaseUri(server.baseUri()), plan);
            LatencyHistogram.Snapshot probes = result.perEndpoint().get(EndpointKind.CROSS_TENANT_PROBE);
            assertThat(probes.errorBreakdown()).containsEntry("PROBE_INCONCLUSIVE", probes.totalRequests());
            assertThat(result.verdict().passed()).isFalse();
        }
    }

    private static java.util.Map<String, CredentialProvider> ownCookies(SyntheticDistrictPlan plan) {
        java.util.Map<String, CredentialProvider> creds = new java.util.LinkedHashMap<>();
        for (SyntheticDistrictPlan.SyntheticDistrict d : plan.districts()) {
            creds.put(d.hostname(), CredentialProvider.sessionCookie("HYDROGEN_SESSION", "sess-" + d.slug()));
        }
        return creds;
    }

    private static java.util.Map<String, String> expectedCookieHeaders(SyntheticDistrictPlan plan) {
        java.util.Map<String, String> cookies = new java.util.LinkedHashMap<>();
        for (SyntheticDistrictPlan.SyntheticDistrict d : plan.districts()) {
            cookies.put(d.hostname(), "HYDROGEN_SESSION=sess-" + d.slug());
        }
        return cookies;
    }

    @Test
    void eachDistrictGetsItsOwnCredentialIncludingProbesAndControls() {
        LoadTestConfig shape = LoadTestConfig.builder(URI.create("http://127.0.0.1:1"))
                .districtCount(3).totalStudents(900).concurrency(16).warmupRequests(0).measuredRequests(300)
                .allP95BudgetsMs(5_000).allP99BudgetsMs(10_000).build();
        SyntheticDistrictPlan plan = SyntheticDistrictPlan.generate(shape);
        LoadTestConfig config = LoadTestConfig.builder(URI.create("http://127.0.0.1:1"))
                .districtCount(3).totalStudents(900).concurrency(16).warmupRequests(0).measuredRequests(300)
                .allP95BudgetsMs(5_000).allP99BudgetsMs(10_000)
                .districtCredentials(ownCookies(plan)).build();
        // like DistrictSessionRepository: a session is anonymous on any other district's host
        try (OfflineDistrictServer server = new OfflineDistrictServer(plan).requireDistrictCookies(expectedCookieHeaders(plan))) {
            LoadRunResult result = new EightAmRushWorkload().run(config.withBaseUri(server.baseUri()), plan);
            assertThat(result.verdict().violations()).isEmpty();
            assertThat(result.completion().probeControlFailures()).isZero();
            for (SyntheticDistrictPlan.SyntheticDistrict d : plan.districts()) {
                assertThat(server.cookiesByHost().get(d.hostname())).containsExactly("HYDROGEN_SESSION=sess-" + d.slug());
            }
            String json = BenchmarkReportWriter.toJson(result);
            assertThat(json).doesNotContain("sess-district").contains("per-district");
        }
        // one shared cookie is anonymous in two of the three districts, so the run fails
        LoadTestConfig shared = LoadTestConfig.builder(URI.create("http://127.0.0.1:1"))
                .districtCount(3).totalStudents(900).concurrency(16).warmupRequests(0).measuredRequests(300)
                .allP95BudgetsMs(5_000).allP99BudgetsMs(10_000).maxErrorRate(0.9)
                .credentials(CredentialProvider.sessionCookie("HYDROGEN_SESSION", "sess-district-01")).build();
        try (OfflineDistrictServer server = new OfflineDistrictServer(plan).requireDistrictCookies(expectedCookieHeaders(plan))) {
            LoadRunResult result = new EightAmRushWorkload().run(shared.withBaseUri(server.baseUri()), plan);
            assertThat(result.verdict().passed()).isFalse();
            assertThat(result.overall().errorBreakdown()).containsKey("AUTH_REDIRECT");
        }
    }

    @Test
    void diagnosticsRedactEveryDistrictsSecrets() {
        SyntheticDistrictPlan plan = SyntheticDistrictPlan.generate(
                LoadTestConfig.builder().districtCount(2).totalStudents(400).build());
        java.util.Map<String, CredentialProvider> creds = new java.util.LinkedHashMap<>();
        creds.put("district-01.localtest.me", CredentialProvider.sessionCookie("HYDROGEN_SESSION", "cookie-one-111")
                .withCsrfToken("X-CSRF-TOKEN", () -> "csrf-one-222"));
        creds.put("district-02.localtest.me", CredentialProvider.sessionCookie("HYDROGEN_SESSION", "cookie-two-333"));
        LoadTestConfig config = LoadTestConfig.builder().districtCount(2).totalStudents(400).districtCredentials(creds).build();
        EightAmRushWorkload.Diagnostics diagnostics = new EightAmRushWorkload.Diagnostics(config::allSecrets);
        diagnostics.add("A", "cookie-one-111 csrf-one-222 cookie-two-333");
        assertThat(diagnostics.snapshot().get(0)).doesNotContain("cookie-one-111", "csrf-one-222", "cookie-two-333");
        assertThat(config.toString()).doesNotContain("cookie-one-111").doesNotContain("cookie-two-333");
        assertThat(plan.districts()).hasSize(2);
    }

    @Test
    void aBodyOverTheCapIsAnErrorAndIsNotReadInFull() {
        LoadTestConfig config = generous(URI.create("http://127.0.0.1:1")).warmupRequests(0).measuredRequests(100)
                .maxErrorRate(0.99).maxBodyBytes(4_096).build();
        SyntheticDistrictPlan plan = SyntheticDistrictPlan.generate(config);
        try (OfflineDistrictServer server = new OfflineDistrictServer(plan).bodyPadding(20_000)) {
            LoadRunResult result = new EightAmRushWorkload().run(config.withBaseUri(server.baseUri()), plan);
            assertThat(result.overall().errorBreakdown()).containsKey("BODY_TOO_LARGE");
            assertThat(result.verdict().passed()).isFalse();
        }
    }

    @Test
    void aDistrictThatFailsEveryRequestFailsEvenInsideTheErrorBudget() {
        LoadTestConfig config = generous(URI.create("http://127.0.0.1:1")).warmupRequests(0).measuredRequests(2_000)
                .maxErrorRate(0.06).build();
        SyntheticDistrictPlan plan = SyntheticDistrictPlan.generate(config);
        try (OfflineDistrictServer server = new OfflineDistrictServer(plan).failDistrict("district-07.localtest.me")) {
            LoadRunResult result = new EightAmRushWorkload().run(config.withBaseUri(server.baseUri()), plan);
            assertThat(result.verdict().passed()).isFalse();
            assertThat(result.completion().successfulPerDistrict()).containsEntry("district-07", 0L);
            assertThat(result.completion().conclusiveProbesPerDistrict()).containsEntry("district-07", 0L);
            assertThat(result.verdict().violations())
                    .anyMatch(v -> v.startsWith("district-07: no successful measured requests"))
                    .anyMatch(v -> v.startsWith("district-07: no conclusive probe"));
        }
    }

    @Test
    void aSiblingMarkerBeyondTheBodyCapFailsEvenWithAHalfErrorBudget() {
        LoadTestConfig config = generous(URI.create("http://127.0.0.1:1")).warmupRequests(0).measuredRequests(200)
                .maxErrorRate(0.5).build(); // default 2 MB cap
        SyntheticDistrictPlan plan = SyntheticDistrictPlan.generate(config);
        // Target SMART_HOME so the single oversized response always hits a measured 2xx request rather than
        // racing with untimed probe positive controls on GET /students/{id}/record.
        try (OfflineDistrictServer server = new OfflineDistrictServer(plan)
                .hideSiblingMarkerAfter(EndpointKind.SMART_HOME, 2_500_000, 1)) {
            LoadRunResult result = new EightAmRushWorkload().run(config.withBaseUri(server.baseUri()), plan);
            assertThat(result.overall().errorBreakdown()).containsEntry("BODY_TOO_LARGE", 1L);
            assertThat(result.verdict().passed()).isFalse();
            assertThat(result.verdict().violations()).anyMatch(v -> v.contains("could not be fully leak-checked"));
        }
    }

    @Test
    void aBodyThatStallsPastTheTimeoutIsATimeout() {
        LoadTestConfig config = LoadTestConfig.builder(URI.create("http://127.0.0.1:1"))
                .districtCount(2).totalStudents(400).concurrency(10).warmupRequests(0).measuredRequests(10)
                .requestTimeout(Duration.ofMillis(300)).maxErrorRate(0.99).build();
        SyntheticDistrictPlan plan = SyntheticDistrictPlan.generate(config);
        try (OfflineDistrictServer server = new OfflineDistrictServer(plan).stallBodyMillis(1_500)) {
            long start = System.nanoTime();
            LoadRunResult result = new EightAmRushWorkload().run(config.withBaseUri(server.baseUri()), plan);
            assertThat(result.overall().errorBreakdown()).containsKey("TIMEOUT").doesNotContainKey("TRANSPORT");
            assertThat(result.verdict().passed()).isFalse();
            assertThat((System.nanoTime() - start) / 1_000_000L).as("the stalled bodies were abandoned").isLessThan(1_500L);
        }
    }
}
