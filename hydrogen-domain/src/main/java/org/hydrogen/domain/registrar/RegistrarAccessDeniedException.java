package org.hydrogen.domain.registrar;

/**
 * Thrown when a signed-in user lacks permission or student/school scope for a registrar lifecycle
 * operation (year-end rollover, statutory records transfer, holistic withdrawal, or CA-60 export).
 */
public final class RegistrarAccessDeniedException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    public RegistrarAccessDeniedException(String message) {
        super(message);
    }
}
