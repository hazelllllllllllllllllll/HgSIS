package org.hydrogen.domain.assessments;

/**
 * Thrown when an actor lacks the required assessment permission or student scope
 * to view, record, import, or launch interventions from longitudinal assessment data.
 */
public final class AssessmentAccessDeniedException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    public AssessmentAccessDeniedException(String message) {
        super(message);
    }

    public AssessmentAccessDeniedException(String message, Throwable cause) {
        super(message, cause);
    }
}
