package org.hydrogen.ai.bedrock.chat;

import java.util.List;
import java.util.Objects;

/**
 * Final AI chat answer carrying structured {@link SqlProvenanceRecord} entries for every validated
 * query executed during the conversation, plus any fail-closed {@link SqlValidationRefusal}s.
 */
public record ChatAnswer(
        String text,
        List<SqlProvenanceRecord> provenance,
        List<SqlValidationRefusal> refusedQueries,
        int totalInputTokens,
        int totalOutputTokens,
        int turnsUsed) {

    public ChatAnswer {
        text = Objects.requireNonNullElse(text, "");
        provenance = List.copyOf(Objects.requireNonNull(provenance, "provenance"));
        refusedQueries = List.copyOf(Objects.requireNonNull(refusedQueries, "refusedQueries"));
    }
}
