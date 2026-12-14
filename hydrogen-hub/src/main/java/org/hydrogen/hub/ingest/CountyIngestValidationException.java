package org.hydrogen.hub.ingest;

import java.util.Objects;

/**
 * Thrown when an authenticated snapshot payload violates schema, PII firewall, or small-cell
 * suppression invariants. Mapped to HTTP {@code 400 Bad Request}.
 */
public final class CountyIngestValidationException extends RuntimeException {

    private final String code;

    public CountyIngestValidationException(String code, String message) {
        super(Objects.requireNonNull(message, "message"));
        this.code = Objects.requireNonNull(code, "code");
    }

    public CountyIngestValidationException(String code, String message, Throwable cause) {
        super(Objects.requireNonNull(message, "message"), cause);
        this.code = Objects.requireNonNull(code, "code");
    }

    public String code() {
        return code;
    }
}
