package org.hydrogen.ai.bedrock.why;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * Input for Haiku concise {@code Why?} enrichment on a Smart Home To-Do item.
 */
public record WhyEnrichmentRequest(
        String districtId,
        String checkKey,
        String title,
        Map<String, Object> facts,
        String templateFallback,
        boolean containsStudentData) {

    public WhyEnrichmentRequest {
        districtId = districtId == null || districtId.isBlank() ? "default" : districtId.trim();
        checkKey = Objects.requireNonNull(checkKey, "checkKey").trim();
        title = Objects.requireNonNull(title, "title").trim();
        facts = facts == null ? Map.of() : Collections.unmodifiableMap(new LinkedHashMap<>(facts));
        templateFallback = Objects.requireNonNull(templateFallback, "templateFallback");
    }
}
