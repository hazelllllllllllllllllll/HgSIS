package org.hydrogen.domain.cafeteria;

import static org.hydrogen.domain.cafeteria.CafeteriaPhase2Models.centsToDollars;
import static org.hydrogen.domain.cafeteria.CafeteriaPhase2Models.formatUsd;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.sql.Date;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Time;
import java.sql.Types;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import javax.sql.DataSource;
import org.hydrogen.db.audit.ActorContextConnection;
import org.hydrogen.db.lock.AppLockService;
import org.hydrogen.domain.auth.AuthSecrets;
import org.hydrogen.domain.cafeteria.CafeteriaAccessService.DeskAccess;
import org.hydrogen.domain.cafeteria.CafeteriaPhase2Models.*;
import org.hydrogen.domain.portals.PortalAccessService;
import org.hydrogen.domain.portals.PortalAccessService.AccessDecision;
import org.hydrogen.spi.payments.PaymentGatewayProvider;
import org.hydrogen.spi.payments.PaymentGatewayProvider.CheckoutRequest;
import org.hydrogen.spi.payments.PaymentGatewayProvider.CheckoutSession;
import org.hydrogen.spi.payments.PaymentGatewayProvider.ConnectionCheckResult;
import org.hydrogen.spi.payments.PaymentGatewayProvider.LineAllocation;
import org.hydrogen.spi.payments.PaymentGatewayProvider.VerifiedWebhookEvent;
import org.springframework.jdbc.core.SqlParameterValue;
import org.springframework.jdbc.core.simple.JdbcClient;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/**
 * Operational meal accounts, manual cash/check deposits, blind cashier shift closeout,
 * morning Classroom Lunch Counts &amp; Kitchen Prep Dashboard, and Parent Portal online prepayment
 * service for Cafeteria Phase 2 ({@code V026}/{@code V027}).
 *
 * <p>Enforces:
 * <ul>
 *   <li>Strict zero-overt-identification and zero meal-shaming alternate-meal flags;</li>
 *   <li>True blind cashier shift closeout: expected drawer totals are strictly omitted ({@code null})
 *       while a shift is {@code open} and revealed only after physical cash/check counts are submitted;</li>
 *   <li>Per-student {@link AppLockService} serialization for all deposits and append-only
 *       {@code dbo.cafeteria_ledger_transactions} entries;</li>
 *   <li>Dynamic exclusion of full-day absent students ({@code V007} {@code dbo.daily_attendances})
 *       from Kitchen Prep totals without mutating teacher count rows;</li>
 *   <li>Strict FERPA Age-18 enforcement via {@link PortalAccessService} for Parent Portal prepayments.</li>
 * </ul>
 */
public class CafeteriaAccountAndShiftService {

    public static final int MAX_WEBHOOK_BYTES = 256 * 1024;
    private static final Set<String> VALID_GATEWAY_MODES = Set.of("sandbox", "live");
    private static final Set<String> VALID_FEE_PAID_BY = Set.of("guardian", "district");
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final TypeReference<Map<String, String>> STR_MAP = new TypeReference<>() {};
    private static final TypeReference<List<Map<String, Object>>> ALLOC_LIST = new TypeReference<>() {};
    private static final int LOCK_TIMEOUT_SECONDS = 10;

    private final CafeteriaAccessService access;
    private final AppLockService locks;
    private final PortalAccessService portalAccess;
    private final Clock clock;
    private final ZoneId districtZone;
    private final AuthSecrets authSecrets;
    private final Map<String, PaymentGatewayProvider> spiProviders;

    public CafeteriaAccountAndShiftService(
            CafeteriaAccessService access,
            AppLockService locks,
            PortalAccessService portalAccess) {
        this(access, locks, portalAccess,
                Clock.system(PortalAccessService.DISTRICT_ZONE), PortalAccessService.DISTRICT_ZONE,
                null, List.of());
    }

    public CafeteriaAccountAndShiftService(
            CafeteriaAccessService access,
            AppLockService locks,
            PortalAccessService portalAccess,
            Clock clock,
            ZoneId districtZone) {
        this(access, locks, portalAccess, clock, districtZone, null, List.of());
    }

    public CafeteriaAccountAndShiftService(
            CafeteriaAccessService access,
            AppLockService locks,
            PortalAccessService portalAccess,
            Clock clock,
            ZoneId districtZone,
            AuthSecrets authSecrets,
            List<PaymentGatewayProvider> paymentGatewayProviders) {
        this.access = Objects.requireNonNull(access, "access");
        this.locks = Objects.requireNonNull(locks, "locks");
        this.portalAccess = Objects.requireNonNull(portalAccess, "portalAccess");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.districtZone = Objects.requireNonNull(districtZone, "districtZone");
        this.authSecrets = authSecrets;
        Map<String, PaymentGatewayProvider> index = new LinkedHashMap<>();
        if (paymentGatewayProviders != null) {
            for (PaymentGatewayProvider provider : paymentGatewayProviders) {
                if (provider != null && provider.providerKey() != null && !provider.providerKey().isBlank()) {
                    index.put(provider.providerKey().trim().toLowerCase(Locale.ROOT), provider);
                }
            }
        }
        this.spiProviders = Map.copyOf(index);
    }

    /** Request to create or update a district cafeteria online payment gateway profile. */
    public record SaveCafeteriaGatewayRequest(
            String providerKey,
            String displayName,
            String mode,
            Map<String, String> credentials,
            int convenienceFeeFlatCents,
            int convenienceFeeBps,
            String feePaidBy,
            int minDepositCents,
            int maxDepositCents,
            boolean active) {

        public SaveCafeteriaGatewayRequest {
            credentials = credentials == null ? Map.of() : Map.copyOf(credentials);
        }
    }

    /** Sanitized view of a cafeteria payment gateway profile (write-only credentials never returned). */
    public record CafeteriaGatewayView(
            long id,
            String providerKey,
            String displayName,
            String mode,
            boolean hasCredentials,
            boolean spiAdapterInstalled,
            int convenienceFeeFlatCents,
            int convenienceFeeBps,
            String feePaidBy,
            int minDepositCents,
            int maxDepositCents,
            boolean active,
            Instant updatedAt) {}

    /** Outcome of handling an inbound signed cafeteria payment webhook. */
    public record CafeteriaWebhookResult(
            boolean accepted,
            boolean duplicateIgnored,
            String providerKey,
            String providerEventId,
            String eventType,
            String intentUuid,
            Long intentId,
            int creditedCents,
            String message) {}

    public static String credentialsAad(String districtSlug, long gatewayId) {
        return "cafeteria_payment_gateways|" + normalizeSlug(districtSlug) + "|" + gatewayId;
    }

    public Optional<PaymentGatewayProvider> findSpiProvider(String providerKey) {
        if (providerKey == null || providerKey.isBlank()) {
            return Optional.empty();
        }
        return Optional.ofNullable(spiProviders.get(providerKey.trim().toLowerCase(Locale.ROOT)));
    }

    // ---- 1. Student Meal Accounts, Deposits & Thresholds -----------------------------------------------

    /** Lists operational meal accounts within the user's school reach (zero Free/Reduced/Paid labels). */
    public List<MealAccountRow> listAccounts(
            DataSource ds, long actorUserId, Long schoolId, String query, String balanceFilter) {
        Objects.requireNonNull(ds, "ds");
        DeskAccess desk = requireOperationalAccess(ds, actorUserId, schoolId, false);
        if (!desk.canViewAccounts() && !desk.canOperatePos() && !desk.canVoidAdjust()) {
            throw new SecurityException("Not authorized to view meal accounts.");
        }

        JdbcClient jdbc = JdbcClient.create(ds);
        int districtLowThreshold = jdbc.sql(
                        "SELECT low_balance_threshold_cents FROM dbo.cafeteria_district_settings WHERE id = 1")
                .query(Integer.class)
                .optional()
                .orElse(500);

        StringBuilder sql = new StringBuilder("""
                SELECT COALESCE(a.id, 0) AS account_id,
                       COALESCE(a.account_type, N'student') AS account_type,
                       s.id AS student_id,
                       s.sis_id,
                       (s.first_name + N' ' + s.last_name) AS display_name,
                       s.grade_level,
                       s.school_id,
                       sc.name AS school_name,
                       COALESCE(a.balance_cents, 0) AS balance_cents,
                       COALESCE(a.parent_low_balance_threshold_cents, ?) AS eff_threshold,
                       COALESCE(a.alacarte_blocked, 0) AS alacarte_blocked,
                       COALESCE(a.second_meal_blocked, 0) AS second_meal_blocked,
                       a.daily_alacarte_limit_cents,
                       a.parent_cashier_note,
                       COALESCE(a.status, N'active') AS status
                FROM dbo.students AS s
                JOIN dbo.schools AS sc ON sc.id = s.school_id
                LEFT JOIN dbo.cafeteria_accounts AS a
                       ON a.student_id = s.id AND a.account_type = N'student'
                WHERE s.status = N'active'
                """);
        List<Object> params = new ArrayList<>();
        params.add(districtLowThreshold);

        if (schoolId != null && schoolId > 0) {
            sql.append(" AND s.school_id = ?");
            params.add(schoolId);
        } else if (!desk.districtWide()) {
            if (desk.schoolIds().isEmpty()) {
                return List.of();
            }
            sql.append(" AND s.school_id IN (");
            CafeteriaPosService.appendPlaceholders(sql, desk.schoolIds().size());
            sql.append(")");
            params.addAll(desk.schoolIds());
        }

        String q = query == null ? "" : query.trim();
        if (!q.isEmpty()) {
            String like = "%" + q + "%";
            sql.append(" AND (s.sis_id LIKE ? OR s.last_name LIKE ? OR s.first_name LIKE ? OR COALESCE(a.barcode_token, N'') LIKE ?)");
            params.add(like);
            params.add(like);
            params.add(like);
            params.add(like);
        }

        String bf = balanceFilter == null ? "" : balanceFilter.trim().toLowerCase(Locale.ROOT);
        switch (bf) {
            case "negative" -> sql.append(" AND COALESCE(a.balance_cents, 0) < 0");
            case "low" -> sql.append(" AND COALESCE(a.balance_cents, 0) <= COALESCE(a.parent_low_balance_threshold_cents, ?)");
            case "positive" -> sql.append(" AND COALESCE(a.balance_cents, 0) > 0");
            default -> { /* all */ }
        }
        if ("low".equals(bf)) {
            params.add(districtLowThreshold);
        }

        sql.append(" ORDER BY s.last_name ASC, s.first_name ASC");

        return jdbc.sql(sql.toString()).params(params)
                .query((rs, n) -> {
                    long bal = rs.getLong("balance_cents");
                    int threshold = rs.getInt("eff_threshold");
                    int dl = rs.getInt("daily_alacarte_limit_cents");
                    Integer dailyLimit = rs.wasNull() ? null : dl;
                    return new MealAccountRow(
                            rs.getLong("account_id"),
                            rs.getString("account_type"),
                            rs.getLong("student_id"),
                            rs.getString("sis_id"),
                            rs.getString("display_name"),
                            rs.getString("grade_level"),
                            rs.getLong("school_id"),
                            rs.getString("school_name"),
                            bal,
                            centsToDollars(bal),
                            threshold,
                            bal <= threshold,
                            bal < 0,
                            rs.getBoolean("alacarte_blocked"),
                            rs.getBoolean("second_meal_blocked"),
                            dailyLimit,
                            rs.getString("parent_cashier_note"),
                            rs.getString("status"));
                })
                .list();
    }

    /** Lists recent append-only ledger transactions for one meal account. */
    public List<LedgerEntryRow> listAccountLedger(DataSource ds, long actorUserId, long accountId, int limit) {
        Objects.requireNonNull(ds, "ds");
        DeskAccess desk = requireOperationalAccess(ds, actorUserId, null, false);
        if (!desk.canViewAccounts() && !desk.canOperatePos() && !desk.canVoidAdjust()) {
            throw new SecurityException("Not authorized to view meal account ledger.");
        }
        JdbcClient jdbc = JdbcClient.create(ds);
        Long acctSchool = jdbc.sql("""
                        SELECT COALESCE(s.school_id, a.school_id)
                        FROM dbo.cafeteria_accounts AS a
                        LEFT JOIN dbo.students AS s ON s.id = a.student_id
                        WHERE a.id = ?
                        """)
                .param(accountId)
                .query(Long.class)
                .optional()
                .orElseThrow(() -> new IllegalArgumentException("Meal account not found: " + accountId));
        if (acctSchool != null && !desk.allowsSchool(acctSchool)) {
            throw new SecurityException("Account is outside your school reach.");
        }
        int capped = Math.max(1, Math.min(limit <= 0 ? 50 : limit, 200));
        return jdbc.sql("""
                        SELECT TOP (?) id, account_id, entry_type, amount_cents, balance_after_cents,
                               sale_id, shift_id, external_ref, memo, created_at
                        FROM dbo.cafeteria_ledger_transactions
                        WHERE account_id = ?
                        ORDER BY created_at DESC, id DESC
                        """)
                .params(capped, accountId)
                .query((rs, n) -> {
                    long amt = rs.getLong("amount_cents");
                    long bal = rs.getLong("balance_after_cents");
                    long sid = rs.getLong("sale_id");
                    Long saleIdVal = rs.wasNull() ? null : sid;
                    long shid = rs.getLong("shift_id");
                    Long shiftIdVal = rs.wasNull() ? null : shid;
                    LocalDateTime created = rs.getObject("created_at", LocalDateTime.class);
                    return new LedgerEntryRow(
                            rs.getLong("id"),
                            rs.getLong("account_id"),
                            rs.getString("entry_type"),
                            amt,
                            centsToDollars(amt),
                            bal,
                            centsToDollars(bal),
                            saleIdVal,
                            shiftIdVal,
                            rs.getString("external_ref"),
                            rs.getString("memo"),
                            created == null ? null : created.toInstant(ZoneOffset.UTC));
                })
                .list();
    }

    /**
     * Posts a manual cash or check deposit to a student's meal account under per-student {@link AppLockService}.
     *
     * <p>If {@code shiftId} is provided and references an open shift at the student's school, atomically
     * increments {@code expected_cash_cents} or {@code expected_check_cents} for blind shift reconciliation.
     */
    public LedgerEntryRow recordDeposit(
            DataSource ds,
            long actorUserId,
            long studentId,
            String method,
            int amountCents,
            Long shiftId,
            String externalRef,
            String memo) {
        Objects.requireNonNull(ds, "ds");
        if (studentId <= 0) {
            throw new IllegalArgumentException("studentId must be positive.");
        }
        if (amountCents <= 0) {
            throw new IllegalArgumentException("Deposit amount must be positive.");
        }
        String cleanMethod = method == null ? "cash" : method.trim().toLowerCase(Locale.ROOT);
        String entryType = switch (cleanMethod) {
            case "cash", "deposit_cash" -> "deposit_cash";
            case "check", "deposit_check" -> "deposit_check";
            default -> throw new IllegalArgumentException("Deposit method must be cash or check.");
        };

        JdbcClient outer = JdbcClient.create(ds);
        long studentSchoolId = outer.sql("SELECT school_id FROM dbo.students WHERE id = ? AND status = N'active'")
                .param(studentId)
                .query(Long.class)
                .optional()
                .orElseThrow(() -> new IllegalArgumentException("Active student not found: " + studentId));

        DeskAccess desk = requireOperationalAccess(ds, actorUserId, studentSchoolId, false);
        if (!desk.canOperatePos() && !desk.canVoidAdjust()) {
            throw new SecurityException("Not authorized to record meal account deposits.");
        }

        Instant now = clock.instant();
        LocalDateTime nowUtc = LocalDateTime.ofInstant(now, ZoneOffset.UTC);
        String cleanRef = (externalRef == null || externalRef.isBlank()) ? null : externalRef.trim();
        String cleanMemo = (memo == null || memo.isBlank())
                ? ("deposit_check".equals(entryType) ? "Check deposit" : "Cash deposit")
                : memo.trim();

        return locks.withTransactionLock(ds, "cafeteria:student:" + studentId, LOCK_TIMEOUT_SECONDS, jdbc -> {
            long accountId = CafeteriaPosService.ensureStudentAccount(ds, actorUserId, studentId, studentSchoolId);
            long currentBal = jdbc.sql("SELECT balance_cents FROM dbo.cafeteria_accounts WHERE id = ?")
                    .param(accountId)
                    .query(Long.class)
                    .single();
            long newBal = currentBal + amountCents;

            if (shiftId != null && shiftId > 0) {
                record ShiftCheck(long schoolId, String status) {}
                ShiftCheck sh = jdbc.sql("SELECT school_id, status FROM dbo.cafeteria_pos_shifts WHERE id = ?")
                        .param(shiftId)
                        .query((rs, n) -> new ShiftCheck(rs.getLong("school_id"), rs.getString("status")))
                        .optional()
                        .orElseThrow(() -> new IllegalArgumentException("Shift not found: " + shiftId));
                if (sh.schoolId() != studentSchoolId) {
                    throw new SecurityException("Shift belongs to a different school.");
                }
                if (!"open".equals(sh.status())) {
                    throw new IllegalStateException("Cannot attach deposit to a closed shift.");
                }
            }

            try {
                return new ActorContextConnection(ds).callAs(actorUserId, conn -> {
                    try (PreparedStatement ps = conn.prepareStatement("""
                            UPDATE dbo.cafeteria_accounts
                            SET balance_cents = ?, balance_dollars = ?, updated_at = ?
                            WHERE id = ?
                            """)) {
                        ps.setLong(1, newBal);
                        ps.setBigDecimal(2, centsToDollars(newBal));
                        ps.setObject(3, nowUtc);
                        ps.setLong(4, accountId);
                        ps.executeUpdate();
                    }

                    long txnId;
                    try (PreparedStatement ps = conn.prepareStatement("""
                            INSERT INTO dbo.cafeteria_ledger_transactions (
                                account_id, entry_type, amount_cents, amount_dollars,
                                balance_after_cents, balance_after_dollars,
                                shift_id, external_ref, memo, created_by_user_id, created_at
                            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                            """, Statement.RETURN_GENERATED_KEYS)) {
                        ps.setLong(1, accountId);
                        ps.setString(2, entryType);
                        ps.setLong(3, amountCents);
                        ps.setBigDecimal(4, centsToDollars(amountCents));
                        ps.setLong(5, newBal);
                        ps.setBigDecimal(6, centsToDollars(newBal));
                        if (shiftId != null && shiftId > 0) {
                            ps.setLong(7, shiftId);
                        } else {
                            ps.setNull(7, Types.BIGINT);
                        }
                        if (cleanRef != null) {
                            ps.setString(8, cleanRef);
                        } else {
                            ps.setNull(8, Types.NVARCHAR);
                        }
                        ps.setString(9, cleanMemo);
                        ps.setLong(10, actorUserId);
                        ps.setObject(11, nowUtc);
                        ps.executeUpdate();
                        try (ResultSet keys = ps.getGeneratedKeys()) {
                            keys.next();
                            txnId = keys.getLong(1);
                        }
                    }

                    if (shiftId != null && shiftId > 0) {
                        String col = "deposit_check".equals(entryType) ? "expected_check_cents" : "expected_cash_cents";
                        try (PreparedStatement ps = conn.prepareStatement(
                                "UPDATE dbo.cafeteria_pos_shifts SET " + col + " = " + col + " + ? WHERE id = ?")) {
                            ps.setLong(1, amountCents);
                            ps.setLong(2, shiftId);
                            ps.executeUpdate();
                        }
                    }

                    return new LedgerEntryRow(
                            txnId, accountId, entryType, amountCents, centsToDollars(amountCents),
                            newBal, centsToDollars(newBal), null, shiftId, cleanRef, cleanMemo, now);
                });
            } catch (SQLException e) {
                throw new IllegalStateException("Failed to record meal account deposit.", e);
            }
        });
    }

    /** Updates district low-balance alert threshold and a la carte floor (zero alternate-meal flags). */
    public void updateBalanceThresholds(
            DataSource ds, long actorUserId, int lowBalanceThresholdCents, int blockAlacarteBelowCents) {
        Objects.requireNonNull(ds, "ds");
        DeskAccess desk = access.deskAccessFor(ds, actorUserId);
        if (!desk.moduleEnabled() || (!desk.canManageSettings() && !desk.canLowBalanceAlerts())) {
            throw new SecurityException("Not authorized to update meal balance thresholds.");
        }
        LocalDateTime nowUtc = LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
        try {
            new ActorContextConnection(ds).runAs(actorUserId, conn -> {
                try (PreparedStatement ps = conn.prepareStatement("""
                        UPDATE dbo.cafeteria_district_settings
                        SET low_balance_threshold_cents = ?,
                            block_alacarte_below_cents = ?,
                            updated_by_user_id = ?,
                            updated_at = ?
                        WHERE id = 1
                        """)) {
                    ps.setInt(1, lowBalanceThresholdCents);
                    ps.setInt(2, blockAlacarteBelowCents);
                    ps.setLong(3, actorUserId);
                    ps.setObject(4, nowUtc);
                    ps.executeUpdate();
                }
            });
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to update meal balance thresholds.", e);
        }
    }

    // ---- 2. Cashier Shifts & True Blind Closeout -------------------------------------------------------

    /**
     * Opens a new cashier shift drawer.
     *
     * <p>The returned {@link OpenShiftView} strictly omits expected cash/check totals ({@code null}) while open.
     */
    public OpenShiftView openShift(
            DataSource ds,
            long actorUserId,
            long schoolId,
            String terminalLabel,
            String mealPeriod,
            int openingFloatCents) {
        Objects.requireNonNull(ds, "ds");
        DeskAccess desk = requireOperationalAccess(ds, actorUserId, schoolId, true);
        if (!desk.canOperatePos()) {
            throw new SecurityException("Not authorized to open a cashier shift.");
        }
        if (openingFloatCents < 0) {
            throw new IllegalArgumentException("Opening float must not be negative.");
        }
        String terminal = (terminalLabel == null || terminalLabel.isBlank()) ? "Line 1" : terminalLabel.trim();
        String period = normalizeShiftMealPeriod(mealPeriod);
        LocalDate serviceDate = LocalDate.now(clock.withZone(districtZone));
        Instant now = clock.instant();
        LocalDateTime nowUtc = LocalDateTime.ofInstant(now, ZoneOffset.UTC);

        long shiftId;
        try {
            shiftId = new ActorContextConnection(ds).callAs(actorUserId, conn -> {
                try (PreparedStatement ps = conn.prepareStatement("""
                        INSERT INTO dbo.cafeteria_pos_shifts (
                            school_id, terminal_label, service_date, meal_period, cashier_user_id,
                            opened_at, opening_float_cents, expected_cash_cents, expected_check_cents, status
                        ) VALUES (?, ?, ?, ?, ?, ?, ?, 0, 0, N'open')
                        """, Statement.RETURN_GENERATED_KEYS)) {
                    ps.setLong(1, schoolId);
                    ps.setString(2, terminal);
                    ps.setDate(3, Date.valueOf(serviceDate));
                    ps.setString(4, period);
                    ps.setLong(5, actorUserId);
                    ps.setObject(6, nowUtc);
                    ps.setInt(7, openingFloatCents);
                    ps.executeUpdate();
                    try (ResultSet keys = ps.getGeneratedKeys()) {
                        keys.next();
                        return keys.getLong(1);
                    }
                }
            });
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to open cashier shift.", e);
        }

        return listShifts(ds, actorUserId, schoolId).stream()
                .filter(s -> s.shiftId() == shiftId)
                .findFirst()
                .orElseThrow(() -> new IllegalStateException("Opened shift could not be reloaded."));
    }

    /**
     * Lists cashier shifts within reach.
     *
     * <p><b>True blind closeout invariant:</b> for every shift whose {@code status} is {@code "open"},
     * {@code expectedCashDollars}, {@code expectedCheckDollars}, and {@code varianceDollars} are strictly {@code null}.
     */
    public List<OpenShiftView> listShifts(DataSource ds, long actorUserId, Long schoolId) {
        Objects.requireNonNull(ds, "ds");
        DeskAccess desk = requireOperationalAccess(ds, actorUserId, schoolId, false);
        if (!desk.canOperatePos() && !desk.canViewAccounts() && !desk.canVoidAdjust()) {
            throw new SecurityException("Not authorized to view cashier shifts.");
        }
        JdbcClient jdbc = JdbcClient.create(ds);
        int alertCents = jdbc.sql("SELECT shift_variance_alert_cents FROM dbo.cafeteria_district_settings WHERE id = 1")
                .query(Integer.class)
                .optional()
                .orElse(200);

        StringBuilder sql = new StringBuilder("""
                SELECT sh.id, sh.school_id, sc.name AS school_name, sh.terminal_label, sh.service_date,
                       sh.meal_period, sh.cashier_user_id, u.display_name AS cashier_name,
                       sh.opening_float_cents, sh.expected_cash_cents, sh.expected_check_cents,
                       sh.counted_cash_cents, sh.counted_check_cents, sh.variance_cents,
                       sh.status, sh.opened_at, sh.closed_at, sh.notes
                FROM dbo.cafeteria_pos_shifts AS sh
                JOIN dbo.schools AS sc ON sc.id = sh.school_id
                JOIN dbo.users AS u ON u.id = sh.cashier_user_id
                WHERE 1 = 1
                """);
        List<Object> params = new ArrayList<>();
        if (schoolId != null && schoolId > 0) {
            sql.append(" AND sh.school_id = ?");
            params.add(schoolId);
        } else if (!desk.districtWide()) {
            if (desk.schoolIds().isEmpty()) {
                return List.of();
            }
            sql.append(" AND sh.school_id IN (");
            CafeteriaPosService.appendPlaceholders(sql, desk.schoolIds().size());
            sql.append(")");
            params.addAll(desk.schoolIds());
        }
        // Cashiers without void/view-accounts oversight see only their own shifts.
        if (!desk.canVoidAdjust() && !desk.canViewAccounts()) {
            sql.append(" AND sh.cashier_user_id = ?");
            params.add(actorUserId);
        }
        sql.append(" ORDER BY CASE WHEN sh.status = N'open' THEN 0 ELSE 1 END, sh.opened_at DESC, sh.id DESC");

        return jdbc.sql(sql.toString()).params(params)
                .query((rs, n) -> mapShiftView(rs, alertCents))
                .list();
    }

    /** Finds the currently open shift for a cashier at a school (omitting expected totals). */
    public Optional<OpenShiftView> findOpenShiftForCashier(DataSource ds, long actorUserId, long schoolId) {
        return listShifts(ds, actorUserId, schoolId).stream()
                .filter(s -> "open".equals(s.status()) && s.cashierUserId() == actorUserId)
                .findFirst();
    }

    /**
     * Submits physical cash and check counts to close an open shift blindly and reveals computed variance.
     *
     * <p>Expected drawer cash includes {@code opening_float_cents + expected_cash_cents}.
     */
    public BlindCloseoutResult closeShiftBlind(
            DataSource ds,
            long actorUserId,
            long shiftId,
            int countedCashCents,
            int countedCheckCents,
            String notes) {
        Objects.requireNonNull(ds, "ds");
        if (countedCashCents < 0 || countedCheckCents < 0) {
            throw new IllegalArgumentException("Counted cash and check amounts must not be negative.");
        }
        JdbcClient outer = JdbcClient.create(ds);
        record ShiftOwner(long schoolId, long cashierUserId, String status) {}
        ShiftOwner owner = outer.sql("SELECT school_id, cashier_user_id, status FROM dbo.cafeteria_pos_shifts WHERE id = ?")
                .param(shiftId)
                .query((rs, n) -> new ShiftOwner(
                        rs.getLong("school_id"), rs.getLong("cashier_user_id"), rs.getString("status")))
                .optional()
                .orElseThrow(() -> new IllegalArgumentException("Shift not found: " + shiftId));

        DeskAccess desk = requireOperationalAccess(ds, actorUserId, owner.schoolId(), false);
        if (!desk.canVoidAdjust() && !(desk.canOperatePos() && owner.cashierUserId() == actorUserId)) {
            throw new SecurityException("Not authorized to close this cashier shift.");
        }

        int alertThreshold = outer.sql("SELECT shift_variance_alert_cents FROM dbo.cafeteria_district_settings WHERE id = 1")
                .query(Integer.class)
                .optional()
                .orElse(200);

        Instant now = clock.instant();
        LocalDateTime nowUtc = LocalDateTime.ofInstant(now, ZoneOffset.UTC);
        String cleanNotes = (notes == null || notes.isBlank()) ? null : notes.trim();

        return locks.withTransactionLock(ds, "cafeteria:shift:" + shiftId, LOCK_TIMEOUT_SECONDS, jdbc -> {
            record ShiftAmounts(int openingFloat, long expectedCash, long expectedCheck, String status) {}
            ShiftAmounts amounts = jdbc.sql("""
                            SELECT opening_float_cents, expected_cash_cents, expected_check_cents, status
                            FROM dbo.cafeteria_pos_shifts
                            WHERE id = ?
                            """)
                    .param(shiftId)
                    .query((rs, n) -> new ShiftAmounts(
                            rs.getInt("opening_float_cents"),
                            rs.getLong("expected_cash_cents"),
                            rs.getLong("expected_check_cents"),
                            rs.getString("status")))
                    .single();
            if (!"open".equals(amounts.status())) {
                throw new IllegalStateException("Shift is already closed.");
            }

            long expectedDrawerCash = amounts.openingFloat() + amounts.expectedCash();
            long expectedChecks = amounts.expectedCheck();
            long varianceCents = (countedCashCents - expectedDrawerCash) + (countedCheckCents - expectedChecks);
            boolean exceedsAlert = Math.abs(varianceCents) > alertThreshold;

            try {
                new ActorContextConnection(ds).runAs(actorUserId, conn -> {
                    try (PreparedStatement ps = conn.prepareStatement("""
                            UPDATE dbo.cafeteria_pos_shifts
                            SET counted_cash_cents = ?,
                                counted_check_cents = ?,
                                variance_cents = ?,
                                status = N'submitted',
                                closed_at = ?,
                                notes = ?
                            WHERE id = ?
                            """)) {
                        ps.setLong(1, countedCashCents);
                        ps.setLong(2, countedCheckCents);
                        ps.setLong(3, varianceCents);
                        ps.setObject(4, nowUtc);
                        if (cleanNotes != null) {
                            ps.setString(5, cleanNotes);
                        } else {
                            ps.setNull(5, Types.NVARCHAR);
                        }
                        ps.setLong(6, shiftId);
                        ps.executeUpdate();
                    }
                });
            } catch (SQLException e) {
                throw new IllegalStateException("Failed to close cashier shift.", e);
            }

            return new BlindCloseoutResult(
                    shiftId,
                    "submitted",
                    amounts.openingFloat(),
                    expectedDrawerCash,
                    expectedChecks,
                    countedCashCents,
                    countedCheckCents,
                    varianceCents,
                    centsToDollars(expectedDrawerCash),
                    centsToDollars(expectedChecks),
                    centsToDollars(countedCashCents),
                    centsToDollars(countedCheckCents),
                    centsToDollars(varianceCents),
                    exceedsAlert,
                    alertThreshold,
                    cleanNotes);
        });
    }

    /** Dual-control supervisor verification of a submitted cashier shift closeout. */
    public OpenShiftView verifyShift(DataSource ds, long actorUserId, long shiftId, String notes) {
        Objects.requireNonNull(ds, "ds");
        JdbcClient jdbc = JdbcClient.create(ds);
        record ShiftMeta(long schoolId, long cashierUserId, String status) {}
        ShiftMeta meta = jdbc.sql("SELECT school_id, cashier_user_id, status FROM dbo.cafeteria_pos_shifts WHERE id = ?")
                .param(shiftId)
                .query((rs, n) -> new ShiftMeta(
                        rs.getLong("school_id"), rs.getLong("cashier_user_id"), rs.getString("status")))
                .optional()
                .orElseThrow(() -> new IllegalArgumentException("Shift not found: " + shiftId));
        DeskAccess desk = requireOperationalAccess(ds, actorUserId, meta.schoolId(), false);
        if (!desk.canVoidAdjust()) {
            throw new SecurityException("Not authorized to verify cashier shift closeouts.");
        }
        if (meta.cashierUserId() == actorUserId) {
            throw new IllegalStateException("Dual-control verification requires a different user than the shift cashier.");
        }
        if (!"submitted".equals(meta.status())) {
            throw new IllegalStateException("Only submitted shifts can be verified.");
        }
        LocalDateTime nowUtc = LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
        try {
            new ActorContextConnection(ds).runAs(actorUserId, conn -> {
                try (PreparedStatement ps = conn.prepareStatement("""
                        UPDATE dbo.cafeteria_pos_shifts
                        SET status = N'verified', verified_by_user_id = ?, verified_at = ?,
                            notes = COALESCE(?, notes)
                        WHERE id = ?
                        """)) {
                    ps.setLong(1, actorUserId);
                    ps.setObject(2, nowUtc);
                    if (notes != null && !notes.isBlank()) {
                        ps.setString(3, notes.trim());
                    } else {
                        ps.setNull(3, Types.NVARCHAR);
                    }
                    ps.setLong(4, shiftId);
                    ps.executeUpdate();
                }
            });
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to verify cashier shift.", e);
        }
        return listShifts(ds, actorUserId, meta.schoolId()).stream()
                .filter(s -> s.shiftId() == shiftId)
                .findFirst()
                .orElseThrow(() -> new IllegalStateException("Verified shift could not be reloaded."));
    }

    // ---- 3. Classroom Lunch Counts & Kitchen Prep Dashboard --------------------------------------------

    /** Lists published daily classroom lunch options for a school and service date. */
    public List<ClassroomMenuOption> listClassroomMenuOptions(
            DataSource ds, long actorUserId, long schoolId, LocalDate serviceDate) {
        Objects.requireNonNull(ds, "ds");
        requireClassroomCountAccess(ds, actorUserId, schoolId, null);
        LocalDate date = serviceDate != null ? serviceDate : LocalDate.now(clock.withZone(districtZone));
        return JdbcClient.create(ds).sql("""
                        SELECT id, menu_item_id, short_code, option_label
                        FROM dbo.cafeteria_menu_cycles
                        WHERE school_id = ?
                          AND service_date = ?
                          AND meal_period = N'lunch'
                          AND available_for_classroom_count = 1
                          AND active = 1
                        ORDER BY sort_order ASC, id ASC
                        """)
                .params(schoolId, Date.valueOf(date))
                .query((rs, n) -> new ClassroomMenuOption(
                        rs.getLong("id"),
                        rs.getLong("menu_item_id"),
                        rs.getString("short_code"),
                        rs.getString("option_label")))
                .list();
    }

    /** Loads a homeroom section's student roster with current lunch selections and V007 absence status. */
    public List<ClassroomStudentOption> loadClassroomRoster(
            DataSource ds, long actorUserId, long schoolId, long sectionId, LocalDate serviceDate) {
        Objects.requireNonNull(ds, "ds");
        requireClassroomCountAccess(ds, actorUserId, schoolId, sectionId);
        LocalDate date = serviceDate != null ? serviceDate : LocalDate.now(clock.withZone(districtZone));
        return JdbcClient.create(ds).sql("""
                        SELECT s.id, s.sis_id, (s.first_name + N' ' + s.last_name) AS display_name,
                               s.grade_level,
                               CASE WHEN da.daily_status IN (N'absent_excused', N'absent_unexcused') THEN 1 ELSE 0 END AS is_absent,
                               cc.choice_type,
                               cc.menu_cycle_id
                        FROM dbo.student_schedules AS ss
                        JOIN dbo.sections AS sec ON sec.id = ss.section_id
                        JOIN dbo.students AS s ON s.id = ss.student_id
                        LEFT JOIN dbo.daily_attendances AS da
                               ON da.student_id = s.id AND da.attendance_date = ?
                        LEFT JOIN dbo.cafeteria_classroom_counts AS cc
                               ON cc.student_id = s.id AND cc.service_date = ?
                        WHERE ss.section_id = ?
                          AND sec.school_id = ?
                          AND ss.status = N'active'
                          AND s.status = N'active'
                        ORDER BY s.last_name ASC, s.first_name ASC
                        """)
                .params(Date.valueOf(date), Date.valueOf(date), sectionId, schoolId)
                .query((rs, n) -> {
                    long mcid = rs.getLong("menu_cycle_id");
                    Long cycleId = rs.wasNull() ? null : mcid;
                    return new ClassroomStudentOption(
                            rs.getLong("id"),
                            rs.getString("sis_id"),
                            rs.getString("display_name"),
                            rs.getString("grade_level"),
                            rs.getInt("is_absent") == 1,
                            rs.getString("choice_type"),
                            cycleId);
                })
                .list();
    }

    /** Records or updates morning Classroom Lunch Counts for a section on {@code serviceDate}. */
    public int submitClassroomLunchCounts(
            DataSource ds,
            long actorUserId,
            long schoolId,
            long sectionId,
            LocalDate serviceDate,
            List<ClassroomCountEntry> entries) {
        Objects.requireNonNull(ds, "ds");
        requireClassroomCountAccess(ds, actorUserId, schoolId, sectionId);
        if (entries == null || entries.isEmpty()) {
            return 0;
        }
        LocalDate date = serviceDate != null ? serviceDate : LocalDate.now(clock.withZone(districtZone));
        LocalDateTime nowUtc = LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);

        try {
            return new ActorContextConnection(ds).callAs(actorUserId, conn -> {
                int written = 0;
                try (PreparedStatement ps = conn.prepareStatement("""
                        MERGE dbo.cafeteria_classroom_counts WITH (HOLDLOCK) AS tgt
                        USING (SELECT ? AS student_id, ? AS service_date) AS src
                           ON tgt.student_id = src.student_id AND tgt.service_date = src.service_date
                        WHEN MATCHED THEN UPDATE SET
                            school_id = ?,
                            section_id = ?,
                            choice_type = ?,
                            menu_cycle_id = ?,
                            recorded_by_user_id = ?,
                            recorded_at = ?
                        WHEN NOT MATCHED THEN INSERT (
                            school_id, section_id, student_id, service_date,
                            choice_type, menu_cycle_id, recorded_by_user_id, recorded_at
                        ) VALUES (?, ?, ?, ?, ?, ?, ?, ?);
                        """)) {
                    for (ClassroomCountEntry e : entries) {
                        if (e == null || e.studentId() <= 0 || e.choiceType() == null || e.choiceType().isBlank()) {
                            continue;
                        }
                        String choice = e.choiceType().trim().toLowerCase(Locale.ROOT);
                        if (!"menu_option".equals(choice) && !"brought_from_home".equals(choice)) {
                            throw new IllegalArgumentException("Unsupported lunch choice type: " + e.choiceType());
                        }
                        if ("menu_option".equals(choice) && (e.menuCycleId() == null || e.menuCycleId() <= 0)) {
                            throw new IllegalArgumentException("menuCycleId is required for menu_option.");
                        }
                        Long cycleVal = "menu_option".equals(choice) ? e.menuCycleId() : null;

                        ps.setLong(1, e.studentId());
                        ps.setDate(2, Date.valueOf(date));
                        ps.setLong(3, schoolId);
                        ps.setLong(4, sectionId);
                        ps.setString(5, choice);
                        if (cycleVal != null) {
                            ps.setLong(6, cycleVal);
                        } else {
                            ps.setNull(6, Types.BIGINT);
                        }
                        ps.setLong(7, actorUserId);
                        ps.setObject(8, nowUtc);
                        ps.setLong(9, schoolId);
                        ps.setLong(10, sectionId);
                        ps.setLong(11, e.studentId());
                        ps.setDate(12, Date.valueOf(date));
                        ps.setString(13, choice);
                        if (cycleVal != null) {
                            ps.setLong(14, cycleVal);
                        } else {
                            ps.setNull(14, Types.BIGINT);
                        }
                        ps.setLong(15, actorUserId);
                        ps.setObject(16, nowUtc);
                        ps.executeUpdate();
                        written++;
                    }
                }
                return written;
            });
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to save classroom lunch counts.", e);
        }
    }

    /**
     * Loads the real-time Kitchen Prep Dashboard for a school and date, dynamically excluding students
     * marked full-day {@code absent_excused} or {@code absent_unexcused} in {@code V007} {@code dbo.daily_attendances}.
     */
    public KitchenPrepSummary loadKitchenPrepSummary(
            DataSource ds, long actorUserId, long schoolId, LocalDate serviceDate) {
        Objects.requireNonNull(ds, "ds");
        requireClassroomCountAccess(ds, actorUserId, schoolId, null);
        LocalDate date = serviceDate != null ? serviceDate : LocalDate.now(clock.withZone(districtZone));
        JdbcClient jdbc = JdbcClient.create(ds);

        String schoolName = jdbc.sql("SELECT name FROM dbo.schools WHERE id = ?")
                .param(schoolId)
                .query(String.class)
                .optional()
                .orElse("School");

        LocalTime cutoff = jdbc.sql("SELECT lunch_count_cutoff_time FROM dbo.cafeteria_school_settings WHERE school_id = ?")
                .param(schoolId)
                .query((rs, n) -> {
                    Time t = rs.getTime("lunch_count_cutoff_time");
                    return t == null ? LocalTime.of(9, 15) : t.toLocalTime();
                })
                .optional()
                .orElse(LocalTime.of(9, 15));
        boolean pastCutoff = LocalDate.now(clock.withZone(districtZone)).equals(date)
                && LocalTime.now(clock.withZone(districtZone)).isAfter(cutoff);

        List<ClassroomMenuOption> options = listClassroomMenuOptions(ds, actorUserId, schoolId, date);
        Map<String, Integer> schoolOptionTotals = new LinkedHashMap<>();
        for (ClassroomMenuOption opt : options) {
            schoolOptionTotals.put(opt.shortCode(), 0);
        }

        long yearId = jdbc.sql("SELECT TOP (1) id FROM dbo.school_years ORDER BY is_current DESC, starts_on DESC")
                .query(Long.class)
                .optional()
                .orElse(0L);

        record SecRow(long sectionId, String room, String sectionNum, String teacherName, int enrolled) {}
        List<SecRow> sections = yearId <= 0 ? List.of() : jdbc.sql("""
                        SELECT sec.id,
                               COALESCE(
                                   NULLIF(LTRIM(RTRIM(sec.room COLLATE DATABASE_DEFAULT)), N''),
                                   sec.section_number COLLATE DATABASE_DEFAULT) AS room_label,
                               sec.section_number,
                               COALESCE(u.display_name COLLATE DATABASE_DEFAULT, N'Unassigned') AS teacher_name,
                               (SELECT COUNT(*) FROM dbo.student_schedules AS ss
                                JOIN dbo.students AS st ON st.id = ss.student_id AND st.status = N'active'
                                WHERE ss.section_id = sec.id AND ss.status = N'active') AS enrolled_cnt
                        FROM dbo.sections AS sec
                        LEFT JOIN dbo.bell_periods AS bp ON bp.id = sec.bell_period_id
                        LEFT JOIN dbo.section_teachers AS st
                               ON st.section_id = sec.id AND st.active = 1 AND st.teacher_role = N'primary'
                        LEFT JOIN dbo.users AS u ON u.id = st.user_id
                        WHERE sec.school_id = ?
                          AND sec.school_year_id = ?
                          AND sec.active = 1
                        ORDER BY CASE WHEN COALESCE(bp.is_homeroom, 0) = 1 THEN 0 ELSE 1 END,
                                 COALESCE(bp.sort_order, 0), sec.room, sec.section_number
                        """)
                .params(schoolId, yearId)
                .query((rs, n) -> new SecRow(
                        rs.getLong("id"),
                        rs.getString("room_label"),
                        rs.getString("section_number"),
                        rs.getString("teacher_name"),
                        rs.getInt("enrolled_cnt")))
                .list();

        record CountDetail(long sectionId, String choiceType, String shortCode, boolean absent) {}
        List<CountDetail> details = jdbc.sql("""
                        SELECT cc.section_id,
                               cc.choice_type,
                               COALESCE(mc.short_code, N'OPTION') AS short_code,
                               CASE WHEN da.daily_status IN (N'absent_excused', N'absent_unexcused') THEN 1 ELSE 0 END AS is_absent
                        FROM dbo.cafeteria_classroom_counts AS cc
                        LEFT JOIN dbo.cafeteria_menu_cycles AS mc ON mc.id = cc.menu_cycle_id
                        LEFT JOIN dbo.daily_attendances AS da
                               ON da.student_id = cc.student_id AND da.attendance_date = cc.service_date
                        WHERE cc.school_id = ?
                          AND cc.service_date = ?
                        """)
                .params(schoolId, Date.valueOf(date))
                .query((rs, n) -> new CountDetail(
                        rs.getLong("section_id"),
                        rs.getString("choice_type"),
                        rs.getString("short_code"),
                        rs.getInt("is_absent") == 1))
                .list();

        Map<Long, List<CountDetail>> bySection = new HashMap<>();
        for (CountDetail d : details) {
            bySection.computeIfAbsent(d.sectionId(), k -> new ArrayList<>()).add(d);
        }

        List<ClassroomCountRow> roomRows = new ArrayList<>();
        int submittedRooms = 0;
        int totalStudentsCounted = 0;
        int totalExcludedAbsent = 0;
        int homeLunchTotal = 0;

        for (SecRow sec : sections) {
            List<CountDetail> secCounts = bySection.getOrDefault(sec.sectionId(), List.of());
            Map<String, Integer> perOption = new LinkedHashMap<>();
            for (ClassroomMenuOption opt : options) {
                perOption.put(opt.shortCode(), 0);
            }
            int home = 0;
            int absent = 0;
            int presentCounted = 0;
            for (CountDetail d : secCounts) {
                if (d.absent()) {
                    absent++;
                    continue;
                }
                presentCounted++;
                if ("brought_from_home".equals(d.choiceType())) {
                    home++;
                } else {
                    perOption.merge(d.shortCode(), 1, Integer::sum);
                    schoolOptionTotals.merge(d.shortCode(), 1, Integer::sum);
                }
            }
            boolean submitted = !secCounts.isEmpty();
            if (submitted) {
                submittedRooms++;
            }
            totalStudentsCounted += presentCounted;
            totalExcludedAbsent += absent;
            homeLunchTotal += home;
            roomRows.add(new ClassroomCountRow(
                    sec.sectionId(),
                    sec.room() + " · " + sec.teacherName(),
                    sec.teacherName(),
                    sec.room(),
                    sec.enrolled(),
                    presentCounted,
                    absent,
                    submitted,
                    perOption,
                    home));
        }

        return new KitchenPrepSummary(
                schoolId,
                schoolName,
                date,
                cutoff.toString(),
                pastCutoff,
                sections.size(),
                submittedRooms,
                totalStudentsCounted,
                totalExcludedAbsent,
                schoolOptionTotals,
                homeLunchTotal,
                options,
                roomRows,
                clock.instant());
    }

    // ---- 4. Parent Portal Online Prepayment (FERPA Age-18 Gated, CSP-Safe) -----------------------------

    /** Loads Parent Portal prepayment context for all FERPA-eligible children linked to {@code actorUserId}. */
    public PortalPrepayContext loadPortalPrepayContext(DataSource ds, long actorUserId) {
        Objects.requireNonNull(ds, "ds");
        if (!access.isModuleEnabled(ds)) {
            return new PortalPrepayContext(false, false, actorUserId, "simulator-hosted",
                    "Online meal payments", "sandbox", 0, 0, "district", 500, 50000, List.of());
        }
        boolean posEnabled = access.isPosEnabled(ds);
        if (!posEnabled) {
            return new PortalPrepayContext(true, false, actorUserId, "simulator-hosted",
                    "Online meal payments", "sandbox", 0, 0, "district", 500, 50000, List.of());
        }
        JdbcClient jdbc = JdbcClient.create(ds);

        // Resolve FERPA Age-18 filtered portal-visible students (covers both guardians and adult 18+ students).
        List<Long> visibleStudentIds = portalAccess.portalVisibleStudentIds(ds, actorUserId);

        List<PortalPrepayChild> children = new ArrayList<>();
        for (Long studentId : visibleStudentIds) {
            AccessDecision decision = portalAccess.authorizeStudentAccess(ds, actorUserId, studentId);
            if (!decision.allowed()) {
                continue;
            }
            jdbc.sql("""
                            SELECT s.id, COALESCE(a.id, 0) AS account_id,
                                   (s.first_name + N' ' + s.last_name) AS display_name,
                                   sc.name AS school_name, s.grade_level,
                                   COALESCE(a.balance_cents, 0) AS balance_cents
                            FROM dbo.students AS s
                            JOIN dbo.schools AS sc ON sc.id = s.school_id
                            LEFT JOIN dbo.cafeteria_accounts AS a
                                   ON a.student_id = s.id AND a.account_type = N'student'
                            WHERE s.id = ? AND s.status = N'active'
                            """)
                    .param(studentId)
                    .query((rs, n) -> {
                        long bal = rs.getLong("balance_cents");
                        return new PortalPrepayChild(
                                rs.getLong("id"),
                                rs.getLong("account_id"),
                                rs.getString("display_name"),
                                rs.getString("school_name"),
                                rs.getString("grade_level"),
                                bal,
                                centsToDollars(bal));
                    })
                    .optional()
                    .ifPresent(children::add);
        }

        GatewayRow gw = findActiveGateway(jdbc);
        return new PortalPrepayContext(
                true,
                true,
                actorUserId,
                gw.providerKey(),
                gw.displayName(),
                gw.mode(),
                gw.feeFlatCents(),
                gw.feeBps(),
                gw.feePaidBy(),
                gw.minDepositCents(),
                gw.maxDepositCents(),
                children);
    }

    /**
     * Creates or updates a cafeteria payment gateway profile ({@code dbo.cafeteria_payment_gateways})
     * with write-only AES-256-GCM encrypted credentials bound to AAD
     * {@code cafeteria_payment_gateways|<districtSlug>|<gatewayId>}.
     */
    public CafeteriaGatewayView saveCafeteriaGateway(
            DataSource ds, String districtSlug, long actorUserId, SaveCafeteriaGatewayRequest req) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(req, "req");
        DeskAccess desk = access.deskAccessFor(ds, actorUserId);
        if (!desk.moduleEnabled() || !desk.canManageSettings()) {
            throw new SecurityException("Not authorized to manage cafeteria payment gateways.");
        }
        if (authSecrets == null) {
            throw new IllegalStateException("AuthSecrets is required to encrypt cafeteria payment gateway credentials.");
        }
        String providerKey = requireNonBlankLower(req.providerKey(), "Provider key", 40);
        String displayName = requireNonBlank(req.displayName(), "Display name", 100);
        String mode = requireAllowed(req.mode(), VALID_GATEWAY_MODES, "Gateway mode");
        String feePaidBy = requireAllowed(req.feePaidBy(), VALID_FEE_PAID_BY, "Convenience fee payer");
        if (req.convenienceFeeFlatCents() < 0) {
            throw new IllegalArgumentException("Flat convenience fee must not be negative.");
        }
        if (req.convenienceFeeBps() < 0 || req.convenienceFeeBps() > 1500) {
            throw new IllegalArgumentException("Convenience fee basis points must be between 0 and 1500.");
        }
        if (req.minDepositCents() < 100 || req.maxDepositCents() < req.minDepositCents()) {
            throw new IllegalArgumentException(
                    "Minimum deposit must be at least $1.00 and not exceed maximum deposit.");
        }

        Map<String, String> cleanCreds = sanitizeCredentials(req.credentials());
        String slug = normalizeSlug(districtSlug);
        LocalDateTime nowUtc = LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);

        long savedId = locks.withTransactionLock(ds, "cafeteria:gateway-config", LOCK_TIMEOUT_SECONDS, jdbc -> {
            try {
                return new ActorContextConnection(ds).callAs(actorUserId, conn -> {
                    if (req.active()) {
                        try (PreparedStatement deact = conn.prepareStatement("""
                                UPDATE dbo.cafeteria_payment_gateways
                                SET active = 0, updated_at = ?
                                WHERE active = 1 AND provider_key <> ?
                                """)) {
                            deact.setObject(1, nowUtc);
                            deact.setString(2, providerKey);
                            deact.executeUpdate();
                        }
                    }

                    record ExistingGw(long id, String ciphertext) {}
                    Optional<ExistingGw> existing = jdbc.sql("""
                                    SELECT id, credentials_ciphertext
                                    FROM dbo.cafeteria_payment_gateways
                                    WHERE provider_key = ?
                                    """)
                            .param(providerKey)
                            .query((rs, n) -> new ExistingGw(
                                    rs.getLong("id"), rs.getString("credentials_ciphertext")))
                            .optional();

                    if (existing.isEmpty()) {
                        if (cleanCreds.isEmpty()) {
                            throw new IllegalArgumentException(
                                    "Gateway credentials are required when creating a cafeteria payment gateway.");
                        }
                        long insertedId;
                        try (PreparedStatement ins = conn.prepareStatement("""
                                INSERT INTO dbo.cafeteria_payment_gateways (
                                    provider_key, display_name, mode, credentials_ciphertext,
                                    convenience_fee_flat_cents, convenience_fee_bps, fee_paid_by,
                                    min_deposit_cents, max_deposit_cents, active, updated_at
                                ) VALUES (?, ?, ?, N'__PENDING__', ?, ?, ?, ?, ?, ?, ?)
                                """, Statement.RETURN_GENERATED_KEYS)) {
                            ins.setString(1, providerKey);
                            ins.setString(2, displayName);
                            ins.setString(3, mode);
                            ins.setInt(4, req.convenienceFeeFlatCents());
                            ins.setInt(5, req.convenienceFeeBps());
                            ins.setString(6, feePaidBy);
                            ins.setInt(7, req.minDepositCents());
                            ins.setInt(8, req.maxDepositCents());
                            ins.setBoolean(9, req.active());
                            ins.setObject(10, nowUtc);
                            ins.executeUpdate();
                            try (ResultSet keys = ins.getGeneratedKeys()) {
                                keys.next();
                                insertedId = keys.getLong(1);
                            }
                        }
                        String encrypted = encryptGatewayCredentials(slug, insertedId, cleanCreds);
                        try (PreparedStatement upd = conn.prepareStatement("""
                                UPDATE dbo.cafeteria_payment_gateways
                                SET credentials_ciphertext = ?, updated_at = ?
                                WHERE id = ?
                                """)) {
                            upd.setString(1, encrypted);
                            upd.setObject(2, nowUtc);
                            upd.setLong(3, insertedId);
                            upd.executeUpdate();
                        }
                        return insertedId;
                    } else {
                        long gwId = existing.get().id();
                        String nextCiphertext;
                        if (cleanCreds.isEmpty()) {
                            nextCiphertext = existing.get().ciphertext();
                        } else {
                            Map<String, String> merged = new LinkedHashMap<>();
                            try {
                                merged.putAll(decryptGatewayCredentialsFromCiphertext(
                                        slug, gwId, existing.get().ciphertext()));
                            } catch (RuntimeException ignored) {
                                // Replace entirely if prior ciphertext was simulator placeholder or unreadable
                            }
                            merged.putAll(cleanCreds);
                            nextCiphertext = encryptGatewayCredentials(slug, gwId, merged);
                        }
                        try (PreparedStatement upd = conn.prepareStatement("""
                                UPDATE dbo.cafeteria_payment_gateways
                                SET display_name = ?,
                                    mode = ?,
                                    credentials_ciphertext = ?,
                                    convenience_fee_flat_cents = ?,
                                    convenience_fee_bps = ?,
                                    fee_paid_by = ?,
                                    min_deposit_cents = ?,
                                    max_deposit_cents = ?,
                                    active = ?,
                                    updated_at = ?
                                WHERE id = ?
                                """)) {
                            upd.setString(1, displayName);
                            upd.setString(2, mode);
                            upd.setString(3, nextCiphertext);
                            upd.setInt(4, req.convenienceFeeFlatCents());
                            upd.setInt(5, req.convenienceFeeBps());
                            upd.setString(6, feePaidBy);
                            upd.setInt(7, req.minDepositCents());
                            upd.setInt(8, req.maxDepositCents());
                            upd.setBoolean(9, req.active());
                            upd.setObject(10, nowUtc);
                            upd.setLong(11, gwId);
                            upd.executeUpdate();
                        }
                        return gwId;
                    }
                });
            } catch (SQLException e) {
                throw new IllegalStateException("Failed to save cafeteria payment gateway.", e);
            }
        });

        return loadCafeteriaGatewayView(JdbcClient.create(ds), savedId)
                .orElseThrow(() -> new IllegalStateException("Saved cafeteria payment gateway could not be reloaded."));
    }

    /** Runs a non-mutating credential and connectivity check for a configured cafeteria payment gateway. */
    public ConnectionCheckResult testCafeteriaGatewayConnection(
            DataSource ds, String districtSlug, long actorUserId, long gatewayId) {
        Objects.requireNonNull(ds, "ds");
        DeskAccess desk = access.deskAccessFor(ds, actorUserId);
        if (!desk.moduleEnabled() || !desk.canManageSettings()) {
            throw new SecurityException("Not authorized to test cafeteria payment gateways.");
        }
        CafeteriaGatewayView gw = loadCafeteriaGatewayView(JdbcClient.create(ds), gatewayId)
                .orElseThrow(() -> new IllegalArgumentException("Cafeteria payment gateway not found: " + gatewayId));
        Map<String, String> creds = decryptGatewayCredentials(ds, districtSlug, gatewayId);
        Optional<PaymentGatewayProvider> spi = findSpiProvider(gw.providerKey());
        if (spi.isPresent()) {
            return spi.get().testConnection(creds);
        }
        return new ConnectionCheckResult(
                true,
                gw.mode(),
                "Built-in simulator verified (" + gw.displayName() + " · " + gw.mode() + ")");
    }

    /**
     * Initiates a Parent Portal online meal deposit for a FERPA-authorized student.
     *
     * <p>When an active {@code dbo.cafeteria_payment_gateways} row matches a registered
     * {@link PaymentGatewayProvider} SPI bean (such as {@code stripe-checkout}), decrypts gateway
     * credentials, creates a hosted checkout session ({@link PaymentGatewayProvider#MODULE_CAFETERIA}),
     * stores {@code status = 'pending'} + {@code provider_session_id}, and returns the provider's hosted
     * checkout URL for {@code 303 See Other} redirect. Otherwise falls back to the zero-PCI simulator.
     */
    public PortalPrepayOutcome initiatePortalPrepay(
            DataSource ds,
            String districtSlug,
            long actorUserId,
            long studentId,
            int amountCents) {
        return initiatePortalPrepay(ds, districtSlug, actorUserId, studentId, amountCents, "");
    }

    /**
     * Initiates a Parent Portal online meal deposit with an explicit request origin for hosted
     * checkout return URLs.
     */
    public PortalPrepayOutcome initiatePortalPrepay(
            DataSource ds,
            String districtSlug,
            long actorUserId,
            long studentId,
            int amountCents,
            String baseOrigin) {
        Objects.requireNonNull(ds, "ds");
        if (!access.isModuleEnabled(ds) || !access.isPosEnabled(ds)) {
            throw new IllegalStateException("Online meal prepayment is not enabled for this district.");
        }
        AccessDecision decision = portalAccess.authorizeStudentAccess(ds, actorUserId, studentId);
        if (!decision.allowed()) {
            throw new SecurityException("Not authorized to prepay for this student account.");
        }

        JdbcClient outer = JdbcClient.create(ds);
        long schoolId = outer.sql("SELECT school_id FROM dbo.students WHERE id = ? AND status = N'active'")
                .param(studentId)
                .query(Long.class)
                .optional()
                .orElseThrow(() -> new IllegalArgumentException("Active student not found: " + studentId));

        GatewayRow gw = ensureGatewayRow(ds, actorUserId);
        if (amountCents < gw.minDepositCents() || amountCents > gw.maxDepositCents()) {
            throw new IllegalArgumentException("Deposit amount must be between "
                    + formatUsd(gw.minDepositCents()) + " and " + formatUsd(gw.maxDepositCents()) + ".");
        }

        int feeCents = "guardian".equalsIgnoreCase(gw.feePaidBy())
                ? gw.feeFlatCents() + (int) Math.round((amountCents * (double) gw.feeBps()) / 10_000.0)
                : 0;
        int totalChargedCents = Math.addExact(amountCents, feeCents);
        String intentUuid = UUID.randomUUID().toString();

        Instant now = clock.instant();
        LocalDateTime nowUtc = LocalDateTime.ofInstant(now, ZoneOffset.UTC);

        Optional<PaymentGatewayProvider> spiOpt = findSpiProvider(gw.providerKey());
        if (spiOpt.isPresent() && gw.id() > 0 && authSecrets != null) {
            long accountId = CafeteriaPosService.ensureStudentAccount(ds, actorUserId, studentId, schoolId);
            String allocationsJson = JSON.writeValueAsString(List.of(Map.of(
                    "studentId", studentId,
                    "accountId", accountId,
                    "amountCents", amountCents)));

            long intentId;
            try {
                intentId = new ActorContextConnection(ds).callAs(actorUserId, conn -> {
                    try (PreparedStatement ps = conn.prepareStatement("""
                            INSERT INTO dbo.cafeteria_payment_intents (
                                intent_uuid, gateway_id, payer_user_id, provider_session_id,
                                allocations_json, subtotal_cents, convenience_fee_cents,
                                total_charged_cents, total_charged_dollars, status, settled_at,
                                created_at, updated_at
                            ) VALUES (?, ?, ?, NULL, ?, ?, ?, ?, ?, N'pending', NULL, ?, ?)
                            """, Statement.RETURN_GENERATED_KEYS)) {
                        ps.setString(1, intentUuid);
                        ps.setLong(2, gw.id());
                        ps.setLong(3, actorUserId);
                        ps.setString(4, allocationsJson);
                        ps.setInt(5, amountCents);
                        ps.setInt(6, feeCents);
                        ps.setInt(7, totalChargedCents);
                        ps.setBigDecimal(8, centsToDollars(totalChargedCents));
                        ps.setObject(9, nowUtc);
                        ps.setObject(10, nowUtc);
                        ps.executeUpdate();
                        try (ResultSet keys = ps.getGeneratedKeys()) {
                            keys.next();
                            return keys.getLong(1);
                        }
                    }
                });
            } catch (SQLException e) {
                throw new IllegalStateException("Failed to create cafeteria online payment intent.", e);
            }

            String payerEmail = outer.sql("SELECT email FROM dbo.users WHERE id = ?")
                    .param(actorUserId)
                    .query(String.class)
                    .optional()
                    .orElse("");
            String cleanSlug = normalizeSlug(districtSlug);
            String origin = (baseOrigin == null || baseOrigin.isBlank())
                    ? "https://" + cleanSlug + ".example"
                    : baseOrigin.trim().replaceAll("/+$", "");
            String successUrl = origin + "/portal/cafeteria/students/" + studentId
                    + "?prepay=returned&intent=" + intentUuid;
            String cancelUrl = origin + "/portal/cafeteria/students/" + studentId
                    + "?prepay=cancelled&intent=" + intentUuid;

            Map<String, String> creds = decryptGatewayCredentials(ds, cleanSlug, gw.id());
            CheckoutSession session;
            try {
                session = spiOpt.get().createCheckoutSession(
                        new CheckoutRequest(
                                PaymentGatewayProvider.MODULE_CAFETERIA,
                                intentUuid,
                                cleanSlug,
                                actorUserId,
                                payerEmail,
                                "USD",
                                List.of(new LineAllocation(
                                        "cafeteria_account", accountId, "Meal Account Prepayment", amountCents)),
                                feeCents,
                                successUrl,
                                cancelUrl,
                                Map.of("gatewayId", Long.toString(gw.id()))),
                        creds);
            } catch (RuntimeException ex) {
                LocalDateTime failUtc = LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
                outer.sql("""
                                UPDATE dbo.cafeteria_payment_intents
                                SET status = N'failed', updated_at = ?
                                WHERE id = ? AND status = N'pending'
                                """)
                        .params(failUtc, intentId)
                        .update();
                throw ex;
            }

            LocalDateTime updUtc = LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
            outer.sql("""
                            UPDATE dbo.cafeteria_payment_intents
                            SET provider_session_id = ?, updated_at = ?
                            WHERE id = ?
                            """)
                    .params(truncate(session.providerSessionId(), 160), updUtc, intentId)
                    .update();

            return new PortalPrepayOutcome(
                    intentUuid,
                    intentId,
                    amountCents,
                    feeCents,
                    totalChargedCents,
                    centsToDollars(totalChargedCents),
                    session.checkoutUrl(),
                    false,
                    session.providerSessionId());
        }

        boolean hostedRedirect = "live".equalsIgnoreCase(gw.mode()) && gw.hostedUrl() != null;

        return locks.withTransactionLock(ds, "cafeteria:student:" + studentId, LOCK_TIMEOUT_SECONDS, jdbc -> {
            long accountId = CafeteriaPosService.ensureStudentAccount(ds, actorUserId, studentId, schoolId);
            String allocationsJson = JSON.writeValueAsString(List.of(Map.of(
                    "studentId", studentId,
                    "accountId", accountId,
                    "amountCents", amountCents)));
            String status = hostedRedirect ? "pending" : "succeeded";
            String receiptRef = "PREPAY-" + intentUuid.substring(0, 8).toUpperCase(Locale.ROOT);

            try {
                return new ActorContextConnection(ds).callAs(actorUserId, conn -> {
                    long intentId;
                    try (PreparedStatement ps = conn.prepareStatement("""
                            INSERT INTO dbo.cafeteria_payment_intents (
                                intent_uuid, gateway_id, payer_user_id, provider_session_id,
                                allocations_json, subtotal_cents, convenience_fee_cents,
                                total_charged_cents, total_charged_dollars, status, settled_at,
                                created_at, updated_at
                            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                            """, Statement.RETURN_GENERATED_KEYS)) {
                        ps.setString(1, intentUuid);
                        ps.setLong(2, gw.id());
                        ps.setLong(3, actorUserId);
                        ps.setString(4, receiptRef);
                        ps.setString(5, allocationsJson);
                        ps.setInt(6, amountCents);
                        ps.setInt(7, feeCents);
                        ps.setInt(8, totalChargedCents);
                        ps.setBigDecimal(9, centsToDollars(totalChargedCents));
                        ps.setString(10, status);
                        if (!hostedRedirect) {
                            ps.setObject(11, nowUtc);
                        } else {
                            ps.setNull(11, Types.TIMESTAMP);
                        }
                        ps.setObject(12, nowUtc);
                        ps.setObject(13, nowUtc);
                        ps.executeUpdate();
                        try (ResultSet keys = ps.getGeneratedKeys()) {
                            keys.next();
                            intentId = keys.getLong(1);
                        }
                    }

                    if (!hostedRedirect) {
                        long currentBal = 0L;
                        try (PreparedStatement ps = conn.prepareStatement(
                                "SELECT balance_cents FROM dbo.cafeteria_accounts WHERE id = ?")) {
                            ps.setLong(1, accountId);
                            try (ResultSet rs = ps.executeQuery()) {
                                if (rs.next()) {
                                    currentBal = rs.getLong(1);
                                }
                            }
                        }
                        long newBal = currentBal + amountCents;
                        try (PreparedStatement ps = conn.prepareStatement("""
                                UPDATE dbo.cafeteria_accounts
                                SET balance_cents = ?, balance_dollars = ?, updated_at = ?
                                WHERE id = ?
                                """)) {
                            ps.setLong(1, newBal);
                            ps.setBigDecimal(2, centsToDollars(newBal));
                            ps.setObject(3, nowUtc);
                            ps.setLong(4, accountId);
                            ps.executeUpdate();
                        }
                        try (PreparedStatement ps = conn.prepareStatement("""
                                INSERT INTO dbo.cafeteria_ledger_transactions (
                                    account_id, entry_type, amount_cents, amount_dollars,
                                    balance_after_cents, balance_after_dollars,
                                    payment_intent_id, external_ref, memo, created_by_user_id, created_at
                                ) VALUES (?, N'deposit_online', ?, ?, ?, ?, ?, ?, ?, ?, ?)
                                """)) {
                            ps.setLong(1, accountId);
                            ps.setLong(2, amountCents);
                            ps.setBigDecimal(3, centsToDollars(amountCents));
                            ps.setLong(4, newBal);
                            ps.setBigDecimal(5, centsToDollars(newBal));
                            ps.setLong(6, intentId);
                            ps.setString(7, receiptRef);
                            ps.setString(8, "Online prepayment (" + gw.displayName() + ")");
                            ps.setLong(9, actorUserId);
                            ps.setObject(10, nowUtc);
                            ps.executeUpdate();
                        }
                    }

                    String redirectUrl = hostedRedirect
                            ? gw.hostedUrl() + (gw.hostedUrl().contains("?") ? "&" : "?") + "intent=" + intentUuid
                            : "/portal/cafeteria/students/" + studentId + "?prepay=ok&ref=" + receiptRef;

                    return new PortalPrepayOutcome(
                            intentUuid,
                            intentId,
                            amountCents,
                            feeCents,
                            totalChargedCents,
                            centsToDollars(totalChargedCents),
                            redirectUrl,
                            !hostedRedirect,
                            receiptRef);
                });
            } catch (SQLException e) {
                throw new IllegalStateException("Failed to initiate online meal prepayment.", e);
            }
        });
    }

    /**
     * Verifies an inbound signed payment gateway webhook and idempotently settles, expires,
     * refunds, or disputes the corresponding {@code dbo.cafeteria_payment_intents} record and
     * append-only {@code dbo.cafeteria_ledger_transactions}.
     */
    public CafeteriaWebhookResult handleCafeteriaWebhook(
            DataSource ds,
            String districtSlug,
            String providerKey,
            Map<String, String> headers,
            byte[] rawBody) {
        Objects.requireNonNull(ds, "ds");
        if (!access.isModuleEnabled(ds) || !access.isPosEnabled(ds)) {
            throw new SecurityException("Cafeteria online payment webhooks are disabled.");
        }
        if (rawBody == null || rawBody.length == 0) {
            throw new IllegalArgumentException("Webhook body is empty.");
        }
        if (rawBody.length > MAX_WEBHOOK_BYTES) {
            throw new IllegalArgumentException("Webhook payload exceeds maximum allowed size (256 KB).");
        }
        String cleanProvider = requireNonBlankLower(providerKey, "Payment provider", 40);

        JdbcClient readJdbc = JdbcClient.create(ds);
        GatewayRow gw = findActiveGatewayByProvider(readJdbc, cleanProvider)
                .orElseThrow(() -> new SecurityException(
                        "No active cafeteria payment gateway is configured for provider '" + cleanProvider + "'."));

        PaymentGatewayProvider spi = findSpiProvider(cleanProvider)
                .orElseThrow(() -> new SecurityException(
                        "No payment gateway adapter is installed for provider '" + cleanProvider + "'."));

        Map<String, String> creds = decryptGatewayCredentials(ds, normalizeSlug(districtSlug), gw.id());
        VerifiedWebhookEvent event = spi.verifyWebhook(headers, rawBody, creds);
        if (event == null) {
            throw new SecurityException("Webhook signature verification failed.");
        }

        String payloadHash = sha256Hex(rawBody);
        String lockKey = "cafeteria:webhook:" + gw.id() + ":" + truncate(event.providerEventId(), 120);

        return locks.withTransactionLock(ds, lockKey, LOCK_TIMEOUT_SECONDS, jdbc -> {
            Optional<Long> existingEvent = jdbc.sql("""
                            SELECT id FROM dbo.cafeteria_webhook_events
                            WHERE gateway_id = ? AND provider_event_id = ?
                            """)
                    .params(gw.id(), event.providerEventId())
                    .query(Long.class)
                    .optional();
            if (existingEvent.isPresent()) {
                return new CafeteriaWebhookResult(
                        true, true, cleanProvider, event.providerEventId(), event.eventType(),
                        event.intentUuid(), null, 0, "Duplicate webhook event ignored idempotently.");
            }

            Optional<CafeteriaIntentDbRow> intentOpt = findCafeteriaIntent(
                    jdbc, gw.id(), event.intentUuid(), event.providerSessionId());
            Long intentId = intentOpt.map(CafeteriaIntentDbRow::id).orElse(null);
            LocalDateTime processedUtc = LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);

            jdbc.sql("""
                            INSERT INTO dbo.cafeteria_webhook_events (
                                gateway_id, intent_id, provider_event_id, event_type, payload_sha256, processed_at
                            ) VALUES (?, ?, ?, ?, ?, ?)
                            """)
                    .params(
                            gw.id(),
                            new SqlParameterValue(Types.BIGINT, intentId),
                            truncate(event.providerEventId(), 160),
                            truncate(event.eventType(), 80),
                            payloadHash,
                            processedUtc)
                    .update();

            if (intentOpt.isEmpty()) {
                return new CafeteriaWebhookResult(
                        true, false, cleanProvider, event.providerEventId(), event.eventType(),
                        event.intentUuid(), null, 0, "Webhook recorded; no matching cafeteria payment intent found.");
            }

            CafeteriaIntentDbRow intent = intentOpt.get();
            String eventType = event.eventType();

            if (PaymentGatewayProvider.EVENT_CHECKOUT_COMPLETED.equals(eventType)) {
                if ("succeeded".equals(intent.status())) {
                    return new CafeteriaWebhookResult(
                            true, true, cleanProvider, event.providerEventId(), eventType,
                            intent.intentUuid(), intent.id(), 0,
                            "Cafeteria payment intent already settled; duplicate ignored.");
                }
                int credited = settleCafeteriaIntent(jdbc, gw, intent, event, processedUtc);
                return new CafeteriaWebhookResult(
                        true, false, cleanProvider, event.providerEventId(), eventType,
                        intent.intentUuid(), intent.id(), credited,
                        "Cafeteria meal account prepayment settled.");
            }

            if (PaymentGatewayProvider.EVENT_CHECKOUT_EXPIRED.equals(eventType)) {
                jdbc.sql("""
                                UPDATE dbo.cafeteria_payment_intents
                                SET status = N'expired', updated_at = ?
                                WHERE id = ? AND status = N'pending'
                                """)
                        .params(processedUtc, intent.id())
                        .update();
                return new CafeteriaWebhookResult(
                        true, false, cleanProvider, event.providerEventId(), eventType,
                        intent.intentUuid(), intent.id(), 0,
                        "Cafeteria payment intent marked expired.");
            }

            if (PaymentGatewayProvider.EVENT_REFUND_SUCCEEDED.equals(eventType)) {
                if ("succeeded".equals(intent.status())) {
                    reverseCafeteriaIntent(jdbc, gw, intent, event, "refund_issued", processedUtc);
                }
                jdbc.sql("""
                                UPDATE dbo.cafeteria_payment_intents
                                SET status = N'refunded', updated_at = ?
                                WHERE id = ?
                                """)
                        .params(processedUtc, intent.id())
                        .update();
                return new CafeteriaWebhookResult(
                        true, false, cleanProvider, event.providerEventId(), eventType,
                        intent.intentUuid(), intent.id(), 0,
                        "Cafeteria payment intent marked refunded.");
            }

            if (PaymentGatewayProvider.EVENT_DISPUTE_CREATED.equals(eventType)) {
                if ("succeeded".equals(intent.status())) {
                    reverseCafeteriaIntent(jdbc, gw, intent, event, "chargeback", processedUtc);
                }
                jdbc.sql("""
                                UPDATE dbo.cafeteria_payment_intents
                                SET status = N'disputed', updated_at = ?
                                WHERE id = ?
                                """)
                        .params(processedUtc, intent.id())
                        .update();
                return new CafeteriaWebhookResult(
                        true, false, cleanProvider, event.providerEventId(), eventType,
                        intent.intentUuid(), intent.id(), 0,
                        "Cafeteria payment intent marked disputed.");
            }

            return new CafeteriaWebhookResult(
                    true, false, cleanProvider, event.providerEventId(), eventType,
                    intent.intentUuid(), intent.id(), 0,
                    "Cafeteria webhook event acknowledged.");
        });
    }

    // ---- Internal Helpers ------------------------------------------------------------------------------

    private record GatewayRow(
            long id,
            String providerKey,
            String displayName,
            String mode,
            int feeFlatCents,
            int feeBps,
            String feePaidBy,
            int minDepositCents,
            int maxDepositCents,
            String hostedUrl) {}

    private static GatewayRow findActiveGateway(JdbcClient jdbc) {
        return jdbc.sql("""
                        SELECT TOP (1) id, provider_key, display_name, mode,
                               convenience_fee_flat_cents, convenience_fee_bps, fee_paid_by,
                               min_deposit_cents, max_deposit_cents, credentials_ciphertext
                        FROM dbo.cafeteria_payment_gateways
                        WHERE active = 1
                        ORDER BY id ASC
                        """)
                .query((rs, n) -> new GatewayRow(
                        rs.getLong("id"),
                        rs.getString("provider_key"),
                        rs.getString("display_name"),
                        rs.getString("mode"),
                        rs.getInt("convenience_fee_flat_cents"),
                        rs.getInt("convenience_fee_bps"),
                        rs.getString("fee_paid_by"),
                        rs.getInt("min_deposit_cents"),
                        rs.getInt("max_deposit_cents"),
                        extractHostedUrl(rs.getString("credentials_ciphertext"))))
                .optional()
                .orElse(new GatewayRow(0L, "simulator-hosted", "District meal prepayment simulator",
                        "sandbox", 0, 0, "district", 500, 50000, null));
    }

    private GatewayRow ensureGatewayRow(DataSource ds, long actorUserId) {
        JdbcClient jdbc = JdbcClient.create(ds);
        GatewayRow active = findActiveGateway(jdbc);
        if (active.id() > 0) {
            return active;
        }
        Optional<GatewayRow> existingSim = jdbc.sql("""
                        SELECT TOP (1) id, provider_key, display_name, mode,
                               convenience_fee_flat_cents, convenience_fee_bps, fee_paid_by,
                               min_deposit_cents, max_deposit_cents, credentials_ciphertext
                        FROM dbo.cafeteria_payment_gateways
                        WHERE provider_key = N'simulator-hosted'
                        """)
                .query((rs, n) -> new GatewayRow(
                        rs.getLong("id"),
                        rs.getString("provider_key"),
                        rs.getString("display_name"),
                        rs.getString("mode"),
                        rs.getInt("convenience_fee_flat_cents"),
                        rs.getInt("convenience_fee_bps"),
                        rs.getString("fee_paid_by"),
                        rs.getInt("min_deposit_cents"),
                        rs.getInt("max_deposit_cents"),
                        extractHostedUrl(rs.getString("credentials_ciphertext"))))
                .optional();
        if (existingSim.isPresent()) {
            return existingSim.get();
        }
        try {
            long id = new ActorContextConnection(ds).callAs(actorUserId, conn -> {
                try (PreparedStatement ps = conn.prepareStatement("""
                        INSERT INTO dbo.cafeteria_payment_gateways (
                            provider_key, display_name, mode, credentials_ciphertext,
                            convenience_fee_flat_cents, convenience_fee_bps, fee_paid_by,
                            min_deposit_cents, max_deposit_cents, active
                        ) VALUES (N'simulator-hosted', N'District meal prepayment simulator', N'sandbox',
                                  N'{}', 0, 0, N'district', 500, 50000, 1)
                        """, Statement.RETURN_GENERATED_KEYS)) {
                    ps.executeUpdate();
                    try (ResultSet keys = ps.getGeneratedKeys()) {
                        keys.next();
                        return keys.getLong(1);
                    }
                }
            });
            return new GatewayRow(id, "simulator-hosted", "District meal prepayment simulator",
                    "sandbox", 0, 0, "district", 500, 50000, null);
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to initialize prepayment simulator gateway.", e);
        }
    }

    private static String extractHostedUrl(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        if (raw.startsWith("https://")) {
            return raw.trim();
        }
        return null;
    }

    private static OpenShiftView mapShiftView(ResultSet rs, int alertCents) throws SQLException {
        String status = rs.getString("status");
        boolean isOpen = "open".equals(status);
        int openingFloat = rs.getInt("opening_float_cents");
        long expCash = rs.getLong("expected_cash_cents");
        long expCheck = rs.getLong("expected_check_cents");
        long cntCash = rs.getLong("counted_cash_cents");
        boolean cntCashNull = rs.wasNull();
        long cntCheck = rs.getLong("counted_check_cents");
        boolean cntCheckNull = rs.wasNull();
        long varCents = rs.getLong("variance_cents");
        boolean varNull = rs.wasNull();

        LocalDateTime opened = rs.getObject("opened_at", LocalDateTime.class);
        LocalDateTime closed = rs.getObject("closed_at", LocalDateTime.class);

        // STRICT BLIND CLOSEOUT: omit expected totals & variance completely while shift is open!
        BigDecimal expectedCashDollars = isOpen ? null : centsToDollars(openingFloat + expCash);
        BigDecimal expectedCheckDollars = isOpen ? null : centsToDollars(expCheck);
        BigDecimal varianceDollars = (isOpen || varNull) ? null : centsToDollars(varCents);
        boolean varianceFlagged = !isOpen && !varNull && Math.abs(varCents) > alertCents;

        return new OpenShiftView(
                rs.getLong("id"),
                rs.getLong("school_id"),
                rs.getString("school_name"),
                rs.getString("terminal_label"),
                rs.getDate("service_date").toLocalDate(),
                rs.getString("meal_period"),
                rs.getLong("cashier_user_id"),
                rs.getString("cashier_name"),
                openingFloat,
                centsToDollars(openingFloat),
                status,
                opened == null ? null : opened.toInstant(ZoneOffset.UTC),
                closed == null ? null : closed.toInstant(ZoneOffset.UTC),
                cntCashNull ? null : centsToDollars(cntCash),
                cntCheckNull ? null : centsToDollars(cntCheck),
                expectedCashDollars,
                expectedCheckDollars,
                varianceDollars,
                varianceFlagged,
                rs.getString("notes"));
    }

    private DeskAccess requireOperationalAccess(
            DataSource ds, long actorUserId, Long schoolId, boolean requireSchool) {
        DeskAccess desk = access.deskAccessFor(ds, actorUserId);
        if (!desk.moduleEnabled()) {
            throw new SecurityException("Cafeteria module is disabled.");
        }
        if (!desk.posEnabled()) {
            throw new IllegalStateException("Cafeteria POS and meal accounts are disabled in eligibility-only mode.");
        }
        if (requireSchool && (schoolId == null || schoolId <= 0)) {
            throw new IllegalArgumentException("schoolId is required.");
        }
        if (schoolId != null && schoolId > 0 && !desk.allowsSchool(schoolId)) {
            throw new SecurityException("School is outside your cafeteria reach.");
        }
        return desk;
    }

    private void requireClassroomCountAccess(DataSource ds, long actorUserId, long schoolId, Long sectionId) {
        if (!access.isModuleEnabled(ds)) {
            throw new SecurityException("Cafeteria module is disabled.");
        }
        if (!access.isPosEnabled(ds)) {
            throw new IllegalStateException("Classroom lunch counts are disabled in eligibility-only mode.");
        }
        DeskAccess desk = access.deskAccessFor(ds, actorUserId);
        if ((desk.canManageMenus() || desk.canViewDesk() || desk.canOperatePos()) && desk.allowsSchool(schoolId)) {
            return;
        }
        // Teachers assigned to an active section at this school may submit/view their section counts.
        JdbcClient jdbc = JdbcClient.create(ds);
        Integer taught;
        if (sectionId != null && sectionId > 0) {
            taught = jdbc.sql("""
                            SELECT COUNT(*)
                            FROM dbo.section_teachers AS st
                            JOIN dbo.sections AS sec ON sec.id = st.section_id
                            WHERE st.user_id = ? AND st.section_id = ? AND sec.school_id = ? AND st.active = 1
                            """)
                    .params(actorUserId, sectionId, schoolId)
                    .query(Integer.class)
                    .optional()
                    .orElse(0);
        } else {
            taught = jdbc.sql("""
                            SELECT COUNT(*)
                            FROM dbo.section_teachers AS st
                            JOIN dbo.sections AS sec ON sec.id = st.section_id
                            WHERE st.user_id = ? AND sec.school_id = ? AND st.active = 1
                            """)
                    .params(actorUserId, schoolId)
                    .query(Integer.class)
                    .optional()
                    .orElse(0);
        }
        if (taught == null || taught <= 0) {
            throw new SecurityException("Not authorized for classroom lunch counts at this school.");
        }
    }

    private record CafeteriaIntentDbRow(
            long id,
            String intentUuid,
            long gatewayId,
            long payerUserId,
            String allocationsJson,
            int subtotalCents,
            String status) {}

    private record CafeteriaAllocationItem(long studentId, long accountId, int amountCents) {}

    private Optional<CafeteriaGatewayView> loadCafeteriaGatewayView(JdbcClient jdbc, long gatewayId) {
        return jdbc.sql("""
                        SELECT id, provider_key, display_name, mode,
                               CASE WHEN credentials_ciphertext IS NOT NULL AND LEN(credentials_ciphertext) > 0
                                    THEN 1 ELSE 0 END AS has_creds,
                               convenience_fee_flat_cents, convenience_fee_bps, fee_paid_by,
                               min_deposit_cents, max_deposit_cents, active, updated_at
                        FROM dbo.cafeteria_payment_gateways
                        WHERE id = ?
                        """)
                .param(gatewayId)
                .query((rs, n) -> {
                    String key = rs.getString("provider_key");
                    LocalDateTime upd = rs.getObject("updated_at", LocalDateTime.class);
                    return new CafeteriaGatewayView(
                            rs.getLong("id"),
                            key,
                            rs.getString("display_name"),
                            rs.getString("mode"),
                            rs.getInt("has_creds") == 1,
                            findSpiProvider(key).isPresent(),
                            rs.getInt("convenience_fee_flat_cents"),
                            rs.getInt("convenience_fee_bps"),
                            rs.getString("fee_paid_by"),
                            rs.getInt("min_deposit_cents"),
                            rs.getInt("max_deposit_cents"),
                            rs.getBoolean("active"),
                            upd == null ? clock.instant() : upd.toInstant(ZoneOffset.UTC));
                })
                .optional();
    }

    private static Optional<GatewayRow> findActiveGatewayByProvider(JdbcClient jdbc, String providerKey) {
        return jdbc.sql("""
                        SELECT TOP (1) id, provider_key, display_name, mode,
                               convenience_fee_flat_cents, convenience_fee_bps, fee_paid_by,
                               min_deposit_cents, max_deposit_cents, credentials_ciphertext
                        FROM dbo.cafeteria_payment_gateways
                        WHERE provider_key = ? AND active = 1
                        ORDER BY id ASC
                        """)
                .param(providerKey)
                .query((rs, n) -> new GatewayRow(
                        rs.getLong("id"),
                        rs.getString("provider_key"),
                        rs.getString("display_name"),
                        rs.getString("mode"),
                        rs.getInt("convenience_fee_flat_cents"),
                        rs.getInt("convenience_fee_bps"),
                        rs.getString("fee_paid_by"),
                        rs.getInt("min_deposit_cents"),
                        rs.getInt("max_deposit_cents"),
                        extractHostedUrl(rs.getString("credentials_ciphertext"))))
                .optional();
    }

    private static Optional<CafeteriaIntentDbRow> findCafeteriaIntent(
            JdbcClient jdbc, long gatewayId, String intentUuid, String providerSessionId) {
        if (intentUuid != null && !intentUuid.isBlank()) {
            Optional<CafeteriaIntentDbRow> byUuid = jdbc.sql("""
                            SELECT id, intent_uuid, gateway_id, payer_user_id, allocations_json,
                                   subtotal_cents, status
                            FROM dbo.cafeteria_payment_intents
                            WHERE gateway_id = ? AND intent_uuid = ?
                            """)
                    .params(gatewayId, intentUuid.trim())
                    .query((rs, n) -> new CafeteriaIntentDbRow(
                            rs.getLong("id"),
                            rs.getString("intent_uuid"),
                            rs.getLong("gateway_id"),
                            rs.getLong("payer_user_id"),
                            rs.getString("allocations_json"),
                            rs.getInt("subtotal_cents"),
                            rs.getString("status")))
                    .optional();
            if (byUuid.isPresent()) {
                return byUuid;
            }
        }
        if (providerSessionId != null && !providerSessionId.isBlank()) {
            return jdbc.sql("""
                            SELECT id, intent_uuid, gateway_id, payer_user_id, allocations_json,
                                   subtotal_cents, status
                            FROM dbo.cafeteria_payment_intents
                            WHERE gateway_id = ? AND provider_session_id = ?
                            """)
                    .params(gatewayId, providerSessionId.trim())
                    .query((rs, n) -> new CafeteriaIntentDbRow(
                            rs.getLong("id"),
                            rs.getString("intent_uuid"),
                            rs.getLong("gateway_id"),
                            rs.getLong("payer_user_id"),
                            rs.getString("allocations_json"),
                            rs.getInt("subtotal_cents"),
                            rs.getString("status")))
                    .optional();
        }
        return Optional.empty();
    }

    private int settleCafeteriaIntent(
            JdbcClient jdbc,
            GatewayRow gw,
            CafeteriaIntentDbRow intent,
            VerifiedWebhookEvent event,
            LocalDateTime settledUtc) {
        List<CafeteriaAllocationItem> allocations = parseCafeteriaAllocations(intent.allocationsJson());
        Map<Long, List<CafeteriaAllocationItem>> byStudent = new TreeMap<>();
        for (CafeteriaAllocationItem item : allocations) {
            byStudent.computeIfAbsent(item.studentId(), k -> new ArrayList<>()).add(item);
        }
        for (Long studentId : byStudent.keySet()) {
            acquireInlineTransactionLock(jdbc, "cafeteria:student:" + studentId);
        }

        String extRef = truncate(
                event.providerPaymentRef() != null && !event.providerPaymentRef().isBlank()
                        ? event.providerPaymentRef()
                        : event.providerEventId(),
                100);
        String memo = truncate("Online prepayment (" + gw.displayName() + ")", 300);
        int totalCredited = 0;

        for (List<CafeteriaAllocationItem> studentItems : byStudent.values()) {
            for (CafeteriaAllocationItem item : studentItems) {
                long currentBal = jdbc.sql("SELECT balance_cents FROM dbo.cafeteria_accounts WHERE id = ?")
                        .param(item.accountId())
                        .query(Long.class)
                        .single();
                long newBal = currentBal + item.amountCents();
                jdbc.sql("""
                                UPDATE dbo.cafeteria_accounts
                                SET balance_cents = ?, balance_dollars = ?, updated_at = ?
                                WHERE id = ?
                                """)
                        .params(newBal, centsToDollars(newBal), settledUtc, item.accountId())
                        .update();
                jdbc.sql("""
                                INSERT INTO dbo.cafeteria_ledger_transactions (
                                    account_id, entry_type, amount_cents, amount_dollars,
                                    balance_after_cents, balance_after_dollars,
                                    payment_intent_id, external_ref, memo, created_by_user_id, created_at
                                ) VALUES (?, N'deposit_online', ?, ?, ?, ?, ?, ?, ?, NULL, ?)
                                """)
                        .params(
                                item.accountId(),
                                (long) item.amountCents(),
                                centsToDollars(item.amountCents()),
                                newBal,
                                centsToDollars(newBal),
                                intent.id(),
                                extRef,
                                memo,
                                settledUtc)
                        .update();
                totalCredited += item.amountCents();
            }
        }

        jdbc.sql("""
                        UPDATE dbo.cafeteria_payment_intents
                        SET status = N'succeeded', settled_at = ?, updated_at = ?
                        WHERE id = ?
                        """)
                .params(settledUtc, settledUtc, intent.id())
                .update();
        return totalCredited;
    }

    private void reverseCafeteriaIntent(
            JdbcClient jdbc,
            GatewayRow gw,
            CafeteriaIntentDbRow intent,
            VerifiedWebhookEvent event,
            String entryType,
            LocalDateTime processedUtc) {
        List<CafeteriaAllocationItem> allocations = parseCafeteriaAllocations(intent.allocationsJson());
        Map<Long, List<CafeteriaAllocationItem>> byStudent = new TreeMap<>();
        for (CafeteriaAllocationItem item : allocations) {
            byStudent.computeIfAbsent(item.studentId(), k -> new ArrayList<>()).add(item);
        }
        for (Long studentId : byStudent.keySet()) {
            acquireInlineTransactionLock(jdbc, "cafeteria:student:" + studentId);
        }

        String extRef = truncate(
                event.providerPaymentRef() != null && !event.providerPaymentRef().isBlank()
                        ? event.providerPaymentRef()
                        : event.providerEventId(),
                100);
        String label = "chargeback".equals(entryType) ? "Online chargeback" : "Online refund";
        String memo = truncate(label + " (" + gw.displayName() + ")", 300);

        for (List<CafeteriaAllocationItem> studentItems : byStudent.values()) {
            for (CafeteriaAllocationItem item : studentItems) {
                long currentBal = jdbc.sql("SELECT balance_cents FROM dbo.cafeteria_accounts WHERE id = ?")
                        .param(item.accountId())
                        .query(Long.class)
                        .single();
                long debit = -((long) item.amountCents());
                long newBal = currentBal + debit;
                jdbc.sql("""
                                UPDATE dbo.cafeteria_accounts
                                SET balance_cents = ?, balance_dollars = ?, updated_at = ?
                                WHERE id = ?
                                """)
                        .params(newBal, centsToDollars(newBal), processedUtc, item.accountId())
                        .update();
                jdbc.sql("""
                                INSERT INTO dbo.cafeteria_ledger_transactions (
                                    account_id, entry_type, amount_cents, amount_dollars,
                                    balance_after_cents, balance_after_dollars,
                                    payment_intent_id, external_ref, memo, created_by_user_id, created_at
                                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, NULL, ?)
                                """)
                        .params(
                                item.accountId(),
                                entryType,
                                debit,
                                centsToDollars(debit),
                                newBal,
                                centsToDollars(newBal),
                                intent.id(),
                                extRef,
                                memo,
                                processedUtc)
                        .update();
            }
        }
    }

    private static List<CafeteriaAllocationItem> parseCafeteriaAllocations(String allocationsJson) {
        List<Map<String, Object>> parsed = JSON.readValue(allocationsJson, ALLOC_LIST);
        List<CafeteriaAllocationItem> items = new ArrayList<>(parsed.size());
        for (Map<String, Object> m : parsed) {
            long studentId = ((Number) m.get("studentId")).longValue();
            long accountId = ((Number) m.get("accountId")).longValue();
            int amountCents = ((Number) m.get("amountCents")).intValue();
            if (amountCents > 0) {
                items.add(new CafeteriaAllocationItem(studentId, accountId, amountCents));
            }
        }
        return items;
    }

    private static void acquireInlineTransactionLock(JdbcClient jdbc, String resourceKey) {
        Integer rc = jdbc.sql("""
                        SET NOCOUNT ON;
                        DECLARE @rc INT;
                        EXEC @rc = sys.sp_getapplock @Resource = ?, @LockMode = 'Exclusive',
                             @LockOwner = 'Transaction', @LockTimeout = 10000;
                        SELECT @rc;
                        """)
                .param(resourceKey)
                .query(Integer.class)
                .single();
        if (rc == null || rc < 0) {
            throw new IllegalStateException(
                    "Could not acquire transaction lock '" + resourceKey + "' (rc=" + rc + ").");
        }
    }

    private String encryptGatewayCredentials(String slug, long gatewayId, Map<String, String> creds) {
        String json = JSON.writeValueAsString(creds);
        byte[] encrypted = authSecrets.encrypt(json.getBytes(StandardCharsets.UTF_8), credentialsAad(slug, gatewayId));
        return Base64.getEncoder().encodeToString(encrypted);
    }

    private Map<String, String> decryptGatewayCredentials(DataSource ds, String districtSlug, long gatewayId) {
        if (authSecrets == null) {
            throw new IllegalStateException("AuthSecrets is required to decrypt cafeteria payment gateway credentials.");
        }
        String raw = JdbcClient.create(ds)
                .sql("SELECT credentials_ciphertext FROM dbo.cafeteria_payment_gateways WHERE id = ?")
                .param(gatewayId)
                .query(String.class)
                .optional()
                .orElseThrow(() -> new IllegalArgumentException("Cafeteria payment gateway not found: " + gatewayId));
        return decryptGatewayCredentialsFromCiphertext(normalizeSlug(districtSlug), gatewayId, raw);
    }

    private Map<String, String> decryptGatewayCredentialsFromCiphertext(
            String slug, long gatewayId, String base64Ciphertext) {
        if (base64Ciphertext == null || base64Ciphertext.isBlank()) {
            return Map.of();
        }
        byte[] raw = Base64.getDecoder().decode(base64Ciphertext.trim());
        byte[] plain = authSecrets.decrypt(raw, credentialsAad(slug, gatewayId));
        return JSON.readValue(new String(plain, StandardCharsets.UTF_8), STR_MAP);
    }

    private static Map<String, String> sanitizeCredentials(Map<String, String> raw) {
        Map<String, String> out = new LinkedHashMap<>();
        if (raw == null) {
            return out;
        }
        for (var e : raw.entrySet()) {
            if (e.getKey() != null && !e.getKey().isBlank() && e.getValue() != null && !e.getValue().isBlank()) {
                out.put(e.getKey().trim(), e.getValue().trim());
            }
        }
        return out;
    }

    private static String normalizeSlug(String slug) {
        if (slug == null || slug.isBlank()) {
            throw new IllegalArgumentException("District slug is required.");
        }
        return slug.trim().toLowerCase(Locale.ROOT);
    }

    private static String requireNonBlank(String value, String label, int maxLen) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(label + " is required.");
        }
        String trimmed = value.trim();
        if (trimmed.length() > maxLen) {
            throw new IllegalArgumentException(label + " must be at most " + maxLen + " characters.");
        }
        return trimmed;
    }

    private static String requireNonBlankLower(String value, String label, int maxLen) {
        return requireNonBlank(value, label, maxLen).toLowerCase(Locale.ROOT);
    }

    private static String requireAllowed(String value, Set<String> allowed, String label) {
        String clean = value == null ? "" : value.trim().toLowerCase(Locale.ROOT);
        if (!allowed.contains(clean)) {
            throw new IllegalArgumentException("Unsupported " + label + ": " + value);
        }
        return clean;
    }

    private static String sha256Hex(byte[] bytes) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(bytes);
            return HexFormat.of().formatHex(digest);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("SHA-256 unavailable.", e);
        }
    }

    private static String truncate(String value, int maxLen) {
        if (value == null) {
            return null;
        }
        return value.length() <= maxLen ? value : value.substring(0, maxLen);
    }

    private static String normalizeShiftMealPeriod(String mealPeriod) {
        if (mealPeriod == null || mealPeriod.isBlank()) {
            return "lunch";
        }
        String clean = mealPeriod.trim().toLowerCase(Locale.ROOT);
        return switch (clean) {
            case "breakfast", "lunch", "all_day" -> clean;
            default -> throw new IllegalArgumentException("Unsupported shift meal period: " + mealPeriod);
        };
    }
}
