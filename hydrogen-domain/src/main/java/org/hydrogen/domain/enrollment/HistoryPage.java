package org.hydrogen.domain.enrollment;

import java.util.List;

/**
 * Some of a student's History, newest first. When {@code hasMore} is true, pass {@code nextBefore} to
 * {@link RecordHistoryService#history} for the next page.
 */
public record HistoryPage(List<HistoryEvent> events, boolean hasMore, Long nextBefore) {

    public HistoryPage {
        events = List.copyOf(events);
    }
}
