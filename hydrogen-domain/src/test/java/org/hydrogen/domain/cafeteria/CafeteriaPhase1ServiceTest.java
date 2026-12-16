package org.hydrogen.domain.cafeteria;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.zaxxer.hikari.HikariDataSource;
import java.nio.charset.StandardCharsets;
import java.sql.CallableStatement;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.Set;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.migration.HydrogenMigrator;
import org.hydrogen.db.query.SisQueryRunner;
import org.hydrogen.db.test.SharedSqlServer;
import org.hydrogen.documents.PdfDocumentRenderer;
import org.hydrogen.domain.cafeteria.CafeteriaModels.*;
import org.hydrogen.domain.portals.PortalAccessService;
import org.hydrogen.domain.roles.RoleRepository;
import org.hydrogen.domain.roles.RoleService;
import org.hydrogen.domain.roles.StudentScopeService;
import org.hydrogen.dr.crypto.DistrictEnvelopeCipher;
import org.hydrogen.dr.crypto.EnvelopeCryptoException;
import org.hydrogen.dr.crypto.KeyEncryptionKey;
import org.hydrogen.dr.crypto.KeyRing;
import org.hydrogen.spi.cafeteria.ChildNutritionCompliancePack;
import org.hydrogen.state.mi.cafeteria.MichiganChildNutritionPack;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Live SQL Server integration proof for Cafeteria POS &amp; Child Nutrition Phase 1 ({@code V026} + {@code V027}):
 * <ul>
 *   <li>Post-V026 RBAC catalog (16 cafeteria permissions, 3 roles {@code food_service_director},
 *       {@code cafeteria_manager}, {@code cafeteria_cashier}) &amp; anti-privilege-escalation guard;</li>
 *   <li>Append-only {@code THROW 51020} trigger on {@code dbo.cafeteria_ledger_transactions};</li>
 *   <li>Tier-3 AES-256-GCM encryption via {@link CafeteriaEligibilityCipherService}, SHA-256-only audit triggers,
 *       and AAD tamper rejection ({@link EnvelopeCryptoException});</li>
 *   <li>Strict USDA 7 CFR 245.6 isolation across {@code reporting_cafeteria.*} and
 *       {@code restricted.cafeteria_eligibility_v}, including fail-closed {@code sis_ai_mode = 1} firewall
 *       and {@code n < 10} CEP suppression for non-Tier-3 viewers;</li>
 *   <li>Direct Certification CSV import + fuzzy near-match review + automatic {@code household_members}
 *       sibling extension (without downgrading higher-precedence records);</li>
 *   <li>Household FRL / Michigan EBF application review, 30-operating-day carryover rollover &amp; Day-31 expiration,
 *       3% Federal Verification draw + FNS-742 summary, CEP {@code ISP x 1.6} grouping simulation, Fund 25
 *       {@code eligibility_only} mode switch, zero-egress Determination Notice PDF, MSDS live contract,
 *       and zero-overt-identification Parent Portal Meal Benefits card.</li>
 * </ul>
 */
class CafeteriaPhase1ServiceTest {

    private static final ZoneId DETROIT = ZoneId.of("America/Detroit");

    private static String dbName;
    private static TenantDescriptor tenant;
    private static HikariDataSource ds;
    private static JdbcClient jdbc;

    private static CafeteriaAccessService access;
    private static CafeteriaEligibilityCipherService cipherService;
    private static CafeteriaEligibilityService eligibility;
    private static CafeteriaCepService cepService;

    private static long schoolA;
    private static long schoolB;
    private static long yearPrior;
    private static long yearCurrent;

    private static long director;
    private static long manager;
    private static long cashier;
    private static long schoolAdmin;
    private static long districtAdmin;
    private static long pupilAccountant;
    private static long teacher;
    private static long guardianUser;

    private static long studentSnap;
    private static long studentSibling;
    private static long studentNearMatch;
    private static long studentAppChild;
    private static long studentCarryover;

    @BeforeAll
    static void setUp() {
        dbName = SharedSqlServer.createDatabase("caf_p1");
        tenant = new TenantDescriptor(
                "caf-a", "Oakridge Cafeteria District", Set.of("caf-a.test"),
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

        access = new CafeteriaAccessService(new StudentScopeService());
        DistrictEnvelopeCipher cipher = new DistrictEnvelopeCipher(KeyRing.of(KeyEncryptionKey.generate("kek-v1")));
        cipherService = new CafeteriaEligibilityCipherService(cipher);
        MichiganChildNutritionPack pack = new MichiganChildNutritionPack();
        Clock fixedClock = Clock.fixed(Instant.parse("2026-10-05T14:00:00Z"), DETROIT);
        eligibility = new CafeteriaEligibilityService(
                access, cipherService, pack, new PdfDocumentRenderer(), new PortalAccessService(), fixedClock, DETROIT);
        cepService = new CafeteriaCepService(access, pack);

        long district = insert("INSERT INTO dbo.districts (slug, name) VALUES (N'caf-a', N'Oakridge Cafeteria District')", "districts");
        schoolA = insert("INSERT INTO dbo.schools (district_id, name, state_school_code) VALUES ("
                + district + ", N'Oakridge Elementary', N'04111')", "schools");
        schoolB = insert("INSERT INTO dbo.schools (district_id, name, state_school_code) VALUES ("
                + district + ", N'Pine Middle School', N'04112')", "schools");

        yearPrior = insert("INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) "
                + "VALUES (N'2025-26', '2025-08-25', '2026-06-12', 0)", "school_years");
        yearCurrent = insert("INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) "
                + "VALUES (N'2026-27', '2026-08-31', '2027-06-11', 1)", "school_years");

        director = userWithRole("director@caf.test", "food_service_director", null);
        manager = userWithRole("manager@caf.test", "cafeteria_manager", null);
        cashier = userWithRole("cashier@caf.test", "cafeteria_cashier", schoolA);
        schoolAdmin = userWithRole("sadmin@caf.test", "school_admin", schoolA);
        districtAdmin = userWithRole("dadmin@caf.test", "district_admin", null);
        pupilAccountant = userWithRole("pa@caf.test", "pupil_accountant", null);
        teacher = userWithRole("teacher@caf.test", "teacher", schoolA);

        studentSnap = studentAt(schoolA, yearCurrent, "C-1001", "9960100001", "Maya", "Patel", "03", LocalDate.of(2017, 5, 10));
        studentSibling = studentAt(schoolB, yearCurrent, "C-1002", "9960100002", "Leo", "Patel", "06", LocalDate.of(2014, 9, 12));
        studentNearMatch = studentAt(schoolA, yearCurrent, "C-1003", "9960100003", "Noah", "Rivera", "04", LocalDate.of(2016, 3, 22));
        studentAppChild = studentAt(schoolA, yearCurrent, "C-1004", "9960100004", "Aaliyah", "Hassan", "02", LocalDate.of(2018, 7, 14));
        studentCarryover = studentAt(schoolA, yearCurrent, "C-1005", "9960100005", "Liam", "Brooks", "05", LocalDate.of(2015, 11, 2));

        // Link studentSnap and studentSibling in one household for USDA sibling extension.
        long hhPatel = insert("INSERT INTO dbo.households (street_line_1, city, state_code, postal_code) "
                + "VALUES (N'120 Maple Ave', N'Detroit', N'MI', N'48201')", "households");
        jdbc.sql("INSERT INTO dbo.household_members (household_id, student_id) VALUES (?, ?)")
                .params(hhPatel, studentSnap).update();
        jdbc.sql("INSERT INTO dbo.household_members (household_id, student_id) VALUES (?, ?)")
                .params(hhPatel, studentSibling).update();

        // Guardian portal user linked to studentAppChild.
        guardianUser = insert("INSERT INTO dbo.users (email, display_name, status) VALUES (N'parent@caf.test', N'Samira Hassan', N'active')", "users");
        long guardianId = insert("INSERT INTO dbo.guardians (user_id, first_name, last_name, email) VALUES ("
                + guardianUser + ", N'Samira', N'Hassan', N'parent@caf.test')", "guardians");
        jdbc.sql("INSERT INTO dbo.student_guardians (student_id, guardian_id, relationship, educational_rights, lives_with, flags_json) "
                        + "VALUES (?, ?, N'Mother', 1, 1, N'[]')")
                .params(studentAppChild, guardianId).update();
    }

    @AfterAll
    static void tearDown() {
        if (ds != null) {
            ds.close();
        }
        SharedSqlServer.dropDatabaseQuietly(dbName);
    }

    @Test
    void postV026CatalogAndAppendOnlyLedgerGuard() {
        int totalPerms = jdbc.sql("SELECT COUNT(*) FROM dbo.permissions").query(Integer.class).single();
        int builtInRoles = jdbc.sql("SELECT COUNT(*) FROM dbo.roles WHERE built_in = 1").query(Integer.class).single();
        int cafPerms = jdbc.sql("SELECT COUNT(*) FROM dbo.permissions WHERE permission_key LIKE N'cafeteria.%' OR permission_key LIKE N'todos.cafeteria_%'")
                .query(Integer.class).single();
        int cafRoles = jdbc.sql("SELECT COUNT(*) FROM dbo.roles WHERE role_key IN (N'food_service_director', N'cafeteria_manager', N'cafeteria_cashier')")
                .query(Integer.class).single();

        assertThat(totalPerms).isGreaterThanOrEqualTo(77);
        assertThat(builtInRoles).isGreaterThanOrEqualTo(15);
        assertThat(cafPerms).isEqualTo(17);
        assertThat(cafRoles).isEqualTo(3);

        // School admin cannot self-assign Tier-3 food_service_director role.
        RoleService roleService = new RoleService(new RoleRepository());
        long dirRoleId = jdbc.sql("SELECT id FROM dbo.roles WHERE role_key = N'food_service_director'").query(Long.class).single();
        assertThatThrownBy(() -> roleService.assignRole(ds, schoolAdmin, teacher, dirRoleId, schoolA))
                .isInstanceOf(RuntimeException.class);

        // Append-only THROW 51020 on dbo.cafeteria_ledger_transactions!
        long acctId = insert("INSERT INTO dbo.cafeteria_accounts (account_type, student_id, balance_cents, balance_dollars) "
                + "VALUES (N'student', " + studentSnap + ", 1000, 10.00)", "cafeteria_accounts");
        long txnId = insert("INSERT INTO dbo.cafeteria_ledger_transactions "
                + "(account_id, entry_type, amount_cents, amount_dollars, balance_after_cents, balance_after_dollars) "
                + "VALUES (" + acctId + ", N'deposit_cash', 1000, 10.00, 1000, 10.00)", "cafeteria_ledger_transactions");
        assertThatThrownBy(() -> jdbc.sql("UPDATE dbo.cafeteria_ledger_transactions SET amount_cents = 9999 WHERE id = ?")
                .param(txnId).update())
                .hasRootCauseInstanceOf(SQLException.class)
                .hasMessageContaining("append-only");
        assertThatThrownBy(() -> jdbc.sql("DELETE FROM dbo.cafeteria_ledger_transactions WHERE id = ?")
                .param(txnId).update())
                .hasRootCauseInstanceOf(SQLException.class)
                .hasMessageContaining("append-only");
    }

    @Test
    void endToEndDirectCertSiblingExtensionApplicationsCarryoverVerificationCepAndIsolation() throws Exception {
        // 1. Direct Certification CSV import: exact UIC for studentSnap (+ auto sibling extension to studentSibling!)
        //    and near-match for studentNearMatch (wrong UIC, matching name + DOB).
        String csv = """
                uic,last_name,first_name,birth_date,program_code,case_number
                9960100001,Patel,Maya,2017-05-10,snap,MI-SNAP-88412
                0000000000,Rivera,Noah,2016-03-22,tanf,MI-TANF-77210
                9999999999,Unknown,Child,2015-01-01,snap,MI-SNAP-00001
                """;
        DirectCertImportResult dcRes = eligibility.importDirectCertCsv(
                ds, "caf-a", director, "boy", "cepi-fall-2026.csv", csv.getBytes(StandardCharsets.UTF_8));
        assertThat(dcRes.exactMatches()).isEqualTo(1);
        assertThat(dcRes.nearMatches()).isEqualTo(1);
        assertThat(dcRes.unmatchedCount()).isEqualTo(1);
        assertThat(dcRes.siblingExtensionsApplied()).isEqualTo(1);

        // Verify case number is encrypted at rest and audit trigger recorded SHA-256 ONLY.
        List<String> storedCases = jdbc.sql("SELECT case_number_ciphertext FROM dbo.cafeteria_direct_cert_rows WHERE case_number_ciphertext IS NOT NULL")
                .query(String.class).list();
        assertThat(storedCases).isNotEmpty().allSatisfy(c -> assertThat(c).doesNotContain("MI-SNAP-88412").doesNotContain("MI-TANF-77210"));
        assertThat(jdbc.sql("SELECT column_name FROM dbo.record_changes WHERE table_name = N'cafeteria_direct_cert_rows'")
                .query(String.class).list()).contains("case_number_ciphertext_sha256");

        // Confirm near-match for studentNearMatch.
        DirectCertPageView dcPage = eligibility.loadDirectCertPage(ds, director);
        assertThat(dcPage.pendingNearMatches()).hasSize(1);
        eligibility.resolveNearMatch(ds, director, dcPage.pendingNearMatches().getFirst().rowId(), true);

        // MSDS live contract reports Maya, Leo (extended sibling), and Noah as EconomicallyDisadvantaged!
        assertThat(eligibility.isEconomicallyDisadvantaged(ds, studentSnap, yearCurrent)).isTrue();
        assertThat(eligibility.isEconomicallyDisadvantaged(ds, studentSibling, yearCurrent)).isTrue();
        assertThat(eligibility.isEconomicallyDisadvantaged(ds, studentNearMatch, yearCurrent)).isTrue();

        // 2. Household Application submission (encrypted payload), decryption by Tier-3, approval & PDF notice.
        long appId = eligibility.submitApplication(ds, "caf-a", director, new SubmitApplicationRequest(
                yearCurrent, "nslp_frl", null, "Hassan Household", "paper_desk", "en", 4,
                List.of(studentAppChild), "Samira Hassan", "4321", null, null,
                List.of("Samira Hassan"),
                List.of(new IncomeLine("Samira Hassan", 350_000, ChildNutritionCompliancePack.FREQ_MONTHLY)),
                "Confidential family income note"));

        String storedAppCipher = jdbc.sql("SELECT sensitive_payload_ciphertext FROM dbo.cafeteria_applications WHERE id = ?")
                .param(appId).query(String.class).single();
        assertThat(storedAppCipher).doesNotContain("4321").doesNotContain("Confidential family income note");
        assertThat(jdbc.sql("SELECT column_name FROM dbo.record_changes WHERE table_name = N'cafeteria_applications' AND record_id = ?")
                .param(appId).query(String.class).list()).contains("sensitive_payload_ciphertext_sha256");

        // AAD tamper rejection: decrypting with wrong application number fails with EnvelopeCryptoException!
        assertThatThrownBy(() -> cipherService.decrypt("caf-a", yearCurrent,
                CafeteriaEligibilityCipherService.KIND_APPLICATION, "APP-TAMPERED", storedAppCipher))
                .isInstanceOf(EnvelopeCryptoException.class);

        // Cashier, school_admin, district_admin, teacher are DENIED Tier-3 application details!
        assertThatThrownBy(() -> eligibility.loadApplicationDetail(ds, "caf-a", cashier, appId))
                .isInstanceOf(SecurityException.class);
        assertThatThrownBy(() -> eligibility.loadApplicationDetail(ds, "caf-a", schoolAdmin, appId))
                .isInstanceOf(SecurityException.class);
        assertThatThrownBy(() -> eligibility.loadApplicationDetail(ds, "caf-a", districtAdmin, appId))
                .isInstanceOf(SecurityException.class);
        assertThatThrownBy(() -> eligibility.loadApplicationDetail(ds, "caf-a", teacher, appId))
                .isInstanceOf(SecurityException.class);

        // Director reviews & approves application; zero-egress Determination Notice PDF starts with %PDF-.
        ApplicationDetail detail = eligibility.loadApplicationDetail(ds, "caf-a", director, appId);
        assertThat(detail.decryptedPayload().lastFourSsn()).isEqualTo("4321");
        eligibility.reviewApplication(ds, director, appId, new ReviewApplicationRequest("approved_free", "Verified complete"));
        byte[] pdf = eligibility.renderApplicationDeterminationNoticePdf(ds, director, "Oakridge Cafeteria District", appId);
        assertThat(new String(pdf, 0, 5, StandardCharsets.US_ASCII)).isEqualTo("%PDF-");

        // 3. Parent Portal Meal Benefits Card: ZERO overt identification ("Free"/"Reduced"/"Paid" absent from card!).
        PortalMealBenefitsCard portalCard = eligibility.loadPortalMealBenefitsCard(ds, guardianUser, studentAppChild);
        assertThat(portalCard.statusCode()).isEqualTo("decision_ready");
        assertThat(portalCard.statusLabel()).isEqualTo("Decision ready");
        assertThat(portalCard.canDownloadNoticePdf()).isTrue();
        assertThat(portalCard.statusLabel().toLowerCase()).doesNotContain("free").doesNotContain("reduced").doesNotContain("paid");
        byte[] portalPdf = eligibility.renderPortalDeterminationNoticePdf(ds, guardianUser, "Oakridge Cafeteria District", studentAppChild);
        assertThat(new String(portalPdf, 0, 5, StandardCharsets.US_ASCII)).isEqualTo("%PDF-");

        // 4. 30-Operating-Day Carryover rollover & Day-31 expiration.
        jdbc.sql("""
                        INSERT INTO dbo.cafeteria_student_eligibility
                            (student_id, school_year_id, eligibility_status, basis_code, effective_from, active)
                        VALUES (?, ?, N'free', N'app_income', '2025-09-01', 1)
                        """).params(studentCarryover, yearPrior).update();
        int rolled = eligibility.runCarryoverRollover(ds, director, yearPrior, yearCurrent);
        assertThat(rolled).isEqualTo(1);
        CarryoverDashboard carryDash = eligibility.loadCarryoverMonitor(ds, director, LocalDate.of(2026, 10, 6));
        assertThat(carryDash.onCarryoverCount()).isEqualTo(1);
        int expired = eligibility.expireElapsedCarryovers(ds, director, LocalDate.of(2026, 11, 1));
        assertThat(expired).isEqualTo(1);

        // 5. 3% Federal Verification draw (Oct 1 pool cutoff) + follow-up / 10-day adverse-notice gates + FNS-742 summary.
        // Backdate appId approval to Sep 25 (on or before Oct 1) and add a post-Oct-1 app that MUST be excluded.
        jdbc.sql("UPDATE dbo.cafeteria_applications SET reviewed_at = '2026-09-25 14:00:00' WHERE id = ?")
                .param(appId).update();
        long postOct1AppId = eligibility.submitApplication(ds, "caf-a", director, new SubmitApplicationRequest(
                yearCurrent, "nslp_frl", null, "Brooks Household", "paper_desk", "en", 4,
                List.of(studentCarryover), "Jordan Brooks", "1111", null, null,
                List.of("Jordan Brooks"),
                List.of(new IncomeLine("Jordan Brooks", 340_000, ChildNutritionCompliancePack.FREQ_MONTHLY)),
                "Submitted after Oct 1"));
        eligibility.reviewApplication(ds, director, postOct1AppId, new ReviewApplicationRequest("approved_free", "Oct 5 approval"));

        var verSample = eligibility.drawVerificationSample(
                ds, director, yearCurrent, ChildNutritionCompliancePack.VERIF_STANDARD_3PCT_ERROR_PRONE, 99L);
        assertThat(verSample.poolSize()).isEqualTo(1);
        assertThat(verSample.selectedCases()).hasSize(1);
        assertThat(verSample.selectedCases().getFirst().applicationId()).isEqualTo(appId);
        VerificationDashboard verDash = eligibility.loadVerificationDashboard(ds, director, yearCurrent);
        assertThat(verDash.sampleSize()).isEqualTo(1);
        long verCaseId = verDash.cases().getFirst().id();

        // P0-28: Cannot terminate for non-response without documented follow_up_contact_at (7 CFR 245.6a(f)(6)).
        assertThatThrownBy(() -> eligibility.resolveVerificationCase(
                ds, director, verCaseId, "no_response_to_paid", "Skipping follow-up"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("follow-up");

        // Record mandatory follow-up contact; still blocked from reducing/terminating without 10-day adverse notice!
        eligibility.recordVerificationFollowUp(ds, director, verCaseId, "Phone call & second letter sent");
        assertThatThrownBy(() -> eligibility.resolveVerificationCase(
                ds, director, verCaseId, "no_response_to_paid", "Skipping adverse notice"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("10 calendar days");

        // Adverse notice with <10 calendar days rejected!
        assertThatThrownBy(() -> eligibility.sendVerificationAdverseNotice(
                ds, director, verCaseId, LocalDate.of(2026, 10, 5), LocalDate.of(2026, 10, 12), "Too short"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("10 calendar days");

        // Valid 10-day adverse notice dated today still blocks premature termination before effective date!
        eligibility.sendVerificationAdverseNotice(
                ds, director, verCaseId, LocalDate.of(2026, 10, 5), LocalDate.of(2026, 10, 15), "10-day notice mailed");
        assertThatThrownBy(() -> eligibility.resolveVerificationCase(
                ds, director, verCaseId, "free_to_paid", "Premature reduction"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("2026-10-15");

        // Non-adverse completion (no_change) succeeds cleanly without waiting for adverse notice.
        eligibility.updateVerificationCase(ds, director, verCaseId, "completed", "no_change", "Pay stubs verified");
        Fns742Summary fns = eligibility.buildFns742Summary(ds, director, yearCurrent);
        assertThat(fns.verifiedNoChange()).isEqualTo(1);

        // P1-30: Direct Cert sibling upgrade upgrades a 'reduced' / 'carryover' sibling to 'free'!
        long siblingReduced = studentAt(schoolA, yearCurrent, "C-1006", "9960100006", "Zara", "Patel", "01", LocalDate.of(2019, 4, 4));
        long patelHh = jdbc.sql("SELECT household_id FROM dbo.household_members WHERE student_id = ?")
                .param(studentSnap).query(Long.class).single();
        jdbc.sql("INSERT INTO dbo.household_members (household_id, student_id) VALUES (?, ?)")
                .params(patelHh, siblingReduced).update();
        jdbc.sql("""
                INSERT INTO dbo.cafeteria_student_eligibility
                    (student_id, school_year_id, eligibility_status, basis_code, is_carryover, carryover_expires_on, effective_from, active)
                VALUES (?, ?, N'reduced', N'carryover', 1, '2026-10-15', '2026-08-31', 1)
                """).params(siblingReduced, yearCurrent).update();
        int upgradedSiblings = eligibility.applyPendingSiblingExtensions(ds, director);
        assertThat(upgradedSiblings).isGreaterThanOrEqualTo(1);
        String upgradedStatus = jdbc.sql("""
                SELECT eligibility_status FROM dbo.cafeteria_student_eligibility
                WHERE student_id = ? AND school_year_id = ? AND active = 1
                """).params(siblingReduced, yearCurrent).query(String.class).single();
        assertThat(upgradedStatus).isEqualTo("free");

        // 6. CEP ISP x 1.6 calculator: Tier-3 director sees exact counts; non-Tier-3 pupil_accountant gets n < 10 suppression!
        CepDashboard dirCep = cepService.loadCepDashboard(ds, director, yearCurrent);
        assertThat(dirCep.tier3Viewer()).isTrue();
        assertThat(dirCep.schools()).anyMatch(s -> s.schoolId() == schoolA && !s.suppressedSmallN() && s.identifiedStudents() == 3);

        CepDashboard paCep = cepService.loadCepDashboard(ds, pupilAccountant, yearCurrent);
        assertThat(paCep.tier3Viewer()).isFalse();
        assertThat(paCep.schools()).anyMatch(s -> s.schoolId() == schoolA && s.suppressedSmallN() && s.identifiedStudents() == null);

        // 7. Student Cafeteria Pivot: Tier-3 director sees confidential eligibility; cashier & schoolAdmin get null!
        StudentCafeteriaProfile dirProfile = eligibility.loadStudentCafeteriaProfile(ds, director, studentSnap);
        assertThat(dirProfile.confidentialEligibility()).isNotNull();
        assertThat(dirProfile.confidentialEligibility().eligibilityStatus()).isEqualTo("free");

        StudentCafeteriaProfile cashierProfile = eligibility.loadStudentCafeteriaProfile(ds, cashier, studentSnap);
        assertThat(cashierProfile.canViewOperational()).isTrue();
        assertThat(cashierProfile.canViewConfidential()).isFalse();
        assertThat(cashierProfile.confidentialEligibility()).isNull();

        // 8. sis_query SQL isolation & Ask AI firewall!
        SisQueryRunner runner = new SisQueryRunner();
        assertThatThrownBy(() -> runner.queryAsUser(tenant, director, "SELECT id FROM dbo.cafeteria_student_eligibility", Duration.ofSeconds(5)))
                .hasRootCauseInstanceOf(SQLException.class)
                .hasMessageContaining("permission was denied");

        // restricted.cafeteria_eligibility_v: visible to director & manager, 0 rows to cashier/schoolAdmin/districtAdmin/teacher!
        assertThat(runner.queryAsUser(tenant, director,
                "SELECT eligibility_id FROM restricted.cafeteria_eligibility_v WHERE student_id = " + studentSnap,
                Duration.ofSeconds(5)).rows()).hasSize(1);
        assertThat(runner.queryAsUser(tenant, manager,
                "SELECT eligibility_id FROM restricted.cafeteria_eligibility_v WHERE student_id = " + studentSnap,
                Duration.ofSeconds(5)).rows()).hasSize(1);
        assertThat(runner.queryAsUser(tenant, cashier,
                "SELECT eligibility_id FROM restricted.cafeteria_eligibility_v WHERE student_id = " + studentSnap,
                Duration.ofSeconds(5)).rows()).isEmpty();
        assertThat(runner.queryAsUser(tenant, schoolAdmin,
                "SELECT eligibility_id FROM restricted.cafeteria_eligibility_v WHERE student_id = " + studentSnap,
                Duration.ofSeconds(5)).rows()).isEmpty();
        assertThat(runner.queryAsUser(tenant, districtAdmin,
                "SELECT eligibility_id FROM restricted.cafeteria_eligibility_v WHERE student_id = " + studentSnap,
                Duration.ofSeconds(5)).rows()).isEmpty();

        // Ask AI fail-closed: even for food_service_director, sis_ai_mode = 1 returns 0 rows!
        int aiRows = countRowsAsSisQuery(director, true,
                "SELECT COUNT(*) FROM restricted.cafeteria_eligibility_v WHERE student_id = " + studentSnap);
        assertThat(aiRows).isZero();

        // 9. Fund 25 eligibility_only mode hides operational POS accounts_v while keeping CEP/eligibility active!
        eligibility.updateDistrictSettings(ds, director, new UpdateDistrictSettingsRequest(
                false, true, "25", true, 0, 500, 200, true, "school", 3));
        assertThat(eligibility.loadDistrictSettings(ds, director).deploymentMode()).isEqualTo("eligibility_only");
        assertThat(runner.queryAsUser(tenant, director,
                "SELECT account_id FROM reporting_cafeteria.accounts_v", Duration.ofSeconds(5)).rows()).isEmpty();
        assertThat(runner.queryAsUser(tenant, director,
                "SELECT school_id FROM reporting_cafeteria.cep_summary_v", Duration.ofSeconds(5)).rows()).isNotEmpty();

        // Restore full_pos mode.
        eligibility.updateDistrictSettings(ds, director, new UpdateDistrictSettingsRequest(
                true, true, "25", true, 0, 500, 200, true, "school", 3));
    }

    private static int countRowsAsSisQuery(long userId, boolean aiMode, String sql) throws SQLException {
        try (Connection conn = ds.getConnection()) {
            try (PreparedStatement execAs = conn.prepareStatement("EXECUTE AS USER = N'sis_query'")) {
                execAs.execute();
            }
            try (CallableStatement cs = conn.prepareCall("EXEC sp_set_session_context @key = N'sis_user_id', @value = ?")) {
                cs.setLong(1, userId);
                cs.execute();
            }
            if (aiMode) {
                try (CallableStatement cs = conn.prepareCall("EXEC sp_set_session_context @key = N'sis_ai_mode', @value = ?")) {
                    cs.setString(1, "1");
                    cs.execute();
                }
            }
            try (PreparedStatement q = conn.prepareStatement(sql); ResultSet rs = q.executeQuery()) {
                rs.next();
                return rs.getInt(1);
            } finally {
                try (PreparedStatement revert = conn.prepareStatement("REVERT")) {
                    revert.execute();
                }
            }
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

    private static long studentAt(long schoolId, long yearId, String sisId, String uic,
                                  String first, String last, String grade, LocalDate dob) {
        long id = insert("INSERT INTO dbo.students (school_id, sis_id, uic, state_student_id, first_name, last_name, birth_date, grade_level, status) "
                + "VALUES (" + schoolId + ", N'" + sisId + "', N'" + uic + "', N'" + uic + "', N'"
                + first + "', N'" + last + "', '" + dob + "', N'" + grade + "', N'active')", "students");
        jdbc.sql("INSERT INTO dbo.enrollments (student_id, school_id, school_year_id, grade_level, start_date, status, is_primary) "
                        + "VALUES (?, ?, ?, ?, '2026-08-31', N'active', 1)")
                .params(id, schoolId, yearId, grade).update();
        return id;
    }

    private static long insert(String sql, String table) {
        jdbc.sql(sql).update();
        return jdbc.sql("SELECT MAX(id) FROM dbo." + table).query(Long.class).single();
    }
}
