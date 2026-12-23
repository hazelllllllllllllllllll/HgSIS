package org.hydrogen.domain.lockers;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * Domain value models and requests for Lockers and Parking Permits ({@code V087}).
 */
public final class LockerParkingModels {

    private LockerParkingModels() {}

    // ---- Access Models -------------------------------------------------------------------------------------

    /** School-scoped permission summary for a single school. */
    public record SchoolAccess(
            boolean canViewLockers,
            boolean canManageLockers,
            boolean canViewParking,
            boolean canManageParking,
            boolean reachNoneOnly) {

        public static SchoolAccess none(boolean reachNoneOnly) {
            return new SchoolAccess(false, false, false, false, reachNoneOnly);
        }

        public boolean hasAnyAccess() {
            return canViewLockers || canManageLockers || canViewParking || canManageParking;
        }
    }

    /** District/school workspace summary across all schools assigned to an actor. */
    public record WorkspaceAccess(
            boolean canViewLockers,
            boolean canManageLockers,
            boolean canViewParking,
            boolean canManageParking,
            boolean reachNoneOnly,
            boolean districtWideLockers,
            boolean districtWideParking,
            Set<Long> lockerSchoolIds,
            Set<Long> parkingSchoolIds) {

        public WorkspaceAccess {
            lockerSchoolIds = lockerSchoolIds == null ? Set.of() : Set.copyOf(lockerSchoolIds);
            parkingSchoolIds = parkingSchoolIds == null ? Set.of() : Set.copyOf(parkingSchoolIds);
        }

        public static WorkspaceAccess none(boolean reachNoneOnly) {
            return new WorkspaceAccess(
                    false, false, false, false, reachNoneOnly, false, false, Set.of(), Set.of());
        }

        public boolean hasAnyLockerAccess() {
            return canViewLockers || canManageLockers;
        }

        public boolean hasAnyParkingAccess() {
            return canViewParking || canManageParking;
        }

        public boolean allowsLockerSchool(Long schoolId) {
            if (!hasAnyLockerAccess() || schoolId == null) {
                return false;
            }
            return districtWideLockers || lockerSchoolIds.contains(schoolId);
        }

        public boolean allowsParkingSchool(Long schoolId) {
            if (!hasAnyParkingAccess() || schoolId == null) {
                return false;
            }
            return districtWideParking || parkingSchoolIds.contains(schoolId);
        }
    }

    // ---- Locker Models -------------------------------------------------------------------------------------

    /** Historical combination rotation entry stored in {@code dbo.school_lockers.combination_history_json}. */
    public record CombinationHistoryEntry(
            int slot,
            String combo,
            Instant rotatedAt,
            Long actorUserId) {}

    /** Full administrative view of a school locker including its active assignment (if any). */
    public record LockerView(
            long id,
            long schoolId,
            String schoolName,
            String building,
            String hallway,
            String lockerNumber,
            String currentCombination,
            int combinationSlot,
            List<CombinationHistoryEntry> combinationHistory,
            boolean outOfService,
            String outOfServiceReason,
            String notes,
            Long activeAssignmentId,
            Long assignedStudentId,
            String assignedStudentName,
            String assignedStudentSisId,
            String assignedStudentGrade,
            Instant assignedAt) {

        public LockerView {
            combinationHistory = combinationHistory == null ? List.of() : List.copyOf(combinationHistory);
        }

        public boolean assigned() {
            return activeAssignmentId != null;
        }
    }

    /** Create or update payload for {@code dbo.school_lockers}. */
    public record SaveLockerRequest(
            long schoolId,
            String building,
            String hallway,
            String lockerNumber,
            String currentCombination,
            Integer combinationSlot,
            String notes) {}

    /** Locker assignment projection returned by individual, release, and mass-assignment workflows. */
    public record LockerAssignmentView(
            long id,
            long schoolId,
            long schoolYearId,
            long lockerId,
            String building,
            String hallway,
            String lockerNumber,
            String currentCombination,
            long studentId,
            String studentName,
            String studentSisId,
            String studentGradeLevel,
            String status,
            Instant assignedAt,
            Long assignedByUserId,
            Instant releasedAt,
            Long releasedByUserId) {}

    /** Homeroom section option ({@code dbo.sections.is_homeroom = 1}) for mass-assignment targeting. */
    public record HomeroomOption(
            long sectionId,
            String sectionNumber,
            String courseTitle,
            String room,
            int activeStudentCount) {}

    /** Filter specification for dry-run preview and atomic commit of mass locker assignment. */
    public record MassAssignFilter(
            long schoolId,
            Long schoolYearId,
            String gradeLevel,
            Long homeroomSectionId,
            String building,
            String hallway) {}

    /** Single proposed student-to-locker pairing produced by mass-assignment preview. */
    public record MassAssignPreviewRow(
            long studentId,
            String studentName,
            String sisId,
            String gradeLevel,
            long lockerId,
            String building,
            String hallway,
            String lockerNumber) {}

    /** Dry-run preview result for mass locker assignment. */
    public record MassAssignPreview(
            long schoolId,
            long schoolYearId,
            int eligibleUnassignedStudents,
            int availableLockers,
            int plannedAssignments,
            int unassignedOverflowCount,
            List<MassAssignPreviewRow> plannedPairs) {

        public MassAssignPreview {
            plannedPairs = plannedPairs == null ? List.of() : List.copyOf(plannedPairs);
        }
    }

    /** Result of committing an atomic mass locker assignment batch. */
    public record MassAssignResult(
            long schoolId,
            long schoolYearId,
            int assignedCount,
            int remainingUnassignedCount,
            List<LockerAssignmentView> assignments) {

        public MassAssignResult {
            assignments = assignments == null ? List.of() : List.copyOf(assignments);
        }
    }

    /** Optional target combination/slot for rotating an individual locker. */
    public record RotateCombinationRequest(
            String nextCombination,
            Integer nextSlot) {}

    /** Filter for batch combination rotation across a school, building, or hallway. */
    public record BatchRotateRequest(
            long schoolId,
            String building,
            String hallway) {}

    /** Result of batch combination rotation. */
    public record BatchRotateResult(
            long schoolId,
            String building,
            String hallway,
            int rotatedCount,
            List<LockerView> rotatedLockers) {

        public BatchRotateResult {
            rotatedLockers = rotatedLockers == null ? List.of() : List.copyOf(rotatedLockers);
        }
    }

    /** Instant quick-lookup result matching by student name/SIS ID, locker number, or building/hallway. */
    public record LockerLookupHit(
            long lockerId,
            long schoolId,
            String schoolName,
            String building,
            String hallway,
            String lockerNumber,
            String currentCombination,
            int combinationSlot,
            boolean outOfService,
            String outOfServiceReason,
            Long activeAssignmentId,
            Long studentId,
            String studentName,
            String studentSisId,
            String studentGradeLevel) {}

    // ---- Parking Models ------------------------------------------------------------------------------------

    /** Parking lot capacity and fee configuration view. */
    public record ParkingLotView(
            long id,
            long schoolId,
            String schoolName,
            String lotCode,
            String name,
            int capacity,
            int activePermitCount,
            int availableSpots,
            Long defaultFeeCatalogId,
            String defaultFeeCatalogTitle,
            BigDecimal defaultFeeAmount,
            boolean active) {}

    /** Create or update payload for {@code dbo.parking_lots}. */
    public record SaveParkingLotRequest(
            long schoolId,
            String lotCode,
            String name,
            int capacity,
            Long defaultFeeCatalogId,
            boolean active) {}

    /** Active {@code fee_category = 'parking'} catalog item option for lot and permit forms. */
    public record ParkingFeeCatalogOption(
            long id,
            Long schoolId,
            String itemCode,
            String title,
            BigDecimal defaultAmount) {}

    /** Administrative view of a student parking permit. */
    public record ParkingPermitView(
            long id,
            long schoolId,
            String schoolName,
            long schoolYearId,
            long lotId,
            String lotCode,
            String lotName,
            long studentId,
            String studentName,
            String studentSisId,
            String studentGradeLevel,
            String permitNumber,
            String licensePlate,
            String vehicleMake,
            String vehicleModel,
            String vehicleColor,
            Integer vehicleYear,
            Long feeObligationId,
            String feeSyncStatus,
            String status,
            Instant issuedAt,
            Long issuedByUserId,
            Instant revokedAt,
            Long revokedByUserId,
            String revokedReason) {

        public String vehicleSummary() {
            return formatVehicleSummary(vehicleYear, vehicleColor, vehicleMake, vehicleModel);
        }
    }

    /** Request to issue a capacity-controlled student parking permit with optional parking fee charge. */
    public record IssueParkingPermitRequest(
            long schoolId,
            Long schoolYearId,
            long lotId,
            long studentId,
            String permitNumber,
            String licensePlate,
            String vehicleMake,
            String vehicleModel,
            String vehicleColor,
            Integer vehicleYear,
            boolean assessFee,
            Long feeCatalogId,
            BigDecimal feeAmountOverride) {}

    /** Request to revoke an active parking permit with optional void reversal of an unpaid fee obligation. */
    public record RevokeParkingPermitRequest(
            String reason,
            boolean voidUnpaidFee) {}

    // ---- Student Profile & Portal Read-Only Summary Models -------------------------------------------------

    /**
     * Read-only current school-year locker summary for Student Profile and Family/Student Portal.
     * Deliberately excludes staff {@code notes}, {@code out_of_service_reason}, and {@code combination_history_json}.
     */
    public record StudentLockerSummary(
            long assignmentId,
            long lockerId,
            long schoolId,
            String schoolName,
            long schoolYearId,
            String building,
            String hallway,
            String lockerNumber,
            String currentCombination,
            Instant assignedAt) {}

    /**
     * Read-only active current school-year parking permit summary for Student Profile and Family/Student Portal.
     */
    public record StudentParkingPermitSummary(
            long permitId,
            long schoolId,
            String schoolName,
            long schoolYearId,
            long lotId,
            String lotCode,
            String lotName,
            String permitNumber,
            String licensePlate,
            String vehicleMake,
            String vehicleModel,
            String vehicleColor,
            Integer vehicleYear,
            String vehicleSummary,
            String status,
            String feeSyncStatus,
            Instant issuedAt) {}

    /** Read-only Student Profile card payload gated by {@code StudentScopeService} and school RBAC. */
    public record StudentProfileLockerParkingSummary(
            long studentId,
            boolean allowed,
            boolean canViewLocker,
            boolean canViewParking,
            StudentLockerSummary locker,
            StudentParkingPermitSummary parkingPermit) {

        public boolean hasContent() {
            return allowed && (locker != null || parkingPermit != null);
        }
    }

    /** Read-only Family/Student Portal card payload (optionally FERPA Age-18 gated). */
    public record PortalLockerParkingSummary(
            long studentId,
            boolean allowed,
            String accessStatus,
            StudentLockerSummary locker,
            StudentParkingPermitSummary parkingPermit) {

        public boolean hasContent() {
            return allowed && (locker != null || parkingPermit != null);
        }
    }

    // ---- Shared Utility Helpers ----------------------------------------------------------------------------

    public static Instant toUtcInstant(Timestamp ts) {
        return ts == null ? null : ts.toLocalDateTime().toInstant(ZoneOffset.UTC);
    }

    public static Timestamp toUtcTimestamp(Instant instant) {
        return instant == null ? null : Timestamp.valueOf(LocalDateTime.ofInstant(instant, ZoneOffset.UTC));
    }

    public static String formatStudentName(String firstName, String lastName, String preferredFirstName) {
        String first = (preferredFirstName != null && !preferredFirstName.isBlank())
                ? preferredFirstName.trim()
                : (firstName == null ? "" : firstName.trim());
        String last = lastName == null ? "" : lastName.trim();
        if (first.isEmpty()) {
            return last;
        }
        if (last.isEmpty()) {
            return first;
        }
        return first + " " + last;
    }

    public static String formatVehicleSummary(
            Integer year, String color, String make, String model) {
        List<String> parts = new ArrayList<>(4);
        if (year != null) {
            parts.add(String.valueOf(year));
        }
        if (color != null && !color.isBlank()) {
            parts.add(color.trim());
        }
        if (make != null && !make.isBlank()) {
            parts.add(make.trim());
        }
        if (model != null && !model.isBlank()) {
            parts.add(model.trim());
        }
        return String.join(" ", parts);
    }

    static String escapeLike(String raw) {
        Objects.requireNonNull(raw, "raw");
        return raw
                .replace("!", "!!")
                .replace("%", "!%")
                .replace("_", "!_")
                .replace("[", "![");
    }
}
