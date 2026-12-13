package org.hydrogen.webhooks.delivery;

import java.util.HashSet;
import java.util.Set;

/**
 * Which destinations a webhook may reach. {@link #production()} allows HTTPS on port 443 to public addresses only.
 *
 * <p>The sole relaxation is reachable only through the package-private {@link #withLoopbackHttpTestPort(int)}, which
 * the {@code testFixtures} source set wraps; nothing in the main jar exposes it. It permits plain {@code http} on
 * exactly one port to a host whose <em>every</em> answer is loopback, so a unit test can run a local server. It
 * never admits {@code https} to loopback, never admits a mixed loopback/public answer, and never relaxes anything for
 * private, link-local, metadata or other ranges.
 */
public final class WebhookEgressPolicy {

    private final Set<Integer> allowedPorts;
    private final int loopbackHttpTestPort;

    private WebhookEgressPolicy(Set<Integer> allowedPorts, int loopbackHttpTestPort) {
        this.allowedPorts = Set.copyOf(allowedPorts);
        this.loopbackHttpTestPort = loopbackHttpTestPort;
    }

    public static WebhookEgressPolicy production() {
        return new WebhookEgressPolicy(Set.of(443), 0);
    }

    /** TEST ONLY, package-private: wrapped by {@code TestEgressPolicies} in testFixtures. */
    static WebhookEgressPolicy withLoopbackHttpTestPort(int port) {
        if (port < 1 || port > 65535) {
            throw new IllegalArgumentException("port out of range");
        }
        return new WebhookEgressPolicy(Set.of(443), port);
    }

    /** Production policy that additionally allows HTTPS on the given port (explicit allowlist entry). */
    public WebhookEgressPolicy withAllowedPort(int port) {
        if (port < 1 || port > 65535) {
            throw new IllegalArgumentException("port out of range");
        }
        Set<Integer> ports = new HashSet<>(allowedPorts);
        ports.add(port);
        return new WebhookEgressPolicy(ports, loopbackHttpTestPort);
    }

    boolean isAllowedPort(int port) {
        return allowedPorts.contains(port);
    }

    /** True only for plain {@code http} on the test-only loopback port; {@code https} never qualifies. */
    boolean admitsLoopbackHttp(int port) {
        return loopbackHttpTestPort != 0 && port == loopbackHttpTestPort;
    }

    @Override
    public String toString() {
        return "WebhookEgressPolicy[allowedPorts=" + allowedPorts
                + ", loopbackHttpTestPort=" + (loopbackHttpTestPort == 0 ? "off" : loopbackHttpTestPort) + "]";
    }
}
