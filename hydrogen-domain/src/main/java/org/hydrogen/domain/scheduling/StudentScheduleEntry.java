package org.hydrogen.domain.scheduling;

import java.time.LocalDate;
import java.time.LocalTime;

public record StudentScheduleEntry(
        long scheduleId,
        long studentId,
        long sectionId,
        Long enrollmentId,
        long courseId,
        String courseCode,
        String courseTitle,
        String sectionNumber,
        long schoolId,
        String schoolName,
        Long hostSchoolId,
        String hostSchoolName,
        Long termId,
        String termName,
        Long bellPeriodId,
        String periodCode,
        String periodName,
        LocalTime startsAt,
        LocalTime endsAt,
        String rotationDayCode,
        String room,
        String teacherNames,
        String seatNumber,
        LocalDate startDate,
        LocalDate endDate,
        String status) {

    public String effectiveBuildingName() {
        return hostSchoolName != null ? hostSchoolName : schoolName;
    }

    public String dayLabel() {
        return rotationDayCode == null || rotationDayCode.isBlank() ? "Daily" : rotationDayCode;
    }

    public String timeLabel() {
        if (startsAt == null || endsAt == null) {
            return "Unscheduled";
        }
        return startsAt + "–" + endsAt;
    }
}
