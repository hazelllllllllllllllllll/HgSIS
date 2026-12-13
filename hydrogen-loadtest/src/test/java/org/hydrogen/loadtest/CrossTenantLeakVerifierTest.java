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

    // ---- C1: a target name that prefixes or suffixes a sibling must not hide the sibling ----------

    private static SyntheticDistrictPlan namedPlan(String... hosts) {
        return SyntheticDistrictPlan.generate(LoadTestConfig.builder()
                .districtHostnames(List.of(hosts)).totalStudents(600).build());
    }

    @Test
    void siblingWhoseNameStartsWithTheTargetNameIsStillALeak() {
        SyntheticDistrictPlan plan = namedPlan("lincoln", "lincoln-park");
        CrossTenantLeakVerifier v = new CrossTenantLeakVerifier(plan, false);
        var lincoln = request(plan, 0, EndpointKind.SMART_HOME);
        var park = request(plan, 1, EndpointKind.SMART_HOME);
        assertThat(v.check(lincoln, 200, null, "TENANT_MARKER:lincoln-park")).contains("lincoln-park");
        // reverse direction: lincoln-park's own marker does not name lincoln
        assertThat(v.check(park, 200, null, "TENANT_MARKER:lincoln-park")).isNull();
        // the body also carries the target's own marker and host
        assertThat(v.check(lincoln, 200, null, "TENANT_MARKER:lincoln lincoln TENANT_MARKER:lincoln-park"))
                .contains("lincoln-park");
        assertThat(v.check(park, 200, null, "TENANT_MARKER:lincoln-park lincoln-park TENANT_MARKER:lincoln"))
                .contains("names sibling district lincoln ");
    }

    @Test
    void siblingHostnameThatEndsWithTheTargetHostnameIsStillALeak() {
        SyntheticDistrictPlan plan = namedPlan("d1.example", "xd1.example");
        CrossTenantLeakVerifier v = new CrossTenantLeakVerifier(plan, false);
        var d1 = request(plan, 0, EndpointKind.STUDENT_RECORD);
        var xd1 = request(plan, 1, EndpointKind.STUDENT_RECORD);
        assertThat(v.check(d1, 200, null, "https://xd1.example/students")).contains("xd1");
        assertThat(v.check(xd1, 200, null, "https://xd1.example/students")).isNull();
        assertThat(v.check(d1, 200, null, "TENANT_MARKER:d1 https://d1.example/ https://xd1.example/students"))
                .contains("xd1");
        assertThat(v.check(xd1, 200, null, "TENANT_MARKER:xd1 https://xd1.example/ https://d1.example/students"))
                .contains("sibling district d1 ");
        assertThat(v.check(d1, 200, headers(Map.of("Location", List.of("https://xd1.example/students/1/record"))), ""))
                .contains("Header").contains("xd1");
    }

    // ---- I1: case and encoding ---------------------------------------------------------------------

    @Test
    void siblingNamesAreMatchedWhateverTheirCase() {
        SyntheticDistrictPlan plan = namedPlan("lincoln.example", "lincoln-park.example");
        CrossTenantLeakVerifier v = new CrossTenantLeakVerifier(plan, false);
        var lincoln = request(plan, 0, EndpointKind.SMART_HOME);
        assertThat(v.check(lincoln, 200, null, "go to LINCOLN-PARK.example now")).contains("lincoln-park");
        assertThat(v.check(lincoln, 200, null, "<h1>Lincoln-Park</h1>")).contains("lincoln-park");
        assertThat(v.check(lincoln, 200, headers(Map.of("Location", List.of("https://Lincoln-Park.Example/x"))), ""))
                .contains("lincoln-park");

        CrossTenantLeakVerifier t = new CrossTenantLeakVerifier(TWELVE, false);
        var d1 = request(TWELVE, 0, EndpointKind.SMART_HOME);
        assertThat(t.check(d1, 200, null, "https://DISTRICT-02.LOCALTEST.ME/home")).contains("district-02");
        assertThat(t.check(d1, 200, null, "DISTRICT-02")).contains("district-02");
        assertThat(t.check(d1, 200, null, "District-01 only")).isNull();
    }

    @Test
    void encodedSiblingNamesAreDecodedBeforeMatching() {
        CrossTenantLeakVerifier v = new CrossTenantLeakVerifier(TWELVE, false);
        var d1 = request(TWELVE, 0, EndpointKind.SMART_HOME);
        assertThat(v.check(d1, 200, null, "plain district-02")).contains("district-02");
        assertThat(v.check(d1, 200, null, "<td>district&#45;02</td>")).contains("district-02");
        assertThat(v.check(d1, 200, null, "<td>district&#x2D;02</td>")).contains("district-02");
        assertThat(v.check(d1, 200, null, "<td>district&#x2d;02</td>")).contains("district-02");
        assertThat(v.check(d1, 200, null, "<td>district&hyphen;02</td>")).contains("district-02");
        assertThat(v.check(d1, 200, null, "<a href=\"https://district-02&period;localtest&period;me/\">")).contains("district-02");
        assertThat(v.check(d1, 200, null, "/search?q=district%2D02")).contains("district-02");
        assertThat(v.check(d1, 200, null, "/search?q=district%2d02")).contains("district-02");
        assertThat(v.check(d1, 200, null, "next=https%3A%2F%2Fdistrict-02.localtest.me%2F")).contains("district-02");
        assertThat(v.check(d1, 200, null, "{\"d\":\"district\\u002d02\"}")).contains("district-02");
        assertThat(v.check(d1, 200, null, "{\"d\":\"TENANT_MARKER\\u003adistrict\\u002D02\"}")).contains("district-02");
        assertThat(v.check(d1, 200, headers(Map.of("Location", List.of("/x?next=district%2D02"))), ""))
                .contains("Header").contains("district-02");
        // a stray % or & does not break decoding, and the target's own encoded name is clean
        assertThat(v.check(d1, 200, null, "100% done & district&#45;01 is fine %zz")).isNull();
    }

    @Test
    void hyphenAndUnderscoreAreWordCharactersSoLongerNamesAreDifferentTokens() {
        CrossTenantLeakVerifier v = new CrossTenantLeakVerifier(TWELVE, false);
        var d1 = request(TWELVE, 0, EndpointKind.SMART_HOME);
        assertThat(v.check(d1, 200, null, "district-02-high school")).isNull();
        assertThat(v.check(d1, 200, null, "district-02_high")).isNull();
        assertThat(v.check(d1, 200, null, "district-02.high")).contains("district-02");
    }

    @Test
    void aHugeRunOfAmpersandsScansInLinearTime() {
        CrossTenantLeakVerifier v = new CrossTenantLeakVerifier(TWELVE, false);
        var d1 = request(TWELVE, 0, EndpointKind.SMART_HOME);
        String body = "&".repeat(400 * 1024);
        v.check(d1, 200, null, body); // warm the JIT
        long start = System.nanoTime();
        assertThat(v.check(d1, 200, null, body)).isNull();
        long millis = (System.nanoTime() - start) / 1_000_000L;
        assertThat(millis).as("scan time for a 400 KB all-& body").isLessThan(2_000L); // the quadratic version took ~107 s
    }

    @Test
    void everyIntermediateDecodingPassIsScanned() {
        CrossTenantLeakVerifier v = new CrossTenantLeakVerifier(TWELVE, false);
        var d1 = request(TWELVE, 0, EndpointKind.SMART_HOME);
        // pass 1 gives "district-02%41" (a leak); pass 2 gives "district-02A", a different token
        assertThat(v.check(d1, 200, null, "district&#45;02%2541")).contains("district-02");
    }

    @Test
    void textStillChangingAfterEightDecodingPassesCannotBeLeakCheckedAndFailsClosed() {
        CrossTenantLeakVerifier v = new CrossTenantLeakVerifier(TWELVE, false);
        var d1 = request(TWELVE, 0, EndpointKind.SMART_HOME);
        String nested = "x%" + "25".repeat(9) + "41";
        assertThat(v.check(d1, 200, null, nested)).contains("cannot be leak-checked");
        assertThat(v.check(d1, 200, null, "x%" + "25".repeat(5) + "41")).isNull();
    }
}
