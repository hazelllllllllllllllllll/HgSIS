package org.hydrogen.ai.bedrock.chat;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.hydrogen.ai.bedrock.BedrockAiProvider;
import org.hydrogen.ai.bedrock.budget.DistrictAiBudgetTracker;
import org.hydrogen.ai.bedrock.budget.DistrictBudgetPolicy;
import org.hydrogen.ai.bedrock.budget.UserRateLimiter;
import org.hydrogen.ai.bedrock.chat.VerifiedBlockReportGenerator.BlockData;
import org.hydrogen.ai.bedrock.chat.VerifiedBlockReportGenerator.GenerationRequest;
import org.hydrogen.ai.bedrock.chat.VerifiedBlockReportGenerator.VerifiedNarrativeResult;
import org.hydrogen.ai.bedrock.transport.ConverseResponse;
import org.hydrogen.ai.bedrock.transport.SimulatorBedrockTransport;
import org.hydrogen.ai.bedrock.zdr.BedrockZdrGate;
import org.hydrogen.ai.bedrock.zdr.ZdrGateBlockedException;
import org.hydrogen.reporting.engine.ReportingRows;
import org.hydrogen.reporting.verify.NumericCitationVerifier;
import org.hydrogen.reporting.verify.NumericCitationVerifier.Policy;
import org.hydrogen.reporting.verify.NumericCitationVerifier.Status;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

class VerifiedBlockReportGeneratorTest {

    private static final Clock FIXED_CLOCK = Clock.fixed(Instant.parse("2026-12-23T12:00:00Z"), ZoneOffset.UTC);
    private static final ObjectMapper JSON = new ObjectMapper();

    @Test
    void returnsVerifiedNarrativeWhenAllCitedNumbersMatchReportingRows() throws Exception {
        BedrockZdrGate gate = BedrockZdrGate.verifiedStatic("us-east-1", "none", FIXED_CLOCK);
        SimulatorBedrockTransport transport = new SimulatorBedrockTransport()
                .enqueue(ConverseResponse.textOnly(
                        "Across 2 schools, 285 of 300 students were present (95.00%), led by North High with 190 present.",
                        210,
                        32));
        BedrockAiProvider provider = buildProvider(gate, transport);
        VerifiedBlockReportGenerator generator = new VerifiedBlockReportGenerator(provider, JSON);

        ReportingRows rows = new ReportingRows(
                List.of("school_name", "present_count", "enrolled_count"),
                List.of(
                        row("school_name", "North High", "present_count", 190, "enrolled_count", 200),
                        row("school_name", "South High", "present_count", 95, "enrolled_count", 100)));

        VerifiedNarrativeResult result = generator.generate(new GenerationRequest(
                "plymouth-canton",
                "staff-12",
                "Daily Attendance Summary",
                List.of(new BlockData("Attendance by School", "SELECT school_name, present_count, enrolled_count FROM reporting.daily_attendances_v", rows))));

        assertThat(result.verified()).isTrue();
        assertThat(result.blocked()).isFalse();
        assertThat(result.verificationStatusDbValue()).isEqualTo("verified");
        assertThat(result.narrativeText()).contains("285 of 300").contains("95.00%");
        assertThat(result.inputTokens()).isEqualTo(210);
        assertThat(result.outputTokens()).isEqualTo(32);

        JsonNode report = JSON.readTree(result.verificationReportJson());
        assertThat(report.get("status").asString()).isEqualTo("verified");
        assertThat(report.get("unverifiedClaims").asInt()).isZero();
    }

    @Test
    void blocksHallucinatedNumberFailClosedAndSupportsFlagAndRedactPolicy() {
        BedrockZdrGate gate = BedrockZdrGate.verifiedStatic("us-east-1", "none", FIXED_CLOCK);
        SimulatorBedrockTransport transport = new SimulatorBedrockTransport()
                .enqueue(ConverseResponse.textOnly(
                        "North High enrolled 200 students, and attendance improved to 99.4% with 777 absences.",
                        180,
                        25))
                .enqueue(ConverseResponse.textOnly(
                        "North High enrolled 200 students, and attendance improved to 99.4%.",
                        180,
                        20));
        BedrockAiProvider provider = buildProvider(gate, transport);
        VerifiedBlockReportGenerator generator = new VerifiedBlockReportGenerator(provider, JSON);

        ReportingRows rows = new ReportingRows(
                List.of("school_name", "present_count", "enrolled_count"),
                List.of(row("school_name", "North High", "present_count", 190, "enrolled_count", 200)));

        VerifiedNarrativeResult blocked = generator.generate(new GenerationRequest(
                "plymouth-canton",
                "staff-12",
                "Attendance Report",
                List.of(new BlockData("Attendance", "SELECT * FROM reporting.daily_attendances_v", rows)),
                Policy.BLOCK_ON_UNVERIFIED));

        assertThat(blocked.blocked()).isTrue();
        assertThat(blocked.verified()).isFalse();
        assertThat(blocked.verification().status()).isEqualTo(Status.BLOCKED);
        assertThat(blocked.verification().unverifiedClaims()).isEqualTo(2);
        assertThat(blocked.narrativeText())
                .doesNotContain("99.4%")
                .doesNotContain("777")
                .contains("blocked by deterministic numeric verification");

        VerifiedNarrativeResult flagged = generator.generate(new GenerationRequest(
                "plymouth-canton",
                "staff-12",
                "Attendance Report",
                List.of(new BlockData("Attendance", "SELECT * FROM reporting.daily_attendances_v", rows)),
                Policy.FLAG_AND_REDACT));

        assertThat(flagged.verification().status()).isEqualTo(Status.FLAGGED);
        assertThat(flagged.narrativeText())
                .contains("200")
                .doesNotContain("99.4%")
                .contains(NumericCitationVerifier.REDACTED_PLACEHOLDER);
    }

    @Test
    void enforcesBedrockZdrGateFailClosedBeforeAnyTransportCall() {
        BedrockZdrGate gate = BedrockZdrGate.verifiedStatic("us-east-1", "s3", FIXED_CLOCK);
        SimulatorBedrockTransport transport = new SimulatorBedrockTransport();
        BedrockAiProvider provider = buildProvider(gate, transport);
        VerifiedBlockReportGenerator generator = new VerifiedBlockReportGenerator(provider, JSON);

        ReportingRows rows = new ReportingRows(
                List.of("student_count"),
                List.of(row("student_count", 42)));

        assertThatThrownBy(() -> generator.generate(new GenerationRequest(
                "plymouth-canton",
                "staff-12",
                "Headcount",
                List.of(new BlockData("Headcount", "SELECT COUNT(*) AS student_count FROM reporting.students_v", rows)))))
                .isInstanceOf(ZdrGateBlockedException.class);

        assertThat(transport.invocationCount()).isZero();
    }

    private static BedrockAiProvider buildProvider(BedrockZdrGate gate, SimulatorBedrockTransport transport) {
        return new BedrockAiProvider(
                gate,
                transport,
                new DistrictAiBudgetTracker(new DistrictBudgetPolicy(100_000, 5_000), FIXED_CLOCK),
                new UserRateLimiter(30, Duration.ofMinutes(1), FIXED_CLOCK),
                BedrockAiProvider.DEFAULT_MODEL_ID,
                1024);
    }

    private static Map<String, Object> row(Object... kv) {
        Map<String, Object> map = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) {
            map.put((String) kv[i], kv[i + 1]);
        }
        return map;
    }
}
