package org.hydrogen.voice.twilio;

import static org.assertj.core.api.Assertions.assertThat;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

class TwilioRestTransportTest {

    private HttpServer server;
    private final AtomicReference<String> capturedAuth = new AtomicReference<>();
    private final AtomicReference<String> capturedPath = new AtomicReference<>();
    private final AtomicReference<String> capturedBody = new AtomicReference<>();

    @BeforeEach
    void setUp() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            capturedAuth.set(exchange.getRequestHeaders().getFirst("Authorization"));
            capturedPath.set(exchange.getRequestURI().getPath());
            capturedBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] response = "{\"sid\":\"SM1234567890\",\"status\":\"queued\"}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(201, response.length);
            exchange.getResponseBody().write(response);
            exchange.close();
        });
        server.start();
    }

    @AfterEach
    void tearDown() {
        server.stop(0);
    }

    @Test
    void sendsSmsViaJdkHttpClientWithBasicAuthAndParsesSidWithJackson3() {
        URI baseUri = URI.create("http://127.0.0.1:" + server.getAddress().getPort());
        TwilioRestTransport transport = new TwilioRestTransport(
                "AC_TEST_SID",
                "test-auth-token",
                "+17345550100",
                "https://sis.example.org",
                baseUri,
                new ObjectMapper());

        TransportResult result = transport.send(new OutreachMessage(
                "plymouth-canton", OutreachChannel.SMS, Priority.ROUTINE, "+17345550199", "School starts at 8am"));

        assertThat(result.ok()).isTrue();
        assertThat(result.providerSid()).isEqualTo("SM1234567890");
        assertThat(capturedPath.get()).isEqualTo("/2010-04-01/Accounts/AC_TEST_SID/Messages.json");
        String expectedAuth = "Basic " + Base64.getEncoder()
                .encodeToString("AC_TEST_SID:test-auth-token".getBytes(StandardCharsets.UTF_8));
        assertThat(capturedAuth.get()).isEqualTo(expectedAuth);
        assertThat(capturedBody.get())
                .contains("From=%2B17345550100")
                .contains("To=%2B17345550199")
                .contains("Body=School+starts+at+8am");
    }
}
