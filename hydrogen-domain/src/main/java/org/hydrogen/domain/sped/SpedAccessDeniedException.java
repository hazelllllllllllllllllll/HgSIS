package org.hydrogen.domain.sped;

/** Thrown when an actor lacks the IDEA/FERPA tier or permission required for a Special Education operation. */
public final class SpedAccessDeniedException extends RuntimeException {
    public SpedAccessDeniedException(String message) {
        super(message);
    }
}
