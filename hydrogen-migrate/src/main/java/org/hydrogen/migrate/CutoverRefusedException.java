package org.hydrogen.migrate;

import java.util.Objects;

/**
 * The cutover cannot proceed: a mapped column is missing, preflight found errors, or a roster export is not
 * internally consistent. The message carries counts, file names, line numbers and column names only, never
 * student data. {@link #code()} is a stable machine-readable reason.
 */
public final class CutoverRefusedException extends RuntimeException {

    /** Default code when the caller gives none. */
    public static final String REFUSED = "CUTOVER_REFUSED";

    private final String code;

    public CutoverRefusedException(String message) {
        this(REFUSED, message);
    }

    public CutoverRefusedException(String code, String message) {
        super(message, null, false, false);
        this.code = Objects.requireNonNull(code, "code");
    }

    /** Stable reason, e.g. {@code MISSING_COLUMN}, {@code ROSTER_INTEGRITY}, {@code CUTOVER_REFUSED}. */
    public String code() {
        return code;
    }
}
