package org.hydrogen.domain.enrollment;

import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * An open enrollment's grade, FTE, kind and state fields as they should be after a change. It starts from
 * {@link #of(Enrollment)}, so a change names only what it alters.
 */
public record EnrollmentChange(String gradeLevel, BigDecimal fte, String role, Map<String, Object> stateFields) {

    public EnrollmentChange {
        stateFields = stateFields == null ? Map.of() : Map.copyOf(stateFields);
    }

    public static Builder of(Enrollment enrollment) {
        return new Builder(enrollment);
    }

    public static final class Builder {
        private String gradeLevel;
        private BigDecimal fte;
        private String role;
        private Map<String, Object> stateFields;

        private Builder(Enrollment e) {
            this.gradeLevel = e.gradeLevel();
            this.fte = e.fte();
            this.role = e.role();
            this.stateFields = new LinkedHashMap<>(e.stateFields());
        }

        public Builder gradeLevel(String value) { this.gradeLevel = value; return this; }
        public Builder fte(String value) { this.fte = value == null || value.isBlank() ? null : new BigDecimal(value.trim()); return this; }
        public Builder fte(BigDecimal value) { this.fte = value; return this; }
        public Builder role(String value) { this.role = value; return this; }
        public Builder stateFields(Map<String, Object> value) { this.stateFields = new LinkedHashMap<>(value); return this; }

        public EnrollmentChange build() {
            return new EnrollmentChange(gradeLevel, fte, role, stateFields);
        }
    }
}
