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

    /**
     * Findings of one code in one file beyond the {@link ReconciliationReport#MAX_FINDINGS_PER_CODE} that are kept;
     * only their number is reported.
     */
    public record Suppressed(Severity severity, String code, CutoverEntity entity, long count)
            implements Comparable<Suppressed> {
        public Suppressed {
            Objects.requireNonNull(severity, "severity");
            Objects.requireNonNull(code, "code");
            Objects.requireNonNull(entity, "entity");
        }

        @Override
        public int compareTo(Suppressed o) {
            int c = entity.compareTo(o.entity);
            if (c == 0) {
                c = severity.compareTo(o.severity);
            }
            return c == 0 ? code.compareTo(o.code) : c;
        }

        /** {@code ERROR INVALID_DECIMAL enrollment: and 599000 more not listed} */
        @Override
        public String toString() {
            return severity + " " + code + " " + entity.label() + ": and " + count + " more not listed";
        }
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
