package org.hydrogen.webhooks.delivery;

import static org.assertj.core.api.Assertions.assertThat;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/**
 * Finding 1: the connection goes to the address the guard vetted. The JVM resolver is consulted exactly once per
 * delivery (by the guard), never again by the HTTP client.
 */
class DnsPinningTest {

    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-12-13T12:00:00Z"), ZoneOffset.UTC);
    private static final SigningSecret SECRET = SigningSecret.of("whsec_pinning-test-secret-0123456789abcdef");

    @Test
    void theHttpClientNeverResolvesTheHostnameAgain() throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        AtomicInteger hits = new AtomicInteger();
        server.createContext("/hook", exchange -> {
            hits.incrementAndGet();
            exchange.getRequestBody().readAllBytes();
            exchange.sendResponseHeaders(204, -1);
            exchange.close();
        });
        server.start();
        int port = server.getAddress().getPort();
        String host = "once.pinning.test";
        ScriptedResolverProvider.script(host, List.of(List.of(InetAddress.ofLiteral("127.0.0.1"))));
        try (HttpWebhookDispatcher dispatcher = new HttpWebhookDispatcher(
                new WebhookUrlGuard(TestEgressPolicies.loopbackHttpForTests(port), DnsResolver.system()), CLOCK,
                new HttpWebhookDispatcher.Config(Duration.ofSeconds(2), Duration.ofSeconds(2), Duration.ofSeconds(3)))) {
            DeliveryAttemptResult result = dispatcher.deliver(
                    new OutboundWebhook("http://" + host + ":" + port + "/hook", SECRET, "x.y", "d1", "{}"));
            assertThat(result.errorCode()).isEqualTo(DeliveryAttemptResult.ErrorCode.NONE);
            assertThat(hits).hasValue(1);
            assertThat(ScriptedResolverProvider.lookups(host)).as("JVM-level lookups of " + host).isEqualTo(1);
        } finally {
            server.stop(0);
        }
    }
}
