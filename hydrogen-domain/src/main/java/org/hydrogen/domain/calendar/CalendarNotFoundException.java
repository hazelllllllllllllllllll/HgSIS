package org.hydrogen.domain.calendar;

/** Thrown when a requested school year, term, calendar day, grading period, scale, or attendance code does not exist. */
public class CalendarNotFoundException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    public CalendarNotFoundException(String message) {
        super(message);
    }
}
