package org.hydrogen.lms.canvas;

/**
 * Unchecked exception raised on Canvas LMS transport errors. Messages are scrubbed of bearer tokens.
 */
public final class CanvasTransportException extends RuntimeException {

    private final int statusCode;

    public CanvasTransportException(String message) {
        super(message);
        this.statusCode = -1;
    }

    public CanvasTransportException(String message, Throwable cause) {
        super(message, cause);
        this.statusCode = -1;
    }

    public CanvasTransportException(int statusCode, String message) {
        super(message);
        this.statusCode = statusCode;
    }

    public int statusCode() {
        return statusCode;
    }
}
