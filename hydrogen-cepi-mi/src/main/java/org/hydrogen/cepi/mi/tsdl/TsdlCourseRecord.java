package org.hydrogen.cepi.mi.tsdl;

import java.math.BigDecimal;

/** Immutable course enrollment / outcome record for Michigan CEPI TSDL reporting. */
public record TsdlCourseRecord(
        String uic,
        String pic,
        String operatingDistrictCode,
        String buildingCode,
        String scedCourseCode,
        String subjectAreaCode,
        String localCourseId,
        String localCourseTitle,
        String completionStatus,
        BigDecimal creditsAttempted,
        BigDecimal creditsEarned,
        String gradeMark,
        boolean dualEnrollment,
        boolean virtualDelivery,
        boolean cte,
        String termCode) {
}
