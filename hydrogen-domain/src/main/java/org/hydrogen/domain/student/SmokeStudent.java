package org.hydrogen.domain.student;

import java.util.Locale;
import java.util.Objects;

/**
 * One row of {@code dbo.students} with the name of its school, and where it sits among the district's
 * students, as the walking-skeleton student page shows it.
 *
 * @param uic the state's student identifier; null when not known
 * @param preferredFirstName null when the student goes by their first name
 * @param gradeLevel null when not recorded
 * @param position this student's place (1-based) when the district's students are ordered by id
 * @param total how many students the district has
 * @param previousId the id before this one in that order, or null for the first
 * @param nextId the id after this one in that order, or null for the last
 */
public record SmokeStudent(
        long id,
        String sisId,
        String uic,
        String firstName,
        String lastName,
        String preferredFirstName,
        String gradeLevel,
        String status,
        String schoolName,
        long position,
        long total,
        Long previousId,
        Long nextId) {

    public SmokeStudent {
        Objects.requireNonNull(sisId, "sisId");
        Objects.requireNonNull(firstName, "firstName");
        Objects.requireNonNull(lastName, "lastName");
        Objects.requireNonNull(status, "status");
        Objects.requireNonNull(schoolName, "schoolName");
    }

    /** "Last, First", the way a roster sorts. */
    public String displayName() {
        return lastName + ", " + firstName;
    }

    /** The status as a word to read: {@code active} becomes {@code Active}. */
    public String statusLabel() {
        return status.isEmpty() ? status : status.substring(0, 1).toUpperCase(Locale.ROOT) + status.substring(1);
    }
}
