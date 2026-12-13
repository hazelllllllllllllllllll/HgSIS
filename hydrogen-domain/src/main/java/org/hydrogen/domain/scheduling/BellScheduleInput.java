package org.hydrogen.domain.scheduling;

public record BellScheduleInput(
        long schoolId,
        long schoolYearId,
        String name,
        String scheduleKind,
        boolean isDefault) {}
