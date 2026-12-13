package org.hydrogen.domain.home;

import java.time.Instant;
import java.util.Objects;

/**
 * One line of the To-Do panel: a rule, the place it applies to, and how many records it found. It carries a count
 * and a link, never a student's name, because Home can be on a classroom screen.
 *
 * @param key        stable id of this item for this person; what Dismiss and Restore name
 * @param ruleId     the rule that raised it
 * @param schoolId   the school it covers, or null when it covers the district or the person's own classes
 * @param schoolName that school's name, or "All schools" / "My classes"
 * @param dismissed  true when the person has dismissed or snoozed it (only listed when asked for)
 * @param snoozedUntil when a snooze ends; null for a dismissal with no end
 * @param custom     true when an installed plugin supplied the rule
 * @param canSnooze  false on same-day dated items (which already reset tomorrow), true otherwise
 */
public record TodoItem(String key, String ruleId, String title, String description, TodoSeverity severity, long count,
        String href, Long schoolId, String schoolName, boolean dismissed, Instant snoozedUntil, boolean custom,
        boolean canSnooze) {

    public TodoItem {
        Objects.requireNonNull(key, "key");
        Objects.requireNonNull(ruleId, "ruleId");
        Objects.requireNonNull(title, "title");
        Objects.requireNonNull(severity, "severity");
        description = description == null ? "" : description;
        schoolName = schoolName == null ? "" : schoolName;
    }

    TodoItem withDismissal(Instant until) {
        return new TodoItem(key, ruleId, title, description, severity, count, href, schoolId, schoolName, true, until,
                custom, canSnooze);
    }
}
