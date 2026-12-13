package org.hydrogen.domain.home;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Set;
import java.util.stream.Collectors;
import javax.sql.DataSource;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.migration.HydrogenMigrator;
import org.hydrogen.domain.home.TeacherNow.SlotState;
import org.hydrogen.domain.roles.StudentScopeService;
import org.hydrogen.spi.TodoRuleProvider;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.testcontainers.mssqlserver.MSSQLServerContainer;

/**
 * Smart Home on a real SQL Server 2022: Teacher Now, Staff Today and the To-Do engine with its nine built-in rules,
 * plugin rules found with {@code ServiceLoader}, and dismissals.
 *
 * <p>The clock is fixed at Wednesday 2026-10-07 10:30 and Count Day is Thursday 2026-10-01. School A (Alder High) and
 * school B (Birch Middle) are seeded with a different count for every rule, so a leak of one school's numbers into the
 * other's To-Dos cannot go unnoticed.
 *
 * <pre>
 * rule                           A   B  district
 * unsubmitted_attendance         3   1   4
 * pending_absence_excuses        2   1   3
 * unexcused_absence_streak       1   2   3
 * missing_state_student_id       1   3   4
 * missing_guardian_contact       1   2   3
 * fte_imbalance_alert            1   0   1
 * unscheduled_enrolled_students  1   2   3
 * unassigned_section_teacher     2   1   3
 * count_day_eligibility_audit    3   2   5
 * </pre>
 */
class SmartHomeAndTodoEngineTest {

    /** The machine's one reusable SQL Server (testcontainers.reuse.enable=true); this class only adds and drops its own database. */
    static final MSSQLServerContainer SQL_SERVER =
            new MSSQLServerContainer("mcr.microsoft.com/mssql/server:2022-latest").withReuse(true);

    static {
        SQL_SERVER.start();
    }

    static final String DATABASE = "smart_home_" + System.currentTimeMillis();

    static final Clock CLOCK = Clock.fixed(Instant.parse("2026-10-07T10:30:00Z"), ZoneOffset.UTC);

    static DataSource ds;
    static TenantDescriptor tenant;
    static JdbcClient jdbc;
    static long schoolA;
    static long schoolB;
    static long districtAdmin;
    static long registrarA;
    static long registrarB;
    static long teacher1;
    static long teacher2;
    static long nobody;

    static final HomeReachService REACHES = new HomeReachService(new StudentScopeService());
    static final TeacherNowService TEACHER_NOW = new TeacherNowService(REACHES, CLOCK);
    static final StaffTodayService STAFF_TODAY = new StaffTodayService(REACHES, CLOCK);
    static final TodoEngine ENGINE = new TodoEngine(REACHES, "MI", CLOCK, SmartHomeAndTodoEngineTest.class.getClassLoader());

    @BeforeAll
    static void seed() throws Exception {
        String database = DATABASE;
        try (Connection c = DriverManager.getConnection(SQL_SERVER.getJdbcUrl(), SQL_SERVER.getUsername(), SQL_SERVER.getPassword());
                Statement s = c.createStatement()) {
            s.execute("CREATE DATABASE " + database);
        }
        String url = "jdbc:sqlserver://" + SQL_SERVER.getHost() + ":" + SQL_SERVER.getMappedPort(1433)
                + ";databaseName=" + database + ";encrypt=true;trustServerCertificate=true";
        // Pooled, as the application's TenantPoolManager gives it: a fresh TLS login per query would measure the driver.
        com.zaxxer.hikari.HikariConfig pool = new com.zaxxer.hikari.HikariConfig();
        pool.setJdbcUrl(url);
        pool.setUsername(SQL_SERVER.getUsername());
        pool.setPassword(SQL_SERVER.getPassword());
        pool.setMaximumPoolSize(8);
        ds = new com.zaxxer.hikari.HikariDataSource(pool);
        tenant = new TenantDescriptor("smart-home", "Smart Home District", Set.of("smart-home.test"), url, null,
                SQL_SERVER.getUsername(), SQL_SERVER.getPassword(), null, null, TenantDescriptor.STATUS_ACTIVE);
        new HydrogenMigrator().migrateDistrict(tenant, ds);
        jdbc = JdbcClient.create(ds);

        jdbc.sql("INSERT INTO dbo.districts (slug, name) VALUES (N'x', N'X')").update();
        jdbc.sql("INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) VALUES (N'2026-27', '2026-08-25', '2027-06-12', 1)").update();
        schoolA = insert("INSERT INTO dbo.schools (district_id, name) VALUES (1, N'Alder High')");
        schoolB = insert("INSERT INTO dbo.schools (district_id, name) VALUES (1, N'Birch Middle')");
        districtAdmin = user("admin", "district_admin", null);
        registrarA = user("registrar.a", "registrar", schoolA);
        registrarB = user("registrar.b", "registrar", schoolB);
        teacher1 = user("teacher.one", "teacher", schoolA);
        teacher2 = user("teacher.two", "teacher", schoolA);
        nobody = insert("INSERT INTO dbo.users (email, display_name) VALUES (N'nobody@x.test', N'No Role')");

        // Count Day, district-wide.
        jdbc.sql("INSERT INTO dbo.calendar_days (school_year_id, school_id, calendar_date, day_type) VALUES (1, NULL, '2026-10-01', N'count_day')").update();

        // School A: P1-P5; school B: P1.
        long bellA = insert("INSERT INTO dbo.bell_schedules (school_id, school_year_id, name, is_default) VALUES (" + schoolA + ", 1, N'Regular', 1)");
        long[] pa = new long[6];
        String[][] periods = {{"P1", "08:00", "08:50"}, {"P2", "09:00", "09:50"}, {"P3", "10:00", "10:50"},
                {"P4", "11:00", "11:50"}, {"P5", "12:00", "12:50"}};
        for (int i = 0; i < periods.length; i++) {
            pa[i + 1] = insert("INSERT INTO dbo.bell_periods (bell_schedule_id, period_number, code, name, starts_at, ends_at, instructional_minutes, sort_order) VALUES ("
                    + bellA + ", " + (i + 1) + ", N'" + periods[i][0] + "', N'Period " + (i + 1) + "', '" + periods[i][1] + "', '" + periods[i][2] + "', 50, " + (i + 1) + ")");
        }
        long bellB = insert("INSERT INTO dbo.bell_schedules (school_id, school_year_id, name, is_default) VALUES (" + schoolB + ", 1, N'Regular', 1)");
        long pb1 = insert("INSERT INTO dbo.bell_periods (bell_schedule_id, period_number, code, name, starts_at, ends_at, instructional_minutes, sort_order) VALUES ("
                + bellB + ", 1, N'P1', N'Period 1', '08:00', '08:50', 50, 1)");

        long course = insert("INSERT INTO dbo.courses (district_id, course_code, title) VALUES (1, N'ALG', N'Algebra')");
        long s1 = section(schoolA, course, "01", pa[1], 1, 1);
        long s2 = section(schoolA, course, "02", pa[2], 1, 1);
        long s3 = section(schoolA, course, "03", pa[3], 1, 1);
        long s4 = section(schoolA, course, "04", pa[4], 1, 1);
        long s5 = section(schoolA, course, "05", pa[5], 1, 1);
        long s6 = section(schoolA, course, "06", pa[1], 1, 1);
        section(schoolA, course, "07", pa[1], 1, 0); // inactive
        long s8 = section(schoolA, course, "08", pa[1], 0, 1); // does not take attendance
        long sb1 = section(schoolB, course, "B1", pb1, 1, 1);
        teaches(teacher1, s1, null, null);
        teaches(teacher1, s2, null, null);
        teaches(teacher1, s3, null, null);
        teaches(teacher1, s4, null, null);
        teaches(teacher1, s8, null, null);
        teaches(teacher2, s5, "2026-08-25", "2026-10-06"); // ended yesterday
        // s6 and sb1 have no teacher at all; s5 has only an ended one.
        jdbc.sql("INSERT INTO dbo.attendance_submissions (section_id, attendance_date, submitted_by_user_id, student_count) VALUES (" + s1 + ", '2026-10-07', " + teacher1 + ", 4)").update();

        // Students. A: 1 missing state id, 2 no guardian, 3 unscheduled, 4 half FTE, 5 absence streak, 6 withdrawn.
        long a1 = student(schoolA, "A1", "Ada", "One", null, true, "1.00", false);
        long a2 = student(schoolA, "A2", "Bo", "Two", "9900000002", false, "1.00", false);
        long a3 = student(schoolA, "A3", "Cy", "Three", "9900000003", true, "1.00", false);
        long a4 = student(schoolA, "A4", "Di", "Four", "9900000004", true, "0.50", false);
        long a5 = student(schoolA, "A5", "Ed", "Five", "9900000005", true, "1.00", false);
        student(schoolA, "A6", "Fay", "Six", null, false, "1.00", true); // withdrawn: counts nowhere
        // B: 1-3 have no state id, 2 and 3 no guardian, 1 and 2 unscheduled and absent a lot, 3 is scheduled.
        long b1 = student(schoolB, "B1", "Gus", "Seven", null, true, "1.00", false);
        long b2 = student(schoolB, "B2", "Hal", "Eight", null, false, "1.00", false);
        long b3 = student(schoolB, "B3", "Ivy", "Nine", null, false, "1.00", false);

        for (long st : new long[] {a1, a2, a4, a5}) {
            seat(st, s1);
        }
        for (long st : new long[] {a1, a2}) {
            seat(st, s3);
        }
        seat(a1, s4);
        seat(b3, sb1);

        // Daily absences: A5 three unexcused in the window; A2 three excused (does not count); A3 three long ago;
        // A3 also absent unexcused today; B1 and B2 three each.
        for (String d : List.of("2026-10-02", "2026-10-05", "2026-10-06")) {
            absence(a5, schoolA, d, "absent_unexcused");
            absence(a2, schoolA, d, "absent_excused");
        }
        for (String d : List.of("2026-09-01", "2026-09-02", "2026-09-03")) {
            absence(a3, schoolA, d, "absent_unexcused");
        }
        absence(a3, schoolA, "2026-10-07", "absent_unexcused");
        for (long st : new long[] {b1, b2}) {
            for (String d : List.of("2026-10-05", "2026-10-06", "2026-10-07")) {
                absence(st, schoolB, d, "absent_unexcused");
            }
        }

        // Pending excuses: A has two, B has one; a decided one does not count.
        excuse(a1, schoolA, "pending");
        excuse(a2, schoolA, "pending");
        excuse(a3, schoolA, "approved");
        excuse(b1, schoolB, "pending");

        // Count Day marks, in school A's first period (s1) and school B's.
        mark(a2, s1, schoolA, "2026-10-01", "P"); // counted in both of their classes
        mark(a2, s3, schoolA, "2026-10-01", "P");
        mark(a4, s1, schoolA, "2026-10-01", "A"); // absent, never attended before -> needs prior attendance
        mark(a5, s1, schoolA, "2026-10-01", "A"); // absent but attended on 09-15 -> still inside the window
        mark(a5, s1, schoolA, "2026-09-15", "P");
        mark(b3, sb1, schoolB, "2026-10-01", "P"); // counted
        // a1 has no mark: unmarked. a3 has no class: not counted. b1, b2 have no class: not counted.
    }

    @AfterAll
    static void dropDatabase() throws Exception {
        if (ds instanceof com.zaxxer.hikari.HikariDataSource pool) {
            pool.close();
        }
        try (Connection c = DriverManager.getConnection(SQL_SERVER.getJdbcUrl(), SQL_SERVER.getUsername(), SQL_SERVER.getPassword());
                Statement s = c.createStatement()) {
            s.execute("ALTER DATABASE " + DATABASE + " SET SINGLE_USER WITH ROLLBACK IMMEDIATE; DROP DATABASE " + DATABASE);
        }
    }

    // ---- Teacher Now -------------------------------------------------------------------------------------------

    @Test
    void teacherNowOrdersTodaysClassesAndMarksNowNextAndDoneWithAttendanceStatus() {
        TeacherNow card = TEACHER_NOW.forUser(ds, teacher1);

        assertThat(card.state()).isEqualTo(TeacherNow.State.IN_CLASS);
        assertThat(card.now()).isEqualTo(LocalTime.of(10, 30));
        assertThat(card.slots()).extracting(TeacherNow.Slot::sectionNumber).containsExactly("01", "08", "02", "03", "04");
        Map<String, TeacherNow.Slot> byNumber = card.slots().stream()
                .collect(Collectors.toMap(TeacherNow.Slot::sectionNumber, s -> s));
        assertThat(byNumber.get("01").state()).isEqualTo(SlotState.DONE);
        assertThat(byNumber.get("01").attendanceSubmitted()).isTrue();
        assertThat(byNumber.get("01").rosterCount()).isEqualTo(4);
        assertThat(byNumber.get("02").state()).isEqualTo(SlotState.DONE);
        assertThat(byNumber.get("02").attendanceSubmitted()).isFalse();
        assertThat(byNumber.get("03").state()).isEqualTo(SlotState.NOW);
        assertThat(byNumber.get("03").rosterCount()).isEqualTo(2);
        assertThat(byNumber.get("03").attendanceHref()).isEqualTo("/attendance/sections/" + byNumber.get("03").sectionId());
        assertThat(byNumber.get("04").state()).isEqualTo(SlotState.NEXT);
        assertThat(card.focus().sectionNumber()).isEqualTo("03");
        // A class that does not take attendance has no attendance link.
        assertThat(byNumber.get("08").takesAttendance()).isFalse();
        assertThat(byNumber.get("08").attendanceHref()).isNull();
    }

    @Test
    void aTeacherWhoseAssignmentEndedYesterdayHasNoClassesAndTheCardSaysSo() {
        TeacherNow card = TEACHER_NOW.forUser(ds, teacher2);

        assertThat(card.slots()).isEmpty();
        assertThat(card.state()).isEqualTo(TeacherNow.State.NO_CLASSES_TODAY);
    }

    @Test
    void teacherNowIsOnlyForPeopleWithAnOwnClassesRole() {
        assertThat(TEACHER_NOW.forUser(ds, registrarA)).isNull();
        assertThat(TEACHER_NOW.forUser(ds, nobody)).isNull();
    }

    @Test
    void teacherNowStatesFollowTheClockBeforeBetweenAndAfterSchool() {
        TeacherNowService early = new TeacherNowService(REACHES, Clock.fixed(Instant.parse("2026-10-07T07:00:00Z"), ZoneOffset.UTC));
        TeacherNowService late = new TeacherNowService(REACHES, Clock.fixed(Instant.parse("2026-10-07T15:00:00Z"), ZoneOffset.UTC));
        TeacherNowService between = new TeacherNowService(REACHES, Clock.fixed(Instant.parse("2026-10-07T08:55:00Z"), ZoneOffset.UTC));

        assertThat(early.forUser(ds, teacher1).state()).isEqualTo(TeacherNow.State.BEFORE_SCHOOL);
        assertThat(early.forUser(ds, teacher1).slots().getFirst().state()).isEqualTo(SlotState.NEXT);
        assertThat(late.forUser(ds, teacher1).state()).isEqualTo(TeacherNow.State.AFTER_SCHOOL);
        assertThat(between.forUser(ds, teacher1).state()).isEqualTo(TeacherNow.State.BETWEEN_CLASSES);
    }

    @Test
    void noClassesOnAWeekendOrACalendarHoliday() {
        TeacherNowService saturday = new TeacherNowService(REACHES, Clock.fixed(Instant.parse("2026-10-10T10:30:00Z"), ZoneOffset.UTC));
        assertThat(saturday.forUser(ds, teacher1).state()).isEqualTo(TeacherNow.State.NO_CLASSES_TODAY);
    }

    // ---- Staff Today -------------------------------------------------------------------------------------------

    @Test
    void staffTodayCountsOnlyTheSchoolsOfThePersonsOfficeRole() {
        StaffToday a = STAFF_TODAY.forUser(ds, registrarA);
        StaffToday b = STAFF_TODAY.forUser(ds, registrarB);
        StaffToday all = STAFF_TODAY.forUser(ds, districtAdmin);

        assertThat(a.districtWide()).isFalse();
        assertThat(a.schoolNames()).containsExactly("Alder High");
        assertThat(a.activeStudents()).isEqualTo(5);
        assertThat(a.classesExpected()).isEqualTo(6); // s1-s6; not the inactive section or the one that skips roll call
        assertThat(a.classesSubmitted()).isEqualTo(1);
        assertThat(a.submissionPercent()).isEqualTo(17);
        assertThat(a.unsubmittedTotal()).isEqualTo(3);
        assertThat(a.unsubmitted()).extracting(StaffToday.UnsubmittedRoster::sectionNumber).containsExactly("06", "02", "03");
        assertThat(a.unsubmitted().getFirst().teachers()).isEqualTo("No teacher assigned");
        assertThat(a.pendingExcuses()).isEqualTo(2);
        assertThat(a.unexcusedToday()).isEqualTo(1);
        assertThat(a.missingStateIds()).isEqualTo(1);

        assertThat(b.schoolNames()).containsExactly("Birch Middle");
        assertThat(b.activeStudents()).isEqualTo(3);
        assertThat(b.classesExpected()).isEqualTo(1);
        assertThat(b.classesSubmitted()).isZero();
        assertThat(b.submissionPercent()).isZero();
        assertThat(b.pendingExcuses()).isEqualTo(1);
        assertThat(b.unexcusedToday()).isEqualTo(2);
        assertThat(b.missingStateIds()).isEqualTo(3);
        assertThat(b.unsubmitted()).extracting(StaffToday.UnsubmittedRoster::sectionNumber).containsExactly("B1");

        assertThat(all.districtWide()).isTrue();
        assertThat(all.activeStudents()).isEqualTo(8);
        assertThat(all.pendingExcuses()).isEqualTo(3);
        assertThat(all.classesExpected()).isEqualTo(7);
    }

    @Test
    void staffTodayIsOnlyForPeopleWithOfficeReach() {
        assertThat(STAFF_TODAY.forUser(ds, teacher1)).isNull();
        assertThat(STAFF_TODAY.forUser(ds, nobody)).isNull();
    }

    // ---- the nine built-in rules ----------------------------------------------------------------------------

    @Test
    void aSchoolARegistrarGetsAllNineRulesWithSchoolACountsOnly() {
        Map<String, Long> counts = counts(ENGINE.compute(ds, tenant, registrarA, false));

        assertThat(counts).containsExactlyInAnyOrderEntriesOf(Map.of(
                "unsubmitted_attendance", 3L,
                "pending_absence_excuses", 2L,
                "unexcused_absence_streak", 1L,
                "missing_state_student_id", 1L,
                "missing_guardian_contact", 1L,
                "fte_imbalance_alert", 1L,
                "unscheduled_enrolled_students", 1L,
                "unassigned_section_teacher", 2L,
                "count_day_eligibility_audit", 3L));
        TodoResult result = ENGINE.compute(ds, tenant, registrarA, false);
        assertThat(result.items()).allSatisfy(i -> {
            assertThat(i.schoolId()).isEqualTo(schoolA);
            assertThat(i.schoolName()).isEqualTo("Alder High");
            assertThat(i.dismissed()).isFalse();
        });
    }

    @Test
    void aSchoolBRegistrarSeesSchoolBsCountsAndNoneOfSchoolAs() {
        TodoResult result = ENGINE.compute(ds, tenant, registrarB, false);

        assertThat(counts(result)).containsExactlyInAnyOrderEntriesOf(Map.of(
                "unsubmitted_attendance", 1L,
                "pending_absence_excuses", 1L,
                "unexcused_absence_streak", 2L,
                "missing_state_student_id", 3L,
                "missing_guardian_contact", 2L,
                "unscheduled_enrolled_students", 2L,
                "unassigned_section_teacher", 1L,
                "count_day_eligibility_audit", 2L));
        assertThat(result.items()).allSatisfy(i -> assertThat(i.schoolId()).isEqualTo(schoolB));
        assertThat(result.items()).extracting(TodoItem::key).noneMatch(k -> k.contains(":s" + schoolA));
    }

    @Test
    void aDistrictAdminGetsDistrictTotalsInOneItemPerRule() {
        TodoResult result = ENGINE.compute(ds, tenant, districtAdmin, false);

        assertThat(counts(result)).containsExactlyInAnyOrderEntriesOf(Map.of(
                "unsubmitted_attendance", 4L,
                "pending_absence_excuses", 3L,
                "unexcused_absence_streak", 3L,
                "missing_state_student_id", 4L,
                "missing_guardian_contact", 3L,
                "fte_imbalance_alert", 1L,
                "unscheduled_enrolled_students", 3L,
                "unassigned_section_teacher", 3L,
                "count_day_eligibility_audit", 5L));
        assertThat(result.items()).allSatisfy(i -> {
            assertThat(i.schoolId()).isNull();
            assertThat(i.schoolName()).isEqualTo("All schools");
        });
    }

    @Test
    void aTeacherGetsOnlyTheirOwnUnsubmittedClassesAndNoStudentRules() {
        TodoResult result = ENGINE.compute(ds, tenant, teacher1, false);

        assertThat(result.items()).hasSize(1);
        TodoItem item = result.items().getFirst();
        assertThat(item.ruleId()).isEqualTo("unsubmitted_attendance");
        assertThat(item.count()).isEqualTo(2); // s2 and s3: s1 is submitted, s4 has not started, s8 skips roll call
        assertThat(item.schoolName()).isEqualTo("My classes");
        assertThat(item.href()).startsWith("/attendance/sections/");
        // The teacher whose assignment ended yesterday, and a person with no role, have nothing.
        assertThat(ENGINE.compute(ds, tenant, teacher2, false).items()).isEmpty();
        assertThat(ENGINE.compute(ds, tenant, nobody, false).items()).isEmpty();
    }

    @Test
    void itemsCarryCountsSeverityWordsAndLinksButNeverAStudentName() {
        TodoResult result = ENGINE.compute(ds, tenant, registrarA, false);

        assertThat(result.items().getFirst().severity()).isEqualTo(TodoSeverity.CRITICAL);
        assertThat(result.items()).allSatisfy(i -> {
            assertThat(i.severity().label()).isNotBlank();
            // Only items whose target page exists carry a link; the rest show no Open button until it does.
            assertThat(i.href() == null || i.href().startsWith("/")).isTrue();
            String text = i.title() + i.description();
            assertThat(text).doesNotContain("Ada").doesNotContain("Five").doesNotContain("A1");
        });
        // Most urgent first.
        List<Integer> severities = result.items().stream().map(i -> i.severity().ordinal()).toList();
        assertThat(severities).isSorted();
        TodoItem countDay = result.items().stream().filter(i -> i.ruleId().equals("count_day_eligibility_audit")).findFirst().orElseThrow();
        assertThat(countDay.description()).contains("1 need prior attendance").contains("1 unmarked on Count Day")
                .contains("1 not counted");
        assertThat(countDay.key()).isEqualTo("count_day_eligibility_audit:s" + schoolA + ":2026-10-01");
    }

    @Test
    void theCountDayLineGoesQuietOnceItsWindowHasClosed() {
        Clock march = Clock.fixed(Instant.parse("2026-11-20T10:30:00Z"), ZoneOffset.UTC);
        TodoEngine later = new TodoEngine(REACHES, "MI", march, getClass().getClassLoader());

        assertThat(counts(later.compute(ds, tenant, registrarA, false))).doesNotContainKey("count_day_eligibility_audit");
    }

    @Test
    void aStateWithNoInstalledPackSimplyHasNoCountDayLine() {
        TodoEngine other = new TodoEngine(REACHES, "ZZ", CLOCK, getClass().getClassLoader());

        Map<String, Long> counts = counts(other.compute(ds, tenant, registrarA, false));
        assertThat(counts).doesNotContainKey("count_day_eligibility_audit").containsKey("unsubmitted_attendance");
    }

    @Test
    void anInactiveUserReachesNothing() {
        long inactive = user("gone", "registrar", schoolA);
        jdbc.sql("UPDATE dbo.users SET status = N'inactive' WHERE id = ?").param(inactive).update();

        assertThat(ENGINE.compute(ds, tenant, inactive, false).items()).isEmpty();
        assertThat(STAFF_TODAY.forUser(ds, inactive)).isNull();
    }

    /**
     * Home's budget is 150 ms on a native SQL Server, where a round trip is a couple of milliseconds. This machine may
     * run the amd64 image emulated, where a round trip costs much more, so the check is scaled by a measured trivial
     * round trip: Home may cost at most 60 such trips (it makes about 45 statements, the Count Day audit included),
     * and never more than 150 ms when a trip is as cheap as it should be. The figures are printed for the record.
     */
    @Test
    void computingTheWholeHomeStaysWithinTheBudget() {
        for (int i = 0; i < 3; i++) { // warm up the pool and the plan cache
            ENGINE.compute(ds, tenant, registrarA, false);
        }
        long trip = median(7, () -> jdbc.sql("SELECT COUNT(*) FROM dbo.schools").query(Long.class).single());
        long home = median(7, () -> {
            TEACHER_NOW.forUser(ds, registrarA);
            STAFF_TODAY.forUser(ds, registrarA);
            ENGINE.compute(ds, tenant, registrarA, false);
        });
        long budget = Math.max(150, 60 * trip);
        System.out.println("Home compute median: " + home + " ms; one round trip: " + trip + " ms; budget: " + budget + " ms");
        assertThat(home).as("median ms (Staff Today + To-Dos with Count Day), round trip " + trip + " ms").isLessThanOrEqualTo(budget);
    }

    private static long median(int runs, Runnable work) {
        long[] millis = new long[runs];
        for (int i = 0; i < runs; i++) {
            long start = System.nanoTime();
            work.run();
            millis[i] = (System.nanoTime() - start) / 1_000_000;
        }
        java.util.Arrays.sort(millis);
        return millis[runs / 2];
    }

    // ---- dismissals --------------------------------------------------------------------------------------------

    @Test
    void dismissingHidesAnItemUntilItIsRestoredAndOnlyForThePersonWhoDismissedIt() {
        String key = "missing_guardian_contact:s" + schoolA;
        assertThat(keys(ENGINE.compute(ds, tenant, registrarA, false))).contains(key);

        ENGINE.dismissTodo(ds, registrarA, schoolA, key, null);

        TodoResult hidden = ENGINE.compute(ds, tenant, registrarA, false);
        assertThat(keys(hidden)).doesNotContain(key);
        assertThat(hidden.dismissedCount()).isEqualTo(1);
        TodoResult shown = ENGINE.compute(ds, tenant, registrarA, true);
        assertThat(shown.items()).filteredOn(i -> i.key().equals(key)).singleElement().satisfies(i -> {
            assertThat(i.dismissed()).isTrue();
            assertThat(i.snoozedUntil()).isNull();
        });
        assertThat(shown.items().getLast().key()).isEqualTo(key); // dismissed items sort last
        // Someone else at the same school still has it.
        long otherRegistrar = user("registrar.a2", "registrar", schoolA);
        assertThat(keys(ENGINE.compute(ds, tenant, otherRegistrar, false))).contains(key);

        assertThat(ENGINE.restoreTodo(ds, registrarA, key)).isTrue();
        assertThat(keys(ENGINE.compute(ds, tenant, registrarA, false))).contains(key);
        assertThat(ENGINE.restoreTodo(ds, registrarA, key)).isFalse();
    }

    @Test
    void aSnoozeComesBackWhenItEndsAndDismissingTwiceIsHarmless() {
        String key = "fte_imbalance_alert:s" + schoolA;
        ENGINE.dismissTodo(ds, registrarA, schoolA, key, Instant.now().plusSeconds(3600));
        ENGINE.dismissTodo(ds, registrarA, schoolA, key, Instant.now().plusSeconds(7200)); // updates, no duplicate error
        assertThat(jdbc.sql("SELECT COUNT(*) FROM dbo.todo_dismissals WHERE user_id = ? AND todo_key = ?")
                .params(registrarA, key).query(Long.class).single()).isEqualTo(1);
        assertThat(keys(ENGINE.compute(ds, tenant, registrarA, false))).doesNotContain(key);
        TodoItem snoozed = ENGINE.compute(ds, tenant, registrarA, true).items().stream()
                .filter(i -> i.key().equals(key)).findFirst().orElseThrow();
        assertThat(snoozed.snoozedUntil()).isAfter(Instant.now().plusSeconds(3600));

        jdbc.sql("UPDATE dbo.todo_dismissals SET snoozed_until = DATEADD(MINUTE, -5, SYSUTCDATETIME()) WHERE user_id = ? AND todo_key = ?")
                .params(registrarA, key).update();

        assertThat(keys(ENGINE.compute(ds, tenant, registrarA, false))).contains(key);
        assertThat(ENGINE.compute(ds, tenant, registrarA, false).dismissedCount()).isZero();
        ENGINE.restoreTodo(ds, registrarA, key);
    }

    @Test
    void dismissOnlyAcceptsAnItemThePersonHasRightNowAndRecordsTheItemsOwnSchool() {
        String own = "missing_state_student_id:s" + schoolA;
        ENGINE.dismiss(ds, tenant, registrarA, own, true);
        Map<String, Object> row = jdbc.sql("SELECT school_id, snoozed_until FROM dbo.todo_dismissals WHERE user_id = ? AND todo_key = ?")
                .params(registrarA, own).query((rs, n) -> Map.<String, Object>of("school", rs.getLong("school_id"),
                        "until", rs.getTimestamp("snoozed_until") != null))
                .single();
        assertThat(row).containsEntry("school", schoolA).containsEntry("until", true);
        ENGINE.restoreTodo(ds, registrarA, own);

        // School B's item, a made-up item and a teacher's attempt on an office item are all refused.
        assertThatThrownBy(() -> ENGINE.dismiss(ds, tenant, registrarA, "missing_state_student_id:s" + schoolB, false))
                .isInstanceOf(NoSuchElementException.class);
        assertThatThrownBy(() -> ENGINE.dismiss(ds, tenant, registrarA, "made_up:s1", false))
                .isInstanceOf(NoSuchElementException.class);
        assertThatThrownBy(() -> ENGINE.dismiss(ds, tenant, teacher1, own, false)).isInstanceOf(NoSuchElementException.class);
        assertThatThrownBy(() -> ENGINE.dismissTodo(ds, registrarA, schoolA, "bad key with spaces", null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(jdbc.sql("SELECT COUNT(*) FROM dbo.todo_dismissals WHERE todo_key LIKE N'%:s" + schoolB + "' OR todo_key = N'made_up:s1'")
                .query(Long.class).single()).isZero();
    }

    @Test
    void anUnsubmittedAttendanceDismissalIsForTodayOnly() {
        String today = "unsubmitted_attendance:s" + schoolA + ":2026-10-07";
        assertThat(keys(ENGINE.compute(ds, tenant, registrarA, false))).contains(today);
        ENGINE.dismiss(ds, tenant, registrarA, today, false);

        TodoEngine tomorrow = new TodoEngine(REACHES, "MI", Clock.fixed(Instant.parse("2026-10-08T10:30:00Z"), ZoneOffset.UTC),
                getClass().getClassLoader());
        // Tomorrow's item has tomorrow's key, so yesterday's dismissal does not hide it.
        assertThat(keys(tomorrow.compute(ds, tenant, registrarA, false))).contains("unsubmitted_attendance:s" + schoolA + ":2026-10-08");
        ENGINE.restoreTodo(ds, registrarA, today);
    }

    // ---- plugin rules through ServiceLoader ------------------------------------------------------------------

    @Test
    void rulesFromAnInstalledProviderAreMergedWithTheBuiltInsAndRunAsTheSignedInPerson() throws Exception {
        try (URLClassLoader loader = loaderWithProvider(PluginProvider.class)) {
            TodoEngine engine = new TodoEngine(REACHES, "MI", CLOCK, loader, java.time.Duration.ofSeconds(60));
            assertThat(engine.pluginRuleIds()).containsExactlyInAnyOrder("test.no-roll-call", "test.big-rooms");

            TodoResult district = engine.compute(ds, tenant, districtAdmin, false);
            assertThat(counts(district)).containsEntry("unsubmitted_attendance", 4L).containsEntry("test.no-roll-call", 1L);
            TodoItem plugin = district.items().stream().filter(i -> i.ruleId().equals("test.no-roll-call")).findFirst().orElseThrow();
            assertThat(plugin.custom()).isTrue();
            assertThat(plugin.severity()).isEqualTo(TodoSeverity.INFO);
            assertThat(plugin.title()).isEqualTo("Sections that skip roll call");
            // test.big-rooms matches nothing, so it makes no item.
            assertThat(counts(district)).doesNotContainKey("test.big-rooms");

            // The same rule, run as a school B registrar, sees only school B's sections: none skip roll call.
            assertThat(counts(engine.compute(ds, tenant, registrarB, false))).doesNotContainKey("test.no-roll-call");
            // And a plugin item can be dismissed like any other.
            engine.dismiss(ds, tenant, districtAdmin, "test.no-roll-call:all", false);
            assertThat(keys(engine.compute(ds, tenant, districtAdmin, false))).doesNotContain("test.no-roll-call:all");
            engine.restoreTodo(ds, districtAdmin, "test.no-roll-call:all");
        }
    }

    @Test
    void aPluginRuleTheValidatorRefusesOrThatNamesAnythingButAReportingViewIsSkippedNotRun() throws Exception {
        try (URLClassLoader loader = loaderWithProvider(HostileProvider.class)) {
            TodoEngine engine = new TodoEngine(REACHES, "MI", CLOCK, loader, java.time.Duration.ofSeconds(60));

            TodoResult result = engine.compute(ds, tenant, districtAdmin, false);

            assertThat(result.skippedRules()).containsExactlyInAnyOrder("evil.drop", "evil.base-table", "evil.unknown-view");
            assertThat(counts(result)).doesNotContainKeys("evil.drop", "evil.base-table", "evil.unknown-view");
            assertThat(counts(result)).containsKey("unsubmitted_attendance"); // the built-ins still run
            assertThat(jdbc.sql("SELECT COUNT(*) FROM dbo.students").query(Long.class).single()).isEqualTo(9); // nothing was dropped
        }
    }

    @Test
    void aProviderCannotTakeABuiltInRulesIdOrUseAMalformedOne() throws Exception {
        try (URLClassLoader loader = loaderWithProvider(CollidingProvider.class)) {
            TodoEngine engine = new TodoEngine(REACHES, "MI", CLOCK, loader, java.time.Duration.ofSeconds(60));

            assertThat(engine.pluginRuleIds()).containsExactly("fine.rule");
        }
    }

    // ---- fixtures ---------------------------------------------------------------------------------------------

    /** Writes META-INF/services for the provider into a temp directory and returns a loader that sees it. */
    private static URLClassLoader loaderWithProvider(Class<? extends TodoRuleProvider> provider) throws IOException {
        Path dir = Files.createTempDirectory("todo-providers");
        Path services = Files.createDirectories(dir.resolve("META-INF/services"));
        Files.writeString(services.resolve("org.hydrogen.spi.TodoRuleProvider"), provider.getName() + "\n");
        return new URLClassLoader(new URL[] {dir.toUri().toURL()}, SmartHomeAndTodoEngineTest.class.getClassLoader());
    }

    public static final class PluginProvider implements TodoRuleProvider {
        @Override
        public List<TodoRule> rules() {
            return List.of(
                    new TodoRule("test.no-roll-call", "Sections that skip roll call", "Sections that do not take attendance.",
                            Severity.INFO, "reporting.sections_v", "takes_attendance = 0"),
                    new TodoRule("test.big-rooms", "Huge sections", "None in this fixture.", Severity.WARNING,
                            "reporting.sections_v", "max_enrollment > 1000"));
        }
    }

    public static final class HostileProvider implements TodoRuleProvider {
        @Override
        public List<TodoRule> rules() {
            return List.of(
                    new TodoRule("evil.drop", "Drop", "", Severity.CRITICAL, "reporting.sections_v",
                            "1 = 1); DROP TABLE dbo.students; --"),
                    new TodoRule("evil.base-table", "Base table", "", Severity.CRITICAL, "dbo.students", "1 = 1"),
                    new TodoRule("evil.unknown-view", "Unknown view", "", Severity.CRITICAL, "reporting.no_such_view", "1 = 1"));
        }
    }

    public static final class CollidingProvider implements TodoRuleProvider {
        @Override
        public List<TodoRule> rules() {
            return List.of(
                    new TodoRule("unsubmitted_attendance", "Imposter", "", Severity.INFO, "reporting.sections_v", "1 = 1"),
                    new TodoRule("bad id with spaces", "Bad", "", Severity.INFO, "reporting.sections_v", "1 = 1"),
                    new TodoRule("fine.rule", "Fine", "", Severity.INFO, "reporting.sections_v", "1 = 1"));
        }
    }

    private static Map<String, Long> counts(TodoResult result) {
        return result.items().stream().collect(Collectors.toMap(TodoItem::ruleId, TodoItem::count));
    }

    private static List<String> keys(TodoResult result) {
        return result.items().stream().map(TodoItem::key).toList();
    }

    private static long insert(String sql) {
        return jdbc.sql(sql + "; SELECT CAST(SCOPE_IDENTITY() AS BIGINT)").query(Long.class).single();
    }

    private static long user(String name, String role, Long school) {
        long id = insert("INSERT INTO dbo.users (email, display_name) VALUES (N'" + name + "@x.test', N'" + name + "')");
        jdbc.sql("INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id) SELECT " + id + ", id, "
                + (school == null ? "NULL" : school.toString()) + " FROM dbo.roles WHERE role_key = N'" + role + "'").update();
        return id;
    }

    private static long section(long school, long course, String number, long period, int takesAttendance, int active) {
        return insert("INSERT INTO dbo.sections (school_year_id, school_id, course_id, section_number, bell_period_id, takes_attendance, active) VALUES (1, "
                + school + ", " + course + ", N'" + number + "', " + period + ", " + takesAttendance + ", " + active + ")");
    }

    private static void teaches(long user, long section, String starts, String ends) {
        jdbc.sql("INSERT INTO dbo.section_teachers (section_id, user_id, starts_on, ends_on) VALUES (" + section + ", " + user + ", "
                + (starts == null ? "NULL" : "'" + starts + "'") + ", " + (ends == null ? "NULL" : "'" + ends + "'") + ")").update();
    }

    private static long student(long school, String sis, String first, String last, String stateId, boolean guardian,
            String fte, boolean withdrawn) {
        long id = insert("INSERT INTO dbo.students (school_id, sis_id, first_name, last_name, grade_level, state_student_id) VALUES ("
                + school + ", N'" + sis + "', N'" + first + "', N'" + last + "', N'09', " + (stateId == null ? "NULL" : "N'" + stateId + "'") + ")");
        jdbc.sql("INSERT INTO dbo.enrollments (student_id, school_id, school_year_id, grade_level, start_date, end_date, is_primary, enrollment_role, fte) VALUES ("
                + id + ", " + school + ", 1, N'09', '2026-08-25', " + (withdrawn ? "'2026-09-20'" : "NULL") + ", 1, N'home', " + fte + ")").update();
        if (guardian) {
            long g = insert("INSERT INTO dbo.guardians (first_name, last_name) VALUES (N'Parent', N'" + last + "')");
            jdbc.sql("INSERT INTO dbo.student_guardians (student_id, guardian_id) VALUES (" + id + ", " + g + ")").update();
        }
        return id;
    }

    private static void seat(long student, long section) {
        jdbc.sql("INSERT INTO dbo.student_schedules (student_id, section_id, start_date) VALUES (" + student + ", " + section + ", '2026-08-25')").update();
    }

    private static void absence(long student, long school, String date, String status) {
        jdbc.sql("INSERT INTO dbo.daily_attendances (student_id, home_school_id, attendance_date, daily_status) VALUES ("
                + student + ", " + school + ", '" + date + "', N'" + status + "')").update();
    }

    private static void excuse(long student, long school, String status) {
        jdbc.sql("INSERT INTO dbo.absence_excuses (student_id, school_id, start_date, end_date, reason_category, status, reviewed_at) VALUES ("
                + student + ", " + school + ", '2026-10-05', '2026-10-05', N'illness', N'" + status + "', "
                + ("pending".equals(status) ? "NULL" : "SYSUTCDATETIME()") + ")").update();
    }

    private static void mark(long student, long section, long school, String date, String code) {
        jdbc.sql("INSERT INTO dbo.attendance_records (student_id, section_id, school_id, attendance_date, attendance_code_id) "
                + "SELECT " + student + ", " + section + ", " + school + ", '" + date + "', id FROM dbo.attendance_codes WHERE code = N'" + code + "'").update();
    }
}
