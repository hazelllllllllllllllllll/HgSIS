package org.hydrogen.cepi.mi.gad;

import java.time.LocalDate;

/**
 * Immutable student cohort record for a SY 2026-2027 Michigan CEPI Graduation and Dropout (GAD) submission.
 */
public record GadCohortRecord(
        String uic,
        String localStudentId,
        String buildingCode,
        int cohortYear,
        String exitStatusCode,
        LocalDate exitDate,
        String outcome) {

    public GadCohortRecord {
        uic = stripOrNull(uic);
        localStudentId = stripOrNull(localStudentId);
        buildingCode = stripOrNull(buildingCode);
        exitStatusCode = stripOrNull(exitStatusCode);
        outcome = stripOrNull(outcome);
    }

    private static String stripOrNull(String v) {
        return v == null ? null : v.strip();
    }
}
