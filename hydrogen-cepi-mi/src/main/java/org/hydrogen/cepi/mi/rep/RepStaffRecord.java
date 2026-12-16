package org.hydrogen.cepi.mi.rep;

import java.math.BigDecimal;
import java.time.LocalDate;

/** Immutable personnel assignment record for Michigan CEPI REP reporting (Fall &amp; EOY). */
public record RepStaffRecord(
        String pic,
        String legalFirstName,
        String legalMiddleName,
        String legalLastName,
        String legalNameSuffix,
        LocalDate dateOfBirth,
        String operatingDistrictCode,
        String buildingCode,
        String assignmentCode,
        BigDecimal fte,
        String credentialStatus,
        String certificateNumber,
        String fieldCode,
        String gradeSpan,
        String effectivenessRating,
        String fundingSourceCode) {

    public RepStaffRecord {
        pic = stripOrNull(pic);
        legalFirstName = stripOrNull(legalFirstName);
        legalMiddleName = stripOrNull(legalMiddleName);
        legalLastName = stripOrNull(legalLastName);
        legalNameSuffix = stripOrNull(legalNameSuffix);
        operatingDistrictCode = stripOrNull(operatingDistrictCode);
        buildingCode = stripOrNull(buildingCode);
        assignmentCode = stripOrNull(assignmentCode);
        credentialStatus = stripOrNull(credentialStatus);
        certificateNumber = stripOrNull(certificateNumber);
        fieldCode = stripOrNull(fieldCode);
        gradeSpan = stripOrNull(gradeSpan);
        effectivenessRating = stripOrNull(effectivenessRating);
        fundingSourceCode = stripOrNull(fundingSourceCode);
    }

    /** Backwards-compatible 12-argument constructor. */
    public RepStaffRecord(
            String pic,
            String legalFirstName,
            String legalMiddleName,
            String legalLastName,
            String legalNameSuffix,
            LocalDate dateOfBirth,
            String operatingDistrictCode,
            String buildingCode,
            String assignmentCode,
            BigDecimal fte,
            String credentialStatus,
            String certificateNumber) {
        this(
                pic,
                legalFirstName,
                legalMiddleName,
                legalLastName,
                legalNameSuffix,
                dateOfBirth,
                operatingDistrictCode,
                buildingCode,
                assignmentCode,
                fte,
                credentialStatus,
                certificateNumber,
                null,
                null,
                null,
                null);
    }

    private static String stripOrNull(String v) {
        return v == null ? null : v.strip();
    }
}
