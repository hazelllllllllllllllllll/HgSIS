package org.hydrogen.ai.bedrock.zdr;

import java.net.URI;
import java.time.Clock;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import org.hydrogen.ai.bedrock.transport.AwsCredentials;
import org.hydrogen.spi.AiProvider.ZdrStatus;
import org.hydrogen.spi.integrations.IntegrationHealthProbe;
import org.hydrogen.spi.integrations.IntegrationHealthResult;
import tools.jackson.databind.ObjectMapper;

/**
 * Separable {@link IntegrationHealthProbe} SPI plugin for Amazon Bedrock Zero-Data-Retention
 * verification ({@code serviceKey = "bedrock"}).
 *
 * <p>Executes {@link BedrockZdrGate#verify()} and reports measured probe latency and factual ZDR
 * posture. Returns {@link IntegrationHealthResult#healthy(int, String, Map)} ONLY when
 * {@link ZdrStatus#VERIFIED}; fails closed via {@link IntegrationHealthResult#attention} on
 * {@link ZdrStatus#NOT_VERIFIED}, {@link ZdrStatus#UNKNOWN}, unapproved regions, or probe errors.
 */
public final class BedrockZdrIntegrationHealthProbe implements IntegrationHealthProbe {

    public static final String SERVICE_KEY = "bedrock";

    private final BedrockZdrGate zdrGate;

    /**
     * Public no-arg constructor required by {@link java.util.ServiceLoader}.
     * Builds a SigV4-backed {@link BedrockZdrGate} when {@code AWS_REGION} (or {@code AWS_DEFAULT_REGION}),
     * {@code AWS_ACCESS_KEY_ID}, and {@code AWS_SECRET_ACCESS_KEY} are configured; otherwise fails closed
     * via {@link BedrockZdrGate#unconfigured()}.
     */
    public BedrockZdrIntegrationHealthProbe() {
        this(buildGateFromEnvironment(System::getenv, new ObjectMapper(), Clock.systemUTC()));
    }

    public BedrockZdrIntegrationHealthProbe(BedrockZdrGate zdrGate) {
        this.zdrGate = Objects.requireNonNull(zdrGate, "zdrGate");
    }

    static BedrockZdrIntegrationHealthProbe fromEnvironment(
            Function<String, String> env, ObjectMapper objectMapper, Clock clock) {
        return new BedrockZdrIntegrationHealthProbe(buildGateFromEnvironment(env, objectMapper, clock));
    }

    @Override
    public String serviceKey() {
        return SERVICE_KEY;
    }

    @Override
    public IntegrationHealthResult checkHealth(long districtId) {
        long startNanos = System.nanoTime();
        ZdrVerificationResult result;
        try {
            result = zdrGate.verify();
        } catch (RuntimeException ex) {
            int latencyMs = elapsedMs(startNanos);
            String regionLabel = formatRegion(zdrGate.region());
            String reason = "Bedrock ZDR health probe error: " + safeMessage(ex);
            Map<String, String> facts = buildFacts(regionLabel, "unknown", ZdrStatus.UNKNOWN, Instant.now());
            return IntegrationHealthResult.attention(latencyMs, reason, facts, List.of(reason));
        }

        int latencyMs = elapsedMs(startNanos);
        String regionLabel = formatRegion(result.region());
        String modeLabel = (result.retentionMode() == null || result.retentionMode().isBlank())
                ? "unknown"
                : result.retentionMode();
        Map<String, String> facts = buildFacts(regionLabel, modeLabel, result.status(), result.checkedAt());

        String summary = (result.reason() == null || result.reason().isBlank())
                ? "Bedrock ZDR posture status: " + result.status().name()
                : result.reason();

        if (result.status() == ZdrStatus.VERIFIED) {
            return IntegrationHealthResult.healthy(latencyMs, summary, facts);
        }
        return IntegrationHealthResult.attention(latencyMs, summary, facts, List.of(summary));
    }

    private static BedrockZdrGate buildGateFromEnvironment(
            Function<String, String> env, ObjectMapper objectMapper, Clock clock) {
        String region = firstNonBlank(env.apply("AWS_REGION"), env.apply("AWS_DEFAULT_REGION"));
        String accessKey = trimOrEmpty(env.apply("AWS_ACCESS_KEY_ID"));
        String secretKey = trimOrEmpty(env.apply("AWS_SECRET_ACCESS_KEY"));
        String sessionToken = trimOrEmpty(env.apply("AWS_SESSION_TOKEN"));

        if (region.isEmpty() || accessKey.isEmpty() || secretKey.isEmpty()) {
            return BedrockZdrGate.unconfigured();
        }
        AwsCredentials credentials = new AwsCredentials(
                accessKey, secretKey, sessionToken.isEmpty() ? null : sessionToken);
        HttpZdrPostureProbe probe = new HttpZdrPostureProbe(
                region,
                URI.create("https://bedrock." + region + ".amazonaws.com"),
                credentials,
                objectMapper,
                clock);
        return new BedrockZdrGate(region, probe, clock);
    }

    private static Map<String, String> buildFacts(
            String region, String loggingMode, ZdrStatus status, Instant checkedAt) {
        Map<String, String> facts = new LinkedHashMap<>();
        facts.put("AWS Region", region);
        facts.put("Invocation Logging Mode", loggingMode);
        facts.put("ZDR Gate", status.name());
        facts.put("Checked At", checkedAt.toString());
        return facts;
    }

    private static String formatRegion(String region) {
        return (region == null || region.isBlank()) ? "unconfigured" : region.trim();
    }

    private static String firstNonBlank(String a, String b) {
        String t1 = trimOrEmpty(a);
        return !t1.isEmpty() ? t1 : trimOrEmpty(b);
    }

    private static String trimOrEmpty(String value) {
        return value == null ? "" : value.trim();
    }

    private static String safeMessage(Throwable ex) {
        String msg = ex.getMessage();
        return (msg == null || msg.isBlank()) ? ex.getClass().getSimpleName() : msg;
    }

    private static int elapsedMs(long startNanos) {
        return (int) Math.max(0L, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos));
    }
}
