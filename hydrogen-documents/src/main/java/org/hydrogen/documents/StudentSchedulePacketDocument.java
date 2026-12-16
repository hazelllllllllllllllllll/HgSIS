package org.hydrogen.documents;

import java.time.LocalDate;
import java.util.List;
import java.util.Objects;

/**
 * Immutable bulk student schedule packet print model supporting full-page and half-sheet (two-up)
 * layouts with optional homeroom distribution cover sheets and AM/PM transportation summaries.
 */
public record StudentSchedulePacketDocument(
        DistrictHeader district,
        String schoolYearName,
        String termLabel,
        LocalDate generatedOn,
        LayoutMode layoutMode,
        boolean includeHomeroomDividers,
        boolean includeBusSummary,
        List<StudentScheduleCard> students) {

    public StudentSchedulePacketDocument {
        Objects.requireNonNull(district, "district");
        Objects.requireNonNull(generatedOn, "generatedOn");
        Objects.requireNonNull(layoutMode, "layoutMode");
        schoolYearName = clean(schoolYearName);
        termLabel = clean(termLabel);
        students = students == null ? List.of() : List.copyOf(students);
    }

    public enum LayoutMode { ONE_PER_PAGE, TWO_UP }

    public record ScheduleRow(
            String periodLabel,
            String timeRange,
            String courseCode,
            String courseTitle,
            String sectionNumber,
            String teacherName,
            String room,
            String daysLabel) {
        public ScheduleRow {
            periodLabel = clean(periodLabel);
            timeRange = clean(timeRange);
            courseCode = clean(courseCode);
            courseTitle = clean(courseTitle);
            sectionNumber = clean(sectionNumber);
            teacherName = clean(teacherName);
            room = clean(room);
            daysLabel = clean(daysLabel);
        }
    }

    public record StudentScheduleCard(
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
            List<ScheduleRow> rows) {
        public StudentScheduleCard {
            displayName = clean(displayName);
            localIdLabel = clean(localIdLabel);
            localId = clean(localId);
            gradeLevel = clean(gradeLevel);
            schoolName = clean(schoolName);
            homeroomLabel = clean(homeroomLabel);
            counselorName = clean(counselorName);
            amBusSummary = clean(amBusSummary);
            pmBusSummary = clean(pmBusSummary);
            rows = rows == null ? List.of() : List.copyOf(rows);
        }
    }

    private static String clean(String value) {
        return value == null ? "" : value.strip();
    }
}
