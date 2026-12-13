package org.hydrogen.domain.scheduling;

import java.util.List;
import java.util.Set;

/**
 * A section roster as one viewer may see it: rows outside the viewer's reach are left out, and the student
 * number is dropped from rows whose student the viewer may not open in full.
 */
public record ScopedRoster(List<RosterEntry> rows, Set<Long> fullViewStudentIds) {

    public ScopedRoster {
        rows = List.copyOf(rows);
        fullViewStudentIds = Set.copyOf(fullViewStudentIds);
    }
}
