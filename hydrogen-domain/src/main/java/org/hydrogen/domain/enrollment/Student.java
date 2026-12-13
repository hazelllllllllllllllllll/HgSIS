package org.hydrogen.domain.enrollment;

import java.time.LocalDate;
import java.util.Locale;
import java.util.Map;

/**
 * One row of {@code dbo.students} with the name of the school it currently belongs to.
 *
 * <p>{@code schoolId}, {@code gradeLevel} and {@code status} mirror the student's open primary enrollment;
 * {@link EnrollmentService} keeps them in step, so staff change them by changing the enrollment.
 */
public record Student(
        long id,
        String sisId,
        String stateStudentId,
        String firstName,
        String middleName,
        String lastName,
        String generationCode,
        String preferredFirstName,
        LocalDate birthDate,
        String gender,
        Integer multipleBirthOrder,
        Integer graduationCohortYear,
        String gradeLevel,
        String status,
        long schoolId,
        String schoolName,
        Map<String, Object> stateFields,
        String edlinkId) {

    public Student {
        stateFields = stateFields == null ? Map.of() : Map.copyOf(stateFields);
    }

    /** "Last, First", the way a roster sorts. */
    public String displayName() {
        return lastName + ", " + firstName;
    }

    /** The status as a word to read: {@code withdrawn} becomes {@code Withdrawn}. */
    public String statusLabel() {
        return status == null || status.isEmpty() ? "" : status.substring(0, 1).toUpperCase(Locale.ROOT) + status.substring(1);
    }
}
