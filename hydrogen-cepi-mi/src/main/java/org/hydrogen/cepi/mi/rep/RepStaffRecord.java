package org.hydrogen.cepi.mi.rep;

import java.math.BigDecimal;
import java.time.LocalDate;

/** Immutable personnel assignment record for Michigan CEPI REP reporting. */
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
        String certificateNumber) {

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
    }

    private static String stripOrNull(String v) {
        return v == null ? null : v.strip();
    }
}
