package org.hydrogen.domain.calendar;

/** Thrown on duplicate names/codes, stale optimistic-lock row_version, or deletion of referenced records. */
public class CalendarConflictException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    public CalendarConflictException(String message) {
        super(message);
    }
}
