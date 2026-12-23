package org.hydrogen.ai.bedrock.zdr;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.concurrent.atomic.AtomicReference;
import org.hydrogen.ai.bedrock.transport.AwsCredentials;
import org.hydrogen.spi.AiProvider.ZdrStatus;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.ObjectMapper;

class BedrockZdrGateTest {

    private static final Instant FIXED_NOW = Instant.parse("2026-12-13T12:00:00Z");
    private static final Clock FIXED_CLOCK = Clock.fixed(FIXED_NOW, ZoneOffset.UTC);

    @ParameterizedTest
    @ValueSource(strings = {"us-east-1", "us-east-2", "us-west-2"})
    void verifiesOnlyWhenModeIsNoneAndRegionIsApprovedUsRegion(String region) {
        BedrockZdrGate gate = new BedrockZdrGate(region, () -> "none", FIXED_CLOCK);

        ZdrVerificationResult result = gate.verify();

        assertThat(result.status()).isEqualTo(ZdrStatus.VERIFIED);
        assertThat(result.region()).isEqualTo(region);
        assertThat(result.retentionMode()).isEqualTo("none");
        assertThat(gate.status()).isEqualTo(ZdrStatus.VERIFIED);
        assertThatCode(() -> gate.enforce(true)).doesNotThrowAnyException();
    }

    @ParameterizedTest
    @ValueSource(strings = {"s3", "cloudwatch", "both", "aws_review", "NONE", "s3+cloudwatch"})
    void blocksStudentDataWhenLoggingModeIsNotStrictlyNone(String mode) {
        BedrockZdrGate gate = new BedrockZdrGate("us-east-1", () -> mode, FIXED_CLOCK);

        ZdrVerificationResult result = gate.verify();

        assertThat(result.status()).isEqualTo(ZdrStatus.NOT_VERIFIED);
        assertThat(gate.status()).isEqualTo(ZdrStatus.NOT_VERIFIED);
        assertThatThrownBy(() -> gate.enforce(true))
                .isInstanceOf(ZdrGateBlockedException.class)
                .hasMessageContaining("none");
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "   ", "unknown"})
    void returnsUnknownAndFailsClosedWhenModeIsBlankOrUnknown(String mode) {
        BedrockZdrGate gate = new BedrockZdrGate("us-east-1", () -> mode, FIXED_CLOCK);

        ZdrVerificationResult result = gate.verify();

        assertThat(result.status()).isEqualTo(ZdrStatus.UNKNOWN);
        assertThatThrownBy(() -> gate.enforce(true))
                .isInstanceOf(ZdrGateBlockedException.class);
    }

    @Test
    void returnsUnknownAndFailsClosedWhenProbeReturnsNullOrThrows() {
        BedrockZdrGate nullGate = new BedrockZdrGate("us-east-1", () -> null, FIXED_CLOCK);
        assertThat(nullGate.verify().status()).isEqualTo(ZdrStatus.UNKNOWN);
        assertThatThrownBy(() -> nullGate.enforce(true)).isInstanceOf(ZdrGateBlockedException.class);

        BedrockZdrGate failingGate = new BedrockZdrGate(
                "us-east-1",
                () -> {
                    throw new IllegalStateException("Bedrock control plane unreachable");
                },
                FIXED_CLOCK);
        ZdrVerificationResult result = failingGate.verify();
        assertThat(result.status()).isEqualTo(ZdrStatus.UNKNOWN);
        assertThat(result.reason()).contains("unreachable");
        assertThatThrownBy(() -> failingGate.enforce(true)).isInstanceOf(ZdrGateBlockedException.class);
    }

    @ParameterizedTest
    @ValueSource(strings = {"eu-west-1", "eu-central-1", "ap-northeast-1", "ca-central-1", "", "   "})
    void rejectsUnapprovedRegionsEvenWhenModeIsNone(String region) {
        BedrockZdrGate gate = new BedrockZdrGate(region, () -> "none", FIXED_CLOCK);

        ZdrVerificationResult result = gate.verify();

        assertThat(result.status()).isEqualTo(ZdrStatus.NOT_VERIFIED);
        assertThatThrownBy(() -> gate.enforce(true))
                .isInstanceOf(ZdrGateBlockedException.class)
                .hasMessageContaining("region");
    }

    @Test
    void failsClosedWhenVerificationHasNeverRunOrIsStale() {
        AtomicReference<Instant> now = new AtomicReference<>(FIXED_NOW);
        Clock mutableClock = new Clock() {
            @Override
            public ZoneOffset getZone() {
                return ZoneOffset.UTC;
            }

            @Override
            public Clock withZone(java.time.ZoneId zone) {
                return this;
            }

            @Override
            public Instant instant() {
                return now.get();
            }
        };

        BedrockZdrGate gate = new BedrockZdrGate("us-east-1", () -> "none", mutableClock);
        assertThat(gate.status()).isEqualTo(ZdrStatus.UNKNOWN);
        assertThatThrownBy(() -> gate.enforce(true)).isInstanceOf(ZdrGateBlockedException.class);

        assertThat(gate.verify().status()).isEqualTo(ZdrStatus.VERIFIED);
        assertThatCode(() -> gate.enforce(true)).doesNotThrowAnyException();

        // Advance past 25-hour freshness window
        now.set(FIXED_NOW.plus(Duration.ofHours(26)));
        assertThat(gate.status()).isEqualTo(ZdrStatus.UNKNOWN);
        assertThatThrownBy(() -> gate.enforce(true))
                .isInstanceOf(ZdrGateBlockedException.class)
                .hasMessageContaining("stale");
    }

    @Test
    void allowsNonStudentDataRequestsEvenWhenGateNotVerified() {
        BedrockZdrGate gate = new BedrockZdrGate("us-east-1", () -> "s3", FIXED_CLOCK);
        gate.verify();

        assertThatCode(() -> gate.enforce(false)).doesNotThrowAnyException();
    }

    @Test
    void rejectsDisallowedFableModelIdentifiers() {
        BedrockZdrGate gate = BedrockZdrGate.verifiedStatic("us-east-1", "none", FIXED_CLOCK);

        assertThatCode(() -> gate.enforceModelAllowed("us.anthropic.claude-haiku-4-5-20251001-v1:0"))
                .doesNotThrowAnyException();
        assertThatThrownBy(() -> gate.enforceModelAllowed("anthropic.claude-fable-preview"))
                .isInstanceOf(ZdrGateBlockedException.class)
                .hasMessageContaining("fable");
    }

    @Test
    @SuppressWarnings("deprecation")
    void httpProbeReadsDataRetentionEndpointAndFailsClosedOnErrors() throws IOException {
        AtomicReference<Integer> statusCode = new AtomicReference<>(200);
        AtomicReference<String> body = new AtomicReference<>("{\"mode\":\"none\"}");
        AtomicReference<String> capturedAuth = new AtomicReference<>();

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/data-retention", exchange -> {
            capturedAuth.set(exchange.getRequestHeaders().getFirst("Authorization"));
            byte[] bytes = body.get().getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(statusCode.get(), bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();
        try {
            URI endpoint = URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/data-retention");
            HttpZdrPostureProbe probe = new HttpZdrPostureProbe(endpoint, "test-bearer-token", new ObjectMapper());
            BedrockZdrGate gate = new BedrockZdrGate("us-east-1", probe, FIXED_CLOCK);

            assertThat(gate.verify().status()).isEqualTo(ZdrStatus.VERIFIED);
            assertThat(capturedAuth.get()).isEqualTo("Bearer test-bearer-token");

            body.set("{\"mode\":\"s3\"}");
            assertThat(gate.verify().status()).isEqualTo(ZdrStatus.NOT_VERIFIED);

            statusCode.set(500);
            body.set("{\"error\":\"internal\"}");
            assertThat(gate.verify().status()).isEqualTo(ZdrStatus.UNKNOWN);

            statusCode.set(200);
            body.set("not-json");
            assertThat(gate.verify().status()).isEqualTo(ZdrStatus.UNKNOWN);
        } finally {
            server.stop(0);
        }
    }

    @Test
    void gateVerifiesAgainstSigV4LoggingConfigurationProbe() throws IOException {
        AtomicReference<String> body = new AtomicReference<>("{}");
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/logging/modelinvocations", exchange -> {
            byte[] bytes = body.get().getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();
        try {
            URI baseUri = URI.create("http://127.0.0.1:" + server.getAddress().getPort());
            AwsCredentials creds = new AwsCredentials("AKIA_ZDR_TEST", "SECRET_ZDR_TEST", null);
            HttpZdrPostureProbe probe = new HttpZdrPostureProbe(
                    "us-east-1", baseUri, creds, new ObjectMapper(), FIXED_CLOCK);
            BedrockZdrGate gate = new BedrockZdrGate("us-east-1", probe, FIXED_CLOCK);

            assertThat(gate.verify().status()).isEqualTo(ZdrStatus.VERIFIED);
            assertThatCode(() -> gate.enforce(true)).doesNotThrowAnyException();

            body.set("{\"loggingConfig\":{\"cloudWatchConfig\":{\"logGroupName\":\"/aws/bedrock\"}}}");
            assertThat(gate.verify().status()).isEqualTo(ZdrStatus.NOT_VERIFIED);
            assertThatThrownBy(() -> gate.enforce(true)).isInstanceOf(ZdrGateBlockedException.class);
        } finally {
            server.stop(0);
        }
    }
}
