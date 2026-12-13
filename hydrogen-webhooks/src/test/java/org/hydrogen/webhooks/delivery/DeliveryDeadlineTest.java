package org.hydrogen.webhooks.delivery;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.EnumMap;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import javax.net.ssl.SSLContext;
import org.hydrogen.webhooks.delivery.DeliveryAttemptResult.ErrorCode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Findings 1 and 6: the hard total deadline covers DNS, connect, TLS and the exchange, and nothing it abandons keeps
 * a thread or a socket alive. Wall-clock bounds are generous (loaded Windows CI) but far below "never".
 */
class DeliveryDeadlineTest {

    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-12-13T12:00:00Z"), ZoneOffset.UTC);
    private static final SigningSecret SECRET = SigningSecret.of("whsec_deadline-test-secret-0123456789abcd");

    @Test
    void aSlowResolverIsCutOffByTheTotalDeadline() {
        AtomicBoolean interrupted = new AtomicBoolean();
        DnsResolver slow = host -> {
            try {
                Thread.sleep(4_000);
            } catch (InterruptedException e) {
                interrupted.set(true);
                Thread.currentThread().interrupt();
            }
            return new InetAddress[] {InetAddress.ofLiteral("93.184.216.34")};
        };
        try (HttpWebhookDispatcher d = new HttpWebhookDispatcher(
                new WebhookUrlGuard(WebhookEgressPolicy.production(), slow), CLOCK,
                new HttpWebhookDispatcher.Config(Duration.ofSeconds(1), Duration.ofSeconds(1), Duration.ofSeconds(1)),
                HttpWebhookDispatcher.defaultTlsSocketFactory(), (address, timeout) -> {
                    throw new AssertionError("must not connect after the deadline");
                })) {
            long started = System.nanoTime();
            DeliveryAttemptResult result = d.deliver(
                    new OutboundWebhook("https://slow.example.test/h", SECRET, "e.x", "d1", "{}"));
            long millis = Duration.ofNanos(System.nanoTime() - started).toMillis();
            assertThat(result.errorCode()).isEqualTo(ErrorCode.TIMEOUT);
            assertThat(millis).as("1s deadline, 4s resolver").isBetween(900L, 3_000L);
            assertThat(result.durationMillis()).isLessThan(3_000L);
            assertThat(RetryBackoffPolicy.deterministic().decide(1, result).action())
                    .isEqualTo(RetryBackoffPolicy.Action.RETRY);
        }
    }

    @Test
    void aTlsServerThatNeverHandshakesIsCutOffByTheTotalDeadline() throws Exception {
        try (ServerSocket silent = new ServerSocket(0, 5, InetAddress.getLoopbackAddress())) {
            Thread.ofPlatform().daemon().start(() -> {
                try {
                    Socket s = silent.accept();
                    try {
                        Thread.sleep(30_000);
                    } finally {
                        s.close();
                    }
                } catch (IOException | InterruptedException ignored) {
                    // released when the client gives up
                }
            });
            Connector toSilent = (address, timeout) -> {
                Socket socket = new Socket(Proxy.NO_PROXY);
                socket.connect(new InetSocketAddress(InetAddress.getLoopbackAddress(), silent.getLocalPort()), timeout);
                return socket;
            };
            DnsResolver dns = host -> new InetAddress[] {InetAddress.ofLiteral("93.184.216.34")};
            try (HttpWebhookDispatcher d = new HttpWebhookDispatcher(
                    new WebhookUrlGuard(WebhookEgressPolicy.production(), dns), CLOCK,
                    new HttpWebhookDispatcher.Config(Duration.ofSeconds(2), Duration.ofSeconds(30), Duration.ofSeconds(2)),
                    SSLContext.getDefault().getSocketFactory(), toSilent)) {
                long started = System.nanoTime();
                DeliveryAttemptResult result = d.deliver(
                        new OutboundWebhook("https://hooks.example.test/h", SECRET, "e.x", "d1", "{}"));
                long millis = Duration.ofNanos(System.nanoTime() - started).toMillis();
                assertThat(result.errorCode()).isEqualTo(ErrorCode.TIMEOUT);
                assertThat(millis).as("2s deadline, 30s silent server").isBetween(1_800L, 10_000L);
            }
        }
    }

    /**
     * A real connection whose writes stall until the socket is closed, as a peer that stops reading does once the
     * kernel buffers fill. No read timeout applies to a blocked write, so only the watchdog can end this delivery.
     */
    private static final class StalledWriteSocket extends Socket {
        private final CountDownLatch closed = new CountDownLatch(1);

        StalledWriteSocket() {
            super(Proxy.NO_PROXY);
        }

        @Override
        public OutputStream getOutputStream() {
            return new OutputStream() {
                @Override
                public void write(int b) throws IOException {
                    stall();
                }

                @Override
                public void write(byte[] b, int off, int len) throws IOException {
                    stall();
                }
            };
        }

        private void stall() throws IOException {
            try {
                closed.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            throw new SocketException("Socket closed");
        }

        @Override
        public synchronized void close() throws IOException {
            closed.countDown();
            super.close();
        }
    }

    @Test
    @Timeout(value = 15, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    void aStalledRequestWriteIsCutOffByTheWatchdog() throws Exception {
        try (ServerSocket deaf = new ServerSocket(0, 5, InetAddress.getLoopbackAddress())) {
            Thread.ofPlatform().daemon().start(() -> {
                try {
                    Socket s = deaf.accept();
                    try {
                        Thread.sleep(60_000); // never reads
                    } finally {
                        s.close();
                    }
                } catch (IOException | InterruptedException ignored) {
                    // released at the end of the test
                }
            });
            int port = deaf.getLocalPort();
            Connector stalling = (address, timeout) -> {
                Socket socket = new StalledWriteSocket();
                socket.connect(address, timeout);
                return socket;
            };
            DnsResolver dns = host -> new InetAddress[] {InetAddress.getLoopbackAddress()};
            try (HttpWebhookDispatcher d = new HttpWebhookDispatcher(
                    new WebhookUrlGuard(TestEgressPolicies.loopbackHttpForTests(port), dns), CLOCK,
                    new HttpWebhookDispatcher.Config(Duration.ofSeconds(2), Duration.ofSeconds(30), Duration.ofMillis(1500)),
                    HttpWebhookDispatcher.defaultTlsSocketFactory(), stalling)) {
                long started = System.nanoTime();
                DeliveryAttemptResult result = d.deliver(
                        new OutboundWebhook("http://127.0.0.1:" + port + "/h", SECRET, "e.x", "d1", "{}"));
                long millis = Duration.ofNanos(System.nanoTime() - started).toMillis();
                assertThat(result.errorCode()).isEqualTo(ErrorCode.TIMEOUT);
                assertThat(millis).as("1.5s deadline, write stalled").isBetween(1_300L, 10_000L);
            }
        }
    }

    @Test
    void repeatedTimeoutsLeakNeitherThreadsNorSockets() throws Exception {
        AtomicInteger accepted = new AtomicInteger();
        AtomicInteger closedByClient = new AtomicInteger();
        try (ServerSocket silent = new ServerSocket(0, 500, InetAddress.getLoopbackAddress())) {
            Thread.ofPlatform().daemon().start(() -> {
                while (!silent.isClosed()) {
                    try {
                        Socket s = silent.accept();
                        accepted.incrementAndGet();
                        Thread.ofPlatform().daemon().start(() -> {
                            try (s; InputStream in = s.getInputStream()) {
                                byte[] buffer = new byte[4096];
                                while (in.read(buffer) >= 0) {
                                    // never answer; wait for the client to hang up
                                }
                            } catch (IOException ignored) {
                                // reset by the client also counts as hung up
                            }
                            closedByClient.incrementAndGet();
                        });
                    } catch (IOException e) {
                        return;
                    }
                }
            });
            int port = silent.getLocalPort();
            DnsResolver dns = host -> new InetAddress[] {InetAddress.getLoopbackAddress()};
            Map<ErrorCode, Integer> codes = new EnumMap<>(ErrorCode.class);
            int threadsBefore;
            int threadsAfter;
            try (HttpWebhookDispatcher d = new HttpWebhookDispatcher(
                    new WebhookUrlGuard(TestEgressPolicies.loopbackHttpForTests(port), dns), CLOCK,
                    new HttpWebhookDispatcher.Config(Duration.ofSeconds(1), Duration.ofSeconds(5), Duration.ofMillis(100)))) {
                d.deliver(new OutboundWebhook("http://127.0.0.1:" + port + "/h", SECRET, "e.x", "warmup", "{}"));
                threadsBefore = Thread.activeCount();
                for (int i = 0; i < 60; i++) {
                    codes.merge(d.deliver(new OutboundWebhook("http://127.0.0.1:" + port + "/h", SECRET, "e.x", "d" + i,
                            "{}")).errorCode(), 1, Integer::sum);
                }
                threadsAfter = Thread.activeCount();
            }
            assertThat(codes).containsOnlyKeys(ErrorCode.TIMEOUT);
            long until = System.nanoTime() + Duration.ofSeconds(10).toNanos();
            while (closedByClient.get() < accepted.get() && System.nanoTime() < until) {
                Thread.sleep(50);
            }
            assertThat(accepted).hasValue(61);
            assertThat(closedByClient.get()).as("every connection closed by the client").isEqualTo(accepted.get());
            // Server-side handler threads finish as the client closes, so only the dispatcher's own pool could grow.
            assertThat(threadsAfter - threadsBefore).as("thread growth across 60 timed-out deliveries").isLessThan(20);
        }
    }
}
