package org.hydrogen.ai.bedrock.zdr;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.ServiceLoader;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.hydrogen.ai.bedrock.transport.AwsCredentials;
import org.hydrogen.ai.bedrock.transport.AwsSigV4Signer;
import org.hydrogen.spi.AiProvider.ZdrStatus;
import org.hydrogen.spi.integrations.IntegrationHealthProbe;
import org.hydrogen.spi.integrations.IntegrationHealthResult;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

/**
 * Verifies live AWS SigV4 signing for Bedrock {@code GetModelInvocationLoggingConfiguration}
 * ({@code GET /logging/modelinvocations}), full invocation-logging payload parsing, fail-closed error
 * handling, and {@link BedrockZdrIntegrationHealthProbe} SPI registration and posture reporting.
 */
class BedrockSigV4ZdrProbeTest {

    private static final Instant FIXED_INSTANT = Instant.parse("2026-12-13T15:30:00Z");
    private static final Clock FIXED_CLOCK = Clock.fixed(FIXED_INSTANT, ZoneOffset.UTC);
    private static final String EMPTY_SHA256 = "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855";

    private HttpServer server;
    private URI baseUri;
    private final AtomicInteger statusCode = new AtomicInteger(200);
    private final AtomicReference<String> responseBody = new AtomicReference<>("{}");
    private final AtomicInteger requestCount = new AtomicInteger();
    private final AtomicReference<String> capturedMethod = new AtomicReference<>();
    private final AtomicReference<String> capturedPath = new AtomicReference<>();
    private final AtomicReference<String> capturedAuth = new AtomicReference<>();
    private final AtomicReference<String> capturedAmzDate = new AtomicReference<>();
    private final AtomicReference<String> capturedPayloadHash = new AtomicReference<>();
    private final AtomicReference<String> capturedSecurityToken = new AtomicReference<>();
    private final AtomicReference<String> capturedAccept = new AtomicReference<>();

    @BeforeEach
    void setUp() throws IOException {
        statusCode.set(200);
        responseBody.set("{}");
        requestCount.set(0);

        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/logging/modelinvocations", exchange -> {
            requestCount.incrementAndGet();
            capturedMethod.set(exchange.getRequestMethod());
            capturedPath.set(exchange.getRequestURI().getRawPath());
            capturedAuth.set(exchange.getRequestHeaders().getFirst("Authorization"));
            capturedAmzDate.set(exchange.getRequestHeaders().getFirst("X-Amz-Date"));
            capturedPayloadHash.set(exchange.getRequestHeaders().getFirst("X-Amz-Content-Sha256"));
            capturedSecurityToken.set(exchange.getRequestHeaders().getFirst("X-Amz-Security-Token"));
            capturedAccept.set(exchange.getRequestHeaders().getFirst("Accept"));
            byte[] bytes = responseBody.get().getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(statusCode.get(), bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();
        baseUri = URI.create("http://127.0.0.1:" + server.getAddress().getPort());
    }

    @AfterEach
    void tearDown() {
        if (server != null) {
            server.stop(0);
        }
    }

    @Test
    void sendsValidSigV4SignedGetRequestWithOptionalSessionTokenToLoggingEndpoint() {
        AwsCredentials credsWithSession = new AwsCredentials(
                "AKIAIOSFODNN7EXAMPLE", "wJalrXUtnFEMI/K7MDENG/bPxRfiCYEXAMPLEKEY", "SESSION_TOKEN_XYZ");
        HttpZdrPostureProbe probeWithSession = new HttpZdrPostureProbe(
                "us-east-1", baseUri, credsWithSession, new ObjectMapper(), FIXED_CLOCK);

        String mode = probeWithSession.inspectRetentionMode();
        assertThat(mode).isEqualTo("none");

        Map<String, String> expectedHeaders = new AwsSigV4Signer(FIXED_CLOCK).sign(
                "GET", baseUri.resolve("/logging/modelinvocations"), null, "", "us-east-1", "bedrock", credsWithSession);

        assertThat(capturedMethod.get()).isEqualTo("GET");
        assertThat(capturedPath.get()).isEqualTo("/logging/modelinvocations");
        assertThat(capturedAccept.get()).isEqualTo("application/json");
        assertThat(capturedAmzDate.get()).isEqualTo("20261213T153000Z");
        assertThat(capturedPayloadHash.get()).isEqualTo(EMPTY_SHA256);
        assertThat(capturedSecurityToken.get()).isEqualTo("SESSION_TOKEN_XYZ");
        assertThat(capturedAuth.get())
                .isEqualTo(expectedHeaders.get("Authorization"))
                .startsWith("AWS4-HMAC-SHA256 Credential=AKIAIOSFODNN7EXAMPLE/20261213/us-east-1/bedrock/aws4_request, ")
                .contains("SignedHeaders=host;x-amz-content-sha256;x-amz-date;x-amz-security-token, ")
                .contains("Signature=");

        // Without session token, X-Amz-Security-Token must be omitted.
        AwsCredentials staticCreds = new AwsCredentials(
                "AKIAIOSFODNN7EXAMPLE", "wJalrXUtnFEMI/K7MDENG/bPxRfiCYEXAMPLEKEY", null);
        HttpZdrPostureProbe probeStatic = new HttpZdrPostureProbe(
                "us-west-2", baseUri, staticCreds, new ObjectMapper(), FIXED_CLOCK);

        assertThat(probeStatic.inspectRetentionMode()).isEqualTo("none");
        assertThat(capturedSecurityToken.get()).isNull();
        assertThat(capturedAuth.get())
                .startsWith("AWS4-HMAC-SHA256 Credential=AKIAIOSFODNN7EXAMPLE/20261213/us-west-2/bedrock/aws4_request, ")
                .contains("SignedHeaders=host;x-amz-content-sha256;x-amz-date, ");
    }

    @Test
    void parsesFullGetModelInvocationLoggingConfigurationPayloadMatrixAndFailsClosedOnErrors() {
        AwsCredentials creds = new AwsCredentials("AKIA_MATRIX", "SECRET_MATRIX", null);
        HttpZdrPostureProbe probe = new HttpZdrPostureProbe(
                "us-east-1", baseUri, creds, new ObjectMapper(), FIXED_CLOCK);

        // 1. Empty JSON object -> "none"
        responseBody.set("{}");
        assertThat(probe.inspectRetentionMode()).isEqualTo("none");

        // 2. Explicit null loggingConfig -> "none"
        responseBody.set("{\"loggingConfig\":null}");
        assertThat(probe.inspectRetentionMode()).isEqualTo("none");

        // 3. Empty loggingConfig object (neither s3Config nor cloudWatchConfig) -> "none"
        responseBody.set("{\"loggingConfig\":{}}");
        assertThat(probe.inspectRetentionMode()).isEqualTo("none");

        // 4. All *DataDeliveryEnabled flags explicitly false -> "none"
        responseBody.set("""
                {
                  "loggingConfig": {
                    "s3Config": { "bucketName": "district-audit" },
                    "cloudWatchConfig": { "logGroupName": "/aws/bedrock" },
                    "textDataDeliveryEnabled": false,
                    "imageDataDeliveryEnabled": false,
                    "embeddingDataDeliveryEnabled": false,
                    "videoDataDeliveryEnabled": false
                  }
                }
                """);
        assertThat(probe.inspectRetentionMode()).isEqualTo("none");

        // 5. Only s3Config active -> "s3"
        responseBody.set("""
                {
                  "loggingConfig": {
                    "s3Config": { "bucketName": "district-audit", "keyPrefix": "bedrock/" },
                    "textDataDeliveryEnabled": true,
                    "imageDataDeliveryEnabled": false
                  }
                }
                """);
        assertThat(probe.inspectRetentionMode()).isEqualTo("s3");

        // 6. Only cloudWatchConfig active (no explicit flags; AWS defaults enabled) -> "cloudwatch"
        responseBody.set("""
                {
                  "loggingConfig": {
                    "cloudWatchConfig": { "logGroupName": "/aws/bedrock/invocations", "roleArn": "arn:aws:iam::123:role/r" }
                  }
                }
                """);
        assertThat(probe.inspectRetentionMode()).isEqualTo("cloudwatch");

        // 7. Both s3Config and cloudWatchConfig active -> "both"
        responseBody.set("""
                {
                  "loggingConfig": {
                    "s3Config": { "bucketName": "district-audit" },
                    "cloudWatchConfig": { "logGroupName": "/aws/bedrock/invocations" }
                  }
                }
                """);
        assertThat(probe.inspectRetentionMode()).isEqualTo("both");

        // 8. HTTP 403 AccessDeniedException -> throws IllegalStateException (fail-closed)
        statusCode.set(403);
        responseBody.set("{\"message\":\"AccessDeniedException\"}");
        assertThatThrownBy(probe::inspectRetentionMode)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("403");

        // 9. HTTP 500 -> throws IllegalStateException
        statusCode.set(500);
        responseBody.set("{\"message\":\"InternalServerException\"}");
        assertThatThrownBy(probe::inspectRetentionMode)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("500");

        // 10. Invalid JSON -> throws IllegalStateException
        statusCode.set(200);
        responseBody.set("not-valid-json");
        assertThatThrownBy(probe::inspectRetentionMode)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("invalid JSON");

        // 11. Non-object loggingConfig -> throws IllegalStateException
        responseBody.set("{\"loggingConfig\":\"invalid\"}");
        assertThatThrownBy(probe::inspectRetentionMode)
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void healthProbeSpiDiscoveryAndHealthyVsUnhealthyOutcomes() {
        // ServiceLoader discovers BedrockZdrIntegrationHealthProbe with serviceKey "bedrock".
        List<IntegrationHealthProbe> discovered = ServiceLoader.load(IntegrationHealthProbe.class)
                .stream()
                .map(ServiceLoader.Provider::get)
                .toList();
        assertThat(discovered)
                .anySatisfy(p -> {
                    assertThat(p).isInstanceOf(BedrockZdrIntegrationHealthProbe.class);
                    assertThat(p.serviceKey()).isEqualTo("bedrock");
                });

        // Unconfigured environment fails closed with ok=false.
        BedrockZdrIntegrationHealthProbe unconfigured = BedrockZdrIntegrationHealthProbe.fromEnvironment(
                key -> null, new ObjectMapper(), FIXED_CLOCK);
        IntegrationHealthResult unconfiguredResult = unconfigured.checkHealth(1L);
        assertThat(unconfiguredResult.ok()).isFalse();
        assertThat(unconfiguredResult.status()).isEqualTo("attention");
        assertThat(unconfiguredResult.attentionMessages()).isNotEmpty();

        // Healthy ONLY when live SigV4 probe returns mode = "none" in an approved US region.
        AwsCredentials creds = new AwsCredentials("AKIA_HEALTH", "SECRET_HEALTH", null);
        HttpZdrPostureProbe sigV4Probe = new HttpZdrPostureProbe(
                "us-east-1", baseUri, creds, new ObjectMapper(), FIXED_CLOCK);
        BedrockZdrGate gate = new BedrockZdrGate("us-east-1", sigV4Probe, FIXED_CLOCK);
        BedrockZdrIntegrationHealthProbe healthProbe = new BedrockZdrIntegrationHealthProbe(gate);

        responseBody.set("{}");
        IntegrationHealthResult healthy = healthProbe.checkHealth(42L);
        assertThat(healthy.ok()).isTrue();
        assertThat(healthy.status()).isEqualTo("connected");
        assertThat(healthy.latencyMs()).isGreaterThanOrEqualTo(0);
        assertThat(healthy.attentionMessages()).isEmpty();
        assertThat(healthy.postureFacts())
                .containsEntry("AWS Region", "us-east-1")
                .containsEntry("Invocation Logging Mode", "none")
                .containsEntry("ZDR Gate", ZdrStatus.VERIFIED.name())
                .containsEntry("Checked At", FIXED_INSTANT.toString());

        // S3 logging active -> fails closed (NOT_VERIFIED).
        responseBody.set("{\"loggingConfig\":{\"s3Config\":{\"bucketName\":\"audit\"}}}");
        IntegrationHealthResult s3Enabled = healthProbe.checkHealth(42L);
        assertThat(s3Enabled.ok()).isFalse();
        assertThat(s3Enabled.status()).isEqualTo("attention");
        assertThat(s3Enabled.postureFacts())
                .containsEntry("Invocation Logging Mode", "s3")
                .containsEntry("ZDR Gate", ZdrStatus.NOT_VERIFIED.name());
        assertThat(s3Enabled.attentionMessages()).isNotEmpty();

        // HTTP 403 probe error -> fails closed (UNKNOWN).
        statusCode.set(403);
        responseBody.set("{\"message\":\"AccessDeniedException\"}");
        IntegrationHealthResult denied = healthProbe.checkHealth(42L);
        assertThat(denied.ok()).isFalse();
        assertThat(denied.status()).isEqualTo("attention");
        assertThat(denied.postureFacts())
                .containsEntry("Invocation Logging Mode", "unknown")
                .containsEntry("ZDR Gate", ZdrStatus.UNKNOWN.name());
        assertThat(denied.attentionMessages()).anyMatch(m -> m.contains("403"));

        // Unapproved region fails closed without calling remote endpoint.
        int callsBefore = requestCount.get();
        statusCode.set(200);
        responseBody.set("{}");
        BedrockZdrGate euGate = new BedrockZdrGate(
                "eu-west-1",
                new HttpZdrPostureProbe("eu-west-1", baseUri, creds, new ObjectMapper(), FIXED_CLOCK),
                FIXED_CLOCK);
        IntegrationHealthResult badRegion = new BedrockZdrIntegrationHealthProbe(euGate).checkHealth(42L);
        assertThat(badRegion.ok()).isFalse();
        assertThat(badRegion.postureFacts())
                .containsEntry("AWS Region", "eu-west-1")
                .containsEntry("ZDR Gate", ZdrStatus.NOT_VERIFIED.name());
        assertThat(requestCount.get()).isEqualTo(callsBefore);
    }
}
