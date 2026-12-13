package org.hydrogen.migrate;

/**
 * A CSV file could not be read structurally (unterminated quote, wrong field count, duplicate header, size cap).
 *
 * <p>The message names only the source, the 1-based line number and the problem. It never contains cell values,
 * because legacy exports carry student names, birth dates and identifiers.
 */
public final class CsvFormatException extends RuntimeException {

    private final String source;
    private final long lineNumber;

    public CsvFormatException(String source, long lineNumber, String problem) {
        super(source + " line " + lineNumber + ": " + problem, null, false, false);
        this.source = source;
        this.lineNumber = lineNumber;
    }

    public String source() {
        return source;
    }

    public long lineNumber() {
        return lineNumber;
    }
}
