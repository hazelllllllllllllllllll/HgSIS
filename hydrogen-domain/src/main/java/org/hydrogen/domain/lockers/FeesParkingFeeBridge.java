package org.hydrogen.domain.lockers;

import java.math.BigDecimal;
import java.sql.Date;
import java.sql.SQLException;
import java.sql.Types;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.Objects;
import java.util.Optional;
import javax.sql.DataSource;
import org.hydrogen.db.audit.ActorContextConnection;
import org.hydrogen.db.lock.AppLockService;
import org.hydrogen.domain.fees.FeeAccessService;
import org.hydrogen.domain.fees.FeeLedgerService;
import org.hydrogen.domain.fees.FeeModels;
import org.hydrogen.domain.fees.FeeModels.AssessChargeRequest;
import org.hydrogen.domain.fees.FeeModels.AssessChargeResult;
import org.hydrogen.domain.fees.FeeModels.DistrictSettings;
import org.hydrogen.domain.fees.FeeModels.PostAdjustmentRequest;
import org.springframework.jdbc.core.SqlParameterValue;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Live {@link ParkingFeeBridge} implementation bridging Student Parking Permits ({@code V087}) into
 * {@link FeeLedgerService} ({@code dbo.fee_student_obligations} and {@code dbo.fee_ledger_transactions}).
 *
 * <p>Checks {@code dbo.district_modules('fees') = 1} fail-closed before posting. When Fees is disabled
 * ({@code fees = 0}) or {@link FeeLedgerService} is absent, returns {@link Optional#empty()} so permits
 * cleanly record {@code fee_sync_status = 'fees_module_inactive'}.
 *
 * <p>Posts idempotent {@code fee_category = N'parking'} charges with
 * {@code idempotencyKey = "parking-permit:" + permitId}. Delegates directly to {@link FeeLedgerService}
 * when the actor also holds Fees permissions, and falls back to the audited locked ledger bridge for
 * authorized {@code parking.manage} staff (such as registrars) who do not separately hold
 * {@code fees.assess_charges} or {@code fees.void_refund_adjust}.
 */
public class FeesParkingFeeBridge implements ParkingFeeBridge {

    private static final int LOCK_SECONDS = 10;
    private static final String DEFAULT_PARKING_ITEM_CODE = "PARKING_PERMIT";
    private static final String DEFAULT_PARKING_GL_REVENUE = "11-0199-0000-000-0000-00000";

    private final FeeLedgerService feeLedger;
    private final FeeAccessService feeAccess;
    private final AppLockService locks;

    public FeesParkingFeeBridge(
            FeeLedgerService feeLedger,
            FeeAccessService feeAccess,
            AppLockService locks) {
        this.feeLedger = feeLedger;
        this.feeAccess = feeAccess;
        this.locks = locks != null ? locks : new AppLockService();
    }

    @Override
    public boolean isFeesModuleActive(DataSource ds) {
        Objects.requireNonNull(ds, "ds");
        if (feeLedger == null) {
            return false;
        }
        return JdbcClient.create(ds)
                .sql("SELECT enabled FROM dbo.district_modules WHERE module_key COLLATE DATABASE_DEFAULT = N'fees'")
                .query(Boolean.class)
                .optional()
                .orElse(false);
    }

    @Override
    public Optional<PostedParkingFee> postParkingCharge(DataSource ds, ParkingFeeChargeRequest request) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(request, "request");
        if (!isFeesModuleActive(ds)) {
            return Optional.empty();
        }

        CatalogResolution cat = resolveOrCreateParkingCatalogItem(
                ds, request.schoolId(), request.feeCatalogId(), request.actorUserId());
        BigDecimal amount = request.amountOverride() != null
                ? FeeModels.money(request.amountOverride())
                : FeeModels.money(cat.defaultAmount());
        if (amount.signum() <= 0) {
            return Optional.empty();
        }

        String description = sanitizeDescription(request.description(), request.permitNumber(), request.permitId());
        String itemRef = truncate("PKG-" + (request.permitNumber() != null ? request.permitNumber().trim() : request.permitId()), 80);
        String idempotencyKey = "parking-permit:" + request.permitId();

        if (canActorAssessViaFeeLedger(ds, request.actorUserId(), request.studentId())) {
            AssessChargeResult res = feeLedger.assessCharge(ds, request.actorUserId(), new AssessChargeRequest(
                    request.studentId(),
                    cat.id(),
                    amount,
                    description,
                    null,
                    null,
                    null,
                    null,
                    itemRef,
                    idempotencyKey,
                    false));
            return Optional.of(new PostedParkingFee(res.obligationId(), "CHG-" + res.obligationId()));
        }

        long obligationId = postBridgeObligationDirect(
                ds, request, cat.id(), amount, description, itemRef, idempotencyKey);
        return Optional.of(new PostedParkingFee(obligationId, "CHG-" + obligationId));
    }

    @Override
    public boolean voidUnpaidCharge(DataSource ds, long obligationId, String reason, long actorUserId) {
        Objects.requireNonNull(ds, "ds");
        if (!isFeesModuleActive(ds) || obligationId <= 0) {
            return false;
        }

        record ObligationInfo(
                long id,
                long accountId,
                long studentId,
                long schoolId,
                long schoolYearId,
                String fundCode,
                String glRevenue,
                BigDecimal paidAmount,
                BigDecimal remainingBalance) {}

        Optional<ObligationInfo> obOpt = JdbcClient.create(ds)
                .sql("""
                        SELECT id, account_id, student_id, school_id, school_year_id,
                               fund_code, gl_revenue_account, paid_amount, remaining_balance
                        FROM dbo.fee_student_obligations
                        WHERE id = ?
                        """)
                .param(obligationId)
                .query((rs, n) -> new ObligationInfo(
                        rs.getLong("id"),
                        rs.getLong("account_id"),
                        rs.getLong("student_id"),
                        rs.getLong("school_id"),
                        rs.getLong("school_year_id"),
                        rs.getString("fund_code"),
                        rs.getString("gl_revenue_account"),
                        rs.getBigDecimal("paid_amount"),
                        rs.getBigDecimal("remaining_balance")))
                .optional();
        if (obOpt.isEmpty()) {
            return false;
        }
        ObligationInfo ob = obOpt.get();
        BigDecimal paid = FeeModels.money(ob.paidAmount());
        BigDecimal rem = FeeModels.money(ob.remainingBalance());
        if (paid.signum() > 0 || rem.signum() <= 0) {
            return false;
        }

        String memo = (reason == null || reason.isBlank())
                ? "Parking permit revoked - unpaid fee voided"
                : truncate("Parking permit revoked: " + reason.trim(), 280);

        if (canActorVoidViaFeeLedger(ds, actorUserId, ob.studentId())) {
            feeLedger.postAdjustment(ds, actorUserId, new PostAdjustmentRequest(
                    ob.studentId(), ob.id(), "void_reversal", "parking_permit_revoked", rem, memo, null));
            return true;
        }

        return Boolean.TRUE.equals(locks.withTransactionLock(ds, "fees:student:" + ob.studentId(), LOCK_SECONDS, jdbc ->
                runAudited(ds, actorUserId, () -> {
                    record LockedOb(BigDecimal paidAmount, BigDecimal remainingBalance) {}
                    Optional<LockedOb> currentOpt = jdbc.sql("""
                                    SELECT paid_amount, remaining_balance
                                    FROM dbo.fee_student_obligations
                                    WHERE id = ?
                                    """)
                            .param(ob.id())
                            .query((rs, n) -> new LockedOb(
                                    rs.getBigDecimal("paid_amount"),
                                    rs.getBigDecimal("remaining_balance")))
                            .optional();
                    if (currentOpt.isEmpty()) {
                        return false;
                    }
                    BigDecimal currentPaid = FeeModels.money(currentOpt.get().paidAmount());
                    BigDecimal currentRem = FeeModels.money(currentOpt.get().remainingBalance());
                    if (currentPaid.signum() > 0 || currentRem.signum() <= 0) {
                        return false;
                    }

                    BigDecimal curBal = jdbc.sql("SELECT current_balance FROM dbo.fee_student_accounts WHERE id = ?")
                            .param(ob.accountId())
                            .query(BigDecimal.class)
                            .single();
                    BigDecimal newBal = FeeModels.money(curBal.subtract(currentRem));

                    long txnId = jdbc.sql("""
                            SET NOCOUNT ON;
                            INSERT INTO dbo.fee_ledger_transactions
                                (account_id, student_id, school_id, school_year_id, txn_type, subtype_code,
                                 signed_amount, balance_after, tender_type, obligation_id, memo, actor_user_id)
                            VALUES (?, ?, ?, ?, N'void_reversal', N'parking_permit_revoked', ?, ?, N'none', ?, ?, ?);
                            SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                            """)
                            .params(ob.accountId(), ob.studentId(), ob.schoolId(), ob.schoolYearId(),
                                    currentRem.negate(), newBal, ob.id(), memo, actorUserId)
                            .query(Long.class)
                            .single();

                    jdbc.sql("""
                            INSERT INTO dbo.fee_ledger_allocations (ledger_txn_id, obligation_id, allocated_amount)
                            VALUES (?, ?, ?)
                            """)
                            .params(txnId, ob.id(), currentRem.negate())
                            .update();

                    jdbc.sql("""
                            UPDATE dbo.fee_student_accounts
                            SET current_balance = ?, last_activity_at = SYSUTCDATETIME(), updated_at = SYSUTCDATETIME()
                            WHERE id = ?
                            """)
                            .params(newBal, ob.accountId())
                            .update();

                    jdbc.sql("""
                            UPDATE dbo.fee_student_obligations
                            SET reversed_amount = reversed_amount + ?,
                                remaining_balance = 0.00,
                                status = N'reversed',
                                updated_at = SYSUTCDATETIME()
                            WHERE id = ?
                            """)
                            .params(currentRem, ob.id())
                            .update();

                    DistrictSettings settings = feeLedger.loadSettings(ds);
                    if ("modified_accrual".equals(settings.glAccountingBasis())) {
                        postBridgeGlPair(jdbc, txnId, ob.schoolId(), ob.schoolYearId(), ob.fundCode(),
                                ob.glRevenue(), arGlForFund(settings, ob.fundCode()), currentRem, memo);
                    }
                    return true;
                })));
    }

    // ---- Internal Helpers ----------------------------------------------------------------------------------

    private record CatalogResolution(long id, BigDecimal defaultAmount) {}

    private boolean canActorAssessViaFeeLedger(DataSource ds, long actorUserId, long studentId) {
        if (feeAccess == null || actorUserId <= 0) {
            return false;
        }
        var stuAccess = feeAccess.studentAccessFor(ds, actorUserId, studentId);
        return stuAccess.moduleEnabled() && stuAccess.canAssessCharges();
    }

    private boolean canActorVoidViaFeeLedger(DataSource ds, long actorUserId, long studentId) {
        if (feeAccess == null || actorUserId <= 0) {
            return false;
        }
        var stuAccess = feeAccess.studentAccessFor(ds, actorUserId, studentId);
        return stuAccess.moduleEnabled() && stuAccess.canVoidRefundAdjust();
    }

    private CatalogResolution resolveOrCreateParkingCatalogItem(
            DataSource ds, long schoolId, Long requestedCatalogId, long actorUserId) {
        JdbcClient jdbc = JdbcClient.create(ds);
        if (requestedCatalogId != null && requestedCatalogId > 0) {
            record ExplicitCat(long id, String category, BigDecimal defaultAmount, boolean active) {}
            ExplicitCat found = jdbc.sql("""
                            SELECT id, fee_category, default_amount, active
                            FROM dbo.fee_catalog_items
                            WHERE id = ?
                            """)
                    .param(requestedCatalogId)
                    .query((rs, n) -> new ExplicitCat(
                            rs.getLong("id"),
                            rs.getString("fee_category"),
                            rs.getBigDecimal("default_amount"),
                            rs.getBoolean("active")))
                    .optional()
                    .orElseThrow(() -> new IllegalArgumentException(
                            "Parking fee catalog item not found: " + requestedCatalogId));
            if (!found.active()) {
                throw new IllegalArgumentException("Selected parking fee catalog item is inactive.");
            }
            if (!"parking".equalsIgnoreCase(found.category())) {
                throw new IllegalArgumentException(
                        "Parking permits must reference a catalog item with fee_category = 'parking'.");
            }
            return new CatalogResolution(found.id(), found.defaultAmount());
        }

        Optional<CatalogResolution> existing = jdbc.sql("""
                        SELECT TOP (1) id, default_amount
                        FROM dbo.fee_catalog_items
                        WHERE active = 1
                          AND fee_category COLLATE DATABASE_DEFAULT = N'parking'
                          AND (school_id IS NULL OR school_id = ?)
                        ORDER BY CASE WHEN school_id = ? THEN 0 ELSE 1 END, id ASC
                        """)
                .params(schoolId, schoolId)
                .query((rs, n) -> new CatalogResolution(rs.getLong("id"), rs.getBigDecimal("default_amount")))
                .optional();
        if (existing.isPresent()) {
            return existing.get();
        }

        return locks.withTransactionLock(ds, "fees:catalog:parking_permit", LOCK_SECONDS, lockedJdbc ->
                runAudited(ds, actorUserId, () -> {
                    Optional<CatalogResolution> recheck = lockedJdbc.sql("""
                                    SELECT TOP (1) id, default_amount
                                    FROM dbo.fee_catalog_items
                                    WHERE school_id IS NULL
                                      AND item_code COLLATE DATABASE_DEFAULT = ?
                                    """)
                            .param(DEFAULT_PARKING_ITEM_CODE)
                            .query((rs, n) -> new CatalogResolution(
                                    rs.getLong("id"), rs.getBigDecimal("default_amount")))
                            .optional();
                    if (recheck.isPresent()) {
                        return recheck.get();
                    }
                    long id = lockedJdbc.sql("""
                            SET NOCOUNT ON;
                            INSERT INTO dbo.fee_catalog_items (
                                school_id, item_code, title, fee_category, default_amount,
                                waiver_eligible, waiver_tier_a_pct, waiver_tier_b_pct,
                                fund_code, function_code, object_code, program_code, grant_code,
                                gl_revenue_account, michigan_fee_basis_note, active
                            ) VALUES (
                                NULL, ?, N'Student Parking Permit', N'parking', 0.00,
                                1, 100.00, 50.00,
                                N'11', N'0110', N'0199', N'000', N'0000',
                                ?, N'Optional student campus parking permit fee bridged from Parking Permits.', 1
                            );
                            SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                            """)
                            .params(DEFAULT_PARKING_ITEM_CODE, DEFAULT_PARKING_GL_REVENUE)
                            .query(Long.class)
                            .single();
                    return new CatalogResolution(id, FeeModels.ZERO);
                }));
    }

    private long postBridgeObligationDirect(
            DataSource ds,
            ParkingFeeChargeRequest req,
            long catalogId,
            BigDecimal amount,
            String description,
            String itemRef,
            String idempotencyKey) {
        return locks.withTransactionLock(ds, "fees:student:" + req.studentId(), LOCK_SECONDS, jdbc ->
                runAudited(ds, req.actorUserId(), () -> {
                    Optional<Long> existingId = jdbc.sql("""
                                    SELECT id
                                    FROM dbo.fee_student_obligations
                                    WHERE idempotency_key COLLATE DATABASE_DEFAULT = ?
                                    """)
                            .param(idempotencyKey)
                            .query(Long.class)
                            .optional();
                    if (existingId.isPresent()) {
                        return existingId.get();
                    }

                    record CatRow(String fundCode, String glRevenue) {}
                    CatRow cat = jdbc.sql("""
                                    SELECT fund_code, gl_revenue_account
                                    FROM dbo.fee_catalog_items
                                    WHERE id = ?
                                    """)
                            .param(catalogId)
                            .query((rs, n) -> new CatRow(
                                    rs.getString("fund_code"),
                                    rs.getString("gl_revenue_account")))
                            .optional()
                            .orElse(new CatRow("11", DEFAULT_PARKING_GL_REVENUE));

                    long accountId = jdbc.sql("SELECT id FROM dbo.fee_student_accounts WHERE student_id = ?")
                            .param(req.studentId())
                            .query(Long.class)
                            .optional()
                            .orElseGet(() -> jdbc.sql("""
                                    SET NOCOUNT ON;
                                    INSERT INTO dbo.fee_student_accounts (student_id, current_balance)
                                    VALUES (?, 0.00);
                                    SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                                    """)
                                    .param(req.studentId())
                                    .query(Long.class)
                                    .single());

                    long obligationId = jdbc.sql("""
                            SET NOCOUNT ON;
                            INSERT INTO dbo.fee_student_obligations (
                                account_id, student_id, school_id, school_year_id, fee_catalog_id,
                                idempotency_key, description, fee_category, fund_code, gl_revenue_account,
                                assessed_amount, paid_amount, waived_amount, reversed_amount, remaining_balance,
                                item_reference, status, assessed_by_user_id
                            ) VALUES (
                                ?, ?, ?, ?, ?,
                                ?, ?, N'parking', ?, ?,
                                ?, 0.00, 0.00, 0.00, ?,
                                ?, N'open', ?
                            );
                            SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                            """)
                            .params(
                                    accountId, req.studentId(), req.schoolId(), req.schoolYearId(), catalogId,
                                    idempotencyKey, description, cat.fundCode(), cat.glRevenue(),
                                    amount, amount,
                                    nullableText(itemRef), req.actorUserId())
                            .query(Long.class)
                            .single();

                    BigDecimal curBal = jdbc.sql("SELECT current_balance FROM dbo.fee_student_accounts WHERE id = ?")
                            .param(accountId)
                            .query(BigDecimal.class)
                            .single();
                    BigDecimal newBal = FeeModels.money(curBal.add(amount));

                    long txnId = jdbc.sql("""
                            SET NOCOUNT ON;
                            INSERT INTO dbo.fee_ledger_transactions (
                                account_id, student_id, school_id, school_year_id, txn_type, subtype_code,
                                signed_amount, balance_after, tender_type, obligation_id, memo, actor_user_id
                            ) VALUES (?, ?, ?, ?, N'charge', N'parking', ?, ?, N'none', ?, ?, ?);
                            SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                            """)
                            .params(accountId, req.studentId(), req.schoolId(), req.schoolYearId(),
                                    amount, newBal, obligationId, description, req.actorUserId())
                            .query(Long.class)
                            .single();

                    jdbc.sql("""
                            INSERT INTO dbo.fee_ledger_allocations (ledger_txn_id, obligation_id, allocated_amount)
                            VALUES (?, ?, ?)
                            """)
                            .params(txnId, obligationId, amount)
                            .update();

                    jdbc.sql("""
                            UPDATE dbo.fee_student_accounts
                            SET current_balance = ?, last_activity_at = SYSUTCDATETIME(), updated_at = SYSUTCDATETIME()
                            WHERE id = ?
                            """)
                            .params(newBal, accountId)
                            .update();

                    DistrictSettings settings = feeLedger.loadSettings(ds);
                    if ("modified_accrual".equals(settings.glAccountingBasis())) {
                        postBridgeGlPair(jdbc, txnId, req.schoolId(), req.schoolYearId(), cat.fundCode(),
                                arGlForFund(settings, cat.fundCode()), cat.glRevenue(), amount, description);
                    }
                    return obligationId;
                }));
    }

    private static void postBridgeGlPair(
            JdbcClient jdbc,
            long txnId,
            long schoolId,
            long schoolYearId,
            String fundCode,
            String debitAccount,
            String creditAccount,
            BigDecimal amount,
            String description) {
        String eem = jdbc.sql("SELECT state_school_code FROM dbo.schools WHERE id = ?")
                .param(schoolId)
                .query(String.class)
                .optional()
                .filter(s -> !s.isBlank())
                .orElse("00000");
        Date postDt = Date.valueOf(LocalDate.now(ZoneOffset.UTC));
        String desc = truncate(description, 200);
        jdbc.sql("""
                INSERT INTO dbo.fee_gl_journal_lines (
                    ledger_txn_id, school_id, school_year_id, posting_date, fund_code,
                    function_code, object_code, school_eem_code, gl_account_string,
                    debit_amount, credit_amount, line_description
                ) VALUES (?, ?, ?, ?, ?, N'0110', N'0199', ?, ?, ?, 0.00, ?)
                """)
                .params(txnId, schoolId, schoolYearId, postDt, fundCode, eem, debitAccount, amount, desc)
                .update();
        jdbc.sql("""
                INSERT INTO dbo.fee_gl_journal_lines (
                    ledger_txn_id, school_id, school_year_id, posting_date, fund_code,
                    function_code, object_code, school_eem_code, gl_account_string,
                    debit_amount, credit_amount, line_description
                ) VALUES (?, ?, ?, ?, ?, N'0110', N'0199', ?, ?, 0.00, ?, ?)
                """)
                .params(txnId, schoolId, schoolYearId, postDt, fundCode, eem, creditAccount, amount, desc)
                .update();
    }

    private static String arGlForFund(DistrictSettings settings, String fundCode) {
        if ("29".equals(fundCode)) {
            return (settings.defaultArGlFund29() != null && !settings.defaultArGlFund29().isBlank())
                    ? settings.defaultArGlFund29() : "29-0121-0000-000-0000-00000";
        }
        return (settings.defaultArGlFund11() != null && !settings.defaultArGlFund11().isBlank())
                ? settings.defaultArGlFund11() : "11-0121-0000-000-0000-00000";
    }

    private static String sanitizeDescription(String raw, String permitNumber, long permitId) {
        if (raw != null && !raw.isBlank()) {
            return truncate(raw.trim(), 200);
        }
        String suffix = (permitNumber != null && !permitNumber.isBlank()) ? permitNumber.trim() : ("#" + permitId);
        return truncate("Student parking permit " + suffix, 200);
    }

    private static Object nullableText(String val) {
        return val == null || val.isBlank() ? new SqlParameterValue(Types.NVARCHAR, null) : val.trim();
    }

    private static String truncate(String s, int max) {
        return s == null || s.length() <= max ? s : s.substring(0, max);
    }

    private static <T> T runAudited(DataSource ds, long actorUserId, java.util.function.Supplier<T> work) {
        try {
            return new ActorContextConnection(ds).callAs(actorUserId, conn -> work.get());
        } catch (SQLException e) {
            throw new IllegalStateException("Audited parking fee bridge transaction failed.", e);
        }
    }
}
