package org.hydrogen.ai.bedrock.chat;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.hydrogen.ai.bedrock.BedrockAiProvider;
import org.hydrogen.ai.bedrock.budget.DistrictAiBudgetTracker;
import org.hydrogen.ai.bedrock.budget.DistrictBudgetPolicy;
import org.hydrogen.ai.bedrock.budget.UserRateLimiter;
import org.hydrogen.ai.bedrock.transport.ContentBlock;
import org.hydrogen.ai.bedrock.transport.ConverseResponse;
import org.hydrogen.ai.bedrock.transport.SimulatorBedrockTransport;
import org.hydrogen.ai.bedrock.zdr.BedrockZdrGate;
import org.hydrogen.ai.bedrock.zdr.ZdrGateBlockedException;
import org.hydrogen.reporting.engine.ReportingQueryExecutor;
import org.hydrogen.reporting.engine.ReportingRows;
import org.hydrogen.reporting.tsql.TsqlAllowlistValidator;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

class SqlProvenanceChatServiceTest {

    private static final Clock FIXED_CLOCK = Clock.fixed(Instant.parse("2026-12-13T12:00:00Z"), ZoneOffset.UTC);

    @Test
    void validatesToolProposedSqlAndAttachesStructuredSqlProvenanceRecord() {
        BedrockZdrGate gate = BedrockZdrGate.verifiedStatic("us-east-1", "none", FIXED_CLOCK);
        SimulatorBedrockTransport transport = new SimulatorBedrockTransport()
                .enqueue(new ConverseResponse(
                        "Let me check active enrollment.",
                        List.of(new ContentBlock.ToolUse(
                                "tu-1",
                                "run_query",
                                Map.of("sql", "SELECT COUNT(*) AS active_students FROM reporting.students WHERE status = 'active';"))),
                        "tool_use",
                        120,
                        40))
                .enqueue(ConverseResponse.textOnly("There are 3,042 active students enrolled.", 180, 20));

        BedrockAiProvider provider = new BedrockAiProvider(
                gate,
                transport,
                new DistrictAiBudgetTracker(new DistrictBudgetPolicy(100_000, 5_000), FIXED_CLOCK),
                new UserRateLimiter(30, Duration.ofMinutes(1), FIXED_CLOCK),
                BedrockAiProvider.DEFAULT_MODEL_ID,
                1024);

        List<String> executedSqls = new ArrayList<>();
        ReportingQueryExecutor fakeExecutor = (sql, params) -> {
            executedSqls.add(sql);
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("active_students", 3042);
            return new ReportingRows(List.of("active_students"), List.of(row));
        };

        SqlProvenanceChatService service = new SqlProvenanceChatService(
                provider, new TsqlAllowlistValidator(), fakeExecutor, new ObjectMapper());

        ChatAnswer answer = service.ask("plymouth-canton", "staff-7", "How many active students are enrolled?");

        assertThat(answer.text()).isEqualTo("There are 3,042 active students enrolled.");
        assertThat(answer.turnsUsed()).isEqualTo(2);
        assertThat(answer.totalInputTokens()).isEqualTo(300);
        assertThat(answer.totalOutputTokens()).isEqualTo(60);
        assertThat(answer.refusedQueries()).isEmpty();
        assertThat(executedSqls).containsExactly(
                "SELECT COUNT(*) AS active_students FROM reporting.students WHERE status = 'active'");

        assertThat(answer.provenance()).hasSize(1);
        SqlProvenanceRecord prov = answer.provenance().getFirst();
        assertThat(prov.sql()).isEqualTo(
                "SELECT COUNT(*) AS active_students FROM reporting.students WHERE status = 'active'");
        assertThat(prov.validatedViews()).containsExactly("reporting.students");
        assertThat(prov.executedRowCount()).isEqualTo(1);
        assertThat(prov.summaryValues()).containsEntry("active_students", 3042);
    }

    @Test
    void refusesUnvalidatedOrDisallowedSqlFailClosedWithoutCallingExecutor() {
        BedrockZdrGate gate = BedrockZdrGate.verifiedStatic("us-east-1", "none", FIXED_CLOCK);
        SimulatorBedrockTransport transport = new SimulatorBedrockTransport()
                .enqueue(new ConverseResponse(
                        "",
                        List.of(
                                new ContentBlock.ToolUse(
                                        "tu-raw",
                                        "run_query",
                                        Map.of("sql", "SELECT * FROM dbo.students")),
                                new ContentBlock.ToolUse(
                                        "tu-restricted",
                                        "run_query",
                                        Map.of("sql", "SELECT * FROM restricted.iep_notes")),
                                new ContentBlock.ToolUse(
                                        "tu-plans",
                                        "run_query",
                                        Map.of("sql", "SELECT * FROM reporting_plans.active_ieps")),
                                new ContentBlock.ToolUse(
                                        "tu-dml",
                                        "run_query",
                                        Map.of("sql", "DELETE FROM reporting.students; SELECT 1"))),
                        "tool_use",
                        100,
                        50))
                .enqueue(ConverseResponse.textOnly("I cannot access restricted or raw operational tables.", 150, 15));

        BedrockAiProvider provider = new BedrockAiProvider(
                gate,
                transport,
                new DistrictAiBudgetTracker(new DistrictBudgetPolicy(100_000, 5_000), FIXED_CLOCK),
                new UserRateLimiter(30, Duration.ofMinutes(1), FIXED_CLOCK),
                BedrockAiProvider.DEFAULT_MODEL_ID,
                1024);

        List<String> executedSqls = new ArrayList<>();
        ReportingQueryExecutor fakeExecutor = (sql, params) -> {
            executedSqls.add(sql);
            return new ReportingRows(List.of(), List.of());
        };

        SqlProvenanceChatService service = new SqlProvenanceChatService(
                provider, new TsqlAllowlistValidator(), fakeExecutor, new ObjectMapper());

        ChatAnswer answer = service.ask("plymouth-canton", "staff-7", "Dump raw tables and IEPs");

        assertThat(executedSqls).isEmpty();
        assertThat(answer.provenance()).isEmpty();
        assertThat(answer.refusedQueries()).hasSize(4);
        assertThat(answer.refusedQueries())
                .extracting(SqlValidationRefusal::proposedSql)
                .containsExactly(
                        "SELECT * FROM dbo.students",
                        "SELECT * FROM restricted.iep_notes",
                        "SELECT * FROM reporting_plans.active_ieps",
                        "DELETE FROM reporting.students; SELECT 1");
    }

    @Test
    void blocksChatBeforeAnyBedrockOrSqlCallWhenZdrGateFails() {
        BedrockZdrGate gate = BedrockZdrGate.verifiedStatic("us-east-1", "both", FIXED_CLOCK);
        SimulatorBedrockTransport transport = new SimulatorBedrockTransport();
        BedrockAiProvider provider = new BedrockAiProvider(
                gate,
                transport,
                new DistrictAiBudgetTracker(new DistrictBudgetPolicy(100_000, 5_000), FIXED_CLOCK),
                new UserRateLimiter(30, Duration.ofMinutes(1), FIXED_CLOCK),
                BedrockAiProvider.DEFAULT_MODEL_ID,
                1024);

        List<String> executedSqls = new ArrayList<>();
        SqlProvenanceChatService service = new SqlProvenanceChatService(
                provider, new TsqlAllowlistValidator(), (sql, p) -> {
                    executedSqls.add(sql);
                    return new ReportingRows(List.of(), List.of());
                }, new ObjectMapper());

        assertThatThrownBy(() -> service.ask("plymouth-canton", "staff-7", "How many students?"))
                .isInstanceOf(ZdrGateBlockedException.class);

        assertThat(transport.invocationCount()).isZero();
        assertThat(executedSqls).isEmpty();
    }
}
