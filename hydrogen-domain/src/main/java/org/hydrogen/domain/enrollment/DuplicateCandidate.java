package org.hydrogen.domain.enrollment;

import java.time.LocalDate;

/** An existing student who may be the person being entered again. */
public record DuplicateCandidate(
        long studentId,
        String firstName,
        String lastName,
        LocalDate birthDate,
        String gradeLevel,
        String status,
        String schoolName,
        String reason) {

    public static final String SAME_STATE_ID = "the same state student ID";
    public static final String SAME_NAME_AND_BIRTH_DATE = "the same name and birth date";

    /** True when the match holds the state student ID being entered; that cannot be confirmed away. */
    public boolean sameStateId() {
        return SAME_STATE_ID.equals(reason);
    }

    public String displayName() {
        return lastName + ", " + firstName;
    }
}
