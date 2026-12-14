package org.hydrogen.domain.fees;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.zaxxer.hikari.HikariDataSource;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.sql.Types;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.lock.AppLockService;
import org.hydrogen.db.migration.HydrogenMigrator;
import org.hydrogen.db.test.SharedSqlServer;
import org.hydrogen.domain.auth.AuthSecrets;
import org.hydrogen.domain.fees.FeeModels.*;
import org.hydrogen.domain.fees.FeePhase2Models.*;
import org.hydrogen.domain.outreach.OutreachSettings;
import org.hydrogen.domain.portals.PortalAccessService;
import org.hydrogen.domain.roles.StudentScopeService;
import org.hydrogen.dr.crypto.DistrictEnvelopeCipher;
import org.hydrogen.dr.crypto.KeyEncryptionKey;
import org.hydrogen.dr.crypto.KeyRing;
import org.hydrogen.spi.payments.PaymentGatewayProvider;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.SqlParameterValue;
import org.springframework.jdbc.core.simple.JdbcClient;
import tools.jackson.databind.json.JsonMapper;

/**
 * Live SQL Server integration proof for Track FEE-P2 — Fees &amp; Student Accounts Phase 2:
 * {@link FeeGatewayConfigService} ({@link AuthSecrets} encryption, Fund 25 rejection, settlement CSV
 * dry-run &amp; idempotent commit), {@link FeeOnlineCheckoutService} (multi-child FERPA Age-18 Portal
 * checkout, itemized convenience fee, idempotent HMAC webhook settlement &amp; dispute reversal),
 * Portal Tier-3 confidential waiver requests, and {@link FeeNoticeService} (multilingual
 * {@code en}/{@code es}/{@code ar}/{@code bn} reminders with FERPA Age-18, {@code no_contact},
 * SMS {@code STOP}, and quiet-hours suppression).
 */
class FeePhase2ServiceTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private static String dbName;
    private static HikariDataSource ds;
    private static JdbcClient jdbc;

    private static FeeAccessService access;
    private static FeeWaiverCipherService waiverCipher;
    private static FeeLedgerService ledger;
    private static FeeGatewayConfigService gatewayConfig;
    private static FeeOnlineCheckoutService checkoutService;
    private static PortalAccessService portalAccess;

    private static long schoolA;
    private static long yearCurrent;

    private static long districtAdmin;
    private static long schoolAdmin;
    private static long bookkeeper;

    private static long familyGuardianUser;
    private static long familyGuardianId;
    private static long minorChild1;
    private static long minorChild2;
    private static long adultChild;
    private static long adultStudentUser;

    private static long spanishStudent;
    private static long arabicStudent;
    private static long bengaliStudent;

    private static long fund11CatalogId;
    private static long fund29CatalogId;

    @BeforeAll
    static void setUp() {
        dbName = SharedSqlServer.createDatabase("fees_p2");
        TenantDescriptor tenant = new TenantDescriptor(
                "fees-p2", "Alder Ridge Schools", Set.of("fees-p2.test"),
                SharedSqlServer.jdbcUrl(dbName), null,
                SharedSqlServer.username(), SharedSqlServer.password(),
                null, null, TenantDescriptor.STATUS_ACTIVE);
        new HydrogenMigrator().migrateAllDistricts(List.of(tenant), 1);

        ds = new HikariDataSource();
        ds.setJdbcUrl(SharedSqlServer.jdbcUrl(dbName));
        ds.setUsername(SharedSqlServer.username());
        ds.setPassword(SharedSqlServer.password());
        ds.setMaximumPoolSize(6);
        jdbc = JdbcClient.create(ds);

        StudentScopeService scope = new StudentScopeService();
        AppLockService locks = new AppLockService();
        portalAccess = new PortalAccessService();
        access = new FeeAccessService(scope);
        DistrictEnvelopeCipher cipher = new DistrictEnvelopeCipher(KeyRing.of(KeyEncryptionKey.generate("kek-v1")));
        waiverCipher = new FeeWaiverCipherService(access, cipher);
        ledger = new FeeLedgerService(access, waiverCipher, locks, portalAccess);

        byte[] authKey = new byte[AuthSecrets.KEY_BYTES];
        for (int i = 0; i < authKey.length; i++) authKey[i] = (byte) (i + 7);
        AuthSecrets authSecrets = new AuthSecrets(authKey);
        gatewayConfig = new FeeGatewayConfigService(access, ledger, locks, authSecrets, List.of());
        checkoutService = new FeeOnlineCheckoutService(
                access, ledger, waiverCipher, gatewayConfig, locks, portalAccess);

        long districtId = insert("INSERT INTO dbo.districts (slug, name) VALUES (N'fees-p2', N'Alder Ridge Schools')", "districts");
        schoolA = insert("INSERT INTO dbo.schools (district_id, name, state_school_code) VALUES ("
                + districtId + ", N'Alder Ridge High', N'04123')", "schools");
        yearCurrent = insert("INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) "
                + "VALUES (N'2026-27', '2026-08-25', '2027-06-12', 1)", "school_years");

        districtAdmin = userWithRole("dadmin@p2.test", "district_admin", null);
        schoolAdmin = userWithRole("sadmin@p2.test", "school_admin", schoolA);
        bookkeeper = userWithRole("book@p2.test", "bookkeeper", schoolA);

        // Multi-child family: 2 minors + 1 unwaived 18+ adult child
        minorChild1 = insertStudent("FP2-101", "Maya", "Patel", "11", "2010-03-10");
        minorChild2 = insertStudent("FP2-102", "Leo", "Patel", "09", "2012-05-12");
        adultChild = insertStudent("FP2-103", "Alex", "Patel", "12", "2006-01-15");

        familyGuardianUser = insert("INSERT INTO dbo.users (email, display_name, status) "
                + "VALUES (N'priya.patel@p2.test', N'Priya Patel', N'active')", "users");
        adultStudentUser = insert("INSERT INTO dbo.users (email, display_name, status) "
                + "VALUES (N'alex.patel@p2.test', N'Alex Patel', N'active')", "users");
        familyGuardianId = insert("INSERT INTO dbo.guardians (user_id, first_name, last_name, email, phone_mobile, preferred_language) "
                + "VALUES (" + familyGuardianUser + ", N'Priya', N'Patel', N'priya.patel@p2.test', N'+13135550101', N'en')", "guardians");

        for (long sid : List.of(minorChild1, minorChild2, adultChild)) {
            jdbc.sql("INSERT INTO dbo.student_guardians (student_id, guardian_id, relationship, educational_rights, lives_with, flags_json) "
                            + "VALUES (?, ?, N'parent', 1, 1, N'[\"portal_access\"]')")
                    .params(sid, familyGuardianId).update();
        }
        jdbc.sql("UPDATE dbo.students SET custom_fields_json = ? WHERE id = ?")
                .params("{\"portalUserId\":" + adultStudentUser + "}", adultChild).update();

        // Multilingual students for reminder compliance tests (es + SMS STOP, ar + no_contact, bn)
        spanishStudent = insertStudent("FP2-201", "Sofia", "Martinez", "10", "2011-04-04");
        long esGuardian = insert("INSERT INTO dbo.guardians (first_name, last_name, email, phone_mobile, preferred_language) "
                + "VALUES (N'Carlos', N'Martinez', N'carlos.m@p2.test', N'+13135550201', N'es')", "guardians");
        jdbc.sql("INSERT INTO dbo.student_guardians (student_id, guardian_id, relationship, educational_rights, lives_with, flags_json) "
                        + "VALUES (?, ?, N'parent', 1, 1, N'[]')")
                .params(spanishStudent, esGuardian).update();
        jdbc.sql("INSERT INTO dbo.sms_opt_outs (phone_e164, opted_out, source) VALUES (N'+13135550201', 1, N'inbound_stop')")
                .update();

        arabicStudent = insertStudent("FP2-202", "Layla", "Hassan", "11", "2010-09-14");
        long arGuardianOk = insert("INSERT INTO dbo.guardians (first_name, last_name, email, phone_mobile, preferred_language) "
                + "VALUES (N'Nadia', N'Hassan', N'nadia.h@p2.test', N'+13135550202', N'ar')", "guardians");
        long arGuardianNoContact = insert("INSERT INTO dbo.guardians (first_name, last_name, email, phone_mobile, preferred_language) "
                + "VALUES (N'Tariq', N'Hassan', N'tariq.h@p2.test', N'+13135550203', N'ar')", "guardians");
        jdbc.sql("INSERT INTO dbo.student_guardians (student_id, guardian_id, relationship, educational_rights, lives_with, flags_json) "
                        + "VALUES (?, ?, N'parent', 1, 1, N'[]'), (?, ?, N'parent', 1, 0, N'[\"no_contact\"]')")
                .params(arabicStudent, arGuardianOk, arabicStudent, arGuardianNoContact).update();

        bengaliStudent = insertStudent("FP2-203", "Rohan", "Das", "09", "2012-11-01");
        long bnGuardian = insert("INSERT INTO dbo.guardians (first_name, last_name, email, phone_mobile, preferred_language) "
                + "VALUES (N'Ananya', N'Das', N'ananya.d@p2.test', N'+13135550204', N'bn')", "guardians");
        jdbc.sql("INSERT INTO dbo.student_guardians (student_id, guardian_id, relationship, educational_rights, lives_with, flags_json) "
                        + "VALUES (?, ?, N'parent', 1, 1, N'[]')")
                .params(bengaliStudent, bnGuardian).update();

        // Catalog items in Fund 11 and Fund 29
        fund11CatalogId = ledger.createCatalogItem(ds, bookkeeper, new SaveCatalogItemRequest(
                schoolA, "P2-ATH", "Varsity Track Fee", "athletics", new BigDecimal("75.00"),
                null, null, true, new BigDecimal("100.00"), new BigDecimal("50.00"),
                "11", "0293", "0181", "000", "0000", null, "Voluntary athletics fee"));
        fund29CatalogId = ledger.createCatalogItem(ds, bookkeeper, new SaveCatalogItemRequest(
                schoolA, "P2-CLUB", "Robotics Club Activity", "activity_club", new BigDecimal("45.00"),
                null, null, true, new BigDecimal("100.00"), new BigDecimal("50.00"),
                "29", "0296", "0179", "000", "0000", null, "GASB 84 Fund 29 activity"));
    }

    @AfterAll
    static void tearDown() {
        if (ds != null) ds.close();
        SharedSqlServer.dropDatabaseQuietly(dbName);
    }

    @Test
    void gatewayConfigEncryptionFund25RejectionAndSettlementCsvIdempotency() {
        // Bookkeeper cannot manage gateways
        assertThatThrownBy(() -> gatewayConfig.listGateways(ds, bookkeeper))
                .isInstanceOf(SecurityException.class);

        // Fund 25 commingling strictly rejected
        assertThatThrownBy(() -> gatewayConfig.saveGateway(ds, "fees-p2", districtAdmin,
                new SaveGatewayProfileRequest(
                        null, "revtrak-hosted", "Invalid Meal Store", "fund_25", "sandbox",
                        Map.of("apiKey", "secret"), FeeModels.ZERO, 0, "district", new BigDecimal("1.00"), true)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Fund 25");

        // Create Fund 11 gateway with write-only encrypted AuthSecrets credentials
        GatewayProfileView gw11 = gatewayConfig.saveGateway(ds, "fees-p2", districtAdmin,
                new SaveGatewayProfileRequest(
                        null, "revtrak-hosted", "RevTrak Fund 11 Store", "fund_11", "sandbox",
                        Map.of("merchantId", "MERCH-11", "apiKey", "sk_live_secret_9911", "webhookSecret", "whsec_f11_secret"),
                        new BigDecimal("1.50"), 295, "guardian", new BigDecimal("1.00"), true));
        assertThat(gw11.hasCredentials()).isTrue();
        assertThat(gw11.fundScope()).isEqualTo("fund_11");
        assertThat(gw11.convenienceFeeSummary()).isEqualTo("$1.50 + 2.95%");

        // Ciphertext in DB never contains plaintext secret, and record_changes logs SHA-256 hash ONLY
        String rawCt = jdbc.sql("SELECT credentials_ciphertext FROM dbo.fee_payment_gateways WHERE id = ?")
                .param(gw11.id()).query(String.class).single();
        assertThat(rawCt).doesNotContain("sk_live_secret_9911").doesNotContain("whsec_f11_secret");
        List<String> auditCols = jdbc.sql("""
                        SELECT column_name FROM dbo.record_changes
                        WHERE table_name = N'fee_payment_gateways' AND record_id = ?
                        """).param(gw11.id()).query(String.class).list();
        assertThat(auditCols).contains("credentials_ciphertext_sha256");

        // Connection test works in built-in simulator mode
        var check = gatewayConfig.testGatewayConnection(ds, "fees-p2", districtAdmin, gw11.id());
        assertThat(check.ok()).isTrue();

        // Settlement reconciliation CSV dry-run & idempotent commit (respecting Fund 11 scope!)
        BigDecimal spanishBefore = ledger.loadStudentAccountSummary(ds, bookkeeper, spanishStudent).currentBalance();
        AssessChargeResult obF11 = ledger.assessCharge(ds, bookkeeper, new AssessChargeRequest(
                spanishStudent, fund11CatalogId, new BigDecimal("50.00"), null,
                LocalDate.now().minusDays(20), null, null, null, null, "stl-f11", false));
        AssessChargeResult obF29 = ledger.assessCharge(ds, bookkeeper, new AssessChargeRequest(
                spanishStudent, fund29CatalogId, new BigDecimal("45.00"), null,
                LocalDate.now().minusDays(20), null, null, null, null, "stl-f29", false));

        String csv = """
                external_payment_ref,intent_uuid,sis_id,obligation_id,gross_amount,gateway_fee,settled_date
                STL-REF-001,,FP2-201,%d,50.00,1.75,2026-10-15
                STL-REF-WRONG-FUND,,FP2-201,%d,45.00,1.25,2026-10-15
                """.formatted(obF11.obligationId(), obF29.obligationId());

        SettlementImportPreview preview = gatewayConfig.previewSettlementCsv(ds, districtAdmin, gw11.id(), csv);
        assertThat(preview.matchedCount()).isEqualTo(1);
        assertThat(preview.unmatchedCount()).isEqualTo(1); // Fund 29 obligation rejected on Fund 11 gateway!
        assertThat(preview.totalGrossAmount()).isEqualByComparingTo("50.00");
        assertThat(preview.totalGatewayFeeAmount()).isEqualByComparingTo("1.75");
        assertThat(preview.totalNetDepositAmount()).isEqualByComparingTo("48.25");

        // Dry-run mutated zero balances
        assertThat(ledger.loadStudentAccountSummary(ds, bookkeeper, spanishStudent).currentBalance())
                .isEqualByComparingTo(spanishBefore.add(new BigDecimal("95.00")));

        // Commit posts payment + balanced GL lines (including gateway fee debit)
        SettlementImportResult commit1 = gatewayConfig.commitSettlementCsv(ds, districtAdmin, gw11.id(), csv);
        assertThat(commit1.settledCount()).isEqualTo(1);
        assertThat(commit1.totalSettledAmount()).isEqualByComparingTo("50.00");
        assertThat(commit1.createdReceiptIds()).hasSize(1);
        assertThat(ledger.verifyAccountReconciliation(ds, spanishStudent)).isTrue();

        // Balanced MPSAM GL lines for the settled transaction
        BigDecimal glDr = jdbc.sql("""
                        SELECT SUM(debit_amount) FROM dbo.fee_gl_journal_lines gl
                        JOIN dbo.fee_ledger_transactions t ON t.id = gl.ledger_txn_id
                        WHERE t.receipt_id = ?
                        """).param(commit1.createdReceiptIds().getFirst()).query(BigDecimal.class).single();
        BigDecimal glCr = jdbc.sql("""
                        SELECT SUM(credit_amount) FROM dbo.fee_gl_journal_lines gl
                        JOIN dbo.fee_ledger_transactions t ON t.id = gl.ledger_txn_id
                        WHERE t.receipt_id = ?
                        """).param(commit1.createdReceiptIds().getFirst()).query(BigDecimal.class).single();
        assertThat(glDr).isEqualByComparingTo("50.00");
        assertThat(glCr).isEqualByComparingTo("50.00");

        // Second commit of identical CSV is 100% idempotent
        SettlementImportResult commit2 = gatewayConfig.commitSettlementCsv(ds, districtAdmin, gw11.id(), csv);
        assertThat(commit2.settledCount()).isZero();
        assertThat(commit2.skippedAlreadySettledCount()).isEqualTo(1);
    }

    @Test
    void multiChildPortalCheckoutConvenienceFeeIdempotentWebhookDisputeAndConfidentialPortalWaiver() {
        // Activate a district-wide Stripe Checkout gateway with guardian convenience fee ($1.50 + 2.95%)
        GatewayProfileView gwAll = gatewayConfig.saveGateway(ds, "fees-p2", districtAdmin,
                new SaveGatewayProfileRequest(
                        null, "stripe-checkout", "District Stripe Checkout", "all", "sandbox",
                        Map.of("apiKey", "sk_test_12345", "webhookSecret", "whsec_portal_test_secret"),
                        new BigDecimal("1.50"), 295, "guardian", new BigDecimal("1.00"), true));

        AssessChargeResult obMinor1 = ledger.assessCharge(ds, bookkeeper, new AssessChargeRequest(
                minorChild1, fund11CatalogId, new BigDecimal("75.00"), null,
                LocalDate.now().plusDays(14), null, null, null, null, "p2-m1", false));
        AssessChargeResult obMinor2 = ledger.assessCharge(ds, bookkeeper, new AssessChargeRequest(
                minorChild2, fund29CatalogId, new BigDecimal("45.00"), null,
                LocalDate.now().plusDays(14), null, null, null, null, "p2-m2", false));
        BigDecimal adultBefore = ledger.loadStudentAccountSummary(ds, bookkeeper, adultChild).currentBalance();
        AssessChargeResult obAdult = ledger.assessCharge(ds, bookkeeper, new AssessChargeRequest(
                adultChild, fund11CatalogId, new BigDecimal("75.00"), null,
                LocalDate.now().plusDays(14), null, null, null, null, "p2-adult", false));

        // 1. Guardian Portal workspace includes BOTH minor siblings and EXCLUDES unwaived 18+ child
        PortalFeesWorkspace guardianWs = checkoutService.loadPortalWorkspace(ds, familyGuardianUser);
        assertThat(guardianWs.moduleEnabled()).isTrue();
        assertThat(guardianWs.hasPortalAccess()).isTrue();
        assertThat(guardianWs.excludedAge18Count()).isEqualTo(1);
        assertThat(guardianWs.children()).extracting(PortalChildBalance::studentId)
                .containsExactlyInAnyOrder(minorChild1, minorChild2)
                .doesNotContain(adultChild);
        assertThat(guardianWs.totalBalanceDue()).isEqualByComparingTo("120.00");

        // Adult student CAN view their own account in Student Portal
        PortalFeesWorkspace studentWs = checkoutService.loadPortalWorkspace(ds, adultStudentUser);
        assertThat(studentWs.children()).extracting(PortalChildBalance::studentId).containsExactly(adultChild);
        assertThat(studentWs.totalBalanceDue()).isEqualByComparingTo(adultBefore.add(new BigDecimal("75.00")));

        // Guardian tampering to include unwaived 18+ child obligation is rejected!
        assertThatThrownBy(() -> checkoutService.createCheckoutSession(
                ds, "fees-p2", familyGuardianUser,
                new OnlineCheckoutRequest(gwAll.id(),
                        List.of(new ObligationPaymentLine(obAdult.obligationId(), new BigDecimal("75.00"))),
                        "https://fees-p2.test")))
                .isInstanceOf(SecurityException.class);

        // 2. Create multi-child checkout session ($75.00 + $45.00 = $120.00; conv fee = $1.50 + 2.95% = $5.04 -> $125.04)
        OnlineCheckoutSessionResult session = checkoutService.createCheckoutSession(
                ds, "fees-p2", familyGuardianUser,
                new OnlineCheckoutRequest(gwAll.id(),
                        List.of(
                                new ObligationPaymentLine(obMinor1.obligationId(), new BigDecimal("75.00")),
                                new ObligationPaymentLine(obMinor2.obligationId(), new BigDecimal("45.00"))),
                        "https://fees-p2.test"));
        assertThat(session.subtotalAmount()).isEqualByComparingTo("120.00");
        assertThat(session.convenienceFeeAmount()).isEqualByComparingTo("5.04");
        assertThat(session.totalChargedAmount()).isEqualByComparingTo("125.04");
        assertThat(session.redirectUrl()).isEqualTo("/portal/fees/checkout/simulator/" + session.intentUuid());

        // 3. Invalid HMAC signature rejected fail-closed
        byte[] webhookBody = JSON.writeValueAsString(Map.of(
                "eventId", "evt_stripe_001",
                "eventType", PaymentGatewayProvider.EVENT_CHECKOUT_COMPLETED,
                "intentUuid", session.intentUuid(),
                "providerPaymentRef", "ch_001",
                "amountCents", 12000,
                "occurredAt", Instant.now().toString())).getBytes(StandardCharsets.UTF_8);

        assertThatThrownBy(() -> checkoutService.handleWebhook(
                ds, "fees-p2", "stripe-checkout",
                Map.of(FeeOnlineCheckoutService.SIGNATURE_HEADER, "t=1700000000,v1=deadbeef"),
                webhookBody))
                .isInstanceOf(SecurityException.class);

        // 4. Valid HMAC webhook settles BOTH siblings atomically and creates 1 consolidated receipt!
        String validSig = FeeOnlineCheckoutService.signWebhookPayload(
                "whsec_portal_test_secret", Instant.now().getEpochSecond(), webhookBody);
        WebhookSettlementResult settle1 = checkoutService.handleWebhook(
                ds, "fees-p2", "stripe-checkout",
                Map.of(FeeOnlineCheckoutService.SIGNATURE_HEADER, validSig),
                webhookBody);
        assertThat(settle1.accepted()).isTrue();
        assertThat(settle1.duplicateIgnored()).isFalse();
        assertThat(settle1.receiptNumber()).startsWith("RCPT-");
        assertThat(settle1.settledAmount()).isEqualByComparingTo("120.00");
        assertThat(ledger.verifyAccountReconciliation(ds, minorChild1)).isTrue();
        assertThat(ledger.verifyAccountReconciliation(ds, minorChild2)).isTrue();
        assertThat(ledger.loadStudentAccountSummary(ds, bookkeeper, minorChild1).currentBalance())
                .isEqualByComparingTo("0.00");
        assertThat(ledger.loadStudentAccountSummary(ds, bookkeeper, minorChild2).currentBalance())
                .isEqualByComparingTo("0.00");

        int ledgerCountBeforeReplay = jdbc.sql("SELECT COUNT(*) FROM dbo.fee_ledger_transactions WHERE payment_intent_id = ?")
                .param(session.intentId()).query(Integer.class).single();
        assertThat(ledgerCountBeforeReplay).isEqualTo(2);

        // 5. Duplicate webhook replay is 100% idempotent — posts ledger ONCE!
        WebhookSettlementResult settleReplay = checkoutService.handleWebhook(
                ds, "fees-p2", "stripe-checkout",
                Map.of(FeeOnlineCheckoutService.SIGNATURE_HEADER, validSig),
                webhookBody);
        assertThat(settleReplay.accepted()).isTrue();
        assertThat(settleReplay.duplicateIgnored()).isTrue();
        int ledgerCountAfterReplay = jdbc.sql("SELECT COUNT(*) FROM dbo.fee_ledger_transactions WHERE payment_intent_id = ?")
                .param(session.intentId()).query(Integer.class).single();
        assertThat(ledgerCountAfterReplay).isEqualTo(ledgerCountBeforeReplay);

        // 6. Dispute / chargeback webhook posts offsetting reversal and restores balances
        byte[] disputeBody = JSON.writeValueAsString(Map.of(
                "eventId", "evt_dispute_001",
                "eventType", PaymentGatewayProvider.EVENT_DISPUTE_CREATED,
                "intentUuid", session.intentUuid(),
                "providerPaymentRef", "dp_001",
                "amountCents", 12000,
                "occurredAt", Instant.now().toString())).getBytes(StandardCharsets.UTF_8);
        String disputeSig = FeeOnlineCheckoutService.signWebhookPayload(
                "whsec_portal_test_secret", Instant.now().getEpochSecond(), disputeBody);
        WebhookSettlementResult disputeRes = checkoutService.handleWebhook(
                ds, "fees-p2", "stripe-checkout",
                Map.of(FeeOnlineCheckoutService.SIGNATURE_HEADER, disputeSig),
                disputeBody);
        assertThat(disputeRes.accepted()).isTrue();
        assertThat(ledger.loadStudentAccountSummary(ds, bookkeeper, minorChild1).currentBalance())
                .isEqualByComparingTo("75.00");
        assertThat(ledger.loadStudentAccountSummary(ds, bookkeeper, minorChild2).currentBalance())
                .isEqualByComparingTo("45.00");

        // 7. Portal Tier-3 confidential waiver request encrypted via FeeWaiverCipherService
        String secretHardship = "Temporary household income interruption — confidential family documentation #4481.";
        long portalReqId = waiverCipher.submitPortalWaiverRequest(
                ds, "fees-p2", portalAccess, familyGuardianUser, minorChild1,
                List.of(obMinor1.obligationId()), secretHardship);
        String storedCt = jdbc.sql("SELECT evidence_ciphertext FROM dbo.fee_waiver_requests WHERE id = ?")
                .param(portalReqId).query(String.class).single();
        assertThat(storedCt).doesNotContain("4481").doesNotContain("interruption");

        // Authorized reviewer decrypts it; guardian cannot submit for unwaived 18+ child
        ConfidentialWaiverRequest decrypted = waiverCipher.loadDecryptedRequest(ds, "fees-p2", schoolAdmin, portalReqId);
        assertThat(decrypted.submissionChannel()).isEqualTo("parent_portal");
        assertThat(decrypted.decryptedEvidence()).isEqualTo(secretHardship);
        assertThatThrownBy(() -> waiverCipher.submitPortalWaiverRequest(
                ds, "fees-p2", portalAccess, familyGuardianUser, adultChild, List.of(), "Blocked request"))
                .isInstanceOf(SecurityException.class);
    }

    @Test
    void multilingualBalanceRemindersEnforceFerpaAge18NoContactSmsOptOutAndQuietHours() {
        // Ensure open balances on Arabic, Bengali, Spanish, and 18+ Adult students
        ledger.assessCharge(ds, bookkeeper, new AssessChargeRequest(
                arabicStudent, fund11CatalogId, new BigDecimal("60.00"), null,
                LocalDate.now().minusDays(25), null, null, null, null, "rem-ar", false));
        ledger.assessCharge(ds, bookkeeper, new AssessChargeRequest(
                bengaliStudent, fund11CatalogId, new BigDecimal("40.00"), null,
                LocalDate.now().minusDays(25), null, null, null, null, "rem-bn", false));
        ledger.assessCharge(ds, bookkeeper, new AssessChargeRequest(
                adultChild, fund11CatalogId, new BigDecimal("35.00"), null,
                LocalDate.now().minusDays(25), null, null, null, null, "rem-adult", false));
        ledger.assessCharge(ds, bookkeeper, new AssessChargeRequest(
                spanishStudent, fund11CatalogId, new BigDecimal("30.00"), null,
                LocalDate.now().minusDays(25), null, null, null, null, "rem-es", false));

        // Daytime Detroit clock (14:00)
        Clock daytimeClock = Clock.fixed(
                ZonedDateTime.of(2026, 10, 15, 14, 0, 0, 0, PortalAccessService.DISTRICT_ZONE).toInstant(),
                PortalAccessService.DISTRICT_ZONE);
        OutreachSettings daySettings = new OutreachSettings(
                daytimeClock, PortalAccessService.DISTRICT_ZONE, LocalTime.of(21, 0), LocalTime.of(7, 0));
        FeeNoticeService noticeService = new FeeNoticeService(access, daySettings);

        ReminderBatchResult batch = noticeService.queueReminders(
                ds, bookkeeper, "Alder Ridge High",
                new ReminderFilter(schoolA, new BigDecimal("1.00"), 0, "both", true));

        assertThat(batch.broadcastId()).isGreaterThan(0);
        assertThat(batch.queuedCount()).isGreaterThanOrEqualTo(5);
        assertThat(batch.suppressedFerpaAge18Count()).isGreaterThanOrEqualTo(1);
        assertThat(batch.suppressedOptOutCount()).isGreaterThanOrEqualTo(2); // Spanish SMS STOP + Arabic no_contact

        // Verify persisted rows in dbo.outreach_deliveries across all 4 languages & suppression codes
        record DelRow(long studentId, String channel, String status, String errCode, String lang, String body) {}
        List<DelRow> rows = jdbc.sql("""
                        SELECT student_id, channel, status, error_code, language_code, rendered_body_text
                        FROM dbo.outreach_deliveries
                        WHERE broadcast_id = ?
                        """)
                .param(batch.broadcastId())
                .query((rs, n) -> new DelRow(
                        rs.getLong("student_id"), rs.getString("channel"), rs.getString("status"),
                        rs.getString("error_code"), rs.getString("language_code"), rs.getString("rendered_body_text")))
                .list();

        // 1. FERPA Age-18: guardian of adultChild suppressed with suppressed_ferpa_age_18; adult student email queued!
        assertThat(rows).anyMatch(r -> r.studentId() == adultChild
                && FeeNoticeService.STATUS_SUPPRESSED_FERPA_AGE_18.equals(r.status()));
        assertThat(rows).anyMatch(r -> r.studentId() == adultChild
                && "email".equals(r.channel()) && "queued".equals(r.status()));

        // 2. Spanish guardian: SMS suppressed (carrier STOP), Email queued in Spanish ('es')
        assertThat(rows).anyMatch(r -> r.studentId() == spanishStudent
                && "sms".equals(r.channel()) && "suppressed_opt_out".equals(r.status()) && "es".equals(r.lang()));
        assertThat(rows).anyMatch(r -> r.studentId() == spanishStudent
                && "email".equals(r.channel()) && "queued".equals(r.status()) && "es".equals(r.lang()));

        // 3. Arabic household: normal guardian queued in Arabic ('ar'), no_contact guardian suppressed!
        assertThat(rows).anyMatch(r -> r.studentId() == arabicStudent
                && "queued".equals(r.status()) && "ar".equals(r.lang()) && r.body().contains("/portal/fees"));
        assertThat(rows).anyMatch(r -> r.studentId() == arabicStudent
                && "suppressed_opt_out".equals(r.status()) && "custody_restricted".equals(r.errCode()));

        // 4. Bengali guardian queued in Bengali ('bn')
        assertThat(rows).anyMatch(r -> r.studentId() == bengaliStudent
                && "queued".equals(r.status()) && "bn".equals(r.lang()) && r.body().contains("/portal/fees"));

        // 5. Anti-stigma guarantee: ZERO FRPL / waiver words in any rendered reminder body!
        assertThat(rows).allSatisfy(r -> {
            String lower = r.body().toLowerCase(Locale.ROOT);
            assertThat(lower)
                    .doesNotContain("free lunch")
                    .doesNotContain("reduced lunch")
                    .doesNotContain("frpl")
                    .doesNotContain("waiver")
                    .doesNotContain("hardship")
                    .doesNotContain("mckinney-vento");
        });

        // 6. Quiet hours (22:30 Detroit time) flags quietHoursActive and defers SMS
        Clock quietClock = Clock.fixed(
                ZonedDateTime.of(2026, 10, 15, 22, 30, 0, 0, PortalAccessService.DISTRICT_ZONE).toInstant(),
                PortalAccessService.DISTRICT_ZONE);
        FeeNoticeService quietNotice = new FeeNoticeService(access, new OutreachSettings(
                quietClock, PortalAccessService.DISTRICT_ZONE, LocalTime.of(21, 0), LocalTime.of(7, 0)));
        BalanceReminderPreview quietPreview = quietNotice.previewReminders(
                ds, bookkeeper, "Alder Ridge High",
                new ReminderFilter(schoolA, new BigDecimal("1.00"), 0, "sms", false));
        assertThat(quietPreview.quietHoursActive()).isTrue();
        assertThat(quietPreview.recipients()).anyMatch(r -> "suppressed_quiet_hours".equals(r.status()));
    }

    // ---- Helpers ---------------------------------------------------------------------------------------

    private static long insertStudent(String sisId, String first, String last, String grade, String dob) {
        long sid = insert("INSERT INTO dbo.students (school_id, sis_id, uic, state_student_id, first_name, last_name, birth_date, grade_level, status) VALUES ("
                + schoolA + ", N'" + sisId + "', N'99700" + sisId.substring(4) + "', N'99700" + sisId.substring(4)
                + "', N'" + first + "', N'" + last + "', '" + dob + "', N'" + grade + "', N'active')", "students");
        jdbc.sql("INSERT INTO dbo.enrollments (student_id, school_id, school_year_id, grade_level, start_date, is_primary) VALUES (?, ?, ?, ?, '2026-08-25', 1)")
                .params(sid, schoolA, yearCurrent, grade).update();
        return sid;
    }

    private static long userWithRole(String email, String roleKey, Long schoolId) {
        long uid = insert("INSERT INTO dbo.users (email, display_name, status) VALUES (N'"
                + email + "', N'" + email + "', N'active')", "users");
        jdbc.sql("INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id, active) "
                        + "SELECT ?, r.id, ?, 1 FROM dbo.roles r WHERE r.role_key = ?")
                .params(uid, new SqlParameterValue(Types.BIGINT, schoolId), roleKey).update();
        return uid;
    }

    private static long insert(String sql, String table) {
        jdbc.sql(sql).update();
        return jdbc.sql("SELECT MAX(id) FROM dbo." + table).query(Long.class).single();
    }
}
