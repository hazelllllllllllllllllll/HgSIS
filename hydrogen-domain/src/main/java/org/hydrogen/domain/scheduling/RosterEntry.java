package org.hydrogen.domain.scheduling;

import java.time.LocalDate;

/**
 * One student's seat on a section roster.
 *
 * <p>Scoped intentionally to the roster fields allowed across the cross-campus FERPA boundary
 * (name, student number, grade, home school, seat, start/end dates) — never home-school schedules
 * or sensitive student profile fields.
 */
public record RosterEntry(
        long scheduleId,
        long sectionId,
        long studentId,
        String sisId,
        String firstName,
        String lastName,
        String displayName,
        String gradeLevel,
        long homeSchoolId,
        String homeSchoolName,
        String seatNumber,
        LocalDate startDate,
        LocalDate endDate,
        String status) {}
