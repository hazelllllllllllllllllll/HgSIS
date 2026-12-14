package org.hydrogen.domain.ai;

import java.time.Instant;
import java.util.Objects;

/**
 * One user-scoped Ask AI conversation row from {@code dbo.ai_conversations}.
 */
public record AiConversation(
        long id,
        long userId,
        String title,
        String contextJson,
        Instant createdAt,
        Instant updatedAt) {

    public AiConversation {
        Objects.requireNonNull(title, "title");
    }
}
