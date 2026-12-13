package org.hydrogen.ai.bedrock.zdr;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import org.hydrogen.spi.AiProvider.ZdrStatus;

/**
 * Hard Zero-Data-Retention ({@code mode = none}) gate for AWS Bedrock.
 *
 * <p>Returns {@link ZdrStatus#VERIFIED} ONLY when:
 * <ol>
 *   <li>the AWS region is an approved US Bedrock region ({@code us-east-1}, {@code us-east-2}, {@code us-west-2}),</li>
 *   <li>the verified invocation-logging / data-retention mode is strictly {@code "none"}, and</li>
 *   <li>the last verification is within the freshness window (default 25 hours).</li>
 * </ol>
 *
 * <p>Any other logging mode ({@code "s3"}, {@code "cloudwatch"}, {@code "both"}, blank, unknown, or probe failure)
 * fails closed and throws {@link ZdrGateBlockedException} before any student-data request reaches Bedrock.
 */
public final class BedrockZdrGate {

    public static final Set<String> APPROVED_US_REGIONS = Set.of("us-east-1", "us-east-2", "us-west-2");
    public static final Duration DEFAULT_MAX_AGE = Duration.ofHours(25);

    private final String region;
    private final ZdrPostureProbe probe;
    private final Clock clock;
    private final Duration maxAge;
    private final AtomicReference<ZdrVerificationResult> lastResult = new AtomicReference<>();

    public BedrockZdrGate(String region, ZdrPostureProbe probe) {
        this(region, probe, Clock.systemUTC(), DEFAULT_MAX_AGE);
    }

    public BedrockZdrGate(String region, ZdrPostureProbe probe, Clock clock) {
        this(region, probe, clock, DEFAULT_MAX_AGE);
    }

    public BedrockZdrGate(String region, ZdrPostureProbe probe, Clock clock, Duration maxAge) {
        this.region = region == null ? "" : region.trim();
        this.probe = Objects.requireNonNull(probe, "probe");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.maxAge = Objects.requireNonNull(maxAge, "maxAge");
    }

    /** Unconfigured gate that always fails closed with {@link ZdrStatus#UNKNOWN}. */
    public static BedrockZdrGate unconfigured() {
        return new BedrockZdrGate("", () -> null, Clock.systemUTC(), DEFAULT_MAX_AGE);
    }

    /** Convenience factory that immediately runs one verification pass against a static mode string. */
    public static BedrockZdrGate verifiedStatic(String region, String retentionMode, Clock clock) {
        BedrockZdrGate gate = new BedrockZdrGate(region, () -> retentionMode, clock, DEFAULT_MAX_AGE);
        gate.verify();
        return gate;
    }

    public String region() {
        return region;
    }

    /** Runs the probe and records the new verification posture atomically. */
    public ZdrVerificationResult verify() {
        Instant now = clock.instant();
        if (!APPROVED_US_REGIONS.contains(region)) {
            ZdrVerificationResult rejected = new ZdrVerificationResult(
                    ZdrStatus.NOT_VERIFIED,
                    region,
                    null,
                    "AWS region '" + region + "' is not an approved US Bedrock region " + APPROVED_US_REGIONS + ".",
                    now);
            lastResult.set(rejected);
            return rejected;
        }

        String mode;
        try {
            mode = probe.inspectRetentionMode();
        } catch (RuntimeException ex) {
            ZdrVerificationResult failed = new ZdrVerificationResult(
                    ZdrStatus.UNKNOWN,
                    region,
                    null,
                    "Bedrock ZDR posture probe failed: " + ex.getMessage(),
                    now);
            lastResult.set(failed);
            return failed;
        }

        ZdrVerificationResult evaluated = evaluateMode(mode, now);
        lastResult.set(evaluated);
        return evaluated;
    }

    private ZdrVerificationResult evaluateMode(String rawMode, Instant checkedAt) {
        if (rawMode == null || rawMode.isBlank() || "unknown".equalsIgnoreCase(rawMode.trim())) {
            return new ZdrVerificationResult(
                    ZdrStatus.UNKNOWN,
                    region,
                    rawMode,
                    "AWS Bedrock data-retention mode is unknown or blank; expected 'none'.",
                    checkedAt);
        }
        if ("none".equals(rawMode)) {
            return new ZdrVerificationResult(
                    ZdrStatus.VERIFIED,
                    region,
                    "none",
                    "AWS Bedrock Zero-Data-Retention verified (mode = none, region = " + region + ").",
                    checkedAt);
        }
        return new ZdrVerificationResult(
                ZdrStatus.NOT_VERIFIED,
                region,
                rawMode,
                "AWS Bedrock invocation logging / data-retention mode is '" + rawMode + "', not 'none'.",
                checkedAt);
    }

    /** Current effective ZDR status, degrading to {@link ZdrStatus#UNKNOWN} if unverified or stale. */
    public ZdrStatus status() {
        ZdrVerificationResult current = lastResult.get();
        if (current == null) {
            return ZdrStatus.UNKNOWN;
        }
        if (isStale(current)) {
            return ZdrStatus.UNKNOWN;
        }
        return current.status();
    }

    public ZdrVerificationResult lastVerification() {
        return lastResult.get();
    }

    /**
     * Fails closed before any network call when {@code containsStudentData} is {@code true} and
     * {@link #status()} is not {@link ZdrStatus#VERIFIED}.
     */
    public void enforce(boolean containsStudentData) {
        if (!containsStudentData) {
            return;
        }
        ZdrVerificationResult current = lastResult.get();
        if (current == null) {
            throw new ZdrGateBlockedException(
                    ZdrStatus.UNKNOWN,
                    "Bedrock ZDR gate has not been verified; refusing request containing student data.");
        }
        if (isStale(current)) {
            throw new ZdrGateBlockedException(
                    ZdrStatus.UNKNOWN,
                    "Bedrock ZDR verification is stale (checked at " + current.checkedAt()
                            + "); re-verify mode = none before sending student data.");
        }
        if (current.status() != ZdrStatus.VERIFIED) {
            throw new ZdrGateBlockedException(current.status(), current.reason());
        }
    }

    /** Rejects models prohibited under zero data retention (e.g., review-only Fable models). */
    public void enforceModelAllowed(String modelId) {
        if (modelId == null || modelId.isBlank()) {
            throw new ZdrGateBlockedException(ZdrStatus.NOT_VERIFIED, "Bedrock modelId must not be blank.");
        }
        if (modelId.toLowerCase(Locale.ROOT).contains("fable")) {
            throw new ZdrGateBlockedException(
                    ZdrStatus.NOT_VERIFIED,
                    "Model '" + modelId + "' is not allowed under zero data retention (fable/review-only model).");
        }
    }

    private boolean isStale(ZdrVerificationResult result) {
        return Duration.between(result.checkedAt(), clock.instant()).compareTo(maxAge) > 0;
    }
}
