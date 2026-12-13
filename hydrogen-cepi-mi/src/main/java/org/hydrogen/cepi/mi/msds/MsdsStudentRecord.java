package org.hydrogen.cepi.mi.msds;

import java.math.BigDecimal;
import java.time.LocalDate;

/**
 * Immutable student record for a Michigan CEPI MSDS collection (General Collection, SRM, or EOY).
 */
public record MsdsStudentRecord(
        String uic,
        String localStudentId,
        String legalFirstName,
        String legalMiddleName,
        String legalLastName,
        String legalNameSuffix,
        LocalDate dateOfBirth,
        String gender,
        String operatingDistrictCode,
        String buildingCode,
        String gradeCode,
        LocalDate entryDate,
        String entryCode,
        LocalDate exitDate,
        String exitCode,
        String residencyCode,
        BigDecimal fte,
        boolean nonpublicSharedTime,
        BigDecimal daysAttended,
        BigDecimal daysPossible,
        BigDecimal attendancePercent,
        boolean specialEdEligible,
        String primaryDisabilityCode,
        String specialEdProgramCode,
        boolean englishLearner,
        String freeReducedLunchCode,
        boolean homeless,
        String homelessResidenceCode) {

    public MsdsStudentRecord {
        uic = stripOrNull(uic);
        localStudentId = stripOrNull(localStudentId);
        legalFirstName = stripOrNull(legalFirstName);
        legalMiddleName = stripOrNull(legalMiddleName);
        legalLastName = stripOrNull(legalLastName);
        legalNameSuffix = stripOrNull(legalNameSuffix);
        gender = stripOrNull(gender);
        operatingDistrictCode = stripOrNull(operatingDistrictCode);
        buildingCode = stripOrNull(buildingCode);
        gradeCode = stripOrNull(gradeCode);
        entryCode = stripOrNull(entryCode);
        exitCode = stripOrNull(exitCode);
        residencyCode = stripOrNull(residencyCode);
        primaryDisabilityCode = stripOrNull(primaryDisabilityCode);
        specialEdProgramCode = stripOrNull(specialEdProgramCode);
        freeReducedLunchCode = stripOrNull(freeReducedLunchCode);
        homelessResidenceCode = stripOrNull(homelessResidenceCode);
    }

    private static String stripOrNull(String v) {
        return v == null ? null : v.strip();
    }
}
