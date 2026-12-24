package org.hydrogen.ai.bedrock.chat;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.hydrogen.ai.bedrock.BedrockAiProvider;
import org.hydrogen.ai.bedrock.BedrockRequestContext;
import org.hydrogen.ai.bedrock.budget.TokenCostEstimator;
import org.hydrogen.ai.bedrock.transport.ConverseRequest;
import org.hydrogen.ai.bedrock.transport.ConverseResponse;
import org.hydrogen.reporting.engine.ReportingRows;
import org.hydrogen.reporting.verify.NumericCitationVerifier;
import org.hydrogen.reporting.verify.NumericCitationVerifier.Policy;
import org.hydrogen.reporting.verify.NumericCitationVerifier.Status;
import org.hydrogen.reporting.verify.NumericCitationVerifier.VerificationResult;
import tools.jackson.databind.ObjectMapper;

/**
 * Generates AI block-report narrative commentary via {@link BedrockAiProvider} (enforcing the fail-closed
 * ZDR gate, per-user rate limiter, and atomic district budget reservation) and verifies every cited numeric
 * literal and percentage through {@link NumericCitationVerifier} fail-closed before returning text for display.
 *
 * <p>Module boundary invariant: depends strictly on {@code hydrogen-spi}, {@code hydrogen-reporting}, and
 * Jackson 3 ({@code tools.jackson.*}); zero JDBC, JPA, or {@code hydrogen-domain}/{@code hydrogen-db} coupling.
 */
public final class VerifiedBlockReportGenerator {

    public static final int DEFAULT_MAX_TOKENS = 512;
    public static final int PROMPT_ROW_CAP = 50;

    private static final String SYSTEM_PROMPT =
            "You are a reporting assistant summarizing verified school reporting query results for staff. "
                    + "State only concise, factual observations grounded directly in the supplied JSON rows. "
                    + "Every single number and percentage you write MUST exactly match a cell value, row count, "
                    + "column sum/average/min/max, or ratio/percentage computed from the supplied rows. "
                    + "Never invent, estimate, or extrapolate figures not present in the data.";

    private final BedrockAiProvider provider;
    private final NumericCitationVerifier verifier;
    private final ObjectMapper objectMapper;
    private final String modelId;
    private final int maxTokens;

    public VerifiedBlockReportGenerator(BedrockAiProvider provider, ObjectMapper objectMapper) {
        this(
                provider,
                new NumericCitationVerifier(),
                objectMapper,
                BedrockAiProvider.DEFAULT_MODEL_ID,
                DEFAULT_MAX_TOKENS);
    }

    public VerifiedBlockReportGenerator(
            BedrockAiProvider provider,
            NumericCitationVerifier verifier,
            ObjectMapper objectMapper,
            String modelId,
            int maxTokens) {
        this.provider = Objects.requireNonNull(provider, "provider");
        this.verifier = Objects.requireNonNull(verifier, "verifier");
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper");
        this.modelId = Objects.requireNonNull(modelId, "modelId").trim();
        this.maxTokens = Math.max(64, maxTokens);
    }

    /** One executed {@code sis_query} block passed as ground truth for AI commentary generation. */
    public record BlockData(String blockTitle, String sql, ReportingRows rows) {
        public BlockData {
            blockTitle = Objects.requireNonNull(blockTitle, "blockTitle").trim();
            sql = sql == null ? "" : sql;
            Objects.requireNonNull(rows, "rows");
        }
    }

    public record GenerationRequest(
            String districtId,
            String userId,
            String reportTitle,
            List<BlockData> blocks,
            Policy verificationPolicy) {

        public GenerationRequest {
            districtId = Objects.requireNonNull(districtId, "districtId").trim();
            userId = Objects.requireNonNull(userId, "userId").trim();
            reportTitle = reportTitle == null ? "" : reportTitle.trim();
            blocks = List.copyOf(Objects.requireNonNull(blocks, "blocks"));
            if (blocks.isEmpty()) {
                throw new IllegalArgumentException("At least one executed report block is required.");
            }
            verificationPolicy = verificationPolicy == null ? Policy.BLOCK_ON_UNVERIFIED : verificationPolicy;
        }

        public GenerationRequest(String districtId, String userId, String reportTitle, List<BlockData> blocks) {
            this(districtId, userId, reportTitle, blocks, Policy.BLOCK_ON_UNVERIFIED);
        }
    }

    /**
     * Fail-closed result of AI block commentary generation. {@link #narrativeText()} is ALWAYS the
     * {@link NumericCitationVerifier}-approved {@code safeText} (never raw unverified prose).
     */
    public record VerifiedNarrativeResult(
            String narrativeText,
            String rawModelText,
            VerificationResult verification,
            int inputTokens,
            int outputTokens,
            String modelId) {

        public VerifiedNarrativeResult {
            Objects.requireNonNull(narrativeText, "narrativeText");
            Objects.requireNonNull(rawModelText, "rawModelText");
            Objects.requireNonNull(verification, "verification");
            Objects.requireNonNull(modelId, "modelId");
        }

        public boolean verified() {
            return verification.status() == Status.VERIFIED;
        }

        public boolean blocked() {
            return verification.status() == Status.BLOCKED;
        }

        public String verificationStatusDbValue() {
            return verification.status().dbValue();
        }

        public String verificationReportJson() {
            return verification.reportJson();
        }
    }

    public VerifiedNarrativeResult generate(GenerationRequest request) {
        Objects.requireNonNull(request, "request");

        String userPrompt = buildPrompt(request.reportTitle(), request.blocks());
        long estTokens = TokenCostEstimator.estimateTokens(SYSTEM_PROMPT, userPrompt, maxTokens);
        long estCost = TokenCostEstimator.computeCostCents(modelId, (int) estTokens, maxTokens);
        BedrockRequestContext ctx = new BedrockRequestContext(
                request.districtId(), request.userId(), modelId, maxTokens, estTokens, estCost);

        ConverseRequest converseRequest = ConverseRequest.singleTurn(modelId, SYSTEM_PROMPT, userPrompt, maxTokens);
        // containsStudentData = true ensures BedrockZdrGate fails closed before any outbound call.
        ConverseResponse response = provider.converse(converseRequest, true, ctx);

        List<ReportingRows> groundTruth = new ArrayList<>(request.blocks().size());
        for (BlockData block : request.blocks()) {
            groundTruth.add(block.rows());
        }

        String rawText = response.text() == null ? "" : response.text().trim();
        VerificationResult verification = verifier.verify(rawText, groundTruth, request.verificationPolicy());

        return new VerifiedNarrativeResult(
                verification.safeText(),
                rawText,
                verification,
                response.inputTokens(),
                response.outputTokens(),
                modelId);
    }

    /** Deterministic verification helper for commentary already produced outside this generator. */
    public VerificationResult verifyExistingCommentary(
            String commentary, List<ReportingRows> resultSets, Policy policy) {
        return verifier.verify(commentary, resultSets, policy);
    }

    private String buildPrompt(String reportTitle, List<BlockData> blocks) {
        List<Map<String, Object>> blockPayloads = new ArrayList<>(blocks.size());
        for (BlockData block : blocks) {
            ReportingRows rs = block.rows();
            List<Map<String, Object>> capped = rs.rows().size() > PROMPT_ROW_CAP
                    ? rs.rows().subList(0, PROMPT_ROW_CAP)
                    : rs.rows();
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("title", block.blockTitle());
            item.put("columns", rs.columns());
            item.put("rowCount", rs.rows().size());
            item.put("truncated", rs.rows().size() > PROMPT_ROW_CAP);
            item.put("rows", capped);
            blockPayloads.add(item);
        }
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("reportTitle", reportTitle);
        root.put("blocks", blockPayloads);
        return "Summarize the following verified sis_query report results in 2-4 concise sentences "
                + "citing only exact numbers or ratios from the data:\n"
                + objectMapper.writeValueAsString(root);
    }
}
