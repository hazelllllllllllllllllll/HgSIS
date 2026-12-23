package org.hydrogen.domain.attendance;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.zaxxer.hikari.HikariDataSource;
import java.math.BigDecimal;
import java.sql.Date;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.Set;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.migration.HydrogenMigrator;
import org.hydrogen.db.test.SharedSqlServer;
import org.hydrogen.domain.attendance.ElementaryRollCallModels.ElementaryRollCallAccessDeniedException;
import org.hydrogen.domain.attendance.ElementaryRollCallModels.HomeroomSheet;
import org.hydrogen.domain.attendance.ElementaryRollCallModels.HomeroomStudentRow;
import org.hydrogen.domain.attendance.ElementaryRollCallModels.KitchenLunchRollup;
import org.hydrogen.domain.attendance.ElementaryRollCallModels.KitchenRoomRow;
import org.hydrogen.domain.attendance.ElementaryRollCallModels.StudentRollCallEntry;
import org.hydrogen.domain.attendance.ElementaryRollCallModels.SubmitHomeroomRequest;
import org.hydrogen.domain.attendance.ElementaryRollCallModels.SubmitHomeroomResult;
import org.hydrogen.domain.roles.StudentScopeService;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Live SQL Server 2022 integration tests for Elementary AM/PM Roll-Call + 1-Click Lunch Count &amp; Kitchen Rollup
 * ({@code V088}, {@link ElementaryRollCallService}):
 * <ul>
 *   <li>Teacher section-scope and building kitchen-rollup authorization boundaries;</li>
 *   <li>Atomic AM/PM submission writing {@code dbo.elementary_ampm_marks}, mirroring to
 *       {@code dbo.attendance_records} + {@code dbo.attendance_submissions}, and computing
 *       {@code dbo.daily_attendances} rollup (AM+PM present = {@code present}, single slot = {@code half_day_present},
 *       both absent = {@code absent_unexcused}/{@code absent_excused});</li>
 *   <li>Strict preservation of {@code dbo.daily_attendances.clerk_override = 1};</li>
 *   <li>Automatic AM-absent lunch exclusion, {@code dbo.daily_lunch_counts} upsert, {@code V026}
 *       {@code dbo.cafeteria_classroom_counts} bridge sync (including graceful fallback without menu cycles),
 *       and {@link ElementaryRollCallService#loadKitchenLunchRollup} building totals.</li>
 * </ul>
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class ElementaryRollCallServiceTest {

    private static final ZoneId DISTRICT_ZONE = ZoneId.of("America/Detroit");
    private static final LocalDate SERVICE_DATE = LocalDate.of(2026, 11, 18); // Wednesday
    private static final Instant FIXED_0845_EST = Instant.parse("2026-11-18T13:45:00Z");

    private static String dbName;
    private static HikariDataSource ds;
    private static JdbcClient jdbc;
    private static ElementaryRollCallService rollCallService;

    private static long schoolA;
    private static long schoolB;
    private static long sectionA1;
    private static long sectionA2;
    private static long sectionB1;

    private static long principalA;
    private static long cafeteriaMgrA;
    private static long teacherA1;
    private static long teacherA2;

    private static long stuFullDay;
    private static long stuHalfDay;
    private static long stuAbsent;
    private static long stuHomeLunch;
    private static long stuClerkOverride;
    private static long stuRoom2Hot;
    private static long stuRoom2Milk;

    private static long hotCycleId;
    private static long coldCycleId;
    private static long sackCycleId;
    private static long milkCycleId;

    @BeforeAll
    static void setUp() {
        dbName = SharedSqlServer.createDatabase("elem_rollcall");
        TenantDescriptor tenant = new TenantDescriptor(
                "elem-rc",
                "Maple Elementary District",
                Set.of("elem-rc.test"),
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
        ds.setMaximumPoolSize(8);
        jdbc = JdbcClient.create(ds);

        AttendanceSettings settings = AttendanceSettings.defaults()
                .withClock(Clock.fixed(FIXED_0845_EST, DISTRICT_ZONE));
        AttendanceAccessService accessService = new AttendanceAccessService(new StudentScopeService(), settings);
        AttendanceCodeRepository codeRepo = new AttendanceCodeRepository();
        rollCallService = new ElementaryRollCallService(accessService, codeRepo, settings);

        long district = insert(
                "INSERT INTO dbo.districts (slug, name) VALUES (N'elem-rc', N'Maple Elementary District')");
        schoolA = insert(
                "INSERT INTO dbo.schools (district_id, name, state_school_code, attendance_mode, am_rollcall_cutoff, pm_rollcall_cutoff, lunch_count_enabled) "
                        + "VALUES (" + district + ", N'Maple Elementary', N'08201', N'elementary_ampm', '08:30:00', '13:00:00', 1)");
        schoolB = insert(
                "INSERT INTO dbo.schools (district_id, name, state_school_code, attendance_mode, lunch_count_enabled) "
                        + "VALUES (" + district + ", N'Cedar Elementary', N'08202', N'elementary_ampm', 1)");
        long yearId = insert(
                "INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) "
                        + "VALUES (N'2026-27', '2026-08-25', '2027-06-15', 1)");
        long termId = insert(
                "INSERT INTO dbo.terms (school_year_id, name, starts_on, ends_on) "
                        + "VALUES (" + yearId + ", N'Full Year', '2026-08-25', '2027-06-15')");

        principalA = userWithRole("principal.a@elem.test", "Principal Maple", "school_admin", schoolA);
        cafeteriaMgrA = userWithRole("caf.mgr@elem.test", "Chef Morales", "cafeteria_manager", schoolA);
        teacherA1 = userWithRole("teacher1@elem.test", "Ms. Patel", "teacher", schoolA);
        teacherA2 = userWithRole("teacher2@elem.test", "Mr. Brooks", "teacher", schoolA);

        long bellA = insert("INSERT INTO dbo.bell_schedules (school_id, school_year_id, name, is_default) VALUES ("
                + schoolA + ", " + yearId + ", N'Maple Regular', 1)");
        long hrPeriod = insert("INSERT INTO dbo.bell_periods (bell_schedule_id, period_number, code, name, starts_at, ends_at, instructional_minutes, is_homeroom, sort_order) VALUES ("
                + bellA + ", 1, N'HR', N'Homeroom', '08:00:00', '08:45:00', 45, 1, 1)");

        long courseA = insert("INSERT INTO dbo.courses (district_id, school_id, course_code, title, credits) VALUES ("
                + district + ", " + schoolA + ", N'HR3', N'Grade 3 Homeroom', 0.00)");
        long courseB = insert("INSERT INTO dbo.courses (district_id, school_id, course_code, title, credits) VALUES ("
                + district + ", " + schoolB + ", N'HR4', N'Grade 4 Homeroom', 0.00)");

        sectionA1 = insert(
                "INSERT INTO dbo.sections (school_year_id, term_id, school_id, course_id, section_number, bell_period_id, room, takes_attendance, active) VALUES ("
                        + yearId + ", " + termId + ", " + schoolA + ", " + courseA + ", N'01', " + hrPeriod + ", N'Room 104', 1, 1)");
        sectionA2 = insert(
                "INSERT INTO dbo.sections (school_year_id, term_id, school_id, course_id, section_number, bell_period_id, room, takes_attendance, active) VALUES ("
                        + yearId + ", " + termId + ", " + schoolA + ", " + courseA + ", N'02', " + hrPeriod + ", N'Room 105', 1, 1)");
        sectionB1 = insert(
                "INSERT INTO dbo.sections (school_year_id, term_id, school_id, course_id, section_number, room, takes_attendance, active) VALUES ("
                        + yearId + ", " + termId + ", " + schoolB + ", " + courseB + ", N'01', N'Room 201', 1, 1)");

        jdbc.sql("INSERT INTO dbo.section_teachers (section_id, user_id, teacher_role, active) VALUES (?, ?, N'primary', 1)")
                .params(sectionA1, teacherA1).update();
        jdbc.sql("INSERT INTO dbo.section_teachers (section_id, user_id, teacher_role, active) VALUES (?, ?, N'primary', 1)")
                .params(sectionA2, teacherA2).update();

        stuFullDay = studentInSection(schoolA, yearId, sectionA1, "ERC-101", "9970200101", "Aria", "Chen", "03");
        stuHalfDay = studentInSection(schoolA, yearId, sectionA1, "ERC-102", "9970200102", "Noah", "Diaz", "03");
        stuAbsent = studentInSection(schoolA, yearId, sectionA1, "ERC-103", "9970200103", "Liam", "Grant", "03");
        stuHomeLunch = studentInSection(schoolA, yearId, sectionA1, "ERC-104", "9970200104", "Zoe", "Haddad", "03");
        stuClerkOverride = studentInSection(schoolA, yearId, sectionA1, "ERC-105", "9970200105", "Owen", "Kim", "03");

        stuRoom2Hot = studentInSection(schoolA, yearId, sectionA2, "ERC-201", "9970200201", "Mila", "Lopez", "03");
        stuRoom2Milk = studentInSection(schoolA, yearId, sectionA2, "ERC-202", "9970200202", "Eli", "Reed", "03");

        // Pre-seed clerk_override = 1 on stuClerkOverride so teacher submission MUST preserve it!
        Long excusedCodeId = jdbc.sql("SELECT id FROM dbo.attendance_codes WHERE code = N'E'")
                .query(Long.class).single();
        jdbc.sql("""
                INSERT INTO dbo.daily_attendances (
                    student_id, home_school_id, attendance_date, daily_status,
                    minutes_present, minutes_scheduled, attendance_ratio,
                    clerk_override, override_code_id, override_by_user_id
                ) VALUES (?, ?, ?, N'absent_excused', 0, 360, 0.0000, 1, ?, ?)
                """).params(stuClerkOverride, schoolA, Date.valueOf(SERVICE_DATE), excusedCodeId, principalA).update();

        // Seed V026 cafeteria_school_settings, menu items, and menu cycles for SERVICE_DATE at schoolA
        jdbc.sql("""
                INSERT INTO dbo.cafeteria_school_settings (
                    school_id, classroom_lunch_count_enabled, lunch_count_cutoff_time
                ) VALUES (?, 1, '09:15:00')
                """).param(schoolA).update();

        long hotItem = insert("INSERT INTO dbo.cafeteria_menu_items (school_id, item_code, display_name, category, is_reimbursable, meal_period, paid_price_cents) VALUES ("
                + schoolA + ", N'LUNCH-HOT', N'Hot Entree', N'reimbursable_lunch', 1, N'lunch', 325)");
        long coldItem = insert("INSERT INTO dbo.cafeteria_menu_items (school_id, item_code, display_name, category, is_reimbursable, meal_period, paid_price_cents) VALUES ("
                + schoolA + ", N'LUNCH-COLD', N'Cold Sandwich', N'reimbursable_lunch', 1, N'lunch', 325)");
        long sackItem = insert("INSERT INTO dbo.cafeteria_menu_items (school_id, item_code, display_name, category, is_reimbursable, meal_period, paid_price_cents) VALUES ("
                + schoolA + ", N'LUNCH-SACK', N'Sack Lunch', N'reimbursable_lunch', 1, N'lunch', 325)");
        long milkItem = insert("INSERT INTO dbo.cafeteria_menu_items (school_id, item_code, display_name, category, is_reimbursable, meal_period, paid_price_cents) VALUES ("
                + schoolA + ", N'LUNCH-MILK', N'Milk Only', N'alacarte_milk', 0, N'lunch', 75)");

        hotCycleId = insert("INSERT INTO dbo.cafeteria_menu_cycles (school_id, service_date, meal_period, menu_item_id, option_label, short_code, available_for_classroom_count, sort_order, active) VALUES ("
                + schoolA + ", '" + SERVICE_DATE + "', N'lunch', " + hotItem + ", N'Hot Pasta', N'hot', 1, 10, 1)");
        coldCycleId = insert("INSERT INTO dbo.cafeteria_menu_cycles (school_id, service_date, meal_period, menu_item_id, option_label, short_code, available_for_classroom_count, sort_order, active) VALUES ("
                + schoolA + ", '" + SERVICE_DATE + "', N'lunch', " + coldItem + ", N'Cold Turkey Wrap', N'cold', 1, 20, 1)");
        sackCycleId = insert("INSERT INTO dbo.cafeteria_menu_cycles (school_id, service_date, meal_period, menu_item_id, option_label, short_code, available_for_classroom_count, sort_order, active) VALUES ("
                + schoolA + ", '" + SERVICE_DATE + "', N'lunch', " + sackItem + ", N'Sack Lunch', N'sack', 1, 30, 1)");
        milkCycleId = insert("INSERT INTO dbo.cafeteria_menu_cycles (school_id, service_date, meal_period, menu_item_id, option_label, short_code, available_for_classroom_count, sort_order, active) VALUES ("
                + schoolA + ", '" + SERVICE_DATE + "', N'lunch', " + milkItem + ", N'Milk Carton', N'milk', 1, 40, 1)");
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
    void sectionScopeAndKitchenRollupAuthorizationAreEnforced() {
        // Unassigned teacher cannot load or submit another teacher's homeroom.
        assertThatThrownBy(() -> rollCallService.loadHomeroomSheet(ds, teacherA2, sectionA1, SERVICE_DATE))
                .isInstanceOf(ElementaryRollCallAccessDeniedException.class);
        assertThatThrownBy(() -> rollCallService.submitHomeroomRollCall(
                ds, teacherA2, sectionA1, SERVICE_DATE,
                new SubmitHomeroomRequest("AM", List.of(), null)))
                .isInstanceOf(ElementaryRollCallAccessDeniedException.class);
        assertThatThrownBy(() -> rollCallService.loadHomeroomSheet(ds, teacherA1, sectionB1, SERVICE_DATE))
                .isInstanceOf(ElementaryRollCallAccessDeniedException.class);

        // Teacher cannot view building-wide kitchen rollup.
        assertThatThrownBy(() -> rollCallService.loadKitchenLunchRollup(ds, teacherA1, schoolA, SERVICE_DATE))
                .isInstanceOf(ElementaryRollCallAccessDeniedException.class);

        // Principal A cannot view schoolB kitchen rollup.
        assertThatThrownBy(() -> rollCallService.loadKitchenLunchRollup(ds, principalA, schoolB, SERVICE_DATE))
                .isInstanceOf(ElementaryRollCallAccessDeniedException.class);

        // Assigned teacher CAN load their own sheet and sees clerk-override lock indicator.
        HomeroomSheet sheet = rollCallService.loadHomeroomSheet(ds, teacherA1, sectionA1, SERVICE_DATE);
        assertThat(sheet.section().sectionId()).isEqualTo(sectionA1);
        assertThat(sheet.section().lunchCountEnabled()).isTrue();
        assertThat(sheet.roster()).hasSize(5);
        HomeroomStudentRow overrideRow = sheet.roster().stream()
                .filter(r -> r.studentId() == stuClerkOverride)
                .findFirst()
                .orElseThrow();
        assertThat(overrideRow.dailyClerkOverride()).isTrue();
        assertThat(overrideRow.clerkLocked()).isTrue();
        assertThat(overrideRow.amAbsent()).isTrue();
    }

    @Test
    @Order(2)
    void submitHomeroomWritesAmPmDailyRollupPreservesClerkOverrideExcludesAbsentAndSyncsCafeteria() {
        SubmitHomeroomRequest request = new SubmitHomeroomRequest(
                "BOTH",
                List.of(
                        new StudentRollCallEntry(stuFullDay, "P", "P", "hot"),
                        new StudentRollCallEntry(stuHalfDay, "P", "A", "cold"),
                        new StudentRollCallEntry(stuAbsent, "A", "A", "sack"),
                        new StudentRollCallEntry(stuHomeLunch, "P", "P", "home"),
                        new StudentRollCallEntry(stuClerkOverride, "P", "P", "milk")),
                "Room 104 field trip reminder");

        SubmitHomeroomResult result = rollCallService.submitHomeroomRollCall(
                ds, teacherA1, sectionA1, SERVICE_DATE, request);

        assertThat(result.ok()).isTrue();
        assertThat(result.submissionId()).isNotNull().isPositive();
        assertThat(result.dailyLunchCountId()).isNotNull().isPositive();
        assertThat(result.cafeteriaMenuCycleAvailable()).isTrue();
        assertThat(result.skippedLockedCount()).isEqualTo(1);
        assertThat(result.skippedLockedStudentIds()).containsExactly(stuClerkOverride);

        // 1. Lunch totals exclude both AM-absent stuAbsent (attempted 'sack') AND clerk-override absent stuClerkOverride.
        assertThat(result.totals().hotCount()).isEqualTo(1);
        assertThat(result.totals().coldCount()).isEqualTo(1);
        assertThat(result.totals().sackCount()).isZero();
        assertThat(result.totals().milkCount()).isZero();
        assertThat(result.totals().homeCount()).isEqualTo(1);
        assertThat(result.totals().totalMeals()).isEqualTo(2);
        assertThat(result.totals().excludedAbsentCount()).isEqualTo(2);

        // 2. Verify dbo.elementary_ampm_marks cleared stuAbsent's lunch_choice.
        String absentLunch = jdbc.sql("""
                SELECT lunch_choice
                FROM dbo.elementary_ampm_marks
                WHERE student_id = ? AND section_id = ? AND attendance_date = ? AND session_slot = N'AM'
                """).params(stuAbsent, sectionA1, Date.valueOf(SERVICE_DATE)).query(String.class).optional().orElse(null);
        assertThat(absentLunch).isNull();

        // 3. Verify dbo.attendance_records + dbo.attendance_submissions mirrored.
        int recordCount = jdbc.sql("""
                SELECT COUNT(*) FROM dbo.attendance_records
                WHERE section_id = ? AND attendance_date = ?
                """).params(sectionA1, Date.valueOf(SERVICE_DATE)).query(Integer.class).single();
        assertThat(recordCount).isEqualTo(4); // 4 unlocked students

        int subCount = jdbc.sql("""
                SELECT COUNT(*) FROM dbo.attendance_submissions
                WHERE section_id = ? AND attendance_date = ?
                """).params(sectionA1, Date.valueOf(SERVICE_DATE)).query(Integer.class).single();
        assertThat(subCount).isEqualTo(1);

        // 4. Verify dbo.daily_attendances rollup rules AND clerk_override = 1 preservation.
        assertDailyAttendance(stuFullDay, "present", 360, new BigDecimal("1.0000"), false);
        assertDailyAttendance(stuHalfDay, "half_day_present", 180, new BigDecimal("0.5000"), false);
        assertDailyAttendance(stuAbsent, "absent_unexcused", 0, new BigDecimal("0.0000"), false);
        assertDailyAttendance(stuHomeLunch, "present", 360, new BigDecimal("1.0000"), false);
        assertDailyAttendance(stuClerkOverride, "absent_excused", 0, new BigDecimal("0.0000"), true);

        // 5. Verify dbo.daily_lunch_counts row persisted with synced_to_cafeteria_at populated.
        String lunchRow = jdbc.sql("""
                SELECT CONCAT(hot_count, N'|', cold_count, N'|', sack_count, N'|', milk_count, N'|',
                              home_count, N'|', excluded_absent_count, N'|',
                              CASE WHEN synced_to_cafeteria_at IS NOT NULL THEN N'synced' ELSE N'unsynced' END)
                FROM dbo.daily_lunch_counts
                WHERE id = ?
                """).param(result.dailyLunchCountId()).query(String.class).single();
        assertThat(lunchRow).isEqualTo("1|1|0|0|1|2|synced");

        // 6. Verify V026 dbo.cafeteria_classroom_counts bridge sync.
        assertCafeteriaClassroomCount(stuFullDay, "menu_option", hotCycleId);
        assertCafeteriaClassroomCount(stuHalfDay, "menu_option", coldCycleId);
        assertCafeteriaClassroomCount(stuHomeLunch, "brought_from_home", null);
        int absentInCafeteria = jdbc.sql("""
                SELECT COUNT(*) FROM dbo.cafeteria_classroom_counts
                WHERE student_id IN (?, ?) AND service_date = ?
                """).params(stuAbsent, stuClerkOverride, Date.valueOf(SERVICE_DATE)).query(Integer.class).single();
        assertThat(absentInCafeteria).isZero();

        // 7. Audit trigger wrote dbo.record_changes with actor_user_id = teacherA1.
        int lunchAudits = jdbc.sql("""
                SELECT COUNT(*) FROM dbo.record_changes
                WHERE table_name = N'daily_lunch_counts' AND record_id = ? AND actor_user_id = ?
                """).params(result.dailyLunchCountId(), teacherA1).query(Integer.class).single();
        assertThat(lunchAudits).isGreaterThanOrEqualTo(1);
    }

    @Test
    @Order(3)
    void resubmissionUpsertsAndKitchenRollupAggregatesBuildingTotalsAndHandlesMissingMenuCycles() {
        // Resubmit sectionA1: mark stuFullDay AM+PM absent (must delete prior cafeteria_classroom_counts row)
        // and switch stuHalfDay to sack lunch.
        SubmitHomeroomResult updated = rollCallService.submitHomeroomRollCall(
                ds, teacherA1, sectionA1, SERVICE_DATE,
                new SubmitHomeroomRequest(
                        "BOTH",
                        List.of(
                                new StudentRollCallEntry(stuFullDay, "A", "A", "hot"),
                                new StudentRollCallEntry(stuHalfDay, "P", "A", "sack"),
                                new StudentRollCallEntry(stuAbsent, "A", "A", null),
                                new StudentRollCallEntry(stuHomeLunch, "P", "P", "home"),
                                new StudentRollCallEntry(stuClerkOverride, "P", "P", "milk")),
                        "Updated count"));

        assertThat(updated.ok()).isTrue();
        assertThat(updated.totals().hotCount()).isZero();
        assertThat(updated.totals().coldCount()).isZero();
        assertThat(updated.totals().sackCount()).isEqualTo(1);
        assertThat(updated.totals().homeCount()).isEqualTo(1);
        assertThat(updated.totals().totalMeals()).isEqualTo(1);
        assertThat(updated.totals().excludedAbsentCount()).isEqualTo(3);

        // Upsert kept strictly 1 row in dbo.daily_lunch_counts for (schoolA, sectionA1, SERVICE_DATE).
        int roomCountRows = jdbc.sql("""
                SELECT COUNT(*) FROM dbo.daily_lunch_counts
                WHERE school_id = ? AND section_id = ? AND service_date = ?
                """).params(schoolA, sectionA1, Date.valueOf(SERVICE_DATE)).query(Integer.class).single();
        assertThat(roomCountRows).isEqualTo(1);

        // stuFullDay was removed from cafeteria_classroom_counts and stuHalfDay moved to sackCycleId.
        int fullDayCafRows = jdbc.sql("""
                SELECT COUNT(*) FROM dbo.cafeteria_classroom_counts
                WHERE student_id = ? AND service_date = ?
                """).params(stuFullDay, Date.valueOf(SERVICE_DATE)).query(Integer.class).single();
        assertThat(fullDayCafRows).isZero();
        assertCafeteriaClassroomCount(stuHalfDay, "menu_option", sackCycleId);

        // Submit sectionA2 (Room 105) as teacherA2: 1 hot, 1 milk.
        SubmitHomeroomResult room2 = rollCallService.submitHomeroomRollCall(
                ds, teacherA2, sectionA2, SERVICE_DATE,
                new SubmitHomeroomRequest(
                        "AM",
                        List.of(
                                new StudentRollCallEntry(stuRoom2Hot, "P", null, "hot"),
                                new StudentRollCallEntry(stuRoom2Milk, "P", null, "milk")),
                        null));
        assertThat(room2.ok()).isTrue();
        assertCafeteriaClassroomCount(stuRoom2Hot, "menu_option", hotCycleId);
        assertCafeteriaClassroomCount(stuRoom2Milk, "menu_option", milkCycleId);

        // Verify loadKitchenLunchRollup totals across BOTH homerooms for cafeteriaMgrA.
        KitchenLunchRollup rollup = rollCallService.loadKitchenLunchRollup(ds, cafeteriaMgrA, schoolA, SERVICE_DATE);
        assertThat(rollup.schoolId()).isEqualTo(schoolA);
        assertThat(rollup.schoolName()).isEqualTo("Maple Elementary");
        assertThat(rollup.totalRooms()).isEqualTo(2);
        assertThat(rollup.submittedRooms()).isEqualTo(2);
        assertThat(rollup.pendingRooms()).isZero();
        assertThat(rollup.buildingTotals().hotCount()).isEqualTo(1);
        assertThat(rollup.buildingTotals().coldCount()).isZero();
        assertThat(rollup.buildingTotals().sackCount()).isEqualTo(1);
        assertThat(rollup.buildingTotals().milkCount()).isEqualTo(1);
        assertThat(rollup.buildingTotals().homeCount()).isEqualTo(1);
        assertThat(rollup.buildingTotals().totalMeals()).isEqualTo(2); // hot + cold + sack
        assertThat(rollup.buildingTotals().excludedAbsentCount()).isEqualTo(3);
        assertThat(rollup.rooms()).extracting(KitchenRoomRow::sectionId).containsExactlyInAnyOrder(sectionA1, sectionA2);
        assertThat(rollup.rooms()).allSatisfy(r -> {
            assertThat(r.submitted()).isTrue();
            assertThat(r.submittedAt()).isNotNull();
        });

        // Graceful fallback on a date with NO cafeteria_menu_cycles rows: still upserts daily_lunch_counts
        // and syncs brought_from_home without violating ck_caf_clc_cycle_req.
        LocalDate noMenuDate = SERVICE_DATE.plusDays(1);
        SubmitHomeroomResult noMenuResult = rollCallService.submitHomeroomRollCall(
                ds, teacherA1, sectionA1, noMenuDate,
                new SubmitHomeroomRequest(
                        "AM",
                        List.of(
                                new StudentRollCallEntry(stuFullDay, "P", null, "hot"),
                                new StudentRollCallEntry(stuHomeLunch, "P", null, "home")),
                        null));
        assertThat(noMenuResult.ok()).isTrue();
        assertThat(noMenuResult.cafeteriaMenuCycleAvailable()).isFalse();
        assertThat(noMenuResult.totals().hotCount()).isEqualTo(1);
        assertThat(noMenuResult.totals().homeCount()).isEqualTo(1);
        assertThat(noMenuResult.cafeteriaSyncedCount()).isEqualTo(1); // brought_from_home synced
    }

    // ---- Helpers -------------------------------------------------------------------------------------------

    private static void assertDailyAttendance(
            long studentId, String expectedStatus, int expectedMinutes, BigDecimal expectedRatio, boolean expectedOverride) {
        record DailyRow(String status, int minutes, BigDecimal ratio, boolean override) {}
        DailyRow row = jdbc.sql("""
                SELECT daily_status, minutes_present, attendance_ratio, clerk_override
                FROM dbo.daily_attendances
                WHERE student_id = ? AND attendance_date = ?
                """).params(studentId, Date.valueOf(SERVICE_DATE))
                .query((rs, n) -> new DailyRow(
                        rs.getString("daily_status"),
                        rs.getInt("minutes_present"),
                        rs.getBigDecimal("attendance_ratio"),
                        rs.getBoolean("clerk_override")))
                .single();
        assertThat(row.status()).isEqualTo(expectedStatus);
        assertThat(row.minutes()).isEqualTo(expectedMinutes);
        assertThat(row.ratio()).isEqualByComparingTo(expectedRatio);
        assertThat(row.override()).isEqualTo(expectedOverride);
    }

    private static void assertCafeteriaClassroomCount(long studentId, String expectedType, Long expectedCycleId) {
        record CafRow(String type, Long cycleId) {}
        CafRow row = jdbc.sql("""
                SELECT choice_type, menu_cycle_id
                FROM dbo.cafeteria_classroom_counts
                WHERE student_id = ? AND service_date = ?
                """).params(studentId, Date.valueOf(SERVICE_DATE))
                .query((rs, n) -> {
                    long cid = rs.getLong("menu_cycle_id");
                    boolean nullCycle = rs.wasNull();
                    return new CafRow(rs.getString("choice_type"), nullCycle ? null : cid);
                })
                .single();
        assertThat(row.type()).isEqualTo(expectedType);
        assertThat(row.cycleId()).isEqualTo(expectedCycleId);
    }

    private static long userWithRole(String email, String displayName, String roleKey, Long schoolId) {
        long uid = insert("INSERT INTO dbo.users (email, display_name, status) VALUES (N'"
                + email + "', N'" + displayName + "', N'active')");
        jdbc.sql("""
                INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id, active)
                SELECT ?, r.id, ?, 1 FROM dbo.roles r WHERE r.role_key = ?
                """).params(uid, schoolId, roleKey).update();
        if (schoolId != null) {
            jdbc.sql("INSERT INTO dbo.user_school_scopes (user_id, school_id) VALUES (?, ?)")
                    .params(uid, schoolId).update();
        }
        return uid;
    }

    private static long studentInSection(
            long schoolId, long yearId, long sectionId,
            String sisId, String uic, String first, String last, String grade) {
        long sid = insert(
                "INSERT INTO dbo.students (school_id, sis_id, uic, state_student_id, first_name, last_name, birth_date, grade_level, status) VALUES ("
                        + schoolId + ", N'" + sisId + "', N'" + uic + "', N'" + uic + "', N'"
                        + first + "', N'" + last + "', '2017-09-10', N'" + grade + "', N'active')");
        jdbc.sql("""
                INSERT INTO dbo.enrollments (student_id, school_id, school_year_id, grade_level, start_date, status, is_primary)
                VALUES (?, ?, ?, ?, '2026-08-25', N'active', 1)
                """).params(sid, schoolId, yearId, grade).update();
        jdbc.sql("INSERT INTO dbo.student_schedules (student_id, section_id, start_date, status) VALUES (?, ?, '2026-08-25', N'active')")
                .params(sid, sectionId).update();
        return sid;
    }

    private static long insert(String sql) {
        return jdbc.sql(sql + "; SELECT CAST(SCOPE_IDENTITY() AS BIGINT);").query(Long.class).single();
    }
}
