package org.hydrogen.domain.enrollment;

/** One line of a student list: enough to pick the right student. */
public record StudentSummary(
        long id,
        String sisId,
        String stateStudentId,
        String firstName,
        String lastName,
        String preferredFirstName,
        String gradeLevel,
        String status,
        String schoolName) {

    /** "Last, First", the way a roster sorts. */
    public String displayName() {
        return lastName + ", " + firstName;
    }
}
