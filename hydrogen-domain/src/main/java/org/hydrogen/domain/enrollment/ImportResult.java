package org.hydrogen.domain.enrollment;

import java.util.List;

/**
 * What one roster import did. {@code status} is {@code succeeded}, {@code failed} (the run could not read or
 * apply the roster at all) or {@code refused} (another run was in progress). {@code errors} lists the rows
 * the run left out and why. {@code runId} is null for a refused run.
 */
public record ImportResult(
        Long runId,
        String status,
        int schoolsCreated,
        int studentsCreated,
        int enrollmentsCreated,
        int skipped,
        List<String> errors) {

    public ImportResult {
        errors = List.copyOf(errors);
    }
}
