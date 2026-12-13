package org.hydrogen.ai.bedrock;

import java.util.Objects;

/**
 * Per-request execution metadata (tenant district, staff user, model, token/cost reservation estimates).
 */
public record BedrockRequestContext(
        String districtId,
        String userId,
        String modelId,
        int maxTokens,
        long estimatedTokens,
        long estimatedCostCents) {

    public BedrockRequestContext {
        districtId = districtId == null || districtId.isBlank() ? "default" : districtId.trim();
        userId = userId == null || userId.isBlank() ? "system" : userId.trim();
        modelId = Objects.requireNonNull(modelId, "modelId").trim();
        if (maxTokens <= 0) {
            throw new IllegalArgumentException("maxTokens must be > 0");
        }
        estimatedTokens = Math.max(0L, estimatedTokens);
        estimatedCostCents = Math.max(0L, estimatedCostCents);
    }

    public static BedrockRequestContext defaults(String modelId, int maxTokens) {
        return new BedrockRequestContext("default", "system", modelId, maxTokens, maxTokens, 1L);
    }
}
