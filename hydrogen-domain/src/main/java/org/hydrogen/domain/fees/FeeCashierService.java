package org.hydrogen.domain.fees;

import java.math.BigDecimal;
import java.sql.Date;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Instant;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import javax.sql.DataSource;
import org.hydrogen.db.audit.ActorContextConnection;
import org.hydrogen.db.lock.AppLockService;
import org.hydrogen.domain.fees.FeeModels.*;
import org.springframework.jdbc.core.simple.JdbcClient;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/**
 * Front Desk cashier, multi-sibling household checkout, split tender, atomic NSF check reversal,
 * true blind daily cash drawer closeout, and dual-control supervisor verification ({@code V028}).
 */
public class FeeCashierService {

    public static final Set<String> DESK_TENDER_TYPES = Set.of("cash", "check", "card_terminal", "money_order");
    private static final DateTimeFormatter RCPT_DATE = DateTimeFormatter.ofPattern("yyyyMMdd");
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final TypeReference<List<Map<String, String>>> LIST_MAP_TYPE = new TypeReference<>() {};
    private static final TypeReference<Map<String, Integer>> INT_MAP_TYPE = new TypeReference<>() {};
    private static final TypeReference<Map<String, String>> STR_MAP_TYPE = new TypeReference<>() {};
    private static final int LOCK_TIMEOUT_SECONDS = 10;

    private final FeeAccessService access;
    private final FeeLedgerService ledger;
    private final AppLockService locks;

    public FeeCashierService(FeeAccessService access, FeeLedgerService ledger, AppLockService locks) {
        this.access = Objects.requireNonNull(access, "access");
        this.ledger = Objects.requireNonNull(ledger, "ledger");
        this.locks = Objects.requireNonNull(locks, "locks");
    }

    // ---- Open & Active Blind Drawer (ZERO expected totals while open) ----------------------------------

    public BlindOpenDrawer openDrawer(DataSource ds, long actorUserId, OpenDrawerRequest req) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(req, "req");
        var desk = access.deskAccessFor(ds, actorUserId);
        if (!desk.moduleEnabled() || !desk.canCollectDesk()) {
            throw new SecurityException("Not authorized to open a cash drawer.");
        }
        if (!desk.allowsSchool(req.schoolId())) {
            throw new SecurityException("Not authorized for school " + req.schoolId());
        }
        String label = FeeLedgerService.requireNonBlank(req.terminalLabel(), "Terminal label", 60);
        BigDecimal openingFloat = req.openingFloat() != null
                ? FeeLedgerService.requireNonNegative(req.openingFloat(), "Opening float")
                : ledger.loadSettings(ds).defaultOpeningFloat();

        return locks.withTransactionLock(ds, "fees:drawer-open:" + req.schoolId() + ":" + actorUserId, LOCK_TIMEOUT_SECONDS, jdbc -> {
            Optional<Long> existing = jdbc.sql("""
                            SELECT id FROM dbo.fee_cash_drawers
                            WHERE school_id = ? AND cashier_user_id = ? AND status = N'open'
                            """).params(req.schoolId(), actorUserId).query(Long.class).optional();
            if (existing.isPresent()) {
                throw new IllegalArgumentException("You already have an open drawer at this school. Close it before opening another.");
            }
            try {
                long id = new ActorContextConnection(ds).callAs(actorUserId, conn -> {
                    try (PreparedStatement ps = conn.prepareStatement("""
                            INSERT INTO dbo.fee_cash_drawers
                                (school_id, terminal_label, business_date, cashier_user_id, opening_float, status)
                            VALUES (?, ?, ?, ?, ?, N'open');
                            SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                            """)) {
                        ps.setLong(1, req.schoolId());
                        ps.setString(2, label);
                        ps.setDate(3, Date.valueOf(LocalDate.now()));
                        ps.setLong(4, actorUserId);
                        ps.setBigDecimal(5, openingFloat);
                        return FeeLedgerService.readInsertedId(ps);
                    }
                });
                return loadBlindOpenDrawerById(jdbc, id).orElseThrow();
            } catch (SQLException e) {
                throw new IllegalStateException("Failed to open cash drawer", e);
            }
        });
    }

    /**
     * Returns the signed-in cashier's active open drawer (strictly WITHOUT expected totals).
     */
    public Optional<BlindOpenDrawer> findActiveOpenDrawer(DataSource ds, long actorUserId, Long schoolIdFilter) {
        Objects.requireNonNull(ds, "ds");
        var desk = access.deskAccessFor(ds, actorUserId);
        if (!desk.moduleEnabled() || !desk.canCollectDesk()) {
            return Optional.empty();
        }
        JdbcClient jdbc = JdbcClient.create(ds);
        List<Object> params = new ArrayList<>();
        params.add(actorUserId);
        StringBuilder sql = new StringBuilder("""
                SELECT TOP (1) id FROM dbo.fee_cash_drawers
                WHERE cashier_user_id = ? AND status = N'open'
                """);
        if (schoolIdFilter != null) {
            sql.append(" AND school_id = ? ");
            params.add(schoolIdFilter);
        }
        sql.append(" ORDER BY opened_at DESC");
        Optional<Long> idOpt = jdbc.sql(sql.toString()).params(params).query(Long.class).optional();
        return idOpt.flatMap(id -> loadBlindOpenDrawerById(jdbc, id));
    }

    public BlindOpenDrawer loadBlindOpenDrawer(DataSource ds, long actorUserId, long drawerId) {
        Objects.requireNonNull(ds, "ds");
        var desk = access.deskAccessFor(ds, actorUserId);
        if (!desk.moduleEnabled() || !desk.canOpenDrawersTab()) {
            throw new SecurityException("Not authorized to view cash drawer.");
        }
        BlindOpenDrawer drw = loadBlindOpenDrawerById(JdbcClient.create(ds), drawerId)
                .orElseThrow(() -> new IllegalArgumentException("Open cash drawer not found: " + drawerId));
        if (!desk.allowsSchool(drw.schoolId())) {
            throw new SecurityException("Not authorized for school " + drw.schoolId());
        }
        return drw;
    }

    // ---- Multi-Sibling Household Checkout Context ------------------------------------------------------

    public HouseholdCheckoutContext loadHouseholdCheckout(DataSource ds, long actorUserId, long studentId) {
        Objects.requireNonNull(ds, "ds");
        var stuAccess = access.studentAccessFor(ds, actorUserId, studentId);
        if (!stuAccess.moduleEnabled() || !stuAccess.inStudentReach()
                || !(stuAccess.canCollectDesk() || stuAccess.canViewAccounts())) {
            throw new SecurityException("Not authorized to load household checkout for student " + studentId);
        }
        JdbcClient jdbc = JdbcClient.create(ds);
        List<HouseholdMemberBalance> members = ledger.loadHouseholdMembersInternal(jdbc, studentId);
        List<Long> memberIds = members.stream().map(HouseholdMemberBalance::studentId).toList();
        List<StudentObligation> openObligations = ledger.loadObligationsInternal(jdbc, memberIds, true);
        BigDecimal total = openObligations.stream()
                .map(StudentObligation::remainingBalance)
                .reduce(FeeModels.ZERO, BigDecimal::add);
        boolean anyBlocked = members.stream().anyMatch(HouseholdMemberBalance::checkPaymentBlocked);
        String label = members.isEmpty() ? "Household" : extractLastName(members.getFirst().displayName());
        return new HouseholdCheckoutContext(studentId, label, members, openObligations, FeeModels.money(total), anyBlocked);
    }

    // ---- Collect Desk Payment (Multi-Sibling, Partial Payment, Split Tender, Consolidated Receipt) -----

    public ReceiptDetail collectPayment(DataSource ds, long actorUserId, CollectPaymentRequest req) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(req, "req");
        var desk = access.deskAccessFor(ds, actorUserId);
        if (!desk.moduleEnabled() || !desk.canCollectDesk()) {
            throw new SecurityException("Not authorized to collect desk fee payments.");
        }
        if (req.allocations() == null || req.allocations().isEmpty()) {
            throw new IllegalArgumentException("Select at least one obligation to pay.");
        }
        if (req.tenders() == null || req.tenders().isEmpty()) {
            throw new IllegalArgumentException("Enter at least one payment method and amount.");
        }
        String payerName = FeeLedgerService.requireNonBlank(req.payerName(), "Payer name", 200);
        if (req.receiptNote() != null) {
            FeeLedgerService.rejectFrplLanguage(req.receiptNote());
        }

        // Validate tenders & sum.
        BigDecimal tenderSum = FeeModels.ZERO;
        List<TenderEntry> normalizedTenders = new ArrayList<>();
        for (TenderEntry t : req.tenders()) {
            String type = FeeLedgerService.requireAllowed(t.tenderType(), DESK_TENDER_TYPES, "Payment method");
            BigDecimal amt = FeeLedgerService.requirePositive(t.amount(), "Tender amount");
            BigDecimal cashTendered = null;
            BigDecimal changeDue = null;
            String checkNo = null;
            String authRef = null;
            switch (type) {
                case "cash" -> {
                    cashTendered = t.cashTendered() != null ? FeeModels.money(t.cashTendered()) : amt;
                    if (cashTendered.compareTo(amt) < 0) {
                        throw new IllegalArgumentException("Cash tendered cannot be less than the cash payment amount.");
                    }
                    changeDue = FeeModels.money(cashTendered.subtract(amt));
                }
                case "check" -> checkNo = FeeLedgerService.requireNonBlank(t.checkNumber(), "Check number", 32);
                case "card_terminal" -> authRef = FeeLedgerService.requireNonBlank(t.terminalAuthRef(), "Card terminal reference", 64);
                case "money_order" -> checkNo = (t.checkNumber() == null || t.checkNumber().isBlank()) ? null : t.checkNumber().trim();
                default -> { /* validated above */ }
            }
            normalizedTenders.add(new TenderEntry(type, amt, cashTendered, changeDue, checkNo, authRef));
            tenderSum = FeeModels.money(tenderSum.add(amt));
        }

        // Deduplicate & validate allocations.
        Map<Long, BigDecimal> allocMap = new LinkedHashMap<>();
        BigDecimal allocSum = FeeModels.ZERO;
        for (ObligationPaymentLine line : req.allocations()) {
            BigDecimal amt = FeeLedgerService.requirePositive(line.amount(), "Allocation amount");
            allocMap.merge(line.obligationId(), amt, (a, b) -> FeeModels.money(a.add(b)));
            allocSum = FeeModels.money(allocSum.add(amt));
        }
        if (tenderSum.compareTo(allocSum) != 0) {
            throw new IllegalArgumentException(
                    "Tender total (" + FeeModels.formatUsd(tenderSum) + ") must equal selected payment total ("
                            + FeeModels.formatUsd(allocSum) + ").");
        }

        String primaryTender = normalizedTenders.size() == 1 ? normalizedTenders.getFirst().tenderType() : "split";
        String primaryCheckNo = normalizedTenders.stream()
                .filter(t -> t.checkNumber() != null).map(TenderEntry::checkNumber).findFirst().orElse(null);
        String primaryAuthRef = normalizedTenders.stream()
                .filter(t -> t.terminalAuthRef() != null).map(TenderEntry::terminalAuthRef).findFirst().orElse(null);
        String tenderJson = encodeTendersJson(normalizedTenders);
        final BigDecimal totalAmount = allocSum;

        long receiptId = locks.withTransactionLock(ds, "fees:drawer:" + req.drawerId(), LOCK_TIMEOUT_SECONDS, jdbc -> {
            record DrwInfo(long id, long schoolId, long cashierUserId, String status) {}
            DrwInfo drw = jdbc.sql("SELECT id, school_id, cashier_user_id, status FROM dbo.fee_cash_drawers WHERE id = ?")
                    .param(req.drawerId())
                    .query((rs, n) -> new DrwInfo(rs.getLong("id"), rs.getLong("school_id"),
                            rs.getLong("cashier_user_id"), rs.getString("status")))
                    .optional()
                    .orElseThrow(() -> new IllegalArgumentException("Cash drawer not found: " + req.drawerId()));
            if (!"open".equals(drw.status())) {
                throw new IllegalArgumentException("Cash drawer is no longer open; open a new drawer to collect payments.");
            }
            if (!desk.allowsSchool(drw.schoolId())) {
                throw new SecurityException("Not authorized to collect payments at school " + drw.schoolId());
            }

            // Load target obligations and sort student IDs deterministically to prevent deadlocks.
            record ObRow(long id, long studentId, long schoolId, long syId, String fundCode, String glRev,
                         String desc, BigDecimal rem) {}
            List<ObRow> obs = new ArrayList<>();
            for (var entry : allocMap.entrySet()) {
                ObRow ob = jdbc.sql("""
                                SELECT id, student_id, school_id, school_year_id, fund_code, gl_revenue_account,
                                       description, remaining_balance
                                FROM dbo.fee_student_obligations
                                WHERE id = ?
                                """)
                        .param(entry.getKey())
                        .query((rs, n) -> new ObRow(rs.getLong("id"), rs.getLong("student_id"),
                                rs.getLong("school_id"), rs.getLong("school_year_id"),
                                rs.getString("fund_code"), rs.getString("gl_revenue_account"),
                                rs.getString("description"), rs.getBigDecimal("remaining_balance")))
                        .optional()
                        .orElseThrow(() -> new IllegalArgumentException("Obligation not found: " + entry.getKey()));
                if (!access.studentAccessFor(ds, actorUserId, ob.studentId()).canCollectDesk()) {
                    throw new SecurityException("Not authorized to collect payment for student " + ob.studentId());
                }
                if (entry.getValue().compareTo(FeeModels.money(ob.rem())) > 0) {
                    throw new IllegalArgumentException("Payment for '" + ob.desc() + "' exceeds remaining balance of "
                            + FeeModels.formatUsd(ob.rem()) + ".");
                }
                obs.add(ob);
            }

            // Group by studentId in ascending order and acquire per-student locks in sorted order.
            Map<Long, List<ObRow>> byStudent = new TreeMap<>();
            for (ObRow ob : obs) {
                byStudent.computeIfAbsent(ob.studentId(), k -> new ArrayList<>()).add(ob);
            }
            for (Long stuId : byStudent.keySet()) {
                acquireInlineTransactionLock(jdbc, "fees:student:" + stuId);
            }

            try {
                return new ActorContextConnection(ds).callAs(actorUserId, conn -> {
                    LocalDate today = LocalDate.now();
                    String rcptNo = nextReceiptNumber(jdbc, today);
                    long rId;
                    try (PreparedStatement ps = conn.prepareStatement("""
                            INSERT INTO dbo.fee_receipts
                                (receipt_number, school_id, drawer_id, payer_name, payer_guardian_id,
                                 total_amount, tender_summary_json, cashier_user_id, receipt_note, status)
                            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, N'active');
                            SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                            """)) {
                        ps.setString(1, rcptNo);
                        ps.setLong(2, drw.schoolId());
                        ps.setLong(3, drw.id());
                        ps.setString(4, payerName);
                        if (req.payerGuardianId() == null) ps.setNull(5, Types.BIGINT);
                        else ps.setLong(5, req.payerGuardianId());
                        ps.setBigDecimal(6, totalAmount);
                        ps.setString(7, tenderJson);
                        ps.setLong(8, actorUserId);
                        if (req.receiptNote() == null || req.receiptNote().isBlank()) ps.setNull(9, Types.NVARCHAR);
                        else ps.setString(9, req.receiptNote().trim());
                        rId = FeeLedgerService.readInsertedId(ps);
                    }

                    DistrictSettings settings = ledger.loadSettings(ds);
                    for (var stuEntry : byStudent.entrySet()) {
                        long stuId = stuEntry.getKey();
                        List<ObRow> stuObs = stuEntry.getValue();
                        BigDecimal stuTotal = FeeModels.ZERO;
                        for (ObRow ob : stuObs) {
                            stuTotal = FeeModels.money(stuTotal.add(allocMap.get(ob.id())));
                        }
                        long acctId = ledger.ensureAccount(jdbc, stuId);
                        ObRow firstOb = stuObs.getFirst();
                        String memo = "Desk payment (" + rcptNo + ")";
                        long txnId = ledger.postLedgerTxn(jdbc, acctId, stuId, firstOb.schoolId(), firstOb.syId(),
                                "payment", "desk_payment", stuTotal.negate(), primaryTender,
                                primaryCheckNo, primaryAuthRef, stuObs.size() == 1 ? firstOb.id() : null,
                                rId, drw.id(), null, null, memo, actorUserId);

                        for (ObRow ob : stuObs) {
                            BigDecimal payAmt = allocMap.get(ob.id());
                            ledger.insertAllocation(jdbc, txnId, ob.id(), payAmt.negate());
                            BigDecimal newRem = FeeModels.money(FeeModels.money(ob.rem()).subtract(payAmt));
                            String nextStatus = newRem.signum() == 0 ? "paid" : "partially_paid";
                            jdbc.sql("""
                                    UPDATE dbo.fee_student_obligations
                                    SET paid_amount = paid_amount + ?, remaining_balance = ?,
                                        status = ?, updated_at = SYSUTCDATETIME()
                                    WHERE id = ?
                                    """).params(payAmt, newRem, nextStatus, ob.id()).update();

                            String cashGl = FeeLedgerService.cashGlForFund(settings, ob.fundCode());
                            String creditGl = "modified_accrual".equals(settings.glAccountingBasis())
                                    ? FeeLedgerService.arGlForFund(settings, ob.fundCode())
                                    : ob.glRev();
                            ledger.postBalancedGlLines(jdbc, txnId, ob.schoolId(), ob.syId(), today,
                                    ob.fundCode(), null, null, cashGl, creditGl, payAmt,
                                    "Receipt " + rcptNo + " - " + ob.desc());
                        }
                    }
                    return rId;
                });
            } catch (SQLException e) {
                throw new IllegalStateException("Failed to collect desk fee payment", e);
            }
        });

        return loadReceiptDetail(ds, actorUserId, receiptId);
    }

    // ---- Atomic Void Receipt & NSF Returned-Check Reversal ---------------------------------------------

    public NsfReversalResult reverseReceipt(
            DataSource ds, long actorUserId, long receiptId, boolean nsfCheck,
            boolean assessNsfFee, boolean blockFutureChecks, String note) {
        Objects.requireNonNull(ds, "ds");
        var desk = access.deskAccessFor(ds, actorUserId);
        if (!desk.moduleEnabled() || !desk.canVoidRefundAdjust()) {
            throw new SecurityException("Not authorized to void receipts or process NSF reversals.");
        }
        String cleanNote = (note == null || note.isBlank())
                ? (nsfCheck ? "Returned check (NSF) reversal" : "Desk payment voided")
                : note.trim();
        FeeLedgerService.rejectFrplLanguage(cleanNote);

        return locks.withTransactionLock(ds, "fees:receipt-rev:" + receiptId, LOCK_TIMEOUT_SECONDS, jdbc -> {
            ReceiptDetail detail = loadReceiptDetailInternal(jdbc, receiptId)
                    .orElseThrow(() -> new IllegalArgumentException("Receipt not found: " + receiptId));
            if (!desk.allowsSchool(detail.header().schoolId())) {
                throw new SecurityException("Not authorized for school " + detail.header().schoolId());
            }
            if (!"active".equals(detail.header().status())) {
                throw new IllegalArgumentException("Receipt " + detail.header().receiptNumber() + " is already " + detail.header().status() + ".");
            }
            if (nsfCheck && !detail.hasCheckTender()) {
                throw new IllegalArgumentException("NSF check reversal requires a receipt with a check payment.");
            }

            record OrigTxn(long txnId, long accountId, long studentId, long schoolId, long syId,
                           BigDecimal signedAmount, String tenderType, String checkNo, Long drawerId) {}
            List<OrigTxn> origTxns = jdbc.sql("""
                            SELECT id, account_id, student_id, school_id, school_year_id,
                                   signed_amount, tender_type, check_number, drawer_id
                            FROM dbo.fee_ledger_transactions
                            WHERE receipt_id = ? AND txn_type = N'payment'
                            ORDER BY student_id ASC, id ASC
                            """)
                    .param(receiptId)
                    .query((rs, n) -> {
                        long dId = rs.getLong("drawer_id");
                        boolean dNull = rs.wasNull();
                        return new OrigTxn(rs.getLong("id"), rs.getLong("account_id"), rs.getLong("student_id"),
                                rs.getLong("school_id"), rs.getLong("school_year_id"),
                                rs.getBigDecimal("signed_amount"), rs.getString("tender_type"),
                                rs.getString("check_number"), dNull ? null : dId);
                    })
                    .list();

            for (OrigTxn t : origTxns) {
                acquireInlineTransactionLock(jdbc, "fees:student:" + t.studentId());
            }

            try {
                return new ActorContextConnection(ds).callAs(actorUserId, conn -> {
                    DistrictSettings settings = ledger.loadSettings(ds);
                    LocalDate today = LocalDate.now();
                    String subtype = nsfCheck ? "nsf_check_reversal" : "receipt_void";
                    String newRcptStatus = nsfCheck ? "nsf_reversed" : "voided";
                    BigDecimal reversedSum = FeeModels.ZERO;
                    int revCount = 0;

                    for (OrigTxn orig : origTxns) {
                        BigDecimal revAmt = FeeModels.money(orig.signedAmount().abs());
                        long revTxnId = ledger.postLedgerTxn(jdbc, orig.accountId(), orig.studentId(),
                                orig.schoolId(), orig.syId(), "void_reversal", subtype, revAmt,
                                orig.tenderType(), orig.checkNo(), null, null, receiptId, orig.drawerId(),
                                orig.txnId(), null, cleanNote + " (" + detail.header().receiptNumber() + ")", actorUserId);

                        record OrigAlloc(long obligationId, BigDecimal allocatedAmount, String fundCode, String glRev, String desc) {}
                        List<OrigAlloc> allocs = jdbc.sql("""
                                        SELECT la.obligation_id, la.allocated_amount, ob.fund_code, ob.gl_revenue_account, ob.description
                                        FROM dbo.fee_ledger_allocations AS la
                                        JOIN dbo.fee_student_obligations AS ob ON ob.id = la.obligation_id
                                        WHERE la.ledger_txn_id = ?
                                        """)
                                .param(orig.txnId())
                                .query((rs, n) -> new OrigAlloc(rs.getLong("obligation_id"),
                                        rs.getBigDecimal("allocated_amount"), rs.getString("fund_code"),
                                        rs.getString("gl_revenue_account"), rs.getString("description")))
                                .list();

                        for (OrigAlloc a : allocs) {
                            BigDecimal restore = FeeModels.money(a.allocatedAmount().abs());
                            ledger.insertAllocation(jdbc, revTxnId, a.obligationId(), restore);
                            jdbc.sql("""
                                    UPDATE dbo.fee_student_obligations
                                    SET paid_amount = CASE WHEN paid_amount >= ? THEN paid_amount - ? ELSE 0.00 END,
                                        remaining_balance = remaining_balance + ?,
                                        status = CASE WHEN (paid_amount - ?) > 0.00 THEN N'partially_paid' ELSE N'open' END,
                                        updated_at = SYSUTCDATETIME()
                                    WHERE id = ?
                                    """).params(restore, restore, restore, restore, a.obligationId()).update();

                            String cashGl = FeeLedgerService.cashGlForFund(settings, a.fundCode());
                            String debitGl = "modified_accrual".equals(settings.glAccountingBasis())
                                    ? FeeLedgerService.arGlForFund(settings, a.fundCode())
                                    : a.glRev();
                            ledger.postBalancedGlLines(jdbc, revTxnId, orig.schoolId(), orig.syId(), today,
                                    a.fundCode(), null, null, debitGl, cashGl, restore,
                                    cleanNote + " - " + a.desc());
                        }
                        if (nsfCheck && blockFutureChecks) {
                            jdbc.sql("""
                                    UPDATE dbo.fee_student_accounts
                                    SET check_payment_blocked = 1, updated_at = SYSUTCDATETIME()
                                    WHERE id = ?
                                    """).param(orig.accountId()).update();
                        }
                        reversedSum = FeeModels.money(reversedSum.add(revAmt));
                        revCount++;
                    }

                    jdbc.sql("UPDATE dbo.fee_receipts SET status = ? WHERE id = ?")
                            .params(newRcptStatus, receiptId).update();

                    Long nsfFeeObId = null;
                    if (nsfCheck && assessNsfFee && settings.nsfFeeAmount().signum() > 0 && !origTxns.isEmpty()) {
                        long primaryStu = origTxns.getFirst().studentId();
                        long nsfCatId = ensureNsfFeeCatalogItem(jdbc, conn, detail.header().schoolId(), settings.nsfFeeAmount());
                        AssessChargeResult feeRes = ledger.assessChargeInLockedTx(ds, jdbc, actorUserId,
                                new AssessChargeRequest(primaryStu, nsfCatId, settings.nsfFeeAmount(),
                                        "Returned check fee (" + detail.header().receiptNumber() + ")",
                                        today.plusDays(14), null, null, null, null,
                                        "nsf-fee:" + receiptId, true),
                                null, null);
                        nsfFeeObId = feeRes.obligationId();
                    }

                    return new NsfReversalResult(receiptId, revCount, reversedSum, nsfFeeObId, nsfCheck && blockFutureChecks);
                });
            } catch (SQLException e) {
                throw new IllegalStateException("Failed to reverse receipt", e);
            }
        });
    }

    // ---- True Blind Cash Drawer Closeout & Dual-Control Verification -----------------------------------

    public DrawerCloseoutDetail submitBlindCloseout(
            DataSource ds, long actorUserId, long drawerId, BlindCountSubmission count) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(count, "count");
        var desk = access.deskAccessFor(ds, actorUserId);
        if (!desk.moduleEnabled() || !desk.canCloseDrawer()) {
            throw new SecurityException("Not authorized to submit a blind cash drawer closeout.");
        }
        if (count.count100() < 0 || count.count50() < 0 || count.count20() < 0 || count.count10() < 0
                || count.count5() < 0 || count.count1() < 0 || count.countQuarter() < 0
                || count.countDime() < 0 || count.countNickel() < 0 || count.countPenny() < 0) {
            throw new IllegalArgumentException("Denomination counts cannot be negative.");
        }
        if (count.countedCheckQty() < 0) {
            throw new IllegalArgumentException("Check count cannot be negative.");
        }
        BigDecimal countedCash = count.computedCashTotal();
        BigDecimal countedCheck = FeeLedgerService.requireNonNegative(count.countedCheck(), "Counted check total");
        BigDecimal countedCard = FeeLedgerService.requireNonNegative(count.countedCardTerminal(), "Terminal batch total");

        Map<String, Integer> denomMap = new LinkedHashMap<>();
        denomMap.put("100.00", count.count100());
        denomMap.put("50.00", count.count50());
        denomMap.put("20.00", count.count20());
        denomMap.put("10.00", count.count10());
        denomMap.put("5.00", count.count5());
        denomMap.put("1.00", count.count1());
        denomMap.put("0.25", count.countQuarter());
        denomMap.put("0.10", count.countDime());
        denomMap.put("0.05", count.countNickel());
        denomMap.put("0.01", count.countPenny());
        String denomJson = JSON.writeValueAsString(denomMap);

        locks.withTransactionLock(ds, "fees:drawer:" + drawerId, LOCK_TIMEOUT_SECONDS, jdbc -> {
            record Drw(long id, long schoolId, long cashierUserId, BigDecimal openingFloat, String status) {}
            Drw drw = jdbc.sql("SELECT id, school_id, cashier_user_id, opening_float, status FROM dbo.fee_cash_drawers WHERE id = ?")
                    .param(drawerId)
                    .query((rs, n) -> new Drw(rs.getLong("id"), rs.getLong("school_id"),
                            rs.getLong("cashier_user_id"), rs.getBigDecimal("opening_float"), rs.getString("status")))
                    .optional()
                    .orElseThrow(() -> new IllegalArgumentException("Cash drawer not found: " + drawerId));
            if (!desk.allowsSchool(drw.schoolId())) {
                throw new SecurityException("Not authorized for school " + drw.schoolId());
            }
            if (!"open".equals(drw.status())) {
                throw new IllegalArgumentException("Cash drawer has already been closed.");
            }
            if (drw.cashierUserId() != actorUserId && !desk.canVerifyDrawers()) {
                throw new SecurityException("Only the assigned cashier or a drawer verifier may close this drawer.");
            }

            // Compute expected totals from ACTIVE receipts on this drawer (voided/NSF receipts excluded).
            BigDecimal netCash = FeeModels.ZERO;
            BigDecimal netCheck = FeeModels.ZERO;
            BigDecimal netCard = FeeModels.ZERO;
            List<String> tenderJsons = jdbc.sql("""
                            SELECT tender_summary_json
                            FROM dbo.fee_receipts
                            WHERE drawer_id = ? AND status = N'active'
                            """).param(drawerId).query(String.class).list();
            for (String tj : tenderJsons) {
                for (TenderEntry te : decodeTendersJson(tj)) {
                    switch (te.tenderType()) {
                        case "cash" -> netCash = FeeModels.money(netCash.add(te.amount()));
                        case "check", "money_order" -> netCheck = FeeModels.money(netCheck.add(te.amount()));
                        case "card_terminal" -> netCard = FeeModels.money(netCard.add(te.amount()));
                        default -> { /* ignore */ }
                    }
                }
            }
            BigDecimal expectedCash = FeeModels.money(FeeModels.money(drw.openingFloat()).add(netCash));
            BigDecimal expectedCheck = FeeModels.money(netCheck);
            BigDecimal expectedCard = FeeModels.money(netCard);

            BigDecimal cashVar = FeeModels.money(countedCash.subtract(expectedCash));
            BigDecimal checkVar = FeeModels.money(countedCheck.subtract(expectedCheck));
            BigDecimal cardVar = FeeModels.money(countedCard.subtract(expectedCard));

            // Compute MPSAM Fund Split across active receipts on this drawer.
            Map<String, String> fundSplitStrings = new LinkedHashMap<>();
            jdbc.sql("""
                            SELECT ob.fund_code, SUM(ABS(la.allocated_amount)) AS fund_total
                            FROM dbo.fee_receipts AS r
                            JOIN dbo.fee_ledger_transactions AS t ON t.receipt_id = r.id AND t.txn_type = N'payment'
                            JOIN dbo.fee_ledger_allocations AS la ON la.ledger_txn_id = t.id
                            JOIN dbo.fee_student_obligations AS ob ON ob.id = la.obligation_id
                            WHERE r.drawer_id = ? AND r.status = N'active'
                            GROUP BY ob.fund_code
                            ORDER BY ob.fund_code
                            """)
                    .param(drawerId)
                    .query((rs, n) -> {
                        fundSplitStrings.put(rs.getString("fund_code"), FeeModels.money(rs.getBigDecimal("fund_total")).toPlainString());
                        return null;
                    })
                    .list();
            String fundSplitJson = JSON.writeValueAsString(fundSplitStrings);

            DistrictSettings settings = ledger.loadSettings(ds);
            boolean hasVariance = cashVar.abs().compareTo(settings.drawerVarianceTolerance()) > 0
                    || checkVar.signum() != 0
                    || cardVar.signum() != 0;
            String newStatus = hasVariance ? "submitted_variance" : "submitted";

            try {
                new ActorContextConnection(ds).runAs(actorUserId, conn -> {
                    try (PreparedStatement ps = conn.prepareStatement("""
                            UPDATE dbo.fee_cash_drawers
                            SET closed_at = SYSUTCDATETIME(),
                                counted_cash = ?, counted_check = ?, counted_check_qty = ?, counted_card_terminal = ?,
                                denomination_json = ?,
                                expected_cash = ?, expected_check = ?, expected_card_terminal = ?,
                                cash_variance = ?, check_variance = ?, card_terminal_variance = ?,
                                fund_split_json = ?,
                                variance_explanation = ?,
                                status = ?,
                                updated_at = SYSUTCDATETIME()
                            WHERE id = ?
                            """)) {
                        ps.setBigDecimal(1, countedCash);
                        ps.setBigDecimal(2, countedCheck);
                        ps.setInt(3, count.countedCheckQty());
                        ps.setBigDecimal(4, countedCard);
                        ps.setString(5, denomJson);
                        ps.setBigDecimal(6, expectedCash);
                        ps.setBigDecimal(7, expectedCheck);
                        ps.setBigDecimal(8, expectedCard);
                        ps.setBigDecimal(9, cashVar);
                        ps.setBigDecimal(10, checkVar);
                        ps.setBigDecimal(11, cardVar);
                        ps.setString(12, fundSplitJson);
                        if (count.varianceExplanation() == null || count.varianceExplanation().isBlank()) {
                            ps.setNull(13, Types.NVARCHAR);
                        } else {
                            String exp = count.varianceExplanation().trim();
                            ps.setString(13, exp.length() > 500 ? exp.substring(0, 500) : exp);
                        }
                        ps.setString(14, newStatus);
                        ps.setLong(15, drawerId);
                        ps.executeUpdate();
                    }
                });
            } catch (SQLException e) {
                throw new IllegalStateException("Failed to submit blind cash drawer closeout", e);
            }
            return null;
        });

        return loadDrawerDetail(ds, actorUserId, drawerId);
    }

    public DrawerCloseoutDetail saveVarianceExplanation(
            DataSource ds, long actorUserId, long drawerId, String explanation) {
        Objects.requireNonNull(ds, "ds");
        var desk = access.deskAccessFor(ds, actorUserId);
        if (!desk.moduleEnabled() || !(desk.canCloseDrawer() || desk.canVerifyDrawers())) {
            throw new SecurityException("Not authorized to update drawer variance explanation.");
        }
        String clean = FeeLedgerService.requireNonBlank(explanation, "Variance explanation", 500);
        DrawerCloseoutDetail cur = loadDrawerDetail(ds, actorUserId, drawerId);
        if (!"submitted_variance".equals(cur.status())) {
            throw new IllegalArgumentException("Variance explanation is only editable on a submitted variance drawer.");
        }
        try {
            new ActorContextConnection(ds).runAs(actorUserId, conn -> {
                try (PreparedStatement ps = conn.prepareStatement("""
                        UPDATE dbo.fee_cash_drawers
                        SET variance_explanation = ?, updated_at = SYSUTCDATETIME()
                        WHERE id = ?
                        """)) {
                    ps.setString(1, clean);
                    ps.setLong(2, drawerId);
                    ps.executeUpdate();
                }
            });
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to save variance explanation", e);
        }
        return loadDrawerDetail(ds, actorUserId, drawerId);
    }

    /** Dual-control verification: {@code verified_by_user_id <> cashier_user_id} enforced in Java AND SQL CHECK. */
    public DrawerCloseoutDetail verifyDrawer(
            DataSource ds, long actorUserId, long drawerId, VerifyDrawerRequest req) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(req, "req");
        var desk = access.deskAccessFor(ds, actorUserId);
        if (!desk.moduleEnabled() || !desk.canVerifyDrawers()) {
            throw new SecurityException("Not authorized to verify cash drawers.");
        }
        DrawerCloseoutDetail cur = loadDrawerDetail(ds, actorUserId, drawerId);
        if (!desk.allowsSchool(cur.schoolId())) {
            throw new SecurityException("Not authorized for school " + cur.schoolId());
        }
        if (cur.cashierUserId() == actorUserId) {
            throw new SecurityException("Dual-control policy requires a different staff member to verify this cash drawer.");
        }
        if (!"submitted".equals(cur.status()) && !"submitted_variance".equals(cur.status())) {
            throw new IllegalArgumentException("Drawer must be submitted before supervisor verification.");
        }
        if ("submitted_variance".equals(cur.status())
                && (cur.varianceExplanation() == null || cur.varianceExplanation().isBlank())) {
            throw new IllegalArgumentException("A variance explanation must be recorded before verifying a drawer with variance.");
        }
        String bagRef = FeeLedgerService.requireNonBlank(req.bankDepositBagRef(), "Deposit bag reference", 64);
        LocalDate depositedOn = req.depositedOn() != null ? req.depositedOn() : LocalDate.now();

        try {
            new ActorContextConnection(ds).runAs(actorUserId, conn -> {
                try (PreparedStatement ps = conn.prepareStatement("""
                        UPDATE dbo.fee_cash_drawers
                        SET status = N'verified',
                            verified_by_user_id = ?,
                            verified_at = SYSUTCDATETIME(),
                            bank_deposit_bag_ref = ?,
                            deposited_on = ?,
                            updated_at = SYSUTCDATETIME()
                        WHERE id = ?
                        """)) {
                    ps.setLong(1, actorUserId);
                    ps.setString(2, bagRef);
                    ps.setDate(3, Date.valueOf(depositedOn));
                    ps.setLong(4, drawerId);
                    ps.executeUpdate();
                }
            });
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to verify cash drawer", e);
        }
        return loadDrawerDetail(ds, actorUserId, drawerId);
    }

    // ---- Queries: Drawers & Receipts -------------------------------------------------------------------

    public List<DrawerCloseoutDetail> listDrawers(DataSource ds, long actorUserId, Long schoolIdFilter) {
        Objects.requireNonNull(ds, "ds");
        var desk = access.deskAccessFor(ds, actorUserId);
        if (!desk.moduleEnabled() || !desk.canOpenDrawersTab()) {
            throw new SecurityException("Not authorized to view cash drawers.");
        }
        List<Object> params = new ArrayList<>();
        StringBuilder sql = new StringBuilder(DRAWER_SELECT + " WHERE 1 = 1 ");
        if (schoolIdFilter != null) {
            if (!desk.allowsSchool(schoolIdFilter)) {
                throw new SecurityException("Not authorized for school " + schoolIdFilter);
            }
            sql.append(" AND d.school_id = ? ");
            params.add(schoolIdFilter);
        } else if (!desk.districtWide()) {
            if (desk.schoolIds().isEmpty()) return List.of();
            sql.append(" AND d.school_id IN (");
            FeeLedgerService.appendPlaceholders(sql, desk.schoolIds().size());
            sql.append(") ");
            params.addAll(desk.schoolIds());
        }
        sql.append(" ORDER BY CASE WHEN d.status = N'open' THEN 0 WHEN d.status = N'submitted_variance' THEN 1 ELSE 2 END, d.opened_at DESC");
        return JdbcClient.create(ds).sql(sql.toString()).params(params)
                .query(FeeCashierService::mapDrawerDetail)
                .list();
    }

    public DrawerCloseoutDetail loadDrawerDetail(DataSource ds, long actorUserId, long drawerId) {
        Objects.requireNonNull(ds, "ds");
        var desk = access.deskAccessFor(ds, actorUserId);
        if (!desk.moduleEnabled() || !(desk.canOpenDrawersTab() || desk.canExportGl())) {
            throw new SecurityException("Not authorized to view cash drawer.");
        }
        DrawerCloseoutDetail detail = JdbcClient.create(ds)
                .sql(DRAWER_SELECT + " WHERE d.id = ?")
                .param(drawerId)
                .query(FeeCashierService::mapDrawerDetail)
                .optional()
                .orElseThrow(() -> new IllegalArgumentException("Cash drawer not found: " + drawerId));
        if (!desk.allowsSchool(detail.schoolId())) {
            throw new SecurityException("Not authorized for school " + detail.schoolId());
        }
        return detail;
    }

    public List<ReceiptSummary> listRecentReceipts(DataSource ds, long actorUserId, Long drawerId, Long schoolIdFilter, int limit) {
        Objects.requireNonNull(ds, "ds");
        var desk = access.deskAccessFor(ds, actorUserId);
        if (!desk.moduleEnabled() || !(desk.canCollectDesk() || desk.canViewAccounts())) {
            throw new SecurityException("Not authorized to view fee receipts.");
        }
        List<Object> params = new ArrayList<>();
        params.add(Math.max(1, Math.min(limit, 100)));
        StringBuilder sql = new StringBuilder("""
                SELECT TOP (?) r.id, r.receipt_number, r.school_id, sc.name AS school_name,
                       r.drawer_id, r.payer_name, r.total_amount, r.tender_summary_json,
                       u.display_name AS cashier_name, r.receipt_note, r.reprint_count, r.status, r.issued_at
                FROM dbo.fee_receipts AS r
                JOIN dbo.schools AS sc ON sc.id = r.school_id
                LEFT JOIN dbo.users AS u ON u.id = r.cashier_user_id
                WHERE 1 = 1
                """);
        if (drawerId != null) {
            sql.append(" AND r.drawer_id = ? ");
            params.add(drawerId);
        }
        if (schoolIdFilter != null) {
            sql.append(" AND r.school_id = ? ");
            params.add(schoolIdFilter);
        } else if (!desk.districtWide()) {
            if (desk.schoolIds().isEmpty()) return List.of();
            sql.append(" AND r.school_id IN (");
            FeeLedgerService.appendPlaceholders(sql, desk.schoolIds().size());
            sql.append(") ");
            params.addAll(desk.schoolIds());
        }
        sql.append(" ORDER BY r.issued_at DESC, r.id DESC");
        return JdbcClient.create(ds).sql(sql.toString()).params(params)
                .query(FeeCashierService::mapReceiptSummary)
                .list();
    }

    public ReceiptDetail loadReceiptDetail(DataSource ds, long actorUserId, long receiptId) {
        Objects.requireNonNull(ds, "ds");
        var desk = access.deskAccessFor(ds, actorUserId);
        if (!desk.moduleEnabled() || !(desk.canCollectDesk() || desk.canViewAccounts())) {
            throw new SecurityException("Not authorized to view fee receipt.");
        }
        ReceiptDetail detail = loadReceiptDetailInternal(JdbcClient.create(ds), receiptId)
                .orElseThrow(() -> new IllegalArgumentException("Receipt not found: " + receiptId));
        if (!desk.allowsSchool(detail.header().schoolId())) {
            throw new SecurityException("Not authorized for school " + detail.header().schoolId());
        }
        return detail;
    }

    // ---- Package-Private Helpers -----------------------------------------------------------------------

    Optional<ReceiptDetail> loadReceiptDetailInternal(JdbcClient jdbc, long receiptId) {
        Optional<ReceiptSummary> headOpt = jdbc.sql("""
                        SELECT r.id, r.receipt_number, r.school_id, sc.name AS school_name,
                               r.drawer_id, r.payer_name, r.total_amount, r.tender_summary_json,
                               u.display_name AS cashier_name, r.receipt_note, r.reprint_count, r.status, r.issued_at
                        FROM dbo.fee_receipts AS r
                        JOIN dbo.schools AS sc ON sc.id = r.school_id
                        LEFT JOIN dbo.users AS u ON u.id = r.cashier_user_id
                        WHERE r.id = ?
                        """)
                .param(receiptId)
                .query(FeeCashierService::mapReceiptSummary)
                .optional();
        if (headOpt.isEmpty()) return Optional.empty();
        ReceiptSummary header = headOpt.get();
        List<TenderEntry> tenders = decodeTendersJson(header.tenderSummaryJson());
        List<ReceiptLineItem> lines = jdbc.sql("""
                        SELECT t.student_id,
                               (st.first_name COLLATE DATABASE_DEFAULT + N' ' + st.last_name COLLATE DATABASE_DEFAULT) AS student_name,
                               ob.id AS obligation_id, ob.description, ob.fund_code,
                               ABS(la.allocated_amount) AS paid_amount, ob.remaining_balance
                        FROM dbo.fee_ledger_transactions AS t
                        JOIN dbo.fee_ledger_allocations AS la ON la.ledger_txn_id = t.id
                        JOIN dbo.fee_student_obligations AS ob ON ob.id = la.obligation_id
                        JOIN dbo.students AS st ON st.id = t.student_id
                        WHERE t.receipt_id = ? AND t.txn_type = N'payment'
                        ORDER BY st.last_name, st.first_name, ob.id
                        """)
                .param(receiptId)
                .query((rs, n) -> new ReceiptLineItem(
                        rs.getLong("student_id"), rs.getString("student_name"), rs.getLong("obligation_id"),
                        rs.getString("description"), rs.getString("fund_code"),
                        rs.getBigDecimal("paid_amount"), rs.getBigDecimal("remaining_balance")))
                .list();
        return Optional.of(new ReceiptDetail(header, tenders, lines));
    }

    private Optional<BlindOpenDrawer> loadBlindOpenDrawerById(JdbcClient jdbc, long drawerId) {
        return jdbc.sql("""
                        SELECT d.id, d.school_id, sc.name AS school_name, d.terminal_label, d.business_date,
                               d.cashier_user_id, u.display_name AS cashier_name, d.opened_at, d.opening_float,
                               (SELECT COUNT(*) FROM dbo.fee_receipts r
                                WHERE r.drawer_id = d.id AND r.status = N'active') AS receipts_today,
                               (SELECT COUNT(*) FROM dbo.fee_receipts r
                                WHERE r.drawer_id = d.id AND r.status IN (N'voided', N'nsf_reversed')) AS voids_today,
                               (SELECT COUNT(DISTINCT r.payer_name) FROM dbo.fee_receipts r
                                WHERE r.drawer_id = d.id AND r.status = N'active') AS households_served
                        FROM dbo.fee_cash_drawers AS d
                        JOIN dbo.schools AS sc ON sc.id = d.school_id
                        JOIN dbo.users AS u ON u.id = d.cashier_user_id
                        WHERE d.id = ? AND d.status = N'open'
                        """)
                .param(drawerId)
                .query((rs, n) -> {
                    Date bd = rs.getDate("business_date");
                    Timestamp opened = rs.getTimestamp("opened_at");
                    return new BlindOpenDrawer(
                            rs.getLong("id"), rs.getLong("school_id"), rs.getString("school_name"),
                            rs.getString("terminal_label"), bd != null ? bd.toLocalDate() : LocalDate.now(),
                            rs.getLong("cashier_user_id"), rs.getString("cashier_name"),
                            opened != null ? opened.toInstant() : Instant.now(),
                            rs.getBigDecimal("opening_float"),
                            rs.getInt("receipts_today"), rs.getInt("voids_today"), rs.getInt("households_served"));
                })
                .optional();
    }

    private static final String DRAWER_SELECT = """
            SELECT d.id, d.school_id, sc.name AS school_name, d.terminal_label, d.business_date,
                   d.cashier_user_id, uc.display_name AS cashier_name, d.opened_at, d.closed_at,
                   d.opening_float, d.counted_cash, d.counted_check, d.counted_check_qty, d.counted_card_terminal,
                   d.denomination_json, d.expected_cash, d.expected_check, d.expected_card_terminal,
                   d.cash_variance, d.check_variance, d.card_terminal_variance,
                   d.fund_split_json, d.variance_explanation, d.status,
                   d.verified_by_user_id, uv.display_name AS verifier_name, d.verified_at,
                   d.bank_deposit_bag_ref, d.deposited_on
            FROM dbo.fee_cash_drawers AS d
            JOIN dbo.schools AS sc ON sc.id = d.school_id
            JOIN dbo.users AS uc ON uc.id = d.cashier_user_id
            LEFT JOIN dbo.users AS uv ON uv.id = d.verified_by_user_id
            """;

    private static DrawerCloseoutDetail mapDrawerDetail(ResultSet rs, int rowNum) throws SQLException {
        String status = rs.getString("status");
        boolean isOpen = "open".equals(status);
        Date bd = rs.getDate("business_date");
        Timestamp opened = rs.getTimestamp("opened_at");
        Timestamp closed = rs.getTimestamp("closed_at");
        int chkQty = rs.getInt("counted_check_qty");
        boolean chkQtyNull = rs.wasNull();
        long verifierId = rs.getLong("verified_by_user_id");
        boolean verifierNull = rs.wasNull();
        Timestamp verifiedAt = rs.getTimestamp("verified_at");
        Date depOn = rs.getDate("deposited_on");

        String denomRaw = rs.getString("denomination_json");
        Map<String, Integer> denoms = (denomRaw == null || denomRaw.isBlank())
                ? Map.of() : JSON.readValue(denomRaw, INT_MAP_TYPE);

        String splitRaw = rs.getString("fund_split_json");
        Map<String, BigDecimal> fundSplit = new LinkedHashMap<>();
        if (!isOpen && splitRaw != null && !splitRaw.isBlank()) {
            Map<String, String> parsed = JSON.readValue(splitRaw, STR_MAP_TYPE);
            for (var e : parsed.entrySet()) {
                fundSplit.put(e.getKey(), FeeModels.money(new BigDecimal(e.getValue())));
            }
        }

        // Belt-and-suspenders blind closeout guarantee: NEVER expose expected totals while open.
        return new DrawerCloseoutDetail(
                rs.getLong("id"), rs.getLong("school_id"), rs.getString("school_name"),
                rs.getString("terminal_label"), bd != null ? bd.toLocalDate() : LocalDate.now(),
                rs.getLong("cashier_user_id"), rs.getString("cashier_name"),
                opened != null ? opened.toInstant() : Instant.now(),
                closed != null ? closed.toInstant() : null,
                rs.getBigDecimal("opening_float"),
                rs.getBigDecimal("counted_cash"),
                rs.getBigDecimal("counted_check"),
                chkQtyNull ? null : chkQty,
                rs.getBigDecimal("counted_card_terminal"),
                denoms,
                isOpen ? null : rs.getBigDecimal("expected_cash"),
                isOpen ? null : rs.getBigDecimal("expected_check"),
                isOpen ? null : rs.getBigDecimal("expected_card_terminal"),
                isOpen ? null : rs.getBigDecimal("cash_variance"),
                isOpen ? null : rs.getBigDecimal("check_variance"),
                isOpen ? null : rs.getBigDecimal("card_terminal_variance"),
                fundSplit,
                rs.getString("variance_explanation"),
                status,
                verifierNull ? null : verifierId,
                rs.getString("verifier_name"),
                verifiedAt != null ? verifiedAt.toInstant() : null,
                rs.getString("bank_deposit_bag_ref"),
                depOn != null ? depOn.toLocalDate() : null);
    }

    private static ReceiptSummary mapReceiptSummary(ResultSet rs, int rowNum) throws SQLException {
        long drwId = rs.getLong("drawer_id");
        boolean drwNull = rs.wasNull();
        Timestamp ts = rs.getTimestamp("issued_at");
        return new ReceiptSummary(
                rs.getLong("id"), rs.getString("receipt_number"), rs.getLong("school_id"),
                rs.getString("school_name"), drwNull ? null : drwId, rs.getString("payer_name"),
                rs.getBigDecimal("total_amount"), rs.getString("tender_summary_json"),
                rs.getString("cashier_name"), rs.getString("receipt_note"),
                rs.getInt("reprint_count"), rs.getString("status"),
                ts != null ? ts.toInstant() : Instant.now());
    }

    private String nextReceiptNumber(JdbcClient jdbc, LocalDate date) {
        String datePart = date.format(RCPT_DATE);
        acquireInlineTransactionLock(jdbc, "fees:rcpt-seq:" + datePart);
        String prefix = "RCPT-" + datePart + "-";
        Optional<String> maxNo = jdbc.sql("""
                        SELECT MAX(receipt_number) FROM dbo.fee_receipts
                        WHERE receipt_number LIKE ?
                        """).param(prefix + "%").query(String.class).optional();
        int next = 1;
        if (maxNo.isPresent() && maxNo.get() != null && maxNo.get().length() > prefix.length()) {
            try {
                next = Integer.parseInt(maxNo.get().substring(prefix.length())) + 1;
            } catch (NumberFormatException ignored) {
                next = 1;
            }
        }
        return prefix + String.format("%06d", next);
    }

    private long ensureNsfFeeCatalogItem(JdbcClient jdbc, java.sql.Connection conn, long schoolId, BigDecimal amount) throws SQLException {
        Optional<Long> existing = jdbc.sql("""
                        SELECT TOP (1) id FROM dbo.fee_catalog_items
                        WHERE item_code = N'NSF-RETURNED-CHECK' AND (school_id IS NULL OR school_id = ?)
                        ORDER BY school_id DESC
                        """).param(schoolId).query(Long.class).optional();
        if (existing.isPresent()) {
            return existing.get();
        }
        String eem = ledger.loadSchoolEemCode(jdbc, schoolId);
        String glRev = FeeLedgerService.formatMpsamAccount("11", "0199", "0000", "000", "0000", eem);
        try (PreparedStatement ps = conn.prepareStatement("""
                INSERT INTO dbo.fee_catalog_items
                    (school_id, item_code, title, fee_category, default_amount, waiver_eligible,
                     fund_code, function_code, object_code, program_code, grant_code, gl_revenue_account, active)
                VALUES (NULL, N'NSF-RETURNED-CHECK', N'Returned Check Fee', N'other', ?, 0,
                        N'11', N'0252', N'0199', N'000', N'0000', ?, 1);
                SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                """)) {
            ps.setBigDecimal(1, FeeModels.money(amount));
            ps.setString(2, glRev);
            return FeeLedgerService.readInsertedId(ps);
        }
    }

    private static void acquireInlineTransactionLock(JdbcClient jdbc, String resourceKey) {
        Integer rc = jdbc.sql("""
                        SET NOCOUNT ON;
                        DECLARE @rc INT;
                        EXEC @rc = sys.sp_getapplock @Resource = ?, @LockMode = 'Exclusive',
                             @LockOwner = 'Transaction', @LockTimeout = 10000;
                        SELECT @rc;
                        """).param(resourceKey).query(Integer.class).single();
        if (rc == null || rc < 0) {
            throw new IllegalStateException("Could not acquire transaction lock '" + resourceKey + "' (rc=" + rc + ")");
        }
    }

    private static String encodeTendersJson(List<TenderEntry> tenders) {
        List<Map<String, String>> list = new ArrayList<>();
        for (TenderEntry t : tenders) {
            Map<String, String> m = new LinkedHashMap<>();
            m.put("type", t.tenderType());
            m.put("amount", t.amount().toPlainString());
            if (t.cashTendered() != null) m.put("tendered", t.cashTendered().toPlainString());
            if (t.changeDue() != null) m.put("change", t.changeDue().toPlainString());
            if (t.checkNumber() != null) m.put("checkNo", t.checkNumber());
            if (t.terminalAuthRef() != null) m.put("authRef", t.terminalAuthRef());
            list.add(m);
        }
        return JSON.writeValueAsString(list);
    }

    static List<TenderEntry> decodeTendersJson(String json) {
        if (json == null || json.isBlank()) return List.of();
        List<Map<String, String>> raw = JSON.readValue(json, LIST_MAP_TYPE);
        List<TenderEntry> out = new ArrayList<>();
        for (Map<String, String> m : raw) {
            String type = m.getOrDefault("type", "cash");
            BigDecimal amt = new BigDecimal(m.getOrDefault("amount", "0.00"));
            BigDecimal tendered = m.containsKey("tendered") ? new BigDecimal(m.get("tendered")) : null;
            BigDecimal change = m.containsKey("change") ? new BigDecimal(m.get("change")) : null;
            out.add(new TenderEntry(type, amt, tendered, change, m.get("checkNo"), m.get("authRef")));
        }
        return out;
    }

    private static String extractLastName(String displayName) {
        if (displayName == null || displayName.isBlank()) return "Household";
        int comma = displayName.indexOf(',');
        return comma > 0 ? displayName.substring(0, comma).trim() : displayName.trim();
    }
}
