package org.hydrogen.cepi.mi.tsdl;

import java.time.LocalDate;
import java.util.List;

/** Immutable Michigan CEPI Teacher-Student Data Link (TSDL) submission payload. */
public record TsdlSubmission(
        String schoolYear,
        String collectionPeriod,
        String submittingEntityCode,
        LocalDate submissionDate,
        List<TsdlCourseRecord> records) {

    public TsdlSubmission {
        records = records == null ? List.of() : List.copyOf(records);
    }
}
