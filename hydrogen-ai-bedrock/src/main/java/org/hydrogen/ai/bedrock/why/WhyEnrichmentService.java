package org.hydrogen.ai.bedrock.why;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import org.hydrogen.ai.bedrock.BedrockAiProvider;
import org.hydrogen.ai.bedrock.BedrockRequestContext;
import org.hydrogen.ai.bedrock.budget.BudgetExceededException;
import org.hydrogen.ai.bedrock.budget.RateLimitExceededException;
import org.hydrogen.ai.bedrock.budget.TokenCostEstimator;
import org.hydrogen.ai.bedrock.transport.BedrockTransportException;
import org.hydrogen.ai.bedrock.zdr.ZdrGateBlockedException;
import org.hydrogen.spi.AiProvider.AiRequest;
import org.hydrogen.spi.AiProvider.AiResponse;
import tools.jackson.databind.ObjectMapper;

/**
 * Haiku concise {@code Why?} prose enrichment service for Smart Home To-Do items.
 *
 * <p>Routes through {@link BedrockAiProvider} (enforcing the ZDR gate and district budget) and falls
 * back silently to the deterministic template text whenever AI is blocked, throttled, or unavailable.
 */
public final class WhyEnrichmentService {

    public static final int MAX_TOKENS = 180;
    private static final String SYSTEM_PROMPT =
            "You write one concise, factual sentence explaining why a school staff To-Do item was raised. "
                    + "Use only the provided JSON facts. Do not invent numbers or mention external software.";

    private final BedrockAiProvider provider;
    private final ObjectMapper objectMapper;
    private final String haikuModelId;

    public WhyEnrichmentService(BedrockAiProvider provider, ObjectMapper objectMapper) {
        this(provider, objectMapper, BedrockAiProvider.DEFAULT_HAIKU_MODEL_ID);
    }

    public WhyEnrichmentService(BedrockAiProvider provider, ObjectMapper objectMapper, String haikuModelId) {
        this.provider = Objects.requireNonNull(provider, "provider");
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper");
        this.haikuModelId = Objects.requireNonNull(haikuModelId, "haikuModelId").trim();
    }

    public WhyEnrichmentResult enrich(WhyEnrichmentRequest request) {
        Objects.requireNonNull(request, "request");
        Map<String, Object> promptPayload = new LinkedHashMap<>();
        promptPayload.put("check_key", request.checkKey());
        promptPayload.put("title", request.title());
        promptPayload.put("facts", request.facts());
        String userPrompt = "Write a single concise Why? sentence for this item:\n"
                + objectMapper.writeValueAsString(promptPayload);

        long estTokens = TokenCostEstimator.estimateTokens(SYSTEM_PROMPT, userPrompt, MAX_TOKENS);
        long estCostCents = TokenCostEstimator.computeCostCents(haikuModelId, (int) estTokens, MAX_TOKENS);
        BedrockRequestContext ctx = new BedrockRequestContext(
                request.districtId(), "why-enrichment", haikuModelId, MAX_TOKENS, estTokens, estCostCents);

        try {
            AiResponse response = provider.complete(
                    new AiRequest(SYSTEM_PROMPT, userPrompt, request.containsStudentData()), ctx);
            String cleaned = response.text().trim();
            if (cleaned.isEmpty()) {
                return WhyEnrichmentResult.fallback(request.templateFallback(), "Bedrock returned empty Why? prose.");
            }
            return WhyEnrichmentResult.ai(cleaned, response.inputTokens(), response.outputTokens());
        } catch (ZdrGateBlockedException
                | BudgetExceededException
                | RateLimitExceededException
                | BedrockTransportException ex) {
            return WhyEnrichmentResult.fallback(request.templateFallback(), ex.getMessage());
        }
    }
}
