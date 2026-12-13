package org.hydrogen.web.tenancy;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import org.hydrogen.core.tenant.TenantContext;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.tenancy.SingleTenantRegistry;
import org.hydrogen.db.tenancy.TenantRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

class DistrictRoutingFilterTest {

    private static final TenantDescriptor DISTRICT_A = tenant("district-a", "district-a.test");
    private static final TenantDescriptor DISTRICT_B = tenant("district-b", "district-b.test");

    private final RecordingRegistry registry = new RecordingRegistry(List.of(DISTRICT_A, DISTRICT_B));
    private final RecordingChain chain = new RecordingChain();

    @AfterEach
    void clearMdc() {
        MDC.clear();
    }

    // ---- the four pinned cases -------------------------------------------------------------

    @Test
    void unknownHostReturns404WithoutTouchingDb() throws Exception {
        MockHttpServletResponse response = run(filter(), request("evil.example.com", "198.51.100.1"));

        assertThat(response.getStatus()).isEqualTo(404);
        assertThat(chain.calls).isZero();
    }

    @Test
    void spoofedXForwardedHostFromUntrustedIpIsIgnored() throws Exception {
        DistrictRoutingFilter filter = new DistrictRoutingFilter(registry, new TrustedProxyMatcher(List.of("127.0.0.1/32")));
        MockHttpServletRequest request = request("unknown.test", "203.0.113.9");
        request.addHeader("X-Forwarded-Host", "district-a.test");

        MockHttpServletResponse response = run(filter, request);

        assertThat(response.getStatus()).isEqualTo(404);
        assertThat(chain.calls).isZero();
        assertThat(registry.hostsLookedUp).containsExactly("unknown.test");
    }

    @Test
    void xForwardedHostFromTrustedArrLoopbackResolvesTenant() throws Exception {
        DistrictRoutingFilter filter = new DistrictRoutingFilter(registry, new TrustedProxyMatcher(List.of("127.0.0.1/32")));
        MockHttpServletRequest request = request("internal-arr", "127.0.0.1");
        request.addHeader("X-Forwarded-Host", "district-a.test:443");

        MockHttpServletResponse response = run(filter, request);

        assertThat(response.getStatus()).isEqualTo(200);
        assertThat(chain.calls).isEqualTo(1);
        assertThat(chain.tenantSlug).isEqualTo("district-a");
        assertThat(chain.mdcDistrict).isEqualTo("district-a");
        assertThat(MDC.get("district")).isNull();
    }

    @Test
    void singleModeAllowsConfiguredFallbackHost() throws Exception {
        TenantDescriptor only = tenant("only", "sis.example.org");
        DistrictRoutingFilter filter = new DistrictRoutingFilter(new SingleTenantRegistry(only), new TrustedProxyMatcher(List.of()));

        MockHttpServletResponse response = run(filter, request("SIS.Example.org:8443", "198.51.100.1"));

        assertThat(response.getStatus()).isEqualTo(200);
        assertThat(chain.tenantSlug).isEqualTo("only");
        assertThat(chain.mdcDistrict).isEqualTo("only");
    }

    // ---- edge cases ------------------------------------------------------------------------

    @Test
    void stripsPortAndLowercasesHost() throws Exception {
        run(filter(), request("District-A.TEST:8080", "198.51.100.1"));

        assertThat(chain.tenantSlug).isEqualTo("district-a");
        assertThat(registry.hostsLookedUp).containsExactly("district-a.test");
    }

    @Test
    void stripsBracketedIpv6HostAndPort() throws Exception {
        run(filter(), request("[::1]:8080", "198.51.100.1"));

        assertThat(registry.hostsLookedUp).containsExactly("::1");
    }

    @Test
    void bareIpv6HostIsNotMangledAsHostPort() throws Exception {
        run(filter(), request("::1", "198.51.100.1"));

        assertThat(registry.hostsLookedUp).containsExactly("::1");
    }

    @Test
    void takesFirstOfCommaSeparatedForwardedHostsFromTrustedProxy() throws Exception {
        DistrictRoutingFilter filter = new DistrictRoutingFilter(registry, new TrustedProxyMatcher(List.of("10.0.0.0/8")));
        MockHttpServletRequest request = request("internal", "10.1.2.3");
        request.addHeader("X-Forwarded-Host", "  District-B.test:443 , proxy.internal");

        run(filter, request);

        assertThat(chain.tenantSlug).isEqualTo("district-b");
    }

    @Test
    void trustedProxyWithoutForwardedHostFallsBackToHostHeader() throws Exception {
        DistrictRoutingFilter filter = new DistrictRoutingFilter(registry, new TrustedProxyMatcher(List.of("127.0.0.1/32")));

        run(filter, request("district-a.test", "127.0.0.1"));

        assertThat(chain.tenantSlug).isEqualTo("district-a");
    }

    @Test
    void trailingDotInHostIsIgnored() throws Exception {
        run(filter(), request("district-a.test.", "198.51.100.1"));

        assertThat(chain.tenantSlug).isEqualTo("district-a");
    }

    @Test
    void missingHostReturns404() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/");
        request.setRemoteAddr("198.51.100.1");

        MockHttpServletResponse response = run(filter(), request);

        assertThat(response.getStatus()).isEqualTo(404);
        assertThat(chain.calls).isZero();
    }

    @Test
    void healthzPassesThroughWithoutTenantHost() throws Exception {
        MockHttpServletRequest request = request("evil.example.com", "198.51.100.1");
        request.setRequestURI("/healthz");

        MockHttpServletResponse response = run(filter(), request);

        assertThat(response.getStatus()).isEqualTo(200);
        assertThat(chain.calls).isEqualTo(1);
        assertThat(chain.tenantSlug).isNull();
        assertThat(registry.hostsLookedUp).isEmpty();
    }

    @Test
    void healthzSubpathIsNotExempt() throws Exception {
        MockHttpServletRequest request = request("evil.example.com", "198.51.100.1");
        request.setRequestURI("/healthz/extra");

        assertThat(run(filter(), request).getStatus()).isEqualTo(404);
    }

    @Test
    void tenantIsUnboundAndMdcClearedAfterRequest() throws Exception {
        run(filter(), request("district-a.test", "198.51.100.1"));

        assertThat(TenantContext.current()).isEmpty();
        assertThat(MDC.get("district")).isNull();
    }

    @Test
    void mdcClearedAndRuntimeExceptionRethrownWhenChainFails() {
        chain.failure = new IllegalStateException("boom");

        assertThatThrownBy(() -> run(filter(), request("district-a.test", "198.51.100.1")))
                .isSameAs(chain.failure);

        assertThat(MDC.get("district")).isNull();
        assertThat(TenantContext.current()).isEmpty();
    }

    @Test
    void servletAndIoExceptionsAreRethrownUnchanged() {
        chain.failure = new ServletException("servlet");
        assertThatThrownBy(() -> run(filter(), request("district-a.test", "198.51.100.1")))
                .isSameAs(chain.failure);

        chain.failure = new IOException("io");
        assertThatThrownBy(() -> run(filter(), request("district-a.test", "198.51.100.1")))
                .isSameAs(chain.failure);

        assertThat(MDC.get("district")).isNull();
    }

    // ---- helpers ---------------------------------------------------------------------------

    // ---- the first-run wizard path, open only while setup is enabled ---------------------------

    @Test
    void setupPathsAreRoutedLikeAnyOtherPathWhenSetupIsNotEnabled() throws Exception {
        for (String path : List.of("/setup", "/setup/test-db", "/setup/initialize")) {
            MockHttpServletRequest request = request("evil.example.com", "198.51.100.1");
            request.setRequestURI(path);

            assertThat(run(filter(), request).getStatus()).as(path).isEqualTo(404);
        }
        assertThat(chain.calls).isZero();
    }

    @Test
    void theThreeSetupPathsPassWithNoDistrictBoundWhenSetupIsEnabled() throws Exception {
        for (String path : List.of("/setup", "/setup/test-db", "/setup/initialize")) {
            MockHttpServletRequest request = request("no-such-host.example", "198.51.100.1");
            request.setRequestURI(path);

            MockHttpServletResponse response = run(setupEnabledFilter(), request);

            assertThat(response.getStatus()).as(path).isEqualTo(200);
        }
        assertThat(chain.calls).isEqualTo(3);
        assertThat(chain.tenantSlug).as("no district is bound on a setup request").isNull();
        assertThat(registry.hostsLookedUp).as("the registry is never asked").isEmpty();
    }

    @Test
    void lookAlikesOfTheSetupPathsStillNeedADistrictWhenSetupIsEnabled() throws Exception {
        for (String path : List.of("/setup/", "/setupx", "/setup/other", "/setup/test-db/", "/setup/../students/1",
                "/setup/%2e%2e/students/1", "/setup;x=1", "/SETUP", "/setup/initialize/extra", "/students/setup")) {
            MockHttpServletRequest request = request("no-such-host.example", "198.51.100.1");
            request.setRequestURI(path);

            assertThat(run(setupEnabledFilter(), request).getStatus()).as(path).isEqualTo(404);
        }
        assertThat(chain.calls).isZero();
    }

    @Test
    void theSetupBypassDoesNotAffectNormalRoutingWhenSetupIsEnabled() throws Exception {
        MockHttpServletRequest request = request("district-a.test", "198.51.100.1");

        MockHttpServletResponse response = run(setupEnabledFilter(), request);

        assertThat(response.getStatus()).isEqualTo(200);
        assertThat(chain.tenantSlug).isEqualTo("district-a");
    }

    private DistrictRoutingFilter setupEnabledFilter() {
        return new DistrictRoutingFilter(registry, new TrustedProxyMatcher(List.of()), true);
    }

    private DistrictRoutingFilter filter() {
        return new DistrictRoutingFilter(registry, new TrustedProxyMatcher(List.of()));
    }

    private MockHttpServletResponse run(DistrictRoutingFilter filter, MockHttpServletRequest request) throws Exception {
        MockHttpServletResponse response = new MockHttpServletResponse();
        filter.doFilter(request, response, chain);
        return response;
    }

    private static MockHttpServletRequest request(String host, String remoteAddr) {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/students");
        request.addHeader("Host", host);
        request.setRemoteAddr(remoteAddr);
        return request;
    }

    private static TenantDescriptor tenant(String slug, String host) {
        return new TenantDescriptor(slug, slug, Set.of(host), "jdbc:sqlserver://localhost;databaseName=" + slug,
                null, "u", "p", null, null, TenantDescriptor.STATUS_ACTIVE);
    }

    private static final class RecordingChain implements FilterChain {
        int calls;
        String tenantSlug;
        String mdcDistrict;
        Exception failure;

        @Override
        public void doFilter(jakarta.servlet.ServletRequest request, jakarta.servlet.ServletResponse response)
                throws IOException, ServletException {
            calls++;
            tenantSlug = TenantContext.current().map(TenantDescriptor::slug).orElse(null);
            mdcDistrict = MDC.get("district");
            if (failure instanceof ServletException se) throw se;
            if (failure instanceof IOException io) throw io;
            if (failure instanceof RuntimeException re) throw re;
        }
    }

    private static final class RecordingRegistry implements TenantRegistry {
        final List<TenantDescriptor> tenants;
        final List<String> hostsLookedUp = new ArrayList<>();

        RecordingRegistry(List<TenantDescriptor> tenants) {
            this.tenants = tenants;
        }

        @Override
        public Optional<TenantDescriptor> findByHost(String normalizedHost) {
            hostsLookedUp.add(normalizedHost);
            return tenants.stream()
                    .filter(t -> t.hostnames().stream().anyMatch(h -> h.toLowerCase(Locale.ROOT).equals(normalizedHost)))
                    .findFirst();
        }

        @Override
        public Optional<TenantDescriptor> findBySlug(String slug) {
            return tenants.stream().filter(t -> t.slug().equals(slug)).findFirst();
        }

        @Override
        public List<TenantDescriptor> listActive() {
            return tenants;
        }
    }
}
