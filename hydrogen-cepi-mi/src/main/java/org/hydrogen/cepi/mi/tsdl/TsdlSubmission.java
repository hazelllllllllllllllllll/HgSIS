package org.hydrogen.cepi.mi.tsdl;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** Immutable Michigan CEPI Teacher-Student Data Link (TSDL) submission payload. */
public record TsdlSubmission(
        String schoolYear,
        String collectionPeriod,
        String submittingEntityCode,
        LocalDate submissionDate,
        List<TsdlCourseRecord> records) {

    public TsdlSubmission {
        schoolYear = schoolYear == null ? null : schoolYear.strip();
        collectionPeriod = collectionPeriod == null ? null : collectionPeriod.strip();
        submittingEntityCode = submittingEntityCode == null ? null : submittingEntityCode.strip();
        records = records == null ? List.of() : Collections.unmodifiableList(new ArrayList<>(records));
    }
}
