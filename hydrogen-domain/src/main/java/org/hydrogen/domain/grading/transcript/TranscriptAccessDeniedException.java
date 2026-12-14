package org.hydrogen.domain.grading.transcript;

/** Thrown when an actor lacks home-school scope or required transcript permissions. */
public final class TranscriptAccessDeniedException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    public TranscriptAccessDeniedException(String message) {
        super(message);
    }
}
