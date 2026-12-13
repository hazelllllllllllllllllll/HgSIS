package org.hydrogen.domain.scheduling;

import java.time.LocalDate;

/**
 * A request to seat a student in a section. {@code overrideCapacity} places the student even when the section
 * is full; callers set it only after the actor confirmed the override and holds master-schedule edit rights at
 * the offering school. Period and travel conflicts are never overridable.
 */
public record EnrollStudentRequest(
        long studentId,
        long sectionId,
        LocalDate startDate,
        LocalDate endDate,
        String seatNumber,
        boolean overrideCapacity) {

    public EnrollStudentRequest(long studentId, long sectionId, LocalDate startDate, LocalDate endDate, String seatNumber) {
        this(studentId, sectionId, startDate, endDate, seatNumber, false);
    }
}
