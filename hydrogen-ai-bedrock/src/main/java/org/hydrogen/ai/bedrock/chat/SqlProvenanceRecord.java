package org.hydrogen.ai.bedrock.chat;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Structured SQL provenance attached to AI chat answers so staff can inspect exactly how numbers
 * were computed ("How Hydrogen found this").
 */
public record SqlProvenanceRecord(
        String sql,
        List<String> validatedViews,
        int executedRowCount,
        Map<String, Object> summaryValues) {

    public SqlProvenanceRecord {
        Objects.requireNonNull(sql, "sql");
        validatedViews = List.copyOf(Objects.requireNonNull(validatedViews, "validatedViews"));
        if (executedRowCount < 0) {
            throw new IllegalArgumentException("executedRowCount must be >= 0");
        }
        summaryValues = summaryValues == null
                ? Map.of()
                : Collections.unmodifiableMap(new LinkedHashMap<>(summaryValues));
    }
}
