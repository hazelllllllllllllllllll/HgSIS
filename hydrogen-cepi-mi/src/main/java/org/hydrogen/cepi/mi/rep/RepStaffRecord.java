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
}
