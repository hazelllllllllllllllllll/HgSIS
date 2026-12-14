package org.hydrogen.domain.customfields;

import java.util.Objects;

/**
 * Validation or authorization failure for zero-DDL custom field definitions and values.
 */
public final class CustomFieldException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    public enum Kind {
        FORBIDDEN,
        NOT_FOUND,
        INVALID,
        DUPLICATE
    }

    private final Kind kind;

    public CustomFieldException(Kind kind, String message) {
        super(Objects.requireNonNull(message, "message"));
        this.kind = Objects.requireNonNull(kind, "kind");
    }

    public CustomFieldException(Kind kind, String message, Throwable cause) {
        super(Objects.requireNonNull(message, "message"), cause);
        this.kind = Objects.requireNonNull(kind, "kind");
    }

    public Kind kind() {
        return kind;
    }
}
