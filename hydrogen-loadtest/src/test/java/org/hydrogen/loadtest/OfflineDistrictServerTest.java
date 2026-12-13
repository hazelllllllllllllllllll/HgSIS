package org.hydrogen.loadtest;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import org.junit.jupiter.api.Test;

/** The offline stand-in routes like {@code DistrictRoutingFilter} in {@code hydrogen-web} on main. */
class OfflineDistrictServerTest {

    private static final SyntheticDistrictPlan PLAN = SyntheticDistrictPlan.generate(
            LoadTestConfig.builder().districtCount(3).totalStudents(600).build());

    private static HttpResponse<String> get(OfflineDistrictServer server, String host, String forwardedHost)
            throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(server.baseUri().resolve("/students"));
        if (host != null) {
            b.header("Host", host);
        }
        if (forwardedHost != null) {
            b.header("X-Forwarded-Host", forwardedHost);
        }
        try (HttpClient client = HttpClient.newHttpClient()) {
            return client.send(b.build(), HttpResponse.BodyHandlers.ofString());
        }
    }

    @Test
    void forwardedHostFromAnUntrustedPeerIsIgnored() throws Exception {
        try (OfflineDistrictServer server = new OfflineDistrictServer(PLAN)) {
            // the peer is 127.0.0.1, which nobody configured as a trusted proxy
            HttpResponse<String> spoofed = get(server, null, "district-02.localtest.me");
            assertThat(spoofed.statusCode()).isEqualTo(404);
            assertThat(spoofed.body()).contains("unknown district");
            HttpResponse<String> byHost = get(server, "district-01.localtest.me", "district-02.localtest.me");
            assertThat(byHost.statusCode()).isEqualTo(200);
            assertThat(byHost.body()).contains("TENANT_MARKER:district-01").doesNotContain("district-02");
        }
    }

    @Test
    void forwardedHostFromATrustedPeerWinsAndOnlyItsFirstValueCounts() throws Exception {
        try (OfflineDistrictServer server = new OfflineDistrictServer(PLAN).trustForwardedHostFrom("127.0.0.1")) {
            HttpResponse<String> r = get(server, "district-01.localtest.me", "District-02.LocalTest.Me., district-03.localtest.me");
            assertThat(r.statusCode()).isEqualTo(200);
            assertThat(r.body()).contains("TENANT_MARKER:district-02");
            // a blank forwarded host falls back to Host
            assertThat(get(server, "district-03.localtest.me", " ").body()).contains("TENANT_MARKER:district-03");
        }
    }

    @Test
    void hostIsNormalizedLikeTheRealFilter() throws Exception {
        try (OfflineDistrictServer server = new OfflineDistrictServer(PLAN)) {
            assertThat(get(server, "district-01.localtest.me.", null).body()).contains("TENANT_MARKER:district-01");
            assertThat(get(server, "DISTRICT-01.LOCALTEST.ME:8443", null).body()).contains("TENANT_MARKER:district-01");
            assertThat(get(server, "district-01.localtest.me.:80", null).body()).contains("TENANT_MARKER:district-01");
        }
    }
}
