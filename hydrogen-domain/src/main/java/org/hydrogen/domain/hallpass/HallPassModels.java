package org.hydrogen.domain.hallpass;

import java.time.Instant;
import java.time.LocalDate;
import java.util.Set;

/**
 * Immutable DTOs and enums for Digital Hall Pass and Tier-3-isolated Clinic E-Pass Handoff ({@code V085}).
 *
 * <p>Privacy boundary: {@link ActivePassView} and {@link PendingClinicArrivalRow} carry ONLY neutral hall
 * movement states and zero clinical fields (never chief complaint, vitals, assessment, action taken, MAR,
 * or Tier-3 clinical notes).
 */
public final class HallPassModels {

    /** Neutral rejection copy used when a silent encounter guard blocks concurrent hall movement. */
    public static final String NEUTRAL_UNAVAILABLE_MESSAGE =
            "Pass unavailable right now — please wait and try again";

    public static final Set<String> CATEGORIES =
            Set.of("restroom", "clinic", "counseling", "library", "main_desk", "water", "other");

    public static final Set<String> INITIATED_BY_ROLES = Set.of("student", "teacher", "staff");

    public static final Set<String> FREEZE_KINDS = Set.of("lockdown", "hold", "shelter", "testing");

    private HallPassModels() {}

    public enum PassOutcome {
        ISSUED,
        CAP_REACHED,
        CAMPUS_FROZEN,
        ALREADY_OUT,
        TEMPORARILY_UNAVAILABLE,
        DESTINATION_DISABLED,
        SELF_REQUEST_NOT_ALLOWED
    }

    /**
     * Result of attempting to issue a hall pass.
     *
     * <p>For {@link PassOutcome#TEMPORARILY_UNAVAILABLE}, {@code message} is strictly
     * {@link #NEUTRAL_UNAVAILABLE_MESSAGE} and {@code pass} is {@code null}, never disclosing whether an
     * encounter guard exists or identifying any other student or destination.
     */
    public record IssuePassResult(PassOutcome outcome, String message, ActivePassView pass) {

        public boolean issued() {
            return outcome == PassOutcome.ISSUED;
        }
    }

    /**
     * Neutral view of a student hall pass shown in teacher, monitor, kiosk, and student portal surfaces.
     * Contains ZERO clinical fields.
     */
    public record ActivePassView(
            long id,
            long schoolId,
            long studentId,
            String studentName,
            String studentSisId,
            Long originSectionId,
            String originRoom,
            long destinationId,
            String destinationName,
            String destinationCategory,
            boolean isClinicHandoff,
            String initiatedByRole,
            String status,
            Instant issuedAt,
            Instant expectedReturnAt,
            Instant returnedAt,
            long remainingSeconds,
            String clinicArrivalStatus) {

        public boolean isOverdue() {
            return "overdue".equals(status) || (returnedAt == null && remainingSeconds < 0);
        }

        /** Neutral Health Room movement copy safe for teacher, kiosk, and student portal views. */
        public String neutralClinicStatusLabel() {
            if (clinicArrivalStatus == null) {
                return "";
            }
            return switch (clinicArrivalStatus) {
                case "pending_clinic" -> "En route to Health Room";
                case "arrived_clinic" -> "Checked in at Health Room";
                case "returned_from_clinic" -> "Returned";
                default -> "";
            };
        }
    }

    /** Destination configuration paired with its live active pass count. */
    public record DestinationOccupancyRow(
            long id,
            long schoolId,
            String code,
            String name,
            String category,
            int maxConcurrentOccupancy,
            int activeCount,
            int maxDurationMinutes,
            boolean allowStudentSelfRequest,
            boolean isClinicHandoff,
            boolean active,
            int sortOrder) {

        public boolean atCapacity() {
            return activeCount >= maxConcurrentOccupancy;
        }
    }

    /** Confidential encounter-guard rule visible only to holders of {@code hallpass.encounter_guards}. */
    public record EncounterGuardRow(
            long id,
            long schoolId,
            long studentAId,
            String studentAName,
            long studentBId,
            String studentBName,
            String reasonCode,
            String adminNotes,
            boolean active,
            LocalDate startsOn,
            LocalDate endsOn) {}

    /** Current building-wide hall pass freeze status for a school. */
    public record CampusFreezeState(
            boolean active,
            long schoolId,
            String freezeKind,
            String reason,
            Instant activatedAt,
            Long activatedByUserId) {

        public static CampusFreezeState inactive(long schoolId) {
            return new CampusFreezeState(false, schoolId, null, null, null, null);
        }
    }

    /**
     * Clinic E-Pass queue row restricted to {@link ClinicEPassHandoffService} ({@code health.clinic_log}).
     * Bridges classroom E-Passes to {@code dbo.health_clinic_visits} without leaking clinical details back.
     */
    public record PendingClinicArrivalRow(
            long passId,
            long schoolId,
            long studentId,
            String studentName,
            String studentSisId,
            String originRoom,
            String destinationName,
            Instant issuedAt,
            Instant expectedReturnAt,
            String clinicArrivalStatus,
            Long clinicVisitId) {}

    /** Evaluated per-school Hall Pass capabilities for an authenticated staff user. */
    public record HallPassAccess(
            boolean canIssue,
            boolean canMonitor,
            boolean canManageDestinations,
            boolean canManageEncounterGuards,
            boolean canFreezeCampus) {

        public static HallPassAccess none() {
            return new HallPassAccess(false, false, false, false, false);
        }

        public boolean hasAnyAccess() {
            return canIssue || canMonitor || canManageDestinations || canManageEncounterGuards || canFreezeCampus;
        }
    }
}
