package org.hydrogen.domain.scheduling;

import java.time.LocalTime;

public record Section(
        long id,
        long schoolYearId,
        String schoolYearName,
        Long termId,
        String termName,
        long schoolId,
        String schoolName,
        Long hostSchoolId,
        String hostSchoolName,
        long courseId,
        String courseCode,
        String courseTitle,
        String sectionNumber,
        Long bellPeriodId,
        String periodCode,
        String periodName,
        LocalTime startsAt,
        LocalTime endsAt,
        String rotationDayCode,
        String room,
        Integer maxEnrollment,
        int activeEnrollmentCount,
        String teacherNames,
        boolean takesAttendance,
        boolean active,
        String edlinkId) {

    /** The physical building where the section meets: {@code hostSchoolId} when hosted, else {@code schoolId}. */
    public long effectiveSchoolId() {
        return hostSchoolId != null ? hostSchoolId : schoolId;
    }

    public String effectiveSchoolName() {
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
