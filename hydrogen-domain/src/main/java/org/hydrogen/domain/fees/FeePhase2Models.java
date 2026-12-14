package org.hydrogen.domain.fees;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.hydrogen.domain.fees.FeeModels.LedgerTransaction;
import org.hydrogen.domain.fees.FeeModels.ObligationPaymentLine;
import org.hydrogen.domain.fees.FeeModels.ReceiptSummary;

/**
 * Immutable Phase 2 domain models and request DTOs for Fees &amp; Student Accounts:
 * online payment gateway profiles, settlement reconciliation CSV import, FERPA Age-18-gated
 * multi-child Portal checkout, stateless webhook settlement, Portal confidential waiver requests,
 * and multilingual ({@code en}/{@code es}/{@code ar}/{@code bn}) balance reminders.
 *
 * <p>All monetary amounts use exact {@link BigDecimal} with scale 2 ({@link RoundingMode#HALF_UP}).
 * Merchant credentials are strictly write-only and NEVER appear on any view record.
 */
public final class FeePhase2Models {

    private FeePhase2Models() {}

    // ---- Payment Gateway Configuration & Settlement Reconciliation -------------------------------------

    public record GatewayProfileView(
            long id,
            String providerKey,
            String displayName,
            String fundScope,
            String mode,
            boolean hasCredentials,
            boolean spiAdapterAvailable,
            BigDecimal convenienceFeeFlat,
            int convenienceFeeBps,
            String feePaidBy,
            BigDecimal minPaymentAmount,
            boolean active,
            Instant updatedAt) {

        public GatewayProfileView {
            convenienceFeeFlat = FeeModels.money(convenienceFeeFlat);
            minPaymentAmount = FeeModels.money(minPaymentAmount);
        }

        public String providerLabel() {
            return switch (providerKey == null ? "" : providerKey) {
                case "revtrak-hosted" -> "RevTrak";
                case "stripe-checkout" -> "Stripe Checkout";
                case "efunds-hosted" -> "eFunds for Schools";
                case "payschools-hosted" -> "PaySchools";
                default -> providerKey == null ? "" : providerKey;
            };
        }

        public String fundScopeLabel() {
            return switch (fundScope == null ? "all" : fundScope) {
                case "fund_11" -> "Fund 11 General";
                case "fund_29" -> "Fund 29 Student activity";
                default -> "All funds";
            };
        }

        public String convenienceFeeSummary() {
            if (!"guardian".equals(feePaidBy)) {
                return "District absorbed";
            }
            BigDecimal pct = BigDecimal.valueOf(convenienceFeeBps)
                    .divide(new BigDecimal("100"), 2, RoundingMode.HALF_UP);
            return FeeModels.formatUsd(convenienceFeeFlat) + " + " + pct.toPlainString() + "%";
        }
    }

    public record SaveGatewayProfileRequest(
            Long id,
            String providerKey,
            String displayName,
            String fundScope,
            String mode,
            Map<String, String> credentials,
            BigDecimal convenienceFeeFlat,
            int convenienceFeeBps,
            String feePaidBy,
            BigDecimal minPaymentAmount,
            boolean active) {

        public SaveGatewayProfileRequest {
            credentials = credentials == null ? Map.of() : Map.copyOf(credentials);
        }
    }

    public record GatewayDashboardMetrics(
            int activeGatewayCount,
            boolean anyLiveGateway,
            BigDecimal onlineSettled30d,
            int openDisputeCount) {

        public GatewayDashboardMetrics {
            onlineSettled30d = FeeModels.money(onlineSettled30d);
        }
    }

    public record SettlementImportRow(
            int lineNumber,
            String externalPaymentRef,
            String intentUuid,
            String sisId,
            Long studentId,
            String studentDisplayName,
            Long obligationId,
            BigDecimal grossAmount,
            BigDecimal gatewayFeeAmount,
            BigDecimal netAmount,
            LocalDate settledDate,
            String status,
            String message) {

        public SettlementImportRow {
            grossAmount = FeeModels.money(grossAmount);
            gatewayFeeAmount = FeeModels.money(gatewayFeeAmount);
            netAmount = FeeModels.money(netAmount);
        }
    }

    public record SettlementImportPreview(
            long gatewayId,
            String gatewayDisplayName,
            int matchedCount,
            int alreadySettledCount,
            int unmatchedCount,
            BigDecimal totalGrossAmount,
            BigDecimal totalGatewayFeeAmount,
            BigDecimal totalNetDepositAmount,
            List<SettlementImportRow> rows) {

        public SettlementImportPreview {
            totalGrossAmount = FeeModels.money(totalGrossAmount);
            totalGatewayFeeAmount = FeeModels.money(totalGatewayFeeAmount);
            totalNetDepositAmount = FeeModels.money(totalNetDepositAmount);
            rows = rows == null ? List.of() : List.copyOf(rows);
        }
    }

    public record SettlementImportResult(
            long gatewayId,
            int settledCount,
            int skippedAlreadySettledCount,
            int skippedUnmatchedCount,
            BigDecimal totalSettledAmount,
            List<Long> createdReceiptIds) {

        public SettlementImportResult {
            totalSettledAmount = FeeModels.money(totalSettledAmount);
            createdReceiptIds = createdReceiptIds == null ? List.of() : List.copyOf(createdReceiptIds);
        }
    }

    // ---- Parent & Student Portal Multi-Child Online Checkout & Waiver Status ---------------------------

    public record PortalObligationItem(
            long obligationId,
            long studentId,
            String description,
            String feeCategory,
            String fundCode,
            BigDecimal remainingBalance,
            LocalDate dueOn,
            boolean waiverEligible,
            String status) {

        public PortalObligationItem {
            remainingBalance = FeeModels.money(remainingBalance);
        }
    }

    public record PortalChildBalance(
            long studentId,
            String sisId,
            String studentDisplayName,
            String gradeLevel,
            String schoolName,
            BigDecimal currentBalance,
            BigDecimal paidThisYear,
            List<PortalObligationItem> openObligations,
            List<LedgerTransaction> recentTransactions,
            List<ReceiptSummary> receipts) {

        public PortalChildBalance {
            currentBalance = FeeModels.money(currentBalance);
            paidThisYear = FeeModels.money(paidThisYear);
            openObligations = openObligations == null ? List.of() : List.copyOf(openObligations);
            recentTransactions = recentTransactions == null ? List.of() : List.copyOf(recentTransactions);
            receipts = receipts == null ? List.of() : List.copyOf(receipts);
        }

        public boolean hasOpenObligationsForFund(String fundScope) {
            for (PortalObligationItem ob : openObligations) {
                if (matchesFundScope(fundScope, ob.fundCode())) {
                    return true;
                }
            }
            return false;
        }

        public List<PortalObligationItem> openObligationsForFund(String fundScope) {
            return openObligations.stream()
                    .filter(ob -> matchesFundScope(fundScope, ob.fundCode()))
                    .toList();
        }

        public List<PortalObligationItem> waiverEligibleObligations() {
            return openObligations.stream()
                    .filter(PortalObligationItem::waiverEligible)
                    .toList();
        }

        private static boolean matchesFundScope(String fundScope, String fundCode) {
            if (fundScope == null || "all".equals(fundScope)) {
                return true;
            }
            if ("fund_11".equals(fundScope)) {
                return "11".equals(fundCode);
            }
            if ("fund_29".equals(fundScope)) {
                return "29".equals(fundCode);
            }
            return false;
        }
    }

    /** Neutral portal status row for a guardian/student waiver request (never exposes encrypted evidence). */
    public record PortalWaiverRequestSummary(
            long id,
            String requestNumber,
            long studentId,
            String studentDisplayName,
            String status,
            Instant submittedAt,
            String guardianResponseNote) {

        public String statusLabel() {
            return switch (status == null ? "pending" : status) {
                case "approved_full", "approved_partial" -> "Approved";
                case "denied" -> "Not approved";
                case "withdrawn" -> "Withdrawn";
                default -> "Pending review";
            };
        }
    }

    public record PortalFeesWorkspace(
            boolean moduleEnabled,
            boolean hasPortalAccess,
            String viewerRole,
            String viewerDisplayName,
            BigDecimal totalBalanceDue,
            int childrenWithOpenItems,
            BigDecimal totalPaidThisYear,
            int excludedAge18Count,
            boolean allowPartialPayments,
            List<PortalChildBalance> children,
            List<GatewayProfileView> activeGateways,
            List<PortalWaiverRequestSummary> waiverRequests) {

        public PortalFeesWorkspace {
            totalBalanceDue = FeeModels.money(totalBalanceDue);
            totalPaidThisYear = FeeModels.money(totalPaidThisYear);
            children = children == null ? List.of() : List.copyOf(children);
            activeGateways = activeGateways == null ? List.of() : List.copyOf(activeGateways);
            waiverRequests = waiverRequests == null ? List.of() : List.copyOf(waiverRequests);
        }

        public static PortalFeesWorkspace disabled() {
            return new PortalFeesWorkspace(
                    false, false, "NONE", "", FeeModels.ZERO, 0, FeeModels.ZERO, 0,
                    true, List.of(), List.of(), List.of());
        }

        public boolean hasSplitFundGateways() {
            return activeGateways.size() > 1
                    && activeGateways.stream().noneMatch(g -> "all".equals(g.fundScope()));
        }

        public boolean hasAnyOpenObligationsForGateway(GatewayProfileView gw) {
            if (gw == null) return false;
            return children.stream().anyMatch(c -> c.hasOpenObligationsForFund(gw.fundScope()));
        }
    }

    public record OnlineCheckoutRequest(
            long gatewayId,
            List<ObligationPaymentLine> allocations,
            String baseUrl) {

        public OnlineCheckoutRequest {
            allocations = allocations == null ? List.of() : List.copyOf(allocations);
        }
    }

    public record OnlineCheckoutSessionResult(
            long intentId,
            String intentUuid,
            long gatewayId,
            String providerKey,
            String gatewayDisplayName,
            String providerSessionId,
            String redirectUrl,
            BigDecimal subtotalAmount,
            BigDecimal convenienceFeeAmount,
            BigDecimal totalChargedAmount,
            String feePaidBy,
            boolean simulatorMode) {

        public OnlineCheckoutSessionResult {
            subtotalAmount = FeeModels.money(subtotalAmount);
            convenienceFeeAmount = FeeModels.money(convenienceFeeAmount);
            totalChargedAmount = FeeModels.money(totalChargedAmount);
        }
    }

    public record SimulatorLineItem(
            long studentId,
            String studentDisplayName,
            long obligationId,
            String description,
            String fundCode,
            BigDecimal amount) {

        public SimulatorLineItem {
            amount = FeeModels.money(amount);
        }
    }

    public record SimulatorCheckoutView(
            long intentId,
            String intentUuid,
            String providerKey,
            String gatewayDisplayName,
            String mode,
            String status,
            BigDecimal subtotalAmount,
            BigDecimal convenienceFeeAmount,
            BigDecimal totalChargedAmount,
            String feePaidBy,
            List<SimulatorLineItem> items) {

        public SimulatorCheckoutView {
            subtotalAmount = FeeModels.money(subtotalAmount);
            convenienceFeeAmount = FeeModels.money(convenienceFeeAmount);
            totalChargedAmount = FeeModels.money(totalChargedAmount);
            items = items == null ? List.of() : List.copyOf(items);
        }
    }

    public record WebhookSettlementResult(
            boolean accepted,
            boolean duplicateIgnored,
            String providerKey,
            String providerEventId,
            String eventType,
            String intentUuid,
            Long receiptId,
            String receiptNumber,
            BigDecimal settledAmount,
            String message) {

        public WebhookSettlementResult {
            settledAmount = FeeModels.money(settledAmount);
        }
    }

    // ---- Multilingual Balance Reminders ----------------------------------------------------------------

    public record ReminderFilter(
            Long schoolId,
            BigDecimal minBalance,
            int minDaysOverdue,
            String channelMode,
            boolean includeAdultStudentEmail) {

        public ReminderFilter {
            minBalance = minBalance == null ? new BigDecimal("0.01") : FeeModels.money(minBalance);
            if (minBalance.signum() <= 0) {
                minBalance = new BigDecimal("0.01");
            }
            if (minDaysOverdue < 0) {
                minDaysOverdue = 0;
            }
            channelMode = (channelMode == null || channelMode.isBlank()) ? "both" : channelMode.trim().toLowerCase();
        }
    }

    public record ReminderRecipientStatus(
            long studentId,
            String sisId,
            String studentDisplayName,
            String studentFirstName,
            String gradeLevel,
            long schoolId,
            String schoolName,
            BigDecimal openBalance,
            Long guardianId,
            String recipientKind,
            String languageCode,
            String channel,
            String destination,
            String status,
            String reasonCode,
            String renderedBody) {

        public ReminderRecipientStatus {
            openBalance = FeeModels.money(openBalance);
            Objects.requireNonNull(languageCode, "languageCode");
            Objects.requireNonNull(status, "status");
        }

        public String statusLabel() {
            return switch (status) {
                case "will_send", "queued" -> "Will send";
                case "suppressed_ferpa_age_18" -> "Suppressed · Age 18";
                case "suppressed_no_contact" -> "Suppressed · No contact";
                case "suppressed_opt_out" -> "Suppressed · SMS opt-out";
                case "suppressed_quiet_hours" -> "Deferred · Quiet hours";
                default -> "Skipped · No destination";
            };
        }
    }

    public record BalanceReminderPreview(
            boolean quietHoursActive,
            String quietHoursNextAllowedLabel,
            int eligibleRecipientCount,
            int suppressedNoContactOrOptOutCount,
            int suppressedFerpaAge18Count,
            int languageCount,
            Map<String, String> samplePreviewsByLanguage,
            List<ReminderRecipientStatus> recipients) {

        public BalanceReminderPreview {
            samplePreviewsByLanguage = samplePreviewsByLanguage == null ? Map.of() : Map.copyOf(samplePreviewsByLanguage);
            recipients = recipients == null ? List.of() : List.copyOf(recipients);
        }
    }

    public record ReminderBatchResult(
            long broadcastId,
            int queuedCount,
            int suppressedFerpaAge18Count,
            int suppressedOptOutCount,
            int suppressedQuietHoursCount,
            int skippedNoDestinationCount,
            List<ReminderRecipientStatus> deliveries) {

        public ReminderBatchResult {
            deliveries = deliveries == null ? List.of() : List.copyOf(deliveries);
        }
    }
}
