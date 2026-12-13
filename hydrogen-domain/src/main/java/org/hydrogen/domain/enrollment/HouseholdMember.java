package org.hydrogen.domain.enrollment;

/** A student or a guardian living in a household. */
public record HouseholdMember(long id, Long studentId, Long guardianId, String firstName, String lastName) {

    public boolean isStudent() {
        return studentId != null;
    }

    public String displayName() {
        return GuardianLink.nameOf(firstName, lastName);
    }
}
