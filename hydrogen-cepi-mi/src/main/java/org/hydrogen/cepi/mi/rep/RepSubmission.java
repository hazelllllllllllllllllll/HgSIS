package org.hydrogen.cepi.mi.rep;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** Immutable Michigan CEPI Registry of Educational Personnel (REP) submission payload. */
public record RepSubmission(
        String schoolYear,
        String collectionPeriod,
        String submittingEntityCode,
        LocalDate submissionDate,
        List<RepStaffRecord> staff) {

    public RepSubmission {
        schoolYear = schoolYear == null ? null : schoolYear.strip();
        collectionPeriod = collectionPeriod == null ? null : collectionPeriod.strip();
        submittingEntityCode = submittingEntityCode == null ? null : submittingEntityCode.strip();
        staff = staff == null ? List.of() : Collections.unmodifiableList(new ArrayList<>(staff));
    }
}
