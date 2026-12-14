package org.hydrogen.domain.assets;

import java.math.BigDecimal;
import java.sql.Date;
import java.sql.SQLException;
import java.sql.Types;
import java.time.LocalDate;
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
 * Live {@link AssetFeeBridge} implementation bridging Asset damage and replacement assessments into
 * {@link FeeLedgerService} ({@code dbo.fee_student_obligations} and {@code dbo.fee_ledger_transactions}).
 *
 * <p>Checks {@code dbo.district_modules('fees') = 1} fail-closed before posting. When the Fees module is
 * disabled ({@code fees = 0}) or {@link FeeLedgerService} is absent, degrades cleanly to
 * {@link #isFeesModuleActive(DataSource) false} / {@link Optional#empty()} so damage assessments record
 * {@code fee_sync_status = 'fees_module_inactive'} and remain settleable inside Assets.
 *
 * <p>When an actor holding {@code fees.assess_charges} and student reach triggers the charge (such as
 * {@code district_admin} or {@code school_admin}), posting delegates directly to
 * {@link FeeLedgerService#assessCharge(DataSource, long, AssessChargeRequest)}. When a {@code reach = 'none'}
 * {@code it_technician} authorized via {@code assets.damage_assess} triggers a charge, the bridge posts the
 * exact same idempotent obligation and immutable ledger transaction under the technician's audit context
 * without ever granting student-record or broad Fees visibility to {@code it_technician}.
 */
public class FeesAssetFeeBridge implements AssetFeeBridge {

    private static final int LOCK_SECONDS = 10;
    private static final String DEFAULT_DAMAGE_ITEM_CODE = "ASSET_DAMAGE";
    private static final String DEFAULT_DAMAGE_GL_REVENUE = "11-0199-0000-000-0000-00000";

    private final FeeLedgerService feeLedger;
    private final FeeAccessService feeAccess;
    private final AppLockService locks;

    public FeesAssetFeeBridge(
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
                .sql("SELECT enabled FROM dbo.district_modules WHERE module_key = N'fees'")
                .query(Boolean.class)
                .optional()
                .orElse(false);
    }

    @Override
    public Optional<PostedFeeCharge> postCharge(DataSource ds, FeeChargeRequest request) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(request, "request");
        if (!isFeesModuleActive(ds) || request.amountCents() <= 0) {
            return Optional.empty();
        }

        String feeCategory = "textbook_damage".equals(request.reasonCode()) ? "library_textbook" : "device_damage";
        long catalogId = resolveOrCreateDamageCatalogItem(ds, request.schoolId(), feeCategory, request.actorUserId());
        BigDecimal amount = BigDecimal.valueOf(request.amountCents(), 2);
        String assetTag = JdbcClient.create(ds)
                .sql("""
                        SELECT a.asset_tag
                        FROM dbo.asset_damage_assessments AS da
                        JOIN dbo.assets AS a ON a.id = da.asset_id
                        WHERE da.id = ?
                        """)
                .param(request.assessmentId())
                .query(String.class)
                .optional()
                .orElse(null);

        String description = sanitizeDescription(request.description(), request.assessmentId());
        String itemRef = "AST-DMG-" + request.assessmentId();
        String idempotencyKey = "asset-damage:" + request.assessmentId();

        // Direct delegation to FeeLedgerService whenever the actor holds Fees assessment permission & student reach.
        if (canActorAssessViaFeeLedger(ds, request.actorUserId(), request.studentId())) {
            AssessChargeResult res = feeLedger.assessCharge(ds, request.actorUserId(), new AssessChargeRequest(
                    request.studentId(),
                    catalogId,
                    amount,
                    description,
                    null,
                    null,
                    null,
                    assetTag,
                    itemRef,
                    idempotencyKey,
                    false));
            return Optional.of(new PostedFeeCharge(res.obligationId(), "CHG-" + res.obligationId()));
        }

        // Authorized assets.damage_assess bridge posting for reach = 'none' IT technicians.
        long obligationId = postBridgeObligationDirect(
                ds, request, catalogId, feeCategory, amount, description, assetTag, itemRef, idempotencyKey);
        return Optional.of(new PostedFeeCharge(obligationId, "CHG-" + obligationId));
    }

    @Override
    public void voidCharge(DataSource ds, long externalFeeChargeId, String reason, long actorUserId) {
        Objects.requireNonNull(ds, "ds");
        if (!isFeesModuleActive(ds) || externalFeeChargeId <= 0) {
            return;
        }
        record ObligationInfo(long id, long accountId, long studentId, long schoolId, long schoolYearId,
                              String fundCode, String glRevenue, BigDecimal remainingBalance) {}
        Optional<ObligationInfo> obOpt = JdbcClient.create(ds)
                .sql("""
                        SELECT id, account_id, student_id, school_id, school_year_id,
                               fund_code, gl_revenue_account, remaining_balance
                        FROM dbo.fee_student_obligations
                        WHERE id = ?
                        """)
                .param(externalFeeChargeId)
                .query((rs, n) -> new ObligationInfo(
                        rs.getLong("id"),
                        rs.getLong("account_id"),
                        rs.getLong("student_id"),
                        rs.getLong("school_id"),
                        rs.getLong("school_year_id"),
                        rs.getString("fund_code"),
                        rs.getString("gl_revenue_account"),
                        rs.getBigDecimal("remaining_balance")))
                .optional();
        if (obOpt.isEmpty()) {
            return;
        }
        ObligationInfo ob = obOpt.get();
        BigDecimal rem = FeeModels.money(ob.remainingBalance());
        if (rem.signum() <= 0) {
            return;
        }
        String memo = (reason == null || reason.isBlank()) ? "Asset damage charge waived" : truncate(reason.trim(), 280);

        if (canActorVoidViaFeeLedger(ds, actorUserId, ob.studentId())) {
            feeLedger.postAdjustment(ds, actorUserId, new PostAdjustmentRequest(
                    ob.studentId(), ob.id(), "void_reversal", "asset_damage_waived", rem, memo, null));
            return;
        }

        // Bridge void reversal for authorized asset assessors (e.g., it_technician / school_admin) without fees.void_refund_adjust.
        locks.withTransactionLock(ds, "fees:student:" + ob.studentId(), LOCK_SECONDS, jdbc ->
                runAudited(ds, actorUserId, () -> {
                    BigDecimal currentRem = jdbc.sql("SELECT remaining_balance FROM dbo.fee_student_obligations WHERE id = ?")
                            .param(ob.id())
                            .query(BigDecimal.class)
                            .optional()
                            .orElse(FeeModels.ZERO);
                    BigDecimal toReverse = FeeModels.money(currentRem);
                    if (toReverse.signum() <= 0) {
                        return null;
                    }
                    BigDecimal curBal = jdbc.sql("SELECT current_balance FROM dbo.fee_student_accounts WHERE id = ?")
                            .param(ob.accountId())
                            .query(BigDecimal.class)
                            .single();
                    BigDecimal newBal = FeeModels.money(curBal.subtract(toReverse));
                    long txnId = jdbc.sql("""
                            SET NOCOUNT ON;
                            INSERT INTO dbo.fee_ledger_transactions
                                (account_id, student_id, school_id, school_year_id, txn_type, subtype_code,
                                 signed_amount, balance_after, tender_type, obligation_id, memo, actor_user_id)
                            VALUES (?, ?, ?, ?, N'void_reversal', N'asset_damage_waived', ?, ?, N'none', ?, ?, ?);
                            SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                            """)
                            .params(ob.accountId(), ob.studentId(), ob.schoolId(), ob.schoolYearId(),
                                    toReverse.negate(), newBal, ob.id(), memo, actorUserId)
                            .query(Long.class)
                            .single();
                    jdbc.sql("""
                            INSERT INTO dbo.fee_ledger_allocations (ledger_txn_id, obligation_id, allocated_amount)
                            VALUES (?, ?, ?)
                            """)
                            .params(txnId, ob.id(), toReverse.negate())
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
                            .params(toReverse, ob.id())
                            .update();
                    DistrictSettings settings = feeLedger.loadSettings(ds);
                    if ("modified_accrual".equals(settings.glAccountingBasis())) {
                        postBridgeGlPair(jdbc, txnId, ob.schoolId(), ob.schoolYearId(), ob.fundCode(),
                                ob.glRevenue(), arGlForFund(settings, ob.fundCode()), toReverse, memo);
                    }
                    return null;
                }));
    }

    // ---- Internal Helpers -------------------------------------------------------------------------------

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

    private long resolveOrCreateDamageCatalogItem(
            DataSource ds, long schoolId, String feeCategory, long actorUserId) {
        JdbcClient jdbc = JdbcClient.create(ds);
        Optional<Long> existing = jdbc.sql("""
                SELECT TOP (1) id
                FROM dbo.fee_catalog_items
                WHERE active = 1
                  AND fee_category IN (?, N'device_damage')
                ORDER BY CASE WHEN fee_category = ? THEN 0 ELSE 1 END,
                         CASE WHEN school_id = ? THEN 0 WHEN school_id IS NULL THEN 1 ELSE 2 END,
                         id ASC
                """)
                .params(feeCategory, feeCategory, schoolId)
                .query(Long.class)
                .optional();
        if (existing.isPresent()) {
            return existing.get();
        }
        return locks.withTransactionLock(ds, "fees:catalog:asset_damage", LOCK_SECONDS, lockedJdbc ->
                runAudited(ds, actorUserId, () -> {
                    Optional<Long> recheck = lockedJdbc.sql("""
                            SELECT TOP (1) id
                            FROM dbo.fee_catalog_items
                            WHERE school_id IS NULL AND item_code = ?
                            """)
                            .param(DEFAULT_DAMAGE_ITEM_CODE)
                            .query(Long.class)
                            .optional();
                    if (recheck.isPresent()) {
                        return recheck.get();
                    }
                    return lockedJdbc.sql("""
                            SET NOCOUNT ON;
                            INSERT INTO dbo.fee_catalog_items (
                                school_id, item_code, title, fee_category, default_amount,
                                waiver_eligible, waiver_tier_a_pct, waiver_tier_b_pct,
                                fund_code, function_code, object_code, program_code, grant_code,
                                gl_revenue_account, michigan_fee_basis_note, active
                            ) VALUES (
                                NULL, ?, N'Device and Equipment Damage', N'device_damage', 0.00,
                                1, 100.00, 50.00,
                                N'11', N'0110', N'0199', N'000', N'0000',
                                ?, N'District device repair or replacement assessment bridged from Assets.', 1
                            );
                            SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                            """)
                            .params(DEFAULT_DAMAGE_ITEM_CODE, DEFAULT_DAMAGE_GL_REVENUE)
                            .query(Long.class)
                            .single();
                }));
    }

    private long postBridgeObligationDirect(
            DataSource ds,
            FeeChargeRequest req,
            long catalogId,
            String fallbackCategory,
            BigDecimal amount,
            String description,
            String assetTag,
            String itemRef,
            String idempotencyKey) {
        return locks.withTransactionLock(ds, "fees:student:" + req.studentId(), LOCK_SECONDS, jdbc ->
                runAudited(ds, req.actorUserId(), () -> {
                    Optional<Long> existingId = jdbc.sql("""
                            SELECT id FROM dbo.fee_student_obligations WHERE idempotency_key = ?
                            """)
                            .param(idempotencyKey)
                            .query(Long.class)
                            .optional();
                    if (existingId.isPresent()) {
                        return existingId.get();
                    }

                    record CatRow(String category, String fundCode, String glRevenue) {}
                    CatRow cat = jdbc.sql("""
                            SELECT fee_category, fund_code, gl_revenue_account
                            FROM dbo.fee_catalog_items
                            WHERE id = ?
                            """)
                            .param(catalogId)
                            .query((rs, n) -> new CatRow(
                                    rs.getString("fee_category"),
                                    rs.getString("fund_code"),
                                    rs.getString("gl_revenue_account")))
                            .optional()
                            .orElse(new CatRow(fallbackCategory, "11", DEFAULT_DAMAGE_GL_REVENUE));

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
                                asset_tag, item_reference, status, assessed_by_user_id
                            ) VALUES (
                                ?, ?, ?, ?, ?,
                                ?, ?, ?, ?, ?,
                                ?, 0.00, 0.00, 0.00, ?,
                                ?, ?, N'open', ?
                            );
                            SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                            """)
                            .params(
                                    accountId, req.studentId(), req.schoolId(), req.schoolYearId(), catalogId,
                                    idempotencyKey, description, cat.category(), cat.fundCode(), cat.glRevenue(),
                                    amount, amount,
                                    nullableText(assetTag), nullableText(itemRef), req.actorUserId())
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
                            ) VALUES (?, ?, ?, ?, N'charge', ?, ?, ?, N'none', ?, ?, ?);
                            SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                            """)
                            .params(accountId, req.studentId(), req.schoolId(), req.schoolYearId(),
                                    cat.category(), amount, newBal, obligationId, description, req.actorUserId())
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
        Date postDt = Date.valueOf(LocalDate.now());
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

    private static String sanitizeDescription(String raw, long assessmentId) {
        if (raw == null || raw.isBlank()) {
            return "Device damage assessment #" + assessmentId;
        }
        return truncate(raw.trim(), 200);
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
            throw new IllegalStateException("Audited Fees bridge transaction failed.", e);
        }
    }
}
