package org.hydrogen.webhooks.delivery;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.ProxySelector;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketAddress;
import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import javax.net.ssl.SNIHostName;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import org.junit.jupiter.api.Test;

/** Locks in the egress posture of the pinned client and the small parsing helpers. */
class HttpWebhookDispatcherPostureTest {

    private static final Instant NOW = Instant.parse("2026-12-13T12:00:00Z");

    @Test
    void tlsParametersVerifyTheHostnameSendSniAndAllowOnlyTls12OrLater() throws Exception {
        SSLParameters params = PinnedHttpClient.tlsParameters(SSLContext.getDefault().getDefaultSSLParameters(),
                "hooks.example.com");
        assertThat(params.getEndpointIdentificationAlgorithm()).isEqualTo("HTTPS");
        assertThat(params.getServerNames()).containsExactly(new SNIHostName("hooks.example.com"));
        assertThat(params.getProtocols()).isNotEmpty().allMatch(PinnedHttpClient.TLS_PROTOCOLS::contains);
    }

    @Test
    void ipLiteralHostsAreVerifiedButNeverSentAsSni() throws Exception {
        for (String host : new String[] {"93.184.216.34", "2606:4700:4700::1111"}) {
            SSLParameters params = PinnedHttpClient.tlsParameters(SSLContext.getDefault().getDefaultSSLParameters(),
                    host);
            assertThat(params.getEndpointIdentificationAlgorithm()).isEqualTo("HTTPS");
            assertThat(params.getServerNames()).as(host).isEmpty();
        }
        assertThat(PinnedHttpClient.tlsHost("[2606:4700:4700::1111]")).isEqualTo("2606:4700:4700::1111");
        assertThat(PinnedHttpClient.tlsHost("hooks.example.com")).isEqualTo("hooks.example.com");
    }

    @Test
    void onlyTls10Or11EnabledIsRefused() {
        SSLParameters legacy = new SSLParameters(null, new String[] {"TLSv1", "TLSv1.1"});
        assertThatThrownBy(() -> PinnedHttpClient.tlsParameters(legacy, "hooks.example.com"))
                .isInstanceOf(javax.net.ssl.SSLException.class);
    }

    @Test
    void hostHeaderAndRequestTargetComeFromTheValidatedUrl() {
        var addresses = List.of(InetAddress.ofLiteral("93.184.216.34"));
        var plain = new ValidatedTarget(URI.create("https://hooks.example.com/a%20b?x=1&y=%2F"), "hooks.example.com",
                443, addresses);
        assertThat(HttpWebhookDispatcher.requestTarget(plain)).isEqualTo("/a%20b?x=1&y=%2F");
        assertThat(HttpWebhookDispatcher.hostHeader(plain, true)).isEqualTo("hooks.example.com");
        var bare = new ValidatedTarget(URI.create("https://hooks.example.com"), "hooks.example.com", 443, addresses);
        assertThat(HttpWebhookDispatcher.requestTarget(bare)).isEqualTo("/");
        var ported = new ValidatedTarget(URI.create("https://[2606:4700:4700::1111]:8443/h"),
                "[2606:4700:4700::1111]", 8443, addresses);
        assertThat(HttpWebhookDispatcher.hostHeader(ported, true)).isEqualTo("[2606:4700:4700::1111]:8443");
    }

    @Test
    void directConnectorIgnoresAnySystemProxy() throws IOException {
        AtomicInteger proxyHits = new AtomicInteger();
        AtomicInteger selectorCalls = new AtomicInteger();
        ProxySelector previous = ProxySelector.getDefault();
        try (ServerSocket proxy = new ServerSocket(0, 5, InetAddress.getLoopbackAddress());
             ServerSocket target = new ServerSocket(0, 5, InetAddress.getLoopbackAddress())) {
            Thread.ofPlatform().daemon().start(() -> {
                try {
                    proxy.accept().close();
                    proxyHits.incrementAndGet();
                } catch (IOException ignored) {
                    // closed at the end of the test
                }
            });
            // A JVM-wide selector that would send every plain socket through a SOCKS proxy. A bare new Socket()
            // consults it (and fails against this fake proxy); Socket(Proxy.NO_PROXY) must not.
            Proxy socks = new Proxy(Proxy.Type.SOCKS, proxy.getLocalSocketAddress());
            ProxySelector.setDefault(new ProxySelector() {
                @Override
                public List<Proxy> select(URI uri) {
                    selectorCalls.incrementAndGet();
                    return List.of(socks);
                }

                @Override
                public void connectFailed(URI uri, SocketAddress address, IOException e) {
                    // nothing to record
                }
            });
            try (Socket socket = Connector.direct().connect(
                    new InetSocketAddress(InetAddress.getLoopbackAddress(), target.getLocalPort()), 2000);
                 Socket accepted = target.accept()) {
                assertThat(socket.isConnected()).isTrue();
                assertThat(accepted.getPort()).isEqualTo(socket.getLocalPort());
            } finally {
                ProxySelector.setDefault(previous);
            }
        }
        assertThat(selectorCalls).as("the proxy selector was never consulted").hasValue(0);
        assertThat(proxyHits).hasValue(0);
    }

    @Test
    void directConnectorRefusesUnresolvedAddresses() {
        assertThatThrownBy(() -> Connector.direct().connect(InetSocketAddress.createUnresolved("hooks.example.com", 443),
                1000)).isInstanceOf(IOException.class);
    }

    @Test
    void retryAfterParsesDeltaSecondsAndHttpDatesAndIgnoresGarbage() {
        assertThat(HttpWebhookDispatcher.parseRetryAfter("120", NOW)).isEqualTo(Duration.ofSeconds(120));
        assertThat(HttpWebhookDispatcher.parseRetryAfter(" 7 ", NOW)).isEqualTo(Duration.ofSeconds(7));
        assertThat(HttpWebhookDispatcher.parseRetryAfter("Sun, 13 Dec 2026 12:01:30 GMT", NOW))
                .isEqualTo(Duration.ofSeconds(90));
        assertThat(HttpWebhookDispatcher.parseRetryAfter("Sun, 13 Dec 2026 11:00:00 GMT", NOW)).isEqualTo(Duration.ZERO);
        for (String garbage : new String[] {"", "abc", "-5", "1.5", "99999999999", "Tomorrow-ish"}) {
            assertThat(HttpWebhookDispatcher.parseRetryAfter(garbage, NOW)).as(garbage).isEqualTo(Duration.ZERO);
        }
    }

    @Test
    void retryAfterIsClampedToOneHourAtTheParser() {
        assertThat(HttpWebhookDispatcher.MAX_RETRY_AFTER).isEqualTo(Duration.ofHours(1));
        assertThat(HttpWebhookDispatcher.parseRetryAfter("3600", NOW)).isEqualTo(Duration.ofHours(1));
        assertThat(HttpWebhookDispatcher.parseRetryAfter("3601", NOW)).isEqualTo(Duration.ofHours(1));
        assertThat(HttpWebhookDispatcher.parseRetryAfter("9999999999", NOW)).isEqualTo(Duration.ofHours(1));
        assertThat(HttpWebhookDispatcher.parseRetryAfter("Sun, 20 Dec 2026 12:00:00 GMT", NOW))
                .isEqualTo(Duration.ofHours(1));
    }

    @Test
    void validatedTargetToStringRedactsTheUrlAndHost() {
        var target = new ValidatedTarget(URI.create("https://hooks.example.com/hook?token=SUPERSECRETTOKEN"),
                "hooks.example.com", 443, List.of(InetAddress.ofLiteral("93.184.216.34")));
        assertThat(target.toString()).doesNotContain("SUPERSECRETTOKEN", "hooks.example.com", "/hook", "93.184.216.34")
                .contains("redacted", "443");
    }
}
