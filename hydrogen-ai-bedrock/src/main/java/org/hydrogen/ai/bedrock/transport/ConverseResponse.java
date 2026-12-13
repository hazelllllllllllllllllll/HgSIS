package org.hydrogen.ai.bedrock.transport;

import java.util.List;
import java.util.Objects;

/**
 * Immutable response parsed from Bedrock Runtime {@code POST /model/{modelId}/converse}.
 */
public record ConverseResponse(
        String text,
        List<ContentBlock.ToolUse> toolUses,
        String stopReason,
        int inputTokens,
        int outputTokens) {

    public ConverseResponse {
        text = text == null ? "" : text;
        toolUses = toolUses == null ? List.of() : List.copyOf(toolUses);
        stopReason = Objects.requireNonNullElse(stopReason, "end_turn");
    }

    public static ConverseResponse textOnly(String text, int inputTokens, int outputTokens) {
        return new ConverseResponse(text, List.of(), "end_turn", inputTokens, outputTokens);
    }

    public boolean wantsToolUse() {
        return !toolUses.isEmpty() && "tool_use".equals(stopReason);
    }
}
