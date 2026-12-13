package org.hydrogen.webhooks.delivery;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.stream.Stream;
import org.hydrogen.webhooks.delivery.DeliveryAttemptResult.ErrorCode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * Finding 1: the strict HTTP/1.1 exchange, exercised end to end through the real dispatcher (direct connector,
 * loopback http via the testFixtures policy) against a server that writes exact bytes.
 */
class MalformedResponseTest {

    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-12-13T12:00:00Z"), ZoneOffset.UTC);
    private static final SigningSecret SECRET = SigningSecret.of("whsec_malformed-test-secret-0123456789abc");

    private TestServers.RawServer server;
    private HttpWebhookDispatcher dispatcher;

    @BeforeEach
    void start() throws IOException {
        server = new TestServers.RawServer((request, out) -> write(out, "HTTP/1.1 204 No Content\r\n\r\n"));
        DnsResolver dns = host -> new InetAddress[] {InetAddress.ofLiteral("127.0.0.1")};
        dispatcher = new HttpWebhookDispatcher(
                new WebhookUrlGuard(TestEgressPolicies.loopbackHttpForTests(server.port()), dns), CLOCK,
                new HttpWebhookDispatcher.Config(Duration.ofSeconds(2), Duration.ofSeconds(3), Duration.ofSeconds(5)));
    }

    @AfterEach
    void stop() throws IOException {
        dispatcher.close();
        server.close();
    }

    private static void write(OutputStream out, String text) throws IOException {
        out.write(text.getBytes(StandardCharsets.ISO_8859_1));
    }

    private DeliveryAttemptResult deliver(TestServers.Responder responder) {
        server.respondWith(responder);
        return dispatcher.deliver(new OutboundWebhook("http://127.0.0.1:" + server.port() + "/ok?x=1", SECRET,
                "student.updated", "dlv_0001", "{\"id\":\"evt_1\"}"));
    }

    private DeliveryAttemptResult deliver(String rawResponse) {
        return deliver((request, out) -> write(out, rawResponse));
    }

    @Test
    void requestIsAStrictHttp11PostWithConnectionCloseAndAnExactContentLength() {
        DeliveryAttemptResult result = deliver("HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nok");
        assertThat(result.errorCode()).isEqualTo(ErrorCode.NONE);
        assertThat(result.responseBody()).isEqualTo("ok");
        String request = server.requests.getFirst();
        String head = request.substring(0, request.indexOf("\r\n\r\n"));
        assertThat(head).startsWith("POST /ok?x=1 HTTP/1.1\r\nHost: 127.0.0.1:" + server.port() + "\r\n");
        assertThat(head).contains("\r\nContent-Length: 14", "\r\nConnection: close", "\r\nX-Hydrogen-Timestamp: ",
                "\r\nX-Hydrogen-Event: student.updated", "\r\nX-Hydrogen-Delivery: dlv_0001");
        assertThat(head.toLowerCase()).doesNotContain("transfer-encoding", "expect:", "upgrade", "proxy-");
        assertThat(request.substring(request.indexOf("\r\n\r\n") + 4)).isEqualTo("{\"id\":\"evt_1\"}");
    }

    static Stream<Arguments> malformed() {
        String ok = "HTTP/1.1 200 OK\r\n";
        return Stream.of(
                Arguments.of("bad status line: garbage", "FOO BAR\r\n\r\n"),
                Arguments.of("bad status line: HTTP/2", "HTTP/2 200 OK\r\n\r\n"),
                Arguments.of("bad status line: four digits", "HTTP/1.1 2000 OK\r\n\r\n"),
                Arguments.of("bad status line: letters", "HTTP/1.1 abc OK\r\n\r\n"),
                Arguments.of("bad status line: 600", "HTTP/1.1 600 Nope\r\n\r\n"),
                Arguments.of("bad status line: no space", "HTTP/1.1 200OK\r\n\r\n"),
                Arguments.of("bad status line: blank", "\r\n\r\n"),
                Arguments.of("bad status line: overlong", "HTTP/1.1 200 " + "x".repeat(20_000) + "\r\n\r\n"),
                Arguments.of("header bomb: one huge line", ok + "X-Big: " + "a".repeat(1_000_000) + "\r\n\r\n"),
                Arguments.of("header bomb: too many fields", ok + "X-A: 1\r\n".repeat(5_000) + "\r\n"),
                Arguments.of("header bomb: too many bytes", ok + ("X-A: " + "b".repeat(4_000) + "\r\n").repeat(20) + "\r\n"),
                Arguments.of("obsolete line folding", ok + "X-A: 1\r\n  continued\r\n\r\n"),
                Arguments.of("header without colon", ok + "NoColonHere\r\n\r\n"),
                Arguments.of("bad header name", ok + "Bad Name: 1\r\n\r\n"),
                Arguments.of("bare CR in header", ok + "X-A: 1\r2\r\n\r\n"),
                Arguments.of("bad chunk size: not hex", ok + "Transfer-Encoding: chunked\r\n\r\nzz\r\nab\r\n0\r\n\r\n"),
                Arguments.of("bad chunk size: negative", ok + "Transfer-Encoding: chunked\r\n\r\n-1\r\n"),
                Arguments.of("bad chunk size: overflow", ok + "Transfer-Encoding: chunked\r\n\r\nffffffffffffffffff\r\n"),
                Arguments.of("bad chunk size: empty", ok + "Transfer-Encoding: chunked\r\n\r\n\r\n"),
                Arguments.of("chunk longer than declared", ok + "Transfer-Encoding: chunked\r\n\r\n2\r\nabcd\r\n0\r\n\r\n"),
                Arguments.of("content-length and chunked together",
                        ok + "Content-Length: 2\r\nTransfer-Encoding: chunked\r\n\r\n2\r\nok\r\n0\r\n\r\n"),
                Arguments.of("unsupported transfer coding", ok + "Transfer-Encoding: gzip, chunked\r\n\r\n0\r\n\r\n"),
                Arguments.of("conflicting content-lengths", ok + "Content-Length: 2\r\nContent-Length: 3\r\n\r\nok"),
                Arguments.of("non-numeric content-length", ok + "Content-Length: 2x\r\n\r\nok"),
                Arguments.of("switching protocols", "HTTP/1.1 101 Switching Protocols\r\n\r\n"),
                Arguments.of("endless interim responses", "HTTP/1.1 100 Continue\r\n\r\n".repeat(10)));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("malformed")
    void malformedResponsesFailCleanlyAndQuickly(String name, String raw) {
        long started = System.nanoTime();
        DeliveryAttemptResult result = deliver(raw);
        long millis = Duration.ofNanos(System.nanoTime() - started).toMillis();
        assertThat(result.errorCode()).isEqualTo(ErrorCode.MALFORMED_RESPONSE);
        assertThat(result.delivered()).isFalse();
        assertThat(millis).as("failed on parsing, not on a timeout").isLessThan(2_000);
        assertThat(RetryBackoffPolicy.deterministic().decide(1, result).action())
                .isEqualTo(RetryBackoffPolicy.Action.RETRY);
    }

    @Test
    void interimResponsesAreSkippedAndChunkExtensionsIgnored() {
        DeliveryAttemptResult result = deliver("HTTP/1.1 100 Continue\r\n\r\nHTTP/1.1 200 OK\r\n"
                + "Transfer-Encoding: Chunked\r\n\r\n3;name=value\r\nabc\r\n2\r\nde\r\n0\r\nTrailer: x\r\n\r\n");
        assertThat(result.errorCode()).isEqualTo(ErrorCode.NONE);
        assertThat(result.responseBody()).isEqualTo("abcde");
        assertThat(result.responseTruncated()).isFalse();
    }

    @Test
    void chunkedAndCloseDelimitedBodiesAreCutAtTheCapAndFlaggedOnlyWhenSomethingWasCut() {
        int cap = HttpWebhookDispatcher.MAX_RESPONSE_BYTES;
        String exact = "x".repeat(cap);
        String chunkedExact = "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n"
                + Integer.toHexString(cap / 2) + "\r\n" + exact.substring(cap / 2) + "\r\n"
                + Integer.toHexString(cap / 2) + "\r\n" + exact.substring(cap / 2) + "\r\n0\r\n\r\n";
        DeliveryAttemptResult a = deliver(chunkedExact);
        assertThat(a.responseBody()).hasSize(cap);
        assertThat(a.responseTruncated()).isFalse();

        DeliveryAttemptResult b = deliver(chunkedExact.replace("0\r\n\r\n", "1\r\ny\r\n0\r\n\r\n"));
        assertThat(b.responseBody()).hasSize(cap);
        assertThat(b.responseTruncated()).isTrue();

        DeliveryAttemptResult c = deliver("HTTP/1.1 200 OK\r\n\r\n" + exact);
        assertThat(c.responseBody()).hasSize(cap);
        assertThat(c.responseTruncated()).isFalse();

        DeliveryAttemptResult d = deliver("HTTP/1.1 200 OK\r\n\r\n" + exact + "y");
        assertThat(d.responseBody()).hasSize(cap);
        assertThat(d.responseTruncated()).isTrue();
    }

    @Test
    void noContentDoesNotWaitForABodyEvenIfTheServerKeepsTheConnectionOpen() {
        long started = System.nanoTime();
        DeliveryAttemptResult result = deliver((request, out) -> {
            write(out, "HTTP/1.1 204 No Content\r\n\r\n");
            out.flush();
            Thread.sleep(4_000);
        });
        assertThat(result.errorCode()).isEqualTo(ErrorCode.NONE);
        assertThat(Duration.ofNanos(System.nanoTime() - started).toMillis()).isLessThan(3_000);
    }

    @Test
    void aBodyShorterThanItsContentLengthOrAConnectionClosedBeforeAnyResponseIsANetworkError() {
        assertThat(deliver("HTTP/1.1 200 OK\r\nContent-Length: 10\r\n\r\nshort").errorCode())
                .isEqualTo(ErrorCode.NETWORK_ERROR);
        assertThat(deliver("").errorCode()).isEqualTo(ErrorCode.NETWORK_ERROR);
        assertThat(deliver("HTTP/1.1 200 OK\r\nX-A: 1\r\n").errorCode()).isEqualTo(ErrorCode.NETWORK_ERROR);
    }
}
