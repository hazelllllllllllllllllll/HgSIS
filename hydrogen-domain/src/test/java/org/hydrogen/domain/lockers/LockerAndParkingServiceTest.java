package org.hydrogen.domain.lockers;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.zaxxer.hikari.HikariDataSource;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.lock.AppLockService;
import org.hydrogen.db.migration.HydrogenMigrator;
import org.hydrogen.db.test.SharedSqlServer;
import org.hydrogen.domain.fees.FeeAccessService;
import org.hydrogen.domain.fees.FeeLedgerService;
import org.hydrogen.domain.fees.FeeWaiverCipherService;
import org.hydrogen.domain.lockers.LockerParkingModels.*;
import org.hydrogen.domain.lockers.ParkingFeeBridge.ParkingFeeChargeRequest;
import org.hydrogen.domain.lockers.ParkingFeeBridge.PostedParkingFee;
import org.hydrogen.domain.portals.PortalAccessService;
import org.hydrogen.domain.portals.WhatIfCalculator;
import org.hydrogen.domain.roles.StudentScopeService;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Live SQL Server 2022 service integration tests for Lockers and Parking Permits ({@code V087}):
 * <ul>
 *   <li>Mass locker assignment by grade and homeroom ({@code sections.is_homeroom = 1}), alphabetical
 *       student ordering, building/hallway filtering, and overflow reporting;</li>
 *   <li>Out-of-service guard rejecting actively assigned lockers until released, combination rotation
 *       appending JSON history entries, batch rotation, quick lookup, and school/role RBAC;</li>
 *   <li>Concurrent {@link CountDownLatch} parking lot capacity cap enforcement with zero over-issuance;</li>
 *   <li>Optional idempotent {@code fee_category = 'parking'} charge posting via {@link FeesParkingFeeBridge},
 *       unpaid fee void reversal on revocation, and graceful {@code fees_module_inactive} degrade when
 *       {@code dbo.district_modules('fees') = 0};</li>
 *   <li>Student Profile and Portal read-only summaries omitting staff notes &amp; combination history and
 *       honoring FERPA Age-18 gating.</li>
 * </ul>
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class LockerAndParkingServiceTest {

    private static final Clock FIXED_CLOCK =
            Clock.fixed(Instant.parse("2026-12-14T15:00:00Z"), ZoneOffset.UTC);

    private static String dbName;
    private static HikariDataSource ds;
    private static JdbcClient jdbc;

    private static AppLockService appLockService;
    private static StudentScopeService studentScopeService;
    private static PortalAccessService portalAccessService;
    private static LockerParkingAccessService accessService;
    private static FeeAccessService feeAccessService;
    private static FeeLedgerService feeLedgerService;
    private static FeesParkingFeeBridge feesParkingFeeBridge;
    private static LockerService lockerService;
    private static ParkingPermitService parkingPermitService;

    private static long schoolA;
    private static long schoolB;
    private static long schoolYearId;
    private static long homeroomSectionA;
    private static long nonHomeroomSectionA;

    private static long districtAdmin;
    private static long schoolAdminA;
    private static long registrarA;
    private static long teacherA;
    private static long itTechReachNone;
    private static long guardianUser;
    private static long guardianId;
    private static long adultStudentUser;

    // Grade 09 homeroomA students (created deliberately out of alphabetical order)
    private static long stuZeller;
    private static long stuAlvarez;
    private static long stuChen;
    private static long stuBrooks;
    private static long stuGrade10;

    // Upperclassmen for parking capacity race & fee tests
    private static final List<Long> parkingRacers = new ArrayList<>();
    private static long stuFeeBilling;
    private static long stuFeesDisabled;
    private static long adultStudent;

    private static long locker101Id;
    private static long locker102Id;
    private static long locker103Id;
    private static long locker201Id;
    private static long locker301Id;

    @BeforeAll
    static void setUp() {
        dbName = SharedSqlServer.createDatabase("lockers_svc");
        TenantDescriptor tenant = new TenantDescriptor(
                "lp-svc",
                "Lockers and Parking District",
                Set.of("lp-svc.test"),
                SharedSqlServer.jdbcUrl(dbName),
                null,
                SharedSqlServer.username(),
                SharedSqlServer.password(),
                null,
                null,
                TenantDescriptor.STATUS_ACTIVE);
        new HydrogenMigrator().migrateAllDistricts(List.of(tenant), 1);

        ds = new HikariDataSource();
        ds.setJdbcUrl(SharedSqlServer.jdbcUrl(dbName));
        ds.setUsername(SharedSqlServer.username());
        ds.setPassword(SharedSqlServer.password());
        ds.setMaximumPoolSize(14);
        jdbc = JdbcClient.create(ds);

        appLockService = new AppLockService();
        studentScopeService = new StudentScopeService();
        portalAccessService = new PortalAccessService(FIXED_CLOCK, new WhatIfCalculator());
        accessService = new LockerParkingAccessService(studentScopeService);
        feeAccessService = new FeeAccessService(studentScopeService);
        FeeWaiverCipherService waiverCipher = FeeWaiverCipherService.forEphemeralTest(feeAccessService);
        feeLedgerService = new FeeLedgerService(feeAccessService, waiverCipher, appLockService, portalAccessService);
        feesParkingFeeBridge = new FeesParkingFeeBridge(feeLedgerService, feeAccessService, appLockService);
        lockerService = new LockerService(accessService, appLockService, portalAccessService, FIXED_CLOCK);
        parkingPermitService = new ParkingPermitService(
                accessService, appLockService, feesParkingFeeBridge, portalAccessService);

        long districtId = insert(
                "INSERT INTO dbo.districts (slug, name) VALUES (N'lp-svc', N'Lockers and Parking District')");
        schoolA = insert(
                "INSERT INTO dbo.schools (district_id, name, state_school_code) VALUES ("
                        + districtId + ", N'Northview High', N'06201')");
        schoolB = insert(
                "INSERT INTO dbo.schools (district_id, name, state_school_code) VALUES ("
                        + districtId + ", N'Southview High', N'06202')");
        schoolYearId = insert(
                "INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) "
                        + "VALUES (N'2026-27', '2026-08-25', '2027-06-15', 1)");
        long termId = insert(
                "INSERT INTO dbo.terms (school_year_id, name, starts_on, ends_on) VALUES ("
                        + schoolYearId + ", N'Full Year', '2026-08-25', '2027-06-15')");
        long hrCourse = insert(
                "INSERT INTO dbo.courses (district_id, school_id, course_code, title, credits) VALUES ("
                        + districtId + ", " + schoolA + ", N'HR09', N'Freshman Advisory', 0.00)");
        long mathCourse = insert(
                "INSERT INTO dbo.courses (district_id, school_id, course_code, title, credits) VALUES ("
                        + districtId + ", " + schoolA + ", N'ALG1', N'Algebra I', 1.00)");

        homeroomSectionA = insert(
                "INSERT INTO dbo.sections (school_year_id, term_id, school_id, course_id, section_number, room, is_homeroom, active) "
                        + "VALUES (" + schoolYearId + ", " + termId + ", " + schoolA + ", " + hrCourse
                        + ", N'HR-01', N'Room 101', 1, 1)");
        nonHomeroomSectionA = insert(
                "INSERT INTO dbo.sections (school_year_id, term_id, school_id, course_id, section_number, room, is_homeroom, active) "
                        + "VALUES (" + schoolYearId + ", " + termId + ", " + schoolA + ", " + mathCourse
                        + ", N'01', N'Room 204', 0, 1)");

        districtAdmin = userWithRole("dadmin@lp.test", "district_admin", null);
        schoolAdminA = userWithRole("sadmin@lp.test", "school_admin", schoolA);
        registrarA = userWithRole("registrar@lp.test", "registrar", schoolA);
        teacherA = userWithRole("teacher@lp.test", "teacher", schoolA);
        itTechReachNone = userWithRole("ittech@lp.test", "it_technician", schoolA);

        guardianUser = insert(
                "INSERT INTO dbo.users (email, display_name, status) VALUES (N'parent@lp.test', N'Grace Morales', N'active')");
        guardianId = insert(
                "INSERT INTO dbo.guardians (user_id, first_name, last_name, email) VALUES ("
                        + guardianUser + ", N'Grace', N'Morales', N'parent@lp.test')");
        adultStudentUser = insert(
                "INSERT INTO dbo.users (email, display_name, status) VALUES (N'adult@lp.test', N'Diego Morales', N'active')");

        // Grade 09 students created out of alphabetical order
        stuZeller = enrollStudent(schoolA, "LP-0901", "Zoe", "Zeller", "09", "2012-03-11");
        stuAlvarez = enrollStudent(schoolA, "LP-0902", "Maya", "Alvarez", "09", "2012-04-12");
        stuChen = enrollStudent(schoolA, "LP-0903", "Noah", "Chen", "09", "2012-05-13");
        stuBrooks = enrollStudent(schoolA, "LP-0904", "Liam", "Brooks", "09", "2012-06-14");
        stuGrade10 = enrollStudent(schoolA, "LP-1001", "Hannah", "Diaz", "10", "2011-02-09");

        for (long sid : new long[] {stuZeller, stuAlvarez, stuChen, stuBrooks}) {
            jdbc.sql("INSERT INTO dbo.student_schedules (student_id, section_id, start_date, status) VALUES (?, ?, '2026-08-25', N'active')")
                    .params(sid, homeroomSectionA).update();
        }
        jdbc.sql("INSERT INTO dbo.student_schedules (student_id, section_id, start_date, status) VALUES (?, ?, '2026-08-25', N'active')")
                .params(stuGrade10, nonHomeroomSectionA).update();

        for (int i = 1; i <= 6; i++) {
            parkingRacers.add(enrollStudent(
                    schoolA, "LP-RACE-" + i, "Driver" + i, "Racer" + i, "12", "2009-01-1" + i));
        }
        stuFeeBilling = enrollStudent(schoolA, "LP-FEE-1", "Avery", "Patel", "12", "2009-07-08");
        stuFeesDisabled = enrollStudent(schoolA, "LP-FEE-2", "Jordan", "Kim", "11", "2010-08-19");
        adultStudent = enrollStudent(schoolA, "LP-ADULT-18", "Diego", "Morales", "12", "2008-12-13");

        portalAccessService.linkStudentAccount(ds, districtAdmin, adultStudent, adultStudentUser);
        jdbc.sql("INSERT INTO dbo.student_guardians (student_id, guardian_id, relationship, educational_rights, lives_with) "
                        + "VALUES (?, ?, N'Mother', 1, 1)")
                .params(adultStudent, guardianId).update();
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
    void massLockerAssignmentFiltersByGradeAndHomeroomInAlphabeticalOrderAndRespectsBuildingHallway() {
        locker101Id = lockerService.createLocker(ds, schoolAdminA, new SaveLockerRequest(
                schoolA, "Main", "North", "101", "10-20-30", 1, "Near main stairwell")).id();
        locker102Id = lockerService.createLocker(ds, schoolAdminA, new SaveLockerRequest(
                schoolA, "Main", "North", "102", "11-21-31", 1, null)).id();
        locker103Id = lockerService.createLocker(ds, schoolAdminA, new SaveLockerRequest(
                schoolA, "Main", "North", "103", "12-22-32", 1, null)).id();
        locker201Id = lockerService.createLocker(ds, schoolAdminA, new SaveLockerRequest(
                schoolA, "Main", "South", "201", "13-23-33", 1, null)).id();
        locker301Id = lockerService.createLocker(ds, schoolAdminA, new SaveLockerRequest(
                schoolA, "Science", "East", "301", "14-24-34", 1, null)).id();

        // Mark locker 103 out of service so only 2 lockers (101, 102) are available in Main/North.
        lockerService.setOutOfService(ds, schoolAdminA, locker103Id, true, "Broken dial");

        // Non-homeroom section (is_homeroom = 0) must be rejected.
        assertThatThrownBy(() -> lockerService.previewMassAssign(ds, schoolAdminA, new MassAssignFilter(
                schoolA, schoolYearId, "09", nonHomeroomSectionA, "Main", "North")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("is_homeroom = 1");

        // Homerooms listing returns only is_homeroom = 1 section.
        List<HomeroomOption> homerooms = lockerService.listHomerooms(ds, schoolAdminA, schoolA, schoolYearId);
        assertThat(homerooms).extracting(HomeroomOption::sectionId).containsExactly(homeroomSectionA);
        assertThat(homerooms.getFirst().activeStudentCount()).isEqualTo(4);

        // Preview mass-assign for grade 09 + homeroomSectionA + Main/North -> 4 eligible, 2 available, 2 overflow,
        // paired alphabetically by last_name ASC: Alvarez -> 101, Brooks -> 102.
        MassAssignFilter northFilter = new MassAssignFilter(
                schoolA, schoolYearId, "09", homeroomSectionA, "Main", "North");
        MassAssignPreview preview = lockerService.previewMassAssign(ds, schoolAdminA, northFilter);
        assertThat(preview.eligibleUnassignedStudents()).isEqualTo(4);
        assertThat(preview.availableLockers()).isEqualTo(2);
        assertThat(preview.plannedAssignments()).isEqualTo(2);
        assertThat(preview.unassignedOverflowCount()).isEqualTo(2);
        assertThat(preview.plannedPairs()).extracting(MassAssignPreviewRow::studentId)
                .containsExactly(stuAlvarez, stuBrooks);
        assertThat(preview.plannedPairs()).extracting(MassAssignPreviewRow::lockerNumber)
                .containsExactly("101", "102");

        // Commit mass-assign atomically -> Alvarez gets 101, Brooks gets 102, 2 remain unassigned.
        MassAssignResult committed = lockerService.commitMassAssign(ds, schoolAdminA, northFilter);
        assertThat(committed.assignedCount()).isEqualTo(2);
        assertThat(committed.remainingUnassignedCount()).isEqualTo(2);
        assertThat(committed.assignments()).extracting(LockerAssignmentView::studentId)
                .containsExactly(stuAlvarez, stuBrooks);
        assertThat(committed.assignments()).extracting(LockerAssignmentView::lockerNumber)
                .containsExactly("101", "102");

        // Second mass-assign targeting Main/South skips already-assigned Alvarez & Brooks and assigns Chen -> 201.
        MassAssignResult southCommit = lockerService.commitMassAssign(ds, schoolAdminA, new MassAssignFilter(
                schoolA, schoolYearId, "09", homeroomSectionA, "Main", "South"));
        assertThat(southCommit.assignedCount()).isEqualTo(1);
        assertThat(southCommit.remainingUnassignedCount()).isEqualTo(1);
        assertThat(southCommit.assignments().getFirst().studentId()).isEqualTo(stuChen);
        assertThat(southCommit.assignments().getFirst().lockerNumber()).isEqualTo("201");
    }

    @Test
    @Order(2)
    void outOfServiceGuardComboRotationHistoryQuickLookupAndSchoolRbac() {
        LockerView locker101 = lockerService.getLocker(ds, schoolAdminA, locker101Id).orElseThrow();
        assertThat(locker101.assigned()).isTrue();
        assertThat(locker101.assignedStudentId()).isEqualTo(stuAlvarez);

        // Out-of-service guard blocks marking an actively assigned locker out of service.
        assertThatThrownBy(() -> lockerService.setOutOfService(ds, schoolAdminA, locker101Id, true, "Stuck latch"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("release");

        // Release assignment -> out-of-service now succeeds; assigning an out-of-service locker is rejected.
        LockerAssignmentView released = lockerService.releaseAssignment(ds, schoolAdminA, locker101.activeAssignmentId());
        assertThat(released.status()).isEqualTo("released");
        assertThat(released.releasedAt()).isNotNull();

        LockerView oos = lockerService.setOutOfService(ds, schoolAdminA, locker101Id, true, "Stuck latch");
        assertThat(oos.outOfService()).isTrue();
        assertThat(oos.outOfServiceReason()).isEqualTo("Stuck latch");

        assertThatThrownBy(() -> lockerService.assignLocker(
                ds, schoolAdminA, schoolA, locker101Id, stuAlvarez, schoolYearId))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("out of service");

        // Restore to service and re-assign to Alvarez.
        LockerView restored = lockerService.setOutOfService(ds, schoolAdminA, locker101Id, false, null);
        assertThat(restored.outOfService()).isFalse();
        assertThat(restored.outOfServiceReason()).isNull();
        lockerService.assignLocker(ds, schoolAdminA, schoolA, locker101Id, stuAlvarez, schoolYearId);

        // Rotate combination individually (explicit then auto) and verify JSON history appends prior combos.
        LockerView rot1 = lockerService.rotateCombination(
                ds, schoolAdminA, locker101Id, new RotateCombinationRequest("22-33-04", 2));
        assertThat(rot1.currentCombination()).isEqualTo("22-33-04");
        assertThat(rot1.combinationSlot()).isEqualTo(2);
        assertThat(rot1.combinationHistory()).hasSize(1);
        assertThat(rot1.combinationHistory().getFirst().slot()).isEqualTo(1);
        assertThat(rot1.combinationHistory().getFirst().combo()).isEqualTo("10-20-30");
        assertThat(rot1.combinationHistory().getFirst().actorUserId()).isEqualTo(schoolAdminA);
        assertThat(rot1.combinationHistory().getFirst().rotatedAt()).isNotNull();

        LockerView rot2 = lockerService.rotateCombination(ds, registrarA, locker101Id, null);
        assertThat(rot2.combinationSlot()).isEqualTo(3);
        assertThat(rot2.currentCombination()).isNotEqualTo("22-33-04");
        assertThat(rot2.combinationHistory()).hasSize(2);
        assertThat(rot2.combinationHistory().get(1).slot()).isEqualTo(2);
        assertThat(rot2.combinationHistory().get(1).combo()).isEqualTo("22-33-04");
        assertThat(rot2.combinationHistory().get(1).actorUserId()).isEqualTo(registrarA);

        // Batch rotation filtered by Science / East rotates only locker 301.
        BatchRotateResult batch = lockerService.rotateCombinationsBatch(
                ds, schoolAdminA, new BatchRotateRequest(schoolA, "Science", "East"));
        assertThat(batch.rotatedCount()).isEqualTo(1);
        assertThat(batch.rotatedLockers()).extracting(LockerView::lockerNumber).containsExactly("301");
        assertThat(batch.rotatedLockers().getFirst().combinationHistory()).hasSize(1);
        assertThat(batch.rotatedLockers().getFirst().combinationHistory().getFirst().combo()).isEqualTo("14-24-34");
        assertThat(lockerService.getLocker(ds, schoolAdminA, locker102Id).orElseThrow().combinationHistory()).isEmpty();

        // Quick lookup by student name, SIS ID, locker number, and building/hallway filter.
        assertThat(lockerService.quickLookup(ds, schoolAdminA, schoolA, "Alvarez", null, null, 20))
                .extracting(LockerLookupHit::lockerNumber).containsExactly("101");
        assertThat(lockerService.quickLookup(ds, schoolAdminA, schoolA, "LP-0904", null, null, 20))
                .extracting(LockerLookupHit::lockerNumber).containsExactly("102");
        assertThat(lockerService.quickLookup(ds, schoolAdminA, schoolA, "301", "Science", "East", 20))
                .extracting(LockerLookupHit::lockerNumber).containsExactly("301");

        // RBAC enforcement: out-of-scope school, teacher role, and reach='none' role are denied.
        assertThatThrownBy(() -> lockerService.listLockers(ds, schoolAdminA, schoolB, null, null, null, null))
                .isInstanceOf(SecurityException.class);
        assertThatThrownBy(() -> lockerService.listLockers(ds, teacherA, schoolA, null, null, null, null))
                .isInstanceOf(SecurityException.class);
        assertThatThrownBy(() -> lockerService.listLockers(ds, itTechReachNone, schoolA, null, null, null, null))
                .isInstanceOf(SecurityException.class);
    }

    @Test
    @Order(3)
    void parkingLotCapacityCapHoldsUnderConcurrentIssuanceThreads() throws Exception {
        ParkingLotView raceLot = parkingPermitService.createLot(ds, schoolAdminA, new SaveParkingLotRequest(
                schoolA, "RACE-CAP2", "Senior Race Lot", 2, null, true));

        int threadCount = parkingRacers.size();
        assertThat(threadCount).isEqualTo(6);
        CountDownLatch ready = new CountDownLatch(threadCount);
        CountDownLatch go = new CountDownLatch(1);
        List<Future<Object>> futures = new ArrayList<>();

        try (ExecutorService pool = Executors.newFixedThreadPool(threadCount)) {
            for (int i = 0; i < threadCount; i++) {
                final int idx = i;
                final long studentId = parkingRacers.get(i);
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    assertThat(go.await(15, TimeUnit.SECONDS)).isTrue();
                    try {
                        return parkingPermitService.issuePermit(ds, schoolAdminA, new IssueParkingPermitRequest(
                                schoolA, schoolYearId, raceLot.id(), studentId,
                                "RACE-P" + (idx + 1), "MI-RC0" + (idx + 1),
                                "Toyota", "Corolla", "Blue", 2020,
                                false, null, null));
                    } catch (IllegalStateException ex) {
                        return ex;
                    }
                }));
            }
            assertThat(ready.await(15, TimeUnit.SECONDS)).isTrue();
            go.countDown();

            List<ParkingPermitView> granted = new ArrayList<>();
            List<IllegalStateException> rejected = new ArrayList<>();
            for (Future<Object> f : futures) {
                Object outcome = f.get(30, TimeUnit.SECONDS);
                if (outcome instanceof ParkingPermitView p) {
                    granted.add(p);
                } else if (outcome instanceof IllegalStateException ex) {
                    rejected.add(ex);
                } else {
                    throw new AssertionError("Unexpected concurrent outcome: " + outcome);
                }
            }

            assertThat(granted).hasSize(2);
            assertThat(rejected).hasSize(4);
            assertThat(rejected).allSatisfy(ex -> assertThat(ex.getMessage()).containsIgnoringCase("capacity"));

            int dbActive = jdbc.sql("""
                            SELECT COUNT(*)
                            FROM dbo.student_parking_permits
                            WHERE lot_id = ? AND status COLLATE DATABASE_DEFAULT = N'active'
                            """)
                    .param(raceLot.id())
                    .query(Integer.class)
                    .single();
            assertThat(dbActive).isEqualTo(2);

            ParkingLotView fullLot = parkingPermitService.getLot(ds, schoolAdminA, raceLot.id()).orElseThrow();
            assertThat(fullLot.activePermitCount()).isEqualTo(2);
            assertThat(fullLot.availableSpots()).isZero();

            // Revoking one permit immediately frees a spot for another racer.
            ParkingPermitView toRevoke = granted.getFirst();
            parkingPermitService.revokePermit(ds, schoolAdminA, toRevoke.id(),
                    new RevokeParkingPermitRequest("Voluntary surrender", false));

            Set<Long> winners = Set.of(granted.get(0).studentId(), granted.get(1).studentId());
            long waitingStudent = parkingRacers.stream().filter(id -> !winners.contains(id)).findFirst().orElseThrow();
            ParkingPermitView replacement = parkingPermitService.issuePermit(ds, schoolAdminA,
                    new IssueParkingPermitRequest(
                            schoolA, schoolYearId, raceLot.id(), waitingStudent,
                            "RACE-P99", "MI-RC99", "Ford", "Focus", "Gray", 2019,
                            false, null, null));
            assertThat(replacement.status()).isEqualTo("active");
            assertThat(parkingPermitService.getLot(ds, schoolAdminA, raceLot.id()).orElseThrow().activePermitCount())
                    .isEqualTo(2);
        }
    }

    @Test
    @Order(4)
    void optionalParkingFeeChargeIsIdempotentVoidsOnRevokeAndDegradesGracefullyWhenFeesInactive() {
        ensureFeesModuleEnabled(true);

        long parkingCatalogId = insert("""
                INSERT INTO dbo.fee_catalog_items (
                    school_id, item_code, title, fee_category, default_amount,
                    waiver_eligible, waiver_tier_a_pct, waiver_tier_b_pct,
                    fund_code, function_code, object_code, program_code, grant_code,
                    gl_revenue_account, michigan_fee_basis_note, active
                ) VALUES (
                    %d, N'PKG-2627', N'Annual Student Parking Pass', N'parking', 45.00,
                    1, 100.00, 50.00,
                    N'11', N'0110', N'0199', N'000', N'0000',
                    N'11-0199-0000-000-0000-00000', N'Optional campus parking permit fee.', 1
                )
                """.formatted(schoolA));

        ParkingLotView billedLot = parkingPermitService.createLot(ds, schoolAdminA, new SaveParkingLotRequest(
                schoolA, "WEST-FEE", "West Student Lot", 15, parkingCatalogId, true));

        // 1. Issue permit with assessFee = true -> posts idempotent fee_category = 'parking' obligation.
        ParkingPermitView billed = parkingPermitService.issuePermit(ds, registrarA, new IssueParkingPermitRequest(
                schoolA, schoolYearId, billedLot.id(), stuFeeBilling,
                "WEST-1001", "MI-FEE1", "Subaru", "Impreza", "White", 2022,
                true, null, null));
        assertThat(billed.status()).isEqualTo("active");
        assertThat(billed.feeSyncStatus()).isEqualTo("posted");
        assertThat(billed.feeObligationId()).isNotNull().isPositive();

        record ObCheck(String category, String idempotencyKey, BigDecimal assessed, BigDecimal remaining, String status) {}
        ObCheck ob = jdbc.sql("""
                        SELECT fee_category, idempotency_key, assessed_amount, remaining_balance, status
                        FROM dbo.fee_student_obligations
                        WHERE id = ?
                        """)
                .param(billed.feeObligationId())
                .query((rs, n) -> new ObCheck(
                        rs.getString("fee_category"),
                        rs.getString("idempotency_key"),
                        rs.getBigDecimal("assessed_amount"),
                        rs.getBigDecimal("remaining_balance"),
                        rs.getString("status")))
                .single();
        assertThat(ob.category()).isEqualTo("parking");
        assertThat(ob.idempotencyKey()).isEqualTo("parking-permit:" + billed.id());
        assertThat(ob.assessed()).isEqualByComparingTo("45.00");
        assertThat(ob.remaining()).isEqualByComparingTo("45.00");
        assertThat(ob.status()).isEqualTo("open");

        // 2. Re-invoking FeesParkingFeeBridge with the same permitId is strictly idempotent.
        PostedParkingFee duplicateAttempt = feesParkingFeeBridge.postParkingCharge(ds, new ParkingFeeChargeRequest(
                billed.id(), stuFeeBilling, schoolA, schoolYearId, parkingCatalogId,
                new BigDecimal("45.00"), billed.permitNumber(), "Retry duplicate", registrarA)).orElseThrow();
        assertThat(duplicateAttempt.obligationId()).isEqualTo(billed.feeObligationId());
        int obCount = jdbc.sql("SELECT COUNT(*) FROM dbo.fee_student_obligations WHERE idempotency_key = ?")
                .param("parking-permit:" + billed.id())
                .query(Integer.class)
                .single();
        assertThat(obCount).isEqualTo(1);

        // 3. Revoke with voidUnpaidFee = true -> reverses unpaid obligation and sets fee_sync_status = 'voided'.
        ParkingPermitView revoked = parkingPermitService.revokePermit(ds, registrarA, billed.id(),
                new RevokeParkingPermitRequest("Lost parking privileges", true));
        assertThat(revoked.status()).isEqualTo("revoked");
        assertThat(revoked.feeSyncStatus()).isEqualTo("voided");
        assertThat(revoked.revokedReason()).isEqualTo("Lost parking privileges");

        ObCheck obAfterVoid = jdbc.sql("""
                        SELECT fee_category, idempotency_key, assessed_amount, remaining_balance, status
                        FROM dbo.fee_student_obligations
                        WHERE id = ?
                        """)
                .param(billed.feeObligationId())
                .query((rs, n) -> new ObCheck(
                        rs.getString("fee_category"),
                        rs.getString("idempotency_key"),
                        rs.getBigDecimal("assessed_amount"),
                        rs.getBigDecimal("remaining_balance"),
                        rs.getString("status")))
                .single();
        assertThat(obAfterVoid.status()).isEqualTo("reversed");
        assertThat(obAfterVoid.remaining()).isEqualByComparingTo("0.00");

        // 4. Disable Fees module (dbo.district_modules('fees') = 0) -> permit issuance degrades gracefully
        //    to fee_sync_status = 'fees_module_inactive' with zero failure and null fee_obligation_id.
        ensureFeesModuleEnabled(false);
        try {
            assertThat(parkingPermitService.isFeesModuleActive(ds)).isFalse();
            ParkingPermitView degraded = parkingPermitService.issuePermit(ds, registrarA, new IssueParkingPermitRequest(
                    schoolA, schoolYearId, billedLot.id(), stuFeesDisabled,
                    "WEST-1002", "MI-NOFEE", "Mazda", "3", "Red", 2021,
                    true, null, null));
            assertThat(degraded.status()).isEqualTo("active");
            assertThat(degraded.feeSyncStatus()).isEqualTo("fees_module_inactive");
            assertThat(degraded.feeObligationId()).isNull();
        } finally {
            ensureFeesModuleEnabled(true);
        }
    }

    @Test
    @Order(5)
    void studentProfileAndPortalSummariesOmitStaffNotesAndComboHistoryAndRespectFerpaAge18() {
        String staffSecretNote = "STAFF_SECRET_MAINT_NOTE_5512";
        String rotatedOldCombo = "09-18-27";
        String activeCombo = "15-25-35";

        LockerView locker = lockerService.createLocker(ds, schoolAdminA, new SaveLockerRequest(
                schoolA, "Arts", "West", "410", rotatedOldCombo, 1, staffSecretNote));
        lockerService.rotateCombination(
                ds, schoolAdminA, locker.id(), new RotateCombinationRequest(activeCombo, 2));
        lockerService.assignLocker(ds, schoolAdminA, schoolA, locker.id(), adultStudent, schoolYearId);

        ParkingLotView lot = parkingPermitService.createLot(ds, schoolAdminA, new SaveParkingLotRequest(
                schoolA, "ARTS-LOT", "Arts Wing Lot", 10, null, true));
        parkingPermitService.issuePermit(ds, schoolAdminA, new IssueParkingPermitRequest(
                schoolA, schoolYearId, lot.id(), adultStudent,
                "ARTS-01", "MI-1818", "Honda", "Accord", "Black", 2020,
                false, null, null));

        // 1. Student Profile summary for schoolAdminA includes current locker & active permit,
        //    and omits staff notes and rotated combination history.
        StudentProfileLockerParkingSummary profileSummary =
                lockerService.loadStudentProfileSummary(ds, schoolAdminA, adultStudent);
        assertThat(profileSummary.allowed()).isTrue();
        assertThat(profileSummary.canViewLocker()).isTrue();
        assertThat(profileSummary.canViewParking()).isTrue();
        assertThat(profileSummary.locker()).isNotNull();
        assertThat(profileSummary.locker().lockerNumber()).isEqualTo("410");
        assertThat(profileSummary.locker().building()).isEqualTo("Arts");
        assertThat(profileSummary.locker().hallway()).isEqualTo("West");
        assertThat(profileSummary.locker().currentCombination()).isEqualTo(activeCombo);
        assertThat(profileSummary.parkingPermit()).isNotNull();
        assertThat(profileSummary.parkingPermit().permitNumber()).isEqualTo("ARTS-01");
        assertThat(profileSummary.parkingPermit().licensePlate()).isEqualTo("MI-1818");
        assertThat(profileSummary.parkingPermit().vehicleSummary()).isEqualTo("2020 Black Honda Accord");
        assertThat(profileSummary.toString())
                .doesNotContain(staffSecretNote)
                .doesNotContain(rotatedOldCombo);

        // Unauthorized teacher sees allowed = false and null locker/permit on profile summary.
        StudentProfileLockerParkingSummary teacherSummary =
                lockerService.loadStudentProfileSummary(ds, teacherA, adultStudent);
        assertThat(teacherSummary.allowed()).isFalse();
        assertThat(teacherSummary.locker()).isNull();
        assertThat(teacherSummary.parkingPermit()).isNull();

        // 2. Adult student (age 18) sees their own locker & permit in Student Portal, without staff notes or history.
        PortalLockerParkingSummary studentPortal =
                lockerService.loadPortalSummary(ds, adultStudentUser, adultStudent);
        assertThat(studentPortal.allowed()).isTrue();
        assertThat(studentPortal.locker()).isNotNull();
        assertThat(studentPortal.locker().currentCombination()).isEqualTo(activeCombo);
        assertThat(studentPortal.parkingPermit()).isNotNull();
        assertThat(studentPortal.parkingPermit().permitNumber()).isEqualTo("ARTS-01");
        assertThat(studentPortal.toString())
                .doesNotContain(staffSecretNote)
                .doesNotContain(rotatedOldCombo);

        // 3. Guardian is blocked by FERPA Age-18 Transfer of Rights until adult student grants consent.
        PortalLockerParkingSummary blockedParent =
                parkingPermitService.loadPortalSummary(ds, guardianUser, adultStudent);
        assertThat(blockedParent.allowed()).isFalse();
        assertThat(blockedParent.accessStatus()).isEqualTo("AGE_18_CONSENT_REQUIRED");
        assertThat(blockedParent.locker()).isNull();
        assertThat(blockedParent.parkingPermit()).isNull();

        portalAccessService.grantAdultFerpaConsent(
                ds, adultStudentUser, adultStudent, guardianId, "student_consent",
                LocalDate.of(2027, 6, 30), "Adult student approved parent access");

        PortalLockerParkingSummary allowedParent =
                parkingPermitService.loadPortalSummary(ds, guardianUser, adultStudent);
        assertThat(allowedParent.allowed()).isTrue();
        assertThat(allowedParent.locker()).isNotNull();
        assertThat(allowedParent.locker().lockerNumber()).isEqualTo("410");
        assertThat(allowedParent.parkingPermit()).isNotNull();
        assertThat(allowedParent.parkingPermit().permitNumber()).isEqualTo("ARTS-01");
        assertThat(allowedParent.toString())
                .doesNotContain(staffSecretNote)
                .doesNotContain(rotatedOldCombo);
    }

    // ---- Helpers -------------------------------------------------------------------------------------------

    private static void ensureFeesModuleEnabled(boolean enabled) {
        int updated = jdbc.sql("UPDATE dbo.district_modules SET enabled = ? WHERE module_key = N'fees'")
                .param(enabled)
                .update();
        if (updated == 0) {
            jdbc.sql("INSERT INTO dbo.district_modules (module_key, enabled) VALUES (N'fees', ?)")
                    .param(enabled)
                    .update();
        }
    }

    private static long userWithRole(String email, String roleKey, Long schoolId) {
        long uid = insert("INSERT INTO dbo.users (email, display_name, status) VALUES (N'"
                + email + "', N'" + email + "', N'active')");
        jdbc.sql("""
                INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id, active)
                SELECT ?, r.id, ?, 1 FROM dbo.roles r WHERE r.role_key COLLATE DATABASE_DEFAULT = ?
                """).params(uid, schoolId, roleKey).update();
        if (schoolId != null) {
            jdbc.sql("INSERT INTO dbo.user_school_scopes (user_id, school_id) VALUES (?, ?)")
                    .params(uid, schoolId).update();
        }
        return uid;
    }

    private static long enrollStudent(
            long schoolId, String sisId, String first, String last, String grade, String birthDate) {
        long sid = insert("INSERT INTO dbo.students (school_id, sis_id, first_name, last_name, birth_date, grade_level, status) VALUES ("
                + schoolId + ", N'" + sisId + "', N'" + first + "', N'" + last + "', '"
                + birthDate + "', N'" + grade + "', N'active')");
        jdbc.sql("""
                INSERT INTO dbo.enrollments (student_id, school_id, school_year_id, grade_level, start_date, status, is_primary)
                VALUES (?, ?, ?, ?, '2026-08-25', N'active', 1)
                """).params(sid, schoolId, schoolYearId, grade).update();
        return sid;
    }

    private static long insert(String sql) {
        return jdbc.sql("SET NOCOUNT ON; " + sql + "; SELECT CAST(SCOPE_IDENTITY() AS BIGINT);")
                .query(Long.class)
                .single();
    }
}
