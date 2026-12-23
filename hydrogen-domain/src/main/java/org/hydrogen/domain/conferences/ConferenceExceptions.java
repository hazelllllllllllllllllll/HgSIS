package org.hydrogen.domain.conferences;

import java.time.Instant;
import java.util.Objects;

/**
 * Typed domain exceptions for Parent-Teacher Conference Self-Scheduling ({@code V086}).
 */
public final class ConferenceExceptions {

    private ConferenceExceptions() {}

    /** Base runtime exception for conference domain operations. */
    public static class ConferenceException extends RuntimeException {
        private static final long serialVersionUID = 1L;

        public ConferenceException(String message) {
            super(message);
        }

        public ConferenceException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    /** Thrown when the conferences module is disabled or the actor lacks required school/portal access. */
    public static final class ConferenceAccessDeniedException extends ConferenceException {
        private static final long serialVersionUID = 1L;

        public ConferenceAccessDeniedException(String message) {
            super(message);
        }
    }

    /** Thrown when a referenced conference event, teacher slot, or booking does not exist. */
    public static final class ConferenceNotFoundException extends ConferenceException {
        private static final long serialVersionUID = 1L;

        public ConferenceNotFoundException(String message) {
            super(message);
        }
    }

    /** Thrown when caller-supplied input fails domain validation (dates, break intervals, https:// URL, etc.). */
    public static final class ConferenceValidationException extends ConferenceException {
        private static final long serialVersionUID = 1L;

        public ConferenceValidationException(String message) {
            super(message);
        }
    }

    /** Categorizes transactional and business-rule conflicts during slot management or booking. */
    public enum ConflictKind {
        SLOT_ALREADY_BOOKED,
        SLOT_UNAVAILABLE,
        SIBLING_TIME_OVERLAP,
        EVENT_NOT_OPEN,
        BOOKING_WINDOW_CLOSED,
        TEACHER_NOT_ASSIGNED_TO_STUDENT,
        INVALID_STATE_TRANSITION,
        LOCK_CONTENTION
    }

    /**
     * Thrown when a booking or state change conflicts with live schedule state, concurrent contention,
     * or sibling time-overlap rules.
     */
    public static final class ConferenceConflictException extends ConferenceException {
        private static final long serialVersionUID = 1L;

        private final ConflictKind kind;
        private final Long conflictingBookingId;
        private final Instant conflictingStartsAt;
        private final Instant conflictingEndsAt;

        public ConferenceConflictException(ConflictKind kind, String message) {
            this(kind, message, null, null, null, null);
        }

        public ConferenceConflictException(ConflictKind kind, String message, Throwable cause) {
            this(kind, message, null, null, null, cause);
        }

        public ConferenceConflictException(
                ConflictKind kind,
                String message,
                Long conflictingBookingId,
                Instant conflictingStartsAt,
                Instant conflictingEndsAt) {
            this(kind, message, conflictingBookingId, conflictingStartsAt, conflictingEndsAt, null);
        }

        public ConferenceConflictException(
                ConflictKind kind,
                String message,
                Long conflictingBookingId,
                Instant conflictingStartsAt,
                Instant conflictingEndsAt,
                Throwable cause) {
            super(message, cause);
            this.kind = Objects.requireNonNull(kind, "kind");
            this.conflictingBookingId = conflictingBookingId;
            this.conflictingStartsAt = conflictingStartsAt;
            this.conflictingEndsAt = conflictingEndsAt;
        }

        public ConflictKind kind() {
            return kind;
        }

        public Long conflictingBookingId() {
            return conflictingBookingId;
        }

        public Instant conflictingStartsAt() {
            return conflictingStartsAt;
        }

        public Instant conflictingEndsAt() {
            return conflictingEndsAt;
        }
    }
}
