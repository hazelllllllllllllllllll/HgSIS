package org.hydrogen.domain.assets;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Immutable domain records and shared Phase 2 constants for 1:1 Devices, Chromebooks &amp; Asset Tracking:
 * <ul>
 *   <li>Repair Ticket Queue &amp; Vendor RMA lifecycle ({@code dbo.asset_repair_tickets});</li>
 *   <li>1-Click Loaner-Swap &amp; Swap-Back results;</li>
 *   <li>Damage Assessment &amp; live {@link FeesAssetFeeBridge} / offline settlement views;</li>
 *   <li>MDM / Directory Sync Console profiles, dry-run diff previews, idempotent commits, and batch history;</li>
 *   <li>FERPA-minimized Lost/Stolen outbound webhook delivery audit rows.</li>
 * </ul>
 */
public final class AssetPhase2Models {

    private AssetPhase2Models() {}

    /** Canonical {@code V032} check-constraint values for {@code dbo.asset_repair_tickets.status}. */
    public static final Set<String> VALID_REPAIR_STATUSES = Set.of(
            "open", "diagnosed", "awaiting_parts", "sent_to_vendor",
            "repaired_ready", "unrepairable_retired", "closed", "cancelled");

    /** Canonical {@code V032} check-constraint values for {@code dbo.asset_repair_tickets.severity}. */
    public static final Set<String> VALID_SEVERITIES = Set.of(
            "minor", "moderate", "major", "total_loss");

    /** Canonical {@code V032} check-constraint values for {@code dbo.asset_damage_assessments.assessment_reason}. */
    public static final Set<String> VALID_ASSESSMENT_REASONS = Set.of(
            "cracked_screen", "missing_keys", "water_damage", "missing_charger", "missing_case",
            "lost_device", "stolen_no_police_report", "unreturned_withdrawal", "textbook_damage", "other");

    /** Canonical {@code V032} check-constraint values for {@code dbo.asset_sync_profiles.mdm_platform}. */
    public static final Set<String> VALID_MDM_PLATFORMS = Set.of(
            "google_admin", "apple_school_manager", "jamf_pro", "microsoft_intune", "generic_csv");

    /**
     * Normalizes canonical or friendly status names to the exact {@code V032} check-constraint status values.
     */
    public static String normalizeRepairStatus(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String clean = raw.trim().toLowerCase(Locale.ROOT);
        return switch (clean) {
            case "in_repair" -> "diagnosed";
            case "vendor_rma" -> "sent_to_vendor";
            case "ready_for_pickup" -> "repaired_ready";
            default -> clean;
        };
    }

    public static String repairStatusLabel(String status) {
        if (status == null) {
            return "";
        }
        return switch (status) {
            case "open" -> "Open";
            case "diagnosed" -> "Diagnosed";
            case "awaiting_parts" -> "Awaiting parts";
            case "sent_to_vendor" -> "Sent to vendor";
            case "repaired_ready" -> "Ready for swap-back";
            case "unrepairable_retired" -> "Unrepairable";
            case "closed" -> "Closed";
            case "cancelled" -> "Cancelled";
            default -> status;
        };
    }

    public static String severityLabel(String severity) {
        if (severity == null) {
            return "";
        }
        return switch (severity) {
            case "minor" -> "Minor";
            case "moderate" -> "Moderate";
            case "major" -> "Major";
            case "total_loss" -> "Total loss";
            default -> severity;
        };
    }

    public static String platformLabel(String platform) {
        if (platform == null) {
            return "";
        }
        return switch (platform) {
            case "google_admin" -> "Google Admin";
            case "apple_school_manager" -> "Apple School Manager";
            case "jamf_pro" -> "Jamf Pro";
            case "microsoft_intune" -> "Microsoft Intune";
            case "generic_csv" -> "Generic CSV";
            default -> platform;
        };
    }

    public static String syncActionLabel(String action) {
        if (action == null) {
            return "";
        }
        return switch (action) {
            case "create" -> "Create";
            case "update" -> "Update";
            case "unchanged" -> "Unchanged";
            case "skipped_locked" -> "Skipped locked";
            case "discrepancy" -> "Discrepancy";
            case "unmatched" -> "Unmatched";
            case "error" -> "Error";
            default -> action;
        };
    }

    // ---- Repair Queue, Ticket Detail & Vendor RMA -------------------------------------------------------

    public record RepairQueueKpis(
            long openTickets,
            long pastSlaCount,
            long awaitingSwapBack,
            long closedThisMonth,
            int slaDays) {}

    public record RepairTicketSummary(
            long id,
            String ticketNumber,
            long assetId,
            String assetTag,
            String serialNumber,
            String category,
            String modelDisplay,
            Long studentId,
            String studentDisplayName,
            String studentSisId,
            long schoolId,
            String schoolName,
            String damageCode,
            String severity,
            String status,
            Instant reportedAt,
            long ageDays,
            boolean pastSla,
            Long swapLoanerAssetId,
            String swapLoanerTag,
            String vendorName,
            String rmaNumber,
            Integer latestBillableCents,
            String latestFeeSyncStatus) {}

    public record RepairQueueView(
            RepairQueueKpis kpis,
            List<RepairTicketSummary> tickets) {

        public RepairQueueView {
            tickets = tickets == null ? List.of() : List.copyOf(tickets);
        }
    }

    public record RepairFilter(
            Long schoolId,
            String bucket,
            String damageCode,
            String severity,
            String query) {}

    public record OpenRepairRequest(
            String assetBarcode,
            Long assetId,
            String damageCode,
            String severity,
            String diagnosisNotes) {}

    public record UpdateRepairRequest(
            String status,
            String damageCode,
            String severity,
            Long assignedTechUserId,
            String vendorName,
            String rmaNumber,
            LocalDate sentToVendorOn,
            LocalDate returnedFromVendorOn,
            String diagnosisNotes,
            String resolutionNotes) {}

    public record DamageAssessmentView(
            long id,
            Long repairTicketId,
            Long assignmentId,
            long assetId,
            String assetTag,
            String modelDisplay,
            long studentId,
            String assessmentReason,
            String coverageType,
            Integer adpIncidentNumber,
            String policeReportNumber,
            int assessedAmountCents,
            int waivedAmountCents,
            int billableAmountCents,
            String feeSyncStatus,
            Long externalFeeChargeId,
            Instant feeSyncedAt,
            String notes,
            Instant createdAt) {}

    public record AssessDamageRequest(
            String assessmentReason,
            String coverageType,
            String policeReportNumber,
            int assessedAmountCents,
            int waivedAmountCents,
            String notes) {}

    public record AdpCoverageSummary(
            boolean adpEnabledDistrict,
            boolean studentEnrolled,
            int annualIncidentsCovered,
            int priorAdpIncidentsThisYear,
            int nextIncidentNumber,
            int deductibleCents,
            int suggestedChargeCents) {}

    public record RepairTicketDetail(
            long id,
            String ticketNumber,
            long assetId,
            String assetTag,
            String serialNumber,
            String category,
            String modelDisplay,
            String assetLifecycleState,
            LocalDate warrantyExpiresOn,
            boolean inWarranty,
            Long assignmentId,
            Long studentId,
            String studentDisplayName,
            String studentSisId,
            long schoolId,
            String schoolName,
            String damageCode,
            String severity,
            String status,
            Instant reportedAt,
            long ageDays,
            boolean pastSla,
            Long assignedTechUserId,
            String assignedTechName,
            Long swapLoanerAssetId,
            String swapLoanerTag,
            Long swapLoanerAssignmentId,
            String vendorName,
            String rmaNumber,
            Instant sentToVendorAt,
            Instant returnedFromVendorAt,
            String diagnosisNotes,
            String resolutionNotes,
            Instant closedAt,
            boolean feesBridgeLive,
            AdpCoverageSummary adpCoverage,
            List<DamageAssessmentView> assessments) {

        public RepairTicketDetail {
            assessments = assessments == null ? List.of() : List.copyOf(assessments);
        }

        public DamageAssessmentView latestAssessment() {
            return assessments.isEmpty() ? null : assessments.getFirst();
        }
    }

    // ---- 1-Click Loaner-Swap & Swap-Back ----------------------------------------------------------------

    public record LoanerSwapRequest(
            String brokenAssetBarcode,
            String loanerAssetBarcode,
            String damageCode,
            String severity,
            LocalDate loanerDueOn,
            String notes) {}

    public record LoanerSwapResult(
            boolean ok,
            String code,
            String headline,
            String detail,
            long elapsedMs,
            Long brokenAssetId,
            String brokenAssetTag,
            Long loanerAssetId,
            String loanerAssetTag,
            Long loanerAssignmentId,
            Long studentId,
            String studentName,
            Long repairTicketId,
            String repairTicketNumber) {}

    public record LoanerSwapBackResult(
            boolean ok,
            String code,
            String headline,
            String detail,
            long elapsedMs,
            Long primaryAssetId,
            String primaryAssetTag,
            Long loanerAssetId,
            String loanerAssetTag,
            Long newPrimaryAssignmentId,
            Long studentId,
            String studentName,
            Long repairTicketId,
            String repairTicketNumber) {}

    // ---- MDM Sync Console & Dry-Run Diff Preview --------------------------------------------------------

    public record SyncProfileView(
            long id,
            String profileKey,
            String displayName,
            String mdmPlatform,
            String transportProviderId,
            boolean hasCredentials,
            String credentialsSha256,
            String columnMappingJson,
            String optionsJson,
            String scheduleCron,
            boolean autoCreateMissingAssets,
            boolean enableDisableOnLostStolen,
            boolean active,
            Instant lastSyncedAt) {}

    public record SaveSyncProfileRequest(
            String displayName,
            String mdmPlatform,
            String transportProviderId,
            String credentialsPlaintext,
            boolean clearCredentials,
            String columnMappingJson,
            String optionsJson,
            String scheduleCron,
            boolean autoCreateMissingAssets,
            boolean enableDisableOnLostStolen,
            boolean active) {

        @Override
        public String toString() {
            return "SaveSyncProfileRequest[displayName=" + displayName
                    + ", mdmPlatform=" + mdmPlatform
                    + ", credentialsPlaintext=<redacted>, clearCredentials=" + clearCredentials + "]";
        }
    }

    public record MdmSyncPreviewRow(
            long id,
            int rowNumber,
            Long assetId,
            String serialNumber,
            String assetTag,
            String action,
            String diffSummary,
            Map<String, Object> diffData,
            String errorMessage) {

        public MdmSyncPreviewRow {
            diffData = diffData == null ? Map.of() : Map.copyOf(diffData);
        }
    }

    public record MdmSyncPreview(
            long batchId,
            long profileId,
            String profileDisplayName,
            String mdmPlatform,
            String direction,
            String status,
            String fileName,
            String sha256Hex,
            int totalRows,
            int matchedCount,
            int createdCount,
            int updatedCount,
            int unchangedCount,
            int skippedLockedCount,
            int discrepancyCount,
            int unmatchedCount,
            int errorCount,
            Instant createdAt,
            Instant committedAt,
            List<MdmSyncPreviewRow> rows) {

        public MdmSyncPreview {
            rows = rows == null ? List.of() : List.copyOf(rows);
        }
    }

    public record MdmSyncCommitResult(
            long batchId,
            String status,
            boolean alreadyCommitted,
            int createdCount,
            int updatedCount,
            int skippedLockedCount,
            int discrepancyCount,
            Instant committedAt) {}

    public record SyncBatchHistoryRow(
            long batchId,
            long profileId,
            String profileDisplayName,
            String mdmPlatform,
            String direction,
            String status,
            String fileName,
            String sha256Hex,
            int rowCount,
            int matchedCount,
            int createdCount,
            int updatedCount,
            int skippedLockedCount,
            int discrepancyCount,
            int unmatchedCount,
            String initiatedByName,
            Instant createdAt,
            Instant committedAt) {}

    public record SyncConsoleKpis(
            long activeProfiles,
            long devicesSynced30d,
            long openDiscrepancies,
            long failedBatches,
            boolean hasActiveLostStolenDiscrepancy) {}

    // ---- Lost/Stolen & Asset Outbound Webhook Audit -----------------------------------------------------

    public record LostStolenWebhookRow(
            long deliveryId,
            long endpointId,
            String endpointName,
            String endpointUrl,
            String eventId,
            String eventType,
            String assetTag,
            String serialNumber,
            String mdmDeviceId,
            String newState,
            String status,
            int attemptCount,
            Integer lastHttpStatus,
            String lastErrorCode,
            String payloadJson,
            Instant createdAt,
            Instant deliveredAt) {}

    public record WebhookAuditKpis(
            long delivered30d,
            long pendingOrRetrying,
            long failedCount,
            long lostStolenDisables30d) {}
}
