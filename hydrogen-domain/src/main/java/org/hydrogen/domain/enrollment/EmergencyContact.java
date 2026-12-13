package org.hydrogen.domain.enrollment;

/** Someone to call who is not a guardian on file. Priority 1 is called first. */
public record EmergencyContact(
        long id,
        long studentId,
        String firstName,
        String lastName,
        String relationship,
        String phonePrimary,
        String phoneAlternate,
        int priority,
        boolean canPickUp,
        String notes) {

    public String displayName() {
        return lastName + ", " + firstName;
    }
}
