package org.hydrogen.domain.staff;

/**
 * Thrown when a signed-in user lacks permission or school scope for a staff directory, Michigan REP,
 * or guardian portal invitation operation.
 */
public final class StaffAccessDeniedException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    public StaffAccessDeniedException(String message) {
        super(message);
    }
}
