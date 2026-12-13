package org.hydrogen.ai.bedrock.why;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Map;
import org.hydrogen.ai.bedrock.BedrockAiProvider;
import org.hydrogen.ai.bedrock.budget.DistrictAiBudgetTracker;
import org.hydrogen.ai.bedrock.budget.DistrictBudgetPolicy;
import org.hydrogen.ai.bedrock.budget.UserRateLimiter;
import org.hydrogen.ai.bedrock.transport.BedrockTransportException;
import org.hydrogen.ai.bedrock.transport.ConverseResponse;
import org.hydrogen.ai.bedrock.transport.SimulatorBedrockTransport;
import org.hydrogen.ai.bedrock.zdr.BedrockZdrGate;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

class WhyEnrichmentServiceTest {

    private static final Clock FIXED_CLOCK = Clock.fixed(Instant.parse("2026-12-13T12:00:00Z"), ZoneOffset.UTC);

    @Test
    void enrichesTodoWhyUsingHaikuWhenZdrGateVerified() {
        BedrockZdrGate gate = BedrockZdrGate.verifiedStatic("us-east-1", "none", FIXED_CLOCK);
        SimulatorBedrockTransport transport = new SimulatorBedrockTransport()
                .enqueue(ConverseResponse.textOnly(
                        "Maya missed 4 of the last 10 days, crossing the 10% chronic-absence threshold.", 85, 22));
        BedrockAiProvider provider = new BedrockAiProvider(
                gate,
                transport,
                new DistrictAiBudgetTracker(new DistrictBudgetPolicy(100_000, 5_000), FIXED_CLOCK),
                new UserRateLimiter(30, Duration.ofMinutes(1), FIXED_CLOCK),
                BedrockAiProvider.DEFAULT_MODEL_ID,
                1024);

        WhyEnrichmentService service = new WhyEnrichmentService(provider, new ObjectMapper());
        WhyEnrichmentResult result = service.enrich(new WhyEnrichmentRequest(
                "plymouth-canton",
                "chronic_absence_risk",
                "Attendance check-in needed",
                Map.of("absences_last_10_days", 4, "attendance_pct", 60.0),
                "Student missed 4 of the last 10 school days.",
                true));

        assertThat(result.source()).isEqualTo(WhyEnrichmentResult.Source.AI);
        assertThat(result.text()).contains("chronic-absence threshold");
        assertThat(result.inputTokens()).isEqualTo(85);
        assertThat(result.outputTokens()).isEqualTo(22);
        assertThat(transport.recordedRequests()).hasSize(1);
        assertThat(transport.recordedRequests().getFirst().modelId())
                .isEqualTo(BedrockAiProvider.DEFAULT_HAIKU_MODEL_ID);
        assertThat(transport.recordedRequests().getFirst().maxTokens())
                .isEqualTo(WhyEnrichmentService.MAX_TOKENS);
    }

    @Test
    void fallsBackToDeterministicTemplateWhenZdrBlockedOrTransportFails() {
        BedrockZdrGate blockedGate = BedrockZdrGate.verifiedStatic("us-east-1", "cloudwatch", FIXED_CLOCK);
        SimulatorBedrockTransport transport = new SimulatorBedrockTransport();
        BedrockAiProvider blockedProvider = new BedrockAiProvider(
                blockedGate,
                transport,
                new DistrictAiBudgetTracker(new DistrictBudgetPolicy(100_000, 5_000), FIXED_CLOCK),
                new UserRateLimiter(30, Duration.ofMinutes(1), FIXED_CLOCK),
                BedrockAiProvider.DEFAULT_MODEL_ID,
                1024);

        WhyEnrichmentService blockedService = new WhyEnrichmentService(blockedProvider, new ObjectMapper());
        WhyEnrichmentResult blockedResult = blockedService.enrich(new WhyEnrichmentRequest(
                "plymouth-canton",
                "missing_grades",
                "Missing midterm grades",
                Map.of("missing_count", 3),
                "3 assignments have not been graded yet.",
                true));

        assertThat(blockedResult.source()).isEqualTo(WhyEnrichmentResult.Source.TEMPLATE_FALLBACK);
        assertThat(blockedResult.text()).isEqualTo("3 assignments have not been graded yet.");
        assertThat(blockedResult.fallbackReason()).contains("none");
        assertThat(transport.invocationCount()).isZero();

        // Also falls back cleanly on transport failure
        BedrockZdrGate okGate = BedrockZdrGate.verifiedStatic("us-east-1", "none", FIXED_CLOCK);
        SimulatorBedrockTransport failingTransport = new SimulatorBedrockTransport()
                .enqueueFailure(new BedrockTransportException(500, "InternalFailure"));
        BedrockAiProvider failingProvider = new BedrockAiProvider(
                okGate,
                failingTransport,
                new DistrictAiBudgetTracker(new DistrictBudgetPolicy(100_000, 5_000), FIXED_CLOCK),
                new UserRateLimiter(30, Duration.ofMinutes(1), FIXED_CLOCK),
                BedrockAiProvider.DEFAULT_MODEL_ID,
                1024);

        WhyEnrichmentResult errResult = new WhyEnrichmentService(failingProvider, new ObjectMapper())
                .enrich(new WhyEnrichmentRequest(
                        "plymouth-canton",
                        "missing_grades",
                        "Missing midterm grades",
                        Map.of("missing_count", 3),
                        "3 assignments have not been graded yet.",
                        true));

        assertThat(errResult.source()).isEqualTo(WhyEnrichmentResult.Source.TEMPLATE_FALLBACK);
        assertThat(errResult.text()).isEqualTo("3 assignments have not been graded yet.");
    }
}
