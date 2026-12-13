package org.hydrogen.webhooks.delivery;

/**
 * TEST ONLY. Lives in the {@code testFixtures} source set, so it is never compiled into the main jar; the main class
 * exposes the relaxation only through a package-private hook.
 */
public final class TestEgressPolicies {

    private TestEgressPolicies() {}

    /**
     * Production policy plus plain {@code http} on {@code port} to a host whose every answer is loopback. It never
     * admits {@code https} to loopback or a mixed loopback/public answer.
     */
    public static WebhookEgressPolicy loopbackHttpForTests(int port) {
        return WebhookEgressPolicy.withLoopbackHttpTestPort(port);
    }
}
