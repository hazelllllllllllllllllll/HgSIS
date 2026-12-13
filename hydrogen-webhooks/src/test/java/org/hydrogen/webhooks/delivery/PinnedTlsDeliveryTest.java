package org.hydrogen.webhooks.delivery;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.net.ConnectException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.Socket;
import java.net.UnknownHostException;
import java.nio.file.Path;
import java.security.KeyStore;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import javax.net.ssl.SSLContext;
import org.hydrogen.webhooks.delivery.DeliveryAttemptResult.ErrorCode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Finding 1: delivery over TLS is pinned to the vetted address, yet still sends SNI and verifies the certificate
 * against the URL's hostname. The guard runs with the production policy; a recording {@link Connector} carries the
 * vetted "public" address to a local TLS server and proves no other address was ever dialled.
 */
class PinnedTlsDeliveryTest {

    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-12-13T12:00:00Z"), ZoneOffset.UTC);
    private static final SigningSecret SECRET = SigningSecret.of("whsec_pinning-test-secret-0123456789abcdef");
    private static final InetAddress PUBLIC = InetAddress.ofLiteral("93.184.216.34");
    private static final InetAddress PUBLIC_V6 = InetAddress.ofLiteral("2606:4700:4700::1111");
    private static final InetAddress UNREACHABLE = InetAddress.ofLiteral("93.184.216.35");
    private static final HttpWebhookDispatcher.Config CONFIG =
            new HttpWebhookDispatcher.Config(Duration.ofSeconds(2), Duration.ofSeconds(2), Duration.ofSeconds(5));

    @TempDir
    static Path keys;
    private static KeyStore store;

    private TestServers.TlsServer server;
    private final List<InetSocketAddress> dialled = new CopyOnWriteArrayList<>();

    @BeforeAll
    static void certificate() throws Exception {
        store = TestServers.selfSignedKeyStore(keys, "hooks.pinning.test",
                "dns:hooks.pinning.test,dns:rebind.pinning.test,dns:failover.pinning.test,ip:93.184.216.34,ip:2606:4700:4700::1111");
    }

    @BeforeEach
    void start() throws Exception {
        server = new TestServers.TlsServer(TestServers.serverContext(store));
    }

    @AfterEach
    void stop() throws IOException {
        server.close();
    }

    /** Records every address dialled; vetted public addresses are carried to the local TLS server. */
    private Connector recordingConnector() {
        return (address, timeout) -> {
            dialled.add(address);
            InetAddress requested = address.getAddress();
            if (requested.equals(UNREACHABLE)) {
                throw new ConnectException("unreachable (simulated)");
            }
            if (!requested.equals(PUBLIC) && !requested.equals(PUBLIC_V6)) {
                throw new AssertionError("dialled an address the guard never vetted: " + address);
            }
            Socket socket = new Socket(Proxy.NO_PROXY);
            socket.connect(new InetSocketAddress(InetAddress.getLoopbackAddress(), server.port()), timeout);
            return socket;
        };
    }

    private HttpWebhookDispatcher dispatcher(DnsResolver resolver, SSLContext trust) {
        return new HttpWebhookDispatcher(new WebhookUrlGuard(WebhookEgressPolicy.production(), resolver), CLOCK, CONFIG,
                trust.getSocketFactory(), recordingConnector());
    }

    private static final DnsResolver DNS = host -> switch (host) {
        case "hooks.pinning.test", "evil.pinning.test" -> new InetAddress[] {PUBLIC};
        case "failover.pinning.test" -> new InetAddress[] {UNREACHABLE, PUBLIC};
        default -> throw new UnknownHostException(host);
    };

    private static OutboundWebhook hook(String url) {
        return new OutboundWebhook(url, SECRET, "student.updated", "dlv_1", "{\"id\":\"evt_1\"}");
    }

    @Test
    void sendsSniVerifiesTheHostnameAndDialsOnlyTheVettedAddress() throws Exception {
        try (HttpWebhookDispatcher d = dispatcher(DNS, TestServers.clientTrusting(store))) {
            DeliveryAttemptResult result = d.deliver(hook("https://hooks.pinning.test/hook?x=1"));
            assertThat(result.errorCode()).isEqualTo(ErrorCode.NONE);
            assertThat(result.httpStatus()).isEqualTo(204);
        }
        assertThat(server.sniHostNames()).containsExactly("hooks.pinning.test");
        assertThat(dialled).containsExactly(new InetSocketAddress(PUBLIC, 443));
        assertThat(server.requests).hasSize(1);
        String request = server.requests.getFirst();
        assertThat(request).startsWith("POST /hook?x=1 HTTP/1.1\r\n").contains("\r\nHost: hooks.pinning.test\r\n");
    }

    @Test
    void aCertificateForAnotherHostnameIsRefusedBeforeAnyRequestIsSent() throws Exception {
        try (HttpWebhookDispatcher d = dispatcher(DNS, TestServers.clientTrusting(store))) {
            DeliveryAttemptResult result = d.deliver(hook("https://evil.pinning.test/hook"));
            assertThat(result.errorCode()).isEqualTo(ErrorCode.TLS_FAILURE);
            assertThat(result.delivered()).isFalse();
        }
        assertThat(server.sniHostNames()).containsExactly("evil.pinning.test");
        assertThat(server.requests).isEmpty();
    }

    @Test
    void theDefaultTrustStoreRefusesASelfSignedCertificate() throws Exception {
        try (HttpWebhookDispatcher d = new HttpWebhookDispatcher(
                new WebhookUrlGuard(WebhookEgressPolicy.production(), DNS), CLOCK, CONFIG,
                HttpWebhookDispatcher.defaultTlsSocketFactory(), recordingConnector())) {
            assertThat(d.deliver(hook("https://hooks.pinning.test/hook")).errorCode()).isEqualTo(ErrorCode.TLS_FAILURE);
        }
        assertThat(server.requests).isEmpty();
    }

    @Test
    void ipLiteralUrlsVerifyTheIpSanAndSendNoSni() throws Exception {
        try (HttpWebhookDispatcher d = dispatcher(DNS, TestServers.clientTrusting(store))) {
            assertThat(d.deliver(hook("https://93.184.216.34/hook")).errorCode()).isEqualTo(ErrorCode.NONE);
            assertThat(d.deliver(hook("https://[2606:4700:4700::1111]/hook")).errorCode()).isEqualTo(ErrorCode.NONE);
        }
        assertThat(server.sniHostNames()).isEmpty();
        assertThat(server.requests.get(1)).contains("\r\nHost: [2606:4700:4700::1111]\r\n");
        assertThat(dialled).containsExactly(new InetSocketAddress(PUBLIC, 443), new InetSocketAddress(PUBLIC_V6, 443));
    }

    @Test
    void aResolverThatRebindsToLoopbackNeverGetsTheConnectionThere() throws Exception {
        AtomicInteger lookups = new AtomicInteger();
        DnsResolver rebinding = host -> lookups.incrementAndGet() == 1
                ? new InetAddress[] {PUBLIC}
                : new InetAddress[] {InetAddress.ofLiteral("127.0.0.1")};
        try (HttpWebhookDispatcher d = dispatcher(rebinding, TestServers.clientTrusting(store))) {
            assertThat(d.deliver(hook("https://rebind.pinning.test/hook")).errorCode()).isEqualTo(ErrorCode.NONE);
        }
        assertThat(lookups).as("resolver consulted once, by the guard").hasValue(1);
        assertThat(dialled).containsExactly(new InetSocketAddress(PUBLIC, 443));
    }

    @Test
    void aJvmLevelRebindingResolverIsConsultedOnceAndLoopbackIsNeverDialled() throws Exception {
        String host = "rebind.pinning.test";
        ScriptedResolverProvider.script(host, List.of(List.of(PUBLIC), List.of(InetAddress.ofLiteral("127.0.0.1"))));
        try (HttpWebhookDispatcher d = dispatcher(DnsResolver.system(), TestServers.clientTrusting(store))) {
            assertThat(d.deliver(hook("https://" + host + "/hook")).errorCode()).isEqualTo(ErrorCode.NONE);
        }
        assertThat(ScriptedResolverProvider.lookups(host)).isEqualTo(1);
        assertThat(dialled).extracting(a -> a.getAddress().isLoopbackAddress()).containsOnly(false);
        assertThat(server.sniHostNames()).containsExactly(host);
    }

    @Test
    void vettedAddressesAreTriedInOrderWhenAConnectFails() throws Exception {
        try (HttpWebhookDispatcher d = dispatcher(DNS, TestServers.clientTrusting(store))) {
            assertThat(d.deliver(hook("https://failover.pinning.test/hook")).errorCode()).isEqualTo(ErrorCode.NONE);
        }
        assertThat(dialled).containsExactly(new InetSocketAddress(UNREACHABLE, 443), new InetSocketAddress(PUBLIC, 443));
        assertThat(server.sniHostNames()).containsExactly("failover.pinning.test");
    }
}
