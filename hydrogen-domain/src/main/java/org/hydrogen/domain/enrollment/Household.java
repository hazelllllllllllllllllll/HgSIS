package org.hydrogen.domain.enrollment;

import java.time.LocalDate;
import java.util.List;

/** A household: one address and the students and guardians who live there. */
public record Household(
        long id,
        String street1,
        String street2,
        String city,
        String stateCode,
        String postalCode,
        LocalDate residencyVerifiedOn,
        List<HouseholdMember> members) {

    public Household {
        members = List.copyOf(members);
    }

    /** The address as one line, or null when it has none. */
    public String addressLine() {
        StringBuilder line = new StringBuilder();
        for (String part : new String[] {street1, street2, city, stateCode, postalCode}) {
            if (part != null && !part.isBlank()) {
                if (!line.isEmpty()) {
                    line.append(", ");
                }
                line.append(part);
            }
        }
        return line.isEmpty() ? null : line.toString();
    }
}
