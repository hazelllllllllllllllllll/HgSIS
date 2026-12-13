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
}
