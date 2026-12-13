package org.hydrogen.domain.grading.transcript;

/**
 * A transcript or report card could not be turned into a PDF. Carries a message safe to show a user;
 * the underlying renderer failure is the cause and is for logs only.
 */
public final class TranscriptRenderException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    public TranscriptRenderException(String message, Throwable cause) {
        super(message, cause);
    }
}
