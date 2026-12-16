package org.hydrogen.domain.registrar;

/**
 * Thrown when an actor lacks the required registrar permission or student/guardian scope
 * for student merge, PSPA photo import, or residency review operations.
 */
public final class RegistrarDataOpsAccessDeniedException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    public RegistrarDataOpsAccessDeniedException(String message) {
        super(message);
    }

    public RegistrarDataOpsAccessDeniedException(String message, Throwable cause) {
        super(message, cause);
    }
}
