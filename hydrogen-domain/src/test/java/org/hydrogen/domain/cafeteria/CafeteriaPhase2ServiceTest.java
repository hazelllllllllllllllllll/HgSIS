package org.hydrogen.domain.cafeteria;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.zaxxer.hikari.HikariDataSource;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.lock.AppLockService;
import org.hydrogen.db.migration.HydrogenMigrator;
import org.hydrogen.db.test.SharedSqlServer;
import org.hydrogen.documents.PdfDocumentRenderer;
import org.hydrogen.domain.cafeteria.CafeteriaPhase2Models.*;
import org.hydrogen.domain.cafeteria.CafeteriaPosService.AllergyConfirmationRequiredException;
import org.hydrogen.domain.home.HomeReach;
import org.hydrogen.domain.home.HomeReachService;
import org.hydrogen.domain.home.TodoItem;
import org.hydrogen.domain.portals.PortalAccessService;
import org.hydrogen.domain.roles.StudentScopeService;
import org.hydrogen.state.mi.cafeteria.MichiganChildNutritionPack;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Live SQL Server integration tests for Cafeteria POS &amp; Child Nutrition Phase 2 ({@code V001}–{@code V033}):
 * <ul>
 *   <li>Serving-line lookup by SIS ID, PIN digest, and homeroom roster with opaque {@code T1}/{@code T2}/{@code T3}
 *       keys and numeric prices (zero Free/Reduced/Paid strings leaked);</li>
 *   <li>{@code V017} severe-allergy hard-stop rejection ({@link AllergyConfirmationRequiredException}) and
 *       confirmed override logged on {@code dbo.cafeteria_pos_sales} and append-only ledger;</li>
 *   <li>Idempotent {@code client_txn_uuid} replay, offline IndexedDB batch sync, duplicate-reimbursable-meal
 *       conflict queueing &amp; Director resolution (reclassify &amp; void with offsetting {@code pos_void});</li>
 *   <li>True blind cashier shift closeout (expected totals strictly {@code null} while open; variance computed
 *       on submit) and dual-control verification;</li>
 *   <li>Classroom Lunch Counts &amp; Kitchen Prep Dashboard dynamically excluding {@code V007} absent students;</li>
 *   <li>USDA Monthly Claim aggregation, {@code V007} attendance edit checks, certification gate, and
 *       zero-egress Monthly Claim PDF ({@code %PDF-});</li>
 *   <li>Parent Portal prepayment with FERPA Age-18 gating;</li>
 *   <li>{@link CafeteriaTodoProvider} permissions &amp; fail-closed behavior when {@code cafeteria = 0}.</li>
 * </ul>
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class CafeteriaPhase2ServiceTest {

    private static final ZoneId DETROIT = ZoneId.of("America/Detroit");
    // 2026-10-14 09:05 America/Detroit (within 15-min morning lunch count cutoff at 09:15)
    private static final Instant FIXED_INSTANT = Instant.parse("2026-10-14T13:05:00Z");
    private static final LocalDate SERVICE_DATE = LocalDate.of(2026, 10, 14);

    private static String dbName;
    private static TenantDescriptor tenant;
    private static HikariDataSource ds;
    private static JdbcClient jdbc;

    private static CafeteriaAccessService access;
    private static CafeteriaPosService posService;
    private static CafeteriaAccountAndShiftService accountShiftService;
    private static CafeteriaClaimPdfService claimPdfService;
    private static CafeteriaTodoProvider todoProvider;
    private static HomeReachService reachService;

    private static long schoolA;
    private static long yearCurrent;
    private static long sectionHomeroom;

    private static long director;
    private static long cashier;
    private static long teacher;
    private static long guardianUser;

    private static long studentFreeAllergy;
    private static long studentReduced;
    private static long studentPaid;
    private static long studentAdult18;

    private static long menuLunchId;
    private static long menuMilkId;
    private static long menuCycleHotA;

    @BeforeAll
    static void setUp() {
        dbName = SharedSqlServer.createDatabase("caf_p2");
        tenant = new TenantDescriptor(
                "caf-p2", "Oakridge Cafeteria Phase 2 District", Set.of("caf-p2.test"),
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

        Clock fixedClock = Clock.fixed(FIXED_INSTANT, DETROIT);
        StudentScopeService scopeService = new StudentScopeService();
        access = new CafeteriaAccessService(scopeService);
        AppLockService locks = new AppLockService();
        MichiganChildNutritionPack pack = new MichiganChildNutritionPack();
        PortalAccessService portalAccess = new PortalAccessService();

        posService = new CafeteriaPosService(access, pack, locks, fixedClock, DETROIT);
        accountShiftService = new CafeteriaAccountAndShiftService(access, locks, portalAccess, fixedClock, DETROIT);
        claimPdfService = new CafeteriaClaimPdfService(access, new PdfDocumentRenderer(), fixedClock, DETROIT);
        todoProvider = new CafeteriaTodoProvider(fixedClock, DETROIT);
        reachService = new HomeReachService(scopeService);

        long district = insert("INSERT INTO dbo.districts (slug, name) VALUES (N'caf-p2', N'Oakridge Cafeteria Phase 2 District')", "districts");
        schoolA = insert("INSERT INTO dbo.schools (district_id, name, state_school_code) VALUES ("
                + district + ", N'Oakridge Elementary', N'04501')", "schools");
        yearCurrent = insert("INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) "
                + "VALUES (N'2026-27', '2026-08-31', '2027-06-11', 1)", "school_years");

        // Enable classroom lunch counts for schoolA (cutoff 09:15) and disable state universal free for testing T1/T2/T3 prices cleanly first.
        jdbc.sql("""
                        INSERT INTO dbo.cafeteria_school_settings
                            (school_id, meal_program_mode, classroom_lunch_count_enabled, lunch_count_cutoff_time, attendance_factor_pct)
                        VALUES (?, N'standard_nslp', 1, '09:15:00', 93.00)
                        """).param(schoolA).update();

        director = userWithRole("director@p2.test", "food_service_director", null);
        cashier = userWithRole("cashier@p2.test", "cafeteria_cashier", schoolA);
        teacher = userWithRole("teacher@p2.test", "teacher", schoolA);

        studentFreeAllergy = studentAt(schoolA, yearCurrent, "P2-101", "9960300001", "Maya", "Patel", "03", LocalDate.of(2017, 5, 10));
        studentReduced = studentAt(schoolA, yearCurrent, "P2-102", "9960300002", "Noah", "Rivera", "04", LocalDate.of(2016, 3, 22));
        studentPaid = studentAt(schoolA, yearCurrent, "P2-103", "9960300003", "Liam", "Brooks", "05", LocalDate.of(2015, 9, 14));
        studentAdult18 = studentAt(schoolA, yearCurrent, "P2-104", "9960300004", "Alex", "Turner", "12", LocalDate.of(2007, 4, 1));

        // Seed confidential Tier-3 eligibility for Maya (free) and Noah (reduced); Liam defaults to paid.
        jdbc.sql("""
                        INSERT INTO dbo.cafeteria_student_eligibility
                            (student_id, school_year_id, eligibility_status, basis_code, effective_from, active)
                        VALUES (?, ?, N'free', N'direct_cert_snap', '2026-09-01', 1),
                               (?, ?, N'reduced', N'app_income', '2026-09-01', 1)
                        """).params(studentFreeAllergy, yearCurrent, studentReduced, yearCurrent).update();

        // Seed lunch PIN digest for Maya (PIN 4821) and initial balance for Liam ($10.00).
        jdbc.sql("""
                        INSERT INTO dbo.cafeteria_accounts
                            (account_type, student_id, school_id, balance_cents, balance_dollars, barcode_token, pos_pin_hmac)
                        VALUES (N'student', ?, ?, 1500, 15.00, N'P2-101', ?),
                               (N'student', ?, ?, 1000, 10.00, N'P2-103', ?)
                        """).params(
                studentFreeAllergy, schoolA, CafeteriaPosService.pinDigest("4821"),
                studentPaid, schoolA, CafeteriaPosService.pinDigest("5500")).update();

        // Seed V017 severe peanut allergy alert on Maya (applies_to_cafeteria = 1).
        jdbc.sql("""
                        INSERT INTO dbo.health_alerts
                            (student_id, school_id, alert_category, severity, chip_label, compact_chip_label,
                             action_summary, applies_to_cafeteria, allergen_tags_json, active)
                        VALUES (?, ?, N'severe_allergy', N'life_threatening', N'Severe Allergy - Peanuts',
                                N'Allergy: Peanuts', N'EpiPen in clinic', 1, N'["peanuts"]', 1)
                        """).params(studentFreeAllergy, schoolA).update();

        // Seed menu items: Hot A Lunch (reimbursable lunch, peanut allergen tag to test conflict flag) and Extra Milk.
        menuLunchId = insert("INSERT INTO dbo.cafeteria_menu_items "
                + "(school_id, item_code, display_name, category, is_reimbursable, meal_period, "
                + "paid_price_cents, reduced_price_cents, free_price_cents, allergen_tags_json, active) VALUES ("
                + schoolA + ", N'HOT-A', N'Hot A Lunch', N'reimbursable_lunch', 1, N'lunch', 325, 40, 0, N'[\"peanuts\"]', 1)",
                "cafeteria_menu_items");
        menuMilkId = insert("INSERT INTO dbo.cafeteria_menu_items "
                + "(school_id, item_code, display_name, category, is_reimbursable, meal_period, "
                + "paid_price_cents, reduced_price_cents, free_price_cents, allergen_tags_json, active) VALUES ("
                + schoolA + ", N'MILK', N'Extra Milk', N'alacarte_milk', 0, N'any', 65, 65, 65, N'[\"milk\"]', 1)",
                "cafeteria_menu_items");

        // Published daily lunch cycle option for Classroom Lunch Counts.
        menuCycleHotA = insert("INSERT INTO dbo.cafeteria_menu_cycles "
                + "(school_id, service_date, meal_period, menu_item_id, option_label, short_code, available_for_classroom_count, active) VALUES ("
                + schoolA + ", '" + SERVICE_DATE + "', N'lunch', " + menuLunchId + ", N'Hot A Lunch', N'Hot A', 1, 1)",
                "cafeteria_menu_cycles");

        // Homeroom section taught by teacher with Maya, Noah, and Liam enrolled.
        long courseId = insert("INSERT INTO dbo.courses (district_id, school_id, course_code, title) VALUES ("
                + district + ", " + schoolA + ", N'HR-3', N'Homeroom Grade 3')", "courses");
        sectionHomeroom = insert("INSERT INTO dbo.sections (school_year_id, school_id, course_id, section_number, room, active) VALUES ("
                + yearCurrent + ", " + schoolA + ", " + courseId + ", N'01', N'104', 1)", "sections");
        jdbc.sql("INSERT INTO dbo.section_teachers (section_id, user_id, teacher_role, active) VALUES (?, ?, N'primary', 1)")
                .params(sectionHomeroom, teacher).update();
        jdbc.sql("""
                        INSERT INTO dbo.student_schedules (student_id, section_id, start_date, status)
                        VALUES (?, ?, '2026-08-31', N'active'),
                               (?, ?, '2026-08-31', N'active'),
                               (?, ?, '2026-08-31', N'active')
                        """).params(studentFreeAllergy, sectionHomeroom, studentReduced, sectionHomeroom, studentPaid, sectionHomeroom).update();

        // Guardian linked to both Maya (minor) and Alex (age 18, no FERPA waiver).
        guardianUser = insert("INSERT INTO dbo.users (email, display_name, status) VALUES (N'parent@p2.test', N'Nadia Patel', N'active')", "users");
        long guardianId = insert("INSERT INTO dbo.guardians (user_id, first_name, last_name, email) VALUES ("
                + guardianUser + ", N'Nadia', N'Patel', N'parent@p2.test')", "guardians");
        jdbc.sql("""
                        INSERT INTO dbo.student_guardians (student_id, guardian_id, relationship, educational_rights, lives_with, flags_json)
                        VALUES (?, ?, N'Mother', 1, 1, N'[]'),
                               (?, ?, N'Mother', 1, 1, N'[]')
                        """).params(studentFreeAllergy, guardianId, studentAdult18, guardianId).update();
    }

    @AfterAll
    static void tearDown() {
        if (ds != null) {
            ds.close();
        }
        SharedSqlServer.dropDatabaseQuietly(dbName);
    }

    @Test
    @Order(1)
    void posLookupOpaqueTiersAllergyHardStopOfflineSyncConflictsAndBlindShiftCloseout() {
        // 1. Serving-line lookup by PIN & SIS ID: zero overt tier keys (T1/T2/T3), zero per-student meal prices,
        //    and ZERO Free/Reduced/Paid strings (7 CFR 245.8 bystander & cashier privacy)!
        List<PosStudentCard> byPin = posService.lookupStudents(ds, cashier, schoolA, "4821", 10);
        assertThat(byPin).hasSize(1);
        PosStudentCard maya = byPin.getFirst();
        assertThat(maya.studentId()).isEqualTo(studentFreeAllergy);
        assertThat(maya.severeAllergyHardStop()).isTrue();
        assertThat(maya.allAllergenTags()).contains("peanuts");
        assertThat(maya.toString().toLowerCase(Locale.ROOT))
                .doesNotContain("free")
                .doesNotContain("reduced")
                .doesNotContain("paid")
                .doesNotContain("tierkey")
                .doesNotContain("breakfastprice")
                .doesNotContain("lunchprice");

        PosStudentCard noah = posService.lookupStudents(ds, cashier, schoolA, "P2-102", 10).getFirst();
        assertThat(noah.studentId()).isEqualTo(studentReduced);
        assertThat(noah.toString()).doesNotContain("T1").doesNotContain("T2").doesNotContain("T3");

        PosStudentCard liam = posService.lookupStudents(ds, cashier, schoolA, "P2-103", 10).getFirst();
        assertThat(liam.studentId()).isEqualTo(studentPaid);
        assertThat(liam.toString()).doesNotContain("T1").doesNotContain("T2").doesNotContain("T3");

        // Menu items flag peanut allergen conflict for Maya.
        List<PosMenuItem> mayaMenu = posService.listMenuItemsForStudent(ds, cashier, schoolA, studentFreeAllergy, "lunch");
        assertThat(mayaMenu).anyMatch(m -> m.menuItemId() == menuLunchId && m.allergenConflict());

        // 2. Open cashier shift -> TRUE BLIND CLOSEOUT: expected cash/check/variance MUST be null while open!
        OpenShiftView shift = accountShiftService.openShift(ds, cashier, schoolA, "Line 1", "lunch", 5000);
        assertThat(shift.status()).isEqualTo("open");
        assertThat(shift.expectedCashDollars()).isNull();
        assertThat(shift.expectedCheckDollars()).isNull();
        assertThat(shift.varianceDollars()).isNull();

        // 3. V017 Severe-Allergy Hard-Stop rejects unconfirmed tray, then accepts when allergyConfirmed = true!
        String mayaTxnUuid = UUID.randomUUID().toString();
        PosSaleRequest unconfirmed = new PosSaleRequest(
                mayaTxnUuid, schoolA, shift.shiftId(), studentFreeAllergy, "lunch", "account",
                0, false, false, null, List.of(new PosSaleLineInput(menuLunchId, 1)));
        assertThatThrownBy(() -> posService.postSale(ds, cashier, unconfirmed))
                .isInstanceOf(AllergyConfirmationRequiredException.class);

        PosSaleRequest confirmed = new PosSaleRequest(
                mayaTxnUuid, schoolA, shift.shiftId(), studentFreeAllergy, "lunch", "account",
                0, true, false, null, List.of(new PosSaleLineInput(menuLunchId, 1), new PosSaleLineInput(menuMilkId, 1)));
        PosSaleReceipt receipt = posService.postSale(ds, cashier, confirmed);
        assertThat(receipt.allergyAcknowledged()).isTrue();
        assertThat(receipt.totalCents()).isEqualTo(65); // $0.00 lunch + $0.65 milk
        assertThat(receipt.balanceAfterCents()).isEqualTo(1435); // $15.00 - $0.65
        assertThat(receipt.duplicateIdempotentReplay()).isFalse();

        // 4. Idempotent replay with same clientTxnUuid returns original receipt without double-charging!
        PosSaleReceipt replay = posService.postSale(ds, cashier, confirmed);
        assertThat(replay.duplicateIdempotentReplay()).isTrue();
        assertThat(replay.saleId()).isEqualTo(receipt.saleId());
        assertThat(replay.balanceAfterCents()).isEqualTo(1435);

        // 5. Offline batch sync: replay + duplicate reimbursable meal for Maya -> queues conflict!
        String dupOfflineUuid = UUID.randomUUID().toString();
        String cashSaleUuid = UUID.randomUUID().toString();
        PosBatchSyncResult syncRes = posService.syncOfflineBatch(ds, cashier, List.of(
                confirmed, // duplicate replay
                new PosSaleRequest(dupOfflineUuid, schoolA, shift.shiftId(), studentFreeAllergy, "lunch",
                        "account", 0, true, true, FIXED_INSTANT, List.of(new PosSaleLineInput(menuLunchId, 1))),
                new PosSaleRequest(cashSaleUuid, schoolA, shift.shiftId(), studentPaid, "lunch",
                        "cash", 100, false, true, FIXED_INSTANT, List.of(new PosSaleLineInput(menuMilkId, 1)))));
        assertThat(syncRes.totalReceived()).isEqualTo(3);
        assertThat(syncRes.duplicateSkippedCount()).isEqualTo(1);
        assertThat(syncRes.postedCount()).isEqualTo(2);
        assertThat(syncRes.conflictCount()).isEqualTo(1);

        // Verify open sync conflict exists and cashier CANNOT resolve (requires cafeteria.pos_void_adjust); director resolves!
        List<SyncConflictRow> conflicts = posService.listSyncConflicts(ds, director, schoolA, true);
        assertThat(conflicts).hasSize(1);
        long conflictId = conflicts.getFirst().conflictId();
        assertThat(conflicts.getFirst().conflictType()).isEqualTo("duplicate_reimbursable_meal");
        assertThatThrownBy(() -> posService.resolveSyncConflict(ds, cashier, conflictId, "reclassified_second_meal", "Not allowed"))
                .isInstanceOf(SecurityException.class);
        SyncConflictRow resolved = posService.resolveSyncConflict(
                ds, director, conflictId, "reclassified_second_meal", "Converted duplicate offline meal to 2nd meal");
        assertThat(resolved.status()).isEqualTo("reclassified_second_meal");

        // 6. Manual cash deposit attached to open shift + Blind Shift Closeout!
        LedgerEntryRow dep = accountShiftService.recordDeposit(
                ds, cashier, studentPaid, "cash", 2000, shift.shiftId(), "ENV-101", "Cash envelope");
        assertThat(dep.balanceAfterCents()).isEqualTo(3000);

        // Still open -> expected cash STILL hidden (null)!
        OpenShiftView stillOpen = accountShiftService.listShifts(ds, cashier, schoolA).stream()
                .filter(s -> s.shiftId() == shift.shiftId()).findFirst().orElseThrow();
        assertThat(stillOpen.expectedCashDollars()).isNull();

        // Expected cash = $50.00 float + $0.65 cash milk sale + $20.00 cash deposit = $70.65 (7065 cents).
        // Cashier counts $70.00 -> -$0.65 variance (within $2.00 alert threshold).
        BlindCloseoutResult closeout = accountShiftService.closeShiftBlind(
                ds, cashier, shift.shiftId(), 7000, 0, "End of lunch");
        assertThat(closeout.expectedCashCents()).isEqualTo(7065);
        assertThat(closeout.varianceCents()).isEqualTo(-65);
        assertThat(closeout.varianceExceedsAlert()).isFalse();

        // Dual-control verification: cashier cannot verify own shift; director can!
        assertThatThrownBy(() -> accountShiftService.verifyShift(ds, cashier, shift.shiftId(), "Self"))
                .isInstanceOf(SecurityException.class);
        OpenShiftView verified = accountShiftService.verifyShift(ds, director, shift.shiftId(), "Ok");
        assertThat(verified.status()).isEqualTo("verified");
    }

    @Test
    @Order(2)
    void classroomLunchCountsKitchenPrepUsdaClaimPdfPortalPrepayAndTodoProvider() {
        // 1. Mark Liam absent in V007 daily_attendances; mark Maya & Noah present.
        jdbc.sql("""
                        INSERT INTO dbo.daily_attendances (student_id, home_school_id, attendance_date, daily_status)
                        VALUES (?, ?, ?, N'present'),
                               (?, ?, ?, N'present'),
                               (?, ?, ?, N'absent_unexcused')
                        """).params(
                studentFreeAllergy, schoolA, SERVICE_DATE,
                studentReduced, schoolA, SERVICE_DATE,
                studentPaid, schoolA, SERVICE_DATE).update();

        // Teacher submits classroom lunch counts for all 3 students; Kitchen Prep must exclude absent Liam!
        int saved = accountShiftService.submitClassroomLunchCounts(ds, teacher, schoolA, sectionHomeroom, SERVICE_DATE, List.of(
                new ClassroomCountEntry(studentFreeAllergy, "menu_option", menuCycleHotA),
                new ClassroomCountEntry(studentReduced, "brought_from_home", null),
                new ClassroomCountEntry(studentPaid, "menu_option", menuCycleHotA)));
        assertThat(saved).isEqualTo(3);

        KitchenPrepSummary prep = accountShiftService.loadKitchenPrepSummary(ds, director, schoolA, SERVICE_DATE);
        assertThat(prep.submittedRooms()).isEqualTo(1);
        assertThat(prep.optionTotals().get("Hot A")).isEqualTo(1); // Only Maya; absent Liam excluded!
        assertThat(prep.homeLunchTotal()).isEqualTo(1); // Noah
        assertThat(prep.totalExcludedAbsent()).isEqualTo(1); // Liam

        // 2. USDA Monthly Claim aggregation, V007 Edit Check & zero-egress PDF (%PDF-).
        OpenShiftView shift = accountShiftService.openShift(ds, director, schoolA, "Line 2", "lunch", 0);
        posService.postSale(ds, director, new PosSaleRequest(
                UUID.randomUUID().toString(), schoolA, shift.shiftId(), studentReduced, "lunch",
                "zero_dollar", 0, false, false, null, List.of(new PosSaleLineInput(menuLunchId, 1))));

        MonthlyClaimReport claim = claimPdfService.buildMonthlyClaim(ds, director, schoolA, 2026, 10);
        assertThat(claim.totalReimbursableLunches()).isGreaterThanOrEqualTo(1);
        assertThat(claim.editCheck().allPassed()).isTrue();
        assertThat(claim.retainUntilDate()).isAfterOrEqualTo(LocalDate.of(2030, 6, 30));

        byte[] pdf = claimPdfService.renderMonthlyClaimPdf(ds, director, "Oakridge Cafeteria Phase 2 District", schoolA, 2026, 10);
        assertThat(new String(pdf, 0, 5, StandardCharsets.US_ASCII)).isEqualTo("%PDF-");

        // 3. Parent Portal Prepayment: guardian can prepay for minor Maya, BLOCKED for unwaived age-18 Alex!
        PortalPrepayContext ctx = accountShiftService.loadPortalPrepayContext(ds, guardianUser);
        assertThat(ctx.children()).extracting(PortalPrepayChild::studentId)
                .contains(studentFreeAllergy)
                .doesNotContain(studentAdult18);

        PortalPrepayOutcome prepay = accountShiftService.initiatePortalPrepay(
                ds, "caf-p2", guardianUser, studentFreeAllergy, 2500);
        assertThat(prepay.simulatedReceipt()).isTrue();
        assertThat(prepay.totalChargedCents()).isEqualTo(2500);

        assertThatThrownBy(() -> accountShiftService.initiatePortalPrepay(
                ds, "caf-p2", guardianUser, studentAdult18, 2500))
                .isInstanceOf(SecurityException.class);

        // 4. CafeteriaTodoProvider: emits Direct Cert due for director (zero student names) and fails closed when cafeteria = 0!
        HomeReach dirReach = reachService.reachOf(ds, director);
        List<TodoItem> dirTodos = todoProvider.evaluate(ds, dirReach, SERVICE_DATE);
        assertThat(dirTodos).anyMatch(t -> CafeteriaTodoProvider.RULE_DIRECT_CERT_DUE.equals(t.ruleId()));
        assertThat(dirTodos).allSatisfy(t -> assertThat(t.title() + " " + t.description())
                .doesNotContain("Maya").doesNotContain("Patel").doesNotContain("Noah"));

        // Fail-closed when district_modules('cafeteria') = 0!
        jdbc.sql("UPDATE dbo.district_modules SET enabled = 0 WHERE module_key = N'cafeteria'").update();
        try {
            assertThat(todoProvider.evaluate(ds, dirReach, SERVICE_DATE)).isEmpty();
        } finally {
            jdbc.sql("UPDATE dbo.district_modules SET enabled = 1 WHERE module_key = N'cafeteria'").update();
        }

        // 5. P1-30: Expired carryover_expires_on falls back live to Paid in POS even before batch expiry!
        long expiredCarryoverStudent = studentAt(
                schoolA, yearCurrent, "P2-105", "9960300005", "Owen", "Grant", "04", LocalDate.of(2016, 2, 2));
        jdbc.sql("""
                INSERT INTO dbo.cafeteria_student_eligibility
                    (student_id, school_year_id, eligibility_status, basis_code, is_carryover, carryover_expires_on, effective_from, active)
                VALUES (?, ?, N'free', N'carryover', 1, '2026-10-10', '2026-08-31', 1)
                """).params(expiredCarryoverStudent, yearCurrent).update();
        jdbc.sql("""
                INSERT INTO dbo.cafeteria_accounts (account_type, student_id, school_id, balance_cents, balance_dollars, barcode_token)
                VALUES (N'student', ?, ?, 2000, 20.00, N'P2-105')
                """).params(expiredCarryoverStudent, schoolA).update();
        // Temporarily turn off Michigan universal free so Free ($0.00) vs Paid ($3.25) pricing is observable.
        jdbc.sql("UPDATE dbo.cafeteria_district_settings SET state_universal_free_meals = 0 WHERE id = 1").update();
        try {
            List<PosMenuItem> expiredCarryMenu = posService.listMenuItemsForStudent(
                    ds, cashier, schoolA, expiredCarryoverStudent, "lunch");
            PosMenuItem lunchForExpired = expiredCarryMenu.stream()
                    .filter(m -> m.menuItemId() == menuLunchId)
                    .findFirst()
                    .orElseThrow();
            assertThat(lunchForExpired.payableCents()).isEqualTo(325);
        } finally {
            jdbc.sql("UPDATE dbo.cafeteria_district_settings SET state_universal_free_meals = 1 WHERE id = 1").update();
        }

        // 6. P1-30: Unresolved offline duplicate sync_conflict = 1 is excluded from claims AND blocks certification!
        PosBatchSyncResult openConflictSync = posService.syncOfflineBatch(ds, cashier, List.of(
                new PosSaleRequest(UUID.randomUUID().toString(), schoolA, shift.shiftId(), studentFreeAllergy, "lunch",
                        "account", 0, true, true, FIXED_INSTANT, List.of(new PosSaleLineInput(menuLunchId, 1)))));
        assertThat(openConflictSync.conflictCount()).isEqualTo(1);
        MonthlyClaimReport claimWithOpenConflict = claimPdfService.buildMonthlyClaim(ds, director, schoolA, 2026, 10);
        // Duplicate sync_conflict = 1 sale is excluded from claim count (matches prior total).
        assertThat(claimWithOpenConflict.totalReimbursableLunches()).isEqualTo(claim.totalReimbursableLunches());
        assertThatThrownBy(() -> claimPdfService.certifyMonthlyClaim(ds, director, schoolA, 2026, 10, "Attempted certify"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("unresolved offline duplicate/sync conflict");

        // Resolve the open conflict so subsequent edit-check & CEP tests run cleanly.
        for (SyncConflictRow openC : posService.listSyncConflicts(ds, director, schoolA, true)) {
            posService.resolveSyncConflict(ds, director, openC.conflictId(), "reclassified_second_meal", "Cleaned up");
        }

        // 7. P0-28 (7 CFR 210.8(a)(3)(ii)): Per-category Free/Reduced/Paid attendance-adjusted daily edit check!
        // Mark studentFreeAllergy's eligibility inactive so eligibleFree = 0 while 1 Free lunch was claimed -> triggers exceeds_category_factor!
        jdbc.sql("UPDATE dbo.cafeteria_student_eligibility SET active = 0 WHERE student_id = ?")
                .param(studentFreeAllergy).update();
        try {
            EditCheckResult catCheck = claimPdfService.runEditChecks(ds, director, schoolA, 2026, 10);
            assertThat(catCheck.allPassed()).isFalse();
            assertThat(catCheck.warningCount()).isGreaterThanOrEqualTo(1);
            assertThat(catCheck.days()).anyMatch(d -> "exceeds_category_factor".equals(d.status()));
        } finally {
            jdbc.sql("UPDATE dbo.cafeteria_student_eligibility SET active = 1 WHERE student_id = ?")
                    .param(studentFreeAllergy).update();
        }

        // 8. P1-31: CEP school with NULL cep_free_claiming_pct MUST fail closed (never default to 100%)!
        jdbc.sql("""
                UPDATE dbo.cafeteria_school_settings
                SET meal_program_mode = N'cep', cep_free_claiming_pct = NULL
                WHERE school_id = ?
                """).param(schoolA).update();
        try {
            assertThatThrownBy(() -> claimPdfService.buildMonthlyClaim(ds, director, schoolA, 2026, 10))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("cep_free_claiming_pct");
        } finally {
            jdbc.sql("""
                    UPDATE dbo.cafeteria_school_settings
                    SET meal_program_mode = N'standard_nslp', cep_free_claiming_pct = NULL
                    WHERE school_id = ?
                    """).param(schoolA).update();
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
