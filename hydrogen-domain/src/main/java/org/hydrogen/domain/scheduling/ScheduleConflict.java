package org.hydrogen.domain.scheduling;

public record ScheduleConflict(
        Kind kind,
        long conflictingSectionId,
        String courseCode,
        String courseTitle,
        String sectionNumber,
        String message) {

    public enum Kind {
        TIME_OVERLAP,
        TRAVEL_BUFFER
    }
}
