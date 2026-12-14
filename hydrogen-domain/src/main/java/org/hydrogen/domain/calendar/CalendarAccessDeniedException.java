package org.hydrogen.domain.calendar;

/** Thrown when the signed-in user lacks permission or building scope for a calendar or academic setup action. */
public class CalendarAccessDeniedException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    public CalendarAccessDeniedException(String message) {
        super(message);
    }
}
