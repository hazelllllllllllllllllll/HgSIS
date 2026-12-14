package org.hydrogen.domain.fees;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.sql.Date;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Types;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.TreeMap;
import java.util.UUID;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import javax.sql.DataSource;
import org.hydrogen.db.audit.ActorContextConnection;
import org.hydrogen.db.lock.AppLockService;
import org.hydrogen.domain.fees.FeeModels.DistrictSettings;
import org.hydrogen.domain.fees.FeeModels.LedgerTransaction;
import org.hydrogen.domain.fees.FeeModels.ObligationPaymentLine;
import org.hydrogen.domain.fees.FeeModels.ReceiptSummary;
import org.hydrogen.domain.fees.FeeModels.StudentAccountSummary;
import org.hydrogen.domain.fees.FeePhase2Models.GatewayProfileView;
import org.hydrogen.domain.fees.FeePhase2Models.OnlineCheckoutRequest;
import org.hydrogen.domain.fees.FeePhase2Models.OnlineCheckoutSessionResult;
import org.hydrogen.domain.fees.FeePhase2Models.PortalChildBalance;
import org.hydrogen.domain.fees.FeePhase2Models.PortalFeesWorkspace;
import org.hydrogen.domain.fees.FeePhase2Models.PortalObligationItem;
import org.hydrogen.domain.fees.FeePhase2Models.PortalWaiverRequestSummary;
import org.hydrogen.domain.fees.FeePhase2Models.SimulatorCheckoutView;
import org.hydrogen.domain.fees.FeePhase2Models.SimulatorLineItem;
import org.hydrogen.domain.fees.FeePhase2Models.WebhookSettlementResult;
import org.hydrogen.domain.portals.PortalAccessService;
import org.hydrogen.domain.portals.PortalAccessService.AccessDecision;
import org.hydrogen.domain.portals.PortalAccessService.AccessStatus;
import org.hydrogen.domain.portals.PortalAccessService.PortalHomeView;
import org.hydrogen.domain.portals.PortalAccessService.ViewerRole;
import org.hydrogen.spi.payments.PaymentGatewayProvider;
import org.hydrogen.spi.payments.PaymentGatewayProvider.CheckoutRequest;
import org.hydrogen.spi.payments.PaymentGatewayProvider.CheckoutSession;
import org.hydrogen.spi.payments.PaymentGatewayProvider.LineAllocation;
import org.hydrogen.spi.payments.PaymentGatewayProvider.VerifiedWebhookEvent;
import org.springframework.jdbc.core.SqlParameterValue;
import org.springframework.jdbc.core.simple.JdbcClient;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * FERPA Age-18-gated Parent &amp; Student Portal multi-child online checkout, itemized guardian
 * convenience-fee calculation, local checkout simulator, and stateless HMAC-verified idempotent
 * webhook settlement into the append-only Fees ledger ({@code dbo.fee_payment_intents},
 * {@code dbo.fee_payment_webhook_events}, {@code dbo.fee_ledger_transactions},
 * {@code dbo.fee_ledger_allocations}, and balanced MPSAM {@code dbo.fee_gl_journal_lines}).
 */
public class FeeOnlineCheckoutService {

    public static final String SIGNATURE_HEADER = "X-Hydrogen-Fees-Signature";
    public static final int MAX_WEBHOOK_BYTES = 256 * 1024;
    public static final long REPLAY_TOLERANCE_SECONDS = 300L;

    private static final BigDecimal HUNDRED = new BigDecimal("100");
    private static final int LOCK_TIMEOUT_SECONDS = 10;
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final TypeReference<List<Map<String, Object>>> ALLOC_LIST = new TypeReference<>() {};

    private final FeeAccessService access;
    private final FeeLedgerService ledger;
    private final FeeWaiverCipherService waiverCipher;
    private final FeeGatewayConfigService gatewayConfig;
    private final AppLockService locks;
    private final PortalAccessService portalAccess;
    private final Clock clock;

    public FeeOnlineCheckoutService(
            FeeAccessService access,
            FeeLedgerService ledger,
            FeeWaiverCipherService waiverCipher,
            FeeGatewayConfigService gatewayConfig,
            AppLockService locks,
            PortalAccessService portalAccess) {
        this(access, ledger, waiverCipher, gatewayConfig, locks, portalAccess, Clock.systemUTC());
    }

    public FeeOnlineCheckoutService(
            FeeAccessService access,
            FeeLedgerService ledger,
            FeeWaiverCipherService waiverCipher,
            FeeGatewayConfigService gatewayConfig,
            AppLockService locks,
            PortalAccessService portalAccess,
            Clock clock) {
        this.access = Objects.requireNonNull(access, "access");
        this.ledger = Objects.requireNonNull(ledger, "ledger");
        this.waiverCipher = Objects.requireNonNull(waiverCipher, "waiverCipher");
        this.gatewayConfig = Objects.requireNonNull(gatewayConfig, "gatewayConfig");
        this.locks = Objects.requireNonNull(locks, "locks");
        this.portalAccess = Objects.requireNonNull(portalAccess, "portalAccess");
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    // ---- 1. Portal Multi-Child Fees Workspace (FERPA Age-18 Gated) -------------------------------------

    public PortalFeesWorkspace loadPortalWorkspace(DataSource ds, long portalUserId) {
        Objects.requireNonNull(ds, "ds");
        if (!access.isModuleEnabled(ds)) {
            return PortalFeesWorkspace.disabled();
        }
        PortalHomeView home = portalAccess.resolvePortalHome(ds, portalUserId);
        if (!home.hasAccess()) {
            return new PortalFeesWorkspace(
                    true, false, ViewerRole.NONE.name(), home.viewerDisplayName(),
                    FeeModels.ZERO, 0, FeeModels.ZERO, 0, true, List.of(), List.of(), List.of());
        }

        JdbcClient jdbc = JdbcClient.create(ds);
        long sy = ledger.currentSchoolYearId(ds);
        DistrictSettings settings = ledger.loadSettings(ds);

        List<PortalChildBalance> children = new ArrayList<>();
        List<Long> permittedStudentIds = new ArrayList<>();
        int excludedAge18 = 0;

        if (home.primaryRole() == ViewerRole.STUDENT && home.ownStudentId() != null) {
            AccessDecision dec = portalAccess.authorizeStudentAccess(ds, portalUserId, home.ownStudentId());
            if (dec.allowed()) {
                children.add(loadPortalChildBalance(jdbc, home.ownStudentId(), sy));
                permittedStudentIds.add(home.ownStudentId());
            }
        } else {
            for (var card : home.linkedStudents()) {
                if (card.accessStatus() == AccessStatus.AGE_18_CONSENT_REQUIRED) {
                    excludedAge18++;
                    continue;
                }
                AccessDecision dec = portalAccess.authorizeStudentAccess(ds, portalUserId, card.studentId());
                if (dec.allowed()) {
                    children.add(loadPortalChildBalance(jdbc, card.studentId(), sy));
                    permittedStudentIds.add(card.studentId());
                } else if (dec.status() == AccessStatus.AGE_18_CONSENT_REQUIRED) {
                    excludedAge18++;
                }
            }
        }

        BigDecimal totalDue = FeeModels.ZERO;
        BigDecimal totalPaid = FeeModels.ZERO;
        int childrenWithOpen = 0;
        for (PortalChildBalance child : children) {
            if (child.currentBalance().signum() > 0) {
                totalDue = FeeModels.money(totalDue.add(child.currentBalance()));
            }
            totalPaid = FeeModels.money(totalPaid.add(child.paidThisYear()));
            if (!child.openObligations().isEmpty()) {
                childrenWithOpen++;
            }
        }

        List<GatewayProfileView> activeGateways = gatewayConfig.listActiveGatewaysInternal(ds);
        List<PortalWaiverRequestSummary> waiverRequests =
                waiverCipher.listPortalWaiverRequests(ds, permittedStudentIds);

        return new PortalFeesWorkspace(
                true, true, home.primaryRole().name(), home.viewerDisplayName(),
                totalDue, childrenWithOpen, totalPaid, excludedAge18,
                settings.allowPortalPartialPayments(), children, activeGateways, waiverRequests);
    }

    // ---- 2. Create Pending Online Checkout Session (303 Redirect Target) -------------------------------

    public OnlineCheckoutSessionResult createCheckoutSession(
            DataSource ds, String districtSlug, long portalUserId, OnlineCheckoutRequest req) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(req, "req");
        if (!access.isModuleEnabled(ds)) {
            throw new SecurityException("Fees module is not enabled.");
        }
        if (req.allocations().isEmpty()) {
            throw new IllegalArgumentException("Select at least one open fee item to pay.");
        }

        JdbcClient jdbc = JdbcClient.create(ds);
        GatewayProfileView gw = gatewayConfig.loadGatewayByIdInternal(jdbc, req.gatewayId())
                .filter(GatewayProfileView::active)
                .orElseThrow(() -> new IllegalArgumentException("Selected online payment gateway is not active."));
        DistrictSettings settings = ledger.loadSettings(ds);

        // Deduplicate & verify every obligation belongs to a FERPA-permitted child and matches gateway fund scope.
        Map<Long, BigDecimal> requestedMap = new LinkedHashMap<>();
        for (ObligationPaymentLine line : req.allocations()) {
            BigDecimal amt = FeeLedgerService.requirePositive(line.amount(), "Payment amount");
            requestedMap.merge(line.obligationId(), amt, (a, b) -> FeeModels.money(a.add(b)));
        }

        record ObInfo(long id, long studentId, String studentName, String fundCode, String description,
                      BigDecimal remainingBalance) {}
        List<Map<String, Object>> allocJsonItems = new ArrayList<>();
        List<LineAllocation> spiLines = new ArrayList<>();
        BigDecimal subtotal = FeeModels.ZERO;
        Long payerGuardianId = null;

        for (var entry : requestedMap.entrySet()) {
            long obId = entry.getKey();
            BigDecimal payAmt = entry.getValue();
            ObInfo ob = jdbc.sql("""
                            SELECT ob.id, ob.student_id,
                                   (st.first_name COLLATE DATABASE_DEFAULT + N' ' + st.last_name COLLATE DATABASE_DEFAULT) AS stu_name,
                                   ob.fund_code, ob.description, ob.remaining_balance
                            FROM dbo.fee_student_obligations AS ob
                            JOIN dbo.students AS st ON st.id = ob.student_id
                            WHERE ob.id = ?
                              AND ob.remaining_balance > 0.00
                              AND ob.status IN (N'open', N'partially_paid')
                            """)
                    .param(obId)
                    .query((rs, n) -> new ObInfo(
                            rs.getLong("id"), rs.getLong("student_id"), rs.getString("stu_name"),
                            rs.getString("fund_code"), rs.getString("description"),
                            FeeModels.money(rs.getBigDecimal("remaining_balance"))))
                    .optional()
                    .orElseThrow(() -> new IllegalArgumentException("Fee item #" + obId + " is no longer open for payment."));

            AccessDecision dec = portalAccess.authorizeStudentAccess(ds, portalUserId, ob.studentId());
            if (!dec.allowed()) {
                throw new SecurityException("Not authorized to pay fees for student " + ob.studentId());
            }
            if (payerGuardianId == null && dec.guardianId() != null) {
                payerGuardianId = dec.guardianId();
            }
            if (!FeeGatewayConfigService.fundMatchesScope(gw.fundScope(), ob.fundCode())) {
                throw new IllegalArgumentException(
                        "Fee item '" + ob.description() + "' (Fund " + ob.fundCode()
                                + ") must be paid through a matching " + gw.fundScopeLabel() + " gateway.");
            }
            if (payAmt.compareTo(ob.remainingBalance()) > 0) {
                throw new IllegalArgumentException(
                        "Payment for '" + ob.description() + "' cannot exceed open balance "
                                + FeeModels.formatUsd(ob.remainingBalance()) + ".");
            }
            if (!settings.allowPortalPartialPayments() && payAmt.compareTo(ob.remainingBalance()) != 0) {
                throw new IllegalArgumentException(
                        "Partial online payments are disabled; please pay the full open amount for '" + ob.description() + "'.");
            }

            subtotal = FeeModels.money(subtotal.add(payAmt));
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("studentId", ob.studentId());
            item.put("studentDisplayName", ob.studentName());
            item.put("obligationId", ob.id());
            item.put("fundCode", ob.fundCode());
            item.put("description", ob.description());
            item.put("amount", payAmt.toPlainString());
            allocJsonItems.add(item);

            spiLines.add(new LineAllocation("fee_obligation", ob.id(), ob.description(), toCents(payAmt)));
        }

        if (subtotal.compareTo(gw.minPaymentAmount()) < 0) {
            throw new IllegalArgumentException(
                    "Minimum online payment amount is " + FeeModels.formatUsd(gw.minPaymentAmount()) + ".");
        }

        BigDecimal convenienceFee = FeeGatewayConfigService.computeConvenienceFee(gw, subtotal);
        BigDecimal totalCharged = FeeModels.money(subtotal.add(convenienceFee));
        String intentUuid = UUID.randomUUID().toString();
        String allocJson = JSON.writeValueAsString(allocJsonItems);
        final Long finalGuardianId = payerGuardianId;
        final BigDecimal finalSubtotal = subtotal;

        long intentId;
        try {
            intentId = new ActorContextConnection(ds).callAs(portalUserId, conn -> {
                try (PreparedStatement ps = conn.prepareStatement("""
                        INSERT INTO dbo.fee_payment_intents
                            (intent_uuid, gateway_id, payer_user_id, payer_guardian_id,
                             allocations_json, subtotal_amount, convenience_fee_amount, total_charged_amount, status)
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?, N'pending');
                        SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                        """)) {
                    ps.setString(1, intentUuid);
                    ps.setLong(2, gw.id());
                    ps.setLong(3, portalUserId);
                    if (finalGuardianId == null) ps.setNull(4, Types.BIGINT);
                    else ps.setLong(4, finalGuardianId);
                    ps.setString(5, allocJson);
                    ps.setBigDecimal(6, finalSubtotal);
                    ps.setBigDecimal(7, convenienceFee);
                    ps.setBigDecimal(8, totalCharged);
                    return FeeLedgerService.readInsertedId(ps);
                }
            });
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to create online payment checkout intent", e);
        }

        String payerEmail = jdbc.sql("SELECT email FROM dbo.users WHERE id = ?")
                .param(portalUserId).query(String.class).optional().orElse("");
        String baseOrigin = (req.baseUrl() == null || req.baseUrl().isBlank()) ? "" : req.baseUrl().replaceAll("/+$", "");
        String successReturn = baseOrigin + "/portal/fees?payment=returned&intent=" + intentUuid;
        String cancelReturn = baseOrigin + "/portal/fees?payment=cancelled&intent=" + intentUuid;

        Optional<PaymentGatewayProvider> spiOpt = gatewayConfig.findSpiProvider(gw.providerKey());
        String providerSessionId;
        String redirectUrl;
        boolean simulatorMode;

        if (spiOpt.isPresent()) {
            Map<String, String> creds = gatewayConfig.decryptCredentials(ds, districtSlug, gw.id());
            CheckoutSession session = spiOpt.get().createCheckoutSession(
                    new CheckoutRequest(
                            PaymentGatewayProvider.MODULE_FEES,
                            intentUuid,
                            districtSlug,
                            portalUserId,
                            payerEmail,
                            "USD",
                            spiLines,
                            toCents(convenienceFee),
                            successReturn,
                            cancelReturn,
                            Map.of("fundScope", gw.fundScope(), "gatewayId", Long.toString(gw.id()))),
                    creds);
            providerSessionId = session.providerSessionId();
            redirectUrl = session.checkoutUrl();
            simulatorMode = false;
        } else {
            providerSessionId = "sim_" + intentUuid;
            redirectUrl = "/portal/fees/checkout/simulator/" + intentUuid;
            simulatorMode = true;
        }

        LocalDateTime nowUtc = LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
        jdbc.sql("""
                UPDATE dbo.fee_payment_intents
                SET provider_session_id = ?, updated_at = ?
                WHERE id = ?
                """).params(providerSessionId, nowUtc, intentId).update();

        return new OnlineCheckoutSessionResult(
                intentId, intentUuid, gw.id(), gw.providerKey(), gw.displayName(),
                providerSessionId, redirectUrl, subtotal, convenienceFee, totalCharged,
                gw.feePaidBy(), simulatorMode);
    }

    // ---- 3. Built-In Checkout Simulator View & Completion ----------------------------------------------

    public SimulatorCheckoutView loadSimulatorCheckout(DataSource ds, long portalUserId, String intentUuid) {
        Objects.requireNonNull(ds, "ds");
        if (!access.isModuleEnabled(ds)) {
            throw new SecurityException("Fees module is not enabled.");
        }
        if (intentUuid == null || intentUuid.isBlank()) {
            throw new IllegalArgumentException("Checkout session token is required.");
        }
        JdbcClient jdbc = JdbcClient.create(ds);
        record Row(long id, String uuid, long payerUserId, String providerKey, String gwName, String mode,
                   String status, BigDecimal subtotal, BigDecimal convFee, BigDecimal total,
                   String feePaidBy, String allocJson) {}
        Row r = jdbc.sql("""
                        SELECT pi.id, pi.intent_uuid, pi.payer_user_id, gw.provider_key, gw.display_name,
                               gw.mode, pi.status, pi.subtotal_amount, pi.convenience_fee_amount,
                               pi.total_charged_amount, gw.fee_paid_by, pi.allocations_json
                        FROM dbo.fee_payment_intents AS pi
                        JOIN dbo.fee_payment_gateways AS gw ON gw.id = pi.gateway_id
                        WHERE pi.intent_uuid = ?
                        """)
                .param(intentUuid.trim())
                .query((rs, n) -> new Row(
                        rs.getLong("id"), rs.getString("intent_uuid"), rs.getLong("payer_user_id"),
                        rs.getString("provider_key"), rs.getString("display_name"), rs.getString("mode"),
                        rs.getString("status"), rs.getBigDecimal("subtotal_amount"),
                        rs.getBigDecimal("convenience_fee_amount"), rs.getBigDecimal("total_charged_amount"),
                        rs.getString("fee_paid_by"), rs.getString("allocations_json")))
                .optional()
                .orElseThrow(() -> new IllegalArgumentException("Checkout session not found."));

        if (r.payerUserId() != portalUserId) {
            throw new SecurityException("Not authorized to access this checkout session.");
        }

        List<Map<String, Object>> parsed = JSON.readValue(r.allocJson(), ALLOC_LIST);
        List<SimulatorLineItem> items = new ArrayList<>();
        for (Map<String, Object> m : parsed) {
            items.add(new SimulatorLineItem(
                    ((Number) m.get("studentId")).longValue(),
                    Objects.toString(m.get("studentDisplayName"), "Student"),
                    ((Number) m.get("obligationId")).longValue(),
                    Objects.toString(m.get("description"), "Fee item"),
                    Objects.toString(m.get("fundCode"), "11"),
                    new BigDecimal(m.get("amount").toString())));
        }

        return new SimulatorCheckoutView(
                r.id(), r.uuid(), r.providerKey(), r.gwName(), r.mode(), r.status(),
                r.subtotal(), r.convFee(), r.total(), r.feePaidBy(), items);
    }

    public WebhookSettlementResult completeSimulatorCheckout(
            DataSource ds, String districtSlug, long portalUserId, String intentUuid, String outcome) {
        Objects.requireNonNull(ds, "ds");
        SimulatorCheckoutView sim = loadSimulatorCheckout(ds, portalUserId, intentUuid);
        JdbcClient jdbc = JdbcClient.create(ds);
        long gatewayId = jdbc.sql("SELECT gateway_id FROM dbo.fee_payment_intents WHERE id = ?")
                .param(sim.intentId()).query(Long.class).single();

        String cleanOutcome = outcome == null ? "succeed" : outcome.trim().toLowerCase(Locale.ROOT);
        if ("cancel".equals(cleanOutcome) || "cancelled".equals(cleanOutcome)) {
            LocalDateTime nowUtc = LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
            jdbc.sql("""
                    UPDATE dbo.fee_payment_intents
                    SET status = N'expired', updated_at = ?
                    WHERE id = ? AND status = N'pending'
                    """).params(nowUtc, sim.intentId()).update();
            return new WebhookSettlementResult(
                    true, false, sim.providerKey(), "sim_cancel_" + sim.intentUuid(),
                    PaymentGatewayProvider.EVENT_CHECKOUT_EXPIRED, sim.intentUuid(),
                    null, null, FeeModels.ZERO, "Checkout cancelled by payer.");
        }

        Map<String, String> creds = gatewayConfig.decryptCredentials(ds, districtSlug, gatewayId);
        String webhookSecret = resolveWebhookSecret(creds);
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("eventId", "sim_evt_" + sim.intentUuid());
        payload.put("eventType", PaymentGatewayProvider.EVENT_CHECKOUT_COMPLETED);
        payload.put("intentUuid", sim.intentUuid());
        payload.put("providerSessionId", "sim_" + sim.intentUuid());
        payload.put("providerPaymentRef", "SIM-" + sim.intentUuid().substring(0, 8).toUpperCase(Locale.ROOT));
        payload.put("amountCents", toCents(sim.subtotalAmount()));
        payload.put("occurredAt", clock.instant().toString());
        payload.put("summary", "Simulator hosted checkout settlement");

        byte[] rawBody = JSON.writeValueAsString(payload).getBytes(StandardCharsets.UTF_8);
        String sig = signWebhookPayload(webhookSecret, clock.instant().getEpochSecond(), rawBody);
        return handleWebhook(ds, districtSlug, sim.providerKey(), Map.of(SIGNATURE_HEADER, sig), rawBody);
    }

    // ---- 4. Stateless HMAC-Verified Webhook Settlement (Atomic & Idempotent) ---------------------------

    public WebhookSettlementResult handleWebhook(
            DataSource ds,
            String districtSlug,
            String providerKey,
            Map<String, String> headers,
            byte[] rawBody) {
        Objects.requireNonNull(ds, "ds");
        if (!access.isModuleEnabled(ds)) {
            throw new SecurityException("Fees module is disabled.");
        }
        if (rawBody == null || rawBody.length == 0) {
            throw new IllegalArgumentException("Webhook body is empty.");
        }
        if (rawBody.length > MAX_WEBHOOK_BYTES) {
            throw new IllegalArgumentException("Webhook payload exceeds maximum allowed size (256 KB).");
        }
        String cleanProvider = FeeLedgerService.requireAllowed(
                providerKey, FeeGatewayConfigService.VALID_PROVIDER_KEYS, "Payment provider");

        JdbcClient readJdbc = JdbcClient.create(ds);
        List<GatewayProfileView> candidates = gatewayConfig.listActiveGatewaysByProviderInternal(readJdbc, cleanProvider);
        if (candidates.isEmpty()) {
            throw new SecurityException("No active payment gateway is configured for provider '" + cleanProvider + "'.");
        }

        GatewayProfileView matchedGateway = null;
        VerifiedWebhookEvent verifiedEvent = null;
        Optional<PaymentGatewayProvider> spiOpt = gatewayConfig.findSpiProvider(cleanProvider);

        for (GatewayProfileView gw : candidates) {
            Map<String, String> creds = gatewayConfig.decryptCredentials(ds, districtSlug, gw.id());
            try {
                VerifiedWebhookEvent evt = spiOpt.isPresent()
                        ? spiOpt.get().verifyWebhook(headers, rawBody, creds)
                        : verifyBuiltInHmacWebhook(headers, rawBody, creds);
                if (evt != null) {
                    matchedGateway = gw;
                    verifiedEvent = evt;
                    break;
                }
            } catch (SecurityException | IllegalArgumentException ignored) {
                // Try next fund-scoped gateway for the same providerKey if present
            }
        }

        if (matchedGateway == null || verifiedEvent == null) {
            throw new SecurityException("Webhook signature verification failed or timestamp outside 300s replay limit.");
        }

        final GatewayProfileView gw = matchedGateway;
        final VerifiedWebhookEvent event = verifiedEvent;
        final String payloadHash = FeeGatewayConfigService.sha256Hex(rawBody);
        final String lockKey = "fees:webhook:" + gw.id() + ":" + truncate(event.providerEventId(), 120);

        return locks.withTransactionLock(ds, lockKey, LOCK_TIMEOUT_SECONDS, jdbc -> {
            // 1. Idempotency check on (gateway_id, provider_event_id)
            Optional<Long> existingEventId = jdbc.sql("""
                            SELECT id FROM dbo.fee_payment_webhook_events
                            WHERE gateway_id = ? AND provider_event_id = ?
                            """).params(gw.id(), event.providerEventId()).query(Long.class).optional();
            if (existingEventId.isPresent()) {
                return new WebhookSettlementResult(
                        true, true, cleanProvider, event.providerEventId(), event.eventType(),
                        event.intentUuid(), null, null, FeeModels.ZERO,
                        "Duplicate webhook event ignored idempotently.");
            }

            // 2. Locate payment intent by intent_uuid or provider_session_id
            Optional<IntentDbRow> intentOpt = findPaymentIntent(jdbc, gw.id(), event.intentUuid(), event.providerSessionId());

            Long intentId = intentOpt.map(IntentDbRow::id).orElse(null);
            LocalDateTime processedUtc = LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);

            // 3. Insert deduplication row inside the same transaction as ledger posting
            jdbc.sql("""
                    INSERT INTO dbo.fee_payment_webhook_events
                        (gateway_id, provider_event_id, event_type, intent_id, payload_sha256, processed_at)
                    VALUES (?, ?, ?, ?, ?, ?)
                    """)
                    .params(gw.id(), event.providerEventId(), truncate(event.eventType(), 80),
                            new SqlParameterValue(Types.BIGINT, intentId), payloadHash, processedUtc)
                    .update();

            if (intentOpt.isEmpty()) {
                return new WebhookSettlementResult(
                        true, false, cleanProvider, event.providerEventId(), event.eventType(),
                        event.intentUuid(), null, null, FeeModels.ZERO,
                        "Webhook recorded; no matching checkout intent found.");
            }

            IntentDbRow intent = intentOpt.get();
            String normalizedType = normalizeEventType(event.eventType());

            if (PaymentGatewayProvider.EVENT_CHECKOUT_COMPLETED.equals(normalizedType)) {
                if ("succeeded".equals(intent.status())) {
                    return new WebhookSettlementResult(
                            true, true, cleanProvider, event.providerEventId(), normalizedType,
                            intent.intentUuid(), intent.receiptId(), null, FeeModels.ZERO,
                            "Checkout intent already settled; duplicate payment ignored.");
                }
                return settleIntentPayment(jdbc, ds, gw, intent, event, processedUtc);
            }

            if (PaymentGatewayProvider.EVENT_CHECKOUT_EXPIRED.equals(normalizedType)) {
                jdbc.sql("""
                        UPDATE dbo.fee_payment_intents
                        SET status = N'expired', updated_at = ?
                        WHERE id = ? AND status = N'pending'
                        """).params(processedUtc, intent.id()).update();
                return new WebhookSettlementResult(
                        true, false, cleanProvider, event.providerEventId(), normalizedType,
                        intent.intentUuid(), null, null, FeeModels.ZERO,
                        "Checkout intent marked expired.");
            }

            if (PaymentGatewayProvider.EVENT_DISPUTE_CREATED.equals(normalizedType)) {
                return postChargebackDisputeReversal(jdbc, ds, cleanProvider, intent, event, processedUtc);
            }

            if (PaymentGatewayProvider.EVENT_REFUND_SUCCEEDED.equals(normalizedType)) {
                jdbc.sql("""
                        UPDATE dbo.fee_payment_intents
                        SET status = N'refunded', updated_at = ?
                        WHERE id = ?
                        """).params(processedUtc, intent.id()).update();
                return new WebhookSettlementResult(
                        true, false, cleanProvider, event.providerEventId(), normalizedType,
                        intent.intentUuid(), intent.receiptId(), null, intent.subtotal(),
                        "Checkout intent marked refunded.");
            }

            return new WebhookSettlementResult(
                    true, false, cleanProvider, event.providerEventId(), normalizedType,
                    intent.intentUuid(), intent.receiptId(), null, FeeModels.ZERO,
                    "Webhook event acknowledged.");
        });
    }

    /** Signs a raw JSON webhook body with {@code t=<epoch>,v1=<hmacSha256(t + "." + body, secret)>}. */
    public static String signWebhookPayload(String webhookSecret, long timestampEpochSec, byte[] rawBody) {
        Objects.requireNonNull(webhookSecret, "webhookSecret");
        Objects.requireNonNull(rawBody, "rawBody");
        byte[] prefix = (timestampEpochSec + ".").getBytes(StandardCharsets.UTF_8);
        byte[] combined = new byte[prefix.length + rawBody.length];
        System.arraycopy(prefix, 0, combined, 0, prefix.length);
        System.arraycopy(rawBody, 0, combined, prefix.length, rawBody.length);
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(webhookSecret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            String hex = HexFormat.of().formatHex(mac.doFinal(combined));
            return "t=" + timestampEpochSec + ",v1=" + hex;
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("HmacSHA256 unavailable", e);
        }
    }

    // ---- Internal Settlement & Reversal Primitives -----------------------------------------------------

    private record IntentDbRow(
            long id, String intentUuid, long gatewayId, long payerUserId, Long payerGuardianId,
            String payerName, String allocJson, BigDecimal subtotal, BigDecimal convFee,
            BigDecimal totalCharged, String status, Long receiptId) {}

    private Optional<IntentDbRow> findPaymentIntent(
            JdbcClient jdbc, long gatewayId, String intentUuid, String providerSessionId) {
        if (intentUuid != null && !intentUuid.isBlank()) {
            Optional<IntentDbRow> byUuid = jdbc.sql("""
                            SELECT pi.id, pi.intent_uuid, pi.gateway_id, pi.payer_user_id, pi.payer_guardian_id,
                                   u.display_name AS payer_name, pi.allocations_json, pi.subtotal_amount,
                                   pi.convenience_fee_amount, pi.total_charged_amount, pi.status, pi.receipt_id
                            FROM dbo.fee_payment_intents AS pi
                            JOIN dbo.users AS u ON u.id = pi.payer_user_id
                            WHERE pi.gateway_id = ? AND pi.intent_uuid = ?
                            """)
                    .params(gatewayId, intentUuid.trim())
                    .query(FeeOnlineCheckoutService::mapIntentRow)
                    .optional();
            if (byUuid.isPresent()) return byUuid;
        }
        if (providerSessionId != null && !providerSessionId.isBlank()) {
            return jdbc.sql("""
                            SELECT pi.id, pi.intent_uuid, pi.gateway_id, pi.payer_user_id, pi.payer_guardian_id,
                                   u.display_name AS payer_name, pi.allocations_json, pi.subtotal_amount,
                                   pi.convenience_fee_amount, pi.total_charged_amount, pi.status, pi.receipt_id
                            FROM dbo.fee_payment_intents AS pi
                            JOIN dbo.users AS u ON u.id = pi.payer_user_id
                            WHERE pi.gateway_id = ? AND pi.provider_session_id = ?
                            """)
                    .params(gatewayId, providerSessionId.trim())
                    .query(FeeOnlineCheckoutService::mapIntentRow)
                    .optional();
        }
        return Optional.empty();
    }

    private static IntentDbRow mapIntentRow(java.sql.ResultSet rs, int n) throws SQLException {
        long gId = rs.getLong("payer_guardian_id");
        boolean gNull = rs.wasNull();
        long rId = rs.getLong("receipt_id");
        boolean rNull = rs.wasNull();
        return new IntentDbRow(
                rs.getLong("id"), rs.getString("intent_uuid"), rs.getLong("gateway_id"),
                rs.getLong("payer_user_id"), gNull ? null : gId, rs.getString("payer_name"),
                rs.getString("allocations_json"), FeeModels.money(rs.getBigDecimal("subtotal_amount")),
                FeeModels.money(rs.getBigDecimal("convenience_fee_amount")),
                FeeModels.money(rs.getBigDecimal("total_charged_amount")),
                rs.getString("status"), rNull ? null : rId);
    }

    private WebhookSettlementResult settleIntentPayment(
            JdbcClient jdbc,
            DataSource ds,
            GatewayProfileView gw,
            IntentDbRow intent,
            VerifiedWebhookEvent event,
            LocalDateTime settledUtc) {
        List<Map<String, Object>> rawAllocs = JSON.readValue(intent.allocJson(), ALLOC_LIST);

        record ObAlloc(long studentId, long schoolId, long schoolYearId, long obligationId,
                       String fundCode, String glRev, String description, BigDecimal amount) {}
        Map<Long, List<ObAlloc>> byStudent = new TreeMap<>();
        long primarySchoolId = 0L;

        for (Map<String, Object> m : rawAllocs) {
            long obId = ((Number) m.get("obligationId")).longValue();
            BigDecimal payAmt = FeeModels.money(new BigDecimal(m.get("amount").toString()));
            ObAlloc ob = jdbc.sql("""
                            SELECT id, student_id, school_id, school_year_id, fund_code, gl_revenue_account, description
                            FROM dbo.fee_student_obligations
                            WHERE id = ?
                            """)
                    .param(obId)
                    .query((rs, n) -> new ObAlloc(
                            rs.getLong("student_id"), rs.getLong("school_id"), rs.getLong("school_year_id"),
                            rs.getLong("id"), rs.getString("fund_code"), rs.getString("gl_revenue_account"),
                            rs.getString("description"), payAmt))
                    .single();
            if (primarySchoolId == 0L) {
                primarySchoolId = ob.schoolId();
            }
            byStudent.computeIfAbsent(ob.studentId(), k -> new ArrayList<>()).add(ob);
        }

        // Acquire per-student locks in deterministic ascending student_id order (deadlock-free)
        for (Long stuId : byStudent.keySet()) {
            FeeGatewayConfigService.acquireInlineTransactionLock(jdbc, "fees:student:" + stuId);
        }

        LocalDate postDate = settledUtc.toLocalDate();
        String rcptNo = FeeGatewayConfigService.nextReceiptNumber(jdbc, postDate);
        String authRef = (event.providerPaymentRef() != null && !event.providerPaymentRef().isBlank())
                ? event.providerPaymentRef() : event.providerEventId();
        Map<String, String> tenderMap = new LinkedHashMap<>();
        tenderMap.put("type", "online_card");
        tenderMap.put("amount", intent.subtotal().toPlainString());
        tenderMap.put("authRef", authRef);
        if (intent.convFee().signum() > 0) {
            tenderMap.put("convenienceFee", intent.convFee().toPlainString());
        }
        String tenderJson = JSON.writeValueAsString(List.of(tenderMap));
        String receiptNote = intent.convFee().signum() > 0
                ? gw.displayName() + " online payment (includes " + FeeModels.formatUsd(intent.convFee()) + " processing fee)"
                : gw.displayName() + " online payment";

        long receiptId = jdbc.sql("""
                        SET NOCOUNT ON;
                        INSERT INTO dbo.fee_receipts
                            (receipt_number, school_id, drawer_id, payment_intent_id, payer_name,
                             payer_guardian_id, total_amount, tender_summary_json, cashier_user_id,
                             receipt_note, status)
                        VALUES (?, ?, NULL, ?, ?, ?, ?, ?, NULL, ?, N'active');
                        SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                        """)
                .params(rcptNo, primarySchoolId, intent.id(), intent.payerName(),
                        new SqlParameterValue(Types.BIGINT, intent.payerGuardianId()),
                        intent.subtotal(), tenderJson, truncate(receiptNote, 300))
                .query(Long.class)
                .single();

        DistrictSettings settings = ledger.loadSettings(ds);
        for (var stuEntry : byStudent.entrySet()) {
            long stuId = stuEntry.getKey();
            List<ObAlloc> stuAllocs = stuEntry.getValue();
            BigDecimal stuTotal = FeeModels.money(stuAllocs.stream()
                    .map(ObAlloc::amount).reduce(FeeModels.ZERO, BigDecimal::add));
            long acctId = ledger.ensureAccount(jdbc, stuId);
            ObAlloc first = stuAllocs.getFirst();
            String memo = "Online payment (" + rcptNo + ")";

            long txnId = ledger.postLedgerTxn(jdbc, acctId, stuId, first.schoolId(), first.schoolYearId(),
                    "payment", "online_payment", stuTotal.negate(), "online_card",
                    null, authRef, stuAllocs.size() == 1 ? first.obligationId() : null,
                    receiptId, null, intent.id(), null, null, memo, null);

            for (ObAlloc ob : stuAllocs) {
                ledger.insertAllocation(jdbc, txnId, ob.obligationId(), ob.amount().negate());
                BigDecimal curRem = FeeModels.money(jdbc.sql(
                                "SELECT remaining_balance FROM dbo.fee_student_obligations WHERE id = ?")
                        .param(ob.obligationId()).query(BigDecimal.class).single());
                BigDecimal newRem = FeeModels.money(curRem.subtract(ob.amount()).max(FeeModels.ZERO));
                String nextStatus = newRem.signum() == 0 ? "paid" : "partially_paid";
                jdbc.sql("""
                        UPDATE dbo.fee_student_obligations
                        SET paid_amount = paid_amount + ?, remaining_balance = ?,
                            status = ?, updated_at = SYSUTCDATETIME()
                        WHERE id = ?
                        """).params(ob.amount(), newRem, nextStatus, ob.obligationId()).update();

                gatewayConfig.postOnlinePaymentGl(jdbc, settings, txnId, ob.schoolId(), ob.schoolYearId(),
                        postDate, ob.fundCode(), ob.glRev(), ob.amount(), FeeModels.ZERO,
                        "Online receipt " + rcptNo + " - " + ob.description());
            }
        }

        jdbc.sql("""
                UPDATE dbo.fee_payment_intents
                SET status = N'succeeded', receipt_id = ?, settled_at = ?, updated_at = ?
                WHERE id = ?
                """).params(receiptId, settledUtc, settledUtc, intent.id()).update();

        return new WebhookSettlementResult(
                true, false, gw.providerKey(), event.providerEventId(),
                PaymentGatewayProvider.EVENT_CHECKOUT_COMPLETED, intent.intentUuid(),
                receiptId, rcptNo, intent.subtotal(),
                "Online payment settled (" + rcptNo + ").");
    }

    private WebhookSettlementResult postChargebackDisputeReversal(
            JdbcClient jdbc,
            DataSource ds,
            String providerKey,
            IntentDbRow intent,
            VerifiedWebhookEvent event,
            LocalDateTime processedUtc) {
        if ("disputed".equals(intent.status())) {
            return new WebhookSettlementResult(
                    true, true, providerKey, event.providerEventId(),
                    PaymentGatewayProvider.EVENT_DISPUTE_CREATED, intent.intentUuid(),
                    intent.receiptId(), null, FeeModels.ZERO, "Dispute already recorded.");
        }

        if (intent.receiptId() != null && "succeeded".equals(intent.status())) {
            record OrigTxn(long txnId, long accountId, long studentId, long schoolId, long syId, BigDecimal signedAmt) {}
            List<OrigTxn> origTxns = jdbc.sql("""
                            SELECT id, account_id, student_id, school_id, school_year_id, signed_amount
                            FROM dbo.fee_ledger_transactions
                            WHERE receipt_id = ? AND txn_type = N'payment'
                            ORDER BY student_id ASC, id ASC
                            """)
                    .param(intent.receiptId())
                    .query((rs, n) -> new OrigTxn(
                            rs.getLong("id"), rs.getLong("account_id"), rs.getLong("student_id"),
                            rs.getLong("school_id"), rs.getLong("school_year_id"),
                            FeeModels.money(rs.getBigDecimal("signed_amount"))))
                    .list();

            for (OrigTxn t : origTxns) {
                FeeGatewayConfigService.acquireInlineTransactionLock(jdbc, "fees:student:" + t.studentId());
            }

            DistrictSettings settings = ledger.loadSettings(ds);
            LocalDate postDate = processedUtc.toLocalDate();

            for (OrigTxn orig : origTxns) {
                BigDecimal revAmt = FeeModels.money(orig.signedAmt().abs());
                long revTxnId = ledger.postLedgerTxn(jdbc, orig.accountId(), orig.studentId(),
                        orig.schoolId(), orig.syId(), "void_reversal", "chargeback_reversal",
                        revAmt, "online_card", null, event.providerEventId(), null, intent.receiptId(),
                        null, intent.id(), orig.txnId(), null,
                        "Online payment dispute reversal (" + event.providerEventId() + ")", null);

                record OrigAlloc(long obId, BigDecimal amt, String fundCode, String glRev, String desc) {}
                List<OrigAlloc> allocs = jdbc.sql("""
                                SELECT la.obligation_id, la.allocated_amount, ob.fund_code, ob.gl_revenue_account, ob.description
                                FROM dbo.fee_ledger_allocations AS la
                                JOIN dbo.fee_student_obligations AS ob ON ob.id = la.obligation_id
                                WHERE la.ledger_txn_id = ?
                                """)
                        .param(orig.txnId())
                        .query((rs, n) -> new OrigAlloc(
                                rs.getLong("obligation_id"), FeeModels.money(rs.getBigDecimal("allocated_amount")),
                                rs.getString("fund_code"), rs.getString("gl_revenue_account"), rs.getString("description")))
                        .list();

                for (OrigAlloc a : allocs) {
                    BigDecimal restore = FeeModels.money(a.amt().abs());
                    ledger.insertAllocation(jdbc, revTxnId, a.obId(), restore);
                    jdbc.sql("""
                            UPDATE dbo.fee_student_obligations
                            SET paid_amount = CASE WHEN paid_amount >= ? THEN paid_amount - ? ELSE 0.00 END,
                                remaining_balance = remaining_balance + ?,
                                status = CASE WHEN (paid_amount - ?) > 0.00 THEN N'partially_paid' ELSE N'open' END,
                                updated_at = SYSUTCDATETIME()
                            WHERE id = ?
                            """).params(restore, restore, restore, restore, a.obId()).update();

                    String cashGl = FeeLedgerService.cashGlForFund(settings, a.fundCode());
                    String debitGl = "modified_accrual".equals(settings.glAccountingBasis())
                            ? FeeLedgerService.arGlForFund(settings, a.fundCode())
                            : a.glRev();
                    ledger.postBalancedGlLines(jdbc, revTxnId, orig.schoolId(), orig.syId(), postDate,
                            a.fundCode(), null, null, debitGl, cashGl, restore,
                            "Dispute reversal - " + a.desc());
                }
            }
            jdbc.sql("UPDATE dbo.fee_receipts SET status = N'voided' WHERE id = ?").param(intent.receiptId()).update();
        }

        jdbc.sql("UPDATE dbo.fee_payment_intents SET status = N'disputed', updated_at = ? WHERE id = ?")
                .params(processedUtc, intent.id()).update();

        return new WebhookSettlementResult(
                true, false, providerKey, event.providerEventId(),
                PaymentGatewayProvider.EVENT_DISPUTE_CREATED, intent.intentUuid(),
                intent.receiptId(), null, intent.subtotal(),
                "Payment dispute recorded and offsetting reversal posted.");
    }

    private PortalChildBalance loadPortalChildBalance(JdbcClient jdbc, long studentId, long schoolYearId) {
        StudentAccountSummary acct = ledger.loadStudentAccountSummaryInternal(jdbc, studentId, schoolYearId);
        List<PortalObligationItem> openObs = jdbc.sql("""
                        SELECT ob.id, ob.student_id, ob.description, ob.fee_category, ob.fund_code,
                               ob.remaining_balance, ob.due_on, cat.waiver_eligible, ob.status
                        FROM dbo.fee_student_obligations AS ob
                        JOIN dbo.fee_catalog_items AS cat ON cat.id = ob.fee_catalog_id
                        WHERE ob.student_id = ?
                          AND ob.remaining_balance > 0.00
                          AND ob.status IN (N'open', N'partially_paid')
                        ORDER BY ISNULL(ob.due_on, '9999-12-31') ASC, ob.id ASC
                        """)
                .param(studentId)
                .query((rs, n) -> {
                    Date due = rs.getDate("due_on");
                    return new PortalObligationItem(
                            rs.getLong("id"), rs.getLong("student_id"), rs.getString("description"),
                            rs.getString("fee_category"), rs.getString("fund_code"),
                            rs.getBigDecimal("remaining_balance"),
                            due != null ? due.toLocalDate() : null,
                            rs.getBoolean("waiver_eligible"), rs.getString("status"));
                })
                .list();
        List<LedgerTransaction> txns = ledger.loadLedgerInternal(jdbc, studentId, 50);
        List<ReceiptSummary> receipts = ledger.loadStudentReceiptsInternal(jdbc, studentId, 25);
        return new PortalChildBalance(
                studentId, acct.sisId(), acct.displayName(), acct.gradeLevel(), acct.schoolName(),
                acct.currentBalance(), acct.paidThisYear(), openObs, txns, receipts);
    }

    private VerifiedWebhookEvent verifyBuiltInHmacWebhook(
            Map<String, String> headers, byte[] rawBody, Map<String, String> creds) {
        String sigHeader = findHeaderIgnoreCase(headers, SIGNATURE_HEADER, "Stripe-Signature", "X-Webhook-Signature");
        if (sigHeader == null || sigHeader.isBlank()) {
            throw new SecurityException("Missing webhook signature header.");
        }
        String secret = resolveWebhookSecret(creds);
        if (secret == null || secret.isBlank()) {
            throw new SecurityException("Gateway webhook secret is not configured.");
        }

        long timestamp = -1L;
        String v1 = null;
        for (String part : sigHeader.split(",")) {
            String trimmed = part.trim();
            int eq = trimmed.indexOf('=');
            if (eq <= 0) continue;
            String k = trimmed.substring(0, eq).trim();
            String v = trimmed.substring(eq + 1).trim();
            if ("t".equals(k)) {
                try {
                    timestamp = Long.parseLong(v);
                } catch (NumberFormatException e) {
                    throw new SecurityException("Malformed webhook timestamp.");
                }
            } else if ("v1".equals(k)) {
                v1 = v;
            }
        }
        if (timestamp <= 0 || v1 == null || v1.isBlank()) {
            throw new SecurityException("Malformed webhook signature format.");
        }
        long drift = Math.abs(clock.instant().getEpochSecond() - timestamp);
        if (drift > REPLAY_TOLERANCE_SECONDS) {
            throw new SecurityException("Webhook timestamp outside 300-second replay tolerance.");
        }

        String expectedFull = signWebhookPayload(secret, timestamp, rawBody);
        String expectedV1 = expectedFull.substring(expectedFull.indexOf("v1=") + 3);
        if (!MessageDigest.isEqual(
                expectedV1.toLowerCase(Locale.ROOT).getBytes(StandardCharsets.UTF_8),
                v1.toLowerCase(Locale.ROOT).getBytes(StandardCharsets.UTF_8))) {
            throw new SecurityException("Webhook HMAC signature mismatch.");
        }

        JsonNode root = JSON.readTree(rawBody);
        String eventId = root.path("eventId").asString(root.path("id").asString(""));
        String eventType = root.path("eventType").asString(root.path("type").asString(""));
        String intentUuid = root.path("intentUuid").asString("");
        String sessionId = root.path("providerSessionId").asString("");
        String paymentRef = root.path("providerPaymentRef").asString(eventId);
        int amountCents = root.path("amountCents").asInt(0);
        String occurredRaw = root.path("occurredAt").asString("");
        Instant occurredAt = occurredRaw.isBlank() ? clock.instant() : Instant.parse(occurredRaw);
        String summary = root.path("summary").asString("Online payment webhook");

        if (eventId.isBlank() || eventType.isBlank()) {
            throw new IllegalArgumentException("Webhook payload must include eventId and eventType.");
        }
        return new VerifiedWebhookEvent(eventId, eventType, intentUuid, sessionId, paymentRef, amountCents, occurredAt, summary);
    }

    private static String resolveWebhookSecret(Map<String, String> creds) {
        if (creds == null) return "";
        for (String key : List.of("webhookSecret", "webhook_secret", "signingSecret", "secretKey", "apiKey")) {
            String val = creds.get(key);
            if (val != null && !val.isBlank()) {
                return val.trim();
            }
        }
        return "";
    }

    private static String findHeaderIgnoreCase(Map<String, String> headers, String... names) {
        if (headers == null || headers.isEmpty()) return null;
        for (String target : names) {
            for (var e : headers.entrySet()) {
                if (e.getKey() != null && e.getKey().equalsIgnoreCase(target)) {
                    return e.getValue();
                }
            }
        }
        return null;
    }

    private static String normalizeEventType(String raw) {
        String clean = raw == null ? "" : raw.trim().toLowerCase(Locale.ROOT);
        return switch (clean) {
            case "checkout.completed", "checkout.session.completed", "payment.succeeded", "payment_intent.succeeded" ->
                    PaymentGatewayProvider.EVENT_CHECKOUT_COMPLETED;
            case "checkout.expired", "checkout.session.expired", "payment.failed" ->
                    PaymentGatewayProvider.EVENT_CHECKOUT_EXPIRED;
            case "dispute.created", "charge.dispute.created", "chargeback.created" ->
                    PaymentGatewayProvider.EVENT_DISPUTE_CREATED;
            case "refund.succeeded", "charge.refunded" ->
                    PaymentGatewayProvider.EVENT_REFUND_SUCCEEDED;
            default -> clean;
        };
    }

    private static int toCents(BigDecimal amount) {
        return FeeModels.money(amount).multiply(HUNDRED).intValueExact();
    }

    private static String truncate(String s, int max) {
        if (s == null) return "";
        return s.length() <= max ? s : s.substring(0, max);
    }
}
