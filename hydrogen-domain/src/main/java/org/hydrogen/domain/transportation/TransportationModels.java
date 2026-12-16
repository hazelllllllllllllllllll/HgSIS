package org.hydrogen.domain.transportation;

import java.math.BigDecimal;
import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import org.hydrogen.spi.transportation.TransportationCompliancePack.CountWeekEvaluation;
import org.hydrogen.spi.transportation.TransportationCompliancePack.Se4094ReconciliationResult;

/** Value objects and shared constants for Transportation &amp; Daily Dismissal ({@code V022}/{@code V023}). */
public final class TransportationModels {

    public static final int DAYS_MON = 1;
    public static final int DAYS_TUE = 2;
    public static final int DAYS_WED = 4;
    public static final int DAYS_THU = 8;
    public static final int DAYS_FRI = 16;
    public static final int DAYS_ALL = 31;

    private TransportationModels() {}

    public static int dayBitFor(DayOfWeek dow) {
        return switch (dow) {
            case MONDAY -> DAYS_MON;
            case TUESDAY -> DAYS_TUE;
            case WEDNESDAY -> DAYS_WED;
            case THURSDAY -> DAYS_THU;
            case FRIDAY -> DAYS_FRI;
            default -> 0;
        };
    }

    public static String formatDaysMask(int mask) {
        if (mask == DAYS_ALL) {
            return "Mon-Fri";
        }
        List<String> parts = new ArrayList<>(5);
        if ((mask & DAYS_MON) != 0) parts.add("M");
        if ((mask & DAYS_TUE) != 0) parts.add("Tu");
        if ((mask & DAYS_WED) != 0) parts.add("W");
        if ((mask & DAYS_THU) != 0) parts.add("Th");
        if ((mask & DAYS_FRI) != 0) parts.add("F");
        return parts.isEmpty() ? "-" : String.join(" ", parts);
    }

    /** Parses numeric masks ({@code "21"}) or day-letter patterns ({@code "MTWRF"}, {@code "MWF"}, {@code "TuTh"}). */
    public static int parseDaysMask(String raw) {
        if (raw == null || raw.isBlank()) {
            return DAYS_ALL;
        }
        String trimmed = raw.trim();
        try {
            int num = Integer.parseInt(trimmed);
            if (num >= 1 && num <= 31) {
                return num;
            }
        } catch (NumberFormatException ignored) {
            // Fall through to letter-based parsing.
        }
        String upper = trimmed.toUpperCase(Locale.ROOT).replaceAll("[\\s,\\-/]+", "");
        int mask = 0;
        if (upper.contains("MON") || upper.contains("M")) mask |= DAYS_MON;
        if (upper.contains("TUE") || upper.contains("TU")) mask |= DAYS_TUE;
        if (upper.contains("WED") || upper.contains("W")) mask |= DAYS_WED;
        if (upper.contains("THU") || upper.contains("TH") || upper.contains("R")) mask |= DAYS_THU;
        if (upper.contains("FRI") || upper.contains("F")) mask |= DAYS_FRI;
        // Handle single-letter T (Tuesday) when neither TU nor TH was explicitly written.
        if (mask == 0 || (upper.contains("T") && !upper.contains("TU") && !upper.contains("TH"))) {
            if (upper.contains("T") && !upper.contains("TH")) {
                mask |= DAYS_TUE;
            }
        }
        return mask >= 1 && mask <= 31 ? mask : DAYS_ALL;
    }

    public record StopSummary(
            long id,
            long routeId,
            String stopCode,
            int stopSequence,
            String description,
            String streetAddress,
            LocalTime scheduledTime,
            boolean curbToCurb,
            boolean active) {}

    public record RouteSummary(
            long id,
            long schoolYearId,
            Long schoolId,
            String schoolName,
            String routeCode,
            String routeName,
            String busNumber,
            String legType,
            String vehicleCategory,
            Integer capacity,
            Long driverUserId,
            String driverDisplayName,
            String contractorName,
            boolean active,
            int assignedRiderCount,
            List<StopSummary> stops) {

        public RouteSummary {
            stops = stops == null ? List.of() : List.copyOf(stops);
        }

        public boolean overCapacity() {
            return capacity != null && capacity > 0 && assignedRiderCount > capacity;
        }
    }

    public record CreateRouteRequest(
            Long schoolId,
            String routeCode,
            String routeName,
            String busNumber,
            String legType,
            String vehicleCategory,
            Integer capacity,
            Long driverUserId,
            String driverDisplayName,
            String contractorName) {}

    public record CreateStopRequest(
            long routeId,
            String stopCode,
            int stopSequence,
            String description,
            String streetAddress,
            LocalTime scheduledTime,
            boolean curbToCurb) {}

    public record StudentTransportProfile(
            long id,
            long studentId,
            long schoolYearId,
            String eligibilityStatus,
            String defaultAmMode,
            String defaultPmMode,
            String carlineTagCode,
            boolean handToHandRequired,
            List<String> accommodationFlags,
            boolean manualLock,
            String notes) {

        public StudentTransportProfile {
            accommodationFlags = accommodationFlags == null ? List.of() : List.copyOf(accommodationFlags);
        }
    }

    public record UpsertProfileRequest(
            long studentId,
            String eligibilityStatus,
            String defaultAmMode,
            String defaultPmMode,
            String carlineTagCode,
            boolean handToHandRequired,
            List<String> accommodationFlags,
            boolean manualLock,
            String notes) {}

    public record StudentAssignment(
            long id,
            long studentId,
            long schoolYearId,
            String legType,
            long routeId,
            String routeCode,
            String routeName,
            String busNumber,
            String vehicleCategory,
            Long stopId,
            String stopCode,
            Integer stopSequence,
            String stopDescription,
            LocalTime scheduledTime,
            int daysMask,
            String daysLabel,
            LocalDate effectiveFrom,
            LocalDate effectiveTo,
            String source,
            boolean manualLock,
            boolean active) {}

    public record CreateAssignmentRequest(
            long studentId,
            String legType,
            long routeId,
            Long stopId,
            int daysMask,
            LocalDate effectiveFrom,
            LocalDate effectiveTo,
            String source,
            boolean manualLock) {}

    public record AuthorizedPickupContact(
            String name,
            String relationship,
            String phone,
            boolean custodyRestricted,
            String contactType) {}

    public record TransportHealthAlertChip(
            long alertId,
            String category,
            String severity,
            String chipLabel,
            String actionSummary,
            String rescueMedLocation) {}

    public record ChangeRequestSummary(
            long id,
            long studentId,
            String sisId,
            String studentDisplayName,
            long schoolId,
            String schoolName,
            String requestType,
            String source,
            String status,
            String payloadJson,
            String resolutionNote,
            Instant createdAt) {}

    public record CreateChangeRequestInput(
            long studentId,
            String requestType,
            String source,
            String payloadJson) {}

    public record SyncProfileSummary(
            long id,
            String profileKey,
            String displayName,
            String vendorType,
            String direction,
            boolean active) {}

    public record SyncBatchSummary(
            long id,
            long syncProfileId,
            String profileKey,
            String direction,
            String status,
            String fileName,
            String sha256Hex,
            int rowCount,
            int insertedCount,
            int updatedCount,
            int skippedLockedCount,
            int unmatchedCount,
            int deactivatedCount,
            Instant createdAt,
            Instant committedAt) {}

    public record VendorExportRow(
            long studentId,
            String sisId,
            String stateStudentId,
            String lastName,
            String firstName,
            String middleName,
            String schoolCode,
            String gradeLevel,
            LocalDate birthDate,
            String streetLine1,
            String streetLine2,
            String city,
            String stateCode,
            String postalCode,
            String guardian1Name,
            String guardian1Phone,
            String guardian2Name,
            String guardian2Phone,
            String eligibilityStatus,
            boolean iepSpecializedTransport,
            boolean curbToCurb,
            List<String> accommodationFlags,
            List<String> transportHealthAlertCategories,
            String guardian1Email,
            String guardian2Email,
            String altAmAddressLine1,
            String altAmCity,
            String altAmPostalCode,
            int altAmDaysMask,
            String altPmAddressLine1,
            String altPmCity,
            String altPmPostalCode,
            int altPmDaysMask,
            String altCaregiverName,
            String altCaregiverPhone) {

        public VendorExportRow {
            accommodationFlags = accommodationFlags == null ? List.of() : List.copyOf(accommodationFlags);
            transportHealthAlertCategories = transportHealthAlertCategories == null
                    ? List.of() : List.copyOf(transportHealthAlertCategories);
        }

        /** Backward-compatible 23-argument constructor preserving pre-V052 callers (no confidential flags). */
        public VendorExportRow(
                long studentId,
                String sisId,
                String stateStudentId,
                String lastName,
                String firstName,
                String middleName,
                String schoolCode,
                String gradeLevel,
                LocalDate birthDate,
                String streetLine1,
                String streetLine2,
                String city,
                String stateCode,
                String postalCode,
                String guardian1Name,
                String guardian1Phone,
                String guardian2Name,
                String guardian2Phone,
                String eligibilityStatus,
                boolean iepSpecializedTransport,
                boolean curbToCurb,
                List<String> accommodationFlags,
                List<String> transportHealthAlertCategories) {
            this(
                    studentId, sisId, stateStudentId, lastName, firstName, middleName,
                    schoolCode, gradeLevel, birthDate,
                    streetLine1, streetLine2, city, stateCode, postalCode,
                    guardian1Name, guardian1Phone, guardian2Name, guardian2Phone,
                    eligibilityStatus, iepSpecializedTransport, curbToCurb,
                    accommodationFlags, transportHealthAlertCategories,
                    "", "", "", "", "", 0, "", "", "", 0, "", "");
        }
    }

    public record AlternateAddressView(
            String altAmAddressLine1,
            String altAmCity,
            String altAmPostalCode,
            int altAmDaysMask,
            String altPmAddressLine1,
            String altPmCity,
            String altPmPostalCode,
            int altPmDaysMask,
            String altCaregiverName,
            String altCaregiverPhone) {

        public static AlternateAddressView empty() {
            return new AlternateAddressView("", "", "", 0, "", "", "", 0, "", "");
        }
    }

    public record UpdateAlternateAddressRequest(
            String altAmAddressLine1,
            String altAmCity,
            String altAmPostalCode,
            int altAmDaysMask,
            String altPmAddressLine1,
            String altPmCity,
            String altPmPostalCode,
            int altPmDaysMask,
            String altCaregiverName,
            String altCaregiverPhone) {}

    public record ContractorSftpConfigView(
            long profileId,
            String profileKey,
            String displayName,
            String vendorType,
            String contractorBrand,
            boolean sftpEnabled,
            String scheduleCron,
            boolean autoCommitScheduledImport,
            String host,
            int port,
            String username,
            String outboundPath,
            String inboundPath,
            String hostKeyFingerprint,
            boolean hasPassword,
            boolean hasPrivateKey,
            boolean hasWebhookSecret,
            Instant lastSftpSyncAt,
            String lastSftpStatus,
            String lastSftpMessage) {}

    public record SaveContractorSftpRequest(
            String contractorBrand,
            boolean sftpEnabled,
            String scheduleCron,
            boolean autoCommitScheduledImport,
            String host,
            int port,
            String username,
            String password,
            String privateKeyPem,
            String outboundPath,
            String inboundPath,
            String hostKeyFingerprint,
            String webhookSecret) {}

    public record SftpSyncRunResult(
            long profileId,
            String profileKey,
            String status,
            int exportedRows,
            int importedRows,
            String summaryMessage,
            Instant ranAt) {}

    public record RidershipScanRecord(
            long id,
            Long profileId,
            long studentId,
            String studentName,
            Long schoolId,
            Long routeId,
            String eventType,
            String legType,
            String busNumber,
            String routeCode,
            String stopDescription,
            String sourceVendor,
            String externalEventId,
            Instant scannedAt,
            Instant receivedAt) {}

    public record IngestRidershipScanRequest(
            String studentLocalId,
            String studentStateId,
            String eventType,
            String legType,
            String busNumber,
            String routeCode,
            String stopDescription,
            String sourceVendor,
            String externalEventId,
            Instant scannedAt) {}

    public record VendorExportResult(
            long batchId,
            String profileKey,
            String vendorType,
            String fileName,
            String mediaType,
            String sha256Hex,
            int rowCount,
            byte[] content,
            List<String> warnings) {

        public VendorExportResult {
            content = content == null ? new byte[0] : content.clone();
            warnings = warnings == null ? List.of() : List.copyOf(warnings);
        }

        @Override
        public byte[] content() {
            return content.clone();
        }
    }

    public record VendorImportRowDiff(
            int rowNumber,
            Long studentId,
            String externalStudentId,
            String legType,
            String routeCode,
            String stopCode,
            String action,
            String detail) {}

    public record VendorImportResult(
            long batchId,
            String profileKey,
            String status,
            String sha256Hex,
            int rowCount,
            int insertedCount,
            int updatedCount,
            int unchangedCount,
            int skippedLockedCount,
            int unmatchedCount,
            List<VendorImportRowDiff> rows) {

        public VendorImportResult {
            rows = rows == null ? List.of() : List.copyOf(rows);
        }
    }

    public record DelayAlertRequest(
            long routeId,
            String presetCode,
            Integer delayMinutes,
            String alternateRoute,
            String customNote,
            boolean emergency) {}

    public record DelayAlertResult(
            long broadcastId,
            long routeId,
            String routeCode,
            int targetedStudents,
            int excludedTodayCount,
            int queuedCount,
            int suppressedFerpaAge18Count,
            int suppressedOptOutCount,
            int skippedNoDestCount) {}

    public record CountWeekLogEntry(
            long id,
            long routeId,
            String routeCode,
            String routeName,
            String busNumber,
            String vehicleCategory,
            LocalDate logDate,
            BigDecimal startOdometer,
            BigDecimal endOdometer,
            int morningRiderCount,
            int specializedRiderCount,
            int earlyChildhoodRiderCount,
            int nonpublicRiderCount,
            int socRiderCount,
            String driverSignatureName,
            String status,
            LocalDate retainUntilDate) {}

    public record RecordCountWeekRequest(
            long routeId,
            LocalDate logDate,
            BigDecimal startOdometer,
            BigDecimal endOdometer,
            int morningRiderCount,
            int specializedRiderCount,
            int earlyChildhoodRiderCount,
            int nonpublicRiderCount,
            int socRiderCount,
            String driverSignatureName,
            boolean certify) {}

    public record DecryptedConfidentialArrangement(
            long id,
            long studentId,
            String sisId,
            String studentDisplayName,
            long schoolYearId,
            String programType,
            long schoolOfOriginId,
            String schoolOfOriginName,
            String originDistrictCode,
            String arrangementType,
            BigDecimal monthlyCostEstimate,
            BigDecimal costSharePct,
            LocalDate effectiveFrom,
            LocalDate effectiveTo,
            String status,
            String notesPlaintext,
            String kekVersion,
            Instant createdAt) {}

    public record CreateConfidentialArrangementRequest(
            long studentId,
            String programType,
            long schoolOfOriginId,
            String originDistrictCode,
            String arrangementType,
            BigDecimal monthlyCostEstimate,
            BigDecimal costSharePct,
            LocalDate effectiveFrom,
            LocalDate effectiveTo,
            String notesPlaintext) {}

    public record DriverRiderRow(
            long studentId,
            String sisId,
            String studentDisplayName,
            String gradeLevel,
            String schoolName,
            Long stopId,
            Integer stopSequence,
            String stopDescription,
            LocalTime scheduledTime,
            String daysLabel,
            boolean handToHandRequired,
            List<String> accommodationFlags,
            List<TransportHealthAlertChip> healthAlerts,
            List<AuthorizedPickupContact> authorizedPickups,
            String todayStatusBadge) {

        public DriverRiderRow {
            accommodationFlags = accommodationFlags == null ? List.of() : List.copyOf(accommodationFlags);
            healthAlerts = healthAlerts == null ? List.of() : List.copyOf(healthAlerts);
            authorizedPickups = authorizedPickups == null ? List.of() : List.copyOf(authorizedPickups);
        }
    }

    public record DriverRouteRosterView(
            RouteSummary route,
            LocalDate today,
            List<DriverRiderRow> riders,
            int totalRiders,
            int excludedTodayCount) {

        public DriverRouteRosterView {
            riders = riders == null ? List.of() : List.copyOf(riders);
        }
    }

    public record DriverPortalView(
            LocalDate today,
            List<RouteSummary> assignedRoutes,
            DriverRouteRosterView activeRoster) {

        public DriverPortalView {
            assignedRoutes = assignedRoutes == null ? List.of() : List.copyOf(assignedRoutes);
        }
    }

    public record DeskDashboardView(
            long schoolYearId,
            String schoolYearName,
            List<RouteSummary> routes,
            List<ChangeRequestSummary> changeRequests,
            List<SyncProfileSummary> syncProfiles,
            List<SyncBatchSummary> recentBatches,
            List<CountWeekLogEntry> countWeekLogs,
            CountWeekEvaluation countWeekEvaluation,
            Se4094ReconciliationResult se4094Reconciliation,
            List<DecryptedConfidentialArrangement> confidentialArrangements,
            boolean canManageRoutes,
            boolean canAssignStudents,
            boolean canSync,
            boolean canDownloadRosterPdf,
            boolean canSendDelayAlerts,
            boolean canViewCompliance,
            boolean canAccessConfidential) {

        public DeskDashboardView {
            routes = routes == null ? List.of() : List.copyOf(routes);
            changeRequests = changeRequests == null ? List.of() : List.copyOf(changeRequests);
            syncProfiles = syncProfiles == null ? List.of() : List.copyOf(syncProfiles);
            recentBatches = recentBatches == null ? List.of() : List.copyOf(recentBatches);
            countWeekLogs = countWeekLogs == null ? List.of() : List.copyOf(countWeekLogs);
            confidentialArrangements = confidentialArrangements == null ? List.of() : List.copyOf(confidentialArrangements);
        }
    }

    public record StudentTransportationView(
            TransportationAccessService.StudentAccess access,
            long schoolYearId,
            String schoolYearName,
            StudentTransportProfile profile,
            boolean iepSpecializedTransportRequired,
            List<StudentAssignment> assignments,
            List<AuthorizedPickupContact> pickupContacts,
            List<TransportHealthAlertChip> healthAlerts,
            List<RouteSummary> availableRoutes,
            List<DecryptedConfidentialArrangement> confidentialArrangements) {

        public StudentTransportationView {
            assignments = assignments == null ? List.of() : List.copyOf(assignments);
            pickupContacts = pickupContacts == null ? List.of() : List.copyOf(pickupContacts);
            healthAlerts = healthAlerts == null ? List.of() : List.copyOf(healthAlerts);
            availableRoutes = availableRoutes == null ? List.of() : List.copyOf(availableRoutes);
            confidentialArrangements = confidentialArrangements == null ? List.of() : List.copyOf(confidentialArrangements);
        }
    }
}
