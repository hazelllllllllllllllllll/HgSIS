package org.hydrogen.domain.ai;

import java.time.Instant;
import java.util.List;
import java.util.Objects;

/**
 * One message inside an {@link AiConversation} from {@code dbo.ai_messages}, with parsed SQL provenance.
 */
public record AiMessage(
        long id,
        long conversationId,
        String role,
        String content,
        String sqlProvenanceJson,
        List<AiProvenanceEntry> provenance,
        Instant createdAt) {

    public static final String ROLE_USER = "user";
    public static final String ROLE_ASSISTANT = "assistant";
    public static final String ROLE_TOOL = "tool";

    public AiMessage {
        Objects.requireNonNull(role, "role");
        Objects.requireNonNull(content, "content");
        provenance = provenance == null ? List.of() : List.copyOf(provenance);
    }
}
