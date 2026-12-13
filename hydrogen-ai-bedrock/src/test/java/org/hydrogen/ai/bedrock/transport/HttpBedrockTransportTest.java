package org.hydrogen.ai.bedrock.transport;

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
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

class HttpBedrockTransportTest {

    private static final Clock FIXED_CLOCK =
            Clock.fixed(Instant.parse("2026-12-13T15:30:00Z"), ZoneOffset.UTC);

    private HttpServer server;
    private final AtomicInteger statusCode = new AtomicInteger(200);
    private final AtomicReference<String> responseBody = new AtomicReference<>("""
            {
              "output": {
                "message": {
                  "role": "assistant",
                  "content": [
                    { "text": "Attendance rate is 96.4%." }
                  ]
                }
              },
              "stopReason": "end_turn",
              "usage": {
                "inputTokens": 120,
                "outputTokens": 18
              }
            }
            """);
    private final AtomicReference<String> capturedMethod = new AtomicReference<>();
    private final AtomicReference<String> capturedRawPath = new AtomicReference<>();
    private final AtomicReference<String> capturedAuth = new AtomicReference<>();
    private final AtomicReference<String> capturedAmzDate = new AtomicReference<>();
    private final AtomicReference<String> capturedPayloadHash = new AtomicReference<>();
    private final AtomicReference<String> capturedSecurityToken = new AtomicReference<>();
    private final AtomicReference<String> capturedBody = new AtomicReference<>();

    @BeforeEach
    void setUp() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            capturedMethod.set(exchange.getRequestMethod());
            capturedRawPath.set(exchange.getRequestURI().getRawPath());
            capturedAuth.set(exchange.getRequestHeaders().getFirst("Authorization"));
            capturedAmzDate.set(exchange.getRequestHeaders().getFirst("X-Amz-Date"));
            capturedPayloadHash.set(exchange.getRequestHeaders().getFirst("X-Amz-Content-Sha256"));
            capturedSecurityToken.set(exchange.getRequestHeaders().getFirst("X-Amz-Security-Token"));
            capturedBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] bytes = responseBody.get().getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(statusCode.get(), bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();
    }

    @AfterEach
    void tearDown() {
        server.stop(0);
    }

    @Test
    void postsSigV4SignedConverseRequestAndParsesTextAndUsage() {
        URI baseUri = URI.create("http://127.0.0.1:" + server.getAddress().getPort());
        AwsCredentials creds = new AwsCredentials("AKIAIOSFODNN7EXAMPLE", "wJalrXUtnFEMI/K7MDENG/bPxRfiCYEXAMPLEKEY", "SESSION_TOK");
        HttpBedrockTransport transport = new HttpBedrockTransport(
                "us-east-1", baseUri, creds, new ObjectMapper(), FIXED_CLOCK);

        ConverseResponse response = transport.converse(ConverseRequest.singleTurn(
                "us.anthropic.claude-haiku-4-5-20251001-v1:0",
                "You are Hydrogen SIS assistant.",
                "What is today's attendance?",
                512));

        assertThat(response.text()).isEqualTo("Attendance rate is 96.4%.");
        assertThat(response.stopReason()).isEqualTo("end_turn");
        assertThat(response.inputTokens()).isEqualTo(120);
        assertThat(response.outputTokens()).isEqualTo(18);
        assertThat(response.toolUses()).isEmpty();

        assertThat(capturedMethod.get()).isEqualTo("POST");
        assertThat(capturedRawPath.get())
                .isEqualTo("/model/us.anthropic.claude-haiku-4-5-20251001-v1%3A0/converse");
        assertThat(capturedAmzDate.get()).isEqualTo("20261213T153000Z");
        assertThat(capturedSecurityToken.get()).isEqualTo("SESSION_TOK");
        assertThat(capturedPayloadHash.get()).hasSize(64).matches("[0-9a-f]{64}");
        assertThat(capturedAuth.get())
                .startsWith("AWS4-HMAC-SHA256 Credential=AKIAIOSFODNN7EXAMPLE/20261213/us-east-1/bedrock/aws4_request, ")
                .contains("SignedHeaders=content-type;host;x-amz-content-sha256;x-amz-date;x-amz-security-token, ")
                .contains("Signature=");

        JsonNode sentJson = new ObjectMapper().readTree(capturedBody.get());
        assertThat(sentJson.get("system").get(0).get("text").asString()).isEqualTo("You are Hydrogen SIS assistant.");
        assertThat(sentJson.get("messages").get(0).get("role").asString()).isEqualTo("user");
        assertThat(sentJson.get("messages").get(0).get("content").get(0).get("text").asString())
                .isEqualTo("What is today's attendance?");
        assertThat(sentJson.get("inferenceConfig").get("maxTokens").asInt()).isEqualTo(512);
    }

    @Test
    void parsesToolUseBlocksFromConverseResponse() {
        responseBody.set("""
                {
                  "output": {
                    "message": {
                      "role": "assistant",
                      "content": [
                        { "text": "Checking reporting.students." },
                        {
                          "toolUse": {
                            "toolUseId": "tooluse_1",
                            "name": "run_query",
                            "input": { "sql": "SELECT COUNT(*) AS total FROM reporting.students" }
                          }
                        }
                      ]
                    }
                  },
                  "stopReason": "tool_use",
                  "usage": { "inputTokens": 90, "outputTokens": 35 }
                }
                """);

        URI baseUri = URI.create("http://127.0.0.1:" + server.getAddress().getPort());
        HttpBedrockTransport transport = new HttpBedrockTransport(
                "us-west-2",
                baseUri,
                new AwsCredentials("AKIA_TEST", "SECRET_TEST", null),
                new ObjectMapper(),
                FIXED_CLOCK);

        ToolDefinition runQuery = new ToolDefinition(
                "run_query",
                "Run a read-only SQL query",
                Map.of("type", "object", "properties", Map.of("sql", Map.of("type", "string"))));
        ConverseResponse response = transport.converse(new ConverseRequest(
                "us.anthropic.claude-sonnet-4-5",
                "System",
                List.of(ConverseMessage.user("How many students?")),
                List.of(runQuery),
                1024));

        assertThat(response.stopReason()).isEqualTo("tool_use");
        assertThat(response.toolUses()).hasSize(1);
        assertThat(response.toolUses().getFirst().toolUseId()).isEqualTo("tooluse_1");
        assertThat(response.toolUses().getFirst().name()).isEqualTo("run_query");
        assertThat(response.toolUses().getFirst().input().get("sql"))
                .isEqualTo("SELECT COUNT(*) AS total FROM reporting.students");

        JsonNode sentJson = new ObjectMapper().readTree(capturedBody.get());
        assertThat(sentJson.get("toolConfig").get("tools").get(0).get("toolSpec").get("name").asString())
                .isEqualTo("run_query");
    }

    @Test
    void throwsBedrockTransportExceptionOnNon2xxResponse() {
        statusCode.set(403);
        responseBody.set("{\"message\":\"AccessDeniedException\"}");

        URI baseUri = URI.create("http://127.0.0.1:" + server.getAddress().getPort());
        HttpBedrockTransport transport = new HttpBedrockTransport(
                "us-east-1",
                baseUri,
                new AwsCredentials("AKIA_TEST", "SECRET_TEST", null),
                new ObjectMapper(),
                FIXED_CLOCK);

        assertThatThrownBy(() -> transport.converse(ConverseRequest.singleTurn("model", "", "hi", 16)))
                .isInstanceOf(BedrockTransportException.class)
                .hasMessageContaining("403");
    }

    @Test
    void sigV4SignerProducesDeterministicHexSignature() {
        AwsSigV4Signer signer = new AwsSigV4Signer(FIXED_CLOCK);
        AwsCredentials creds = new AwsCredentials("AKIDEXAMPLE", "wJalrXUtnFEMI/K7MDENG+bPxRfiCYEXAMPLEKEY", null);
        URI uri = URI.create("https://bedrock-runtime.us-east-1.amazonaws.com/model/us.anthropic.claude-haiku-4-5-20251001-v1%3A0/converse");

        Map<String, String> headers1 = signer.sign("POST", uri, "application/json", "{\"messages\":[]}", "us-east-1", "bedrock", creds);
        Map<String, String> headers2 = signer.sign("POST", uri, "application/json", "{\"messages\":[]}", "us-east-1", "bedrock", creds);

        assertThat(headers1).isEqualTo(headers2);
        assertThat(headers1.get("Authorization")).matches(
                "^AWS4-HMAC-SHA256 Credential=AKIDEXAMPLE/20261213/us-east-1/bedrock/aws4_request, SignedHeaders=[^,]+, Signature=[0-9a-f]{64}$");
    }

    @Test
    void awsCredentialsToStringRedactsSecrets() {
        AwsCredentials creds = new AwsCredentials("AKIA_PUBLIC", "TOP_SECRET_VALUE", "SESSION_TOKEN_VALUE");
        assertThat(creds.toString())
                .contains("AKIA_PUBLIC")
                .doesNotContain("TOP_SECRET_VALUE")
                .doesNotContain("SESSION_TOKEN_VALUE");
    }

    @Test
    void sigV4SignerCanonicalizesQueryParametersOrderIndependently() {
        AwsSigV4Signer signer = new AwsSigV4Signer(FIXED_CLOCK);
        AwsCredentials creds = new AwsCredentials("AKIDEXAMPLE", "wJalrXUtnFEMI/K7MDENG+bPxRfiCYEXAMPLEKEY", null);
        URI uriA = URI.create("https://bedrock-runtime.us-east-1.amazonaws.com/models?z=1&a=hello%20world&a=0");
        URI uriB = URI.create("https://bedrock-runtime.us-east-1.amazonaws.com/models?a=0&a=hello%20world&z=1");

        Map<String, String> headersA = signer.sign("GET", uriA, "", "", "us-east-1", "bedrock", creds);
        Map<String, String> headersB = signer.sign("GET", uriB, "", "", "us-east-1", "bedrock", creds);

        assertThat(headersA.get("Authorization")).isEqualTo(headersB.get("Authorization"));
    }

    @Test
    void providerRejectsTransportRegionMismatchWithZdrGate() {
        URI baseUri = URI.create("http://127.0.0.1:" + server.getAddress().getPort());
        HttpBedrockTransport transport = new HttpBedrockTransport(
                "eu-central-1",
                baseUri,
                new AwsCredentials("AKIA_TEST", "SECRET_TEST", null),
                new ObjectMapper(),
                FIXED_CLOCK);
        org.hydrogen.ai.bedrock.zdr.BedrockZdrGate gate =
                org.hydrogen.ai.bedrock.zdr.BedrockZdrGate.verifiedStatic("us-east-1", "none", FIXED_CLOCK);

        assertThatThrownBy(() -> new org.hydrogen.ai.bedrock.BedrockAiProvider(
                gate,
                transport,
                new org.hydrogen.ai.bedrock.budget.DistrictAiBudgetTracker(),
                new org.hydrogen.ai.bedrock.budget.UserRateLimiter(),
                org.hydrogen.ai.bedrock.BedrockAiProvider.DEFAULT_MODEL_ID,
                512))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("eu-central-1")
                .hasMessageContaining("us-east-1");
    }
}
