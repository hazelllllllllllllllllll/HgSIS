package org.hydrogen.cepi.mi.earlyroster;

import java.time.LocalDate;

/**
 * Immutable student record for a SY 2026-2027 Michigan CEPI Early Roster collection.
 */
public record EarlyRosterStudentRecord(
        String uic,
        String localStudentId,
        String lastName,
        String firstName,
        LocalDate birthDate,
        String gradeLevel,
        String buildingCode,
        LocalDate enrollmentDate) {

    public EarlyRosterStudentRecord {
        uic = stripOrNull(uic);
        localStudentId = stripOrNull(localStudentId);
        lastName = stripOrNull(lastName);
        firstName = stripOrNull(firstName);
        gradeLevel = stripOrNull(gradeLevel);
        buildingCode = stripOrNull(buildingCode);
    }

    private static String stripOrNull(String v) {
        return v == null ? null : v.strip();
    }
}
