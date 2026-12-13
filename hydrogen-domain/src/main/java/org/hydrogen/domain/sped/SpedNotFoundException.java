package org.hydrogen.domain.sped;

/** Thrown when a requested Special Education support plan, student, accommodation, or grant does not exist. */
public final class SpedNotFoundException extends RuntimeException {
    public SpedNotFoundException(String message) {
        super(message);
    }
}
