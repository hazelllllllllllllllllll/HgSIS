package org.hydrogen.domain.health;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;

/**
 * Immutable value objects for School Health &amp; Clinic Phase 2 ({@code V017}): Daily Clinic Log, attendance
 * dismissal bridge, medication orders, inventory and the append-only MAR.
 *
 * <p>Everything here is Tier 2B (clinic operations) except {@link ClinicPresence}, which is deliberately neutral
 * Tier 1 data: a student id and a check-in time, never a complaint or a vital sign.
 */
public final class HealthPhase2Models {

    private static final DateTimeFormatter HH_MM = DateTimeFormatter.ofPattern("HH:mm");
    private static final DateTimeFormatter DATE_HH_MM = DateTimeFormatter.ofPattern("MMM d HH:mm");

    private HealthPhase2Models() {}

    private static String hhmm(LocalDateTime t) {
        return t == null ? "—" : HH_MM.format(t);
    }

    private static String dateHhmm(LocalDateTime t) {
        return t == null ? "—" : DATE_HH_MM.format(t);
    }

    // ---- Daily Clinic Log ----------------------------------------------------------------------------------

    public record ClinicVisitRow(
            long visitId,
            long studentId,
            String studentSisId,
            String studentFirstName,
            String studentLastName,
            String gradeLevel,
            long schoolId,
            String schoolName,
            LocalDate visitDate,
            LocalDateTime checkedInAt,
            LocalDateTime checkedOutAt,
            String status,
            String chiefComplaintCode,
            String assessmentSummary,
            String actionTaken,
            BigDecimal temperatureF,
            Integer pulseBpm,
            Integer spo2Pct,
            String pickupPersonName,
            boolean pickupIdVerified,
            String attendanceHandoffStatus) {

        public String studentDisplayName() {
            return studentLastName + ", " + studentFirstName;
        }

        public String checkedInLabel() {
            return hhmm(checkedInAt);
        }

        public String checkedInDateLabel() {
            return dateHhmm(checkedInAt);
        }

        public String checkedOutLabel() {
            return hhmm(checkedOutAt);
        }

        public String complaintLabel() {
            return chiefComplaintCode == null ? "" : chiefComplaintCode.replace('_', ' ');
        }

        public String statusLabel() {
            return status == null ? "" : status.replace('_', ' ');
        }

        public String vitalsLabel() {
            StringBuilder sb = new StringBuilder();
            if (temperatureF != null) sb.append(temperatureF.stripTrailingZeros().toPlainString()).append(" F");
            if (pulseBpm != null) sb.append(sb.length() > 0 ? " · " : "").append(pulseBpm).append(" bpm");
            if (spo2Pct != null) sb.append(sb.length() > 0 ? " · " : "").append("SpO2 ").append(spo2Pct).append('%');
            return sb.length() == 0 ? "—" : sb.toString();
        }
    }

    public record ClinicKpis(int inClinicCount, int completedTodayCount, int sentHomeTodayCount, int pendingHandoffCount) {}

    public record ClinicDashboardView(
            LocalDate visitDate,
            String attendanceDismissalMode,
            ClinicKpis kpis,
            List<ClinicVisitRow> inClinic,
            List<ClinicVisitRow> completedToday,
            List<ClinicVisitRow> pendingHandoffs) {}

    public record CheckInRequest(
            long studentId,
            String chiefComplaintCode,
            String assessmentSummary,
            BigDecimal temperatureF,
            Integer pulseBpm,
            Integer spo2Pct) {}

    public record CheckOutRequest(
            long visitId,
            String status,
            String actionTaken,
            Long pickupGuardianId,
            String pickupPersonName,
            boolean pickupIdVerified) {}

    /** Outcome of a check-out: the handoff status actually written and how many attendance rows were posted. */
    public record CheckOutResult(long visitId, String status, String attendanceHandoffStatus, int attendanceRowsPosted) {}

    /** A live pickup candidate: a guardian on file or an emergency contact, flagged for no-contact / pickup rights. */
    public record PickupContact(
            String kind,
            long id,
            String firstName,
            String lastName,
            String relationship,
            String phone,
            int priority,
            boolean noContact,
            boolean pickupAllowed) {

        public String displayName() {
            return (firstName == null ? "" : firstName) + " " + (lastName == null ? "" : lastName);
        }

        public boolean isGuardian() {
            return "guardian".equals(kind);
        }
    }

    /** Neutral Tier-1 presence: who is in the clinic right now. No complaint, no vitals. */
    public record ClinicPresence(long studentId, LocalDateTime checkedInAt) {}

    // ---- Medication orders, inventory & MAR --------------------------------------------------------------

    public record MedicationOrderRow(
            long orderId,
            long studentId,
            String studentSisId,
            String studentFirstName,
            String studentLastName,
            long schoolId,
            String schoolName,
            String medicationName,
            String dosageText,
            String route,
            String scheduleType,
            String prnIndication,
            boolean controlled,
            String status,
            LocalDate startsOn,
            LocalDate expiresOn,
            String prescriberName) {

        public String studentDisplayName() {
            return studentLastName + ", " + studentFirstName;
        }

        public boolean pendingCosign() {
            return "pending_rn_cosign".equals(status);
        }
    }

    public record InventoryLotRow(
            long inventoryId,
            long schoolId,
            String schoolName,
            Long studentId,
            Long medicationOrderId,
            String medicationName,
            boolean controlled,
            String lotNumber,
            LocalDate expiresOn,
            String storageLocation,
            String unitLabel,
            BigDecimal quantityOnHand,
            BigDecimal lowStockThreshold,
            boolean lowStock,
            boolean expiringSoon) {

        public String quantityLabel() {
            return quantityOnHand.stripTrailingZeros().toPlainString() + " " + unitLabel;
        }
    }

    public record MarRow(
            long marId,
            long studentId,
            String studentSisId,
            String studentFirstName,
            String studentLastName,
            String medicationName,
            boolean controlled,
            LocalDateTime administeredAt,
            String outcome,
            BigDecimal doseQuantity,
            String notes,
            String administeredByName,
            Long witnessUserId,
            Long amendmentOfId,
            boolean amended) {

        public String studentDisplayName() {
            return studentLastName + ", " + studentFirstName;
        }

        public String administeredLabel() {
            return dateHhmm(administeredAt);
        }

        public boolean isAmendment() {
            return amendmentOfId != null;
        }
    }

    public record MedicationsKpis(
            int activeOrderCount, int pendingCosignCount, int lowStockCount, int expiringLotCount, int marTodayCount) {}

    public record MedicationsDashboardView(
            MedicationsKpis kpis,
            boolean requireRnCosign,
            boolean controlledWitnessRequired,
            boolean canManageOrders,
            boolean canCosign,
            boolean canAdminister,
            List<MedicationOrderRow> activeOrders,
            List<MedicationOrderRow> pendingCosignOrders,
            List<InventoryLotRow> inventory,
            List<InventoryLotRow> inventoryAlerts,
            List<MarRow> recentMar) {}

    public record CreateMedOrderRequest(
            long studentId,
            String medicationName,
            String dosageText,
            String route,
            String scheduleType,
            String scheduleTimes,
            String prnIndication,
            boolean controlled,
            boolean selfCarryAuthorized,
            boolean emergencyOverrideAllowed,
            String prescriberName,
            LocalDate parentConsentOn,
            LocalDate startsOn,
            LocalDate expiresOn,
            boolean otcStandingOrder,
            boolean physicianEcpOnFile) {

        public CreateMedOrderRequest(
                long studentId,
                String medicationName,
                String dosageText,
                String route,
                String scheduleType,
                String scheduleTimes,
                String prnIndication,
                boolean controlled,
                boolean selfCarryAuthorized,
                boolean emergencyOverrideAllowed,
                String prescriberName,
                LocalDate parentConsentOn,
                LocalDate startsOn,
                LocalDate expiresOn) {
            this(studentId, medicationName, dosageText, route, scheduleType, scheduleTimes, prnIndication,
                    controlled, selfCarryAuthorized, emergencyOverrideAllowed, prescriberName, parentConsentOn,
                    startsOn, expiresOn, false, false);
        }
    }

    public record ReceiveInventoryRequest(
            long schoolId,
            Long existingInventoryId,
            Long studentId,
            Long medicationOrderId,
            String medicationName,
            boolean controlled,
            String lotNumber,
            LocalDate expiresOn,
            String storageLocation,
            String unitLabel,
            BigDecimal quantity,
            BigDecimal lowStockThreshold) {}

    public record RecordMarRequest(
            long medicationOrderId,
            Long inventoryId,
            Long clinicVisitId,
            LocalDateTime scheduledFor,
            String outcome,
            BigDecimal doseQuantity,
            String notes,
            Long witnessUserId,
            boolean emergencyOverride) {

        public RecordMarRequest(
                long medicationOrderId,
                Long inventoryId,
                Long clinicVisitId,
                LocalDateTime scheduledFor,
                String outcome,
                BigDecimal doseQuantity,
                String notes,
                Long witnessUserId) {
            this(medicationOrderId, inventoryId, clinicVisitId, scheduledFor, outcome, doseQuantity, notes,
                    witnessUserId, false);
        }
    }

    // ---- MCL 380.1179a Emergency Stock Epinephrine & MCL 15.671 Opioid Antagonist (Naloxone) --------------

    public record RecordStockInventoryRequest(
            long schoolId,
            String agentKind,
            String lotNumber,
            LocalDate expiresOn,
            String locationLabel,
            int quantityOnHand,
            String status) {}

    public record RecordTrainedStaffRequest(
            long schoolId,
            long staffUserId,
            String trainingKind,
            LocalDate certifiedOn,
            LocalDate expiresOn,
            String instructorOrOrg,
            String status) {}

    public record RecordEmergencyStockAdminRequest(
            long schoolId,
            Long studentId,
            Long stockInventoryId,
            String agentKind,
            LocalDateTime administeredAt,
            boolean knownPriorAllergy,
            boolean usedSchoolStock,
            int doseCount,
            LocalDateTime emsCalledAt,
            LocalDateTime parentNotifiedAt,
            String outcomeNotes) {}

    public record StockEpiReadinessResult(
            long schoolId,
            int unexpiredEpiDoses,
            int activeEpiTrainedStaff,
            int unexpiredNaloxoneDoses,
            int activeNaloxoneTrainedStaff,
            boolean epiDosesCompliant,
            boolean epiStaffCompliant,
            boolean fullyCompliant) {}
}
