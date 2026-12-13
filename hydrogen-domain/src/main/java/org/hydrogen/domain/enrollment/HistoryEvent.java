package org.hydrogen.domain.enrollment;

import java.time.LocalDateTime;
import java.util.List;

/**
 * One change in a student's History: every column one statement changed on one record, written as
 * {@link #summary()} (what and who) and {@link #detail()} (the values).
 *
 * @param key unique within a history; the id of the event's first row
 * @param subject what changed, in words: {@code student}, {@code enrollment}, {@code guardian},
 *     {@code guardian link}, {@code emergency contact}, {@code household} or {@code household member}
 * @param operation {@code INSERT}, {@code UPDATE} or {@code DELETE}
 * @param actorName who made the change; null when it was not a signed-in person
 */
public record HistoryEvent(
        long key,
        LocalDateTime changedAt,
        String actorName,
        String subject,
        String operation,
        long recordId,
        List<FieldChange> fields,
        String summary,
        String detail) {

    public HistoryEvent {
        fields = List.copyOf(fields);
    }
}
