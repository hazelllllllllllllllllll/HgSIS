package org.hydrogen.domain.fees;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Immutable domain models and request DTOs for Fees, Fines, Athletics &amp; Student Accounts ({@code V028}/{@code V029}).
 *
 * <p>All monetary amounts use exact {@link BigDecimal} with scale 2 ({@link RoundingMode#HALF_UP});
 * zero floating-point types appear anywhere in financial models.
 */
public final class FeeModels {

    public static final BigDecimal ZERO = new BigDecimal("0.00");

    private FeeModels() {}

    public static BigDecimal money(BigDecimal value) {
        if (value == null) {
            return ZERO;
        }
        return value.setScale(2, RoundingMode.HALF_UP);
    }

    public static String formatUsd(BigDecimal value) {
        BigDecimal v = money(value);
        if (v.signum() < 0) {
            return "-$" + v.abs().toPlainString();
        }
        return "$" + v.toPlainString();
    }

    /** Neutral internal waiver tier used by automatic assessment logic without exposing confidential basis. */
    public enum WaiverTier {
        NONE,
        TIER_A_FULL,
        TIER_B_PARTIAL
    }

    // ---- Settings & Catalog ----------------------------------------------------------------------------

    public record DistrictSettings(
            String glAccountingBasis,
            String defaultCashGlFund11,
            String defaultCashGlFund29,
            String defaultArGlFund11,
            String defaultArGlFund29,
            String defaultGatewayFeeGl,
            BigDecimal drawerVarianceTolerance,
            BigDecimal defaultOpeningFloat,
            BigDecimal nsfFeeAmount,
            BigDecimal highBalanceThreshold,
            int overdueDaysThreshold,
            boolean allowPortalPartialPayments,
            String neutralWaiverLabel,
            boolean syncWaiversFromNutrition,
            BigDecimal studentAthleticAnnualCap,
            BigDecimal householdAthleticSeasonCap,
            BigDecimal householdAthleticAnnualCap) {

        public DistrictSettings {
            drawerVarianceTolerance = money(drawerVarianceTolerance);
            defaultOpeningFloat = money(defaultOpeningFloat);
            nsfFeeAmount = money(nsfFeeAmount);
            highBalanceThreshold = money(highBalanceThreshold);
            studentAthleticAnnualCap = studentAthleticAnnualCap == null ? null : money(studentAthleticAnnualCap);
            householdAthleticSeasonCap = householdAthleticSeasonCap == null ? null : money(householdAthleticSeasonCap);
            householdAthleticAnnualCap = householdAthleticAnnualCap == null ? null : money(householdAthleticAnnualCap);
            neutralWaiverLabel = (neutralWaiverLabel == null || neutralWaiverLabel.isBlank())
                    ? "District Fee Adjustment" : neutralWaiverLabel.trim();
        }
    }

    public record UpdateDistrictSettingsRequest(
            String glAccountingBasis,
            String defaultCashGlFund11,
            String defaultCashGlFund29,
            String defaultArGlFund11,
            String defaultArGlFund29,
            String defaultGatewayFeeGl,
            BigDecimal drawerVarianceTolerance,
            BigDecimal defaultOpeningFloat,
            BigDecimal nsfFeeAmount,
            BigDecimal highBalanceThreshold,
            int overdueDaysThreshold,
            boolean allowPortalPartialPayments,
            String neutralWaiverLabel,
            BigDecimal studentAthleticAnnualCap,
            BigDecimal householdAthleticSeasonCap,
            BigDecimal householdAthleticAnnualCap) {}

    public record CatalogItem(
            long id,
            Long schoolId,
            String schoolName,
            String itemCode,
            String title,
            String feeCategory,
            BigDecimal defaultAmount,
            Long courseId,
            String courseLabel,
            Integer dropGraceDays,
            boolean waiverEligible,
            BigDecimal waiverTierAPct,
            BigDecimal waiverTierBPct,
            String fundCode,
            String functionCode,
            String objectCode,
            String programCode,
            String grantCode,
            String glRevenueAccount,
            String michiganFeeBasisNote,
            boolean active) {

        public CatalogItem {
            defaultAmount = money(defaultAmount);
            waiverTierAPct = money(waiverTierAPct);
            waiverTierBPct = money(waiverTierBPct);
        }

        public boolean hasMichiganCourseFeeAdvisory() {
            return "course_lab".equals(feeCategory);
        }
    }

    public record SaveCatalogItemRequest(
            Long schoolId,
            String itemCode,
            String title,
            String feeCategory,
            BigDecimal defaultAmount,
            Long courseId,
            Integer dropGraceDays,
            boolean waiverEligible,
            BigDecimal waiverTierAPct,
            BigDecimal waiverTierBPct,
            String fundCode,
            String functionCode,
            String objectCode,
            String programCode,
            String grantCode,
            String glRevenueAccount,
            String michiganFeeBasisNote) {}

    // ---- Student Accounts, Obligations & Ledger --------------------------------------------------------

    public record StudentAccountSummary(
            long accountId,
            long studentId,
            String sisId,
            String displayName,
            String gradeLevel,
            long schoolId,
            String schoolName,
            BigDecimal currentBalance,
            BigDecimal chargedThisYear,
            BigDecimal paidThisYear,
            BigDecimal adjustmentsThisYear,
            boolean checkPaymentBlocked,
            String capGroupOverrideKey,
            Instant lastActivityAt) {

        public StudentAccountSummary {
            currentBalance = money(currentBalance);
            chargedThisYear = money(chargedThisYear);
            paidThisYear = money(paidThisYear);
            adjustmentsThisYear = money(adjustmentsThisYear);
        }
    }

    public record StudentObligation(
            long id,
            long accountId,
            long studentId,
            String studentDisplayName,
            long schoolId,
            long schoolYearId,
            Long termId,
            long feeCatalogId,
            Long sectionId,
            Long athleticEnrollmentId,
            String description,
            String feeCategory,
            String fundCode,
            String glRevenueAccount,
            BigDecimal assessedAmount,
            BigDecimal paidAmount,
            BigDecimal waivedAmount,
            BigDecimal reversedAmount,
            BigDecimal remainingBalance,
            LocalDate dueOn,
            String assetTag,
            String itemReference,
            String status,
            Instant assessedAt) {

        public StudentObligation {
            assessedAmount = money(assessedAmount);
            paidAmount = money(paidAmount);
            waivedAmount = money(waivedAmount);
            reversedAmount = money(reversedAmount);
            remainingBalance = money(remainingBalance);
        }

        public BigDecimal paidAndAdjusted() {
            return money(paidAmount.add(waivedAmount).add(reversedAmount));
        }

        public boolean isLibraryFine() {
            return "library_textbook".equals(feeCategory);
        }

        public boolean isOpen() {
            return remainingBalance.signum() > 0 && ("open".equals(status) || "partially_paid".equals(status));
        }
    }

    public record LedgerTransaction(
            long id,
            long accountId,
            long studentId,
            long schoolId,
            long schoolYearId,
            String txnType,
            String subtypeCode,
            BigDecimal signedAmount,
            BigDecimal balanceAfter,
            String tenderType,
            String checkNumber,
            String terminalAuthRef,
            Long obligationId,
            Long receiptId,
            String receiptNumber,
            Long drawerId,
            Long reversesTxnId,
            String memo,
            String actorName,
            Instant postedAt) {

        public LedgerTransaction {
            signedAmount = money(signedAmount);
            balanceAfter = money(balanceAfter);
        }
    }

    public record AssessChargeRequest(
            long studentId,
            long feeCatalogId,
            BigDecimal overrideAmount,
            String descriptionOverride,
            LocalDate dueOn,
            Long termId,
            Long sectionId,
            String assetTag,
            String itemReference,
            String idempotencyKey,
            boolean skipAutoWaiver) {}

    public record AssessChargeResult(
            long obligationId,
            long chargeTxnId,
            Long autoAdjustmentTxnId,
            BigDecimal assessedAmount,
            BigDecimal adjustedAmount,
            BigDecimal remainingBalance,
            boolean duplicateSkipped) {}

    public record BatchAssessCourseResult(
            long catalogId,
            int assessedCount,
            int skippedExistingCount,
            int automaticAdjustmentsApplied,
            BigDecimal totalAssessedAmount) {}

    public record PostAdjustmentRequest(
            long studentId,
            Long obligationId,
            String txnType,
            String subtypeCode,
            BigDecimal amount,
            String memo,
            Long targetSiblingStudentId) {}

    // ---- Cashier, Household Checkout & Receipts --------------------------------------------------------

    public record HouseholdMemberBalance(
            long studentId,
            String sisId,
            String displayName,
            String gradeLevel,
            long schoolId,
            String schoolName,
            BigDecimal openBalance,
            boolean checkPaymentBlocked) {

        public HouseholdMemberBalance {
            openBalance = money(openBalance);
        }
    }

    public record HouseholdCheckoutContext(
            long primaryStudentId,
            String householdLabel,
            List<HouseholdMemberBalance> members,
            List<StudentObligation> openObligations,
            BigDecimal householdOpenTotal,
            boolean anyCheckPaymentBlocked) {

        public HouseholdCheckoutContext {
            members = members == null ? List.of() : List.copyOf(members);
            openObligations = openObligations == null ? List.of() : List.copyOf(openObligations);
            householdOpenTotal = money(householdOpenTotal);
        }
    }

    public record ObligationPaymentLine(long obligationId, BigDecimal amount) {
        public ObligationPaymentLine {
            amount = money(amount);
        }
    }

    public record TenderEntry(
            String tenderType,
            BigDecimal amount,
            BigDecimal cashTendered,
            BigDecimal changeDue,
            String checkNumber,
            String terminalAuthRef) {

        public TenderEntry {
            amount = money(amount);
            cashTendered = cashTendered == null ? null : money(cashTendered);
            changeDue = changeDue == null ? null : money(changeDue);
        }
    }

    public record CollectPaymentRequest(
            long drawerId,
            String payerName,
            Long payerGuardianId,
            String receiptNote,
            List<ObligationPaymentLine> allocations,
            List<TenderEntry> tenders) {}

    public record ReceiptSummary(
            long id,
            String receiptNumber,
            long schoolId,
            String schoolName,
            Long drawerId,
            String payerName,
            BigDecimal totalAmount,
            String tenderSummaryJson,
            String cashierName,
            String receiptNote,
            int reprintCount,
            String status,
            Instant issuedAt) {

        public ReceiptSummary {
            totalAmount = money(totalAmount);
        }
    }

    public record ReceiptLineItem(
            long studentId,
            String studentDisplayName,
            long obligationId,
            String description,
            String fundCode,
            BigDecimal paidAmount,
            BigDecimal remainingAfter) {

        public ReceiptLineItem {
            paidAmount = money(paidAmount);
            remainingAfter = money(remainingAfter);
        }
    }

    public record ReceiptDetail(
            ReceiptSummary header,
            List<TenderEntry> tenders,
            List<ReceiptLineItem> lines) {

        public ReceiptDetail {
            tenders = tenders == null ? List.of() : List.copyOf(tenders);
            lines = lines == null ? List.of() : List.copyOf(lines);
        }

        public boolean hasCheckTender() {
            return tenders.stream().anyMatch(t -> "check".equals(t.tenderType()));
        }
    }

    public record NsfReversalResult(
            long receiptId,
            int reversedTransactionCount,
            BigDecimal reversedTotal,
            Long returnedCheckFeeObligationId,
            boolean checkBlockedApplied) {}

    // ---- Blind Cash Drawer Closeout & Dual-Control Verification ----------------------------------------

    /**
     * Open drawer banner &amp; blind count model.
     *
     * <p>STRICTLY omits expected cash, expected check, expected card terminal, and running collected
     * totals so the blind closeout DOM can never leak expected amounts prior to submission.
     */
    public record BlindOpenDrawer(
            long id,
            long schoolId,
            String schoolName,
            String terminalLabel,
            LocalDate businessDate,
            long cashierUserId,
            String cashierName,
            Instant openedAt,
            BigDecimal openingFloat,
            int receiptsToday,
            int voidsToday,
            int householdsServedToday) {

        public BlindOpenDrawer {
            openingFloat = money(openingFloat);
        }
    }

    public record OpenDrawerRequest(
            long schoolId,
            String terminalLabel,
            BigDecimal openingFloat) {}

    public record BlindCountSubmission(
            int count100,
            int count50,
            int count20,
            int count10,
            int count5,
            int count1,
            int countQuarter,
            int countDime,
            int countNickel,
            int countPenny,
            int countedCheckQty,
            BigDecimal countedCheck,
            BigDecimal countedCardTerminal,
            String varianceExplanation) {

        public BigDecimal computedCashTotal() {
            BigDecimal total = ZERO;
            total = total.add(BigDecimal.valueOf(count100).multiply(new BigDecimal("100.00")));
            total = total.add(BigDecimal.valueOf(count50).multiply(new BigDecimal("50.00")));
            total = total.add(BigDecimal.valueOf(count20).multiply(new BigDecimal("20.00")));
            total = total.add(BigDecimal.valueOf(count10).multiply(new BigDecimal("10.00")));
            total = total.add(BigDecimal.valueOf(count5).multiply(new BigDecimal("5.00")));
            total = total.add(BigDecimal.valueOf(count1).multiply(new BigDecimal("1.00")));
            total = total.add(BigDecimal.valueOf(countQuarter).multiply(new BigDecimal("0.25")));
            total = total.add(BigDecimal.valueOf(countDime).multiply(new BigDecimal("0.10")));
            total = total.add(BigDecimal.valueOf(countNickel).multiply(new BigDecimal("0.05")));
            total = total.add(BigDecimal.valueOf(countPenny).multiply(new BigDecimal("0.01")));
            return money(total);
        }
    }

    public record DrawerCloseoutDetail(
            long id,
            long schoolId,
            String schoolName,
            String terminalLabel,
            LocalDate businessDate,
            long cashierUserId,
            String cashierName,
            Instant openedAt,
            Instant closedAt,
            BigDecimal openingFloat,
            BigDecimal countedCash,
            BigDecimal countedCheck,
            Integer countedCheckQty,
            BigDecimal countedCardTerminal,
            Map<String, Integer> denominations,
            BigDecimal expectedCash,
            BigDecimal expectedCheck,
            BigDecimal expectedCardTerminal,
            BigDecimal cashVariance,
            BigDecimal checkVariance,
            BigDecimal cardTerminalVariance,
            Map<String, BigDecimal> fundSplit,
            String varianceExplanation,
            String status,
            Long verifiedByUserId,
            String verifiedByName,
            Instant verifiedAt,
            String bankDepositBagRef,
            LocalDate depositedOn) {

        public DrawerCloseoutDetail {
            openingFloat = money(openingFloat);
            denominations = denominations == null ? Map.of() : Map.copyOf(denominations);
            fundSplit = fundSplit == null ? Map.of() : Map.copyOf(fundSplit);
        }

        public BigDecimal depositTotal() {
            BigDecimal cashDeposit = countedCash == null ? ZERO : countedCash.subtract(openingFloat).max(ZERO);
            BigDecimal checks = countedCheck == null ? ZERO : countedCheck;
            return money(cashDeposit.add(checks));
        }

        public boolean hasCheckOrCardMismatch() {
            boolean chk = checkVariance != null && checkVariance.signum() != 0;
            boolean card = cardTerminalVariance != null && cardTerminalVariance.signum() != 0;
            return chk || card;
        }
    }

    public record VerifyDrawerRequest(
            String bankDepositBagRef,
            LocalDate depositedOn) {}

    // ---- Athletics & Stigma-Free Clearance Roster ------------------------------------------------------

    public record AthleticSeason(
            long id,
            long schoolYearId,
            Long schoolId,
            String schoolName,
            String seasonCode,
            String displayName,
            LocalDate startsOn,
            LocalDate endsOn,
            LocalDate withdrawalRefundCutoffOn,
            BigDecimal householdSeasonCapOverride,
            boolean active) {}

    public record CreateAthleticSeasonRequest(
            Long schoolId,
            String seasonCode,
            String displayName,
            LocalDate startsOn,
            LocalDate endsOn,
            LocalDate withdrawalRefundCutoffOn,
            BigDecimal householdSeasonCapOverride) {}

    public record AthleticProgram(
            long id,
            long seasonId,
            String seasonDisplayName,
            String seasonCode,
            long schoolId,
            String schoolName,
            String sportName,
            String levelCode,
            long feeCatalogId,
            String feeTitle,
            BigDecimal feeAmount,
            Long coachUserId,
            boolean requiresClearance,
            boolean active,
            int activeRosterCount,
            int clearedCount,
            int pendingCount) {

        public AthleticProgram {
            feeAmount = money(feeAmount);
        }
    }

    public record CreateAthleticProgramRequest(
            long seasonId,
            long schoolId,
            String sportName,
            String levelCode,
            long feeCatalogId,
            Long coachUserId,
            boolean requiresClearance) {}

    /**
     * Stigma-free 4-column clearance roster row.
     *
     * <p>STRICTLY carries student identity, grade, roster status, and boolean {@code cleared} ONLY.
     * Zero dollar amounts, zero payment tenders, zero waiver or family-cap flags.
     */
    public record AthleticClearanceRow(
            long enrollmentId,
            long studentId,
            String sisId,
            String studentDisplayName,
            String gradeLevel,
            String rosterStatus,
            boolean cleared) {

        public String clearanceLabel() {
            return cleared ? "Cleared" : "Pending";
        }
    }

    public record AthleticProgramClearanceView(
            long programId,
            String seasonDisplayName,
            String sportName,
            String levelCode,
            long schoolId,
            String schoolName,
            int onRosterCount,
            int clearedCount,
            int pendingCount,
            List<AthleticClearanceRow> rows) {

        public AthleticProgramClearanceView {
            rows = rows == null ? List.of() : List.copyOf(rows);
        }
    }

    public record EnrollAthleteResult(
            long enrollmentId,
            long obligationId,
            BigDecimal sportFee,
            BigDecimal familyCapAdjustment,
            BigDecimal automaticAdjustment,
            BigDecimal billableBalance,
            boolean clearedImmediately) {}

    // ---- Tier-3 Confidential Waivers -------------------------------------------------------------------

    public record ConfidentialWaiverEntitlement(
            long id,
            long studentId,
            String sisId,
            String studentDisplayName,
            long schoolYearId,
            String waiverTier,
            String basisCategory,
            LocalDate effectiveFrom,
            LocalDate effectiveTo,
            boolean active,
            String decryptedNotes,
            String kekVersion,
            String grantedByName) {}

    public record CreateWaiverEntitlementRequest(
            long studentId,
            String waiverTier,
            String basisCategory,
            LocalDate effectiveFrom,
            LocalDate effectiveTo,
            String notesPlaintext) {}

    public record ConfidentialWaiverRequest(
            long id,
            String requestNumber,
            long studentId,
            String sisId,
            String studentDisplayName,
            long schoolId,
            String schoolName,
            long schoolYearId,
            String submissionChannel,
            List<Long> obligationIds,
            String decryptedEvidence,
            String kekVersion,
            String status,
            BigDecimal approvedPct,
            String reviewedByName,
            Instant reviewedAt,
            String guardianResponseNote,
            Instant submittedAt) {

        public ConfidentialWaiverRequest {
            obligationIds = obligationIds == null ? List.of() : List.copyOf(obligationIds);
        }
    }

    public record CreateWaiverRequest(
            long studentId,
            String submissionChannel,
            List<Long> obligationIds,
            String evidencePlaintext) {}

    public record ReviewWaiverRequest(
            String decision,
            BigDecimal approvedPct,
            String guardianResponseNote) {}

    // ---- MPSAM GL Export -------------------------------------------------------------------------------

    public record GlSummaryRow(
            String fundCode,
            String functionCode,
            String objectCode,
            String schoolEemCode,
            String glAccountString,
            boolean exported,
            int lineCount,
            BigDecimal totalDebits,
            BigDecimal totalCredits) {

        public GlSummaryRow {
            totalDebits = money(totalDebits);
            totalCredits = money(totalCredits);
        }
    }

    public record GlExportBatchSummary(
            long id,
            String batchNumber,
            long schoolYearId,
            Long schoolId,
            String schoolName,
            String exportFormat,
            LocalDate periodStart,
            LocalDate periodEnd,
            int lineCount,
            BigDecimal totalDebits,
            BigDecimal totalCredits,
            String sha256Hex,
            String exportedByName,
            Instant exportedAt) {

        public GlExportBatchSummary {
            totalDebits = money(totalDebits);
            totalCredits = money(totalCredits);
        }
    }

    public record GlExportResult(
            GlExportBatchSummary batch,
            byte[] csvBytes,
            String filename) {}

    // ---- Read-Only Parent/Student Portal Summary (FERPA Age-18 Gated) ----------------------------------

    public record PortalStudentFeeSummary(
            boolean moduleEnabled,
            boolean allowed,
            String accessStatus,
            long studentId,
            String sisId,
            String studentDisplayName,
            String gradeLevel,
            String schoolName,
            BigDecimal currentBalance,
            List<StudentObligation> openObligations,
            List<LedgerTransaction> recentTransactions,
            List<ReceiptSummary> receipts) {

        public PortalStudentFeeSummary {
            currentBalance = money(currentBalance);
            openObligations = openObligations == null ? List.of() : List.copyOf(openObligations);
            recentTransactions = recentTransactions == null ? List.of() : List.copyOf(recentTransactions);
            receipts = receipts == null ? List.of() : List.copyOf(receipts);
        }

        public static PortalStudentFeeSummary denied(boolean moduleEnabled, long studentId, String accessStatus) {
            return new PortalStudentFeeSummary(
                    moduleEnabled, false, Objects.requireNonNullElse(accessStatus, "DENIED"),
                    studentId, "", "", "", "", ZERO, List.of(), List.of(), List.of());
        }
    }

    public record PortalHouseholdFeeSummary(
            boolean moduleEnabled,
            BigDecimal totalBalance,
            List<PortalStudentFeeSummary> students,
            int excludedAge18Count) {

        public PortalHouseholdFeeSummary {
            totalBalance = money(totalBalance);
            students = students == null ? List.of() : List.copyOf(students);
        }
    }
}
