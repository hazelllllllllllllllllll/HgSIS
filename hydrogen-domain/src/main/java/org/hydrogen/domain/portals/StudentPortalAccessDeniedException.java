package org.hydrogen.domain.portals;

/**
 * Thrown when a signed-in user attempts to view or manage student portal accounts outside their
 * active role permissions or school scope.
 */
public final class StudentPortalAccessDeniedException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    public StudentPortalAccessDeniedException(String message) {
        super(message);
    }
}
