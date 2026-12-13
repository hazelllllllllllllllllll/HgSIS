package org.hydrogen.domain.home;

import java.util.List;

/**
 * What the To-Do panel shows.
 *
 * @param items          the open items, most urgent first (with the dismissed ones too when they were asked for)
 * @param dismissedCount how many items the person has dismissed or snoozed right now
 * @param skippedRules   ids of rules that could not run (a plugin rule the validator refused, say); never silently empty
 */
public record TodoResult(List<TodoItem> items, int dismissedCount, List<String> skippedRules) {

    public TodoResult {
        items = List.copyOf(items);
        skippedRules = List.copyOf(skippedRules);
    }

    public long openCount() {
        return items.stream().filter(i -> !i.dismissed()).count();
    }
}
