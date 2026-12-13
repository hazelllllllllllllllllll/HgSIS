package org.hydrogen.domain.enrollment;

/** A guardian found by searching, for picking one who is already on file. */
public record GuardianSummary(long id, String firstName, String lastName, String email, String phoneMobile) {

    public String displayName() {
        return GuardianLink.nameOf(firstName, lastName);
    }
}
