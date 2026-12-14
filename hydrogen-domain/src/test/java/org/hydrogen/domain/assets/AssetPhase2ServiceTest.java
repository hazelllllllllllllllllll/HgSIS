package org.hydrogen.domain.assets;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.zaxxer.hikari.HikariDataSource;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.Set;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.lock.AppLockService;
import org.hydrogen.db.migration.HydrogenMigrator;
import org.hydrogen.db.test.SharedSqlServer;
import org.hydrogen.domain.api.WebhookService;
import org.hydrogen.domain.assets.AssetModels.CheckoutRequest;
import org.hydrogen.domain.assets.AssetModels.CreateAssetRequest;
import org.hydrogen.domain.assets.AssetModels.CreateModelRequest;
import org.hydrogen.domain.assets.AssetPhase2Models.*;
import org.hydrogen.domain.auth.AuthSecrets;
import org.hydrogen.domain.dataworkspace.DataWorkspaceCsvExporter;
import org.hydrogen.domain.fees.FeeAccessService;
import org.hydrogen.domain.fees.FeeLedgerService;
import org.hydrogen.domain.fees.FeeWaiverCipherService;
import org.hydrogen.domain.portals.PortalAccessService;
import org.hydrogen.domain.roles.StudentScopeService;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Live SQL Server integration proof for Track AST-P2 (1:1 Devices, Chromebooks &amp; Asset Tracking Phase 2):
 * <ul>
 *   <li>1-Click Loaner-Swap &amp; Swap-Back atomic transactions + append-only custody events;</li>
 *   <li>Repair Ticket &amp; Vendor RMA transitions ({@code open} -> {@code diagnosed} -> {@code sent_to_vendor} ->
 *       {@code repaired_ready} -> {@code closed} &amp; {@code unrepairable_retired});</li>
 *   <li>Damage Assessment proving LIVE {@link FeesAssetFeeBridge} posts real {@code dbo.fee_student_obligations}
 *       &amp; {@code dbo.fee_ledger_transactions} when {@code fees = 1}, voids on waiver, AND falls back cleanly
 *       to {@code fees_module_inactive} + offline settlement when {@code fees = 0};</li>
 *   <li>MDM Sync Console dry-run preview (zero asset mutation), idempotent commit, {@code manual_lock} protection,
 *       lost/stolen active discrepancy detection, {@link AuthSecrets} write-only encryption + SHA-256-only audit
 *       + AAD tamper rejection, and formula-safe GAM CSV export;</li>
 *   <li>Lost/Stolen outbound webhook via {@link WebhookService} with strictly device-only FERPA-minimized payload
 *       (zero student name, DOB, or email) and {@code it_technician} {@code reach = 'none'} isolation.</li>
 * </ul>
 */
class AssetPhase2ServiceTest {

    private static final ZoneId DETROIT = ZoneId.of("America/Detroit");

    private static String dbName;
    private static TenantDescriptor tenant;
    private static HikariDataSource ds;
    private static JdbcClient jdbc;

    private static StudentScopeService studentScope;
    private static AssetAccessService access;
    private static AssetInventoryService inventory;
    private static AssetKioskService kiosk;
    private static AssetRepairService repairs;
    private static AssetMdmSyncService mdmSync;
    private static WebhookService webhookService;
    private static FeesAssetFeeBridge liveFeeBridge;

    private static long schoolA;
    private static long schoolB;
    private static long yearCurrent;

    private static long districtAdmin;
    private static long techSchoolA;
    private static long mediaSchoolA;
    private static long teacherA;

    private static long studentA;
    private static long modelChromebook;

    @BeforeAll
    static void setUp() {
        dbName = SharedSqlServer.createDatabase("assets_p2");
        tenant = new TenantDescriptor(
                "ast-p2", "Oakridge Phase 2 District", Set.of("ast-p2.test"),
                SharedSqlServer.jdbcUrl(dbName), null,
                SharedSqlServer.username(), SharedSqlServer.password(),
                null, null, TenantDescriptor.STATUS_ACTIVE);
        new HydrogenMigrator().migrateAllDistricts(List.of(tenant), 1);

        ds = new HikariDataSource();
        ds.setJdbcUrl(SharedSqlServer.jdbcUrl(dbName));
        ds.setUsername(SharedSqlServer.username());
        ds.setPassword(SharedSqlServer.password());
        ds.setMaximumPoolSize(4);
        jdbc = JdbcClient.create(ds);

        studentScope = new StudentScopeService();
        PortalAccessService portalAccess = new PortalAccessService();
        AppLockService locks = new AppLockService();
        Clock clock = Clock.system(DETROIT);

        byte[] testMasterKey = new byte[AuthSecrets.KEY_BYTES];
        for (int i = 0; i < testMasterKey.length; i++) {
            testMasterKey[i] = (byte) (i + 17);
        }
        AuthSecrets authSecrets = new AuthSecrets(testMasterKey);

        webhookService = WebhookService.withCustomDns(authSecrets, clock, host -> {
            try {
                return new InetAddress[] {InetAddress.getByName("93.184.216.34")};
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        });

        FeeAccessService feeAccess = new FeeAccessService(studentScope);
        FeeWaiverCipherService feeWaiverCipher = FeeWaiverCipherService.forEphemeralTest(feeAccess);
        FeeLedgerService feeLedger = new FeeLedgerService(feeAccess, feeWaiverCipher, locks, portalAccess);
        liveFeeBridge = new FeesAssetFeeBridge(feeLedger, feeAccess, locks);

        access = new AssetAccessService(studentScope);
        inventory = new AssetInventoryService(access, locks, portalAccess, webhookService, clock, DETROIT);
        kiosk = new AssetKioskService(access, locks, liveFeeBridge, clock, DETROIT);
        repairs = new AssetRepairService(access, locks, liveFeeBridge, webhookService, clock, DETROIT);
        mdmSync = new AssetMdmSyncService(
                access, locks, authSecrets, new DataWorkspaceCsvExporter(), List.of(), clock, DETROIT);

        long district = insert("INSERT INTO dbo.districts (slug, name) VALUES (N'ast-p2', N'Oakridge Phase 2 District')", "districts");
        schoolA = insert("INSERT INTO dbo.schools (district_id, name, state_school_code) VALUES ("
                + district + ", N'Oakridge High', N'04221')", "schools");
        schoolB = insert("INSERT INTO dbo.schools (district_id, name, state_school_code) VALUES ("
                + district + ", N'Cedar Middle', N'04222')", "schools");
        yearCurrent = insert("INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) "
                + "VALUES (N'2026-27', '2026-08-25', '2027-06-12', 1)", "school_years");

        districtAdmin = userWithRole("dadmin@p2.test", "district_admin", null);
        techSchoolA = userWithRole("tech-a@p2.test", "it_technician", schoolA);
        mediaSchoolA = userWithRole("media-a@p2.test", "media_specialist", schoolA);
        teacherA = userWithRole("teacher-a@p2.test", "teacher", schoolA);

        studentA = studentAt(schoolA, yearCurrent, "P2-1001", "9960900001", "Maya", "Chen", "10", LocalDate.of(2011, 5, 10));

        modelChromebook = inventory.createModel(ds, districtAdmin, new CreateModelRequest(
                "chromebook", "HP", "Chromebook 11 G9", "G9-P2", null, null, true, 28500, 3500, 12));
    }

    @AfterAll
    static void tearDown() {
        if (ds != null) {
            ds.close();
        }
        SharedSqlServer.dropDatabaseQuietly(dbName);
    }

    @Test
    void loanerSwapAndSwapBackAreAtomicWithCustodyEventsAndVendorRmaLifecycle() {
        long primaryId = inventory.createAsset(ds, techSchoolA, new CreateAssetRequest(
                "CB-SWAP-1", "SN-SWAP-1", modelChromebook, schoolA, "General Fund", null,
                LocalDate.of(2026, 8, 1), LocalDate.of(2027, 8, 1), 28500, false, "good", "Cart 1", null));
        long loanerId = inventory.createAsset(ds, techSchoolA, new CreateAssetRequest(
                "LNR-SWAP-1", "SN-LNR-SWAP-1", modelChromebook, schoolA, "General Fund", null,
                LocalDate.of(2026, 8, 1), LocalDate.of(2027, 8, 1), 28500, true, "good", "Tech Desk", null));
        inventory.createAsset(ds, techSchoolA, new CreateAssetRequest(
                "CB-NON-LOANER", "SN-NON-LOANER", modelChromebook, schoolA, "General Fund", null,
                null, null, 28500, false, "good", "Cart 1", null));

        assertThat(kiosk.checkout(ds, techSchoolA, new CheckoutRequest(
                studentA, "CB-SWAP-1", "primary_1to1", true, false, null, null, false, null)).ok()).isTrue();

        // Rejects non-loaner-pool device cleanly.
        LoanerSwapResult rejected = repairs.loanerSwap(ds, techSchoolA, new LoanerSwapRequest(
                "CB-SWAP-1", "CB-NON-LOANER", "cracked_screen", "moderate", null, null));
        assertThat(rejected.ok()).isFalse();
        assertThat(rejected.code()).isEqualTo("NOT_LOANER_POOL");

        // 1-transaction atomic Loaner-Swap.
        LoanerSwapResult swapped = repairs.loanerSwap(ds, techSchoolA, new LoanerSwapRequest(
                "CB-SWAP-1", "LNR-SWAP-1", "cracked_screen", "major", null, "Display shattered"));
        assertThat(swapped.ok()).isTrue();
        assertThat(swapped.repairTicketId()).isNotNull();
        assertThat(swapped.loanerAssetTag()).isEqualTo("LNR-SWAP-1");
        assertThat(jdbc.sql("SELECT lifecycle_state FROM dbo.assets WHERE id = ?").param(primaryId).query(String.class).single())
                .isEqualTo("in_repair");
        assertThat(jdbc.sql("SELECT lifecycle_state FROM dbo.assets WHERE id = ?").param(loanerId).query(String.class).single())
                .isEqualTo("loaner");

        int swappedOutEvents = jdbc.sql("""
                        SELECT COUNT(*) FROM dbo.asset_custody_events
                        WHERE repair_ticket_id = ? AND event_type = N'loaner_swapped_out'
                        """).param(swapped.repairTicketId()).query(Integer.class).single();
        assertThat(swappedOutEvents).isEqualTo(2);

        // Vendor RMA transitions (including friendly alias normalization: vendor_rma -> sent_to_vendor, ready_for_pickup -> repaired_ready).
        RepairTicketDetail rma = repairs.updateRepairTicket(ds, techSchoolA, swapped.repairTicketId(),
                new UpdateRepairRequest("vendor_rma", "cracked_screen", "major", techSchoolA,
                        "Great Lakes Depot", "RMA-2026-8812", LocalDate.of(2026, 12, 10), null,
                        "LCD panel cracked", null));
        assertThat(rma.status()).isEqualTo("sent_to_vendor");
        assertThat(rma.vendorName()).isEqualTo("Great Lakes Depot");
        assertThat(rma.rmaNumber()).isEqualTo("RMA-2026-8812");

        RepairTicketDetail ready = repairs.updateRepairTicket(ds, techSchoolA, swapped.repairTicketId(),
                new UpdateRepairRequest("ready_for_pickup", "cracked_screen", "major", techSchoolA,
                        "Great Lakes Depot", "RMA-2026-8812", LocalDate.of(2026, 12, 10), LocalDate.of(2026, 12, 14),
                        "LCD panel cracked", "New LCD panel verified"));
        assertThat(ready.status()).isEqualTo("repaired_ready");

        // Atomic Swap-Back by barcode pair (no numeric ticket ID required!).
        LoanerSwapBackResult swappedBack = repairs.swapBack(
                ds, techSchoolA, null, "CB-SWAP-1", "LNR-SWAP-1", "Student verified working display");
        assertThat(swappedBack.ok()).isTrue();
        assertThat(jdbc.sql("SELECT lifecycle_state FROM dbo.assets WHERE id = ?").param(primaryId).query(String.class).single())
                .isEqualTo("checked_out");
        assertThat(jdbc.sql("SELECT lifecycle_state FROM dbo.assets WHERE id = ?").param(loanerId).query(String.class).single())
                .isEqualTo("in_stock");
        assertThat(jdbc.sql("SELECT status FROM dbo.asset_repair_tickets WHERE id = ?")
                .param(swapped.repairTicketId()).query(String.class).single()).isEqualTo("closed");

        int swappedBackEvents = jdbc.sql("""
                        SELECT COUNT(*) FROM dbo.asset_custody_events
                        WHERE repair_ticket_id = ? AND event_type = N'loaner_swapped_back'
                        """).param(swapped.repairTicketId()).query(Integer.class).single();
        assertThat(swappedBackEvents).isEqualTo(2);
    }

    @Test
    void damageAssessmentPostsRealFeesObligationWhenActiveAndFallsBackCleanlyWhenInactive() {
        long assetId = inventory.createAsset(ds, techSchoolA, new CreateAssetRequest(
                "CB-FEE-1", "SN-FEE-1", modelChromebook, schoolA, "General Fund", null,
                null, null, 28500, false, "good", "Cart 2", null));
        assertThat(kiosk.checkout(ds, techSchoolA, new CheckoutRequest(
                studentA, "CB-FEE-1", "primary_1to1", true, false, null, null, false, null)).ok()).isTrue();

        long ticketId = repairs.openRepairTicket(ds, techSchoolA,
                new OpenRepairRequest("CB-FEE-1", null, "cracked_screen", "moderate", "Hinge and screen crack"));

        // 1. Live Fees bridge active (fees = 1): posts real dbo.fee_student_obligations & fee_ledger_transactions!
        jdbc.sql("UPDATE dbo.district_modules SET enabled = 1 WHERE module_key = N'fees'").update();
        assertThat(liveFeeBridge.isFeesModuleActive(ds)).isTrue();

        // Test both reach='none' it_technician AND district_admin live bridge posting!
        DamageAssessmentView techPosted = repairs.assessDamage(ds, techSchoolA, ticketId,
                new AssessDamageRequest("cracked_screen", "billable_repair", null, 6500, 0, "Panel replacement"));
        assertThat(techPosted.feeSyncStatus()).isEqualTo("posted_to_fees");
        assertThat(techPosted.externalFeeChargeId()).isNotNull();

        long obCount = jdbc.sql("SELECT COUNT(*) FROM dbo.fee_student_obligations WHERE id = ? AND assessed_amount = 65.00 AND status = N'open'")
                .param(techPosted.externalFeeChargeId()).query(Long.class).single();
        assertThat(obCount).isEqualTo(1L);

        long txnCount = jdbc.sql("SELECT COUNT(*) FROM dbo.fee_ledger_transactions WHERE obligation_id = ? AND txn_type = N'charge' AND signed_amount = 65.00")
                .param(techPosted.externalFeeChargeId()).query(Long.class).single();
        assertThat(txnCount).isEqualTo(1L);

        // Waiving the damage assessment voids the bridged Fees obligation!
        DamageAssessmentView waived = repairs.settleDamageAssessment(
                ds, techSchoolA, ticketId, techPosted.id(), "waive", "Waived by principal");
        assertThat(waived.feeSyncStatus()).isEqualTo("waived");
        assertThat(waived.billableAmountCents()).isZero();
        String obStatusAfterWaive = jdbc.sql("SELECT status FROM dbo.fee_student_obligations WHERE id = ?")
                .param(techPosted.externalFeeChargeId()).query(String.class).single();
        assertThat(obStatusAfterWaive).isEqualTo("reversed");

        // District admin direct delegation to FeeLedgerService.assessCharge.
        DamageAssessmentView adminPosted = repairs.assessDamage(ds, districtAdmin, ticketId,
                new AssessDamageRequest("missing_charger", "billable_repair", null, 3500, 0, "Replacement USB-C adapter"));
        assertThat(adminPosted.feeSyncStatus()).isEqualTo("posted_to_fees");
        assertThat(adminPosted.externalFeeChargeId()).isNotNull();

        // 2. Fees module disabled (fees = 0): falls back gracefully to fees_module_inactive & allows offline payment!
        jdbc.sql("UPDATE dbo.district_modules SET enabled = 0 WHERE module_key = N'fees'").update();
        try {
            assertThat(liveFeeBridge.isFeesModuleActive(ds)).isFalse();
            DamageAssessmentView fallback = repairs.assessDamage(ds, techSchoolA, ticketId,
                    new AssessDamageRequest("missing_keys", "billable_repair", null, 4500, 0, "Keyboard assembly"));
            assertThat(fallback.feeSyncStatus()).isEqualTo("fees_module_inactive");
            assertThat(fallback.externalFeeChargeId()).isNull();

            DamageAssessmentView offlinePaid = repairs.settleDamageAssessment(
                    ds, techSchoolA, ticketId, fallback.id(), "paid_offline", "Check #412 received at Tech Desk");
            assertThat(offlinePaid.feeSyncStatus()).isEqualTo("paid_offline");
        } finally {
            jdbc.sql("UPDATE dbo.district_modules SET enabled = 1 WHERE module_key = N'fees'").update();
        }
    }

    @Test
    void mdmSyncDryRunCommitAuthSecretsAuditAndFormulaSafeExport() {
        long updatableId = inventory.createAsset(ds, techSchoolA, new CreateAssetRequest(
                "CB-MDM-1", "SN-MDM-001", modelChromebook, schoolA, "General Fund", null,
                null, null, 28500, false, "good", "=CMD|'/C calc'!A0", null));
        long lockedId = inventory.createAsset(ds, techSchoolA, new CreateAssetRequest(
                "CB-MDM-LOCK", "SN-MDM-LOCK", modelChromebook, schoolA, "General Fund", null,
                null, null, 28500, false, "good", "Vault", null));
        long stolenId = inventory.createAsset(ds, techSchoolA, new CreateAssetRequest(
                "CB-MDM-STOLEN", "SN-MDM-STOLEN", modelChromebook, schoolA, "General Fund", null,
                null, null, 28500, false, "good", "Vault", null));
        jdbc.sql("UPDATE dbo.assets SET manual_lock = 1 WHERE id = ?").param(lockedId).update();
        jdbc.sql("UPDATE dbo.assets SET lifecycle_state = N'stolen' WHERE id = ?").param(stolenId).update();

        // 1. Configure Google Admin profile with write-only AuthSecrets credentials + enable auto-create.
        SyncProfileView google = mdmSync.listProfiles(ds, techSchoolA).stream()
                .filter(p -> "google_admin".equals(p.mdmPlatform()))
                .findFirst().orElseThrow();
        String secretJson = "{\"service_account\":\"mdm-sync@oakridge.edu\",\"private_key\":\"SUPER_SECRET_KEY_VALUE\"}";
        SyncProfileView updatedProfile = mdmSync.updateProfile(ds, "ast-p2", techSchoolA, google.id(),
                new SaveSyncProfileRequest(
                        "Google Admin Console (CSV)", "google_admin", null,
                        secretJson, false, null, "{\"escapeFormulas\":true}", "0 2 * * *",
                        true, true, true));
        assertThat(updatedProfile.hasCredentials()).isTrue();
        assertThat(updatedProfile.credentialsSha256()).hasSize(64);

        // Plaintext secret never stored in SQL Server and never logged in dbo.record_changes (SHA-256 only).
        String storedCiphertext = jdbc.sql("SELECT credentials_ciphertext FROM dbo.asset_sync_profiles WHERE id = ?")
                .param(google.id()).query(String.class).single();
        assertThat(storedCiphertext).startsWith("aes256gcm:v1:sha256=").doesNotContain("SUPER_SECRET_KEY_VALUE");
        List<String> auditedHashes = jdbc.sql("""
                        SELECT new_value FROM dbo.record_changes
                        WHERE table_name = N'asset_sync_profiles' AND column_name = N'credentials_ciphertext_sha256'
                        """).query(String.class).list();
        assertThat(auditedHashes).isNotEmpty();
        assertThat(auditedHashes.getLast()).hasSize(64).doesNotContain("SUPER_SECRET_KEY_VALUE");

        // GCM AAD tamper check: valid unlock succeeds; transplanting to another district or profile throws!
        assertThat(mdmSync.unlockCredentials("ast-p2", google.profileKey(), storedCiphertext).rawCredentials())
                .isEqualTo(secretJson);
        assertThatThrownBy(() -> mdmSync.unlockCredentials("other-district", google.profileKey(), storedCiphertext))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> mdmSync.unlockCredentials("ast-p2", "other-profile", storedCiphertext))
                .isInstanceOf(IllegalArgumentException.class);

        // 2. Mandatory Dry-Run Preview: zero mutations to dbo.assets before commit!
        String csv = """
                deviceId,serialNumber,annotatedAssetId,model,osVersion,lastSync,orgUnitPath,status
                gdev-001,SN-MDM-001,CB-MDM-1,HP Chromebook 11 G9,131.0.6778.96,2026-12-13T18:00:00Z,/Students/High,ACTIVE
                gdev-lock,SN-MDM-LOCK,CB-MDM-LOCK,HP Chromebook 11 G9,131.0.6778.96,2026-12-13T18:00:00Z,/Students/High,ACTIVE
                gdev-stolen,SN-MDM-STOLEN,CB-MDM-STOLEN,HP Chromebook 11 G9,131.0.6778.96,2026-12-13T18:00:00Z,/Students/High,ACTIVE
                gdev-new,SN-MDM-NEW1,CB-MDM-NEW1,HP Chromebook 11 G9,131.0.6778.96,2026-12-13T18:00:00Z,/Students/High,ACTIVE
                """;
        MdmSyncPreview preview = mdmSync.previewCsvSync(
                ds, techSchoolA, google.id(), schoolA, "chrome-export.csv", csv.getBytes(StandardCharsets.UTF_8));
        assertThat(preview.status()).isEqualTo("preview");
        assertThat(preview.updatedCount()).isEqualTo(1);
        assertThat(preview.skippedLockedCount()).isEqualTo(1);
        assertThat(preview.discrepancyCount()).isEqualTo(1);
        assertThat(preview.createdCount()).isEqualTo(1);

        // Verify dry-run mutated ZERO assets!
        assertThat(jdbc.sql("SELECT mdm_os_version FROM dbo.assets WHERE id = ?").param(updatableId).query(String.class).optional())
                .isEmpty();
        assertThat(jdbc.sql("SELECT COUNT(*) FROM dbo.assets WHERE asset_tag = N'CB-MDM-NEW1'").query(Integer.class).single())
                .isZero();

        // 3. Idempotent Commit: applies updates & creates, preserves manual_lock, and 2nd commit is safe no-op!
        MdmSyncCommitResult commit1 = mdmSync.commitSyncBatch(ds, techSchoolA, preview.batchId());
        assertThat(commit1.alreadyCommitted()).isFalse();
        assertThat(commit1.updatedCount()).isEqualTo(2); // 1 normal update + 1 discrepancy telemetry update
        assertThat(commit1.createdCount()).isEqualTo(1);
        assertThat(commit1.skippedLockedCount()).isEqualTo(1);

        assertThat(jdbc.sql("SELECT mdm_os_version FROM dbo.assets WHERE id = ?").param(updatableId).query(String.class).single())
                .isEqualTo("131.0.6778.96");
        assertThat(jdbc.sql("SELECT mdm_os_version FROM dbo.assets WHERE id = ?").param(lockedId).query(String.class).optional())
                .isEmpty();
        assertThat(jdbc.sql("SELECT COUNT(*) FROM dbo.assets WHERE asset_tag = N'CB-MDM-NEW1'").query(Integer.class).single())
                .isEqualTo(1);

        MdmSyncCommitResult commit2 = mdmSync.commitSyncBatch(ds, techSchoolA, preview.batchId());
        assertThat(commit2.alreadyCommitted()).isTrue();
        assertThat(jdbc.sql("SELECT COUNT(*) FROM dbo.assets WHERE asset_tag = N'CB-MDM-NEW1'").query(Integer.class).single())
                .isEqualTo(1);

        // 4. Formula-safe GAM CSV export neutralizes leading '=' cell!
        AssetMdmSyncService.CsvExportResult exported = mdmSync.exportCustodyCsv(ds, techSchoolA, google.id(), schoolA);
        String exportedText = new String(exported.csvBytes(), StandardCharsets.UTF_8);
        assertThat(exportedText).contains("deviceId,annotatedAssetId,annotatedUser,annotatedLocation");
        assertThat(exportedText).contains("CB-MDM-1");
        assertThat(exportedText).doesNotContain(",=CMD|");
    }

    @Test
    void lostStolenWebhookIsDeviceOnlyWithZeroStudentPiiAndEnforcesReachNoneIsolation() {
        long assetId = inventory.createAsset(ds, techSchoolA, new CreateAssetRequest(
                "CB-WH-1", "SN-WH-001", modelChromebook, schoolA, "General Fund", null,
                null, null, 28500, false, "good", "Cart 3", null));
        jdbc.sql("UPDATE dbo.assets SET mdm_platform = N'google_admin', mdm_device_id = N'gdev-wh-99' WHERE id = ?")
                .param(assetId).update();
        assertThat(kiosk.checkout(ds, techSchoolA, new CheckoutRequest(
                studentA, "CB-WH-1", "primary_1to1", true, false, null, null, false, null)).ok()).isTrue();

        webhookService.registerEndpoint(ds, "ast-p2", districtAdmin,
                "MDM Disable Hook", "https://mdm.oakridge-example.org/hooks/assets",
                Set.of("asset.marked_lost_or_stolen"));

        var queued = repairs.markLostOrStolen(ds, techSchoolA, assetId, "stolen", "PD-2026-4410", true, "Taken from locker");
        assertThat(queued).hasSize(1);
        assertThat(queued.getFirst().eventType()).isEqualTo("asset.marked_lost_or_stolen");

        List<LostStolenWebhookRow> auditRows = repairs.listAssetWebhooks(
                ds, techSchoolA, "asset.marked_lost_or_stolen", null, "CB-WH-1", 20);
        assertThat(auditRows).hasSize(1);
        String payload = auditRows.getFirst().payloadJson();
        assertThat(payload)
                .contains("\"asset_tag\":\"CB-WH-1\"")
                .contains("\"serial_number\":\"SN-WH-001\"")
                .contains("\"mdm_device_id\":\"gdev-wh-99\"")
                .contains("\"school_code\":\"04221\"")
                .contains("\"recommended_action\":\"disable\"")
                .doesNotContain("Maya")
                .doesNotContain("Chen")
                .doesNotContain("2011-05-10")
                .doesNotContain("P2-1001");

        // reach = 'none' isolation & RBAC checks.
        assertThat(studentScope.canView(ds, techSchoolA, studentA)).isFalse();
        assertThat(access.deskAccessFor(ds, techSchoolA).reachNoneOnly()).isTrue();
        assertThatThrownBy(() -> mdmSync.listProfiles(ds, mediaSchoolA))
                .isInstanceOf(SecurityException.class);
        assertThatThrownBy(() -> repairs.loadRepairQueue(ds, teacherA, null))
                .isInstanceOf(SecurityException.class);
        assertThatThrownBy(() -> mdmSync.listProfiles(ds, teacherA))
                .isInstanceOf(SecurityException.class);
    }

    private static long userWithRole(String email, String roleKey, Long schoolId) {
        long uid = insert("INSERT INTO dbo.users (email, display_name, status) VALUES (N'"
                + email + "', N'" + email + "', N'active')", "users");
        jdbc.sql("INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id, active) "
                        + "SELECT ?, r.id, ?, 1 FROM dbo.roles r WHERE r.role_key = ?")
                .params(uid, schoolId, roleKey).update();
        return uid;
    }

    private static long studentAt(
            long schoolId, long yearId, String sisId, String uic,
            String first, String last, String grade, LocalDate dob) {
        long sid = insert("INSERT INTO dbo.students (school_id, sis_id, uic, state_student_id, first_name, last_name, birth_date, grade_level, status) VALUES ("
                + schoolId + ", N'" + sisId + "', N'" + uic + "', N'" + uic + "', N'" + first + "', N'" + last + "', '"
                + dob + "', N'" + grade + "', N'active')", "students");
        jdbc.sql("INSERT INTO dbo.enrollments (student_id, school_id, school_year_id, grade_level, start_date, is_primary) "
                + "VALUES (?, ?, ?, ?, '2026-08-25', 1)")
                .params(sid, schoolId, yearId, grade).update();
        return sid;
    }

    private static long insert(String sql, String table) {
        jdbc.sql(sql).update();
        return jdbc.sql("SELECT MAX(id) FROM dbo." + table).query(Long.class).single();
    }
}
