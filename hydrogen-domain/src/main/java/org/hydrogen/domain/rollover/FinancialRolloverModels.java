package org.hydrogen.domain.rollover;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Objects;

/**
 * Immutable domain models, constants, and exact-money helpers for Bulk Fee &amp; Cafeteria
 * Balance Rollover ({@code V092}).
 *
 * <p>All monetary figures use exact {@code long} cents and {@link BigDecimal} (scale 2,
 * {@link RoundingMode#HALF_UP}); zero floating-point types appear anywhere in this module.
 * Fund 11/29 ({@code fees}) and Fund 25 ({@code cafeteria}) are strictly isolated at every layer.
 */
public final class FinancialRolloverModels {

    public static final String PERM_FINANCIAL_ROLLOVER = "rollover.financial";

    public static final String SCOPE_BOTH = "both";
    public static final String SCOPE_FEES = "fees";
    public static final String SCOPE_CAFETERIA = "cafeteria";

    public static final String DOMAIN_FEES = "fees";
    public static final String DOMAIN_CAFETERIA = "cafeteria";

    public static final String FUND_GENERAL = "11";
    public static final String FUND_ACTIVITY = "29";
    public static final String FUND_FOOD_SERVICE = "25";

    public static final String STATUS_PREVIEW = "preview";
    public static final String STATUS_EXECUTED = "executed";

    public static final String PROG_RETURNING = "returning";
    public static final String PROG_GRADUATING = "graduating";
    public static final String PROG_WITHDRAWN = "withdrawn";

    public static final String DISP_CARRY_FORWARD = "carry_forward";
    public static final String DISP_PENDING_REFUND = "pending_refund";
    public static final String DISP_SIBLING_TRANSFER = "sibling_transfer";
    public static final String DISP_WRITE_OFF = "write_off";
    public static final String DISP_SETTLED = "settled";

    public static final BigDecimal ZERO = new BigDecimal("0.00");

    private FinancialRolloverModels() {}

    public static BigDecimal money(BigDecimal value) {
        if (value == null) {
            return ZERO;
        }
        return value.setScale(2, RoundingMode.HALF_UP);
    }

    public static BigDecimal centsToDollars(long cents) {
        return BigDecimal.valueOf(cents, 2);
    }

    public static long dollarsToCents(BigDecimal dollars) {
        if (dollars == null) {
            return 0L;
        }
        return dollars.setScale(2, RoundingMode.HALF_UP)
                .movePointRight(2)
                .longValueExact();
    }

    public static String formatCentsUsd(long cents) {
        BigDecimal dollars = centsToDollars(cents);
        if (dollars.signum() < 0) {
            return "-$" + dollars.abs().toPlainString();
        }
        return "$" + dollars.toPlainString();
    }

    public static String formatDollarsUsd(BigDecimal dollars) {
        BigDecimal scaled = money(dollars);
        if (scaled.signum() < 0) {
            return "-$" + scaled.abs().toPlainString();
        }
        return "$" + scaled.toPlainString();
    }

    /** Request to calculate and store a read-only dry-run financial rollover preview. */
    public record PreviewRolloverRequest(
            long sourceSchoolYearId,
            long targetSchoolYearId,
            String scope,
            Long enrollmentRolloverRunId) {

        public PreviewRolloverRequest(long sourceSchoolYearId, long targetSchoolYearId, String scope) {
            this(sourceSchoolYearId, targetSchoolYearId, scope, null);
        }
    }

    /**
     * Request to resolve one graduating/withdrawn balance closeout item via immutable ledger entries.
     *
     * <p>{@code disposition} must be {@code settled} (or {@code refund}), {@code sibling_transfer}
     * (strictly within the same fund: Fund 11/29 -> Fund 11/29 or Fund 25 -> Fund 25), or
     * {@code write_off}.
     */
    public record ResolveGraduatingItemRequest(
            String disposition,
            Long targetSiblingStudentId,
            String resolutionNote) {

        public ResolveGraduatingItemRequest(String disposition, String resolutionNote) {
            this(disposition, null, resolutionNote);
        }
    }

    public record SchoolYearOption(
            long id,
            String name,
            LocalDate startsOn,
            LocalDate endsOn,
            boolean current) {}

    public record EnrollmentRolloverRunOption(
            long id,
            long sourceSchoolYearId,
            String sourceYearName,
            long targetSchoolYearId,
            String targetYearName,
            String status,
            int totalStudents) {}

    public record EligibleSiblingOption(
            long studentId,
            String sisId,
            String displayName,
            String gradeLevel,
            long schoolId,
            String schoolName) {}

    public record FundBreakdownSummary(
            long fund11CarryForwardCents,
            long fund29CarryForwardCents,
            long fund25CarryForwardCents,
            int feesItemCount,
            int cafeteriaItemCount,
            int returningCount,
            int graduatingCount,
            int withdrawnCount) {

        public static FundBreakdownSummary empty() {
            return new FundBreakdownSummary(0L, 0L, 0L, 0, 0, 0, 0, 0);
        }
    }

    public record RolloverRunSummary(
            long id,
            long sourceSchoolYearId,
            String sourceYearName,
            long targetSchoolYearId,
            String targetYearName,
            Long enrollmentRolloverRunId,
            String scope,
            String status,
            int totalItems,
            int carryForwardCount,
            int graduatingQueueCount,
            long feeCarryForwardCents,
            long cafeteriaCarryForwardCents,
            long graduatingCreditCents,
            long graduatingDebitCents,
            FundBreakdownSummary breakdown,
            Long createdByUserId,
            Long executedByUserId,
            Instant executedAt,
            Instant createdAt) {

        public RolloverRunSummary {
            breakdown = breakdown == null ? FundBreakdownSummary.empty() : breakdown;
        }

        public boolean isPreview() {
            return STATUS_PREVIEW.equalsIgnoreCase(status);
        }

        public boolean isExecuted() {
            return STATUS_EXECUTED.equalsIgnoreCase(status);
        }
    }

    public record RolloverItemView(
            long id,
            long rolloverRunId,
            long studentId,
            String sisId,
            String studentName,
            String gradeLevel,
            Long schoolId,
            String schoolName,
            String ledgerDomain,
            String fundCode,
            long openingBalanceCents,
            BigDecimal openingBalanceDollars,
            String studentProgression,
            String disposition,
            Long targetSiblingStudentId,
            String targetSiblingName,
            Long feeLedgerTxnId,
            Long cafeteriaLedgerTxnId,
            String idempotencyKey,
            String resolutionNote,
            Long resolvedByUserId,
            Instant resolvedAt,
            List<EligibleSiblingOption> eligibleSiblings) {

        public RolloverItemView {
            openingBalanceDollars = money(openingBalanceDollars);
            eligibleSiblings = eligibleSiblings == null ? List.of() : List.copyOf(eligibleSiblings);
        }

        /**
         * True when the student holds a refundable/transferable credit balance in this domain.
         * Cafeteria (Fund 25) stores prepaid credit as positive cents; Fees (Fund 11/29) stores
         * overpayments/credits as negative cents.
         */
        public boolean isStudentCredit() {
            if (DOMAIN_CAFETERIA.equalsIgnoreCase(ledgerDomain)) {
                return openingBalanceCents > 0L;
            }
            return openingBalanceCents < 0L;
        }

        /**
         * True when the student owes an unpaid balance in this domain.
         * Cafeteria (Fund 25) stores unpaid meal debt as negative cents; Fees (Fund 11/29) stores
         * unpaid obligations as positive cents.
         */
        public boolean isStudentDebt() {
            if (DOMAIN_CAFETERIA.equalsIgnoreCase(ledgerDomain)) {
                return openingBalanceCents < 0L;
            }
            return openingBalanceCents > 0L;
        }

        public long absBalanceCents() {
            return Math.abs(openingBalanceCents);
        }

        public boolean isResolved() {
            return resolvedAt != null;
        }

        public boolean isGraduatingOrWithdrawn() {
            return PROG_GRADUATING.equalsIgnoreCase(studentProgression)
                    || PROG_WITHDRAWN.equalsIgnoreCase(studentProgression);
        }

        public String balanceDirectionLabel() {
            if (isStudentCredit()) {
                return "Credit";
            }
            if (isStudentDebt()) {
                return "Owed";
            }
            return "Zero";
        }

        public String fundLabel() {
            if (FUND_FOOD_SERVICE.equals(fundCode)) {
                return "Fund 25 (Food Service)";
            }
            if (FUND_ACTIVITY.equals(fundCode)) {
                return "Fund 29 (Student Activity)";
            }
            return "Fund 11 (General Fees)";
        }

        public String domainLabel() {
            return DOMAIN_CAFETERIA.equalsIgnoreCase(ledgerDomain) ? "Cafeteria" : "Fees";
        }
    }

    public record RolloverRunDetail(
            RolloverRunSummary run,
            List<RolloverItemView> items,
            boolean alreadyExecuted) {

        public RolloverRunDetail {
            Objects.requireNonNull(run, "run");
            items = items == null ? List.of() : List.copyOf(items);
        }
    }

    public record RolloverDashboard(
            List<SchoolYearOption> schoolYears,
            List<EnrollmentRolloverRunOption> enrollmentRuns,
            List<RolloverRunSummary> recentRuns,
            boolean districtWide) {

        public RolloverDashboard {
            schoolYears = schoolYears == null ? List.of() : List.copyOf(schoolYears);
            enrollmentRuns = enrollmentRuns == null ? List.of() : List.copyOf(enrollmentRuns);
            recentRuns = recentRuns == null ? List.of() : List.copyOf(recentRuns);
        }
    }
}
