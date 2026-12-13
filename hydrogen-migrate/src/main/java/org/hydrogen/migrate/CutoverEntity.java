package org.hydrogen.migrate;

import java.util.List;
import java.util.Set;

/** The legacy record types a cutover bundle carries, with the canonical field names a profile maps onto. */
public enum CutoverEntity {
    STUDENT(
            List.of("sis_id", "state_student_id", "first_name", "middle_name", "last_name", "birth_date",
                    "school_code", "grade_level"),
            Set.of("sis_id", "first_name", "last_name", "birth_date"),
            Set.of("state_student_id")),
    ENROLLMENT(
            List.of("enrollment_id", "sis_id", "school_code", "school_year", "entry_date", "exit_date", "fte",
                    "enrollment_type"),
            Set.of("sis_id", "school_code", "entry_date", "fte", "enrollment_type"),
            Set.of("school_year", "exit_date")),
    GUARDIAN(
            List.of("guardian_id", "sis_id", "first_name", "last_name", "relationship"),
            Set.of("guardian_id", "sis_id"),
            Set.of()),
    TRANSCRIPT(
            List.of("sis_id", "school_year", "course_code", "course_title", "mark", "status", "credits_attempted",
                    "credits_earned"),
            Set.of("sis_id", "school_year", "course_code", "credits_attempted", "credits_earned"),
            Set.of());

    private final List<String> fields;
    private final Set<String> required;
    private final Set<String> checked;

    CutoverEntity(List<String> fields, Set<String> required, Set<String> checked) {
        this.fields = fields;
        this.required = required;
        this.checked = checked;
    }

    /** Canonical field names, in a fixed order. */
    public List<String> fields() {
        return fields;
    }

    /** Canonical fields whose column must exist and whose value must not be blank. */
    public Set<String> required() {
        return required;
    }

    /**
     * Optional fields that feed a preflight check (duplicate state ids, open FTE, school year grouping). Their
     * column must exist unless the profile declares the field intentionally absent, because reading blanks would
     * silently switch the check off.
     */
    public Set<String> checked() {
        return checked;
    }

    /** Lower-case label used in reports and digests. */
    public String label() {
        return name().toLowerCase(java.util.Locale.ROOT);
    }
}
