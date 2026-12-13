package org.hydrogen.cepi.mi.rep;

import java.time.LocalDate;
import java.util.List;

/** Immutable Michigan CEPI Registry of Educational Personnel (REP) submission payload. */
public record RepSubmission(
        String schoolYear,
        String collectionPeriod,
        String submittingEntityCode,
        LocalDate submissionDate,
        List<RepStaffRecord> staff) {

    public RepSubmission {
        staff = staff == null ? List.of() : List.copyOf(staff);
    }
}
