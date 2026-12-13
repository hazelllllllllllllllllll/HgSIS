package org.hydrogen.ai.bedrock.budget;

import java.util.Locale;

/**
 * Computes conservative integer cost-cents from Bedrock token usage for budget accounting.
 */
public final class TokenCostEstimator {

    private TokenCostEstimator() {}

    /**
     * Returns ceiling cost in whole US cents for {@code (inputTokens, outputTokens)} on {@code modelId}.
     */
    public static long computeCostCents(String modelId, int inputTokens, int outputTokens) {
        if (inputTokens <= 0 && outputTokens <= 0) {
            return 0L;
        }
        String lower = modelId == null ? "" : modelId.toLowerCase(Locale.ROOT);
        // Microdollars per 1M tokens -> cents per 1M tokens:
        // Haiku: $1 / $5 per 1M (100 / 500 cents per 1M)
        // Sonnet: $3 / $15 per 1M (300 / 1500 cents per 1M)
        // Opus: $4 / $20 per 1M (400 / 2000 cents per 1M)
        long inputCentsPerMillion;
        long outputCentsPerMillion;
        if (lower.contains("haiku")) {
            inputCentsPerMillion = 100L;
            outputCentsPerMillion = 500L;
        } else if (lower.contains("opus")) {
            inputCentsPerMillion = 400L;
            outputCentsPerMillion = 2_000L;
        } else {
            inputCentsPerMillion = 300L;
            outputCentsPerMillion = 1_500L;
        }

        long scaled = (long) Math.max(0, inputTokens) * inputCentsPerMillion
                + (long) Math.max(0, outputTokens) * outputCentsPerMillion;
        return (scaled + 999_999L) / 1_000_000L;
    }

    public static long estimateTokens(String systemPrompt, String userPrompt, int maxOutputTokens) {
        int chars = (systemPrompt == null ? 0 : systemPrompt.length())
                + (userPrompt == null ? 0 : userPrompt.length());
        long estimatedInput = Math.max(1L, chars / 4L);
        return estimatedInput + Math.max(1L, maxOutputTokens);
    }
}
