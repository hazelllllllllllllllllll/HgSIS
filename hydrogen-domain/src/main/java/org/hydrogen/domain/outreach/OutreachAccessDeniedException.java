package org.hydrogen.domain.outreach;

/**
 * Thrown when an actor lacks outreach permissions or attempts to target/view a school outside their
 * authorized school scope.
 */
public final class OutreachAccessDeniedException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    public OutreachAccessDeniedException(String message) {
        super(message);
    }
}
