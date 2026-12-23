package org.hydrogen.ai.bedrock.zdr;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Clock;
import java.time.Duration;
import java.util.Map;
import java.util.Objects;
import org.hydrogen.ai.bedrock.transport.AwsCredentials;
import org.hydrogen.ai.bedrock.transport.AwsSigV4Signer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Live AWS Bedrock Control Plane probe for {@code GetModelInvocationLoggingConfiguration}
 * ({@code GET https://bedrock.<region>.amazonaws.com/logging/modelinvocations}) signed with
 * pure-JDK AWS SigV4 ({@link AwsSigV4Signer}) and parsed via Jackson 3.
 */
public final class HttpZdrPostureProbe implements ZdrPostureProbe {

    private static final String SERVICE_NAME = "bedrock";
    private static final String LOGGING_CONFIG_PATH = "/logging/modelinvocations";
    private static final Duration TIMEOUT = Duration.ofSeconds(10);

    private final String region;
    private final URI endpoint;
    private final AwsCredentials credentials;
    private final AwsSigV4Signer signer;
    private final String bearerToken;
    private final ObjectMapper objectMapper;
    private final HttpClient httpClient;

    /**
     * Primary AWS SigV4 probe targeting the real Bedrock Control Plane API
     * {@code GET https://bedrock.<region>.amazonaws.com/logging/modelinvocations}.
     */
    public HttpZdrPostureProbe(String region, AwsCredentials credentials, ObjectMapper objectMapper) {
        this(
                region,
                URI.create("https://bedrock." + requireRegion(region) + ".amazonaws.com"),
                credentials,
                objectMapper,
                Clock.systemUTC());
    }

    /**
     * Primary AWS SigV4 probe with configurable endpoint base and {@link Clock} for deterministic
     * signature verification and loopback testing.
     */
    public HttpZdrPostureProbe(
            String region,
            URI endpointBase,
            AwsCredentials credentials,
            ObjectMapper objectMapper,
            Clock clock) {
        this.region = requireRegion(region);
        this.endpoint = Objects.requireNonNull(endpointBase, "endpointBase").resolve(LOGGING_CONFIG_PATH);
        this.credentials = Objects.requireNonNull(credentials, "credentials");
        this.signer = new AwsSigV4Signer(Objects.requireNonNull(clock, "clock"));
        this.bearerToken = null;
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper");
        this.httpClient = HttpClient.newBuilder().connectTimeout(TIMEOUT).build();
    }

    /**
     * @deprecated Use {@link #HttpZdrPostureProbe(String, AwsCredentials, ObjectMapper)} which signs
     *             the live AWS Bedrock {@code GetModelInvocationLoggingConfiguration} API with SigV4.
     */
    @Deprecated
    public HttpZdrPostureProbe(String region, String bearerToken, ObjectMapper objectMapper) {
        this(
                URI.create("https://bedrock." + Objects.requireNonNull(region, "region").trim()
                        + ".amazonaws.com/data-retention"),
                bearerToken,
                objectMapper);
    }

    /**
     * @deprecated Use {@link #HttpZdrPostureProbe(String, URI, AwsCredentials, ObjectMapper, Clock)}
     *             which signs the live AWS Bedrock {@code GetModelInvocationLoggingConfiguration} API with SigV4.
     */
    @Deprecated
    public HttpZdrPostureProbe(URI endpoint, String bearerToken, ObjectMapper objectMapper) {
        this.region = null;
        this.endpoint = Objects.requireNonNull(endpoint, "endpoint");
        this.credentials = null;
        this.signer = null;
        this.bearerToken = bearerToken == null ? "" : bearerToken.trim();
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper");
        this.httpClient = HttpClient.newBuilder().connectTimeout(TIMEOUT).build();
    }

    @Override
    public String inspectRetentionMode() {
        if (credentials != null) {
            return inspectWithSigV4();
        }
        return inspectWithLegacyBearer();
    }

    private String inspectWithSigV4() {
        Map<String, String> signedHeaders =
                signer.sign("GET", endpoint, null, "", region, SERVICE_NAME, credentials);
        HttpRequest.Builder builder = HttpRequest.newBuilder(endpoint)
                .timeout(TIMEOUT)
                .header("Accept", "application/json")
                .GET();
        signedHeaders.forEach(builder::header);

        try {
            HttpResponse<String> response = httpClient.send(builder.build(), HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() != 200) {
                throw new IllegalStateException(
                        "Bedrock GetModelInvocationLoggingConfiguration returned HTTP " + response.statusCode());
            }
            JsonNode root = objectMapper.readTree(response.body());
            return parseInvocationLoggingMode(root);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Bedrock invocation logging check interrupted", ex);
        } catch (IOException ex) {
            throw new IllegalStateException(
                    "Could not reach Bedrock invocation logging endpoint: " + ex.getMessage(), ex);
        } catch (RuntimeException ex) {
            if (ex instanceof IllegalStateException) {
                throw ex;
            }
            throw new IllegalStateException("Bedrock invocation logging response was invalid JSON", ex);
        }
    }

    private String inspectWithLegacyBearer() {
        if (bearerToken == null || bearerToken.isEmpty()) {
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

    static String parseInvocationLoggingMode(JsonNode root) {
        if (root == null || !root.isObject()) {
            throw new IllegalStateException("Bedrock invocation logging response was not a JSON object");
        }
        JsonNode loggingConfig = root.get("loggingConfig");
        if (loggingConfig == null || loggingConfig.isNull()) {
            return "none";
        }
        if (!loggingConfig.isObject()) {
            throw new IllegalStateException("Bedrock invocation logging 'loggingConfig' must be a JSON object or null");
        }

        boolean hasS3 = hasDestinationConfig(loggingConfig, "s3Config");
        boolean hasCloudWatch = hasDestinationConfig(loggingConfig, "cloudWatchConfig");
        if (!hasS3 && !hasCloudWatch) {
            return "none";
        }

        int deliveryFlagCount = 0;
        boolean anyDeliveryEnabled = false;
        for (Map.Entry<String, JsonNode> entry : loggingConfig.properties()) {
            if (entry.getKey().endsWith("DataDeliveryEnabled")) {
                JsonNode val = entry.getValue();
                if (val != null && !val.isNull()) {
                    deliveryFlagCount++;
                    if (!val.isBoolean() || val.booleanValue()) {
                        anyDeliveryEnabled = true;
                    }
                }
            }
        }
        if (deliveryFlagCount > 0 && !anyDeliveryEnabled) {
            return "none";
        }

        if (hasS3 && hasCloudWatch) {
            return "both";
        }
        return hasS3 ? "s3" : "cloudwatch";
    }

    private static boolean hasDestinationConfig(JsonNode loggingConfig, String fieldName) {
        JsonNode node = loggingConfig.get(fieldName);
        if (node == null || node.isNull()) {
            return false;
        }
        if (!node.isObject()) {
            throw new IllegalStateException("Bedrock invocation logging '" + fieldName + "' must be a JSON object");
        }
        return true;
    }

    private static String requireRegion(String region) {
        String trimmed = Objects.requireNonNull(region, "region").trim();
        if (trimmed.isEmpty()) {
            throw new IllegalArgumentException("AWS Bedrock region must not be blank");
        }
        return trimmed;
    }
}
