package org.hydrogen.domain.scheduling;

import java.time.LocalTime;

public record BellPeriodInput(
        long bellScheduleId,
        int periodNumber,
        String code,
        String name,
        LocalTime startsAt,
        LocalTime endsAt,
        int instructionalMinutes,
        boolean homeroom,
        boolean attendancePeriod,
        int sortOrder) {}
