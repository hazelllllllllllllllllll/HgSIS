package org.hydrogen.cepi.mi.cteis;

import java.math.BigDecimal;

/** Immutable Career &amp; Technical Education Information System (MDE OCTE CTEIS) student course record. */
public record CteisRecord(
        String uic,
        String pic,
        String operatingDistrictCode,
        String buildingCode,
        String cteCipCode,
        String ctePsn,
        String cteStatus,
        String localCourseId,
        String localCourseTitle,
        String scedCourseCode,
        String completionStatus,
        BigDecimal creditsEarned,
        String gradeMark,
        String termCode) {

    public CteisRecord {
        uic = stripOrNull(uic);
        pic = stripOrNull(pic);
        operatingDistrictCode = stripOrNull(operatingDistrictCode);
        buildingCode = stripOrNull(buildingCode);
        cteCipCode = stripOrNull(cteCipCode);
        ctePsn = stripOrNull(ctePsn);
        cteStatus = stripOrNull(cteStatus);
        localCourseId = stripOrNull(localCourseId);
        localCourseTitle = stripOrNull(localCourseTitle);
        scedCourseCode = stripOrNull(scedCourseCode);
        completionStatus = stripOrNull(completionStatus);
        gradeMark = stripOrNull(gradeMark);
        termCode = stripOrNull(termCode);
    }

    private static String stripOrNull(String v) {
        return v == null ? null : v.strip();
    }
}
