package org.hydrogen.domain.assets;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Immutable domain records and shared constants for 1:1 Student Devices, Chromebooks, Textbooks &amp; District
 * Asset Tracking ({@code V032}/{@code V033}).
 */
public final class AssetModels {

    private AssetModels() {}

    public static final Set<String> VALID_CATEGORIES = Set.of(
            "chromebook", "ipad", "laptop", "hotspot", "charger",
            "textbook", "instrument", "calculator", "athletic_gear");

    /** Computing categories that follow the student on intra-district transfer under {@code category_aware} policy. */
    public static final Set<String> FOLLOW_STUDENT_CATEGORIES = Set.of(
            "chromebook", "ipad", "laptop", "hotspot", "charger");

    /** Building-bound categories that flag return on intra-district transfer under {@code category_aware} policy. */
    public static final Set<String> BUILDING_BOUND_CATEGORIES = Set.of(
            "textbook", "instrument", "calculator", "athletic_gear");

    public static final Set<String> VALID_LIFECYCLE_STATES = Set.of(
            "in_stock", "checked_out", "loaner", "in_repair", "lost", "stolen", "retired");

    public static final Set<String> VALID_CONDITION_GRADES = Set.of(
            "new", "good", "fair", "poor", "damaged");

    public static final Set<String> VALID_ASSIGNMENT_KINDS = Set.of(
            "primary_1to1", "daily_loaner", "repair_swap_loaner",
            "textbook_course", "activity_equipment", "staff_issue");

    public static final Set<String> VALID_DAMAGE_CODES = Set.of(
            "cracked_screen", "missing_keys", "water_damage", "broken_hinge", "battery_charging",
            "missing_charger", "missing_case", "cosmetic_wear", "hardware_failure", "textbook_damage", "other");

    public static final Set<String> VALID_COVERAGE_TYPES = Set.of(
            "manufacturer_warranty", "accidental_damage_plan", "normal_wear_waived",
            "police_report_waived", "billable_repair", "billable_replacement");

    public static final Set<String> VALID_WITHDRAWAL_GUARD_MODES = Set.of("warn_only", "require_ack");

    public static final Set<String> VALID_TRANSFER_POLICIES = Set.of(
            "category_aware", "return_all_to_origin", "all_follow_student");

    public static final Set<String> VALID_SESSION_KINDS = Set.of(
            "distribution", "collection", "inventory_audit");

    public static String formatCents(int cents) {
        boolean neg = cents < 0;
        long abs = Math.abs((long) cents);
        return (neg ? "-$" : "$") + (abs / 100) + "." + String.format(Locale.ROOT, "%02d", abs % 100);
    }

    public static String categoryLabel(String category) {
        if (category == null) {
            return "";
        }
        return switch (category) {
            case "chromebook" -> "Chromebook";
            case "ipad" -> "iPad";
            case "laptop" -> "Managed PC laptop";
            case "hotspot" -> "Hotspot";
            case "charger" -> "Charger";
            case "textbook" -> "Textbook";
            case "instrument" -> "Instrument";
            case "calculator" -> "Calculator";
            case "athletic_gear" -> "Athletic gear";
            default -> category;
        };
    }

    public static String stateLabel(String state) {
        if (state == null) {
            return "";
        }
        return switch (state) {
            case "in_stock" -> "In stock";
            case "checked_out" -> "Checked out";
            case "loaner" -> "Loaner";
            case "in_repair" -> "In repair";
            case "lost" -> "Lost";
            case "stolen" -> "Stolen";
            case "retired" -> "Retired";
            default -> state;
        };
    }

    public static String assignmentKindLabel(String kind) {
        if (kind == null) {
            return "";
        }
        return switch (kind) {
            case "primary_1to1" -> "Primary 1:1";
            case "daily_loaner" -> "Daily loaner";
            case "repair_swap_loaner" -> "Repair swap loaner";
            case "textbook_course" -> "Textbook";
            case "activity_equipment" -> "Activity equipment";
            case "staff_issue" -> "Staff issue";
            default -> kind;
        };
    }

    public static String damageCodeLabel(String code) {
        if (code == null) {
            return "";
        }
        return switch (code) {
            case "cracked_screen" -> "Cracked screen";
            case "missing_keys" -> "Missing keys";
            case "water_damage" -> "Liquid damage";
            case "broken_hinge" -> "Broken hinge";
            case "battery_charging" -> "Battery or charging";
            case "missing_charger" -> "Missing charger";
            case "missing_case" -> "Missing case";
            case "cosmetic_wear" -> "Cosmetic wear";
            case "hardware_failure" -> "Hardware failure";
            case "textbook_damage" -> "Textbook damage";
            case "lost_device" -> "Lost device";
            case "stolen_no_police_report" -> "Stolen without police report";
            case "unreturned_withdrawal" -> "Unreturned after withdrawal";
            default -> "Other damage";
        };
    }

    public static String coverageLabel(String coverage) {
        if (coverage == null) {
            return "";
        }
        return switch (coverage) {
            case "manufacturer_warranty" -> "Manufacturer warranty";
            case "accidental_damage_plan" -> "Accidental damage plan";
            case "normal_wear_waived" -> "Normal wear (waived)";
            case "police_report_waived" -> "Police report (waived)";
            case "billable_repair" -> "Billable repair";
            case "billable_replacement" -> "Billable replacement";
            default -> coverage;
        };
    }

    public static String feeSyncLabel(String status) {
        if (status == null) {
            return "Tracked in Assets";
        }
        return switch (status) {
            case "posted_to_fees" -> "Posted to student account";
            case "pending_bridge" -> "Pending sync";
            case "waived" -> "Waived";
            case "paid_offline" -> "Paid offline";
            case "fees_module_inactive" -> "Tracked in Assets";
            default -> "None";
        };
    }

    // ---- District Settings ------------------------------------------------------------------------------

    public record AssetDistrictSettings(
            String withdrawalGuardMode,
            String transferDevicePolicy,
            int defaultLoanerDays,
            int repairSlaDays,
            boolean adpEnabled,
            int adpAnnualIncidentsCovered,
            int adpDeductibleCents,
            int adpAnnualFeeCents,
            boolean requireAgreementBeforeCheckout,
            boolean feesBridgeEnabled,
            boolean webhookIncludeSisId) {}

    // ---- Catalog Models & Assets ------------------------------------------------------------------------

    public record AssetModelView(
            long id,
            String category,
            String manufacturer,
            String modelName,
            String modelNumber,
            String isbn13,
            String subjectArea,
            boolean serialized,
            int defaultReplacementCostCents,
            int defaultChargerCostCents,
            Integer defaultWarrantyMonths,
            boolean active) {

        public String displayTitle() {
            if (manufacturer != null && !manufacturer.isBlank()
                    && !modelName.toLowerCase(Locale.ROOT).startsWith(manufacturer.toLowerCase(Locale.ROOT))) {
                return manufacturer + " " + modelName;
            }
            return modelName;
        }
    }

    public record CreateModelRequest(
            String category,
            String manufacturer,
            String modelName,
            String modelNumber,
            String isbn13,
            String subjectArea,
            boolean serialized,
            int defaultReplacementCostCents,
            int defaultChargerCostCents,
            Integer defaultWarrantyMonths) {}

    public record CreateAssetRequest(
            String assetTag,
            String serialNumber,
            long modelId,
            long homeSchoolId,
            String fundingSource,
            String purchaseOrderNumber,
            LocalDate purchasedOn,
            LocalDate warrantyExpiresOn,
            Integer purchaseCostCents,
            boolean loanerPool,
            String conditionGrade,
            String storageLocation,
            String notes) {}

    public record AssetListRow(
            long id,
            String assetTag,
            String serialNumber,
            long modelId,
            String modelDisplay,
            String category,
            long homeSchoolId,
            long currentSchoolId,
            String currentSchoolName,
            String lifecycleState,
            boolean loanerPool,
            String conditionGrade,
            String storageLocation,
            LocalDate warrantyExpiresOn,
            Long currentStudentId,
            String currentStudentName,
            String currentStudentSisId,
            String currentAssignmentKind,
            LocalDate currentDueOn) {}

    public record FleetKpiCounts(
            long totalAssets,
            long inStock,
            long checkedOut,
            long activeLoaners,
            long inRepair,
            long lostOrStolen) {}

    public record InventoryFilter(
            Long schoolId,
            String category,
            String lifecycleState,
            Long modelId,
            boolean loanerPoolOnly,
            boolean warrantyExpiringSoon,
            boolean overdueLoanersOnly,
            String query) {}

    public record InventoryPageView(
            FleetKpiCounts kpis,
            List<AssetListRow> assets,
            List<AssetModelView> models) {

        public InventoryPageView {
            assets = assets == null ? List.of() : List.copyOf(assets);
            models = models == null ? List.of() : List.copyOf(models);
        }
    }

    public record CustodyEventView(
            long id,
            long assetId,
            String assetTag,
            String eventType,
            String fromState,
            String toState,
            String conditionGrade,
            boolean kioskMode,
            Long actorUserId,
            String actorDisplayName,
            Instant occurredAt,
            String summary) {}

    public record ActiveAssignmentSummary(
            long assignmentId,
            long assetId,
            String assetTag,
            String serialNumber,
            String category,
            String modelDisplay,
            Long studentId,
            String studentDisplayName,
            String studentSisId,
            String studentGradeLevel,
            long schoolId,
            String schoolName,
            String assignmentKind,
            Instant checkedOutAt,
            LocalDate dueOn,
            boolean chargerIssued,
            boolean caseIssued,
            String clearanceStatus,
            Instant clearanceFlaggedAt,
            int replacementCostCents,
            boolean overdueLoaner) {}

    public record AssetDetailView(
            long id,
            String assetTag,
            String serialNumber,
            AssetModelView model,
            String category,
            long homeSchoolId,
            String homeSchoolName,
            long currentSchoolId,
            String currentSchoolName,
            String fundingSource,
            String purchaseOrderNumber,
            LocalDate purchasedOn,
            LocalDate warrantyExpiresOn,
            Integer purchaseCostCents,
            String lifecycleState,
            boolean loanerPool,
            String conditionGrade,
            String storageLocation,
            String mdmPlatform,
            String mdmDeviceId,
            String mdmOsVersion,
            String mdmOrgUnit,
            String mdmStatus,
            Instant mdmLastSeenAt,
            boolean manualLock,
            Instant retiredAt,
            String notes,
            ActiveAssignmentSummary activeAssignment,
            List<CustodyEventView> custodyEvents) {

        public AssetDetailView {
            custodyEvents = custodyEvents == null ? List.of() : List.copyOf(custodyEvents);
        }
    }

    public record CsvImportResult(
            int totalRows,
            int createdCount,
            int skippedDuplicates,
            List<String> errors) {

        public CsvImportResult {
            errors = errors == null ? List.of() : List.copyOf(errors);
        }
    }

    // ---- Collection Sessions & Kiosk --------------------------------------------------------------------

    public record CollectionSessionView(
            long id,
            long schoolId,
            String schoolName,
            long schoolYearId,
            String sessionKind,
            String title,
            Instant startedAt,
            Instant closedAt) {}

    public record CreateSessionRequest(
            long schoolId,
            String sessionKind,
            String title) {}

    /** Minimal directory identity for Kiosk Step 1 (safe for reach = 'none' IT/Media roles; zero grades/health/SpEd). */
    public record BorrowerLookupResult(
            long studentId,
            String sisId,
            String firstName,
            String lastName,
            String preferredFirstName,
            String gradeLevel,
            long schoolId,
            String schoolName,
            String status,
            String agreementStatus,
            boolean adpEnrolled,
            int openAssetCount,
            int overdueLoanerCount,
            int withdrawalFlaggedCount) {

        public String displayName() {
            if (preferredFirstName != null && !preferredFirstName.isBlank()) {
                return preferredFirstName + " " + lastName;
            }
            return firstName + " " + lastName;
        }
    }

    public record CheckoutRequest(
            long studentId,
            String assetBarcode,
            String assignmentKind,
            boolean chargerIssued,
            boolean caseIssued,
            LocalDate dueOn,
            Long sessionId,
            boolean forceReassign,
            String notes) {}

    public record CollectionReturnRequest(
            String assetBarcode,
            int conditionHotkey,
            boolean chargerReturned,
            boolean caseReturned,
            String notes) {}

    public record LoanerSwapRequest(
            String brokenAssetBarcode,
            String loanerAssetBarcode,
            String damageCode,
            String severity,
            LocalDate loanerDueOn,
            String notes) {}

    public record SwapBackRequest(
            long repairTicketId,
            String loanerAssetBarcode,
            String primaryAssetBarcode,
            String resolutionNotes) {}

    public record AuditScanRequest(
            String assetBarcode,
            long schoolId,
            String storageLocation) {}

    public record KioskActionResult(
            boolean ok,
            String code,
            String headline,
            String detail,
            long elapsedMs,
            Long assetId,
            String assetTag,
            String serialNumber,
            String modelDisplay,
            Long assignmentId,
            Long studentId,
            String studentName,
            Long repairTicketId,
            String repairTicketNumber,
            Long swapLoanerAssetId,
            String swapLoanerTag,
            boolean damageFlagged,
            boolean withdrawalCleared,
            boolean conflictAlreadyCheckedOut,
            String conflictHolderName) {}

    public record RecentScanRow(
            long eventId,
            Instant occurredAt,
            String eventType,
            String assetTag,
            String modelDisplay,
            String borrowerName,
            String summary,
            String tone) {}

    public record KioskSessionTally(
            long checkedOut,
            long returned,
            long damageFlagged,
            long auditVerified) {}

    // ---- Damage Assessment ------------------------------------------------------------------------------

    public record CreateDamageAssessmentRequest(
            Long repairTicketId,
            Long assignmentId,
            long assetId,
            long studentId,
            String assessmentReason,
            String coverageType,
            String policeReportNumber,
            int assessedAmountCents,
            int waivedAmountCents,
            String notes) {}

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
            int assessedAmountCents,
            int waivedAmountCents,
            int billableAmountCents,
            String feeSyncStatus,
            Long externalFeeChargeId,
            Instant createdAt) {}

    // ---- Withdrawal & Transfer Equipment Guard ----------------------------------------------------------

    public record GuardAssetItem(
            long assignmentId,
            long assetId,
            String assetTag,
            String serialNumber,
            String category,
            String modelDisplay,
            String assignmentKind,
            boolean chargerIssued,
            boolean caseIssued,
            int replacementCostCents,
            boolean followsStudentOnTransfer) {}

    public record WithdrawalGuardSummary(
            long studentId,
            String schoolName,
            String withdrawalGuardMode,
            String transferDevicePolicy,
            List<GuardAssetItem> allUnreturned,
            List<GuardAssetItem> returnsToOrigin,
            List<GuardAssetItem> followsStudent,
            int totalReplacementCents) {

        public WithdrawalGuardSummary {
            allUnreturned = allUnreturned == null ? List.of() : List.copyOf(allUnreturned);
            returnsToOrigin = returnsToOrigin == null ? List.of() : List.copyOf(returnsToOrigin);
            followsStudent = followsStudent == null ? List.of() : List.copyOf(followsStudent);
        }

        public boolean hasUnreturned() {
            return !allUnreturned.isEmpty();
        }

        public boolean requireAck() {
            return "require_ack".equals(withdrawalGuardMode);
        }
    }

    public record ClearanceQueueKpis(
            long studentsToClear,
            long overThreeDays,
            int totalReplacementCents,
            long clearedThisMonth) {}

    public record ClearanceQueueStudentRow(
            long studentId,
            String sisId,
            String studentName,
            String gradeLevel,
            long schoolId,
            String schoolName,
            String exitType,
            long daysFlagged,
            int itemCount,
            int replacementCents) {}

    public record ClearanceQueueView(
            ClearanceQueueKpis kpis,
            List<ClearanceQueueStudentRow> students) {

        public ClearanceQueueView {
            students = students == null ? List.of() : List.copyOf(students);
        }
    }

    public record ClearanceStudentDetailView(
            long studentId,
            String sisId,
            String studentName,
            String gradeLevel,
            String schoolName,
            String studentStatus,
            List<ActiveAssignmentSummary> flaggedItems,
            int totalReplacementCents) {

        public ClearanceStudentDetailView {
            flaggedItems = flaggedItems == null ? List.of() : List.copyOf(flaggedItems);
        }
    }

    /** Quiet header chip for {@code student_header.jte}; empty when student is in normal standing. */
    public record StudentHeaderAssetAlert(
            String label,
            String severity) {}

    // ---- Student Tab & Parent Portal Views --------------------------------------------------------------

    public record StudentRepairSummary(
            long ticketId,
            String ticketNumber,
            String assetTag,
            String modelDisplay,
            String damageCode,
            String status,
            String swapLoanerTag,
            Instant reportedAt) {}

    public record AgreementStatusView(
            String agreementVersion,
            String aupStatus,
            boolean adpEnrolled,
            int adpFeeCents,
            Instant signedAt) {}

    public record StudentAssetsTabView(
            long studentId,
            String schoolYearName,
            List<ActiveAssignmentSummary> assignedNow,
            List<StudentRepairSummary> repairs,
            List<DamageAssessmentView> assessments,
            AgreementStatusView agreement,
            List<CustodyEventView> custodyHistory,
            StudentHeaderAssetAlert headerAlert) {

        public StudentAssetsTabView {
            assignedNow = assignedNow == null ? List.of() : List.copyOf(assignedNow);
            repairs = repairs == null ? List.of() : List.copyOf(repairs);
            assessments = assessments == null ? List.of() : List.copyOf(assessments);
            custodyHistory = custodyHistory == null ? List.of() : List.copyOf(custodyHistory);
        }

        public boolean hasOverdueLoaner() {
            return assignedNow.stream().anyMatch(ActiveAssignmentSummary::overdueLoaner);
        }

        public int openRepairCount() {
            return (int) repairs.stream()
                    .filter(r -> !"closed".equals(r.status()) && !"cancelled".equals(r.status()))
                    .count();
        }
    }

    /**
     * Read-only Parent &amp; Student Portal summary (FERPA Age-18 aware via {@code PortalAccessService};
     * never exposes internal technician diagnosis or resolution notes).
     */
    public record ParentPortalDevicesSummary(
            boolean moduleEnabled,
            boolean allowed,
            String accessStatus,
            long studentId,
            List<ActiveAssignmentSummary> assignedItems,
            List<DamageAssessmentView> assessments,
            AgreementStatusView agreement) {

        public ParentPortalDevicesSummary {
            assignedItems = assignedItems == null ? List.of() : List.copyOf(assignedItems);
            assessments = assessments == null ? List.of() : List.copyOf(assessments);
        }
    }
}
