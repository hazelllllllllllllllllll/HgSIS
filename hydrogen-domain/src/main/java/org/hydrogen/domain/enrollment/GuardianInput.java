package org.hydrogen.domain.enrollment;

/** What staff type for a guardian. Build one with {@link #builder}. */
public record GuardianInput(
        String firstName,
        String lastName,
        String email,
        String phoneMobile,
        String phoneHome,
        String phoneWork,
        String preferredPhoneKind,
        String preferredLanguage,
        boolean interpreterNeeded) {

    public static Builder builder(String firstName, String lastName) {
        return new Builder(firstName, lastName);
    }

    public static Builder of(Guardian guardian) {
        return new Builder(guardian.firstName(), guardian.lastName())
                .email(guardian.email())
                .mobile(guardian.phoneMobile())
                .home(guardian.phoneHome())
                .work(guardian.phoneWork())
                .preferredPhoneKind(guardian.preferredPhoneKind())
                .preferredLanguage(guardian.preferredLanguage())
                .interpreterNeeded(guardian.interpreterNeeded());
    }

    public static final class Builder {
        private final String firstName;
        private final String lastName;
        private String email;
        private String phoneMobile;
        private String phoneHome;
        private String phoneWork;
        private String preferredPhoneKind = "mobile";
        private String preferredLanguage;
        private boolean interpreterNeeded;

        private Builder(String firstName, String lastName) {
            this.firstName = firstName;
            this.lastName = lastName;
        }

        public Builder email(String value) { this.email = value; return this; }
        public Builder mobile(String value) { this.phoneMobile = value; return this; }
        public Builder home(String value) { this.phoneHome = value; return this; }
        public Builder work(String value) { this.phoneWork = value; return this; }
        public Builder preferredPhoneKind(String value) { this.preferredPhoneKind = value; return this; }
        public Builder preferredLanguage(String value) { this.preferredLanguage = value; return this; }
        public Builder interpreterNeeded(boolean value) { this.interpreterNeeded = value; return this; }

        public GuardianInput build() {
            return new GuardianInput(firstName, lastName, email, phoneMobile, phoneHome, phoneWork, preferredPhoneKind,
                    preferredLanguage, interpreterNeeded);
        }
    }
}
