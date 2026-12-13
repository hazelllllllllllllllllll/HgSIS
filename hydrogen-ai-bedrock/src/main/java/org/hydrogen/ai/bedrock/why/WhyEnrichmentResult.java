package org.hydrogen.ai.bedrock.why;

import java.util.Objects;

/**
 * Result of {@link WhyEnrichmentService#enrich(WhyEnrichmentRequest)}.
 */
public record WhyEnrichmentResult(
        String text,
        Source source,
        String fallbackReason,
        int inputTokens,
        int outputTokens) {

    public enum Source {
        AI,
        TEMPLATE_FALLBACK
    }

    public WhyEnrichmentResult {
        Objects.requireNonNull(text, "text");
        Objects.requireNonNull(source, "source");
    }

    public static WhyEnrichmentResult ai(String text, int inputTokens, int outputTokens) {
        return new WhyEnrichmentResult(text, Source.AI, null, inputTokens, outputTokens);
    }

    public static WhyEnrichmentResult fallback(String templateText, String reason) {
        return new WhyEnrichmentResult(templateText, Source.TEMPLATE_FALLBACK, reason, 0, 0);
    }
}
