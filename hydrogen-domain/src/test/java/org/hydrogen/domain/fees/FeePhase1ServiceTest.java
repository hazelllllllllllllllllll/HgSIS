package org.hydrogen.domain.fees;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.zaxxer.hikari.HikariDataSource;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.sql.CallableStatement;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.lock.AppLockService;
import org.hydrogen.db.migration.HydrogenMigrator;
import org.hydrogen.db.query.SisQueryRunner;
import org.hydrogen.db.test.SharedSqlServer;
import org.hydrogen.documents.PdfDocumentRenderer;
import org.hydrogen.domain.fees.FeeModels.*;
import org.hydrogen.domain.home.HomeReach;
import org.hydrogen.domain.home.HomeReachService;
import org.hydrogen.domain.home.TodoItem;
import org.hydrogen.domain.portals.PortalAccessService;
import org.hydrogen.domain.portals.PortalAccessService.AccessStatus;
import org.hydrogen.domain.roles.RoleRepository;
import org.hydrogen.domain.roles.RoleService;
import org.hydrogen.domain.roles.StudentScopeService;
import org.hydrogen.dr.crypto.DistrictEnvelopeCipher;
import org.hydrogen.dr.crypto.EnvelopeCryptoException;
import org.hydrogen.dr.crypto.KeyEncryptionKey;
import org.hydrogen.dr.crypto.KeyRing;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.SqlParameterValue;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Live SQL Server integration proof for Track FEE — Fees, Fines, Athletics &amp; Student Accounts
 * Phase 1 ({@code V028} + {@code V029}).
 */
class FeePhase1ServiceTest {

    private static String dbName;
    private static TenantDescriptor tenant;
    private static HikariDataSource ds;
    private static JdbcClient jdbc;

    private static FeeAccessService access;
    private static FeeWaiverCipherService waiverCipher;
    private static FeeLedgerService ledger;
    private static FeeCashierService cashier;
    private static FeeGlExportService glExport;
    private static FeePdfService pdfService;

    private static long districtId;
    private static long schoolA;
    private static long yearCurrent;
    private static long termCurrent;
    private static long courseChem;
    private static long sectionChem;

    private static long districtAdmin;
    private static long schoolAdmin;
    private static long bookkeeper;
    private static long athleticDirector;
    private static long pupilAccountant;
    private static long teacher;

    private static long sibling1;
    private static long sibling2;
    private static long sibling3;
    private static long waivedStudent;
    private static long adultStudent;
    private static long adultGuardianUser;
    private static long adultStudentUser;
    private static long adultGuardianId;

    @BeforeAll
    static void setUp() {
        dbName = SharedSqlServer.createDatabase("fees_p1");
        tenant = new TenantDescriptor(
                "fees-a", "Alder Ridge Schools", Set.of("fees-a.test"),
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
        PortalAccessService portal = new PortalAccessService();
        access = new FeeAccessService(scope);
        DistrictEnvelopeCipher cipher = new DistrictEnvelopeCipher(KeyRing.of(KeyEncryptionKey.generate("kek-v1")));
        waiverCipher = new FeeWaiverCipherService(access, cipher);
        ledger = new FeeLedgerService(access, waiverCipher, locks, portal);
        cashier = new FeeCashierService(access, ledger, locks);
        glExport = new FeeGlExportService(access, ledger, locks);
        pdfService = new FeePdfService(access, ledger, cashier, portal, new PdfDocumentRenderer());

        districtId = insert("INSERT INTO dbo.districts (slug, name) VALUES (N'fees-a', N'Alder Ridge Schools')", "districts");
        schoolA = insert("INSERT INTO dbo.schools (district_id, name, state_school_code) VALUES ("
                + districtId + ", N'Alder Ridge High', N'04123')", "schools");
        yearCurrent = insert("INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) "
                + "VALUES (N'2026-27', '2026-08-25', '2027-06-12', 1)", "school_years");
        termCurrent = insert("INSERT INTO dbo.terms (school_year_id, name, starts_on, ends_on) VALUES ("
                + yearCurrent + ", N'Fall', '2026-08-25', '2027-01-15')", "terms");

        districtAdmin = userWithRole("dadmin@f.test", "district_admin", null);
        schoolAdmin = userWithRole("sadmin@f.test", "school_admin", schoolA);
        bookkeeper = userWithRole("book@f.test", "bookkeeper", schoolA);
        athleticDirector = userWithRole("ad@f.test", "athletic_director", schoolA);
        pupilAccountant = userWithRole("pa@f.test", "pupil_accountant", null);
        teacher = userWithRole("teach@f.test", "teacher", schoolA);

        sibling1 = insertStudent("FEE-101", "Maya", "Patel", "11", "2010-03-10");
        sibling2 = insertStudent("FEE-102", "Leo", "Patel", "09", "2012-05-12");
        sibling3 = insertStudent("FEE-103", "Nora", "Patel", "10", "2011-08-20");
        waivedStudent = insertStudent("FEE-104", "Sam", "Rivera", "10", "2011-04-04");
        adultStudent = insertStudent("FEE-105", "Alex", "Jordan", "12", "2006-01-15");

        long householdId = insert("INSERT INTO dbo.households (street_line_1, city, state_code, postal_code) "
                + "VALUES (N'100 Maple St', N'Lansing', N'MI', N'48910')", "households");
        jdbc.sql("INSERT INTO dbo.household_members (household_id, student_id) VALUES (?, ?), (?, ?), (?, ?)")
                .params(householdId, sibling1, householdId, sibling2, householdId, sibling3).update();

        // Course & section for batch course assessment + drop reversal
        courseChem = insert("INSERT INTO dbo.courses (district_id, school_id, course_code, title, credits) VALUES ("
                + districtId + ", " + schoolA + ", N'CHEM-AP', N'AP Chemistry Lab', 1.00)", "courses");
        sectionChem = insert("INSERT INTO dbo.sections (school_year_id, term_id, school_id, course_id, section_number) VALUES ("
                + yearCurrent + ", " + termCurrent + ", " + schoolA + ", " + courseChem + ", N'01')", "sections");
        jdbc.sql("INSERT INTO dbo.student_schedules (student_id, section_id, start_date, status) VALUES (?, ?, '2026-08-25', N'active'), (?, ?, '2026-08-25', N'active')")
                .params(sibling1, sectionChem, waivedStudent, sectionChem).update();

        // Guardian & Student Portal users for FERPA Age-18 test
        adultGuardianUser = insert("INSERT INTO dbo.users (email, display_name, status) VALUES (N'parent.jordan@f.test', N'Taylor Jordan', N'active')", "users");
        adultStudentUser = userWithRole("alex.jordan@f.test", "student", schoolA);
        adultGuardianId = insert("INSERT INTO dbo.guardians (user_id, first_name, last_name, email) VALUES ("
                + adultGuardianUser + ", N'Taylor', N'Jordan', N'parent.jordan@f.test')", "guardians");
        jdbc.sql("INSERT INTO dbo.student_guardians (student_id, guardian_id, relationship, educational_rights, lives_with, flags_json) "
                        + "VALUES (?, ?, N'parent', 1, 1, N'[\"portal_access\"]')")
                .params(adultStudent, adultGuardianId).update();
        jdbc.sql("UPDATE dbo.students SET custom_fields_json = ? WHERE id = ?")
                .params("{\"portalUserId\":" + adultStudentUser + "}", adultStudent).update();
        jdbc.sql("INSERT INTO dbo.student_portal_accounts (student_id, user_id, email, enabled, provisioned_by_user_id) VALUES (?, ?, N'alex.jordan@f.test', 1, ?)")
                .params(adultStudent, adultStudentUser, districtAdmin).update();
    }

    @AfterAll
    static void tearDown() {
        if (ds != null) {
            ds.close();
        }
        SharedSqlServer.dropDatabaseQuietly(dbName);
    }

    @Test
    void rbacSchemaInvariantsAndAppendOnlyThrow51020() {
        // Future-proof global counts (>=) + exact counts on fees permissions and 2 built-in roles.
        int totalPerms = jdbc.sql("SELECT COUNT(*) FROM dbo.permissions").query(Integer.class).single();
        int builtInRoles = jdbc.sql("SELECT COUNT(*) FROM dbo.roles WHERE built_in = 1").query(Integer.class).single();
        int feePerms = jdbc.sql("SELECT COUNT(*) FROM dbo.permissions WHERE permission_key LIKE N'fees.%' OR permission_key LIKE N'todos.fees_%'")
                .query(Integer.class).single();
        int feeRoles = jdbc.sql("SELECT COUNT(*) FROM dbo.roles WHERE role_key IN (N'bookkeeper', N'athletic_director') AND built_in = 1")
                .query(Integer.class).single();

        assertThat(totalPerms).isGreaterThanOrEqualTo(18);
        assertThat(builtInRoles).isGreaterThanOrEqualTo(2);
        assertThat(feePerms).isEqualTo(18);
        assertThat(feeRoles).isEqualTo(2);

        // Zero FLOAT/REAL columns in any dbo.fee_* table.
        int floatCols = jdbc.sql("""
                        SELECT COUNT(*) FROM INFORMATION_SCHEMA.COLUMNS
                        WHERE TABLE_SCHEMA = N'dbo' AND TABLE_NAME LIKE N'fee_%'
                          AND DATA_TYPE IN (N'float', N'real')
                        """).query(Integer.class).single();
        assertThat(floatCols).isZero();

        // Zero ON DELETE CASCADE on any dbo.fee_* FK.
        int cascadeFks = jdbc.sql("""
                        SELECT COUNT(*) FROM sys.foreign_keys
                        WHERE OBJECT_NAME(parent_object_id) LIKE N'fee_%'
                          AND delete_referential_action <> 0
                        """).query(Integer.class).single();
        assertThat(cascadeFks).isZero();

        // school_admin cannot self-escalate by assigning bookkeeper (assignable_by = district_admins).
        RoleService roleService = new RoleService(new RoleRepository());
        long bookkeeperRoleId = jdbc.sql("SELECT id FROM dbo.roles WHERE role_key = N'bookkeeper'").query(Long.class).single();
        assertThatThrownBy(() -> roleService.assignRole(ds, schoolAdmin, teacher, bookkeeperRoleId, schoolA))
                .isInstanceOf(RuntimeException.class);

        // Fund 25 commingling rejected in Java.
        assertThatThrownBy(() -> ledger.createCatalogItem(ds, bookkeeper, new SaveCatalogItemRequest(
                schoolA, "BAD-F25", "Commingled Meal Fee", "other", new BigDecimal("10.00"),
                null, null, false, new BigDecimal("100.00"), new BigDecimal("50.00"),
                "25", null, null, null, null, null, null)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Fund 25");

        // Assess a valid charge and prove THROW 51020 blocks UPDATE & DELETE on append-only tables.
        long catId = ledger.createCatalogItem(ds, bookkeeper, new SaveCatalogItemRequest(
                schoolA, "PARK-01", "Student Parking Permit", "parking", new BigDecimal("25.00"),
                null, null, false, new BigDecimal("100.00"), new BigDecimal("50.00"),
                "11", "0110", "0199", "000", "0000", null, "Voluntary student parking"));
        AssessChargeResult assessed = ledger.assessCharge(ds, bookkeeper, new AssessChargeRequest(
                sibling1, catId, null, null, LocalDate.now().plusDays(15), null, null, null, null, "park-s1", false));

        assertSqlError51020("UPDATE dbo.fee_ledger_transactions SET memo = N'tampered' WHERE id = " + assessed.chargeTxnId());
        assertThatThrownBy(() -> jdbc.sql("DELETE FROM dbo.fee_ledger_transactions WHERE id = " + assessed.chargeTxnId()).update())
                .hasRootCauseInstanceOf(SQLException.class);
        assertSqlError51020("UPDATE dbo.fee_ledger_allocations SET allocated_amount = 1.00 WHERE ledger_txn_id = " + assessed.chargeTxnId());
        assertSqlError51020("DELETE FROM dbo.fee_ledger_allocations WHERE ledger_txn_id = " + assessed.chargeTxnId());

        // Direct sis_query SELECT on base tables fails with SQL Server permission denied.
        SisQueryRunner runner = new SisQueryRunner();
        assertThatThrownBy(() -> runner.queryAsUser(tenant, districtAdmin,
                "SELECT id FROM dbo.fee_waiver_entitlements", Duration.ofSeconds(5)))
                .hasRootCauseInstanceOf(SQLException.class)
                .hasMessageContaining("permission was denied");
    }

    @Test
    void tier3WaiversAuditHashTamperRejectionAiFirewallAndZeroFrplLeakage() throws Exception {
        String secretNotes = "Confidential hardship verification #9942 approved by district committee.";
        long entId = waiverCipher.grantEntitlement(ds, "fees-a", districtAdmin, new CreateWaiverEntitlementRequest(
                waivedStudent, "tier_a_full", "district_waiver_program", LocalDate.now().minusDays(1), null, secretNotes));

        // Ciphertext stored in DB never contains plaintext.
        String rawCt = jdbc.sql("SELECT notes_ciphertext FROM dbo.fee_waiver_entitlements WHERE id = ?")
                .param(entId).query(String.class).single();
        assertThat(rawCt).doesNotContain("hardship verification").doesNotContain("9942");

        // record_changes logs SHA-256 hash ONLY.
        List<String> cols = jdbc.sql("SELECT column_name FROM dbo.record_changes WHERE table_name = N'fee_waiver_entitlements' AND record_id = ?")
                .param(entId).query(String.class).list();
        assertThat(cols).contains("notes_ciphertext_sha256");
        List<String> vals = jdbc.sql("SELECT new_value FROM dbo.record_changes WHERE table_name = N'fee_waiver_entitlements' AND record_id = ?")
                .param(entId).query(String.class).list();
        assertThat(vals).allSatisfy(v -> assertThat(v).doesNotContain("hardship verification"));

        // Non-Tier-3 roles denied in Java AND get 0 rows in restricted.fee_waiver_entitlements_v!
        assertThatThrownBy(() -> waiverCipher.listDecryptedEntitlements(ds, "fees-a", bookkeeper, schoolA))
                .isInstanceOf(SecurityException.class);
        assertThatThrownBy(() -> waiverCipher.listDecryptedEntitlements(ds, "fees-a", athleticDirector, schoolA))
                .isInstanceOf(SecurityException.class);
        assertThatThrownBy(() -> waiverCipher.listDecryptedEntitlements(ds, "fees-a", schoolAdmin, schoolA))
                .isInstanceOf(SecurityException.class);

        SisQueryRunner runner = new SisQueryRunner();
        assertThat(runner.queryAsUser(tenant, districtAdmin,
                "SELECT entitlement_id FROM restricted.fee_waiver_entitlements_v WHERE student_id = " + waivedStudent,
                Duration.ofSeconds(5)).rows()).hasSize(1);
        assertThat(runner.queryAsUser(tenant, bookkeeper,
                "SELECT entitlement_id FROM restricted.fee_waiver_entitlements_v WHERE student_id = " + waivedStudent,
                Duration.ofSeconds(5)).rows()).isEmpty();
        assertThat(runner.queryAsUser(tenant, athleticDirector,
                "SELECT entitlement_id FROM restricted.fee_waiver_entitlements_v WHERE student_id = " + waivedStudent,
                Duration.ofSeconds(5)).rows()).isEmpty();

        // Fail-closed Ask AI firewall: sis_ai_mode = 1 yields 0 rows even for district_admin!
        assertThat(countRowsAsSisQuery(districtAdmin, true,
                "SELECT COUNT(*) FROM restricted.fee_waiver_entitlements_v WHERE student_id = " + waivedStudent)).isZero();

        // Batch course assessment silently applies neutral District Fee Adjustment to waivedStudent!
        long chemCat = ledger.createCatalogItem(ds, bookkeeper, new SaveCatalogItemRequest(
                schoolA, "CHEM-LAB", "AP Chemistry Consumables", "course_lab", new BigDecimal("30.00"),
                courseChem, 10, true, new BigDecimal("100.00"), new BigDecimal("50.00"),
                "11", "0110", "0199", "000", "0000", null, "Optional consumable kit"));
        BatchAssessCourseResult batch1 = ledger.batchAssessCourse(ds, bookkeeper, chemCat, LocalDate.now().plusDays(30));
        assertThat(batch1.assessedCount()).isEqualTo(2);
        assertThat(batch1.automaticAdjustmentsApplied()).isEqualTo(1);

        // Second batch run skips already-assessed students idempotently!
        BatchAssessCourseResult batch2 = ledger.batchAssessCourse(ds, bookkeeper, chemCat, LocalDate.now().plusDays(30));
        assertThat(batch2.assessedCount()).isZero();
        assertThat(batch2.skippedExistingCount()).isEqualTo(2);

        // Verify neutral memo on waivedStudent ledger (zero FRPL strings).
        List<LedgerTransaction> waivedTxns = ledger.listStudentLedger(ds, bookkeeper, waivedStudent);
        assertThat(waivedTxns).anyMatch(t -> "waiver".equals(t.txnType()) && "District Fee Adjustment".equals(t.memo()));
        assertThat(waivedTxns).allSatisfy(t -> assertThat(t.memo().toLowerCase()).doesNotContain("free lunch").doesNotContain("frpl"));

        // Course-drop reversal within grace days reverses unpaid course fee for sibling1.
        int reversed = ledger.reverseDroppedCourseFee(ds, bookkeeper, sibling1, sectionChem, LocalDate.now().plusDays(3));
        assertThat(reversed).isEqualTo(1);

        // AAD tamper check: transplanting ciphertext to another student fails decryption!
        jdbc.sql("UPDATE dbo.fee_waiver_entitlements SET student_id = ? WHERE id = ?").params(sibling2, entId).update();
        try {
            assertThatThrownBy(() -> waiverCipher.listDecryptedEntitlements(ds, "fees-a", districtAdmin, schoolA))
                    .isInstanceOf(EnvelopeCryptoException.class);
        } finally {
            jdbc.sql("UPDATE dbo.fee_waiver_entitlements SET student_id = ? WHERE id = ?").params(waivedStudent, entId).update();
        }

        // P0-28 (USDA 7 CFR 245.6(h)): nutrition_bridge fee waiver MUST fail without active written parental consent!
        assertThatThrownBy(() -> waiverCipher.grantEntitlement(ds, "fees-a", districtAdmin,
                new CreateWaiverEntitlementRequest(
                        sibling1, "tier_a_full", "nutrition_bridge", LocalDate.now(), null, "Bridge test")))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("7 CFR 245.6(h)");

        // Revoked consent also fails closed!
        long yearId = jdbc.sql("SELECT TOP (1) id FROM dbo.school_years WHERE is_current = 1").query(Long.class).single();
        jdbc.sql("""
                INSERT INTO dbo.cafeteria_disclosure_consents
                    (student_id, school_year_id, program_scope, consented, signed_by_guardian_name, signed_on, revoked_on, recorded_by_user_id)
                VALUES (?, ?, N'fee_waiver', 1, N'Parent One', '2026-09-01', '2026-09-10', ?)
                """).params(sibling1, yearId, districtAdmin).update();
        assertThatThrownBy(() -> waiverCipher.grantEntitlement(ds, "fees-a", districtAdmin,
                new CreateWaiverEntitlementRequest(
                        sibling1, "tier_a_full", "nutrition_bridge", LocalDate.now(), null, "Revoked bridge test")))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("7 CFR 245.6(h)");

        // Active unrevoked written consent allows nutrition_bridge AND appends an immutable dbo.cafeteria_disclosure_log row!
        jdbc.sql("""
                INSERT INTO dbo.cafeteria_disclosure_consents
                    (student_id, school_year_id, program_scope, consented, signed_by_guardian_name, signed_on, recorded_by_user_id)
                VALUES (?, ?, N'fee_waiver', 1, N'Parent One', '2026-09-15', ?)
                """).params(sibling1, yearId, districtAdmin).update();
        long bridgedId = waiverCipher.grantEntitlement(ds, "fees-a", districtAdmin,
                new CreateWaiverEntitlementRequest(
                        sibling1, "tier_a_full", "nutrition_bridge", LocalDate.now(), null, "Consented nutrition bridge"));
        assertThat(bridgedId).isPositive();
        int disclosureLogs = jdbc.sql("""
                SELECT COUNT(*) FROM dbo.cafeteria_disclosure_log
                WHERE student_id = ? AND consent_id IS NOT NULL AND recipient_program = N'Student Fee Waiver Program'
                """).param(sibling1).query(Integer.class).single();
        assertThat(disclosureLogs).isEqualTo(1);
    }

    @Test
    void athleticFamilyCapsStigmaFreeClearanceDeviceProtectionAndLibraryReturn() throws Exception {
        // Configure $350.00 household season cap.
        DistrictSettings cur = ledger.loadSettings(ds);
        ledger.updateSettings(ds, bookkeeper, new UpdateDistrictSettingsRequest(
                cur.glAccountingBasis(), cur.defaultCashGlFund11(), cur.defaultCashGlFund29(),
                cur.defaultArGlFund11(), cur.defaultArGlFund29(), cur.defaultGatewayFeeGl(),
                cur.drawerVarianceTolerance(), cur.defaultOpeningFloat(), new BigDecimal("25.00"),
                cur.highBalanceThreshold(), cur.overdueDaysThreshold(), cur.allowPortalPartialPayments(),
                cur.neutralWaiverLabel(), new BigDecimal("300.00"), new BigDecimal("350.00"), new BigDecimal("500.00")));

        long athCat = ledger.createCatalogItem(ds, bookkeeper, new SaveCatalogItemRequest(
                schoolA, "ATH-SOC", "Varsity Soccer Fee", "athletics", new BigDecimal("175.00"),
                null, null, true, new BigDecimal("100.00"), new BigDecimal("50.00"),
                "11", "0293", "0181", "000", "0000", null, "Extracurricular pay-to-participate"));
        long seasonId = ledger.createAthleticSeason(ds, athleticDirector, new CreateAthleticSeasonRequest(
                schoolA, "fall", "Fall 2026", LocalDate.of(2026, 8, 15), LocalDate.of(2026, 11, 15),
                LocalDate.of(2026, 9, 15), null));
        long progId = ledger.createAthleticProgram(ds, athleticDirector, new CreateAthleticProgramRequest(
                seasonId, schoolA, "Soccer", "varsity", athCat, null, true));

        // Ensure siblings have no leftover active waivers from earlier test methods (test-order independence).
        jdbc.sql("UPDATE dbo.fee_waiver_entitlements SET active = 0 WHERE student_id IN (?, ?, ?)")
                .params(sibling1, sibling2, sibling3).update();

        // 3 siblings in same household under $350 season cap -> $175, $175, $0 net!
        EnrollAthleteResult r1 = ledger.enrollAthlete(ds, athleticDirector, progId, sibling1);
        EnrollAthleteResult r2 = ledger.enrollAthlete(ds, athleticDirector, progId, sibling2);
        EnrollAthleteResult r3 = ledger.enrollAthlete(ds, athleticDirector, progId, sibling3);
        // 4th student has active Tier-A confidential entitlement (from waiver test or grant fresh).
        waiverCipher.grantEntitlement(ds, "fees-a", districtAdmin, new CreateWaiverEntitlementRequest(
                waivedStudent, "tier_a_full", "district_waiver_program", LocalDate.now().minusDays(1), null, "Confidential"));
        EnrollAthleteResult rWaived = ledger.enrollAthlete(ds, athleticDirector, progId, waivedStudent);

        assertThat(r1.billableBalance()).isEqualByComparingTo("175.00");
        assertThat(r2.billableBalance()).isEqualByComparingTo("175.00");
        assertThat(r3.familyCapAdjustment()).isEqualByComparingTo("175.00");
        assertThat(r3.billableBalance()).isEqualByComparingTo("0.00");
        assertThat(r3.clearedImmediately()).isTrue();
        assertThat(rWaived.billableBalance()).isEqualByComparingTo("0.00");
        assertThat(rWaived.clearedImmediately()).isTrue();

        // Stigma-free athletic_clearance_v shows capped & waived students identically as 'cleared' with zero money columns!
        SisQueryRunner runner = new SisQueryRunner();
        var clrResult = runner.queryAsUser(tenant, athleticDirector,
                "SELECT student_id, clearance_status FROM reporting_fees.athletic_clearance_v ORDER BY student_id",
                Duration.ofSeconds(5));
        assertThat(clrResult.columns()).doesNotContain("assessed_amount", "remaining_balance", "waived_amount", "waiver_tier");
        assertThat(clrResult.rows()).hasSize(4);

        // Library fine + 1-click Item Returned reversal
        long libCat = ledger.createCatalogItem(ds, bookkeeper, new SaveCatalogItemRequest(
                schoolA, "LIB-LOST", "Lost Library Book", "library_textbook", new BigDecimal("22.50"),
                null, null, false, new BigDecimal("0.00"), new BigDecimal("0.00"),
                "11", "0110", "0199", "000", "0000", null, "Lost district property replacement"));
        AssessChargeResult libRes = ledger.assessCharge(ds, bookkeeper, new AssessChargeRequest(
                sibling2, libCat, null, null, null, null, null, null, "ISBN-9780140449136", "lib-1", false));
        ledger.markLibraryItemReturned(ds, bookkeeper, libRes.obligationId());
        assertThat(ledger.listStudentObligations(ds, bookkeeper, sibling2, true))
                .noneMatch(o -> o.id() == libRes.obligationId());

        // Device Protection Plan tiered deductible (Incident #1 = $0, Incident #2 = $25)
        long protCat = ledger.createCatalogItem(ds, bookkeeper, new SaveCatalogItemRequest(
                schoolA, "DEV-PROT", "Annual Device Protection Plan", "device_protection", new BigDecimal("20.00"),
                null, null, false, new BigDecimal("0.00"), new BigDecimal("0.00"),
                "11", "0110", "0199", "000", "0000", null, "Optional device protection"));
        long dmgCat = ledger.createCatalogItem(ds, bookkeeper, new SaveCatalogItemRequest(
                schoolA, "DEV-SCRN", "Chromebook Cracked Screen", "device_damage", new BigDecimal("65.00"),
                null, null, false, new BigDecimal("0.00"), new BigDecimal("0.00"),
                "11", "0110", "0199", "000", "0000", null, "Device damage repair"));
        AssessChargeResult protOb = ledger.assessCharge(ds, bookkeeper, new AssessChargeRequest(
                sibling3, protCat, null, null, null, null, null, "CB-1001", null, "prot-s3", false));
        // Mark protection plan paid via quick drawer payment so deductible activates
        BlindOpenDrawer tmpDrw = cashier.openDrawer(ds, bookkeeper, new OpenDrawerRequest(schoolA, "Prot Test #1", new BigDecimal("50.00")));
        cashier.collectPayment(ds, bookkeeper, new CollectPaymentRequest(
                tmpDrw.id(), "Priya Patel", null, null,
                List.of(new ObligationPaymentLine(protOb.obligationId(), new BigDecimal("20.00"))),
                List.of(new TenderEntry("cash", new BigDecimal("20.00"), new BigDecimal("20.00"), null, null, null))));
        cashier.submitBlindCloseout(ds, bookkeeper, tmpDrw.id(), new BlindCountSubmission(
                0, 1, 1, 0, 0, 0, 0, 0, 0, 0, 0, FeeModels.ZERO, FeeModels.ZERO, null));

        AssessChargeResult inc1 = ledger.assessCharge(ds, bookkeeper, new AssessChargeRequest(
                sibling3, dmgCat, null, null, null, null, null, "CB-1001", null, "dmg-s3-1", false));
        AssessChargeResult inc2 = ledger.assessCharge(ds, bookkeeper, new AssessChargeRequest(
                sibling3, dmgCat, null, null, null, null, null, "CB-1001", null, "dmg-s3-2", false));
        assertThat(inc1.remainingBalance()).isEqualByComparingTo("0.00");
        assertThat(inc2.remainingBalance()).isEqualByComparingTo("25.00");
    }

    @Test
    void cashierSiblingCheckoutNsfBlindDrawerDualControlGlExportPdfsPortalAndTodos() throws Exception {
        // Fund 11 & Fund 29 catalog items
        long f11Cat = ledger.createCatalogItem(ds, bookkeeper, new SaveCatalogItemRequest(
                schoolA, "AP-EXAM", "AP Exam Registration", "ap_ib_exam", new BigDecimal("98.00"),
                null, null, false, new BigDecimal("100.00"), new BigDecimal("50.00"),
                "11", "0110", "0199", "000", "0000", null, "Optional AP exam"));
        long f29Cat = ledger.createCatalogItem(ds, bookkeeper, new SaveCatalogItemRequest(
                schoolA, "CLUB-YB", "Yearbook Club Activity", "activity_club", new BigDecimal("45.00"),
                null, null, false, new BigDecimal("100.00"), new BigDecimal("50.00"),
                "29", "0296", "0179", "000", "0000", null, "GASB 84 Fund 29 student activity"));

        AssessChargeResult obS1 = ledger.assessCharge(ds, bookkeeper, new AssessChargeRequest(
                sibling1, f11Cat, null, null, LocalDate.now().minusDays(35), null, null, null, null, "ap-s1", false));
        AssessChargeResult obS2 = ledger.assessCharge(ds, bookkeeper, new AssessChargeRequest(
                sibling2, f29Cat, null, null, LocalDate.now().plusDays(10), null, null, null, null, "yb-s2", false));

        // Open drawer and collect combined multi-sibling split-tender payment ($43 cash + $100 check #4102 = $143)
        BlindOpenDrawer drawer = cashier.openDrawer(ds, bookkeeper, new OpenDrawerRequest(schoolA, "Main Desk #1", new BigDecimal("50.00")));
        ReceiptDetail rcpt = cashier.collectPayment(ds, bookkeeper, new CollectPaymentRequest(
                drawer.id(), "Priya Patel", null, "Combined family checkout",
                List.of(
                        new ObligationPaymentLine(obS1.obligationId(), new BigDecimal("98.00")),
                        new ObligationPaymentLine(obS2.obligationId(), new BigDecimal("45.00"))),
                List.of(
                        new TenderEntry("cash", new BigDecimal("43.00"), new BigDecimal("50.00"), null, null, null),
                        new TenderEntry("check", new BigDecimal("100.00"), null, null, "4102", null))));

        assertThat(rcpt.header().receiptNumber()).startsWith("RCPT-");
        assertThat(rcpt.header().totalAmount()).isEqualByComparingTo("143.00");
        assertThat(rcpt.lines()).hasSize(2);
        assertThat(ledger.verifyAccountReconciliation(ds, sibling1)).isTrue();
        assertThat(ledger.verifyAccountReconciliation(ds, sibling2)).isTrue();

        // Render Receipt PDF (original) and second render (REPRINT watermark!) + Statement PDF
        byte[] rcptPdf1 = pdfService.renderReceiptPdf(ds, bookkeeper, "Alder Ridge Schools", rcpt.header().id(), true);
        assertThat(new String(rcptPdf1, 0, 5, StandardCharsets.ISO_8859_1)).isEqualTo("%PDF-");
        var rcptDoc2 = pdfService.buildReceiptDocument(ds, bookkeeper, "Alder Ridge Schools", rcpt.header().id(), true);
        assertThat(rcptDoc2.title()).contains("REPRINT");
        byte[] stmtPdf = pdfService.renderStatementPdf(ds, bookkeeper, "Alder Ridge Schools", sibling1);
        assertThat(new String(stmtPdf, 0, 5, StandardCharsets.ISO_8859_1)).isEqualTo("%PDF-");

        // Blind closeout: intentional $2.00 cash shortage ($91 counted vs $50+$43=$93 expected) -> submitted_variance!
        DrawerCloseoutDetail closed = cashier.submitBlindCloseout(ds, bookkeeper, drawer.id(), new BlindCountSubmission(
                0, 1, 2, 0, 0, 1, 0, 0, 0, 0, // $50 + $40 + $1 = $91.00
                1, new BigDecimal("100.00"), FeeModels.ZERO, null));
        assertThat(closed.status()).isEqualTo("submitted_variance");
        assertThat(closed.expectedCash()).isEqualByComparingTo("93.00");
        assertThat(closed.cashVariance()).isEqualByComparingTo("-2.00");
        assertThat(closed.fundSplit().get("11")).isEqualByComparingTo("98.00");
        assertThat(closed.fundSplit().get("29")).isEqualByComparingTo("45.00");

        // Dual-control check: same cashier CANNOT verify their own drawer (Java + SQL CHECK)!
        cashier.saveVarianceExplanation(ds, bookkeeper, drawer.id(), "Miscounted two $1 bills during rush.");
        assertThatThrownBy(() -> cashier.verifyDrawer(ds, bookkeeper, drawer.id(),
                new VerifyDrawerRequest("BAG-001", LocalDate.now())))
                .isInstanceOf(SecurityException.class);
        assertThatThrownBy(() -> jdbc.sql("UPDATE dbo.fee_cash_drawers SET verified_by_user_id = cashier_user_id WHERE id = ?")
                .param(drawer.id()).update())
                .isInstanceOf(RuntimeException.class);

        // Second person (schoolAdmin) verifies cleanly & renders Bank Deposit Slip PDF!
        DrawerCloseoutDetail verified = cashier.verifyDrawer(ds, schoolAdmin, drawer.id(),
                new VerifyDrawerRequest("BAG-001", LocalDate.now()));
        assertThat(verified.status()).isEqualTo("verified");
        byte[] slipPdf = pdfService.renderDepositSlipPdf(ds, schoolAdmin, "Alder Ridge Schools", drawer.id());
        assertThat(new String(slipPdf, 0, 5, StandardCharsets.ISO_8859_1)).isEqualTo("%PDF-");

        // Atomic NSF check reversal restores BOTH siblings' obligations & flags check_payment_blocked!
        NsfReversalResult nsf = cashier.reverseReceipt(ds, bookkeeper, rcpt.header().id(), true, true, true, "NSF check 4102");
        assertThat(nsf.reversedTransactionCount()).isEqualTo(2);
        assertThat(nsf.reversedTotal()).isEqualByComparingTo("143.00");
        assertThat(nsf.checkBlockedApplied()).isTrue();
        assertThat(ledger.verifyAccountReconciliation(ds, sibling1)).isTrue();
        assertThat(ledger.verifyAccountReconciliation(ds, sibling2)).isTrue();

        // Watermarked MPSAM GL export: balanced debits == credits, and second export finds 0 unexported lines!
        GlExportResult glBatch = glExport.exportUnexportedBatch(ds, pupilAccountant, schoolA,
                LocalDate.now().minusDays(1), LocalDate.now().plusDays(1), "mpsam-standard-v1");
        assertThat(glBatch.batch().totalDebits()).isEqualByComparingTo(glBatch.batch().totalCredits());
        assertThat(new String(glBatch.csvBytes(), StandardCharsets.UTF_8)).contains("Fund,Function,Object");
        assertThatThrownBy(() -> glExport.exportUnexportedBatch(ds, pupilAccountant, schoolA,
                LocalDate.now().minusDays(1), LocalDate.now().plusDays(1), "mpsam-standard-v1"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("No unexported GL journal lines");

        // FERPA Age-18 read-only Portal balance summary!
        ledger.assessCharge(ds, bookkeeper, new AssessChargeRequest(
                adultStudent, f11Cat, null, null, null, null, null, null, null, "ap-adult", false));
        PortalStudentFeeSummary guardianBlocked = ledger.loadPortalStudentFeeSummary(ds, adultGuardianUser, adultStudent);
        assertThat(guardianBlocked.allowed()).isFalse();
        assertThat(guardianBlocked.accessStatus()).isEqualTo(AccessStatus.AGE_18_CONSENT_REQUIRED.name());
        PortalHouseholdFeeSummary guardianHome = ledger.loadPortalHouseholdFeeSummary(ds, adultGuardianUser);
        assertThat(guardianHome.excludedAge18Count()).isEqualTo(1);
        assertThat(guardianHome.students()).isEmpty();

        // Adult student CAN view their own balance in Student Portal!
        PortalStudentFeeSummary selfView = ledger.loadPortalStudentFeeSummary(ds, adultStudentUser, adultStudent);
        assertThat(selfView.allowed()).isTrue();
        assertThat(selfView.currentBalance()).isEqualByComparingTo("98.00");

        // Smart Home To-Dos (FeesTodoProvider) & module kill-switch!
        waiverCipher.submitWaiverRequest(ds, "fees-a", schoolAdmin, new CreateWaiverRequest(
                sibling1, "front_desk", List.of(), "Family requested temporary reduction."));
        // Backdate submitted_at 6 days to trigger CRITICAL pending waiver todo, and open a prior-day drawer.
        jdbc.sql("UPDATE dbo.fee_waiver_requests SET submitted_at = DATEADD(DAY, -6, SYSUTCDATETIME())").update();
        BlindOpenDrawer oldDrw = cashier.openDrawer(ds, bookkeeper, new OpenDrawerRequest(schoolA, "Old Drawer #2", new BigDecimal("50.00")));
        jdbc.sql("UPDATE dbo.fee_cash_drawers SET business_date = DATEADD(DAY, -2, CAST(SYSUTCDATETIME() AS DATE)) WHERE id = ?")
                .param(oldDrw.id()).update();

        HomeReach adminReach = new HomeReachService(new StudentScopeService()).reachOf(ds, schoolAdmin);
        FeesTodoProvider todoProvider = new FeesTodoProvider(Clock.system(ZoneOffset.UTC), ZoneOffset.UTC);
        List<TodoItem> todos = todoProvider.evaluate(ds, adminReach, LocalDate.now());
        assertThat(todos).extracting(TodoItem::ruleId)
                .contains(FeesTodoProvider.RULE_UNCLOSED_DRAWERS, FeesTodoProvider.RULE_WAIVERS_PENDING, FeesTodoProvider.RULE_HIGH_BALANCES);
        // Zero student names in To-Do titles or descriptions!
        assertThat(todos).allSatisfy(item -> {
            assertThat(item.title()).doesNotContain("Patel").doesNotContain("Maya");
            assertThat(item.description()).doesNotContain("Patel").doesNotContain("Maya");
        });

        // Module kill-switch (fees = 0) disables Todos & returns 0 rows from reporting_fees.* views!
        jdbc.sql("UPDATE dbo.district_modules SET enabled = 0 WHERE module_key = N'fees'").update();
        try {
            assertThat(todoProvider.evaluate(ds, adminReach, LocalDate.now())).isEmpty();
            assertThat(access.deskAccessFor(ds, bookkeeper).moduleEnabled()).isFalse();
            assertThat(new SisQueryRunner().queryAsUser(tenant, bookkeeper,
                    "SELECT student_id FROM reporting_fees.student_balances_v", Duration.ofSeconds(5)).rows()).isEmpty();
        } finally {
            jdbc.sql("UPDATE dbo.district_modules SET enabled = 1 WHERE module_key = N'fees'").update();
        }
    }

    // ---- Helpers ---------------------------------------------------------------------------------------

    private void assertSqlError51020(String sql) {
        assertThatThrownBy(() -> jdbc.sql(sql).update())
                .hasRootCauseInstanceOf(SQLException.class)
                .satisfies(ex -> {
                    Throwable cur = ex;
                    int code = -1;
                    while (cur != null) {
                        if (cur instanceof SQLException sqlEx) {
                            code = sqlEx.getErrorCode();
                            break;
                        }
                        cur = cur.getCause();
                    }
                    assertThat(code).isEqualTo(51020);
                });
    }

    private int countRowsAsSisQuery(long userId, boolean aiMode, String sql) throws SQLException {
        try (Connection c = ds.getConnection()) {
            try (PreparedStatement ps = c.prepareStatement("EXECUTE AS USER = N'sis_query'")) {
                ps.execute();
            }
            try (CallableStatement cs = c.prepareCall("EXEC sys.sp_set_session_context @key = N'sis_user_id', @value = ?, @read_only = 0")) {
                cs.setString(1, Long.toString(userId));
                cs.execute();
            }
            if (aiMode) {
                try (CallableStatement cs = c.prepareCall("EXEC sys.sp_set_session_context @key = N'sis_ai_mode', @value = N'1', @read_only = 0")) {
                    cs.execute();
                }
            }
            try (PreparedStatement ps = c.prepareStatement(sql); ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getInt(1);
            } finally {
                try (PreparedStatement rev = c.prepareStatement("REVERT")) {
                    rev.execute();
                }
            }
        }
    }

    private static long insertStudent(String sisId, String first, String last, String grade, String dob) {
        long sid = insert("INSERT INTO dbo.students (school_id, sis_id, uic, state_student_id, first_name, last_name, birth_date, grade_level, status) VALUES ("
                + schoolA + ", N'" + sisId + "', N'99500" + sisId.substring(4) + "', N'99500" + sisId.substring(4)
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
