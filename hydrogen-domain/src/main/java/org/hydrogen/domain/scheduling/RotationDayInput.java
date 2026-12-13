package org.hydrogen.domain.scheduling;

import java.time.LocalDate;

public record RotationDayInput(
        long schoolId,
        long schoolYearId,
        LocalDate calendarDate,
        boolean inSession,
        String dayCode,
        Long bellScheduleId,
        String note) {}
