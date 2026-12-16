package org.hydrogen.documents;

import java.time.LocalDate;
import java.util.List;
import java.util.Objects;

/**
 * Immutable all-in-one First Day Sheet welcome and onboarding handout print model.
 */
public record FirstDaySheetDocument(
        DistrictHeader district,
        String schoolYearName,
        String termLabel,
        LocalDate generatedOn,
        String welcomeHeading,
        String welcomeMessage,
        String portalUrl,
        String schoolPhone,
        String attendanceLine,
        String appBoxTitle,
        String appBoxMessage,
        boolean includeSchedule,
        boolean includeBusSummary,
        boolean includeLoginGuide,
        boolean includeAppBox,
        List<FirstDayStudentCard> students) {

    public FirstDaySheetDocument {
        Objects.requireNonNull(district, "district");
        Objects.requireNonNull(generatedOn, "generatedOn");
        schoolYearName = clean(schoolYearName);
        termLabel = clean(termLabel);
        welcomeHeading = clean(welcomeHeading);
        welcomeMessage = clean(welcomeMessage);
        portalUrl = clean(portalUrl);
        schoolPhone = clean(schoolPhone);
        attendanceLine = clean(attendanceLine);
        appBoxTitle = clean(appBoxTitle);
        appBoxMessage = clean(appBoxMessage);
        students = students == null ? List.of() : List.copyOf(students);
    }

    public record FirstDayStudentCard(
            long studentId,
            String displayName,
            String localIdLabel,
            String localId,
            String gradeLevel,
            String schoolName,
            String homeroomLabel,
            String counselorName,
            String amBusSummary,
            String pmBusSummary,
            String portalEmail,
            boolean portalProvisioned,
            List<StudentSchedulePacketDocument.ScheduleRow> rows) {
        public FirstDayStudentCard {
            displayName = clean(displayName);
            localIdLabel = clean(localIdLabel);
            localId = clean(localId);
            gradeLevel = clean(gradeLevel);
            schoolName = clean(schoolName);
            homeroomLabel = clean(homeroomLabel);
            counselorName = clean(counselorName);
            amBusSummary = clean(amBusSummary);
            pmBusSummary = clean(pmBusSummary);
            portalEmail = clean(portalEmail);
            rows = rows == null ? List.of() : List.copyOf(rows);
        }
    }

    private static String clean(String value) {
        return value == null ? "" : value.strip();
    }
}
