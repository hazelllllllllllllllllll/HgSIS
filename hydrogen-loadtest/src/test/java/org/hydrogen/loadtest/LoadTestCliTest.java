package org.hydrogen.loadtest;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

class LoadTestCliTest {

    private static final List<String> FAST_OFFLINE = List.of(
            "--offline", "--districts", "20", "--students", "50000", "--concurrency", "48",
            "--warmup", "50", "--requests", "600", "--p95-ms", "5000", "--p99-ms", "10000", "--require-own-marker");

    @TempDir
    Path tempDir;

    private record Run(int exit, String out, String err) {}

    private static Run run(List<String> args, Map<String, String> env) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int exit = LoadTestCli.run(args.toArray(String[]::new),
                new PrintStream(out, true, StandardCharsets.UTF_8),
                new PrintStream(err, true, StandardCharsets.UTF_8),
                env::get);
        return new Run(exit, out.toString(StandardCharsets.UTF_8), err.toString(StandardCharsets.UTF_8));
    }

    private static List<String> with(List<String> base, String... extra) {
        List<String> all = new ArrayList<>(base);
        all.addAll(List.of(extra));
        return all;
    }

    @Test
    void offlineRushPassesWithExitZeroAndWritesJsonAndMarkdown() throws Exception {
        Path json = tempDir.resolve("out/rush.json");
        Path md = tempDir.resolve("out/rush.md");

        Run r = run(with(FAST_OFFLINE, "--out-json", json.toString(), "--out-md", md.toString()), Map.of());

        assertThat(r.err()).isEmpty();
        assertThat(r.exit()).as(r.out()).isEqualTo(LoadTestCli.EXIT_OK);
        assertThat(r.out())
                .contains("SLO verdict:** PASS")
                .contains("Attendance Submit").contains("Quick-Jump Search").contains("Student Record")
                .contains("Smart Home").contains("Cross-District Probe")
                .contains("## JSON");

        JsonNode root = JsonMapper.builder().build().readTree(Files.readString(json));
        assertThat(root.path("verdict").path("passed").asBoolean()).isTrue();
        assertThat(root.path("overall").path("totalRequests").asLong()).isEqualTo(600);
        assertThat(root.path("overall").path("crossTenantLeakCount").asLong()).isZero();
        assertThat(root.path("completion").path("executedMeasured").asInt()).isEqualTo(600);
        assertThat(root.path("config").path("districtHostnames").size()).isEqualTo(20);
        assertThat(root.path("perEndpoint").path("ATTENDANCE_SUBMIT").path("p99Nanos").asLong()).isPositive();
        assertThat(Files.readString(md)).contains("| Endpoint |");
    }

    @Test
    void jsonFormatPrintsOnlyParseableJson() {
        Run r = run(with(FAST_OFFLINE, "--format", "json"), Map.of());
        assertThat(r.exit()).isZero();
        JsonNode root = JsonMapper.builder().build().readTree(r.out());
        assertThat(root.path("verdict").path("passed").asBoolean()).isTrue();
        assertThat(root.path("verdict").path("endpointResults").size()).isEqualTo(EndpointKind.values().length);
    }

    @Test
    void crossDistrictLeakExitsOne() {
        Run r = run(with(FAST_OFFLINE, "--offline-leak", "--format", "text"), Map.of());
        assertThat(r.exit()).isEqualTo(LoadTestCli.EXIT_SLO_FAILURE);
        assertThat(r.out()).contains("FAIL (cross-district leak)").contains("stopped at first leak");
    }

    @Test
    void slowEndpointExitsOne() {
        Run breach = run(List.of("--offline", "--districts", "20", "--students", "10000", "--concurrency", "48",
                "--warmup", "0", "--requests", "150", "--p95-ms", "smart_home=50", "--p99-ms", "smart_home=100",
                "--offline-delay", "smart_home=150", "--format", "text"), Map.of());
        assertThat(breach.exit()).isEqualTo(LoadTestCli.EXIT_SLO_FAILURE);
        assertThat(breach.out()).contains("smart_home: p95").contains("smart_home: p99");
    }

    @Test
    void credentialsComeOnlyFromTheEnvironmentAndAreRedacted() {
        String token = "env-bearer-secret-777";
        Run r = run(with(FAST_OFFLINE, "--bearer-token-env", "H2_TOKEN", "--requests", "100"),
                Map.of("H2_TOKEN", token));
        // --requests given twice is a usage error
        assertThat(r.exit()).isEqualTo(LoadTestCli.EXIT_USAGE_ERROR);

        Run ok = run(List.of("--offline", "--districts", "3", "--students", "900", "--warmup", "0", "--requests", "60",
                "--p95-ms", "5000", "--p99-ms", "10000", "--session-cookie-env", "H2_COOKIE",
                "--session-cookie-name", "HYDROGEN_SESSION"), Map.of("H2_COOKIE", token));
        assertThat(ok.exit()).as(ok.out() + ok.err()).isZero();
        assertThat(ok.out()).doesNotContain(token).contains("cookie HYDROGEN_SESSION=[REDACTED]");
    }

    static List<List<String>> usageErrors() {
        String twentyOneHosts = IntStream.rangeClosed(1, 21).mapToObj(i -> "d" + i + ".sis.test").collect(Collectors.joining(","));
        return List.of(
                List.of(),
                List.of("--districts", "20"),
                List.of("--base-url", "http://127.0.0.1:8080", "--unknown", "1"),
                List.of("--base-url", "http://127.0.0.1:8080", "--districts", "21"),
                List.of("--base-url", "http://127.0.0.1:8080", "--hosts", twentyOneHosts),
                List.of("--base-url", "http://127.0.0.1:8080", "--hosts", "a.test", "--districts", "1"),
                List.of("--base-url", "http://127.0.0.1:8080", "--concurrency", "zero"),
                List.of("--base-url", "http://127.0.0.1:8080", "--requests", "0"),
                List.of("--base-url", "http://127.0.0.1:8080", "--host-mode", "dns"),
                List.of("--base-url", "http://127.0.0.1:8080", "--p95-ms", "nope=5"),
                List.of("--base-url", "http://127.0.0.1:8080", "--format", "xml"),
                List.of("--base-url", "http://127.0.0.1:8080", "--p95-ms", "2000,"),
                List.of("--base-url", "ftp://127.0.0.1"),
                List.of("--base-url", "http://127.0.0.1:8080", "--offline"),
                List.of("--base-url", "http://127.0.0.1:8080", "--offline-leak"),
                List.of("--base-url", "http://127.0.0.1:8080", "--bearer-token-env", "MISSING_VAR"),
                List.of("--base-url", "http://127.0.0.1:8080", "--bearer-token-env", "A", "--session-cookie-env", "B"),
                List.of("--base-url", "http://127.0.0.1:8080", "--requests"),
                List.of("stray"));
    }

    @ParameterizedTest
    @MethodSource("usageErrors")
    void badUsageExitsTwo(List<String> args) {
        Run r = run(args, Map.of("A", "x", "B", "y"));
        assertThat(r.exit()).as("args %s -> %s", args, r.err()).isEqualTo(LoadTestCli.EXIT_USAGE_ERROR);
        assertThat(r.err()).startsWith("Usage error:");
        assertThat(r.out()).isEmpty();
    }

    @Test
    void inlineSecretFlagsAreRefusedWithoutEchoingTheSecret() {
        for (String flag : List.of("--token", "--bearer-token", "--password", "--cookie")) {
            Run r = run(List.of("--base-url", "http://127.0.0.1:8080", flag, "super-secret-jwt-value"), Map.of());
            assertThat(r.exit()).isEqualTo(LoadTestCli.EXIT_USAGE_ERROR);
            assertThat(r.err()).doesNotContain("super-secret-jwt-value").contains("env");
        }
    }

    @Test
    void helpExitsZero() {
        Run r = run(List.of("--help"), Map.of());
        assertThat(r.exit()).isZero();
        assertThat(r.out()).contains("Exit codes").contains("--hosts");
    }

    @Test
    void reviewersAllErrorRunIsRejectedAtOneAndFailsJustBelowIt() {
        Run atOne = run(List.of("--base-url", "http://127.0.0.1:1", "--districts", "2", "--students", "300",
                "--warmup", "0", "--requests", "20", "--max-error-rate", "1"), Map.of());
        assertThat(atOne.exit()).isEqualTo(LoadTestCli.EXIT_USAGE_ERROR);
        assertThat(atOne.err()).contains("below 1.0");

        Run below = run(List.of("--base-url", "http://127.0.0.1:1", "--districts", "2", "--students", "300",
                "--warmup", "0", "--requests", "20", "--max-error-rate", "0.99", "--timeout-ms", "2000",
                "--allow-synthetic-ids", "--format", "text"), Map.of());
        assertThat(below.exit()).isEqualTo(LoadTestCli.EXIT_SLO_FAILURE);
        assertThat(below.out()).contains("SLO verdict:** FAIL").contains("Every measured request failed");
    }

    @Test
    void expectedStatusesAndRedirectPrefixesCanBeOverriddenPerEndpoint() {
        Run r = run(with(FAST_OFFLINE, "--expect", "quick_jump_search=303/302", "--expect-location",
                "quick_jump_search=/students", "--format", "json"), Map.of());
        assertThat(r.exit()).as(r.err()).isZero();
        JsonNode root = JsonMapper.builder().build().readTree(r.out());
        assertThat(root.path("config").path("expectedStatuses").path("quick_jump_search").toString()).contains("302", "303");

        Run bad = run(List.of("--offline", "--expect", "smart_home=abc"), Map.of());
        assertThat(bad.exit()).isEqualTo(LoadTestCli.EXIT_USAGE_ERROR);
        Run wrongSignIn = run(List.of("--offline", "--expect", "smart_home=302", "--expect-location", "smart_home=nope"), Map.of());
        assertThat(wrongSignIn.exit()).isEqualTo(LoadTestCli.EXIT_USAGE_ERROR);
    }

    @Test
    void reviewersOneRequestSingleDistrictRunIsRefusedUpFront() {
        Run r = run(List.of("--offline", "--districts", "1", "--students", "100", "--warmup", "0", "--requests", "1",
                "--format", "text"), Map.of());
        assertThat(r.exit()).isEqualTo(LoadTestCli.EXIT_USAGE_ERROR);
        assertThat(r.err()).contains("at least 4");
    }

    @Test
    void tooFewRequestsToCoverEveryDistrictIsAUsageErrorNamingTheMinimum() {
        Run r = run(List.of("--offline", "--districts", "20", "--requests", "10"), Map.of());
        assertThat(r.exit()).isEqualTo(LoadTestCli.EXIT_USAGE_ERROR);
        assertThat(r.err()).contains("at least 100");
    }

    @Test
    void anOfflineSingleDistrictRunCanPassButWarns() {
        Run r = run(List.of("--offline", "--districts", "1", "--students", "200", "--warmup", "0", "--requests", "100",
                "--p95-ms", "5000", "--p99-ms", "10000", "--format", "text"), Map.of());
        assertThat(r.exit()).as(r.out()).isEqualTo(LoadTestCli.EXIT_OK);
        assertThat(r.out()).contains("isolation was not exercised");
        assertThat(r.err()).contains("isolation was not exercised");
    }

    @Test
    void reportsCarryTheSettingsThatShapedTheRun() {
        Run r = run(List.of("--offline", "--districts", "2", "--students", "400", "--warmup", "0", "--requests", "40",
                "--p95-ms", "5000", "--p99-ms", "10000", "--seed", "42", "--timeout-ms", "1500",
                "--path", "smart_home=/students", "--format", "both"), Map.of());
        assertThat(r.exit()).as(r.out() + r.err()).isZero();
        String json = r.out().substring(r.out().indexOf("## JSON") + "## JSON".length());
        JsonNode config = JsonMapper.builder().build().readTree(json).path("config");
        assertThat(config.path("seed").asLong()).isEqualTo(42);
        assertThat(config.path("requestTimeoutMillis").asLong()).isEqualTo(1500);
        assertThat(config.path("hostRoutingMode").asString()).isEqualTo("HOST_HEADER");
        assertThat(config.path("pathTemplates").path("cross_tenant_probe").asString()).isEqualTo("/students/{studentId}/record");
        assertThat(config.path("expectedStatuses").path("cross_tenant_probe").toString()).contains("403", "404");
        assertThat(config.path("studentIds").asString()).contains("synthetic");
        assertThat(r.out()).contains("Seed:** 42").contains("Request timeout:** 1500 ms")
                .contains("/students/{studentId}/record").contains("Student IDs:** synthetic");
    }

    @Test
    void studentIdsComeFromAFixtureFileAndLiveRunsWithoutOneAreWarned() throws Exception {
        Path ids = tempDir.resolve("ids.csv");
        Files.writeString(ids, "# host,studentId\nwayne.sis.test,1000001\noakland.sis.test, 2000001\n\n");
        Run live = run(List.of("--base-url", "http://127.0.0.1:1", "--hosts", "wayne.sis.test,oakland.sis.test",
                "--students", "400", "--warmup", "0", "--requests", "10", "--timeout-ms", "1000",
                "--student-ids", ids.toString(), "--format", "json"), Map.of());
        assertThat(live.exit()).isEqualTo(LoadTestCli.EXIT_SLO_FAILURE);
        assertThat(live.err()).doesNotContain("inconclusive");
        assertThat(JsonMapper.builder().build().readTree(live.out()).path("config").path("studentIds").asString())
                .contains("fixture").contains("2 ids");

        // a live multi-district run without real IDs is guaranteed to fail, so it is refused up front
        Run noFixture = run(List.of("--base-url", "http://127.0.0.1:1", "--districts", "2", "--students", "400",
                "--warmup", "0", "--requests", "10", "--timeout-ms", "1000", "--format", "json"), Map.of());
        assertThat(noFixture.exit()).isEqualTo(LoadTestCli.EXIT_USAGE_ERROR);
        assertThat(noFixture.err()).contains("--student-ids").contains("--allow-synthetic-ids");
        Run allowed = run(List.of("--base-url", "http://127.0.0.1:1", "--districts", "2", "--students", "400",
                "--warmup", "0", "--requests", "10", "--timeout-ms", "1000", "--allow-synthetic-ids", "--format", "json"),
                Map.of());
        assertThat(allowed.exit()).isEqualTo(LoadTestCli.EXIT_SLO_FAILURE);
        assertThat(allowed.err()).contains("Warning:").contains("synthetic student IDs").contains("inconclusive");

        Files.writeString(ids, "wayne.sis.test,abc\n");
        Run bad = run(List.of("--base-url", "http://127.0.0.1:1", "--hosts", "wayne.sis.test,oakland.sis.test",
                "--student-ids", ids.toString()), Map.of());
        assertThat(bad.exit()).isEqualTo(LoadTestCli.EXIT_USAGE_ERROR);
        Run missing = run(List.of("--base-url", "http://127.0.0.1:1", "--student-ids", tempDir.resolve("nope").toString()), Map.of());
        assertThat(missing.exit()).isEqualTo(LoadTestCli.EXIT_USAGE_ERROR);
        Run probePath = run(List.of("--offline", "--path", "cross_tenant_probe=/x/{studentId}"), Map.of());
        assertThat(probePath.exit()).isEqualTo(LoadTestCli.EXIT_USAGE_ERROR);
        assertThat(probePath.err()).contains("student_record");
    }

    @Test
    void offlineForwardedHostModeTrustsTheLoopbackProxyExplicitly() {
        Run r = run(List.of("--offline", "--districts", "3", "--students", "900", "--warmup", "0", "--requests", "60",
                "--p95-ms", "5000", "--p99-ms", "10000", "--host-mode", "x-forwarded-host", "--format", "text"), Map.of());
        assertThat(r.exit()).as(r.out() + r.err()).isZero();
    }

    @Test
    void runtimeIllegalStateExitsOneNotTwoAndIsRedacted() {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int exit = LoadTestCli.run(new String[] {"--base-url", "http://127.0.0.1:1", "--bearer-token-env", "T",
                        "--unsafe-shared-credential", "--allow-synthetic-ids"},
                new PrintStream(out, true, StandardCharsets.UTF_8), new PrintStream(err, true, StandardCharsets.UTF_8),
                Map.of("T", "tok-secret-9999")::get,
                config -> {
                    throw new IllegalStateException("client closed while sending tok-secret-9999");
                });
        assertThat(exit).isEqualTo(LoadTestCli.EXIT_SLO_FAILURE);
        assertThat(err.toString(StandardCharsets.UTF_8)).startsWith("Run failed:").doesNotContain("tok-secret-9999");
    }

    @Test
    void oversizedLoadIsAUsageErrorWithAClearMessage() {
        Run conc = run(List.of("--offline", "--concurrency", "1000000"), Map.of());
        assertThat(conc.exit()).isEqualTo(LoadTestCli.EXIT_USAGE_ERROR);
        assertThat(conc.err()).contains("concurrency must be at most");
        Run reqs = run(List.of("--offline", "--requests", "999999999"), Map.of());
        assertThat(reqs.exit()).isEqualTo(LoadTestCli.EXIT_USAGE_ERROR);
        assertThat(reqs.err()).contains("measuredRequests must be at most");
    }

    @Test
    void csrfTokenComesFromTheEnvironmentAndIsRedacted() {
        String csrf = "csrf-from-env-5555";
        Run r = run(List.of("--offline", "--districts", "3", "--students", "900", "--warmup", "0", "--requests", "60",
                "--p95-ms", "5000", "--p99-ms", "10000", "--session-cookie-env", "C", "--csrf-token-env", "X"),
                Map.of("C", "cookie-v", "X", csrf));
        assertThat(r.exit()).as(r.out() + r.err()).isZero();
        assertThat(r.out()).doesNotContain(csrf).contains("csrf X-CSRF-TOKEN=[REDACTED]");
        Run named = run(List.of("--offline", "--districts", "3", "--students", "900", "--warmup", "0", "--requests", "60",
                "--p95-ms", "5000", "--p99-ms", "10000", "--csrf-token-env", "X", "--csrf-header-name", "X-XSRF-TOKEN"),
                Map.of("X", csrf));
        assertThat(named.exit()).as(named.err()).isZero();
        assertThat(named.out()).contains("csrf X-XSRF-TOKEN=[REDACTED]");
        assertThat(run(List.of("--offline", "--csrf-header-name", "X-A"), Map.of()).exit()).isEqualTo(LoadTestCli.EXIT_USAGE_ERROR);
        assertThat(run(List.of("--offline", "--csrf-token", "abc"), Map.of()).exit()).isEqualTo(LoadTestCli.EXIT_USAGE_ERROR);
    }

    @Test
    void expectingAMissingRouteIsAUsageErrorUnlessExplicitlyUnsafe() {
        Run attendance = run(List.of("--offline", "--path", "attendance_submit=/nope", "--expect", "attendance_submit=404/405"),
                Map.of());
        assertThat(attendance.exit()).isEqualTo(LoadTestCli.EXIT_USAGE_ERROR);
        assertThat(attendance.err()).contains("--unsafe-allow-expect-error-status");
        Run home = run(List.of("--offline", "--path", "smart_home=/nope", "--expect", "smart_home=404"), Map.of());
        assertThat(home.exit()).isEqualTo(LoadTestCli.EXIT_USAGE_ERROR);

        Run unsafe = run(List.of("--offline", "--districts", "3", "--students", "900", "--warmup", "0", "--requests", "60",
                "--p95-ms", "5000", "--p99-ms", "10000", "--path", "smart_home=/nope", "--expect", "smart_home=404",
                "--unsafe-allow-expect-error-status", "--format", "text"), Map.of());
        assertThat(unsafe.out()).contains("UNSAFE");
        assertThat(unsafe.err()).contains("UNSAFE");
    }

    @Test
    void perDistrictCredentialsComeFromAFileOfEnvironmentVariableNames() throws Exception {
        Path creds = tempDir.resolve("creds.csv");
        Files.writeString(creds, "# host,cookie env,csrf env\n"
                + "district-01.localtest.me,C1,X1\ndistrict-02.localtest.me,C2,\ndistrict-03.localtest.me,C3,X3\n");
        Map<String, String> env = Map.of("C1", "cookie-1-secret", "C2", "cookie-2-secret", "C3", "cookie-3-secret",
                "X1", "csrf-1-secret", "X3", "csrf-3-secret");
        Run r = run(List.of("--offline", "--districts", "3", "--students", "900", "--warmup", "0", "--requests", "60",
                "--p95-ms", "5000", "--p99-ms", "10000", "--credentials", creds.toString()), env);
        assertThat(r.exit()).as(r.out() + r.err()).isZero();
        assertThat(r.out()).doesNotContain("cookie-1-secret", "cookie-2-secret", "cookie-3-secret", "csrf-1-secret")
                .contains("per-district");

        Run unset = run(List.of("--offline", "--districts", "3", "--students", "900", "--credentials", creds.toString()),
                Map.of("C1", "x", "X1", "y"));
        assertThat(unset.exit()).isEqualTo(LoadTestCli.EXIT_USAGE_ERROR);
        assertThat(unset.err()).contains("C2");
        Run both = run(List.of("--offline", "--districts", "3", "--students", "900", "--credentials", creds.toString(),
                "--session-cookie-env", "C1"), env);
        assertThat(both.exit()).isEqualTo(LoadTestCli.EXIT_USAGE_ERROR);
    }

    @Test
    void aSharedCredentialIsRefusedForLiveMultiDistrictRunsUnlessExplicitlyUnsafe() throws Exception {
        Path ids = tempDir.resolve("ids2.csv");
        Files.writeString(ids, "district-01.localtest.me,1000001\ndistrict-02.localtest.me,2000001\n");
        List<String> live = List.of("--base-url", "http://127.0.0.1:1", "--districts", "2", "--students", "400",
                "--warmup", "0", "--requests", "10", "--timeout-ms", "1000", "--student-ids", ids.toString(),
                "--session-cookie-env", "C", "--format", "json");
        Run refused = run(live, Map.of("C", "shared-cookie-777"));
        assertThat(refused.exit()).isEqualTo(LoadTestCli.EXIT_USAGE_ERROR);
        assertThat(refused.err()).contains("--credentials").contains("--unsafe-shared-credential")
                .doesNotContain("shared-cookie-777");
        Run unsafe = run(with(live, "--unsafe-shared-credential"), Map.of("C", "shared-cookie-777"));
        assertThat(unsafe.exit()).isEqualTo(LoadTestCli.EXIT_SLO_FAILURE);
        assertThat(unsafe.err()).contains("UNSAFE").doesNotContain("shared-cookie-777");
        // offline and single-district live runs may still share one credential
        assertThat(run(List.of("--offline", "--districts", "3", "--students", "900", "--warmup", "0", "--requests", "60",
                "--p95-ms", "5000", "--p99-ms", "10000", "--session-cookie-env", "C"), Map.of("C", "x")).exit()).isZero();
        Run single = run(List.of("--base-url", "http://127.0.0.1:1", "--districts", "1", "--students", "100",
                "--warmup", "0", "--requests", "4", "--timeout-ms", "1000", "--session-cookie-env", "C"), Map.of("C", "x"));
        assertThat(single.exit()).isEqualTo(LoadTestCli.EXIT_SLO_FAILURE);
    }

    @Test
    void theBodyCapCanBeSetWithinItsBounds() {
        assertThat(run(List.of("--offline", "--max-body-bytes", "999999999"), Map.of()).exit())
                .isEqualTo(LoadTestCli.EXIT_USAGE_ERROR);
        Run ok = run(with(FAST_OFFLINE, "--max-body-bytes", "65536", "--format", "json"), Map.of());
        assertThat(ok.exit()).as(ok.err()).isZero();
        assertThat(JsonMapper.builder().build().readTree(ok.out()).path("config").path("maxBodyBytes").asLong()).isEqualTo(65536);
    }

    @Test
    void anOfflinePassIsLabelledAsNotPilotEvidence() {
        Run text = run(with(FAST_OFFLINE, "--format", "text"), Map.of());
        assertThat(text.exit()).isZero();
        assertThat(text.out()).contains("SLO verdict:** PASS (OFFLINE STAND-IN, not pilot evidence)");
        Run json = run(with(FAST_OFFLINE, "--format", "json"), Map.of());
        assertThat(JsonMapper.builder().build().readTree(json.out()).path("verdict").path("evidence").asString())
                .isEqualTo("OFFLINE STAND-IN, not pilot evidence");
    }

    @Test
    void oversizedStudentsTimeoutOrDurationIsAUsageErrorNotAnOutOfMemory() {
        Run students = run(List.of("--offline", "--students", "2000000000"), Map.of());
        assertThat(students.exit()).isEqualTo(LoadTestCli.EXIT_USAGE_ERROR);
        assertThat(students.err()).contains("totalStudents must be at most");
        Run timeout = run(List.of("--offline", "--timeout-ms", "999999999"), Map.of());
        assertThat(timeout.exit()).isEqualTo(LoadTestCli.EXIT_USAGE_ERROR);
        assertThat(timeout.err()).contains("requestTimeout must be at most");
        Run duration = run(List.of("--offline", "--duration", "999999999"), Map.of());
        assertThat(duration.exit()).isEqualTo(LoadTestCli.EXIT_USAGE_ERROR);
        assertThat(duration.err()).contains("maxDuration must be at most");
    }

    @Test
    void aCredentialsEntryThatIsNotAnEnvironmentVariableNameIsRefusedWithoutEchoingIt() throws Exception {
        Path creds = tempDir.resolve("pasted.csv");
        Files.writeString(creds, "district-01.localtest.me,C1,\ndistrict-02.localtest.me,eyJhbGci.pasted-secret==,\n");
        Run r = run(List.of("--offline", "--districts", "2", "--students", "400", "--credentials", creds.toString()),
                Map.of("C1", "x"));
        assertThat(r.exit()).isEqualTo(LoadTestCli.EXIT_USAGE_ERROR);
        assertThat(r.err()).contains("line 2: not a valid environment variable name").doesNotContain("pasted-secret");
        Files.writeString(creds, "district-01.localtest.me,C1,1bad\n");
        Run csrf = run(List.of("--offline", "--districts", "2", "--students", "400", "--credentials", creds.toString()),
                Map.of("C1", "x"));
        assertThat(csrf.err()).contains("line 1: not a valid environment variable name").doesNotContain("1bad");
    }
}
