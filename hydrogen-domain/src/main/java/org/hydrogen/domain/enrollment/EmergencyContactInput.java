package org.hydrogen.domain.enrollment;

/** What staff type for an emergency contact. */
public record EmergencyContactInput(
        String firstName,
        String lastName,
        String relationship,
        String phonePrimary,
        String phoneAlternate,
        Integer priority,
        boolean canPickUp,
        String notes) {}
