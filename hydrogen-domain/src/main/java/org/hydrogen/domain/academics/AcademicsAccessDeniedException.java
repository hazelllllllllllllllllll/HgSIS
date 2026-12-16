package org.hydrogen.domain.academics;

/**
 * Thrown when a signed-in user lacks permission or school/student scope for an academics operation
 * (honor roll, class rank, Michigan Merit Curriculum graduation audit, CTE/dual enrollment/virtual
 * program tracking, or online course request configuration).
 */
public final class AcademicsAccessDeniedException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    public AcademicsAccessDeniedException(String message) {
        super(message);
    }
}
