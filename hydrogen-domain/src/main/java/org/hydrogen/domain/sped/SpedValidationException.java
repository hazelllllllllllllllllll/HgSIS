package org.hydrogen.domain.sped;

/** Thrown when Special Education form input or command parameters fail domain validation. */
public final class SpedValidationException extends RuntimeException {
    public SpedValidationException(String message) {
        super(message);
    }
}
