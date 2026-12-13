package org.hydrogen.loadtest;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.http.HttpHeaders;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** Per-endpoint expected outcomes: status sets, redirect targets and the sign-in rule. */
class ResponseClassifierTest {

    private static final LoadTestConfig CONFIG = LoadTestConfig.builder().districtCount(2).totalStudents(400).build();
    private static final SyntheticDistrictPlan PLAN = SyntheticDistrictPlan.generate(CONFIG);

    private static SyntheticDistrictPlan.LoadRequestSpec spec(EndpointKind kind, String path) {
        return new SyntheticDistrictPlan.LoadRequestSpec(0, PLAN.districts().get(0), kind, kind.method(), path,
                null, null, null, -1L);
    }

    private static HttpHeaders location(String value) {
        return HttpHeaders.of(Map.of("Location", List.of(value)), (k, v) -> true);
    }

    private static HttpHeaders none() {
        return HttpHeaders.of(Map.of(), (k, v) -> true);
    }

    private static LatencyHistogram.ErrorCategory classify(LoadTestConfig config, EndpointKind kind, int status,
            HttpHeaders headers) {
        return ResponseClassifier.classify(config, spec(kind, "/quick-jump?q=Adams"), status, headers);
    }

    @Test
    void quickJumpExpectsASeeOtherToAStudentPageOnTheSameHost() {
        EndpointKind q = EndpointKind.QUICK_JUMP_SEARCH;
        assertThat(classify(CONFIG, q, 303, location("/students/1000001/record"))).isNull();
        assertThat(classify(CONFIG, q, 303, location("/students?q=Adams"))).isNull();
        assertThat(classify(CONFIG, q, 303, location("/students"))).isNull();
        assertThat(classify(CONFIG, q, 303, location("http://district-01.localtest.me/students/1/record"))).isNull();
        assertThat(classify(CONFIG, q, 303, location("HTTP://District-01.LocalTest.Me./students/1/record"))).isNull();

        assertThat(classify(CONFIG, q, 303, none())).isEqualTo(LatencyHistogram.ErrorCategory.BAD_REDIRECT);
        assertThat(classify(CONFIG, q, 303, location("/studentsx"))).isEqualTo(LatencyHistogram.ErrorCategory.BAD_REDIRECT);
        assertThat(classify(CONFIG, q, 303, location("/attendance"))).isEqualTo(LatencyHistogram.ErrorCategory.BAD_REDIRECT);
        assertThat(classify(CONFIG, q, 303, location("http://district-02.localtest.me/students/1")))
                .isEqualTo(LatencyHistogram.ErrorCategory.BAD_REDIRECT);
        assertThat(classify(CONFIG, q, 303, location("//evil.example/students/1")))
                .isEqualTo(LatencyHistogram.ErrorCategory.BAD_REDIRECT);
        assertThat(classify(CONFIG, q, 303, location("http://127.0.0.1:8080/students/1")))
                .isEqualTo(LatencyHistogram.ErrorCategory.BAD_REDIRECT);
        assertThat(classify(CONFIG, q, 303, location("::not a uri::")))
                .isEqualTo(LatencyHistogram.ErrorCategory.BAD_REDIRECT);
        // a 200 is not what quick-jump answers on main, so it is an error too
        assertThat(classify(CONFIG, q, 200, none())).isEqualTo(LatencyHistogram.ErrorCategory.UNEXPECTED_STATUS);
        assertThat(classify(CONFIG, q, 302, location("/students/1"))).isEqualTo(LatencyHistogram.ErrorCategory.UNEXPECTED_STATUS);
    }

    @Test
    void aRedirectToSignInIsAlwaysAnErrorEvenWhenTheStatusIsExpected() {
        LoadTestConfig expects302 = LoadTestConfig.builder().districtCount(2).totalStudents(400)
                .expectedStatuses(EndpointKind.SMART_HOME, Set.of(302))
                .expectedLocationPrefix(EndpointKind.SMART_HOME, "/")
                .build();
        assertThat(classify(expects302, EndpointKind.SMART_HOME, 302, location("/students"))).isNull();
        for (String target : List.of("/sign-in", "/sign-in?next=%2F", "/sign-in/email",
                "http://district-01.localtest.me/sign-in", "sign-in")) {
            assertThat(classify(expects302, EndpointKind.SMART_HOME, 302, location(target))).as(target)
                    .isEqualTo(LatencyHistogram.ErrorCategory.AUTH_REDIRECT);
            assertThat(classify(CONFIG, EndpointKind.QUICK_JUMP_SEARCH, 303, location(target))).as(target)
                    .isEqualTo(LatencyHistogram.ErrorCategory.AUTH_REDIRECT);
            assertThat(classify(CONFIG, EndpointKind.CROSS_TENANT_PROBE, 302, location(target))).as(target)
                    .isEqualTo(LatencyHistogram.ErrorCategory.AUTH_REDIRECT);
        }
    }

    @Test
    void statusesOutsideTheExpectedSetAreErrorsByRange() {
        assertThat(classify(CONFIG, EndpointKind.SMART_HOME, 200, none())).isNull();
        assertThat(classify(CONFIG, EndpointKind.SMART_HOME, 204, none()))
                .isEqualTo(LatencyHistogram.ErrorCategory.UNEXPECTED_STATUS);
        assertThat(classify(CONFIG, EndpointKind.SMART_HOME, 404, none())).isEqualTo(LatencyHistogram.ErrorCategory.HTTP_4XX);
        assertThat(classify(CONFIG, EndpointKind.SMART_HOME, 502, none())).isEqualTo(LatencyHistogram.ErrorCategory.HTTP_5XX);
        assertThat(classify(CONFIG, EndpointKind.CROSS_TENANT_PROBE, 404, none())).isNull();
        assertThat(classify(CONFIG, EndpointKind.CROSS_TENANT_PROBE, 403, none())).isNull();
        assertThat(classify(CONFIG, EndpointKind.CROSS_TENANT_PROBE, 500, none()))
                .isEqualTo(LatencyHistogram.ErrorCategory.UNEXPECTED_PROBE_STATUS);
    }

    @Test
    void redirectsAreJudgedRelativeToTheBaseUrlContextPath() {
        LoadTestConfig underApp = LoadTestConfig.builder(java.net.URI.create("http://127.0.0.1:8080/app/"))
                .districtCount(2).totalStudents(400).build();
        EndpointKind q = EndpointKind.QUICK_JUMP_SEARCH;
        assertThat(classify(underApp, q, 303, location("/app/students/1/record"))).isNull();
        assertThat(classify(underApp, q, 303, location("/app/students?q=Adams"))).isNull();
        assertThat(classify(underApp, q, 303, location("/app/sign-in"))).isEqualTo(LatencyHistogram.ErrorCategory.AUTH_REDIRECT);
        assertThat(classify(underApp, q, 303, location("/sign-in"))).isEqualTo(LatencyHistogram.ErrorCategory.AUTH_REDIRECT);
        assertThat(classify(underApp, q, 303, location("/app/attendance"))).isEqualTo(LatencyHistogram.ErrorCategory.BAD_REDIRECT);
        assertThat(classify(underApp, q, 303, location("/other/students/1"))).isEqualTo(LatencyHistogram.ErrorCategory.BAD_REDIRECT);
    }

    @Test
    void pathParametersAreStrippedBeforeTheSignInAndPrefixChecks() {
        EndpointKind q = EndpointKind.QUICK_JUMP_SEARCH;
        assertThat(classify(CONFIG, q, 303, location("/sign-in;jsessionid=ABC123")))
                .isEqualTo(LatencyHistogram.ErrorCategory.AUTH_REDIRECT);
        assertThat(classify(CONFIG, q, 303, location("/sign-in;x=1/email"))).isEqualTo(LatencyHistogram.ErrorCategory.AUTH_REDIRECT);
        assertThat(classify(CONFIG, q, 303, location("/students;jsessionid=ABC/1/record"))).isNull();
        assertThat(classify(CONFIG, q, 303, location("/studentsx;a=b"))).isEqualTo(LatencyHistogram.ErrorCategory.BAD_REDIRECT);
    }

    @Test
    void sameHostAlsoMeansTheSameSchemeAndPort() {
        EndpointKind q = EndpointKind.QUICK_JUMP_SEARCH;
        // host-header routing sends a port-less Host, so an absolute redirect uses the scheme's default port
        assertThat(classify(CONFIG, q, 303, location("http://district-01.localtest.me:80/students/1/record"))).isNull();
        assertThat(classify(CONFIG, q, 303, location("https://district-01.localtest.me/students/1/record")))
                .isEqualTo(LatencyHistogram.ErrorCategory.BAD_REDIRECT);
        assertThat(classify(CONFIG, q, 303, location("http://district-01.localtest.me:8443/students/1/record")))
                .isEqualTo(LatencyHistogram.ErrorCategory.BAD_REDIRECT);
        // subdomain routing keeps the base URL's port
        LoadTestConfig subdomain = LoadTestConfig.builder(java.net.URI.create("http://127.0.0.1:8080"))
                .districtCount(2).totalStudents(400).hostRoutingMode(HostRoutingMode.SUBDOMAIN_URI).build();
        assertThat(classify(subdomain, q, 303, location("http://district-01.localtest.me:8080/students"))).isNull();
        assertThat(classify(subdomain, q, 303, location("http://district-01.localtest.me/students")))
                .isEqualTo(LatencyHistogram.ErrorCategory.BAD_REDIRECT);
        assertThat(classify(subdomain, q, 303, location("/students"))).isNull();
    }

    @Test
    void dotSegmentsAreNormalizedBeforeTheSignInAndPrefixChecks() {
        EndpointKind q = EndpointKind.QUICK_JUMP_SEARCH;
        assertThat(classify(CONFIG, q, 303, location("/students/../sign-in"))).isEqualTo(LatencyHistogram.ErrorCategory.AUTH_REDIRECT);
        assertThat(classify(CONFIG, q, 303, location("/students/../attendance"))).isEqualTo(LatencyHistogram.ErrorCategory.BAD_REDIRECT);
        assertThat(classify(CONFIG, q, 303, location("/x/../students/./1/record"))).isNull();
    }
}
