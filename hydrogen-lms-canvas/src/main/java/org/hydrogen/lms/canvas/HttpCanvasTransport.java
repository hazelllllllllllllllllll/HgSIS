package org.hydrogen.lms.canvas;

import java.io.IOException;
import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.DateTimeException;
import java.time.Duration;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * JDK {@link HttpClient} + Jackson 3 transport for Canvas LMS {@code submissions/update_grades}.
 *
 * <p>Enforces redirect prohibition ({@link HttpClient.Redirect#NEVER}), pre-connect DNS SSRF verification,
 * {@code Idempotency-Key} propagation, bounded retries on HTTP {@code 429}/{@code 503} respecting
 * {@code Retry-After} up to policy cap, and bearer-token scrubbing across all error paths.
 */
public final class HttpCanvasTransport implements CanvasTransport {

    private static final String CONTENT_TYPE = "application/json";
    private static final int MAX_ERROR_SNIPPET_CHARS = 240;
    private static final long MAX_RESPONSE_BODY_BYTES = 65_536L;

    @FunctionalInterface
    public interface RetrySleeper {
        void sleep(Duration delay) throws InterruptedException;
    }

    @FunctionalInterface
    public interface HostResolver {
        InetAddress[] resolve(String host) throws UnknownHostException;
    }

    private final CanvasConfig config;
    private final ObjectMapper objectMapper;
    private final Clock clock;
    private final RetrySleeper sleeper;
    private final HostResolver hostResolver;
    private final HttpClient httpClient;

    public HttpCanvasTransport(CanvasConfig config) {
        this(
                config,
                new ObjectMapper(),
                Clock.systemUTC(),
                delay -> {
                    long millis = delay.toMillis();
                    if (millis > 0) {
                        Thread.sleep(millis);
                    }
                },
                InetAddress::getAllByName);
    }

    public HttpCanvasTransport(
            CanvasConfig config,
            ObjectMapper objectMapper,
            Clock clock,
            RetrySleeper sleeper,
            HostResolver hostResolver) {
        this.config = Objects.requireNonNull(config, "config");
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.sleeper = Objects.requireNonNull(sleeper, "sleeper");
        this.hostResolver = Objects.requireNonNull(hostResolver, "hostResolver");
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(config.retryPolicy().requestTimeout())
                .followRedirects(HttpClient.Redirect.NEVER)
                .proxy(HttpClient.Builder.NO_PROXY)
                .build();
    }

    @Override
    public CanvasGradeBatchResponse submitGrades(CanvasGradeBatchRequest request) {
        Objects.requireNonNull(request, "request");
        CanvasEndpointValidator.requireSafePathSegment(request.courseId(), "courseId");
        CanvasEndpointValidator.requireSafePathSegment(request.assignmentId(), "assignmentId");

        verifyResolvedHostAddresses();

        URI endpoint = URI.create(config.baseUri()
                + "/api/v1/courses/"
                + request.courseId()
                + "/assignments/"
                + request.assignmentId()
                + "/submissions/update_grades");
        String jsonPayload = serializePayload(request);
        CanvasRetryPolicy policy = config.retryPolicy();

        HttpRequest httpRequest = HttpRequest.newBuilder(endpoint)
                .timeout(policy.requestTimeout())
                .header("Content-Type", CONTENT_TYPE)
                .header("Accept", CONTENT_TYPE)
                .header("Authorization", "Bearer " + config.bearerToken())
                .header("Idempotency-Key", request.idempotencyKey())
                .POST(HttpRequest.BodyPublishers.ofString(jsonPayload, StandardCharsets.UTF_8))
                .build();

        for (int attempt = 0; ; attempt++) {
            if (attempt > 0) {
                verifyResolvedHostAddresses();
            }
            HttpResponse<String> response;
            try {
                response = httpClient.send(
                        httpRequest,
                        HttpResponse.BodyHandlers.limiting(
                                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8),
                                MAX_RESPONSE_BODY_BYTES));
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                throw new CanvasTransportException("Canvas update_grades request interrupted");
            } catch (IOException ex) {
                throw new CanvasTransportException(
                        "Canvas update_grades network error: " + redactSecrets(ex.getMessage()));
            }

            int status = response.statusCode();
            if (status >= 200 && status < 300) {
                return parseSuccessResponse(status, response.body());
            }

            if (isRetryableStatus(status) && attempt < policy.maxRetries()) {
                Duration delay = computeRetryDelay(
                        response.headers().firstValue("Retry-After"),
                        attempt,
                        policy);
                try {
                    sleeper.sleep(delay);
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                    throw new CanvasTransportException("Canvas update_grades retry sleep interrupted");
                }
                continue;
            }

            throw new CanvasTransportException(
                    status,
                    "Canvas update_grades returned HTTP " + status + ": " + sanitizeErrorBody(response.body()));
        }
    }

    private void verifyResolvedHostAddresses() {
        String host = config.baseUri().getHost();
        if (host == null || host.isBlank()) {
            throw new CanvasTransportException("Canvas endpoint host is missing");
        }
        String lookupHost = host.startsWith("[") && host.endsWith("]")
                ? host.substring(1, host.length() - 1)
                : host;
        InetAddress[] addresses;
        try {
            addresses = hostResolver.resolve(lookupHost);
        } catch (UnknownHostException ex) {
            throw new CanvasTransportException("Unable to resolve Canvas endpoint host");
        }
        if (addresses == null || addresses.length == 0) {
            throw new CanvasTransportException("Canvas endpoint host resolved to zero addresses");
        }
        for (InetAddress address : addresses) {
            try {
                CanvasEndpointValidator.validateResolvedAddress(address, config.isLoopbackTestMode());
            } catch (IllegalArgumentException ex) {
                throw new CanvasTransportException("Canvas endpoint SSRF guard blocked host resolution: "
                        + redactSecrets(ex.getMessage()));
            }
        }
    }

    private String serializePayload(CanvasGradeBatchRequest request) {
        Map<String, Object> gradeData = new LinkedHashMap<>();
        for (CanvasGradeBatchRequest.StudentGradeUpdate update : request.updates()) {
            String postedGrade = update.score() == null ? "" : update.score().toPlainString();
            gradeData.put(update.studentRef(), Map.of("posted_grade", postedGrade));
        }
        try {
            return objectMapper.writeValueAsString(Map.of("grade_data", gradeData));
        } catch (RuntimeException ex) {
            throw new CanvasTransportException("Failed to serialize Canvas update_grades payload");
        }
    }

    private CanvasGradeBatchResponse parseSuccessResponse(int status, String body) {
        if (body == null || body.isBlank()) {
            return new CanvasGradeBatchResponse(status, "", "queued");
        }
        try {
            JsonNode root = objectMapper.readTree(body);
            if (root == null || !root.isObject()) {
                return new CanvasGradeBatchResponse(status, "", "queued");
            }
            String progressId = root.hasNonNull("id") ? root.get("id").asString("") : "";
            String workflowState = root.hasNonNull("workflow_state")
                    ? root.get("workflow_state").asString("queued")
                    : "queued";
            return new CanvasGradeBatchResponse(status, progressId, workflowState);
        } catch (RuntimeException ex) {
            throw new CanvasTransportException("Failed to parse Canvas update_grades JSON response");
        }
    }

    private static boolean isRetryableStatus(int status) {
        return status == 429 || status == 503;
    }

    private Duration computeRetryDelay(
            Optional<String> retryAfterHeader,
            int attempt,
            CanvasRetryPolicy policy) {
        Duration candidate = retryAfterHeader
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .flatMap(this::parseRetryAfter)
                .orElseGet(() -> exponentialBackoff(attempt, policy.initialBackoff(), policy.maxRetryDelay()));

        if (candidate.isNegative()) {
            candidate = Duration.ZERO;
        }
        if (candidate.compareTo(policy.maxRetryDelay()) > 0) {
            return policy.maxRetryDelay();
        }
        return candidate;
    }

    private Optional<Duration> parseRetryAfter(String value) {
        try {
            long seconds = Long.parseLong(value);
            if (seconds < 0) {
                return Optional.of(Duration.ZERO);
            }
            // Clamp huge values safely before Duration.ofSeconds multiplication overflow
            long safeSeconds = Math.min(seconds, 86_400L);
            return Optional.of(Duration.ofSeconds(safeSeconds));
        } catch (NumberFormatException ignored) {
            // Fall through to HTTP-date parsing
        }
        try {
            ZonedDateTime target = ZonedDateTime.parse(value, DateTimeFormatter.RFC_1123_DATE_TIME);
            Duration delta = Duration.between(clock.instant(), target.toInstant());
            return Optional.of(delta.isNegative() ? Duration.ZERO : delta);
        } catch (DateTimeException ignored) {
            return Optional.empty();
        }
    }

    private static Duration exponentialBackoff(int attempt, Duration initial, Duration cap) {
        int shift = Math.min(Math.max(attempt, 0), 10);
        long multiplier = 1L << shift;
        long baseMillis = Math.max(1L, initial.toMillis());
        long capMillis = Math.max(1L, cap.toMillis());
        long computed = baseMillis > capMillis / multiplier ? capMillis : baseMillis * multiplier;
        return Duration.ofMillis(Math.min(computed, capMillis));
    }

    private String sanitizeErrorBody(String rawBody) {
        if (rawBody == null || rawBody.isBlank()) {
            return "<empty>";
        }
        String scrubbed = redactSecrets(rawBody).replace('\r', ' ').replace('\n', ' ').trim();
        if (scrubbed.length() > MAX_ERROR_SNIPPET_CHARS) {
            return scrubbed.substring(0, MAX_ERROR_SNIPPET_CHARS) + "...";
        }
        return scrubbed;
    }

    private String redactSecrets(String input) {
        if (input == null || input.isEmpty()) {
            return "";
        }
        return input.replace(config.bearerToken(), "[REDACTED]");
    }
}
