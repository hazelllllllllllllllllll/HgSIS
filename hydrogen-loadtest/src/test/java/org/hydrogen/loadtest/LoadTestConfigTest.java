package org.hydrogen.loadtest;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.net.URI;
import java.time.Duration;
import java.util.List;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;

class LoadTestConfigTest {

    @Test
    void defaultsModelTheTwentyDistrictFiftyThousandStudentRushWithHostRouting() {
        LoadTestConfig c = LoadTestConfig.builder().build();
        assertThat(c.districtCount()).isEqualTo(20);
        assertThat(c.totalStudents()).isEqualTo(50_000);
        assertThat(c.hostRoutingMode()).isEqualTo(HostRoutingMode.HOST_HEADER);
        assertThat(c.failFastOnLeak()).isTrue();
        assertThat(c.maxErrorRate()).isZero();
        assertThat(c.credentials().kind()).isEqualTo(CredentialProvider.Kind.NONE);
        for (EndpointKind kind : EndpointKind.values()) {
            assertThat(c.p95BudgetMs(kind)).isEqualTo(kind.defaultP95BudgetMs());
            assertThat(c.p99BudgetMs(kind)).isEqualTo(kind.defaultP99BudgetMs());
            assertThat(c.pathTemplate(kind)).isEqualTo(kind == EndpointKind.CROSS_TENANT_PROBE
                    ? EndpointKind.STUDENT_RECORD.defaultPathTemplate() : kind.defaultPathTemplate());
        }
    }

    @Test
    void explicitHostnamesSetTheDistrictsAndAreCapped() {
        LoadTestConfig c = LoadTestConfig.builder()
                .districtHostnames(List.of("Wayne.example.test", "lincoln.example.test"))
                .build();
        assertThat(c.districtHostnames()).containsExactly("wayne.example.test", "lincoln.example.test");
        assertThat(c.districtCount()).isEqualTo(2);

        List<String> twentyOne = IntStream.rangeClosed(1, 21).mapToObj(i -> "d" + i + ".example.test").toList();
        assertThatThrownBy(() -> LoadTestConfig.builder().districtHostnames(twentyOne).build())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("between 1 and 20");
        assertThatThrownBy(() -> LoadTestConfig.builder().districtCount(21).build())
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> LoadTestConfig.builder().districtHostnames(List.of("a.test", "A.test")).build())
                .hasMessageContaining("duplicate");
        assertThatThrownBy(() -> LoadTestConfig.builder().districtHostnames(List.of("x.one.test", "x.two.test")).build())
                .hasMessageContaining("first label");
        assertThatThrownBy(() -> LoadTestConfig.builder().districtHostnames(List.of("bad host")).build())
                .hasMessageContaining("invalid district hostname");
    }

    @Test
    void rejectsNonsenseSettings() {
        assertThatThrownBy(() -> LoadTestConfig.builder(URI.create("ftp://x")).build()).hasMessageContaining("http");
        assertThatThrownBy(() -> LoadTestConfig.builder().concurrency(0).build()).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> LoadTestConfig.builder().measuredRequests(0).build()).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> LoadTestConfig.builder().maxDuration(Duration.ZERO).build()).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> LoadTestConfig.builder().maxErrorRate(1.5).build()).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> LoadTestConfig.builder().p99BudgetMs(EndpointKind.SMART_HOME, 0).build())
                .hasMessageContaining("p99");
        assertThatThrownBy(() -> LoadTestConfig.builder().pathTemplate(EndpointKind.SMART_HOME, "home").build())
                .hasMessageContaining("start with '/'");
        assertThatThrownBy(() -> LoadTestConfig.builder().totalStudents(5).districtCount(10).build())
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void toStringRedactsBearerTokensSessionCookiesAndUriSecrets() {
        String token = "h2sis_live_token_12345";
        LoadTestConfig bearer = LoadTestConfig.builder(URI.create("https://admin:hunter2@sis.example.test/app?token=" + token))
                .credentials(CredentialProvider.bearer(token))
                .build();
        assertThat(bearer.toString())
                .doesNotContain(token)
                .doesNotContain("hunter2")
                .contains("https://sis.example.test/app")
                .contains("bearer [REDACTED]");

        String cookie = "s3ss10n-c00kie-value";
        LoadTestConfig session = LoadTestConfig.builder()
                .credentials(CredentialProvider.sessionCookie("HYDROGEN_SESSION", cookie))
                .build();
        assertThat(session.toString()).doesNotContain(cookie).contains("cookie HYDROGEN_SESSION=[REDACTED]");
        assertThat(session.credentials().toString()).doesNotContain(cookie);
        assertThatThrownBy(() -> CredentialProvider.sessionCookie("bad name", "v")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> CredentialProvider.bearer("two\nlines")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void maxErrorRateMustStayStrictlyBelowOne() {
        assertThatThrownBy(() -> LoadTestConfig.builder().maxErrorRate(1.0).build())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("below 1.0");
        assertThat(LoadTestConfig.builder().maxErrorRate(0.99).build().maxErrorRate()).isEqualTo(0.99);
    }

    @Test
    void expectedOutcomesFollowTheRealRoutesAndCanBeOverridden() {
        LoadTestConfig c = LoadTestConfig.builder().build();
        assertThat(c.expectedStatuses(EndpointKind.QUICK_JUMP_SEARCH)).containsExactly(303);
        assertThat(c.expectedLocationPrefix(EndpointKind.QUICK_JUMP_SEARCH)).isEqualTo("/students");
        assertThat(c.pathTemplate(EndpointKind.SMART_HOME)).isEqualTo("/students");
        assertThat(c.expectedStatuses(EndpointKind.SMART_HOME)).containsExactly(200);
        assertThat(c.expectedStatuses(EndpointKind.STUDENT_RECORD)).containsExactly(200);
        assertThat(c.expectedStatuses(EndpointKind.CROSS_TENANT_PROBE)).containsExactlyInAnyOrder(403, 404);

        LoadTestConfig home = LoadTestConfig.builder()
                .pathTemplate(EndpointKind.SMART_HOME, "/home")
                .expectedStatuses(EndpointKind.SMART_HOME, java.util.Set.of(200, 304))
                .expectedLocationPrefix(EndpointKind.QUICK_JUMP_SEARCH, "/students/")
                .build();
        assertThat(home.expectedStatuses(EndpointKind.SMART_HOME)).containsExactlyInAnyOrder(200, 304);
        assertThat(home.expectedLocationPrefix(EndpointKind.QUICK_JUMP_SEARCH)).isEqualTo("/students/");
        assertThatThrownBy(() -> LoadTestConfig.builder().expectedStatuses(EndpointKind.SMART_HOME, java.util.Set.of()).build())
                .hasMessageContaining("smart_home");
        assertThatThrownBy(() -> LoadTestConfig.builder().expectedStatuses(EndpointKind.SMART_HOME, java.util.Set.of(99)).build())
                .hasMessageContaining("100");
    }

    @Test
    void concurrencyAndRequestCountsHaveSaneUpperBounds() {
        assertThat(LoadTestConfig.builder().concurrency(LoadTestConfig.MAX_CONCURRENCY).build().concurrency())
                .isEqualTo(LoadTestConfig.MAX_CONCURRENCY);
        assertThatThrownBy(() -> LoadTestConfig.builder().concurrency(LoadTestConfig.MAX_CONCURRENCY + 1).build())
                .hasMessageContaining("concurrency must be at most " + LoadTestConfig.MAX_CONCURRENCY);
        assertThatThrownBy(() -> LoadTestConfig.builder().measuredRequests(LoadTestConfig.MAX_MEASURED_REQUESTS + 1).build())
                .hasMessageContaining("measuredRequests must be at most");
        assertThatThrownBy(() -> LoadTestConfig.builder().warmupRequests(LoadTestConfig.MAX_WARMUP_REQUESTS + 1).build())
                .hasMessageContaining("warmupRequests must be at most");
    }

    @Test
    void errorStatusesCannotBeExpectedWithoutTheUnsafeFlag() {
        for (int status : new int[] {401, 403, 404, 405, 500, 503}) {
            assertThatThrownBy(() -> LoadTestConfig.builder()
                            .expectedStatuses(EndpointKind.SMART_HOME, java.util.Set.of(200, status)).build())
                    .as("status %d", status)
                    .hasMessageContaining("--unsafe-allow-expect-error-status");
        }
        LoadTestConfig unsafe = LoadTestConfig.builder()
                .expectedStatuses(EndpointKind.ATTENDANCE_SUBMIT, java.util.Set.of(404, 405))
                .allowExpectErrorStatus(true).build();
        assertThat(unsafe.expectedStatuses(EndpointKind.ATTENDANCE_SUBMIT)).containsExactlyInAnyOrder(404, 405);
        assertThat(LoadTestConfig.builder().expectedStatuses(EndpointKind.SMART_HOME, java.util.Set.of(200, 302))
                .build().expectedStatuses(EndpointKind.SMART_HOME)).contains(302);
        // the probe expects refusals, but never a server error, whatever the flag says
        assertThat(LoadTestConfig.builder().expectedStatuses(EndpointKind.CROSS_TENANT_PROBE, java.util.Set.of(404))
                .build().expectedStatuses(EndpointKind.CROSS_TENANT_PROBE)).containsExactly(404);
        assertThatThrownBy(() -> LoadTestConfig.builder().allowExpectErrorStatus(true)
                        .expectedStatuses(EndpointKind.CROSS_TENANT_PROBE, java.util.Set.of(404, 500)).build())
                .hasMessageContaining("cross_tenant_probe").hasMessageContaining("5xx");
    }

    @Test
    void measuredRequestsMustCoverEveryDistrictAndEndpoint() {
        assertThatThrownBy(() -> LoadTestConfig.builder().districtCount(20).measuredRequests(99).build())
                .hasMessageContaining("at least 100");
        assertThat(LoadTestConfig.builder().districtCount(20).measuredRequests(100).build().measuredRequests()).isEqualTo(100);
        assertThatThrownBy(() -> LoadTestConfig.builder().districtCount(1).totalStudents(100).measuredRequests(3).build())
                .hasMessageContaining("at least 4");
        assertThat(LoadTestConfig.minimumMeasuredRequests(2)).isEqualTo(10);
    }

    @Test
    void perDistrictCredentialsMustCoverEveryDistrictAndExcludeTheSharedOne() {
        CredentialProvider one = CredentialProvider.sessionCookie("HYDROGEN_SESSION", "a");
        assertThatThrownBy(() -> LoadTestConfig.builder().districtCount(2).totalStudents(400)
                        .districtCredentials(java.util.Map.of("district-01.localtest.me", one)).build())
                .hasMessageContaining("district-02.localtest.me");
        assertThatThrownBy(() -> LoadTestConfig.builder().districtCount(2).totalStudents(400)
                        .credentials(one)
                        .districtCredentials(java.util.Map.of("district-01.localtest.me", one, "district-02.localtest.me", one))
                        .build())
                .hasMessageContaining("either");
        LoadTestConfig c = LoadTestConfig.builder().districtCount(2).totalStudents(400)
                .districtCredentials(java.util.Map.of("district-01.localtest.me", one,
                        "district-02.localtest.me", CredentialProvider.sessionCookie("HYDROGEN_SESSION", "b")))
                .build();
        assertThat(c.credentialsFor("district-02.localtest.me").currentSecret()).isEqualTo("b");
        assertThat(c.allSecrets()).containsExactlyInAnyOrder("a", "b");
    }

    @Test
    void theResponseBodyCapIsBounded() {
        assertThat(LoadTestConfig.builder().build().maxBodyBytes()).isEqualTo(2 * 1024 * 1024);
        assertThatThrownBy(() -> LoadTestConfig.builder().maxBodyBytes(LoadTestConfig.MAX_BODY_BYTES_LIMIT + 1).build())
                .hasMessageContaining("maxBodyBytes must be between");
        assertThatThrownBy(() -> LoadTestConfig.builder().maxBodyBytes(10).build())
                .hasMessageContaining("maxBodyBytes must be between");
    }

    @Test
    void studentsTimeoutAndDurationHaveSaneMaximums() {
        assertThatThrownBy(() -> LoadTestConfig.builder().districtCount(2)
                        .totalStudents(2 * LoadTestConfig.MAX_STUDENTS_PER_DISTRICT + 1).build())
                .hasMessageContaining("totalStudents must be at most " + 2 * LoadTestConfig.MAX_STUDENTS_PER_DISTRICT);
        assertThatThrownBy(() -> LoadTestConfig.builder().requestTimeout(LoadTestConfig.MAX_REQUEST_TIMEOUT.plusMillis(1)).build())
                .hasMessageContaining("requestTimeout must be at most");
        assertThatThrownBy(() -> LoadTestConfig.builder().maxDuration(LoadTestConfig.MAX_DURATION.plusSeconds(1)).build())
                .hasMessageContaining("maxDuration must be at most");
    }
}
