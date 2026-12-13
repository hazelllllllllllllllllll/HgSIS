package org.hydrogen.ai.bedrock.chat;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.hydrogen.ai.bedrock.BedrockAiProvider;
import org.hydrogen.ai.bedrock.BedrockRequestContext;
import org.hydrogen.ai.bedrock.budget.TokenCostEstimator;
import org.hydrogen.ai.bedrock.transport.ContentBlock;
import org.hydrogen.ai.bedrock.transport.ConverseMessage;
import org.hydrogen.ai.bedrock.transport.ConverseRequest;
import org.hydrogen.ai.bedrock.transport.ConverseResponse;
import org.hydrogen.ai.bedrock.transport.ToolDefinition;
import org.hydrogen.reporting.engine.ReportingQueryExecutor;
import org.hydrogen.reporting.engine.ReportingRows;
import org.hydrogen.reporting.tsql.TsqlAllowlistValidator;
import org.hydrogen.reporting.tsql.ValidationPolicy;
import org.hydrogen.reporting.tsql.ValidationResult;
import tools.jackson.databind.ObjectMapper;

/**
 * SQL-provenance chat orchestrator backed by {@link BedrockAiProvider} and {@link TsqlAllowlistValidator}.
 *
 * <p>Every tool-proposed SQL query MUST pass {@link TsqlAllowlistValidator} (with {@link ValidationPolicy#DEFAULT})
 * AND reference only {@code reporting.*} views before {@link ReportingQueryExecutor} is called. Any invalid,
 * restricted, or raw-table query is refused fail-closed without touching the executor.
 */
public final class SqlProvenanceChatService {

    public static final int DEFAULT_MAX_TURNS = 8;
    public static final int ROW_CAP = 50;
    public static final String RUN_QUERY_TOOL = "run_query";

    private static final String SYSTEM_PROMPT =
            "You are Hydrogen AI, a read-only staff assistant for a Student Information System. "
                    + "Use the run_query tool to query only reporting.* views before citing any numbers.";

    private static final List<ToolDefinition> TOOLS = List.of(new ToolDefinition(
            RUN_QUERY_TOOL,
            "Run a single read-only T-SQL SELECT query against reporting.* views. Returns at most 50 rows.",
            Map.of(
                    "type", "object",
                    "required", List.of("sql"),
                    "properties", Map.of(
                            "sql", Map.of(
                                    "type", "string",
                                    "description", "Single read-only T-SQL SELECT querying reporting.* views only.")))));

    private final BedrockAiProvider provider;
    private final TsqlAllowlistValidator validator;
    private final ReportingQueryExecutor queryExecutor;
    private final ObjectMapper objectMapper;
    private final String modelId;
    private final int maxTurns;
    private final int maxTokens;

    public SqlProvenanceChatService(
            BedrockAiProvider provider,
            TsqlAllowlistValidator validator,
            ReportingQueryExecutor queryExecutor,
            ObjectMapper objectMapper) {
        this(provider, validator, queryExecutor, objectMapper, BedrockAiProvider.DEFAULT_MODEL_ID, DEFAULT_MAX_TURNS, 1024);
    }

    public SqlProvenanceChatService(
            BedrockAiProvider provider,
            TsqlAllowlistValidator validator,
            ReportingQueryExecutor queryExecutor,
            ObjectMapper objectMapper,
            String modelId,
            int maxTurns,
            int maxTokens) {
        this.provider = Objects.requireNonNull(provider, "provider");
        this.validator = Objects.requireNonNull(validator, "validator");
        this.queryExecutor = Objects.requireNonNull(queryExecutor, "queryExecutor");
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper");
        this.modelId = Objects.requireNonNull(modelId, "modelId").trim();
        this.maxTurns = Math.max(1, maxTurns);
        this.maxTokens = Math.max(64, maxTokens);
    }

    public ChatAnswer ask(String districtId, String userId, String question) {
        Objects.requireNonNull(question, "question");

        List<ConverseMessage> conversation = new ArrayList<>();
        conversation.add(ConverseMessage.user(question));

        List<SqlProvenanceRecord> provenance = new ArrayList<>();
        List<SqlValidationRefusal> refusals = new ArrayList<>();
        int totalInputTokens = 0;
        int totalOutputTokens = 0;
        int turnsUsed = 0;
        String lastText = "";

        for (int turn = 0; turn < maxTurns; turn++) {
            long estTokens = TokenCostEstimator.estimateTokens(SYSTEM_PROMPT, question, maxTokens);
            long estCost = TokenCostEstimator.computeCostCents(modelId, (int) estTokens, maxTokens);
            BedrockRequestContext ctx = new BedrockRequestContext(
                    districtId, userId, modelId, maxTokens, estTokens, estCost);

            ConverseRequest request = new ConverseRequest(
                    modelId, SYSTEM_PROMPT, conversation, TOOLS, maxTokens);
            ConverseResponse response = provider.converse(request, true, ctx);

            turnsUsed = turn + 1;
            totalInputTokens += response.inputTokens();
            totalOutputTokens += response.outputTokens();
            if (!response.text().isBlank()) {
                lastText = response.text();
            }

            if (!response.wantsToolUse()) {
                return new ChatAnswer(
                        lastText, provenance, refusals, totalInputTokens, totalOutputTokens, turnsUsed);
            }

            List<ContentBlock> assistantBlocks = new ArrayList<>();
            if (!response.text().isEmpty()) {
                assistantBlocks.add(new ContentBlock.Text(response.text()));
            }
            assistantBlocks.addAll(response.toolUses());
            conversation.add(ConverseMessage.assistant(assistantBlocks));

            List<ContentBlock> toolResults = new ArrayList<>();
            for (ContentBlock.ToolUse toolUse : response.toolUses()) {
                toolResults.add(executeTool(toolUse, provenance, refusals));
            }
            conversation.add(ConverseMessage.toolResults(toolResults));
        }

        return new ChatAnswer(
                lastText.isEmpty()
                        ? "I reached the maximum number of lookup steps for one question. Try narrowing your question."
                        : lastText,
                provenance,
                refusals,
                totalInputTokens,
                totalOutputTokens,
                turnsUsed);
    }

    private ContentBlock.ToolResult executeTool(
            ContentBlock.ToolUse toolUse,
            List<SqlProvenanceRecord> provenance,
            List<SqlValidationRefusal> refusals) {
        if (!RUN_QUERY_TOOL.equals(toolUse.name())) {
            String err = objectMapper.writeValueAsString(
                    Map.of("ok", false, "error", "Unknown tool '" + toolUse.name() + "'."));
            return new ContentBlock.ToolResult(toolUse.toolUseId(), err, true);
        }

        Object rawSql = toolUse.input().get("sql");
        String proposedSql = rawSql == null ? "" : rawSql.toString();

        // Layer 1: strict T-SQL allowlist validation (allowRestricted = false)
        ValidationResult validation = validator.validate(proposedSql, ValidationPolicy.DEFAULT);
        if (!validation.valid()) {
            refusals.add(new SqlValidationRefusal(
                    proposedSql, validation.errorCode().name(), validation.reason()));
            String err = objectMapper.writeValueAsString(Map.of(
                    "ok", false,
                    "errorCode", validation.errorCode().name(),
                    "error", validation.reason()));
            return new ContentBlock.ToolResult(toolUse.toolUseId(), err, true);
        }

        // Extra AI boundary: AI chat may query reporting.* views only (never reporting_plans.* or restricted.*)
        for (String view : validation.referencedViews()) {
            if (!view.startsWith("reporting.")) {
                String reason = "AI chat may only query reporting.* views; view '" + view + "' is not permitted.";
                refusals.add(new SqlValidationRefusal(proposedSql, "DISALLOWED_AI_VIEW", reason));
                String err = objectMapper.writeValueAsString(Map.of(
                        "ok", false,
                        "errorCode", "DISALLOWED_AI_VIEW",
                        "error", reason));
                return new ContentBlock.ToolResult(toolUse.toolUseId(), err, true);
            }
        }

        // Validated SQL: execute via injected sis_query ReportingQueryExecutor
        ReportingRows rows = queryExecutor.query(validation.sql(), List.of());
        List<Map<String, Object>> cappedRows = rows.rows().size() > ROW_CAP
                ? rows.rows().subList(0, ROW_CAP)
                : rows.rows();
        Map<String, Object> summaryValues = extractSummaryValues(cappedRows);

        provenance.add(new SqlProvenanceRecord(
                validation.sql(),
                validation.referencedViews(),
                rows.rows().size(),
                summaryValues));

        Map<String, Object> resultPayload = new LinkedHashMap<>();
        resultPayload.put("ok", true);
        resultPayload.put("columns", rows.columns());
        resultPayload.put("rows", cappedRows);
        resultPayload.put("rowCount", rows.rows().size());
        resultPayload.put("truncated", rows.rows().size() > ROW_CAP);
        return new ContentBlock.ToolResult(
                toolUse.toolUseId(), objectMapper.writeValueAsString(resultPayload), false);
    }

    private static Map<String, Object> extractSummaryValues(List<Map<String, Object>> rows) {
        if (rows.isEmpty()) {
            return Map.of();
        }
        Map<String, Object> summary = new LinkedHashMap<>();
        Map<String, Object> first = rows.getFirst();
        if (rows.size() == 1) {
            first.forEach((k, v) -> {
                if (v != null) {
                    summary.put(k, v);
                }
            });
            return summary;
        }
        first.forEach((k, v) -> {
            if (v instanceof Number) {
                summary.put(k, v);
            }
        });
        summary.put("row_count", rows.size());
        return summary;
    }
}
