package org.hydrogen.migrate;

import java.util.Objects;

/**
 * One preflight result. {@code message} names the entity, the 1-based source line, the canonical field and the
 * rule, and refers to other rows by line number only. It never contains names, birth dates or identifiers.
 */
public record Finding(Severity severity, String code, CutoverEntity entity, long lineNumber, String message)
        implements Comparable<Finding> {

    public enum Severity {
        /** Blocks the cutover; the row is rejected. */
        ERROR,
        /** Needs a human look; does not block. */
        WARNING
    }

    public Finding {
        Objects.requireNonNull(severity, "severity");
        Objects.requireNonNull(code, "code");
        Objects.requireNonNull(entity, "entity");
        Objects.requireNonNull(message, "message");
    }

    @Override
    public int compareTo(Finding o) {
        int c = entity.compareTo(o.entity);
        if (c == 0) {
            c = Long.compare(lineNumber, o.lineNumber);
        }
        if (c == 0) {
            c = severity.compareTo(o.severity);
        }
        if (c == 0) {
            c = code.compareTo(o.code);
        }
        return c == 0 ? message.compareTo(o.message) : c;
    }

    /** {@code ERROR DUPLICATE_SIS_ID student line 4: ...} */
    @Override
    public String toString() {
        return severity + " " + code + " " + entity.label() + " line " + lineNumber + ": " + message;
    }
}
