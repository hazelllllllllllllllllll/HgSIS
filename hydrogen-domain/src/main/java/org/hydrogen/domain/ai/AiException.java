package org.hydrogen.domain.ai;

import java.util.Objects;

/**
 * Refusal or availability failure from the separable Ask AI layer.
 */
public final class AiException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    public enum Kind {
        UNAVAILABLE,
        FORBIDDEN,
        NOT_FOUND,
        INVALID,
        CAP_EXCEEDED
    }

    private final Kind kind;

    public AiException(Kind kind, String message) {
        super(Objects.requireNonNull(message, "message"));
        this.kind = Objects.requireNonNull(kind, "kind");
    }

    public AiException(Kind kind, String message, Throwable cause) {
        super(Objects.requireNonNull(message, "message"), cause);
        this.kind = Objects.requireNonNull(kind, "kind");
    }

    public Kind kind() {
        return kind;
    }
}
