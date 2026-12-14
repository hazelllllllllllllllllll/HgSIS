package org.hydrogen.domain.cafeteria;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Immutable domain value objects for Cafeteria POS &amp; Child Nutrition Phase 2 ({@code V026}/{@code V027}).
 *
 * <p>Enforces strict USDA 7 CFR 245.8 zero-overt-identification on all POS and meal-account records:
 * pricing tiers use opaque keys ({@code T1}, {@code T2}, {@code T3}, {@code ADULT}, {@code GUEST}) and
 * numeric {@link BigDecimal} prices only — never Free/Reduced/Paid eligibility labels.
 */
public final class CafeteriaPhase2Models {

    public static final String TIER_T1 = "T1";
    public static final String TIER_T2 = "T2";
    public static final String TIER_T3 = "T3";
    public static final String TIER_ADULT = "ADULT";
    public static final String TIER_GUEST = "GUEST";

    private CafeteriaPhase2Models() {}

    /** Converts signed integer cents to exact two-decimal-place dollars. */
    public static BigDecimal centsToDollars(long cents) {
        return BigDecimal.valueOf(cents, 2).setScale(2, RoundingMode.HALF_UP);
    }

    /** Formats signed integer cents as a neutral US dollar string (e.g. {@code $12.50} or {@code -$3.25}). */
    public static String formatUsd(long cents) {
        boolean negative = cents < 0;
        long abs = Math.abs(cents);
        return (negative ? "-$" : "$") + centsToDollars(abs).toPlainString();
    }

    // ---- Serving-Line POS Lookup & Sale Models ---------------------------------------------------------

    /** Active V017 severe allergy or cafeteria dietary flag surfaced at the serving line. */
    public record PosAllergyFlag(
            String sourceKind,
            String label,
            boolean hardStop,
            List<String> allergenTags) {

        public PosAllergyFlag {
            allergenTags = allergenTags == null ? List.of() : List.copyOf(allergenTags);
        }
    }

    /** Serving-line menu item priced strictly as a numeric amount for the active student. */
    public record PosMenuItem(
            long menuItemId,
            String itemCode,
            String displayName,
            String category,
            boolean reimbursable,
            String mealPeriod,
            int payableCents,
            BigDecimal payableDollars,
            List<String> allergenTags,
            boolean allergenConflict,
            boolean secondMealFallback) {

        public PosMenuItem {
            allergenTags = allergenTags == null ? List.of() : List.copyOf(allergenTags);
        }
    }

    /**
     * Stigma-free serving-line student card.
     *
     * <p>{@code tierKey} is strictly opaque ({@code T1}, {@code T2}, or {@code T3}) and meal prices are
     * numeric {@link BigDecimal} values only; individual eligibility terminology is never exposed.
     */
    public record PosStudentCard(
            long studentId,
            long accountId,
            String sisId,
            String displayName,
            String initials,
            String gradeLevel,
            long schoolId,
            String schoolName,
            String homeroomLabel,
            String barcodeToken,
            String tierKey,
            long balanceCents,
            BigDecimal balanceDollars,
            BigDecimal breakfastPrice,
            BigDecimal lunchPrice,
            boolean servedBreakfastToday,
            boolean servedLunchToday,
            boolean alacarteBlocked,
            boolean secondMealBlocked,
            Integer dailyAlacarteLimitCents,
            String parentCashierNote,
            boolean severeAllergyHardStop,
            List<PosAllergyFlag> allergyFlags,
            List<String> allAllergenTags) {

        public PosStudentCard {
            allergyFlags = allergyFlags == null ? List.of() : List.copyOf(allergyFlags);
            allAllergenTags = allAllergenTags == null ? List.of() : List.copyOf(allAllergenTags);
        }
    }

    /** One tray item submitted in a POS checkout or offline sync payload. */
    public record PosSaleLineInput(long menuItemId, int quantity) {
        public PosSaleLineInput {
            if (menuItemId <= 0) {
                throw new IllegalArgumentException("menuItemId must be positive.");
            }
            if (quantity <= 0 || quantity > 99) {
                throw new IllegalArgumentException("quantity must be between 1 and 99.");
            }
        }
    }

    /** Idempotent serving-line checkout request (online or queued from IndexedDB offline cache). */
    public record PosSaleRequest(
            String clientTxnUuid,
            long schoolId,
            long shiftId,
            long studentId,
            String mealPeriod,
            String tenderType,
            int cashTenderedCents,
            boolean allergyConfirmed,
            boolean offlineCaptured,
            Instant offlineCapturedAt,
            List<PosSaleLineInput> items) {

        public PosSaleRequest {
            items = items == null ? List.of() : List.copyOf(items);
        }
    }

    /** Posted POS checkout receipt returned to the register or offline sync caller. */
    public record PosSaleReceipt(
            long saleId,
            String clientTxnUuid,
            long accountId,
            long studentId,
            String mealPeriod,
            int totalCents,
            BigDecimal totalDollars,
            long balanceAfterCents,
            BigDecimal balanceAfterDollars,
            boolean duplicateIdempotentReplay,
            boolean syncConflict,
            Long conflictId,
            boolean allergyAcknowledged,
            Instant createdAt) {}

    /** Aggregate outcome of flushing an offline IndexedDB queue batch to {@code POST /cafeteria/pos/sync}. */
    public record PosBatchSyncResult(
            int totalReceived,
            int postedCount,
            int duplicateSkippedCount,
            int conflictCount,
            int failedCount,
            List<PosSaleReceipt> receipts,
            List<String> errors) {

        public PosBatchSyncResult {
            receipts = receipts == null ? List.of() : List.copyOf(receipts);
            errors = errors == null ? List.of() : List.copyOf(errors);
        }
    }

    /** Offline sync conflict queued for Nutrition Director resolution. */
    public record SyncConflictRow(
            long conflictId,
            long saleId,
            long schoolId,
            String schoolName,
            long accountId,
            Long studentId,
            String studentName,
            String sisId,
            String conflictType,
            String status,
            String detailsJson,
            String resolutionNote,
            Instant createdAt,
            Instant resolvedAt) {}

    /** Homeroom option for elementary tap-grid lookup. */
    public record HomeroomOption(
            long sectionId,
            String label,
            String room,
            String teacherName) {}

    // ---- Classroom Lunch Counts & Kitchen Prep Dashboard -----------------------------------------------

    /** Published daily lunch choice offered for classroom lunch counts. */
    public record ClassroomMenuOption(
            long menuCycleId,
            long menuItemId,
            String shortCode,
            String optionLabel) {}

    /** One student's morning classroom lunch count choice submitted by a teacher or kitchen staff. */
    public record ClassroomCountEntry(
            long studentId,
            String choiceType,
            Long menuCycleId) {}

    /** Roster entry for submitting morning classroom lunch counts. */
    public record ClassroomStudentOption(
            long studentId,
            String sisId,
            String displayName,
            String gradeLevel,
            boolean absentToday,
            String currentChoiceType,
            Long currentMenuCycleId) {}

    /** Homeroom submission summary row on the Kitchen Prep Dashboard. */
    public record ClassroomCountRow(
            long sectionId,
            String sectionLabel,
            String teacherName,
            String room,
            int enrolledCount,
            int submittedCount,
            int excludedAbsentCount,
            boolean submitted,
            Map<String, Integer> optionCounts,
            int homeLunchCount) {

        public ClassroomCountRow {
            optionCounts = optionCounts == null ? Map.of() : Map.copyOf(optionCounts);
        }
    }

    /** Building-level real-time Kitchen Prep Dashboard totals. */
    public record KitchenPrepSummary(
            long schoolId,
            String schoolName,
            LocalDate serviceDate,
            String cutoffTimeLabel,
            boolean pastCutoff,
            int totalRooms,
            int submittedRooms,
            int totalStudentsCounted,
            int totalExcludedAbsent,
            Map<String, Integer> optionTotals,
            int homeLunchTotal,
            List<ClassroomMenuOption> menuOptions,
            List<ClassroomCountRow> rooms,
            Instant refreshedAt) {

        public KitchenPrepSummary {
            optionTotals = optionTotals == null ? Map.of() : Map.copyOf(optionTotals);
            menuOptions = menuOptions == null ? List.of() : List.copyOf(menuOptions);
            rooms = rooms == null ? List.of() : List.copyOf(rooms);
        }
    }

    // ---- Meal Accounts & Blind Cashier Shift Closeout --------------------------------------------------

    /** Operational meal account row (zero Free/Reduced/Paid labels, zero meal-shaming alternate-meal flags). */
    public record MealAccountRow(
            long accountId,
            String accountType,
            Long studentId,
            String sisId,
            String displayName,
            String gradeLevel,
            long schoolId,
            String schoolName,
            long balanceCents,
            BigDecimal balanceDollars,
            int effectiveLowThresholdCents,
            boolean lowBalance,
            boolean negativeBalance,
            boolean alacarteBlocked,
            boolean secondMealBlocked,
            Integer dailyAlacarteLimitCents,
            String parentCashierNote,
            String status) {}

    /** Append-only double-entry ledger transaction row. */
    public record LedgerEntryRow(
            long transactionId,
            long accountId,
            String entryType,
            long amountCents,
            BigDecimal amountDollars,
            long balanceAfterCents,
            BigDecimal balanceAfterDollars,
            Long saleId,
            Long shiftId,
            String externalRef,
            String memo,
            Instant createdAt) {}

    /**
     * Cashier shift view enforcing true blind closeout: while {@code status} is {@code "open"},
     * {@code expectedCashDollars}, {@code expectedCheckDollars}, and {@code varianceDollars} are strictly {@code null}.
     */
    public record OpenShiftView(
            long shiftId,
            long schoolId,
            String schoolName,
            String terminalLabel,
            LocalDate serviceDate,
            String mealPeriod,
            long cashierUserId,
            String cashierName,
            int openingFloatCents,
            BigDecimal openingFloatDollars,
            String status,
            Instant openedAt,
            Instant closedAt,
            BigDecimal countedCashDollars,
            BigDecimal countedCheckDollars,
            BigDecimal expectedCashDollars,
            BigDecimal expectedCheckDollars,
            BigDecimal varianceDollars,
            boolean varianceFlagged,
            String notes) {}

    /** Result returned once a cashier submits physical drawer counts for blind closeout. */
    public record BlindCloseoutResult(
            long shiftId,
            String status,
            long openingFloatCents,
            long expectedCashCents,
            long expectedCheckCents,
            long countedCashCents,
            long countedCheckCents,
            long varianceCents,
            BigDecimal expectedCashDollars,
            BigDecimal expectedCheckDollars,
            BigDecimal countedCashDollars,
            BigDecimal countedCheckDollars,
            BigDecimal varianceDollars,
            boolean varianceExceedsAlert,
            int alertThresholdCents,
            String notes) {}

    // ---- USDA Monthly Claims & V007 Attendance Edit Checks ---------------------------------------------

    /** One serving day's USDA attendance-factor and V007 daily-attendance edit check result. */
    public record EditCheckDayRow(
            LocalDate serviceDate,
            String mealPeriod,
            int reimbursableClaimed,
            int studentsPresent,
            int attendanceFactorCap,
            String status,
            String message) {}

    /** Monthly USDA/MDE edit-check rollup for one school. */
    public record EditCheckResult(
            long schoolId,
            String schoolName,
            int claimYear,
            int claimMonth,
            BigDecimal attendanceFactorPct,
            int enrolledCount,
            int warningCount,
            boolean allPassed,
            List<EditCheckDayRow> days) {

        public EditCheckResult {
            days = days == null ? List.of() : List.copyOf(days);
        }
    }

    /** Aggregate building-level USDA Monthly Claim report (zero individual student rows). */
    public record MonthlyClaimReport(
            long claimId,
            long schoolYearId,
            long schoolId,
            String schoolName,
            int claimYear,
            int claimMonth,
            String mealProgramMode,
            int operatingDays,
            int breakfastFree,
            int breakfastReduced,
            int breakfastPaid,
            int breakfastCepFree,
            int breakfastCepPaid,
            int breakfastStateUniversal,
            int lunchFree,
            int lunchReduced,
            int lunchPaid,
            int lunchCepFree,
            int lunchCepPaid,
            int lunchStateUniversal,
            int nonReimbursableCount,
            BigDecimal estimatedFederalReimbDollars,
            BigDecimal estimatedStateReimbDollars,
            int editCheckWarningCount,
            String editCheckExplanation,
            String status,
            LocalDate retainUntilDate,
            Instant certifiedAt,
            EditCheckResult editCheck) {

        public int totalReimbursableBreakfasts() {
            return breakfastFree + breakfastReduced + breakfastPaid + breakfastCepFree + breakfastCepPaid;
        }

        public int totalReimbursableLunches() {
            return lunchFree + lunchReduced + lunchPaid + lunchCepFree + lunchCepPaid;
        }
    }

    // ---- Parent Portal Online Prepayment ---------------------------------------------------------------

    /** One FERPA-eligible child shown on the Parent Portal meal account prepayment card. */
    public record PortalPrepayChild(
            long studentId,
            long accountId,
            String displayName,
            String schoolName,
            String gradeLevel,
            long balanceCents,
            BigDecimal balanceDollars) {}

    /** Parent Portal prepayment configuration and eligible children (zero overt identification). */
    public record PortalPrepayContext(
            boolean moduleEnabled,
            boolean posEnabled,
            long payerUserId,
            String gatewayProviderKey,
            String gatewayDisplayName,
            String gatewayMode,
            int convenienceFeeFlatCents,
            int convenienceFeeBps,
            String feePaidBy,
            int minDepositCents,
            int maxDepositCents,
            List<PortalPrepayChild> children) {

        public PortalPrepayContext {
            children = children == null ? List.of() : List.copyOf(children);
        }
    }

    /** Outcome of initiating a CSP-safe Parent Portal online meal deposit. */
    public record PortalPrepayOutcome(
            String intentUuid,
            long intentId,
            int subtotalCents,
            int convenienceFeeCents,
            int totalChargedCents,
            BigDecimal totalChargedDollars,
            String redirectUrl,
            boolean simulatedReceipt,
            String receiptReference) {}

    /** Maps an internal eligibility status to an opaque, non-identifying POS tier key. */
    public static String opaqueTierKey(String internalEligibilityStatus, String mealProgramMode) {
        if ("cep".equalsIgnoreCase(mealProgramMode)) {
            return TIER_T1;
        }
        if (internalEligibilityStatus == null) {
            return TIER_T3;
        }
        return switch (internalEligibilityStatus.trim().toLowerCase(Locale.ROOT)) {
            case "free" -> TIER_T1;
            case "reduced" -> TIER_T2;
            default -> TIER_T3;
        };
    }
}
