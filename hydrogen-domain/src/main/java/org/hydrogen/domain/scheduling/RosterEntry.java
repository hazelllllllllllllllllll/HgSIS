package org.hydrogen.domain.scheduling;

import java.time.LocalDate;

/**
 * One student's seat on a section roster.
 *
 * <p>Scoped intentionally to the roster fields allowed across the cross-campus FERPA boundary
 * (name, grade, home school, seat, start/end dates, plus the student number only where the viewer may
 * open the student's own record — see {@link #withoutStudentNumber()}) — never home-school schedules or
 * sensitive student profile fields.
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
        String status) {

    /** A copy with the student number removed, for viewers who may see the seat but not the student's record. */
    public RosterEntry withoutStudentNumber() {
        return new RosterEntry(scheduleId, sectionId, studentId, null, firstName, lastName, displayName, gradeLevel,
                homeSchoolId, homeSchoolName, seatNumber, startDate, endDate, status);
    }
}
