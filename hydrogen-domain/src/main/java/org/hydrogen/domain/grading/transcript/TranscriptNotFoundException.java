package org.hydrogen.domain.grading.transcript;

/** Thrown when a referenced student, grading period, term mark, or transcript entry does not exist. */
public final class TranscriptNotFoundException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    public TranscriptNotFoundException(String message) {
        super(message);
    }
}
