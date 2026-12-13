package org.hydrogen.domain.scheduling;

public record BellSchedule(
        long id,
        long schoolId,
        long schoolYearId,
        String name,
        String scheduleKind,
        boolean isDefault,
        boolean active) {}
