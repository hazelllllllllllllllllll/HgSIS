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

    public TsdlCourseRecord {
        uic = stripOrNull(uic);
        pic = stripOrNull(pic);
        operatingDistrictCode = stripOrNull(operatingDistrictCode);
        buildingCode = stripOrNull(buildingCode);
        scedCourseCode = stripOrNull(scedCourseCode);
        subjectAreaCode = stripOrNull(subjectAreaCode);
        localCourseId = stripOrNull(localCourseId);
        localCourseTitle = stripOrNull(localCourseTitle);
        completionStatus = stripOrNull(completionStatus);
        gradeMark = stripOrNull(gradeMark);
        termCode = stripOrNull(termCode);
    }

    private static String stripOrNull(String v) {
        return v == null ? null : v.strip();
    }
}
