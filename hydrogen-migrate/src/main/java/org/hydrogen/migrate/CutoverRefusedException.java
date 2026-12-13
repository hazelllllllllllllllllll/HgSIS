package org.hydrogen.migrate;

/**
 * The cutover cannot proceed: a mapped column is missing, or preflight found errors. The message carries counts,
 * file names and column names only, never student data.
 */
public final class CutoverRefusedException extends RuntimeException {

    public CutoverRefusedException(String message) {
        super(message, null, false, false);
    }
}
