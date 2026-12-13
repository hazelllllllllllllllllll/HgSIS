package org.hydrogen.domain.scheduling;

public record SectionInput(
        long schoolYearId,
        Long termId,
        long schoolId,
        Long hostSchoolId,
        long courseId,
        String sectionNumber,
        Long bellPeriodId,
        String rotationDayCode,
        String room,
        Integer maxEnrollment,
        boolean takesAttendance) {}
