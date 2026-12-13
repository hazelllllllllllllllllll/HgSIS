package org.hydrogen.ai.bedrock.zdr;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Objects;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Live HTTP probe for {@code GET https://bedrock.<region>.amazonaws.com/data-retention} using JDK
 * {@link HttpClient} and Jackson 3.
 */
public final class HttpZdrPostureProbe implements ZdrPostureProbe {

    private static final Duration TIMEOUT = Duration.ofSeconds(10);

    private final URI endpoint;
    private final String bearerToken;
    private final ObjectMapper objectMapper;
    private final HttpClient httpClient;

    public HttpZdrPostureProbe(String region, String bearerToken, ObjectMapper objectMapper) {
        this(URI.create("https://bedrock." + Objects.requireNonNull(region, "region").trim()
                + ".amazonaws.com/data-retention"), bearerToken, objectMapper);
    }

    public HttpZdrPostureProbe(URI endpoint, String bearerToken, ObjectMapper objectMapper) {
        this.endpoint = Objects.requireNonNull(endpoint, "endpoint");
        this.bearerToken = bearerToken == null ? "" : bearerToken.trim();
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper");
        this.httpClient = HttpClient.newBuilder().connectTimeout(TIMEOUT).build();
    }

    @Override
    public String inspectRetentionMode() {
        if (bearerToken.isEmpty()) {
            throw new IllegalStateException("Bedrock bearer token is not configured");
        }
        HttpRequest request = HttpRequest.newBuilder(endpoint)
                .timeout(TIMEOUT)
                .header("Authorization", "Bearer " + bearerToken)
                .header("Accept", "application/json")
                .GET()
                .build();
        try {
            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() != 200) {
                throw new IllegalStateException(
                        "Bedrock data-retention check returned HTTP " + response.statusCode());
            }
            JsonNode root = objectMapper.readTree(response.body());
            if (root == null || !root.isObject() || !root.hasNonNull("mode")) {
                throw new IllegalStateException("Bedrock data-retention response missing 'mode' field");
            }
            return root.get("mode").asString();
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Bedrock data-retention check interrupted", ex);
        } catch (IOException ex) {
            throw new IllegalStateException("Could not reach Bedrock data-retention endpoint: " + ex.getMessage(), ex);
        } catch (RuntimeException ex) {
            if (ex instanceof IllegalStateException) {
                throw ex;
            }
            throw new IllegalStateException("Bedrock data-retention response was invalid JSON", ex);
        }
    }
}
