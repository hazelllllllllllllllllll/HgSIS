package org.hydrogen.domain.reports;

import java.util.Objects;

/**
 * Domain refusal or validation failure for unified block reports and count-only scheduled emails.
 */
public final class ReportException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    public enum Kind {
        FORBIDDEN,
        NOT_FOUND,
        INVALID,
        PII_REJECTED
    }

    private final Kind kind;

    public ReportException(Kind kind, String message) {
        super(Objects.requireNonNull(message, "message"));
        this.kind = Objects.requireNonNull(kind, "kind");
    }

    public ReportException(Kind kind, String message, Throwable cause) {
        super(Objects.requireNonNull(message, "message"), cause);
        this.kind = Objects.requireNonNull(kind, "kind");
    }

    public Kind kind() {
        return kind;
    }
}
