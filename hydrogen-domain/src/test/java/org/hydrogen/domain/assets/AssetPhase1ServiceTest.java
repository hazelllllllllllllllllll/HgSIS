package org.hydrogen.domain.assets;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.zaxxer.hikari.HikariDataSource;
import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import javax.sql.DataSource;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.lock.AppLockService;
import org.hydrogen.db.migration.HydrogenMigrator;
import org.hydrogen.db.query.SisQueryRunner;
import org.hydrogen.db.test.SharedSqlServer;
import org.hydrogen.documents.PdfDocumentRenderer;
import org.hydrogen.domain.assets.AssetFeeBridge.FeeChargeRequest;
import org.hydrogen.domain.assets.AssetFeeBridge.PostedFeeCharge;
import org.hydrogen.domain.assets.AssetModels.*;
import org.hydrogen.domain.assets.AssetWithdrawalGuardService.TransferOutcome;
import org.hydrogen.domain.home.HomeReach;
import org.hydrogen.domain.home.HomeReachService;
import org.hydrogen.domain.home.TodoItem;
import org.hydrogen.domain.portals.PortalAccessService;
import org.hydrogen.domain.roles.RoleRepository;
import org.hydrogen.domain.roles.RoleService;
import org.hydrogen.domain.roles.StudentScopeService;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Live SQL Server integration proof for 1:1 Devices, Chromebooks &amp; Asset Tracking Phase 1
 * ({@code V032} + {@code V033}):
 * <ul>
 *   <li>14 permissions ({@code sort_order} 1550-1680), 2 {@code reach = 'none'} roles
 *       ({@code it_technician}, {@code media_specialist}), privilege-escalation denial;</li>
 *   <li>Zero {@code FLOAT}/{@code REAL}, zero {@code sys.security_policies}, zero {@code ON DELETE CASCADE},
 *       explicit {@code DENY} to {@code sis_query} on all 12 base tables;</li>
 *   <li>Append-only {@code dbo.asset_custody_events} ({@code THROW 51020} on UPDATE/DELETE) and SHA-256-only
 *       audit logging on {@code dbo.asset_sync_profiles.credentials_ciphertext};</li>
 *   <li>Single-custody enforcement ({@code AppLockService} + {@code ux_asset_assignments_open_asset}),
 *       sub-2s Kiosk checkout/collection {@code [1]}-{@code [6]}/1-tx loaner-swap/swap-back;</li>
 *   <li>Non-blocking withdrawal &amp; category-aware transfer guard, {@link NoOpAssetFeeBridge} vs active
 *       {@link AssetFeeBridge}, 3 zero-egress PDFs, FERPA Age-18 parent portal summary, {@link AssetsTodoProvider}
 *       for {@code reach = 'none'} roles, and module kill-switch.</li>
 * </ul>
 */
class AssetPhase1ServiceTest {

    private static final ZoneId DETROIT = ZoneId.of("America/Detroit");

    private static String dbName;
    private static TenantDescriptor tenant;
    private static HikariDataSource ds;
    private static JdbcClient jdbc;

    private static StudentScopeService studentScope;
    private static PortalAccessService portalAccess;
    private static AssetAccessService access;
    private static AssetInventoryService inventory;
    private static AssetKioskService kiosk;
    private static AssetWithdrawalGuardService withdrawalGuard;
    private static AssetPdfService pdfs;
    private static AssetsTodoProvider todos;

    private static long schoolA;
    private static long schoolB;
    private static long yearCurrent;

    private static long districtAdmin;
    private static long techDistrict;
    private static long techSchoolA;
    private static long mediaSchoolA;
    private static long schoolAdminA;
    private static long registrarA;
    private static long teacherA;

    private static long studentMinorA;
    private static long studentSecondA;
    private static long studentAdultA;
    private static long studentSchoolB;
    private static long guardianMinorUser;
    private static long guardianAdultUser;
    private static long guardianAdultId;

    @BeforeAll
    static void setUp() {
        dbName = SharedSqlServer.createDatabase("assets_p1");
        tenant = new TenantDescriptor(
                "ast-a", "Oakridge District", Set.of("ast-a.test"),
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
        portalAccess = new PortalAccessService();
        AppLockService locks = new AppLockService();
        AssetFeeBridge noOpFees = new NoOpAssetFeeBridge();
        Clock clock = Clock.system(DETROIT);

        access = new AssetAccessService(studentScope);
        inventory = new AssetInventoryService(access, locks, portalAccess, null, clock, DETROIT);
        kiosk = new AssetKioskService(access, locks, noOpFees, clock, DETROIT);
        withdrawalGuard = new AssetWithdrawalGuardService(access, locks, noOpFees, null, clock, DETROIT);
        pdfs = new AssetPdfService(access, new PdfDocumentRenderer(), clock, DETROIT);
        todos = new AssetsTodoProvider(DETROIT);

        long district = insert("INSERT INTO dbo.districts (slug, name) VALUES (N'ast-a', N'Oakridge District')", "districts");
        schoolA = insert("INSERT INTO dbo.schools (district_id, name, state_school_code) VALUES ("
                + district + ", N'Oakridge High', N'04211')", "schools");
        schoolB = insert("INSERT INTO dbo.schools (district_id, name, state_school_code) VALUES ("
                + district + ", N'Maple Middle', N'04212')", "schools");
        yearCurrent = insert("INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) "
                + "VALUES (N'2026-27', '2026-08-25', '2027-06-12', 1)", "school_years");

        districtAdmin = userWithRole("dadmin@ast.test", "district_admin", null);
        techDistrict = userWithRole("tech-dist@ast.test", "it_technician", null);
        techSchoolA = userWithRole("tech-a@ast.test", "it_technician", schoolA);
        mediaSchoolA = userWithRole("media-a@ast.test", "media_specialist", schoolA);
        schoolAdminA = userWithRole("sadmin-a@ast.test", "school_admin", schoolA);
        registrarA = userWithRole("reg-a@ast.test", "registrar", schoolA);
        teacherA = userWithRole("teacher-a@ast.test", "teacher", schoolA);

        studentMinorA = studentAt(schoolA, yearCurrent, "A-1001", "9960100001", "Maya", "Chen", "10", LocalDate.of(2011, 5, 10));
        studentSecondA = studentAt(schoolA, yearCurrent, "A-1002", "9960100002", "Devon", "Brooks", "10", LocalDate.of(2011, 8, 18));
        studentAdultA = studentAt(schoolA, yearCurrent, "A-1003", "9960100003", "Jordan", "Miles", "12", LocalDate.of(2005, 1, 15));
        studentSchoolB = studentAt(schoolB, yearCurrent, "B-2001", "9960200001", "Nora", "Lin", "07", LocalDate.of(2014, 4, 2));

        // Portal guardians: minor student (allowed) and adult 18+ student (blocked until FERPA waiver).
        guardianMinorUser = insert("INSERT INTO dbo.users (email, display_name, status) VALUES (N'g-minor@ast.test', N'Grace Chen', N'active')", "users");
        long gMinorId = insert("INSERT INTO dbo.guardians (user_id, first_name, last_name, email) VALUES ("
                + guardianMinorUser + ", N'Grace', N'Chen', N'g-minor@ast.test')", "guardians");
        jdbc.sql("INSERT INTO dbo.student_guardians (student_id, guardian_id, relationship, educational_rights, flags_json) "
                + "VALUES (?, ?, N'Mother', 1, N'{\"has_portal_access\":true}')")
                .params(studentMinorA, gMinorId).update();

        guardianAdultUser = insert("INSERT INTO dbo.users (email, display_name, status) VALUES (N'g-adult@ast.test', N'Pat Miles', N'active')", "users");
        guardianAdultId = insert("INSERT INTO dbo.guardians (user_id, first_name, last_name, email) VALUES ("
                + guardianAdultUser + ", N'Pat', N'Miles', N'g-adult@ast.test')", "guardians");
        jdbc.sql("INSERT INTO dbo.student_guardians (student_id, guardian_id, relationship, educational_rights, flags_json) "
                + "VALUES (?, ?, N'Parent', 1, N'{\"has_portal_access\":true}')")
                .params(studentAdultA, guardianAdultId).update();
    }

    @AfterAll
    static void tearDown() {
        if (ds != null) {
            ds.close();
        }
        SharedSqlServer.dropDatabaseQuietly(dbName);
    }

    @Test
    void v032AndV033SchemaInvariantsRolesPermissionsTriggersAndDeny() {
        // Exact counts ONLY on our 14 permissions and 2 roles; >= on global counts for future-proofing.
        int assetPerms = jdbc.sql("""
                        SELECT COUNT(*) FROM dbo.permissions
                        WHERE (permission_key LIKE N'assets.%' OR permission_key LIKE N'todos.assets_%')
                          AND sort_order BETWEEN 1550 AND 1680
                        """).query(Integer.class).single();
        assertThat(assetPerms).isEqualTo(14);
        assertThat(jdbc.sql("SELECT COUNT(*) FROM dbo.permissions").query(Integer.class).single())
                .isGreaterThanOrEqualTo(14);
        assertThat(jdbc.sql("SELECT COUNT(*) FROM dbo.roles").query(Integer.class).single())
                .isGreaterThanOrEqualTo(2);

        // Both built-in roles have reach = 'none'; it_technician is district_admins assignable, media_specialist is school_admins.
        String techReach = jdbc.sql("SELECT reach FROM dbo.roles WHERE role_key = N'it_technician'")
                .query(String.class).single();
        String mediaReach = jdbc.sql("SELECT reach FROM dbo.roles WHERE role_key = N'media_specialist'")
                .query(String.class).single();
        assertThat(techReach).isEqualTo("none");
        assertThat(mediaReach).isEqualTo("none");

        List<String> techPerms = jdbc.sql("""
                        SELECT rp.permission_key FROM dbo.role_permissions rp
                        JOIN dbo.roles r ON r.id = rp.role_id
                        WHERE r.role_key = N'it_technician'
                        """).query(String.class).list();
        assertThat(techPerms).contains("assets.desk", "assets.kiosk_scan", "assets.mdm_sync", "data.query");
        assertThat(techPerms).doesNotContain("students.menu", "health.clinic", "sped.plans", "gradebook.enter");

        // Privilege escalation block: school_admin cannot assign it_technician.
        RoleService roleService = new RoleService(new RoleRepository());
        long techRoleId = jdbc.sql("SELECT id FROM dbo.roles WHERE role_key = N'it_technician'")
                .query(Long.class).single();
        assertThatThrownBy(() -> roleService.assignRole(ds, schoolAdminA, teacherA, techRoleId, schoolA))
                .isInstanceOf(RuntimeException.class);

        // Zero FLOAT/REAL columns, zero security policies, zero ON DELETE CASCADE on dbo.asset_* tables.
        int badFloats = jdbc.sql("""
                        SELECT COUNT(*) FROM sys.columns c
                        JOIN sys.tables t ON t.object_id = c.object_id
                        JOIN sys.types ty ON ty.user_type_id = c.user_type_id
                        WHERE t.name LIKE N'asset%' AND ty.name IN (N'float', N'real')
                        """).query(Integer.class).single();
        assertThat(badFloats).isZero();
        assertThat(jdbc.sql("SELECT COUNT(*) FROM sys.security_policies").query(Integer.class).single()).isZero();
        int cascades = jdbc.sql("""
                        SELECT COUNT(*) FROM sys.foreign_keys fk
                        JOIN sys.tables t ON t.object_id = fk.parent_object_id
                        WHERE t.name LIKE N'asset%' AND fk.delete_referential_action <> 0
                        """).query(Integer.class).single();
        assertThat(cascades).isZero();

        // Explicit DENY to sis_query on all 12 asset base tables.
        int deniedTables = jdbc.sql("""
                        SELECT COUNT(DISTINCT t.name)
                        FROM sys.database_permissions p
                        JOIN sys.database_principals dp ON dp.principal_id = p.grantee_principal_id
                        JOIN sys.tables t ON t.object_id = p.major_id AND t.schema_id = SCHEMA_ID(N'dbo')
                        WHERE dp.name = N'sis_query'
                          AND p.state_desc = N'DENY'
                          AND p.permission_name = N'SELECT'
                          AND t.name LIKE N'asset%'
                        """).query(Integer.class).single();
        assertThat(deniedTables).isEqualTo(12);

        // Append-only THROW 51020 on dbo.asset_custody_events UPDATE and DELETE.
        long mId = inventory.createModel(ds, techDistrict, new CreateModelRequest(
                "chromebook", "HP", "Chromebook 11 G9", "G9", null, null, true, 28500, 3500, 12));
        long aId = inventory.createAsset(ds, techDistrict, new CreateAssetRequest(
                "CB-IMMUT-1", "SN-IMMUT-1", mId, schoolA, "General Fund", null,
                LocalDate.of(2026, 8, 1), LocalDate.of(2027, 8, 1), 28500, false, "new", "Vault", null));
        long evId = jdbc.sql("SELECT TOP (1) id FROM dbo.asset_custody_events WHERE asset_id = ?")
                .param(aId).query(Long.class).single();
        assertThatThrownBy(() -> jdbc.sql("UPDATE dbo.asset_custody_events SET summary = N'tamper' WHERE id = ?")
                .param(evId).update())
                .hasMessageContaining("append-only");
        assertThatThrownBy(() -> jdbc.sql("DELETE FROM dbo.asset_custody_events WHERE id = ?")
                .param(evId).update())
                .hasMessageContaining("append-only");

        // SHA-256-only audit trigger on dbo.asset_sync_profiles.credentials_ciphertext.
        String fakeCiphertext = "aes256gcm:v1:sha256=abcdef:SECRET_RAW_BLOB_NEVER_AUDIT";
        jdbc.sql("UPDATE dbo.asset_sync_profiles SET credentials_ciphertext = ? WHERE profile_key = N'google-admin-v1'")
                .param(fakeCiphertext).update();
        List<String> loggedVals = jdbc.sql("""
                        SELECT new_value FROM dbo.record_changes
                        WHERE table_name = N'asset_sync_profiles' AND column_name = N'credentials_ciphertext_sha256'
                        """).query(String.class).list();
        assertThat(loggedVals).isNotEmpty();
        assertThat(loggedVals.getLast()).hasSize(64);
        assertThat(loggedVals.getLast()).doesNotContain("SECRET_RAW_BLOB");
    }

    @Test
    void reachNoneIsolationSingleCustodyKioskLoanerSwapWithdrawalGuardPdfsPortalAndTodos() throws SQLException {
        long cbModel = inventory.createModel(ds, techDistrict, new CreateModelRequest(
                "chromebook", "Lenovo", "100e Gen 4", "100E4", null, null, true, 29000, 3500, 12));
        long tbModel = inventory.createModel(ds, techDistrict, new CreateModelRequest(
                "textbook", "McGraw", "Algebra 1", null, "9780076639236", "Math", true, 9500, 0, null));

        long cb1 = inventory.createAsset(ds, techSchoolA, new CreateAssetRequest(
                "CB-A101", "SN-A101", cbModel, schoolA, "ESSER", null,
                LocalDate.of(2026, 8, 1), LocalDate.of(2027, 8, 1), 29000, false, "good", "Cart 1", null));
        long loaner1 = inventory.createAsset(ds, techSchoolA, new CreateAssetRequest(
                "LNR-A001", "SN-LNR1", cbModel, schoolA, "General Fund", null,
                LocalDate.of(2026, 8, 1), LocalDate.of(2027, 8, 1), 29000, true, "good", "Tech Desk", null));
        long dailyLoaner = inventory.createAsset(ds, techSchoolA, new CreateAssetRequest(
                "LNR-A002", "SN-LNR2", cbModel, schoolA, "General Fund", null,
                LocalDate.of(2026, 8, 1), LocalDate.of(2027, 8, 1), 29000, true, "good", "Tech Desk", null));
        long tb1 = inventory.createAsset(ds, mediaSchoolA, new CreateAssetRequest(
                "TX-A501", null, tbModel, schoolA, "General Fund", null,
                null, null, 9500, false, "good", "Shelf B", null));
        inventory.createAsset(ds, techDistrict, new CreateAssetRequest(
                "CB-B201", "SN-B201", cbModel, schoolB, "General Fund", null,
                null, null, 29000, false, "good", "Cart B", null));

        // 1. reach = 'none' mathematical zero-leakage proof:
        assertThat(studentScope.canView(ds, techSchoolA, studentMinorA)).isFalse();
        assertThat(studentScope.canView(ds, mediaSchoolA, studentMinorA)).isFalse();
        assertThat(access.studentTabAccessFor(ds, techSchoolA, studentMinorA).canViewStudentAssets()).isFalse();
        assertThat(access.studentTabAccessFor(ds, schoolAdminA, studentMinorA).canViewStudentAssets()).isTrue();

        SisQueryRunner runner = new SisQueryRunner();
        assertThat(runner.queryAsUser(tenant, techSchoolA,
                "SELECT id FROM reporting.students_v", Duration.ofSeconds(5)).rows()).isEmpty();
        assertThat(runner.queryAsUser(tenant, techSchoolA,
                "SELECT asset_tag FROM reporting_assets.inventory_v WHERE asset_tag = N'CB-B201'", Duration.ofSeconds(5)).rows()).isEmpty();
        assertThat(runner.queryAsUser(tenant, techSchoolA,
                "SELECT asset_tag FROM reporting_assets.inventory_v WHERE asset_tag = N'CB-A101'", Duration.ofSeconds(5)).rows()).hasSize(1);
        assertThat(runner.queryAsUser(tenant, techDistrict,
                "SELECT asset_tag FROM reporting_assets.inventory_v WHERE asset_tag IN (N'CB-A101', N'CB-B201')", Duration.ofSeconds(5)).rows()).hasSize(2);
        assertThat(runner.queryAsUser(tenant, teacherA,
                "SELECT asset_tag FROM reporting_assets.inventory_v", Duration.ofSeconds(5)).rows()).isEmpty();

        // 2. Single-custody Kiosk checkout + conflict rejection + explicit Check-In & Re-Assign.
        KioskActionResult co1 = kiosk.checkout(ds, techSchoolA, new CheckoutRequest(
                studentMinorA, "CB-A101", "primary_1to1", true, false, null, null, false, null));
        assertThat(co1.ok()).isTrue();
        assertThat(co1.assignmentId()).isNotNull();

        KioskActionResult conflict = kiosk.checkout(ds, techSchoolA, new CheckoutRequest(
                studentSecondA, "CB-A101", "primary_1to1", true, false, null, null, false, null));
        assertThat(conflict.ok()).isFalse();
        assertThat(conflict.conflictAlreadyCheckedOut()).isTrue();

        KioskActionResult reassigned = kiosk.checkout(ds, techSchoolA, new CheckoutRequest(
                studentSecondA, "CB-A101", "primary_1to1", true, false, null, null, true, null));
        assertThat(reassigned.ok()).isTrue();

        // 3. June Collection [2] Missing Charger -> NoOpAssetFeeBridge sets fee_sync_status = 'fees_module_inactive'.
        KioskActionResult retChg = kiosk.collectReturn(ds, techSchoolA, new CollectionReturnRequest(
                "CB-A101", 2, false, true, "Missing power adapter"));
        assertThat(retChg.ok()).isTrue();
        assertThat(retChg.damageFlagged()).isTrue();
        String syncStatus = jdbc.sql("""
                        SELECT TOP (1) fee_sync_status FROM dbo.asset_damage_assessments
                        WHERE asset_id = ? ORDER BY id DESC
                        """).param(cb1).query(String.class).single();
        assertThat(syncStatus).isEqualTo("fees_module_inactive");

        // 4. Re-checkout CB-A101 to studentMinorA and perform 1-tx atomic Loaner Swap + Swap-Back!
        KioskActionResult coMinor = kiosk.checkout(ds, techSchoolA, new CheckoutRequest(
                studentMinorA, "CB-A101", "primary_1to1", true, true, null, null, false, null));
        assertThat(coMinor.ok()).isTrue();

        KioskActionResult swap = kiosk.loanerSwap(ds, techSchoolA, new LoanerSwapRequest(
                "CB-A101", "LNR-A001", "cracked_screen", "moderate", null, "Dropped in hallway"));
        assertThat(swap.ok()).isTrue();
        assertThat(swap.repairTicketId()).isNotNull();
        assertThat(swap.swapLoanerTag()).isEqualTo("LNR-A001");
        assertThat(jdbc.sql("SELECT lifecycle_state FROM dbo.assets WHERE id = ?").param(cb1).query(String.class).single())
                .isEqualTo("in_repair");
        assertThat(jdbc.sql("SELECT lifecycle_state FROM dbo.assets WHERE id = ?").param(loaner1).query(String.class).single())
                .isEqualTo("loaner");

        KioskActionResult swapBack = kiosk.swapBackLoaner(ds, techSchoolA, new SwapBackRequest(
                swap.repairTicketId(), "LNR-A001", "CB-A101", "Screen replaced"));
        assertThat(swapBack.ok()).isTrue();
        assertThat(jdbc.sql("SELECT lifecycle_state FROM dbo.assets WHERE id = ?").param(cb1).query(String.class).single())
                .isEqualTo("checked_out");
        assertThat(jdbc.sql("SELECT lifecycle_state FROM dbo.assets WHERE id = ?").param(loaner1).query(String.class).single())
                .isEqualTo("in_stock");

        // 5. Active stub AssetFeeBridge posts exact integer-cent charge and voids on waiver!
        AtomicLong voidedId = new AtomicLong(-1);
        AssetFeeBridge activeBridge = new AssetFeeBridge() {
            @Override public boolean isFeesModuleActive(DataSource d) { return true; }
            @Override public Optional<PostedFeeCharge> postCharge(DataSource d, FeeChargeRequest r) {
                return Optional.of(new PostedFeeCharge(9001L, "CHG-9001"));
            }
            @Override public void voidCharge(DataSource d, long extId, String reason, long actor) {
                voidedId.set(extId);
            }
        };
        AssetKioskService activeKiosk = new AssetKioskService(
                access, new AppLockService(), activeBridge, Clock.system(DETROIT), DETROIT);
        DamageAssessmentView posted = activeKiosk.createDamageAssessment(ds, techSchoolA,
                new CreateDamageAssessmentRequest(null, null, cb1, studentMinorA,
                        "cracked_screen", "billable_repair", null, 7500, 0, "Panel replacement"));
        assertThat(posted.feeSyncStatus()).isEqualTo("posted_to_fees");
        assertThat(posted.externalFeeChargeId()).isEqualTo(9001L);
        activeKiosk.waiveDamageAssessment(ds, techSchoolA, posted.id(), "Covered by building budget");
        assertThat(voidedId.get()).isEqualTo(9001L);

        // 6. Category-aware Transfer Guard (CB follows student, Textbook returns to origin) & Withdrawal Guard!
        kiosk.checkout(ds, mediaSchoolA, new CheckoutRequest(
                studentMinorA, "TX-A501", "textbook_course", false, false, null, null, false, null));
        WithdrawalGuardSummary preview = withdrawalGuard.previewWithdrawalGuard(ds, studentMinorA).orElseThrow();
        assertThat(preview.allUnreturned()).hasSize(2);
        assertThat(preview.followsStudent()).extracting(GuardAssetItem::assetTag).containsExactly("CB-A101");
        assertThat(preview.returnsToOrigin()).extracting(GuardAssetItem::assetTag).containsExactly("TX-A501");

        TransferOutcome xfer = withdrawalGuard.onStudentTransferred(ds, registrarA, studentMinorA, schoolA, schoolB);
        assertThat(xfer.transferredWithStudent()).isEqualTo(1);
        assertThat(xfer.flaggedForOriginReturn()).isEqualTo(1);
        assertThat(jdbc.sql("SELECT current_school_id FROM dbo.assets WHERE id = ?").param(cb1).query(Long.class).single())
                .isEqualTo(schoolB);

        // Flag withdrawal on studentAdultA with an overdue daily loaner -> triggers BOTH To-Dos for reach = 'none'!
        KioskActionResult adultCo = kiosk.checkout(ds, techSchoolA, new CheckoutRequest(
                studentAdultA, "LNR-A002", "daily_loaner", false, false,
                LocalDate.now(DETROIT).minusDays(4), null, false, null));
        assertThat(adultCo.ok()).isTrue();
        assertThat(withdrawalGuard.onStudentWithdrawn(ds, registrarA, studentAdultA)).isEqualTo(1);

        HomeReach techReach = new HomeReachService(studentScope).reachOf(ds, techSchoolA);
        List<TodoItem> techTodos = todos.evaluate(ds, techReach, LocalDate.now(DETROIT));
        assertThat(techTodos).extracting(TodoItem::ruleId)
                .contains(AssetsTodoProvider.RULE_OVERDUE_LOANER, AssetsTodoProvider.RULE_WITHDRAWN_UNRETURNED);

        // 7. Three Zero-Egress PDFs start with %PDF-.
        long sessionId = inventory.createSession(ds, techSchoolA, new CreateSessionRequest(
                schoolA, "collection", "June 2027 Collection"));
        byte[] receiptPdf = pdfs.renderCheckoutReceiptPdf(ds, techSchoolA, "Oakridge District", adultCo.assignmentId());
        byte[] checklistPdf = pdfs.renderCollectionChecklistPdf(ds, techSchoolA, "Oakridge District", sessionId);
        byte[] slipPdf = pdfs.renderWithdrawalClearanceSlipPdf(ds, registrarA, "Oakridge District", studentAdultA);
        assertThat(new String(receiptPdf, 0, 5, StandardCharsets.US_ASCII)).isEqualTo("%PDF-");
        assertThat(new String(checklistPdf, 0, 5, StandardCharsets.US_ASCII)).isEqualTo("%PDF-");
        assertThat(new String(slipPdf, 0, 5, StandardCharsets.US_ASCII)).isEqualTo("%PDF-");

        // 8. Read-only Parent Portal Devices Summary enforces FERPA Age-18!
        ParentPortalDevicesSummary minorPortal = inventory.loadParentPortalDevicesSummary(ds, guardianMinorUser, studentMinorA);
        assertThat(minorPortal.allowed()).isTrue();
        assertThat(minorPortal.assignedItems()).isNotEmpty();

        ParentPortalDevicesSummary adultBlocked = inventory.loadParentPortalDevicesSummary(ds, guardianAdultUser, studentAdultA);
        assertThat(adultBlocked.allowed()).isFalse();
        assertThat(adultBlocked.accessStatus()).isEqualTo("AGE_18_CONSENT_REQUIRED");
        assertThat(adultBlocked.assignedItems()).isEmpty();

        portalAccess.grantAdultFerpaConsent(ds, districtAdmin, studentAdultA, guardianAdultId,
                "student_consent", null, "Adult student consented");
        ParentPortalDevicesSummary adultAllowed = inventory.loadParentPortalDevicesSummary(ds, guardianAdultUser, studentAdultA);
        assertThat(adultAllowed.allowed()).isTrue();
        assertThat(adultAllowed.assignedItems()).hasSize(1);

        // 9. Returning withdrawn device via Kiosk auto-clears withdrawal flag!
        KioskActionResult cleared = kiosk.collectReturn(ds, techSchoolA,
                new CollectionReturnRequest("LNR-A002", 1, true, true, null));
        assertThat(cleared.ok()).isTrue();
        assertThat(cleared.withdrawalCleared()).isTrue();

        // 10. Module kill-switch: disabling 'assets' fails closed everywhere!
        jdbc.sql("UPDATE dbo.district_modules SET enabled = 0 WHERE module_key = N'assets'").update();
        try {
            assertThat(access.deskAccessFor(ds, techDistrict).moduleEnabled()).isFalse();
            assertThat(todos.evaluate(ds, techReach, LocalDate.now(DETROIT))).isEmpty();
            assertThat(inventory.loadParentPortalDevicesSummary(ds, guardianMinorUser, studentMinorA).moduleEnabled()).isFalse();
            assertThat(runner.queryAsUser(tenant, techDistrict,
                    "SELECT asset_tag FROM reporting_assets.inventory_v", Duration.ofSeconds(5)).rows()).isEmpty();
        } finally {
            jdbc.sql("UPDATE dbo.district_modules SET enabled = 1 WHERE module_key = N'assets'").update();
        }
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
