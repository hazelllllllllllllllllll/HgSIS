package org.hydrogen.domain.scheduling;

import java.util.List;
import java.util.Objects;

/**
 * What one viewer may see of a section roster, as SQL predicates on {@code dbo.students s} so the whole roster
 * resolves in one query whatever its size.
 *
 * @param allRows        the viewer sees every seat (wide reach at the offering or host school, or teaches the section)
 * @param rowSql         when not {@code allRows}, the predicate a student must meet for the seat to be shown
 * @param rowParams      parameters for {@code rowSql}, in order
 * @param fullViewSql    the predicate for students whose own record and full schedule the viewer may open
 * @param fullViewParams parameters for {@code fullViewSql}, in order
 * @param editSql        the predicate for students whose schedule the viewer may change
 * @param editParams     parameters for {@code editSql}, in order
 */
public record RosterVisibility(
        boolean allRows, String rowSql, List<Object> rowParams, String fullViewSql, List<Object> fullViewParams,
        String editSql, List<Object> editParams) {

    public RosterVisibility {
        Objects.requireNonNull(rowSql, "rowSql");
        Objects.requireNonNull(fullViewSql, "fullViewSql");
        Objects.requireNonNull(editSql, "editSql");
        rowParams = List.copyOf(rowParams);
        fullViewParams = List.copyOf(fullViewParams);
        editParams = List.copyOf(editParams);
    }
}
