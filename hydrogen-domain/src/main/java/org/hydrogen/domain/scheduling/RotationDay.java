package org.hydrogen.domain.scheduling;

import java.time.LocalDate;

public record RotationDay(
        long id,
        long schoolId,
        long schoolYearId,
        LocalDate calendarDate,
        boolean inSession,
        String dayCode,
        Long bellScheduleId,
        String note) {}
