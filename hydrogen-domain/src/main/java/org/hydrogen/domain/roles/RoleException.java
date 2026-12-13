package org.hydrogen.domain.roles;

/** A role change that is refused. {@link #kind()} says why, in a form that screens and vectors can match. */
public class RoleException extends RuntimeException {

    /** The reasons, with the stable code used by the golden vectors. */
    public enum Kind {
        NOT_ALLOWED("not_allowed"),
        PRIVILEGE_ESCALATION("privilege_escalation"),
        SCOPE_RULE("scope_rule"),
        DUPLICATE_ASSIGNMENT("duplicate_assignment"),
        LAST_DISTRICT_ADMIN("last_district_admin"),
        LOCKED("locked"),
        NOT_FOUND("not_found"),
        INVALID("invalid"),
        NAME_TAKEN("name_taken"),
        STALE("stale");

        private final String code;

        Kind(String code) {
            this.code = code;
        }

        public String code() {
            return code;
        }
    }

    private final Kind kind;

    public RoleException(Kind kind, String message) {
        super(message);
        this.kind = kind;
    }

    public Kind kind() {
        return kind;
    }
}
