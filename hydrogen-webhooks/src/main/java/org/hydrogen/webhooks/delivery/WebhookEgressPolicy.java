package org.hydrogen.webhooks.delivery;

import java.util.HashSet;
import java.util.Set;

/**
 * Which destinations a webhook may reach. {@link #production()} allows HTTPS on port 443 to public addresses only.
 *
 * <p>The sole relaxation is {@link #loopbackHttpForTests(int)}: it additionally permits plain {@code http} to a
 * <em>loopback</em> address on exactly one port, so a unit test can run a local server. It never relaxes anything
 * for private, link-local, metadata or other ranges, and no factory other than that one enables it.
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

    /** TEST ONLY. Allows {@code http://<loopback>:port}; everything else behaves as in production. */
    public static WebhookEgressPolicy loopbackHttpForTests(int port) {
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

    /** True only for the test-only loopback relaxation and only on its single port. */
    boolean isLoopbackTestTarget(int port) {
        return loopbackHttpTestPort != 0 && port == loopbackHttpTestPort;
    }

    boolean loopbackTestEnabled() {
        return loopbackHttpTestPort != 0;
    }

    @Override
    public String toString() {
        return "WebhookEgressPolicy[allowedPorts=" + allowedPorts
                + ", loopbackHttpTestPort=" + (loopbackHttpTestPort == 0 ? "off" : loopbackHttpTestPort) + "]";
    }
}
