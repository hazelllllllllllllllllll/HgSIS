package org.hydrogen.loadtest;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.http.HttpHeaders;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class CrossTenantLeakVerifierTest {

    private static final SyntheticDistrictPlan TWELVE = SyntheticDistrictPlan.generate(
            LoadTestConfig.builder().districtCount(12).totalStudents(3_000).build());

    private static SyntheticDistrictPlan.LoadRequestSpec request(SyntheticDistrictPlan plan, int district, EndpointKind kind) {
        return new SyntheticDistrictPlan.LoadRequestSpec(
                0, plan.districts().get(district), kind, kind.method(), "/x", null, null, null, -1L);
    }

    private static HttpHeaders headers(Map<String, List<String>> map) {
        return HttpHeaders.of(map, (k, v) -> true);
    }

    @Test
    void ownMarkerOnlyIsClean() {
        CrossTenantLeakVerifier v = new CrossTenantLeakVerifier(TWELVE, true);
        var spec = request(TWELVE, 0, EndpointKind.SMART_HOME);
        assertThat(v.check(spec, 200, headers(Map.of()), "{\"district\":\"TENANT_MARKER:district-01\"}")).isNull();
    }

    @Test
    void siblingMarkerHostnameOrSlugInTheBodyIsALeak() {
        CrossTenantLeakVerifier v = new CrossTenantLeakVerifier(TWELVE, false);
        var spec = request(TWELVE, 0, EndpointKind.QUICK_JUMP_SEARCH);
        assertThat(v.check(spec, 200, null, "[\"TENANT_MARKER:district-07\"]")).contains("district-07");
        assertThat(v.check(spec, 200, null, "see https://district-12.localtest.me/students/1")).contains("district-12");
        assertThat(v.check(spec, 200, null, "<td>district-03</td>")).contains("district-03");
        // even an error page must not name a sibling
        assertThat(v.check(spec, 500, null, "boom in district-02")).contains("district-02");
    }

    @Test
    void siblingInAnyResponseHeaderIsALeak() {
        CrossTenantLeakVerifier v = new CrossTenantLeakVerifier(TWELVE, false);
        var spec = request(TWELVE, 4, EndpointKind.STUDENT_RECORD);
        String leak = v.check(spec, 200,
                headers(Map.of("Location", List.of("https://district-09.localtest.me/home"))), "{}");
        assertThat(leak).contains("Header").contains("district-09");
    }

    @Test
    void slugThatPrefixesAnotherSlugDoesNotMatchInsideIt() {
        // district-01 must not be read inside district-10 / district-11 / district-12
        CrossTenantLeakVerifier v = new CrossTenantLeakVerifier(TWELVE, false);
        var district10 = request(TWELVE, 9, EndpointKind.SMART_HOME);
        assertThat(v.check(district10, 200, null, "district-10 TENANT_MARKER:district-10 district-10.localtest.me")).isNull();

        SyntheticDistrictPlan named = SyntheticDistrictPlan.generate(LoadTestConfig.builder()
                .districtHostnames(List.of("lincoln.example.test", "lincoln-park.example.test", "east.lincoln.example"))
                .totalStudents(600)
                .build());
        CrossTenantLeakVerifier n = new CrossTenantLeakVerifier(named, true);
        var park = request(named, 1, EndpointKind.SMART_HOME);
        assertThat(n.check(park, 200, null, "Welcome to lincoln-park")).isNull();
        assertThat(n.check(park, 200, null, "Welcome to lincoln")).contains("lincoln");
        // the requested district's own hostname contains a sibling hostname; that is not a leak
        var east = request(named, 2, EndpointKind.SMART_HOME);
        assertThat(n.check(east, 200, null, "served by east.lincoln.example")).isNull();
        assertThat(n.check(east, 200, null, "served by east.lincoln.example and lincoln.example.test")).contains("lincoln");
    }

    @Test
    void detectionDoesNotDependOnSyntheticNaming() {
        SyntheticDistrictPlan named = SyntheticDistrictPlan.generate(LoadTestConfig.builder()
                .districtHostnames(List.of("wayne.sis.test", "oakland.sis.test"))
                .totalStudents(600)
                .build());
        CrossTenantLeakVerifier v = new CrossTenantLeakVerifier(named, false);
        assertThat(v.check(request(named, 0, EndpointKind.STUDENT_RECORD), 200, null, "{\"school\":\"oakland\"}"))
                .contains("oakland");
    }

    @Test
    void probeAnsweredWith2xxIsALeakButForbiddenOrNotFoundIsNot() {
        CrossTenantLeakVerifier v = new CrossTenantLeakVerifier(TWELVE, true);
        var probe = new SyntheticDistrictPlan.LoadRequestSpec(0, TWELVE.districts().get(0),
                EndpointKind.CROSS_TENANT_PROBE, "GET", "/students/5000001/record", null, null, "district-05", 5_000_001L);
        assertThat(v.check(probe, 200, null, "{\"district\":\"TENANT_MARKER:district-01\"}"))
                .contains("probe").contains("district-05");
        assertThat(v.check(probe, 404, null, "not found")).isNull();
        assertThat(v.check(probe, 403, null, "")).isNull();
    }

    @Test
    void requireOwnMarkerFailsSuccessfulBodiesThatCannotBeTiedToTheDistrict() {
        var spec = request(TWELVE, 2, EndpointKind.ATTENDANCE_SUBMIT);
        assertThat(new CrossTenantLeakVerifier(TWELVE, true).check(spec, 200, null, "{\"ok\":true}"))
                .contains("does not carry its own district marker");
        assertThat(new CrossTenantLeakVerifier(TWELVE, false).check(spec, 200, null, "{\"ok\":true}")).isNull();
        // non-2xx bodies are errors, not marker failures
        assertThat(new CrossTenantLeakVerifier(TWELVE, true).check(spec, 503, null, "")).isNull();
    }

    @Test
    void containsWordHonoursBoundaries() {
        assertThat(CrossTenantLeakVerifier.containsWord("a district-1 b", "district-1")).isTrue();
        assertThat(CrossTenantLeakVerifier.containsWord("district-10", "district-1")).isFalse();
        assertThat(CrossTenantLeakVerifier.containsWord("xdistrict-1", "district-1")).isFalse();
        assertThat(CrossTenantLeakVerifier.containsWord("district-1_x", "district-1")).isFalse();
        assertThat(CrossTenantLeakVerifier.containsWord("\"district-1\"", "district-1")).isTrue();
    }
}
