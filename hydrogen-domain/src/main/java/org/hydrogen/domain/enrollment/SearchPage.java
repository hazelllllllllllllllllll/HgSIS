package org.hydrogen.domain.enrollment;

import java.util.List;

/** One page of a student search, and how many students matched in all. */
public record SearchPage(List<StudentSummary> rows, long total) {

    public SearchPage {
        rows = List.copyOf(rows);
    }
}
