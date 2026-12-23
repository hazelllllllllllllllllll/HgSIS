package org.hydrogen.domain.conferences;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * Immutable DTOs, request models, and domain constants for Parent-Teacher Conference Self-Scheduling ({@code V086}).
 *
 * <p>Privacy boundary: {@link PortalSlotOption} strictly omits all other-family PII (never exposing another
 * family's student name, guardian name, notes, or virtual meeting link when a slot is marked {@code "taken"}).
 */
public final class ConferenceModels {

    public static final Set<String> EVENT_STATUSES = Set.of("draft", "open", "closed", "cancelled");
    public static final Set<String> SLOT_STATUSES = Set.of("open", "blocked", "cancelled");
    public static final Set<String> SLOT_MEETING_MODES = Set.of("in_person", "virtual", "hybrid");
    public static final Set<String> BOOKING_MEETING_MODES = Set.of("in_person", "virtual");
    public static final Set<String> INTERPRETER_STATUSES =
            Set.of("not_needed", "requested", "assigned", "confirmed");
    public static final Set<String> CHECKIN_STATUSES =
            Set.of("pending", "checked_in", "completed", "no_show");
    public static final Set<String> BOOKING_STATUSES = Set.of("confirmed", "cancelled");

    public static final String AVAILABILITY_AVAILABLE = "available";
    public static final String AVAILABILITY_BOOKED_BY_YOU = "booked_by_you";
    public static final String AVAILABILITY_TAKEN = "taken";
    public static final String AVAILABILITY_SIBLING_CONFLICT = "sibling_conflict";
    public static final String AVAILABILITY_BLOCKED = "blocked";

    private ConferenceModels() {}

    /** Evaluated per-school conference capabilities for an authenticated staff user. */
    public record ConferenceAccess(
            boolean canView,
            boolean canManage,
            boolean canManageInterpreters) {

        public static ConferenceAccess none() {
            return new ConferenceAccess(false, false, false);
        }

        public boolean hasAnyAccess() {
            return canView || canManage || canManageInterpreters;
        }
    }

    /** Conference event summary and rollup counts for a school. */
    public record ConferenceEvent(
            long id,
            long schoolId,
            String schoolName,
            long schoolYearId,
            Long termId,
            String title,
            String description,
            LocalDate startsOn,
            LocalDate endsOn,
            Instant bookingOpensAt,
            Instant bookingClosesAt,
            int defaultSlotMinutes,
            int minSiblingBufferMinutes,
            boolean allowVirtual,
            int reminderHoursBefore,
            String status,
            Long createdByUserId,
            Instant createdAt,
            Instant updatedAt,
            int totalSlots,
            int openSlots,
            int confirmedBookings,
            int interpreterRequests) {

        public boolean isOpenForBooking(Instant now) {
            Objects.requireNonNull(now, "now");
            if (!"open".equals(status)) {
                return false;
            }
            if (bookingOpensAt != null && now.isBefore(bookingOpensAt)) {
                return false;
            }
            return bookingClosesAt == null || !now.isAfter(bookingClosesAt);
        }
    }

    /** Payload for creating a new school conference event. */
    public record CreateEventRequest(
            long schoolId,
            long schoolYearId,
            Long termId,
            String title,
            String description,
            LocalDate startsOn,
            LocalDate endsOn,
            Instant bookingOpensAt,
            Instant bookingClosesAt,
            Integer defaultSlotMinutes,
            Integer minSiblingBufferMinutes,
            Boolean allowVirtual,
            Integer reminderHoursBefore,
            String initialStatus) {}

    /** Payload for updating mutable fields on an existing non-cancelled conference event. */
    public record UpdateEventRequest(
            String title,
            String description,
            LocalDate startsOn,
            LocalDate endsOn,
            Instant bookingOpensAt,
            Instant bookingClosesAt,
            Integer defaultSlotMinutes,
            Integer minSiblingBufferMinutes,
            Boolean allowVirtual,
            Integer reminderHoursBefore) {}

    /** Local wall-clock break interval (such as lunch or dinner) excluded during bulk slot generation. */
    public record BreakInterval(LocalTime startsAt, LocalTime endsAt) {
        public BreakInterval {
            Objects.requireNonNull(startsAt, "startsAt");
            Objects.requireNonNull(endsAt, "endsAt");
        }

        public static BreakInterval parse(String startHHmm, String endHHmm) {
            return new BreakInterval(LocalTime.parse(startHHmm.trim()), LocalTime.parse(endHHmm.trim()));
        }
    }

    /** Payload for bulk-generating recurring teacher conference slots across one or more days. */
    public record BulkSlotGenerateRequest(
            long eventId,
            long teacherUserId,
            LocalDate startDate,
            LocalDate endDate,
            LocalTime dayStartTime,
            LocalTime dayEndTime,
            Integer slotMinutes,
            List<BreakInterval> breaks,
            String locationLabel,
            String meetingMode,
            String virtualMeetingUrl,
            boolean skipWeekends) {

        public BulkSlotGenerateRequest {
            breaks = breaks == null ? List.of() : List.copyOf(breaks);
        }
    }

    /** Outcome of a bulk slot generation run. */
    public record BulkSlotGenerateResult(
            int createdCount,
            int skippedExistingCount,
            List<TeacherSlotView> createdSlots) {

        public BulkSlotGenerateResult {
            createdSlots = createdSlots == null ? List.of() : List.copyOf(createdSlots);
        }
    }

    /** Teacher option for staff slot builder selectors. */
    public record TeacherOption(long userId, String displayName, String email) {}

    /** Staff-side view of one teacher slot paired with its active confirmed booking (if any). */
    public record TeacherSlotView(
            long slotId,
            long eventId,
            long schoolId,
            long teacherUserId,
            String teacherName,
            LocalDate slotDate,
            Instant startsAt,
            Instant endsAt,
            String locationLabel,
            String meetingMode,
            String virtualMeetingUrl,
            String status,
            Long bookingId,
            Long studentId,
            String studentName,
            String studentGradeLevel,
            Long guardianId,
            String guardianName,
            String bookingMeetingMode,
            boolean interpreterNeeded,
            String interpreterLanguage,
            String interpreterStatus,
            String interpreterAssignedTo,
            String checkinStatus,
            Instant checkedInAt,
            String guardianNotes) {

        public boolean isBooked() {
            return bookingId != null;
        }

        public boolean isOpen() {
            return "open".equals(status) && bookingId == null;
        }

        public boolean isBlocked() {
            return "blocked".equals(status);
        }
    }

    /** Payload for booking a conference slot for a linked student. */
    public record BookSlotRequest(
            long slotId,
            long studentId,
            String meetingMode,
            Boolean interpreterNeededOverride,
            String interpreterLanguageOverride,
            String guardianNotes) {}

    /** Full view of a conference booking, used for confirmations, check-in, interpreter queue, and ICS export. */
    public record BookingView(
            long id,
            long eventId,
            String eventTitle,
            long schoolId,
            String schoolName,
            long slotId,
            long teacherUserId,
            String teacherName,
            LocalDate slotDate,
            Instant startsAt,
            Instant endsAt,
            String locationLabel,
            long studentId,
            String studentName,
            String studentGradeLevel,
            long guardianId,
            String guardianName,
            Long bookedByUserId,
            String meetingMode,
            String virtualMeetingUrl,
            boolean interpreterNeeded,
            String interpreterLanguage,
            String interpreterStatus,
            String interpreterAssignedTo,
            String checkinStatus,
            Instant checkedInAt,
            String guardianNotes,
            Long reminderBroadcastId,
            String status,
            Instant cancelledAt,
            Long cancelledByUserId,
            Instant createdAt,
            Instant updatedAt) {

        public boolean isConfirmed() {
            return "confirmed".equals(status);
        }
    }

    /** Time-ordered row in a school's EL interpreter assignment queue. */
    public record InterpreterQueueItem(
            long bookingId,
            long eventId,
            String eventTitle,
            long schoolId,
            long slotId,
            LocalDate slotDate,
            Instant startsAt,
            Instant endsAt,
            String locationLabel,
            long teacherUserId,
            String teacherName,
            long studentId,
            String studentName,
            long guardianId,
            String guardianName,
            String interpreterLanguage,
            String interpreterStatus,
            String interpreterAssignedTo,
            String meetingMode,
            String checkinStatus) {}

    // ---- Family Portal Privacy-Safe Models ----------------------------------------------------------------

    /** Authenticated guardian profile summary with default EL interpreter settings. */
    public record PortalGuardianProfile(
            long guardianId,
            long userId,
            String displayName,
            String preferredLanguage,
            boolean interpreterNeeded) {}

    /** Active scheduled teacher option for a guardian's linked child. */
    public record PortalTeacherOption(
            long teacherUserId,
            String teacherName,
            String courseTitles,
            String room) {}

    /** FERPA-eligible linked child and their active scheduled teachers. */
    public record PortalChildSchedule(
            long studentId,
            String studentName,
            String gradeLevel,
            long schoolId,
            String schoolName,
            String relationship,
            List<PortalTeacherOption> teachers) {

        public PortalChildSchedule {
            teachers = teachers == null ? List.of() : List.copyOf(teachers);
        }
    }

    /** Open conference event summary shown in the family portal. */
    public record PortalEventSummary(
            long eventId,
            long schoolId,
            String schoolName,
            String title,
            String description,
            LocalDate startsOn,
            LocalDate endsOn,
            Instant bookingOpensAt,
            Instant bookingClosesAt,
            int minSiblingBufferMinutes,
            boolean allowVirtual,
            int reminderHoursBefore,
            String status,
            boolean openForBooking) {}

    /**
     * Privacy-safe slot option shown in the family portal booking grid.
     *
     * <p>When another family holds this slot, {@code availabilityState} is {@code "taken"} and every
     * booking-identity field ({@code ownBookingId}, {@code ownBookingStudentId}, {@code siblingConflictStudentName})
     * is strictly {@code null} — zero cross-family PII is ever emitted.
     */
    public record PortalSlotOption(
            long slotId,
            long eventId,
            long teacherUserId,
            String teacherName,
            LocalDate slotDate,
            Instant startsAt,
            Instant endsAt,
            String locationLabel,
            String meetingMode,
            boolean virtualAvailable,
            String availabilityState,
            Long ownBookingId,
            Long ownBookingStudentId,
            String siblingConflictStudentName) {

        public boolean isAvailable() {
            return AVAILABILITY_AVAILABLE.equals(availabilityState);
        }

        public boolean isBookedByYou() {
            return AVAILABILITY_BOOKED_BY_YOU.equals(availabilityState);
        }

        public boolean isTaken() {
            return AVAILABILITY_TAKEN.equals(availabilityState);
        }

        public boolean isSiblingConflict() {
            return AVAILABILITY_SIBLING_CONFLICT.equals(availabilityState);
        }
    }

    /** Consolidated family portal view across all FERPA-allowed linked children. */
    public record PortalConferenceScheduleView(
            PortalGuardianProfile guardian,
            List<PortalChildSchedule> children,
            List<PortalEventSummary> events,
            List<BookingView> confirmedBookings,
            List<PortalSlotOption> slots) {

        public PortalConferenceScheduleView {
            children = children == null ? List.of() : List.copyOf(children);
            events = events == null ? List.of() : List.copyOf(events);
            confirmedBookings = confirmedBookings == null ? List.of() : List.copyOf(confirmedBookings);
            slots = slots == null ? List.of() : List.copyOf(slots);
        }
    }
}
