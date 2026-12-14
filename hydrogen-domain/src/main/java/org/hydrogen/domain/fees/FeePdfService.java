package org.hydrogen.domain.fees;

import java.math.BigDecimal;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import javax.sql.DataSource;
import org.hydrogen.db.audit.ActorContextConnection;
import org.hydrogen.documents.DistrictHeader;
import org.hydrogen.documents.PdfDocumentRenderer;
import org.hydrogen.documents.TabularReportDocument;
import org.hydrogen.domain.fees.FeeModels.*;
import org.hydrogen.domain.portals.PortalAccessService;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Zero-egress offline PDF generator for Fees, Fines, Athletics &amp; Student Accounts rendered directly
 * through {@link PdfDocumentRenderer} ({@code LiberationSans-Regular.ttf}):
 * <ol>
 *   <li>Payment Receipt PDF (original + {@code REPRINT} watermark on reprints, zero FRPL strings);</li>
 *   <li>Student / Household Account Statement PDF (neutral adjustments, ending balance);</li>
 *   <li>Blind Cash Drawer Closeout &amp; Bank Deposit Slip PDF (denominations, Over/Short variance,
 *       MPSAM Fund 11 / Fund 29 split, dual Cashier + Verifier signature block).</li>
 * </ol>
 */
public class FeePdfService {

    private static final DateTimeFormatter TS_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")
            .withZone(PortalAccessService.DISTRICT_ZONE);

    private final FeeAccessService access;
    private final FeeLedgerService ledger;
    private final FeeCashierService cashier;
    private final PortalAccessService portalAccess;
    private final PdfDocumentRenderer pdfRenderer;

    public FeePdfService(
            FeeAccessService access,
            FeeLedgerService ledger,
            FeeCashierService cashier,
            PortalAccessService portalAccess,
            PdfDocumentRenderer pdfRenderer) {
        this.access = Objects.requireNonNull(access, "access");
        this.ledger = Objects.requireNonNull(ledger, "ledger");
        this.cashier = Objects.requireNonNull(cashier, "cashier");
        this.portalAccess = Objects.requireNonNull(portalAccess, "portalAccess");
        this.pdfRenderer = Objects.requireNonNull(pdfRenderer, "pdfRenderer");
    }

    // ---- 1. Payment Receipt PDF (with REPRINT watermark on subsequent prints) --------------------------

    public byte[] renderReceiptPdf(
            DataSource ds, long actorUserId, String districtName, long receiptId, boolean incrementReprint) {
        TabularReportDocument doc = buildReceiptDocument(ds, actorUserId, districtName, receiptId, incrementReprint);
        return pdfRenderer.renderTabularReport(doc);
    }

    public TabularReportDocument buildReceiptDocument(
            DataSource ds, long actorUserId, String districtName, long receiptId, boolean incrementReprint) {
        Objects.requireNonNull(ds, "ds");
        JdbcClient jdbc = JdbcClient.create(ds);
        ReceiptDetail detail = cashier.loadReceiptDetailInternal(jdbc, receiptId)
                .orElseThrow(() -> new IllegalArgumentException("Receipt not found: " + receiptId));
        authorizeReceiptAccess(ds, actorUserId, detail);

        boolean isReprint = detail.header().reprintCount() > 0;
        if (incrementReprint) {
            try {
                new ActorContextConnection(ds).runAs(actorUserId, conn -> {
                    try (PreparedStatement ps = conn.prepareStatement(
                            "UPDATE dbo.fee_receipts SET reprint_count = reprint_count + 1 WHERE id = ?")) {
                        ps.setLong(1, receiptId);
                        ps.executeUpdate();
                    }
                });
            } catch (SQLException e) {
                throw new IllegalStateException("Failed to increment receipt reprint count", e);
            }
        }

        DistrictHeader header = loadDistrictHeader(jdbc, districtName, detail.header().schoolId(), detail.header().schoolName());
        String title = isReprint
                ? "Payment Receipt - REPRINT (" + detail.header().receiptNumber() + ")"
                : "Payment Receipt (" + detail.header().receiptNumber() + ")";
        StringBuilder subtitle = new StringBuilder();
        subtitle.append("Issued: ").append(TS_FMT.format(detail.header().issuedAt()))
                .append(" | Payer: ").append(detail.header().payerName())
                .append(" | Cashier: ").append(detail.header().cashierName() == null ? "Online Portal" : detail.header().cashierName())
                .append(" | Status: ").append(detail.header().status().toUpperCase());
        if (isReprint) {
            subtitle.append(" | REPRINT #").append(detail.header().reprintCount() + (incrementReprint ? 1 : 0));
        }

        List<List<String>> rows = new ArrayList<>();
        for (ReceiptLineItem line : detail.lines()) {
            rows.add(List.of(
                    line.studentDisplayName(),
                    line.description() + " (Fund " + line.fundCode() + ")",
                    FeeModels.formatUsd(line.paidAmount()),
                    FeeModels.formatUsd(line.remainingAfter())));
        }
        for (TenderEntry t : detail.tenders()) {
            StringBuilder tDesc = new StringBuilder("Tender: ").append(formatTenderLabel(t.tenderType()));
            if (t.checkNumber() != null) tDesc.append(" #").append(t.checkNumber());
            if (t.terminalAuthRef() != null) tDesc.append(" Ref ").append(t.terminalAuthRef());
            if (t.cashTendered() != null) {
                tDesc.append(" (Tendered ").append(FeeModels.formatUsd(t.cashTendered()))
                        .append(", Change ").append(FeeModels.formatUsd(t.changeDue())).append(")");
            }
            rows.add(List.of("Payment Method", tDesc.toString(), FeeModels.formatUsd(t.amount()), "-"));
        }
        rows.add(List.of("Total Paid", detail.header().receiptNote() == null ? "Thank you for your payment." : detail.header().receiptNote(),
                FeeModels.formatUsd(detail.header().totalAmount()), "-"));

        return new TabularReportDocument(
                title, subtitle.toString(), Instant.now(), header,
                List.of("Student", "Item / Payment Detail", "Paid", "Remaining"),
                rows);
    }

    // ---- 2. Student / Household Account Statement PDF --------------------------------------------------

    public byte[] renderStatementPdf(DataSource ds, long actorUserId, String districtName, long studentId) {
        TabularReportDocument doc = buildStatementDocument(ds, actorUserId, districtName, studentId);
        return pdfRenderer.renderTabularReport(doc);
    }

    public TabularReportDocument buildStatementDocument(
            DataSource ds, long actorUserId, String districtName, long studentId) {
        Objects.requireNonNull(ds, "ds");
        authorizeStudentStatementAccess(ds, actorUserId, studentId);

        JdbcClient jdbc = JdbcClient.create(ds);
        long sy = ledger.currentSchoolYearId(ds);
        StudentAccountSummary acct = ledger.loadStudentAccountSummaryInternal(jdbc, studentId, sy);
        List<StudentObligation> obs = ledger.loadObligationsInternal(jdbc, List.of(studentId), false);
        List<LedgerTransaction> txns = ledger.loadLedgerInternal(jdbc, studentId, 100);
        DistrictHeader header = loadDistrictHeader(jdbc, districtName, acct.schoolId(), acct.schoolName());

        List<List<String>> rows = new ArrayList<>();
        if (obs.isEmpty()) {
            rows.add(List.of("-", "Summary", "No fee obligations recorded for this student.", "$0.00", "$0.00"));
        } else {
            for (StudentObligation ob : obs) {
                rows.add(List.of(
                        ob.dueOn() == null ? "-" : ob.dueOn().toString(),
                        "Obligation (" + ob.status() + ")",
                        ob.description() + " (Fund " + ob.fundCode() + ")",
                        FeeModels.formatUsd(ob.assessedAmount()),
                        FeeModels.formatUsd(ob.remainingBalance())));
            }
        }
        for (LedgerTransaction t : txns) {
            rows.add(List.of(
                    TS_FMT.format(t.postedAt()),
                    formatTxnTypeLabel(t.txnType()),
                    t.memo() + (t.receiptNumber() != null ? " [" + t.receiptNumber() + "]" : ""),
                    FeeModels.formatUsd(t.signedAmount()),
                    FeeModels.formatUsd(t.balanceAfter())));
        }
        rows.add(List.of("Ending Balance", "Account Total", "Current Balance Due", "-", FeeModels.formatUsd(acct.currentBalance())));

        return new TabularReportDocument(
                "Student Account Statement",
                "Student: " + acct.displayName() + " (ID " + acct.sisId() + ", Grade " + acct.gradeLevel()
                        + ") | Current Balance: " + FeeModels.formatUsd(acct.currentBalance()),
                Instant.now(),
                header,
                List.of("Date", "Type", "Description", "Amount", "Balance"),
                rows);
    }

    // ---- 3. Blind Cash Drawer Closeout & Bank Deposit Slip PDF -----------------------------------------

    public byte[] renderDepositSlipPdf(DataSource ds, long actorUserId, String districtName, long drawerId) {
        TabularReportDocument doc = buildDepositSlipDocument(ds, actorUserId, districtName, drawerId);
        return pdfRenderer.renderTabularReport(doc);
    }

    public TabularReportDocument buildDepositSlipDocument(
            DataSource ds, long actorUserId, String districtName, long drawerId) {
        Objects.requireNonNull(ds, "ds");
        DrawerCloseoutDetail drw = cashier.loadDrawerDetail(ds, actorUserId, drawerId);
        if ("open".equals(drw.status())) {
            throw new IllegalArgumentException("Submit the blind count before printing the Bank Deposit Slip.");
        }
        DistrictHeader header = loadDistrictHeader(JdbcClient.create(ds), districtName, drw.schoolId(), drw.schoolName());

        List<List<String>> rows = new ArrayList<>();
        // Cash denomination breakdown
        for (Map.Entry<String, Integer> e : drw.denominations().entrySet()) {
            BigDecimal denom = new BigDecimal(e.getKey());
            int qty = e.getValue() == null ? 0 : e.getValue();
            BigDecimal lineTotal = FeeModels.money(denom.multiply(BigDecimal.valueOf(qty)));
            rows.add(List.of("Cash Count", "$" + e.getKey() + " x " + qty, FeeModels.formatUsd(lineTotal), "-"));
        }
        rows.add(List.of("Reconciliation", "Opening Float", FeeModels.formatUsd(drw.openingFloat()), "-"));
        rows.add(List.of("Reconciliation", "Cash (Counted vs Expected)",
                FeeModels.formatUsd(drw.countedCash()) + " / " + FeeModels.formatUsd(drw.expectedCash()),
                "Var: " + FeeModels.formatUsd(drw.cashVariance())));
        rows.add(List.of("Reconciliation", "Checks (" + (drw.countedCheckQty() == null ? 0 : drw.countedCheckQty()) + " items)",
                FeeModels.formatUsd(drw.countedCheck()) + " / " + FeeModels.formatUsd(drw.expectedCheck()),
                "Var: " + FeeModels.formatUsd(drw.checkVariance())));
        rows.add(List.of("Reconciliation", "Card Terminal Batch",
                FeeModels.formatUsd(drw.countedCardTerminal()) + " / " + FeeModels.formatUsd(drw.expectedCardTerminal()),
                "Var: " + FeeModels.formatUsd(drw.cardTerminalVariance())));

        if (drw.varianceExplanation() != null && !drw.varianceExplanation().isBlank()) {
            rows.add(List.of("Variance Note", drw.varianceExplanation(), "-", "-"));
        }

        // MPSAM Fund Split (Fund 11 General vs Fund 29 Student Activity)
        BigDecimal fund11 = drw.fundSplit().getOrDefault("11", FeeModels.ZERO);
        BigDecimal fund29 = drw.fundSplit().getOrDefault("29", FeeModels.ZERO);
        rows.add(List.of("MPSAM Fund Split", "Fund 11 (General Fund)", FeeModels.formatUsd(fund11), "Deposit"));
        rows.add(List.of("MPSAM Fund Split", "Fund 29 (Student Activity)", FeeModels.formatUsd(fund29), "Deposit"));
        rows.add(List.of("Bank Deposit Total", "Cash (less float) + Checks",
                FeeModels.formatUsd(drw.depositTotal()),
                drw.bankDepositBagRef() == null ? "Pending bag ref" : "Bag: " + drw.bankDepositBagRef()));

        rows.add(List.of("Dual Control", "Cashier Signature: " + drw.cashierName(),
                "Date: " + drw.businessDate(), "________________"));
        rows.add(List.of("Dual Control", "Verifier Signature: " + (drw.verifiedByName() == null ? "Pending" : drw.verifiedByName()),
                "Deposited: " + (drw.depositedOn() == null ? "Pending" : drw.depositedOn().toString()), "________________"));

        return new TabularReportDocument(
                "Cash Drawer Closeout and Bank Deposit Slip",
                drw.terminalLabel() + " | Business Date: " + drw.businessDate() + " | Status: " + drw.status().toUpperCase(),
                Instant.now(),
                header,
                List.of("Section", "Detail", "Amount", "Notes / Variance"),
                rows);
    }

    // ---- Authorization & Header Helpers ----------------------------------------------------------------

    private void authorizeReceiptAccess(DataSource ds, long actorUserId, ReceiptDetail detail) {
        if (!access.isModuleEnabled(ds)) {
            throw new SecurityException("Fees module is disabled.");
        }
        var desk = access.deskAccessFor(ds, actorUserId);
        if ((desk.canCollectDesk() || desk.canViewAccounts()) && desk.allowsSchool(detail.header().schoolId())) {
            return;
        }
        // Portal user fallback: must be FERPA-authorized for every student appearing on this receipt!
        if (!detail.lines().isEmpty()) {
            boolean allAllowed = detail.lines().stream()
                    .map(ReceiptLineItem::studentId)
                    .distinct()
                    .allMatch(sid -> portalAccess.authorizeStudentAccess(ds, actorUserId, sid).allowed());
            if (allAllowed) {
                return;
            }
        }
        throw new SecurityException("Not authorized to download receipt " + detail.header().receiptNumber());
    }

    private void authorizeStudentStatementAccess(DataSource ds, long actorUserId, long studentId) {
        if (!access.isModuleEnabled(ds)) {
            throw new SecurityException("Fees module is disabled.");
        }
        var stuAccess = access.studentAccessFor(ds, actorUserId, studentId);
        if (stuAccess.canOpenStudentFeesTab()) {
            return;
        }
        if (portalAccess.authorizeStudentAccess(ds, actorUserId, studentId).allowed()) {
            return;
        }
        throw new SecurityException("Not authorized to download statement for student " + studentId);
    }

    private DistrictHeader loadDistrictHeader(JdbcClient jdbc, String districtName, long schoolId, String schoolName) {
        String dName = (districtName == null || districtName.isBlank()) ? "District" : districtName.trim();
        String buildingCode = jdbc.sql("SELECT state_school_code FROM dbo.schools WHERE id = ?")
                .param(schoolId).query(String.class).optional().orElse("");
        return new DistrictHeader(dName, "", schoolName == null ? "" : schoolName, buildingCode == null ? "" : buildingCode);
    }

    private static String formatTenderLabel(String tenderType) {
        return switch (tenderType) {
            case "cash" -> "Cash";
            case "check" -> "Check";
            case "card_terminal" -> "Card Terminal";
            case "money_order" -> "Money Order";
            case "online_card" -> "Online Card";
            case "online_ach" -> "Online ACH";
            default -> tenderType;
        };
    }

    private static String formatTxnTypeLabel(String txnType) {
        return switch (txnType) {
            case "charge" -> "Charge";
            case "payment" -> "Payment";
            case "waiver" -> "Adjustment";
            case "refund" -> "Refund";
            case "void_reversal" -> "Reversal";
            case "adjustment" -> "Adjustment";
            default -> txnType;
        };
    }
}
