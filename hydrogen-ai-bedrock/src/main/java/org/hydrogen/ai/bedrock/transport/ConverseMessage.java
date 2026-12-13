package org.hydrogen.ai.bedrock.transport;

import java.util.List;
import java.util.Objects;

/**
 * One message turn in a Bedrock Converse conversation.
 */
public record ConverseMessage(String role, List<ContentBlock> content) {

    public ConverseMessage {
        Objects.requireNonNull(role, "role");
        content = List.copyOf(Objects.requireNonNull(content, "content"));
    }

    public static ConverseMessage user(String text) {
        return new ConverseMessage("user", List.of(new ContentBlock.Text(text)));
    }

    public static ConverseMessage assistant(List<ContentBlock> blocks) {
        return new ConverseMessage("assistant", blocks);
    }

    public static ConverseMessage toolResults(List<ContentBlock> results) {
        return new ConverseMessage("user", results);
    }
}
