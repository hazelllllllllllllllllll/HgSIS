package org.hydrogen.domain.fees;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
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
import org.hydrogen.domain.auth.AuthSecrets;
import org.hydrogen.domain.fees.FeeModels.DistrictSettings;
import org.hydrogen.domain.fees.FeePhase2Models.GatewayDashboardMetrics;
import org.hydrogen.domain.fees.FeePhase2Models.GatewayProfileView;
import org.hydrogen.domain.fees.FeePhase2Models.SaveGatewayProfileRequest;
import org.hydrogen.domain.fees.FeePhase2Models.SettlementImportPreview;
import org.hydrogen.domain.fees.FeePhase2Models.SettlementImportResult;
import org.hydrogen.domain.fees.FeePhase2Models.SettlementImportRow;
import org.hydrogen.spi.payments.PaymentGatewayProvider;
import org.hydrogen.spi.payments.PaymentGatewayProvider.ConnectionCheckResult;
import org.springframework.jdbc.core.simple.JdbcClient;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/**
 * Manages online payment gateway configurations ({@code dbo.fee_payment_gateways}) for RevTrak,
 * Stripe Checkout, eFunds for Schools, and PaySchools, plus settlement reconciliation CSV dry-run
 * and idempotent batch commit.
 *
 * <p>Security &amp; accounting invariants:
 * <ul>
 *   <li>Merchant credentials are encrypted write-only via {@link AuthSecrets} AES-256-GCM bound to
 *       AAD {@code fee_payment_gateways|<districtSlug>|<gatewayId>} and NEVER returned in any view.</li>
 *   <li>Fund 11 (General) and Fund 29 (Student Activity) non-commingling is strictly enforced;
 *       Fund 25 (Food Service) is unconditionally rejected.</li>
 *   <li>Discovers any registered {@link PaymentGatewayProvider} SPI beans and falls back to built-in
 *       simulator mode when no live transport adapter bean is installed.</li>
 * </ul>
 */
public class FeeGatewayConfigService {

    public static final Set<String> VALID_PROVIDER_KEYS = Set.of(
            "revtrak-hosted", "stripe-checkout", "efunds-hosted", "payschools-hosted");
    public static final Set<String> VALID_FUND_SCOPES = Set.of("all", "fund_11", "fund_29");
    public static final Set<String> VALID_MODES = Set.of("sandbox", "live");
    public static final Set<String> VALID_FEE_PAID_BY = Set.of("district", "guardian");

    private static final BigDecimal TEN_THOUSAND = new BigDecimal("10000");
    private static final DateTimeFormatter RCPT_DATE = DateTimeFormatter.ofPattern("yyyyMMdd");
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final TypeReference<Map<String, String>> STR_MAP = new TypeReference<>() {};
    private static final TypeReference<List<Map<String, Object>>> ALLOC_LIST = new TypeReference<>() {};
    private static final int LOCK_TIMEOUT_SECONDS = 10;

    private final FeeAccessService access;
    private final FeeLedgerService ledger;
    private final AppLockService locks;
    private final AuthSecrets authSecrets;
    private final Map<String, PaymentGatewayProvider> spiProviders;
    private final Clock clock;

    public FeeGatewayConfigService(
            FeeAccessService access,
            FeeLedgerService ledger,
            AppLockService locks,
            AuthSecrets authSecrets,
            List<PaymentGatewayProvider> providers) {
        this(access, ledger, locks, authSecrets, providers, Clock.systemUTC());
    }

    public FeeGatewayConfigService(
            FeeAccessService access,
            FeeLedgerService ledger,
            AppLockService locks,
            AuthSecrets authSecrets,
            List<PaymentGatewayProvider> providers,
            Clock clock) {
        this.access = Objects.requireNonNull(access, "access");
        this.ledger = Objects.requireNonNull(ledger, "ledger");
        this.locks = Objects.requireNonNull(locks, "locks");
        this.authSecrets = Objects.requireNonNull(authSecrets, "authSecrets");
        this.clock = Objects.requireNonNull(clock, "clock");
        Map<String, PaymentGatewayProvider> index = new LinkedHashMap<>();
        if (providers != null) {
            for (PaymentGatewayProvider p : providers) {
                if (p != null && p.providerKey() != null && !p.providerKey().isBlank()) {
                    index.put(p.providerKey().trim().toLowerCase(Locale.ROOT), p);
                }
            }
        }
        this.spiProviders = Map.copyOf(index);
    }

    public static String credentialsAad(String districtSlug, long gatewayId) {
        return "fee_payment_gateways|" + normalizeSlug(districtSlug) + "|" + gatewayId;
    }

    /** Exact {@code DECIMAL(10,2)} {@link RoundingMode#HALF_UP} guardian convenience fee computation. */
    public static BigDecimal computeConvenienceFee(GatewayProfileView gateway, BigDecimal subtotal) {
        Objects.requireNonNull(gateway, "gateway");
        BigDecimal base = FeeModels.money(subtotal);
        if (base.signum() <= 0 || !"guardian".equals(gateway.feePaidBy())) {
            return FeeModels.ZERO;
        }
        BigDecimal pctFee = gateway.convenienceFeeBps() > 0
                ? base.multiply(BigDecimal.valueOf(gateway.convenienceFeeBps()))
                        .divide(TEN_THOUSAND, 2, RoundingMode.HALF_UP)
                : FeeModels.ZERO;
        return FeeModels.money(gateway.convenienceFeeFlat().add(pctFee));
    }

    public Optional<PaymentGatewayProvider> findSpiProvider(String providerKey) {
        if (providerKey == null || providerKey.isBlank()) {
            return Optional.empty();
        }
        return Optional.ofNullable(spiProviders.get(providerKey.trim().toLowerCase(Locale.ROOT)));
    }

    // ---- Gateway CRUD & Connection Test ----------------------------------------------------------------

    public List<GatewayProfileView> listGateways(DataSource ds, long actorUserId) {
        Objects.requireNonNull(ds, "ds");
        var desk = access.deskAccessFor(ds, actorUserId);
        if (!desk.moduleEnabled() || !desk.canManageGateways()) {
            throw new SecurityException("Not authorized to manage online payment gateways.");
        }
        return listGatewaysInternal(JdbcClient.create(ds), false);
    }

    public Optional<GatewayProfileView> findGateway(DataSource ds, long actorUserId, long gatewayId) {
        Objects.requireNonNull(ds, "ds");
        var desk = access.deskAccessFor(ds, actorUserId);
        if (!desk.moduleEnabled() || !desk.canManageGateways()) {
            throw new SecurityException("Not authorized to manage online payment gateways.");
        }
        return loadGatewayByIdInternal(JdbcClient.create(ds), gatewayId);
    }

    public GatewayDashboardMetrics loadDashboardMetrics(DataSource ds, long actorUserId) {
        Objects.requireNonNull(ds, "ds");
        var desk = access.deskAccessFor(ds, actorUserId);
        if (!desk.moduleEnabled() || !desk.canManageGateways()) {
            throw new SecurityException("Not authorized to view payment gateway metrics.");
        }
        JdbcClient jdbc = JdbcClient.create(ds);
        List<GatewayProfileView> active = listGatewaysInternal(jdbc, true);
        boolean anyLive = active.stream().anyMatch(g -> "live".equals(g.mode()));
        LocalDateTime sinceUtc = LocalDateTime.ofInstant(clock.instant().minusSeconds(30L * 86400), ZoneOffset.UTC);
        BigDecimal settled30d = jdbc.sql("""
                        SELECT ISNULL(SUM(subtotal_amount), 0.00)
                        FROM dbo.fee_payment_intents
                        WHERE status = N'succeeded'
                          AND settled_at >= ?
                        """)
                .param(sinceUtc)
                .query(BigDecimal.class)
                .optional()
                .orElse(FeeModels.ZERO);
        int disputes = jdbc.sql("SELECT COUNT(*) FROM dbo.fee_payment_intents WHERE status = N'disputed'")
                .query(Integer.class)
                .optional()
                .orElse(0);
        return new GatewayDashboardMetrics(active.size(), anyLive, FeeModels.money(settled30d), disputes);
    }

    public GatewayProfileView saveGateway(
            DataSource ds, String districtSlug, long actorUserId, SaveGatewayProfileRequest req) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(req, "req");
        var desk = access.deskAccessFor(ds, actorUserId);
        if (!desk.moduleEnabled() || !desk.canManageGateways()) {
            throw new SecurityException("Not authorized to manage online payment gateways.");
        }

        String providerKey = FeeLedgerService.requireAllowed(req.providerKey(), VALID_PROVIDER_KEYS, "Provider");
        String displayName = FeeLedgerService.requireNonBlank(req.displayName(), "Display name", 100);
        String fundScope = normalizeAndValidateFundScope(req.fundScope());
        String mode = FeeLedgerService.requireAllowed(req.mode(), VALID_MODES, "Gateway mode");
        String feePaidBy = FeeLedgerService.requireAllowed(req.feePaidBy(), VALID_FEE_PAID_BY, "Convenience fee payer");
        BigDecimal flatFee = FeeLedgerService.requireNonNegative(req.convenienceFeeFlat(), "Flat convenience fee");
        if (req.convenienceFeeBps() < 0 || req.convenienceFeeBps() > 1500) {
            throw new IllegalArgumentException("Convenience fee basis points must be between 0 and 1500.");
        }
        BigDecimal minPayment = req.minPaymentAmount() == null
                ? new BigDecimal("1.00") : FeeModels.money(req.minPaymentAmount());
        if (minPayment.compareTo(new BigDecimal("0.01")) < 0) {
            throw new IllegalArgumentException("Minimum payment amount must be at least $0.01.");
        }

        Map<String, String> cleanCreds = sanitizeCredentials(req.credentials());
        String slug = normalizeSlug(districtSlug);

        long savedId = locks.withTransactionLock(ds, "fees:gateway-config", LOCK_TIMEOUT_SECONDS, jdbc -> {
            try {
                return new ActorContextConnection(ds).callAs(actorUserId, conn -> {
                    if (req.active()) {
                        deactivateConflictingGateways(conn, req.id(), fundScope);
                    }
                    if (req.id() == null || req.id() <= 0) {
                        if (cleanCreds.isEmpty()) {
                            throw new IllegalArgumentException("Merchant credentials are required when creating a payment gateway.");
                        }
                        long insertedId;
                        try (PreparedStatement ps = conn.prepareStatement("""
                                INSERT INTO dbo.fee_payment_gateways
                                    (provider_key, display_name, fund_scope, mode, credentials_ciphertext,
                                     convenience_fee_flat, convenience_fee_bps, fee_paid_by, min_payment_amount, active)
                                VALUES (?, ?, ?, ?, N'__PENDING__', ?, ?, ?, ?, ?);
                                SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                                """)) {
                            ps.setString(1, providerKey);
                            ps.setString(2, displayName);
                            ps.setString(3, fundScope);
                            ps.setString(4, mode);
                            ps.setBigDecimal(5, flatFee);
                            ps.setInt(6, req.convenienceFeeBps());
                            ps.setString(7, feePaidBy);
                            ps.setBigDecimal(8, minPayment);
                            ps.setBoolean(9, req.active());
                            insertedId = FeeLedgerService.readInsertedId(ps);
                        }
                        String encrypted = encryptCredentials(slug, insertedId, cleanCreds);
                        try (PreparedStatement upd = conn.prepareStatement("""
                                UPDATE dbo.fee_payment_gateways
                                SET credentials_ciphertext = ?, updated_at = SYSUTCDATETIME()
                                WHERE id = ?
                                """)) {
                            upd.setString(1, encrypted);
                            upd.setLong(2, insertedId);
                            upd.executeUpdate();
                        }
                        return insertedId;
                    } else {
                        long gwId = req.id();
                        String existingCt = jdbc.sql("SELECT credentials_ciphertext FROM dbo.fee_payment_gateways WHERE id = ?")
                                .param(gwId)
                                .query(String.class)
                                .optional()
                                .orElseThrow(() -> new IllegalArgumentException("Payment gateway not found: " + gwId));
                        String nextCt;
                        if (cleanCreds.isEmpty()) {
                            nextCt = existingCt;
                        } else {
                            // Merge provided non-blank secret fields onto existing decrypted credentials when possible
                            Map<String, String> merged = new LinkedHashMap<>();
                            try {
                                merged.putAll(decryptCredentialsFromCiphertext(slug, gwId, existingCt));
                            } catch (RuntimeException ignored) {
                                // Replace entirely if prior ciphertext cannot be read
                            }
                            merged.putAll(cleanCreds);
                            nextCt = encryptCredentials(slug, gwId, merged);
                        }
                        try (PreparedStatement ps = conn.prepareStatement("""
                                UPDATE dbo.fee_payment_gateways
                                SET provider_key = ?,
                                    display_name = ?,
                                    fund_scope = ?,
                                    mode = ?,
                                    credentials_ciphertext = ?,
                                    convenience_fee_flat = ?,
                                    convenience_fee_bps = ?,
                                    fee_paid_by = ?,
                                    min_payment_amount = ?,
                                    active = ?,
                                    updated_at = SYSUTCDATETIME()
                                WHERE id = ?
                                """)) {
                            ps.setString(1, providerKey);
                            ps.setString(2, displayName);
                            ps.setString(3, fundScope);
                            ps.setString(4, mode);
                            ps.setString(5, nextCt);
                            ps.setBigDecimal(6, flatFee);
                            ps.setInt(7, req.convenienceFeeBps());
                            ps.setString(8, feePaidBy);
                            ps.setBigDecimal(9, minPayment);
                            ps.setBoolean(10, req.active());
                            ps.setLong(11, gwId);
                            ps.executeUpdate();
                        }
                        return gwId;
                    }
                });
            } catch (SQLException e) {
                throw new IllegalStateException("Failed to save payment gateway configuration", e);
            }
        });

        return loadGatewayByIdInternal(JdbcClient.create(ds), savedId).orElseThrow();
    }

    public ConnectionCheckResult testGatewayConnection(
            DataSource ds, String districtSlug, long actorUserId, long gatewayId) {
        Objects.requireNonNull(ds, "ds");
        var desk = access.deskAccessFor(ds, actorUserId);
        if (!desk.moduleEnabled() || !desk.canManageGateways()) {
            throw new SecurityException("Not authorized to test payment gateways.");
        }
        GatewayProfileView gw = loadGatewayByIdInternal(JdbcClient.create(ds), gatewayId)
                .orElseThrow(() -> new IllegalArgumentException("Payment gateway not found: " + gatewayId));
        Map<String, String> creds = decryptCredentials(ds, districtSlug, gatewayId);
        Optional<PaymentGatewayProvider> spi = findSpiProvider(gw.providerKey());
        if (spi.isPresent()) {
            return spi.get().testConnection(creds);
        }
        return new ConnectionCheckResult(
                true,
                gw.mode(),
                "Built-in simulator verified (" + gw.providerLabel() + " · " + gw.mode() + " · encrypted credentials readable)");
    }

    // ---- Settlement Reconciliation CSV Dry-Run & Idempotent Commit -------------------------------------

    public SettlementImportPreview previewSettlementCsv(
            DataSource ds, long actorUserId, long gatewayId, String csvContent) {
        Objects.requireNonNull(ds, "ds");
        var desk = access.deskAccessFor(ds, actorUserId);
        if (!desk.moduleEnabled() || !desk.canManageGateways()) {
            throw new SecurityException("Not authorized to preview payment settlement imports.");
        }
        JdbcClient jdbc = JdbcClient.create(ds);
        GatewayProfileView gw = loadGatewayByIdInternal(jdbc, gatewayId)
                .orElseThrow(() -> new IllegalArgumentException("Payment gateway not found: " + gatewayId));
        return evaluateSettlementCsvInternal(jdbc, gw, csvContent);
    }

    public SettlementImportResult commitSettlementCsv(
            DataSource ds, long actorUserId, long gatewayId, String csvContent) {
        Objects.requireNonNull(ds, "ds");
        var desk = access.deskAccessFor(ds, actorUserId);
        if (!desk.moduleEnabled() || !desk.canManageGateways()) {
            throw new SecurityException("Not authorized to commit payment settlement imports.");
        }
        return locks.withTransactionLock(ds, "fees:settlement:" + gatewayId, LOCK_TIMEOUT_SECONDS, jdbc -> {
            GatewayProfileView gw = loadGatewayByIdInternal(jdbc, gatewayId)
                    .orElseThrow(() -> new IllegalArgumentException("Payment gateway not found: " + gatewayId));
            SettlementImportPreview preview = evaluateSettlementCsvInternal(jdbc, gw, csvContent);
            DistrictSettings settings = ledger.loadSettings(ds);

            int skippedAlready = preview.alreadySettledCount();
            int skippedUnmatched = preview.unmatchedCount();

            try {
                return new ActorContextConnection(ds).callAs(actorUserId, conn -> {
                    int sCount = 0;
                    int dupCount = skippedAlready;
                    int unmCount = skippedUnmatched;
                    BigDecimal sumSettled = FeeModels.ZERO;
                    List<Long> rcpts = new ArrayList<>();

                    for (SettlementImportRow row : preview.rows()) {
                        if (!"matched".equals(row.status())) {
                            continue;
                        }
                        // Re-check idempotency inside locked transaction
                        boolean already = jdbc.sql("""
                                        SELECT COUNT(*) FROM dbo.fee_payment_webhook_events
                                        WHERE gateway_id = ? AND provider_event_id = ?
                                        """).params(gatewayId, row.externalPaymentRef()).query(Integer.class).single() > 0;
                        if (already) {
                            dupCount++;
                            continue;
                        }

                        Long intentId = null;
                        List<SettlementAllocation> allocs = new ArrayList<>();
                        long receiptSchoolId = 0L;
                        String payerName = row.studentDisplayName() != null ? row.studentDisplayName() : "Online Payer";

                        if (row.intentUuid() != null && !row.intentUuid().isBlank()) {
                            record IntentRow(long id, String status, String allocJson, BigDecimal subtotal, String payerDisplay) {}
                            Optional<IntentRow> intentOpt = jdbc.sql("""
                                            SELECT pi.id, pi.status, pi.allocations_json, pi.subtotal_amount, u.display_name
                                            FROM dbo.fee_payment_intents AS pi
                                            JOIN dbo.users AS u ON u.id = pi.payer_user_id
                                            WHERE pi.intent_uuid = ? AND pi.gateway_id = ?
                                            """)
                                    .params(row.intentUuid(), gatewayId)
                                    .query((rs, n) -> new IntentRow(
                                            rs.getLong("id"), rs.getString("status"), rs.getString("allocations_json"),
                                            rs.getBigDecimal("subtotal_amount"), rs.getString("display_name")))
                                    .optional();
                            if (intentOpt.isPresent()) {
                                IntentRow ir = intentOpt.get();
                                if ("succeeded".equals(ir.status())) {
                                    dupCount++;
                                    continue;
                                }
                                intentId = ir.id();
                                payerName = ir.payerDisplay();
                                allocs.addAll(loadIntentAllocations(jdbc, ir.allocJson()));
                            }
                        }

                        if (allocs.isEmpty() && row.obligationId() != null) {
                            Optional<SettlementAllocation> obOpt = loadSingleObligationAllocation(
                                    jdbc, row.obligationId(), row.grossAmount(), gw.fundScope());
                            if (obOpt.isPresent()) {
                                allocs.add(obOpt.get());
                            }
                        }

                        if (allocs.isEmpty() && row.studentId() != null) {
                            allocs.addAll(allocateAcrossStudentObligations(
                                    jdbc, row.studentId(), row.grossAmount(), gw.fundScope()));
                        }

                        if (allocs.isEmpty()) {
                            unmCount++;
                            continue;
                        }

                        receiptSchoolId = allocs.getFirst().schoolId();
                        BigDecimal allocSum = allocs.stream()
                                .map(SettlementAllocation::amount)
                                .reduce(FeeModels.ZERO, BigDecimal::add);
                        allocSum = FeeModels.money(allocSum);

                        // Acquire per-student locks in ascending order
                        Map<Long, List<SettlementAllocation>> byStudent = new TreeMap<>();
                        for (SettlementAllocation a : allocs) {
                            byStudent.computeIfAbsent(a.studentId(), k -> new ArrayList<>()).add(a);
                        }
                        for (Long stuId : byStudent.keySet()) {
                            acquireInlineTransactionLock(jdbc, "fees:student:" + stuId);
                        }

                        LocalDate postDate = row.settledDate() != null ? row.settledDate() : LocalDate.now(clock.withZone(ZoneOffset.UTC));
                        String rcptNo = nextReceiptNumber(jdbc, postDate);
                        String tenderJson = JSON.writeValueAsString(List.of(Map.of(
                                "type", "online_card",
                                "amount", allocSum.toPlainString(),
                                "authRef", row.externalPaymentRef())));

                        long receiptId = jdbc.sql("""
                                        SET NOCOUNT ON;
                                        INSERT INTO dbo.fee_receipts
                                            (receipt_number, school_id, drawer_id, payment_intent_id, payer_name,
                                             payer_guardian_id, total_amount, tender_summary_json, cashier_user_id,
                                             receipt_note, status)
                                        VALUES (?, ?, NULL, ?, ?, NULL, ?, ?, ?, ?, N'active');
                                        SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                                        """)
                                .params(rcptNo, receiptSchoolId,
                                        new org.springframework.jdbc.core.SqlParameterValue(java.sql.Types.BIGINT, intentId),
                                        payerName, allocSum, tenderJson, actorUserId,
                                        "Settlement CSV (" + gw.providerLabel() + " · " + row.externalPaymentRef() + ")")
                                .query(Long.class)
                                .single();

                        BigDecimal remainingFee = FeeModels.money(row.gatewayFeeAmount());
                        for (var stuEntry : byStudent.entrySet()) {
                            long stuId = stuEntry.getKey();
                            List<SettlementAllocation> stuAllocs = stuEntry.getValue();
                            BigDecimal stuTotal = FeeModels.money(stuAllocs.stream()
                                    .map(SettlementAllocation::amount).reduce(FeeModels.ZERO, BigDecimal::add));
                            long acctId = ledger.ensureAccount(jdbc, stuId);
                            SettlementAllocation first = stuAllocs.getFirst();
                            String memo = "Online settlement (" + rcptNo + " · " + row.externalPaymentRef() + ")";
                            long txnId = ledger.postLedgerTxn(jdbc, acctId, stuId, first.schoolId(), first.schoolYearId(),
                                    "payment", "online_settlement_csv", stuTotal.negate(), "online_card",
                                    null, row.externalPaymentRef(), stuAllocs.size() == 1 ? first.obligationId() : null,
                                    receiptId, null, intentId, null, null, memo, actorUserId);

                            for (SettlementAllocation a : stuAllocs) {
                                ledger.insertAllocation(jdbc, txnId, a.obligationId(), a.amount().negate());
                                BigDecimal curRem = FeeModels.money(jdbc.sql(
                                                "SELECT remaining_balance FROM dbo.fee_student_obligations WHERE id = ?")
                                        .param(a.obligationId()).query(BigDecimal.class).single());
                                BigDecimal newRem = FeeModels.money(curRem.subtract(a.amount()).max(FeeModels.ZERO));
                                String nextStatus = newRem.signum() == 0 ? "paid" : "partially_paid";
                                jdbc.sql("""
                                        UPDATE dbo.fee_student_obligations
                                        SET paid_amount = paid_amount + ?, remaining_balance = ?,
                                            status = ?, updated_at = SYSUTCDATETIME()
                                        WHERE id = ?
                                        """).params(a.amount(), newRem, nextStatus, a.obligationId()).update();

                                BigDecimal feeShare = remainingFee.signum() > 0
                                        ? remainingFee.min(a.amount().subtract(new BigDecimal("0.01")).max(FeeModels.ZERO))
                                        : FeeModels.ZERO;
                                remainingFee = FeeModels.money(remainingFee.subtract(feeShare));
                                postOnlinePaymentGl(jdbc, settings, txnId, a.schoolId(), a.schoolYearId(), postDate,
                                        a.fundCode(), a.glRevenueAccount(), a.amount(), feeShare,
                                        "Settlement " + rcptNo + " - " + a.description());
                            }
                        }

                        if (intentId != null) {
                            LocalDateTime nowUtc = LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
                            jdbc.sql("""
                                    UPDATE dbo.fee_payment_intents
                                    SET status = N'succeeded', receipt_id = ?, settled_at = ?, updated_at = ?
                                    WHERE id = ?
                                    """).params(receiptId, nowUtc, nowUtc, intentId).update();
                        }

                        String rowHash = sha256Hex(gatewayId + "|" + row.externalPaymentRef() + "|" + allocSum.toPlainString());
                        LocalDateTime processedUtc = LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
                        jdbc.sql("""
                                INSERT INTO dbo.fee_payment_webhook_events
                                    (gateway_id, provider_event_id, event_type, intent_id, payload_sha256, processed_at)
                                VALUES (?, ?, N'settlement.csv_imported', ?, ?, ?)
                                """)
                                .params(gatewayId, row.externalPaymentRef(),
                                        new org.springframework.jdbc.core.SqlParameterValue(java.sql.Types.BIGINT, intentId),
                                        rowHash, processedUtc)
                                .update();

                        sCount++;
                        sumSettled = FeeModels.money(sumSettled.add(allocSum));
                        rcpts.add(receiptId);
                    }
                    return new SettlementImportResult(gatewayId, sCount, dupCount, unmCount, sumSettled, rcpts);
                });
            } catch (SQLException e) {
                throw new IllegalStateException("Failed to commit settlement CSV batch", e);
            }
        });
    }

    // ---- Package-Private Helpers (shared with FeeOnlineCheckoutService) --------------------------------

    List<GatewayProfileView> listActiveGatewaysInternal(DataSource ds) {
        return listGatewaysInternal(JdbcClient.create(ds), true);
    }

    List<GatewayProfileView> listActiveGatewaysByProviderInternal(JdbcClient jdbc, String providerKey) {
        String key = providerKey == null ? "" : providerKey.trim().toLowerCase(Locale.ROOT);
        return jdbc.sql("""
                        SELECT id, provider_key, display_name, fund_scope, mode,
                               CASE WHEN credentials_ciphertext IS NOT NULL AND LEN(credentials_ciphertext) > 0 THEN 1 ELSE 0 END AS has_creds,
                               convenience_fee_flat, convenience_fee_bps, fee_paid_by, min_payment_amount, active, updated_at
                        FROM dbo.fee_payment_gateways
                        WHERE provider_key = ? AND active = 1
                        ORDER BY id ASC
                        """)
                .param(key)
                .query(this::mapGatewayView)
                .list();
    }

    Optional<GatewayProfileView> loadGatewayByIdInternal(JdbcClient jdbc, long gatewayId) {
        return jdbc.sql("""
                        SELECT id, provider_key, display_name, fund_scope, mode,
                               CASE WHEN credentials_ciphertext IS NOT NULL AND LEN(credentials_ciphertext) > 0 THEN 1 ELSE 0 END AS has_creds,
                               convenience_fee_flat, convenience_fee_bps, fee_paid_by, min_payment_amount, active, updated_at
                        FROM dbo.fee_payment_gateways
                        WHERE id = ?
                        """)
                .param(gatewayId)
                .query(this::mapGatewayView)
                .optional();
    }

    Map<String, String> decryptCredentials(DataSource ds, String districtSlug, long gatewayId) {
        String raw = JdbcClient.create(ds)
                .sql("SELECT credentials_ciphertext FROM dbo.fee_payment_gateways WHERE id = ?")
                .param(gatewayId)
                .query(String.class)
                .optional()
                .orElseThrow(() -> new IllegalArgumentException("Payment gateway not found: " + gatewayId));
        return decryptCredentialsFromCiphertext(normalizeSlug(districtSlug), gatewayId, raw);
    }

    void postOnlinePaymentGl(
            JdbcClient jdbc,
            DistrictSettings settings,
            long txnId,
            long schoolId,
            long schoolYearId,
            LocalDate postingDate,
            String fundCode,
            String glRevenueAccount,
            BigDecimal grossAmount,
            BigDecimal districtAbsorbedGatewayFee,
            String description) {
        BigDecimal gross = FeeModels.money(grossAmount);
        BigDecimal fee = FeeModels.money(districtAbsorbedGatewayFee);
        String cashGl = FeeLedgerService.cashGlForFund(settings, fundCode);
        String creditGl = "modified_accrual".equals(settings.glAccountingBasis())
                ? FeeLedgerService.arGlForFund(settings, fundCode)
                : glRevenueAccount;
        if (fee.signum() > 0 && fee.compareTo(gross) < 0) {
            BigDecimal netCash = FeeModels.money(gross.subtract(fee));
            String feeGl = (settings.defaultGatewayFeeGl() != null && !settings.defaultGatewayFeeGl().isBlank())
                    ? settings.defaultGatewayFeeGl()
                    : "11-0252-7410-000-0000-00000";
            String eem = ledger.loadSchoolEemCode(jdbc, schoolId);
            java.sql.Date postDt = java.sql.Date.valueOf(postingDate);
            String desc = description.length() > 200 ? description.substring(0, 200) : description;
            // Dr Cash (net), Dr Gateway Fee Expense (fee), Cr Revenue/AR (gross) -> Debits == Credits!
            jdbc.sql("""
                    INSERT INTO dbo.fee_gl_journal_lines
                        (ledger_txn_id, school_id, school_year_id, posting_date, fund_code, function_code,
                         object_code, school_eem_code, gl_account_string, debit_amount, credit_amount, line_description)
                    VALUES (?, ?, ?, ?, ?, NULL, NULL, ?, ?, ?, 0.00, ?)
                    """).params(txnId, schoolId, schoolYearId, postDt, fundCode, eem, cashGl, netCash, desc).update();
            jdbc.sql("""
                    INSERT INTO dbo.fee_gl_journal_lines
                        (ledger_txn_id, school_id, school_year_id, posting_date, fund_code, function_code,
                         object_code, school_eem_code, gl_account_string, debit_amount, credit_amount, line_description)
                    VALUES (?, ?, ?, ?, ?, N'0252', N'7410', ?, ?, ?, 0.00, ?)
                    """).params(txnId, schoolId, schoolYearId, postDt, fundCode, eem, feeGl, fee, "Merchant fee - " + desc).update();
            jdbc.sql("""
                    INSERT INTO dbo.fee_gl_journal_lines
                        (ledger_txn_id, school_id, school_year_id, posting_date, fund_code, function_code,
                         object_code, school_eem_code, gl_account_string, debit_amount, credit_amount, line_description)
                    VALUES (?, ?, ?, ?, ?, NULL, NULL, ?, ?, 0.00, ?, ?)
                    """).params(txnId, schoolId, schoolYearId, postDt, fundCode, eem, creditGl, gross, desc).update();
        } else {
            ledger.postBalancedGlLines(jdbc, txnId, schoolId, schoolYearId, postingDate,
                    fundCode, null, null, cashGl, creditGl, gross, description);
        }
    }

    static String nextReceiptNumber(JdbcClient jdbc, LocalDate date) {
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

    static void acquireInlineTransactionLock(JdbcClient jdbc, String resourceKey) {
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

    static boolean fundMatchesScope(String fundScope, String fundCode) {
        if ("25".equals(fundCode)) {
            return false;
        }
        return switch (fundScope == null ? "all" : fundScope) {
            case "fund_11" -> "11".equals(fundCode);
            case "fund_29" -> "29".equals(fundCode);
            default -> true;
        };
    }

    static String sha256Hex(String text) {
        return sha256Hex(text.getBytes(StandardCharsets.UTF_8));
    }

    static String sha256Hex(byte[] bytes) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(bytes);
            return HexFormat.of().formatHex(digest);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    // ---- Internal Helpers ------------------------------------------------------------------------------

    private record SettlementAllocation(
            long studentId,
            long schoolId,
            long schoolYearId,
            long obligationId,
            String fundCode,
            String glRevenueAccount,
            String description,
            BigDecimal amount) {}

    private List<GatewayProfileView> listGatewaysInternal(JdbcClient jdbc, boolean activeOnly) {
        String sql = """
                SELECT id, provider_key, display_name, fund_scope, mode,
                       CASE WHEN credentials_ciphertext IS NOT NULL AND LEN(credentials_ciphertext) > 0 THEN 1 ELSE 0 END AS has_creds,
                       convenience_fee_flat, convenience_fee_bps, fee_paid_by, min_payment_amount, active, updated_at
                FROM dbo.fee_payment_gateways
                """ + (activeOnly ? " WHERE active = 1 " : "") + " ORDER BY active DESC, fund_scope ASC, id ASC";
        return jdbc.sql(sql).query(this::mapGatewayView).list();
    }

    private GatewayProfileView mapGatewayView(ResultSet rs, int rowNum) throws SQLException {
        String providerKey = rs.getString("provider_key");
        LocalDateTime upd = rs.getObject("updated_at", LocalDateTime.class);
        return new GatewayProfileView(
                rs.getLong("id"),
                providerKey,
                rs.getString("display_name"),
                rs.getString("fund_scope"),
                rs.getString("mode"),
                rs.getInt("has_creds") == 1,
                findSpiProvider(providerKey).isPresent(),
                rs.getBigDecimal("convenience_fee_flat"),
                rs.getInt("convenience_fee_bps"),
                rs.getString("fee_paid_by"),
                rs.getBigDecimal("min_payment_amount"),
                rs.getBoolean("active"),
                upd != null ? upd.toInstant(ZoneOffset.UTC) : Instant.now());
    }

    private SettlementImportPreview evaluateSettlementCsvInternal(
            JdbcClient jdbc, GatewayProfileView gw, String csvContent) {
        if (csvContent == null || csvContent.isBlank()) {
            throw new IllegalArgumentException("Settlement CSV content is empty.");
        }
        String cleaned = csvContent.startsWith("\uFEFF") ? csvContent.substring(1) : csvContent;
        List<String> lines = cleaned.lines()
                .map(String::trim)
                .filter(l -> !l.isEmpty())
                .toList();
        if (lines.size() < 2) {
            throw new IllegalArgumentException("Settlement CSV must include a header row and at least one payment row.");
        }

        List<String> headers = parseCsvLine(lines.getFirst()).stream()
                .map(h -> h.trim().toLowerCase(Locale.ROOT).replace(' ', '_'))
                .toList();
        int idxRef = firstHeaderIndex(headers, "external_payment_ref", "provider_event_id", "transaction_id", "payment_ref", "reference");
        int idxIntent = firstHeaderIndex(headers, "intent_uuid", "checkout_intent", "session_token");
        int idxSis = firstHeaderIndex(headers, "sis_id", "student_sis_id", "student_number");
        int idxOb = firstHeaderIndex(headers, "obligation_id", "fee_obligation_id");
        int idxGross = firstHeaderIndex(headers, "gross_amount", "amount", "payment_amount");
        int idxFee = firstHeaderIndex(headers, "gateway_fee", "processing_fee", "fee_amount");
        int idxDate = firstHeaderIndex(headers, "settled_date", "settlement_date", "posting_date", "date");

        if (idxRef < 0 || idxGross < 0) {
            throw new IllegalArgumentException(
                    "Settlement CSV must include 'external_payment_ref' (or 'transaction_id') and 'gross_amount' (or 'amount') columns.");
        }

        int matched = 0;
        int alreadySettled = 0;
        int unmatched = 0;
        BigDecimal totalGross = FeeModels.ZERO;
        BigDecimal totalFee = FeeModels.ZERO;
        BigDecimal totalNet = FeeModels.ZERO;
        List<SettlementImportRow> rows = new ArrayList<>();

        for (int i = 1; i < lines.size(); i++) {
            int lineNo = i + 1;
            List<String> cols = parseCsvLine(lines.get(i));
            String ref = colAt(cols, idxRef);
            String intentUuid = colAt(cols, idxIntent);
            String sisId = colAt(cols, idxSis);
            String obRaw = colAt(cols, idxOb);
            String grossRaw = colAt(cols, idxGross);
            String feeRaw = colAt(cols, idxFee);
            String dateRaw = colAt(cols, idxDate);

            if (ref.isBlank()) {
                unmatched++;
                rows.add(new SettlementImportRow(lineNo, "", intentUuid, sisId, null, null, null,
                        FeeModels.ZERO, FeeModels.ZERO, FeeModels.ZERO, null, "unmatched", "Missing external payment reference"));
                continue;
            }
            BigDecimal gross;
            BigDecimal fee;
            try {
                gross = FeeModels.money(new BigDecimal(grossRaw.replace("$", "").replace(",", "")));
                fee = feeRaw.isBlank() ? FeeModels.ZERO
                        : FeeModels.money(new BigDecimal(feeRaw.replace("$", "").replace(",", "")));
            } catch (NumberFormatException e) {
                unmatched++;
                rows.add(new SettlementImportRow(lineNo, ref, intentUuid, sisId, null, null, null,
                        FeeModels.ZERO, FeeModels.ZERO, FeeModels.ZERO, null, "unmatched", "Invalid decimal amount"));
                continue;
            }
            if (gross.signum() <= 0 || fee.signum() < 0) {
                unmatched++;
                rows.add(new SettlementImportRow(lineNo, ref, intentUuid, sisId, null, null, null,
                        gross.max(FeeModels.ZERO), fee.max(FeeModels.ZERO), FeeModels.ZERO, null, "unmatched",
                        "Gross amount must be positive and fee non-negative"));
                continue;
            }
            LocalDate settledDate = LocalDate.now(clock.withZone(ZoneOffset.UTC));
            if (!dateRaw.isBlank()) {
                try {
                    settledDate = LocalDate.parse(dateRaw);
                } catch (DateTimeParseException ignored) {
                    // Fallback to UTC today
                }
            }
            BigDecimal net = FeeModels.money(gross.subtract(fee).max(FeeModels.ZERO));

            // 1. Check webhook/settlement event deduplication table
            boolean eventExists = jdbc.sql("""
                            SELECT COUNT(*) FROM dbo.fee_payment_webhook_events
                            WHERE gateway_id = ? AND provider_event_id = ?
                            """).params(gw.id(), ref).query(Integer.class).single() > 0;
            if (eventExists) {
                alreadySettled++;
                rows.add(new SettlementImportRow(lineNo, ref, intentUuid, sisId, null, null, null,
                        gross, fee, net, settledDate, "already_settled", "Already settled (duplicate reference skipped)"));
                continue;
            }

            // 2. Match by intent_uuid first
            if (!intentUuid.isBlank()) {
                record IntentCheck(long id, String status, BigDecimal subtotal, String payer) {}
                Optional<IntentCheck> intentOpt = jdbc.sql("""
                                SELECT pi.id, pi.status, pi.subtotal_amount, u.display_name
                                FROM dbo.fee_payment_intents AS pi
                                JOIN dbo.users AS u ON u.id = pi.payer_user_id
                                WHERE pi.intent_uuid = ? AND pi.gateway_id = ?
                                """)
                        .params(intentUuid, gw.id())
                        .query((rs, n) -> new IntentCheck(
                                rs.getLong("id"), rs.getString("status"),
                                rs.getBigDecimal("subtotal_amount"), rs.getString("display_name")))
                        .optional();
                if (intentOpt.isPresent()) {
                    IntentCheck ic = intentOpt.get();
                    if ("succeeded".equals(ic.status())) {
                        alreadySettled++;
                        rows.add(new SettlementImportRow(lineNo, ref, intentUuid, sisId, null, ic.payer(), null,
                                gross, fee, net, settledDate, "already_settled", "Checkout intent already settled"));
                    } else {
                        matched++;
                        totalGross = FeeModels.money(totalGross.add(gross));
                        totalFee = FeeModels.money(totalFee.add(fee));
                        totalNet = FeeModels.money(totalNet.add(net));
                        rows.add(new SettlementImportRow(lineNo, ref, intentUuid, sisId, null, ic.payer(), null,
                                gross, fee, net, settledDate, "matched", "Matched pending checkout intent"));
                    }
                    continue;
                }
            }

            // 3. Match by explicit obligation_id
            Long parsedObId = null;
            if (!obRaw.isBlank()) {
                try {
                    parsedObId = Long.parseLong(obRaw);
                } catch (NumberFormatException ignored) {
                    parsedObId = null;
                }
            }
            if (parsedObId != null) {
                Optional<SettlementAllocation> obAlloc = loadSingleObligationAllocation(jdbc, parsedObId, gross, gw.fundScope());
                if (obAlloc.isPresent()) {
                    String stuName = loadStudentName(jdbc, obAlloc.get().studentId());
                    matched++;
                    totalGross = FeeModels.money(totalGross.add(gross));
                    totalFee = FeeModels.money(totalFee.add(fee));
                    totalNet = FeeModels.money(totalNet.add(net));
                    rows.add(new SettlementImportRow(lineNo, ref, intentUuid, sisId, obAlloc.get().studentId(), stuName,
                            parsedObId, gross, fee, net, settledDate, "matched",
                            "Matched obligation #" + parsedObId + " (Fund " + obAlloc.get().fundCode() + ")"));
                    continue;
                }
                unmatched++;
                rows.add(new SettlementImportRow(lineNo, ref, intentUuid, sisId, null, null, parsedObId,
                        gross, fee, net, settledDate, "unmatched",
                        "Obligation #" + parsedObId + " does not match " + gw.fundScopeLabel()));
                continue;
            }

            // 4. Match by sis_id against oldest open obligations matching gateway fund_scope
            if (!sisId.isBlank()) {
                record StuMatch(long id, String name) {}
                Optional<StuMatch> stuOpt = jdbc.sql("""
                                SELECT id, (last_name COLLATE DATABASE_DEFAULT + N', ' + first_name COLLATE DATABASE_DEFAULT) AS display_name
                                FROM dbo.students
                                WHERE sis_id = ?
                                """)
                        .param(sisId)
                        .query((rs, n) -> new StuMatch(rs.getLong("id"), rs.getString("display_name")))
                        .optional();
                if (stuOpt.isPresent()) {
                    List<SettlementAllocation> allocs = allocateAcrossStudentObligations(
                            jdbc, stuOpt.get().id(), gross, gw.fundScope());
                    if (!allocs.isEmpty()) {
                        matched++;
                        totalGross = FeeModels.money(totalGross.add(gross));
                        totalFee = FeeModels.money(totalFee.add(fee));
                        totalNet = FeeModels.money(totalNet.add(net));
                        rows.add(new SettlementImportRow(lineNo, ref, intentUuid, sisId, stuOpt.get().id(),
                                stuOpt.get().name(), allocs.getFirst().obligationId(), gross, fee, net, settledDate,
                                "matched", "Matched " + allocs.size() + " open obligation(s) for " + sisId));
                        continue;
                    }
                }
            }

            unmatched++;
            rows.add(new SettlementImportRow(lineNo, ref, intentUuid, sisId, null, null, parsedObId,
                    gross, fee, net, settledDate, "unmatched",
                    "No matching open obligation in " + gw.fundScopeLabel()));
        }

        return new SettlementImportPreview(
                gw.id(), gw.displayName(), matched, alreadySettled, unmatched,
                totalGross, totalFee, totalNet, rows);
    }

    private Optional<SettlementAllocation> loadSingleObligationAllocation(
            JdbcClient jdbc, long obligationId, BigDecimal amount, String fundScope) {
        return jdbc.sql("""
                        SELECT id, student_id, school_id, school_year_id, fund_code, gl_revenue_account,
                               description, remaining_balance
                        FROM dbo.fee_student_obligations
                        WHERE id = ? AND remaining_balance > 0.00 AND status IN (N'open', N'partially_paid')
                        """)
                .param(obligationId)
                .query((rs, n) -> new SettlementAllocation(
                        rs.getLong("student_id"), rs.getLong("school_id"), rs.getLong("school_year_id"),
                        rs.getLong("id"), rs.getString("fund_code"), rs.getString("gl_revenue_account"),
                        rs.getString("description"), FeeModels.money(rs.getBigDecimal("remaining_balance"))))
                .optional()
                .filter(a -> fundMatchesScope(fundScope, a.fundCode()) && amount.compareTo(a.amount()) <= 0)
                .map(a -> new SettlementAllocation(
                        a.studentId(), a.schoolId(), a.schoolYearId(), a.obligationId(),
                        a.fundCode(), a.glRevenueAccount(), a.description(), FeeModels.money(amount)));
    }

    private List<SettlementAllocation> allocateAcrossStudentObligations(
            JdbcClient jdbc, long studentId, BigDecimal grossAmount, String fundScope) {
        List<SettlementAllocation> openObs = jdbc.sql("""
                        SELECT id, student_id, school_id, school_year_id, fund_code, gl_revenue_account,
                               description, remaining_balance
                        FROM dbo.fee_student_obligations
                        WHERE student_id = ?
                          AND remaining_balance > 0.00
                          AND status IN (N'open', N'partially_paid')
                        ORDER BY ISNULL(due_on, '9999-12-31') ASC, id ASC
                        """)
                .param(studentId)
                .query((rs, n) -> new SettlementAllocation(
                        rs.getLong("student_id"), rs.getLong("school_id"), rs.getLong("school_year_id"),
                        rs.getLong("id"), rs.getString("fund_code"), rs.getString("gl_revenue_account"),
                        rs.getString("description"), FeeModels.money(rs.getBigDecimal("remaining_balance"))))
                .list();

        BigDecimal remaining = FeeModels.money(grossAmount);
        List<SettlementAllocation> allocated = new ArrayList<>();
        for (SettlementAllocation ob : openObs) {
            if (!fundMatchesScope(fundScope, ob.fundCode()) || remaining.signum() <= 0) {
                continue;
            }
            BigDecimal apply = remaining.min(ob.amount());
            if (apply.signum() > 0) {
                allocated.add(new SettlementAllocation(
                        ob.studentId(), ob.schoolId(), ob.schoolYearId(), ob.obligationId(),
                        ob.fundCode(), ob.glRevenueAccount(), ob.description(), apply));
                remaining = FeeModels.money(remaining.subtract(apply));
            }
        }
        return remaining.signum() == 0 ? allocated : List.of();
    }

    private List<SettlementAllocation> loadIntentAllocations(JdbcClient jdbc, String allocationsJson) {
        List<Map<String, Object>> parsed = JSON.readValue(allocationsJson, ALLOC_LIST);
        List<SettlementAllocation> out = new ArrayList<>();
        for (Map<String, Object> item : parsed) {
            long obId = ((Number) item.get("obligationId")).longValue();
            BigDecimal amt = FeeModels.money(new BigDecimal(item.get("amount").toString()));
            Optional<SettlementAllocation> ob = jdbc.sql("""
                            SELECT id, student_id, school_id, school_year_id, fund_code, gl_revenue_account, description
                            FROM dbo.fee_student_obligations
                            WHERE id = ?
                            """)
                    .param(obId)
                    .query((rs, n) -> new SettlementAllocation(
                            rs.getLong("student_id"), rs.getLong("school_id"), rs.getLong("school_year_id"),
                            rs.getLong("id"), rs.getString("fund_code"), rs.getString("gl_revenue_account"),
                            rs.getString("description"), amt))
                    .optional();
            ob.ifPresent(out::add);
        }
        return out;
    }

    private String loadStudentName(JdbcClient jdbc, long studentId) {
        return jdbc.sql("""
                        SELECT (last_name COLLATE DATABASE_DEFAULT + N', ' + first_name COLLATE DATABASE_DEFAULT)
                        FROM dbo.students WHERE id = ?
                        """).param(studentId).query(String.class).optional().orElse("Student #" + studentId);
    }

    private void deactivateConflictingGateways(java.sql.Connection conn, Long excludeId, String fundScope) throws SQLException {
        String sql;
        if ("all".equals(fundScope)) {
            // Activating an 'all' gateway deactivates any other active gateway to keep routing unambiguous
            sql = excludeId != null && excludeId > 0
                    ? "UPDATE dbo.fee_payment_gateways SET active = 0, updated_at = SYSUTCDATETIME() WHERE active = 1 AND id <> ?"
                    : "UPDATE dbo.fee_payment_gateways SET active = 0, updated_at = SYSUTCDATETIME() WHERE active = 1";
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                if (excludeId != null && excludeId > 0) ps.setLong(1, excludeId);
                ps.executeUpdate();
            }
        } else {
            // Activating fund_11 or fund_29 deactivates same scope and any 'all' gateway
            sql = excludeId != null && excludeId > 0
                    ? "UPDATE dbo.fee_payment_gateways SET active = 0, updated_at = SYSUTCDATETIME() WHERE active = 1 AND fund_scope IN (?, N'all') AND id <> ?"
                    : "UPDATE dbo.fee_payment_gateways SET active = 0, updated_at = SYSUTCDATETIME() WHERE active = 1 AND fund_scope IN (?, N'all')";
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, fundScope);
                if (excludeId != null && excludeId > 0) ps.setLong(2, excludeId);
                ps.executeUpdate();
            }
        }
    }

    private String encryptCredentials(String slug, long gatewayId, Map<String, String> creds) {
        String json = JSON.writeValueAsString(creds);
        byte[] encrypted = authSecrets.encrypt(json.getBytes(StandardCharsets.UTF_8), credentialsAad(slug, gatewayId));
        return Base64.getEncoder().encodeToString(encrypted);
    }

    private Map<String, String> decryptCredentialsFromCiphertext(String slug, long gatewayId, String base64Ciphertext) {
        if (base64Ciphertext == null || base64Ciphertext.isBlank()) {
            return Map.of();
        }
        byte[] raw = Base64.getDecoder().decode(base64Ciphertext.trim());
        byte[] plain = authSecrets.decrypt(raw, credentialsAad(slug, gatewayId));
        return JSON.readValue(new String(plain, StandardCharsets.UTF_8), STR_MAP);
    }

    private static Map<String, String> sanitizeCredentials(Map<String, String> raw) {
        Map<String, String> out = new LinkedHashMap<>();
        if (raw == null) return out;
        for (var e : raw.entrySet()) {
            if (e.getKey() != null && !e.getKey().isBlank() && e.getValue() != null && !e.getValue().isBlank()) {
                out.put(e.getKey().trim(), e.getValue().trim());
            }
        }
        return out;
    }

    private static String normalizeAndValidateFundScope(String raw) {
        if (raw == null || raw.isBlank()) {
            return "all";
        }
        String clean = raw.trim().toLowerCase(Locale.ROOT);
        if (clean.contains("25") || clean.contains("cafeteria") || clean.contains("food")) {
            throw new IllegalArgumentException(
                    "Fund 25 (Food Service) accounts cannot be configured in Fees; use Fund 11 General or Fund 29 Student activity to prevent commingling.");
        }
        if ("11".equals(clean)) clean = "fund_11";
        if ("29".equals(clean)) clean = "fund_29";
        if (!VALID_FUND_SCOPES.contains(clean)) {
            throw new IllegalArgumentException("Unsupported fund scope: " + raw + " (use all, fund_11, or fund_29).");
        }
        return clean;
    }

    private static String normalizeSlug(String slug) {
        if (slug == null || slug.isBlank()) {
            throw new IllegalArgumentException("District slug is required.");
        }
        return slug.trim().toLowerCase(Locale.ROOT);
    }

    private static List<String> parseCsvLine(String line) {
        List<String> out = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        boolean inQuotes = false;
        for (int i = 0; i < line.length(); i++) {
            char c = line.charAt(i);
            if (inQuotes) {
                if (c == '"') {
                    if (i + 1 < line.length() && line.charAt(i + 1) == '"') {
                        cur.append('"');
                        i++;
                    } else {
                        inQuotes = false;
                    }
                } else {
                    cur.append(c);
                }
            } else {
                if (c == '"') {
                    inQuotes = true;
                } else if (c == ',') {
                    out.add(cur.toString().trim());
                    cur.setLength(0);
                } else {
                    cur.append(c);
                }
            }
        }
        out.add(cur.toString().trim());
        return out;
    }

    private static int firstHeaderIndex(List<String> headers, String... candidates) {
        for (String c : candidates) {
            int idx = headers.indexOf(c);
            if (idx >= 0) return idx;
        }
        return -1;
    }

    private static String colAt(List<String> cols, int idx) {
        if (idx < 0 || idx >= cols.size()) return "";
        return cols.get(idx) == null ? "" : cols.get(idx).trim();
    }
}
