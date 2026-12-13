package org.hydrogen.ai.bedrock.transport;

import java.util.List;
import java.util.Objects;

/**
 * Immutable request to Bedrock Runtime {@code POST /model/{modelId}/converse}.
 */
public record ConverseRequest(
        String modelId,
        String systemPrompt,
        List<ConverseMessage> messages,
        List<ToolDefinition> tools,
        int maxTokens) {

    public ConverseRequest {
        modelId = Objects.requireNonNull(modelId, "modelId").trim();
        if (modelId.isEmpty()) {
            throw new IllegalArgumentException("modelId must not be blank");
        }
        systemPrompt = systemPrompt == null ? "" : systemPrompt;
        messages = List.copyOf(Objects.requireNonNull(messages, "messages"));
        tools = tools == null ? List.of() : List.copyOf(tools);
        if (maxTokens <= 0) {
            throw new IllegalArgumentException("maxTokens must be positive");
        }
    }

    public static ConverseRequest singleTurn(String modelId, String systemPrompt, String userPrompt, int maxTokens) {
        return new ConverseRequest(
                modelId,
                systemPrompt,
                List.of(ConverseMessage.user(userPrompt)),
                List.of(),
                maxTokens);
    }
}
