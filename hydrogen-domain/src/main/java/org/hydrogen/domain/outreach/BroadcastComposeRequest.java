package org.hydrogen.domain.outreach;

import java.time.Instant;
import java.util.List;
import java.util.Objects;

/**
 * Request to preview or launch a family outreach broadcast.
 */
public record BroadcastComposeRequest(
        Long schoolId,
        String gradeLevel,
        Long sectionId,
        OutreachPriority priority,
        List<OutreachChannel> channels,
        String title,
        String bodyText,
        Instant scheduledFor) {

    public BroadcastComposeRequest {
        priority = priority == null ? OutreachPriority.ROUTINE : priority;
        channels = channels == null ? List.of() : List.copyOf(channels);
        gradeLevel = gradeLevel == null || gradeLevel.isBlank() ? null : gradeLevel.trim();
        title = title == null ? null : title.trim();
        bodyText = bodyText == null ? null : bodyText.trim();
        Objects.requireNonNull(priority, "priority");
    }
}
