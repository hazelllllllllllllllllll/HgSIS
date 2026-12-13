package org.hydrogen.domain.scheduling;

import java.time.LocalTime;

public record BellPeriod(
        long id,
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
