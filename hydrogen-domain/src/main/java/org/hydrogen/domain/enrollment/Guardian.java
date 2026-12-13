package org.hydrogen.domain.enrollment;

/** A parent or guardian, as {@code dbo.guardians} holds them. */
public record Guardian(
        long id,
        String firstName,
        String lastName,
        String email,
        String phoneMobile,
        String phoneHome,
        String phoneWork,
        String preferredPhoneKind,
        String preferredLanguage,
        boolean interpreterNeeded) {

    public String displayName() {
        return GuardianLink.nameOf(firstName, lastName);
    }
}
