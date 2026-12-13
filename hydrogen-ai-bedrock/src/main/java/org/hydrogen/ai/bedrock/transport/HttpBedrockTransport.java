package org.hydrogen.ai.bedrock.transport;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Zero-SDK AWS Bedrock Converse API transport backed by JDK {@link HttpClient}, {@link AwsSigV4Signer},
 * and Jackson 3 ({@code tools.jackson.*}).
 */
public final class HttpBedrockTransport implements BedrockTransport {

    private static final String SERVICE_NAME = "bedrock";
    private static final String CONTENT_TYPE = "application/json";
    private static final Duration TIMEOUT = Duration.ofSeconds(30);
    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {};

    private final String region;
    private final URI endpointBase;
    private final AwsCredentials credentials;
    private final ObjectMapper objectMapper;
    private final AwsSigV4Signer signer;
    private final HttpClient httpClient;

    public HttpBedrockTransport(String region, AwsCredentials credentials, ObjectMapper objectMapper) {
        this(
                region,
                URI.create("https://bedrock-runtime." + Objects.requireNonNull(region, "region").trim()
                        + ".amazonaws.com"),
                credentials,
                objectMapper,
                Clock.systemUTC());
    }

    public HttpBedrockTransport(
            String region,
            URI endpointBase,
            AwsCredentials credentials,
            ObjectMapper objectMapper,
            Clock clock) {
        this.region = Objects.requireNonNull(region, "region").trim();
        this.endpointBase = Objects.requireNonNull(endpointBase, "endpointBase");
        this.credentials = Objects.requireNonNull(credentials, "credentials");
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper");
        this.signer = new AwsSigV4Signer(Objects.requireNonNull(clock, "clock"));
        this.httpClient = HttpClient.newBuilder().connectTimeout(TIMEOUT).build();
    }

    @Override
    public Optional<String> region() {
        return Optional.of(region);
    }

    @Override
    public ConverseResponse converse(ConverseRequest request) {
        Objects.requireNonNull(request, "request");
        String encodedModel = URLEncoder.encode(request.modelId(), StandardCharsets.UTF_8).replace("+", "%20");
        URI endpoint = endpointBase.resolve("/model/" + encodedModel + "/converse");
        String jsonBody = serializeRequest(request);

        Map<String, String> signedHeaders =
                signer.sign("POST", endpoint, CONTENT_TYPE, jsonBody, region, SERVICE_NAME, credentials);

        HttpRequest.Builder builder = HttpRequest.newBuilder(endpoint)
                .timeout(TIMEOUT)
                .header("Content-Type", CONTENT_TYPE)
                .header("Accept", CONTENT_TYPE)
                .POST(HttpRequest.BodyPublishers.ofString(jsonBody, StandardCharsets.UTF_8));
        signedHeaders.forEach(builder::header);

        try {
            HttpResponse<String> response = httpClient.send(builder.build(), HttpResponse.BodyHandlers.ofString());
            int status = response.statusCode();
            if (status < 200 || status >= 300) {
                throw new BedrockTransportException(
                        status, "Bedrock Converse returned HTTP " + status + ": " + response.body());
            }
            return parseResponse(response.body());
        } catch (BedrockTransportException ex) {
            throw ex;
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new BedrockTransportException("Bedrock Converse request interrupted", ex);
        } catch (IOException ex) {
            throw new BedrockTransportException("Bedrock Converse network error: " + ex.getMessage(), ex);
        } catch (RuntimeException ex) {
            throw new BedrockTransportException("Bedrock Converse response parse failed: " + ex.getMessage(), ex);
        }
    }

    private String serializeRequest(ConverseRequest request) {
        Map<String, Object> payload = new LinkedHashMap<>();
        if (!request.systemPrompt().isEmpty()) {
            payload.put("system", List.of(Map.of("text", request.systemPrompt())));
        }

        List<Map<String, Object>> messagesJson = new ArrayList<>();
        for (ConverseMessage msg : request.messages()) {
            List<Map<String, Object>> blocks = new ArrayList<>();
            for (ContentBlock block : msg.content()) {
                blocks.add(serializeBlock(block));
            }
            messagesJson.add(Map.of("role", msg.role(), "content", blocks));
        }
        payload.put("messages", messagesJson);
        payload.put("inferenceConfig", Map.of("maxTokens", request.maxTokens()));

        if (!request.tools().isEmpty()) {
            List<Map<String, Object>> toolsJson = new ArrayList<>();
            for (ToolDefinition tool : request.tools()) {
                Map<String, Object> toolSpec = new LinkedHashMap<>();
                toolSpec.put("name", tool.name());
                toolSpec.put("description", tool.description());
                toolSpec.put("inputSchema", Map.of("json", tool.inputSchema()));
                toolsJson.add(Map.of("toolSpec", toolSpec));
            }
            payload.put("toolConfig", Map.of("tools", toolsJson));
        }
        return objectMapper.writeValueAsString(payload);
    }

    private Map<String, Object> serializeBlock(ContentBlock block) {
        return switch (block) {
            case ContentBlock.Text text -> Map.of("text", text.text());
            case ContentBlock.ToolUse use -> Map.of(
                    "toolUse",
                    Map.of("toolUseId", use.toolUseId(), "name", use.name(), "input", use.input()));
            case ContentBlock.ToolResult res -> {
                Map<String, Object> tr = new LinkedHashMap<>();
                tr.put("toolUseId", res.toolUseId());
                tr.put("content", List.of(Map.of("text", res.contentJson())));
                tr.put("status", res.isError() ? "error" : "success");
                yield Map.of("toolResult", tr);
            }
        };
    }

    private ConverseResponse parseResponse(String body) {
        JsonNode root = objectMapper.readTree(body);
        if (root == null || !root.isObject()) {
            throw new BedrockTransportException("Bedrock Converse returned empty or non-object JSON");
        }
        String stopReason = root.hasNonNull("stopReason") ? root.get("stopReason").asString() : "end_turn";
        int inputTokens = root.path("usage").path("inputTokens").asInt(0);
        int outputTokens = root.path("usage").path("outputTokens").asInt(0);

        StringBuilder textOut = new StringBuilder();
        List<ContentBlock.ToolUse> toolUses = new ArrayList<>();
        JsonNode content = root.path("output").path("message").path("content");
        if (content.isArray()) {
            for (JsonNode block : content) {
                if (block.hasNonNull("text")) {
                    textOut.append(block.get("text").asString());
                } else if (block.hasNonNull("toolUse")) {
                    JsonNode tu = block.get("toolUse");
                    String id = tu.path("toolUseId").asString("");
                    String name = tu.path("name").asString("");
                    Map<String, Object> input = tu.hasNonNull("input") && tu.get("input").isObject()
                            ? objectMapper.convertValue(tu.get("input"), MAP_TYPE)
                            : Map.of();
                    toolUses.add(new ContentBlock.ToolUse(id, name, input));
                }
            }
        }
        return new ConverseResponse(textOut.toString(), toolUses, stopReason, inputTokens, outputTokens);
    }
}
