package org.hydrogen.domain.calendar;

/** Thrown when user input violates domain or statutory validation rules (date bounds, band contiguity, etc.). */
public class CalendarValidationException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    public CalendarValidationException(String message) {
        super(message);
    }
}
