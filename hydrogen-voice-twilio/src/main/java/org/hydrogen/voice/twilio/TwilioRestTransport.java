package org.hydrogen.voice.twilio;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Zero-SDK Twilio REST API transport backed by JDK {@link HttpClient} and Jackson 3.
 */
public final class TwilioRestTransport implements OutreachTransport {

    public static final URI DEFAULT_API_BASE = URI.create("https://api.twilio.com");
    private static final Duration TIMEOUT = Duration.ofSeconds(10);

    private final String accountSid;
    private final String authToken;
    private final String fromNumber;
    private final String publicBaseUrl;
    private final URI apiBaseUri;
    private final HttpClient httpClient;
    private final ObjectMapper objectMapper;

    public TwilioRestTransport(
            String accountSid,
            String authToken,
            String fromNumber,
            String publicBaseUrl,
            ObjectMapper objectMapper) {
        this(accountSid, authToken, fromNumber, publicBaseUrl, DEFAULT_API_BASE, objectMapper);
    }

    public TwilioRestTransport(
            String accountSid,
            String authToken,
            String fromNumber,
            String publicBaseUrl,
            URI apiBaseUri,
            ObjectMapper objectMapper) {
        this.accountSid = Objects.requireNonNull(accountSid, "accountSid is required").trim();
        this.authToken = Objects.requireNonNull(authToken, "authToken is required").trim();
        this.fromNumber = PhoneNormalizer.normalize(fromNumber)
                .orElseThrow(() -> new IllegalArgumentException("Invalid Twilio fromNumber"));
        this.publicBaseUrl = publicBaseUrl == null ? "" : publicBaseUrl.trim().replaceAll("/+$", "");
        this.apiBaseUri = Objects.requireNonNull(apiBaseUri, "apiBaseUri is required");
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper is required");
        this.httpClient = HttpClient.newBuilder().connectTimeout(TIMEOUT).build();
    }

    @Override
    public TransportResult send(OutreachMessage message) {
        Objects.requireNonNull(message, "message is required");
        return switch (message.channel()) {
            case SMS -> sendSms(message);
            case VOICE -> sendVoice(message);
            case EMAIL -> TransportResult.failure(
                    "unsupported_channel", "TwilioRestTransport does not support EMAIL");
        };
    }

    private TransportResult sendSms(OutreachMessage message) {
        URI endpoint = apiBaseUri.resolve("/2010-04-01/Accounts/" + accountSid + "/Messages.json");
        Map<String, String> form = new LinkedHashMap<>();
        form.put("From", fromNumber);
        form.put("To", message.destination());
        form.put("Body", message.body());
        if (!publicBaseUrl.isEmpty()) {
            form.put("StatusCallback", publicBaseUrl + "/webhooks/twilio/status");
        }
        return postForm(endpoint, form, "sending");
    }

    private TransportResult sendVoice(OutreachMessage message) {
        if (publicBaseUrl.isEmpty()) {
            return TransportResult.failure(
                    "public_base_url_missing", "publicBaseUrl is required for Twilio voice callbacks");
        }
        URI endpoint = apiBaseUri.resolve("/2010-04-01/Accounts/" + accountSid + "/Calls.json");
        Map<String, String> form = new LinkedHashMap<>();
        form.put("From", fromNumber);
        form.put("To", message.destination());
        form.put("Url", publicBaseUrl + "/webhooks/twilio/voice");
        form.put("StatusCallback", publicBaseUrl + "/webhooks/twilio/status");
        form.put("MachineDetection", "DetectMessageEnd");
        return postForm(endpoint, form, "ringing");
    }

    private TransportResult postForm(URI endpoint, Map<String, String> form, String successStatus) {
        String encodedBody = encodeForm(form);
        String basicAuth = "Basic " + Base64.getEncoder()
                .encodeToString((accountSid + ":" + authToken).getBytes(StandardCharsets.UTF_8));

        HttpRequest request = HttpRequest.newBuilder(endpoint)
                .timeout(TIMEOUT)
                .header("Authorization", basicAuth)
                .header("Accept", "application/json")
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(encodedBody, StandardCharsets.UTF_8))
                .build();

        try {
            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            int status = response.statusCode();
            JsonNode json = parseJsonQuietly(response.body());
            if (status >= 200 && status < 300) {
                String sid = json != null && json.hasNonNull("sid") ? json.get("sid").asString().trim() : "";
                if (sid.isEmpty()) {
                    return TransportResult.failure(
                            "invalid_response", "Twilio API returned HTTP " + status + " without a resource SID");
                }
                return TransportResult.success(sid, successStatus);
            }
            String code = json != null && json.hasNonNull("code") ? json.get("code").asString() : "http_" + status;
            String msg = json != null && json.hasNonNull("message")
                    ? json.get("message").asString()
                    : "Twilio API returned HTTP " + status;
            return TransportResult.failure(code, msg);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            return TransportResult.failure("interrupted", "Twilio API request interrupted");
        } catch (IOException ex) {
            return TransportResult.failure("network_error", "Twilio API request failed: " + ex.getMessage());
        }
    }

    private JsonNode parseJsonQuietly(String body) {
        if (body == null || body.isBlank()) {
            return null;
        }
        try {
            return objectMapper.readTree(body);
        } catch (RuntimeException ex) {
            return null;
        }
    }

    private static String encodeForm(Map<String, String> form) {
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, String> entry : form.entrySet()) {
            if (!sb.isEmpty()) {
                sb.append('&');
            }
            sb.append(URLEncoder.encode(entry.getKey(), StandardCharsets.UTF_8));
            sb.append('=');
            sb.append(URLEncoder.encode(entry.getValue() == null ? "" : entry.getValue(), StandardCharsets.UTF_8));
        }
        return sb.toString();
    }
}
