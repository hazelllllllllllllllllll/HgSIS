package org.hydrogen.domain.scheduling;

import java.util.List;
import java.util.Set;

/**
 * A section roster as one viewer may see it: rows outside the viewer's reach are left out, and the student
 * number is dropped from rows whose student the viewer may not open in full.
 *
 * @param rows                 the seats shown
 * @param fullViewStudentIds   students whose record and full schedule the viewer may open
 * @param editableStudentIds   students whose schedule the viewer may change (drop buttons)
 * @param partial              true when seats outside the viewer's reach were left out
 */
public record ScopedRoster(List<RosterEntry> rows, Set<Long> fullViewStudentIds, Set<Long> editableStudentIds,
        boolean partial) {

    public ScopedRoster {
        rows = List.copyOf(rows);
        fullViewStudentIds = Set.copyOf(fullViewStudentIds);
        editableStudentIds = Set.copyOf(editableStudentIds);
    }
}
