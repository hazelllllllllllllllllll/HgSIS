package org.hydrogen.domain.grading.transcript;

/** Thrown when a transcript posting, unlock, or amendment request fails domain validation. */
public final class TranscriptValidationException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    public TranscriptValidationException(String message) {
        super(message);
    }
}
