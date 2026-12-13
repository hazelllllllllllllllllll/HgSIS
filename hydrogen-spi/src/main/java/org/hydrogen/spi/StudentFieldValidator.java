package org.hydrogen.spi;

import java.util.List;
import java.util.Map;
import java.util.Objects;

/** Validates state-specific student fields (identifier format, residency / fiscal-agent codes, ...). */
@FunctionalInterface
public interface StudentFieldValidator {

    /**
     * @param fields state field name to raw value; absent or blank values mean "not provided"
     * @return every violation found; empty when the fields are acceptable
     */
    List<FieldViolation> validate(Map<String, String> fields);

    /**
     * @param field   the offending field name
     * @param code    stable machine code, e.g. {@code invalid_format}
     * @param message human-readable explanation
     */
    record FieldViolation(String field, String code, String message) {
        public FieldViolation {
            Objects.requireNonNull(field, "field");
            Objects.requireNonNull(code, "code");
            Objects.requireNonNull(message, "message");
        }
    }
}
