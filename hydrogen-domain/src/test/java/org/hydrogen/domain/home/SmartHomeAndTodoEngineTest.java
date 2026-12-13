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
import java.time.Duration;
import java.time.Instant;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import javax.sql.DataSource;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.migration.HydrogenMigrator;
import org.hydrogen.db.query.SisQueryResult;
import org.hydrogen.domain.home.TeacherNow.SlotState;
import org.hydrogen.domain.roles.StudentScopeService;
import org.hydrogen.spi.TodoRuleProvider;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.testcontainers.mssqlserver.MSSQLServerContainer;

/**
 * Smart Home on a real SQL Server 2022: Teacher Now, Staff Today and the To-Do engine with its permission-aligned
 * built-in rules, Count Day 10/30-day risk audit, plugin rules found with {@code ServiceLoader}, and dismissals.
 *
 * <p>The clock is fixed at Wednesday 2026-10-07 10:30 and Count Day is Thursday 2026-10-01. School A (Alder High) and
 * school B (Birch Middle) are seeded with a different count for every rule, so a leak of one school's numbers into the
 * other's To-Dos cannot go unnoticed.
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
    static long clerkA;
    static long clerkB;
    static long pupilAccountant;
    static long dataAdmin;
    static long teacher1;
    static long teacher2;
    static long nobody;
    static long courseAlg;
    static long pa1;
    static long pb1;
    static long s1;
    static long sb1;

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
        clerkA = user("clerk.a", "attendance_clerk", schoolA);
        clerkB = user("clerk.b", "attendance_clerk", schoolB);
        pupilAccountant = user("pupil.acct", "pupil_accountant", null);
        dataAdmin = user("data.admin", "data_admin", null);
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
        pa1 = pa[1];
        long bellB = insert("INSERT INTO dbo.bell_schedules (school_id, school_year_id, name, is_default) VALUES (" + schoolB + ", 1, N'Regular', 1)");
        pb1 = insert("INSERT INTO dbo.bell_periods (bell_schedule_id, period_number, code, name, starts_at, ends_at, instructional_minutes, sort_order) VALUES ("
                + bellB + ", 1, N'P1', N'Period 1', '08:00', '08:50', 50, 1)");

        courseAlg = insert("INSERT INTO dbo.courses (district_id, course_code, title) VALUES (1, N'ALG', N'Algebra')");
        s1 = section(schoolA, courseAlg, "01", pa[1], 1, 1);
        long s2 = section(schoolA, courseAlg, "02", pa[2], 1, 1);
        long s3 = section(schoolA, courseAlg, "03", pa[3], 1, 1);
        long s4 = section(schoolA, courseAlg, "04", pa[4], 1, 1);
        long s5 = section(schoolA, courseAlg, "05", pa[5], 1, 1);
        long s6 = section(schoolA, courseAlg, "06", pa[1], 1, 1);
        section(schoolA, courseAlg, "07", pa[1], 1, 0); // inactive
        long s8 = section(schoolA, courseAlg, "08", pa[1], 0, 1); // does not take attendance
        sb1 = section(schoolB, courseAlg, "B1", pb1, 1, 1);
        teaches(teacher1, s1, null, null);
        teaches(teacher1, s2, null, null);
        teaches(teacher1, s3, null, null);
        teaches(teacher1, s4, null, null);
        teaches(teacher1, s8, null, null);
        teaches(teacher2, s5, "2026-08-25", "2026-10-06"); // ended yesterday
        // s6 and sb1 have no teacher at all; s5 has only an ended one.
        jdbc.sql("INSERT INTO dbo.attendance_submissions (section_id, attendance_date, submitted_by_user_id, student_count) VALUES (" + s1 + ", '2026-10-07', " + teacher1 + ", 4)").update();

        // Students. A: a1 missing state id + entry code; a2 no guardian + 3 tardies; a3 unscheduled; a4 half FTE;
        // a5 absence streak + Count Day in_window; a6 withdrawn (with entry + exit codes: counts nowhere).
        long a1 = student(schoolA, "A1", "Ada", "One", null, true, "1.00", false, null, null);
        long a2 = student(schoolA, "A2", "Bo", "Two", "9900000002", false, "1.00", false, "01", null);
        long a3 = student(schoolA, "A3", "Cy", "Three", "9900000003", true, "1.00", false, "01", null);
        long a4 = student(schoolA, "A4", "Di", "Four", "9900000004", true, "0.50", false, "01", null);
        long a5 = student(schoolA, "A5", "Ed", "Five", "9900000005", true, "1.00", false, "01", null);
        student(schoolA, "A6", "Fay", "Six", null, false, "1.00", true, "01", "19"); // withdrawn with exit code
        // B: b1-b3 have no state id; b1-b2 missing entry code + unscheduled + absence streak; b2-b3 no guardian; b3 scheduled + 3 tardies.
        long b1 = student(schoolB, "B1", "Gus", "Seven", null, true, "1.00", false, null, null);
        long b2 = student(schoolB, "B2", "Hal", "Eight", null, false, "1.00", false, null, null);
        long b3 = student(schoolB, "B3", "Ivy", "Nine", null, false, "1.00", false, "01", null);

        for (long st : new long[] {a1, a2, a4, a5}) {
            seat(st, s1);
        }
        for (long st : new long[] {a1, a2}) {
            seat(st, s3);
        }
        seat(a1, s4);
        seat(b3, sb1);

        // Daily absences: a5 three consecutive unexcused in the 15-day window; a2 three excused (does not count);
        // a3 three long ago + one today; b1 and b2 three consecutive each.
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

        // Tardies in the last 10 instructional days: a2 has 3 (counts), a1 has 3 old ones (does not count), b3 has 3 (counts).
        for (String d : List.of("2026-10-02", "2026-10-05", "2026-10-06")) {
            mark(a2, s1, schoolA, d, "T");
            mark(b3, sb1, schoolB, d, "T");
        }
        for (String d : List.of("2026-09-01", "2026-09-02", "2026-09-03")) {
            mark(a1, s1, schoolA, d, "T");
        }

        // Pending excuses: A has two, B has one; a decided one does not count.
        excuse(a1, schoolA, "pending");
        excuse(a2, schoolA, "pending");
        excuse(a3, schoolA, "approved");
        excuse(b1, schoolB, "pending");

        // Count Day marks (2026-10-01):
        // School A: a2 present in all classes (counted_full); a1 no mark (unmarked -> FLAGGED);
        //           a4 absent never attended (needs_prior_attendance -> FLAGGED);
        //           a5 absent but attended 2026-09-15 (in_window -> FLAGGED before deadline!);
        //           a3 unscheduled (not_counted -> NOT flagged under C1).
        // School B: b3 no mark (unmarked -> FLAGGED); b1, b2 unscheduled (not_counted -> NOT flagged).
        mark(a2, s1, schoolA, "2026-10-01", "P");
        mark(a2, s3, schoolA, "2026-10-01", "P");
        mark(a4, s1, schoolA, "2026-10-01", "A");
        mark(a5, s1, schoolA, "2026-10-01", "A");
        mark(a5, s1, schoolA, "2026-09-15", "P");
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
        assertThat(byNumber.get("08").takesAttendance()).isFalse();
        assertThat(byNumber.get("08").attendanceHref()).isNull();
    }

    @Test
    void districtTimeZoneAt1305UtcIs0805AmericaDetroitAndRespectsTenMinuteGrace() {
        // 2027-01-13 is a Wednesday in EST (UTC-5): 13:05Z == 08:05 America/Detroit.
        ZoneId detroit = ZoneId.of("America/Detroit");
        Clock at0805 = Clock.fixed(Instant.parse("2027-01-13T13:05:00Z"), detroit);
        TeacherNowService teacherAt0805 = new TeacherNowService(REACHES, at0805);
        TodoEngine engineAt0805 = new TodoEngine(REACHES, "MI", at0805, getClass().getClassLoader());

        TeacherNow card = teacherAt0805.forUser(ds, teacher1);
        assertThat(card.now()).isEqualTo(LocalTime.of(8, 5));
        assertThat(card.state()).isEqualTo(TeacherNow.State.IN_CLASS);
        Map<String, TeacherNow.Slot> byNumber = card.slots().stream()
                .collect(Collectors.toMap(TeacherNow.Slot::sectionNumber, s -> s));
        // Morning Period 1 (08:00-08:50) is NOW, never DONE (which UTC 13:05 would falsely report).
        assertThat(byNumber.get("01").state()).isEqualTo(SlotState.NOW);
        assertThat(byNumber.get("02").state()).isEqualTo(SlotState.NEXT);
        // 08:05 is within the 10-minute grace period after 08:00, so Period 1 is NOT overdue yet.
        assertThat(counts(engineAt0805.compute(ds, tenant, teacher1, false))).doesNotContainKey("unsubmitted_attendance");
        assertThat(counts(engineAt0805.compute(ds, tenant, clerkA, false))).doesNotContainKey("unsubmitted_attendance");

        // At 13:10Z (08:10 America/Detroit), 10 minutes have elapsed since Period 1 started -> now overdue.
        Clock at0810 = Clock.fixed(Instant.parse("2027-01-13T13:10:00Z"), detroit);
        TodoEngine engineAt0810 = new TodoEngine(REACHES, "MI", at0810, getClass().getClassLoader());
        assertThat(counts(engineAt0810.compute(ds, tenant, teacher1, false))).containsEntry("unsubmitted_attendance", 1L);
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

    @Test
    void meetsTodayUsesHostSchoolCalendarAndFallsBackToCalendarDaysRotation() {
        // Cross-campus section offered by school A, physically hosted at school B, meeting only on rotation Day 'A'.
        long hosted = insert("INSERT INTO dbo.sections (school_year_id, school_id, host_school_id, course_id, section_number, bell_period_id, rotation_day_code, takes_attendance, active) "
                + "VALUES (1, " + schoolA + ", " + schoolB + ", " + courseAlg + ", N'HOST-A', " + pb1 + ", N'A', 1, 1)");
        teaches(teacher2, hosted, null, null);
        // Set calendar_days.rotation = 'A' on school B ONLY (no rotation_days row), and close school A on that date.
        jdbc.sql("INSERT INTO dbo.calendar_days (school_year_id, school_id, calendar_date, day_type, rotation) VALUES (1, ?, '2026-10-14', N'no_school', NULL)")
                .param(schoolA).update();
        jdbc.sql("INSERT INTO dbo.calendar_days (school_year_id, school_id, calendar_date, day_type, rotation) VALUES (1, ?, '2026-10-14', N'instructional', N'A')")
                .param(schoolB).update();
        try {
            Clock oct14 = Clock.fixed(Instant.parse("2026-10-14T10:30:00Z"), ZoneOffset.UTC);
            TeacherNow card = new TeacherNowService(REACHES, oct14).forUser(ds, teacher2);
            // Even though offering school A is closed, the section physically meets at host school B on rotation day A.
            assertThat(card.slots()).extracting(TeacherNow.Slot::sectionNumber).containsExactly("HOST-A");
            assertThat(card.dayLabel()).contains("Day A");
        } finally {
            jdbc.sql("DELETE FROM dbo.section_teachers WHERE section_id = ?").param(hosted).update();
            jdbc.sql("DELETE FROM dbo.sections WHERE id = ?").param(hosted).update();
            jdbc.sql("DELETE FROM dbo.calendar_days WHERE calendar_date = '2026-10-14'").update();
        }
    }

    // ---- Staff Today -------------------------------------------------------------------------------------------

    @Test
    void staffTodayCountsOnlyTheSchoolsOfThePersonsOfficeRoleAndGatesLinksByPermission() {
        StaffToday a = STAFF_TODAY.forUser(ds, registrarA);
        StaffToday b = STAFF_TODAY.forUser(ds, registrarB);
        StaffToday all = STAFF_TODAY.forUser(ds, districtAdmin);
        StaffToday dataView = STAFF_TODAY.forUser(ds, dataAdmin);

        assertThat(a.districtWide()).isFalse();
        assertThat(a.schoolNames()).containsExactly("Alder High");
        assertThat(a.activeStudents()).isEqualTo(5);
        assertThat(a.classesExpected()).isEqualTo(6);
        assertThat(a.classesSubmitted()).isEqualTo(1);
        assertThat(a.submissionPercent()).isEqualTo(17);
        assertThat(a.unsubmittedTotal()).isEqualTo(3);
        assertThat(a.unsubmitted()).extracting(StaffToday.UnsubmittedRoster::sectionNumber).containsExactly("06", "02", "03");
        assertThat(a.unsubmitted().getFirst().teachers()).isEqualTo("No teacher assigned");
        assertThat(a.unsubmitted()).allSatisfy(r -> assertThat(r.href()).startsWith("/attendance/sections/"));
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

        // data_admin lacks attendance.record_marks / attendance.desk* permissions, so Staff Today roster links are null.
        assertThat(dataView.unsubmitted()).isNotEmpty();
        assertThat(dataView.unsubmitted()).allSatisfy(r -> assertThat(r.href()).isNull());
    }

    @Test
    void staffTodayIsOnlyForPeopleWithOfficeReach() {
        assertThat(STAFF_TODAY.forUser(ds, teacher1)).isNull();
        assertThat(STAFF_TODAY.forUser(ds, nobody)).isNull();
    }

    // ---- permission-aligned built-in rules (I3 + I6 + C1 + M6) -----------------------------------------------

    @Test
    void aSchoolARegistrarGetsRegistrarPermittedRulesWithSchoolACountsOnly() {
        TodoResult result = ENGINE.compute(ds, tenant, registrarA, false);

        assertThat(counts(result)).containsExactlyInAnyOrderEntriesOf(Map.of(
                "enrollment_codes_missing", 1L,
                "missing_state_student_id", 1L,
                "missing_guardian_contact", 1L,
                "fte_imbalance_alert", 1L,
                "unscheduled_enrolled_students", 1L,
                "unassigned_section_teacher", 2L,
                "count_day_eligibility_audit", 3L));
        assertThat(result.items()).allSatisfy(i -> {
            assertThat(i.schoolId()).isEqualTo(schoolA);
            assertThat(i.schoolName()).isEqualTo("Alder High");
            assertThat(i.dismissed()).isFalse();
        });
        assertThat(item(result, "unassigned_section_teacher").href()).isEqualTo("/scheduling");
        assertThat(item(result, "enrollment_codes_missing").href()).isEqualTo("/students");
    }

    @Test
    void aSchoolBRegistrarSeesSchoolBsCountsAndNoneOfSchoolAs() {
        TodoResult result = ENGINE.compute(ds, tenant, registrarB, false);

        assertThat(counts(result)).containsExactlyInAnyOrderEntriesOf(Map.of(
                "enrollment_codes_missing", 2L,
                "missing_state_student_id", 3L,
                "missing_guardian_contact", 2L,
                "unscheduled_enrolled_students", 2L,
                "unassigned_section_teacher", 1L,
                "count_day_eligibility_audit", 1L));
        assertThat(result.items()).allSatisfy(i -> assertThat(i.schoolId()).isEqualTo(schoolB));
        assertThat(result.items()).extracting(TodoItem::key).noneMatch(k -> k.contains(":s" + schoolA));
    }

    @Test
    void attendanceClerksGetAttendanceRulesWithWiredLinksAndSchoolScopeOnly() {
        TodoResult a = ENGINE.compute(ds, tenant, clerkA, false);
        assertThat(counts(a)).containsExactlyInAnyOrderEntriesOf(Map.of(
                "unsubmitted_attendance", 3L,
                "pending_absence_excuses", 2L,
                "unexcused_absence_streak", 1L,
                "tardies_piling_up", 1L,
                "count_day_eligibility_audit", 3L));
        assertThat(item(a, "unsubmitted_attendance").href()).isEqualTo("/attendance/clerk");
        assertThat(item(a, "unsubmitted_attendance").canSnooze()).isFalse(); // M3: same-day dated item
        assertThat(item(a, "pending_absence_excuses").href()).isEqualTo("/attendance/excuses");
        assertThat(item(a, "pending_absence_excuses").canSnooze()).isTrue();

        TodoResult b = ENGINE.compute(ds, tenant, clerkB, false);
        assertThat(counts(b)).containsExactlyInAnyOrderEntriesOf(Map.of(
                "unsubmitted_attendance", 1L,
                "pending_absence_excuses", 1L,
                "unexcused_absence_streak", 2L,
                "tardies_piling_up", 1L,
                "count_day_eligibility_audit", 1L));
        assertThat(b.items()).allSatisfy(i -> assertThat(i.schoolId()).isEqualTo(schoolB));
    }

    @Test
    void aDistrictAdminGetsDistrictTotalsForTheirPermittedRules() {
        TodoResult result = ENGINE.compute(ds, tenant, districtAdmin, false);

        assertThat(counts(result)).containsExactlyInAnyOrderEntriesOf(Map.of(
                "enrollment_codes_missing", 3L,
                "missing_state_student_id", 4L,
                "missing_guardian_contact", 3L,
                "fte_imbalance_alert", 1L,
                "unscheduled_enrolled_students", 3L,
                "unassigned_section_teacher", 3L));
        assertThat(result.items()).allSatisfy(i -> {
            assertThat(i.schoolId()).isNull();
            assertThat(i.schoolName()).isEqualTo("All schools");
        });
        // Pupil accountant gets district-wide Count Day risk (4 = 3 at A + 1 at B).
        TodoResult acct = ENGINE.compute(ds, tenant, pupilAccountant, false);
        assertThat(counts(acct)).containsExactlyInAnyOrderEntriesOf(Map.of("count_day_eligibility_audit", 4L));
    }

    @Test
    void aTeacherGetsOnlyTheirOwnClassRulesAndNoOfficeEnrollmentRules() {
        TodoResult result = ENGINE.compute(ds, tenant, teacher1, false);

        assertThat(counts(result)).containsExactlyInAnyOrderEntriesOf(Map.of(
                "unsubmitted_attendance", 2L, // s2 and s3: s1 submitted, s4 not started, s8 skips roll call
                "unexcused_absence_streak", 1L, // a5 is in s1
                "tardies_piling_up", 1L)); // a2 is in s1
        TodoItem unsub = item(result, "unsubmitted_attendance");
        assertThat(unsub.schoolName()).isEqualTo("My classes");
        assertThat(unsub.href()).startsWith("/attendance/sections/");
        assertThat(unsub.canSnooze()).isFalse();
        // Teacher lacks students.menu, so student-level items carry no /students link.
        assertThat(item(result, "unexcused_absence_streak").href()).isNull();
        assertThat(item(result, "tardies_piling_up").href()).isNull();
        assertThat(ENGINE.compute(ds, tenant, teacher2, false).items()).isEmpty();
        assertThat(ENGINE.compute(ds, tenant, nobody, false).items()).isEmpty();
    }

    @Test
    void untickingTodosAttendanceNotTakenHidesTheTodo() {
        long clerkRoleId = jdbc.sql("SELECT id FROM dbo.roles WHERE role_key = N'attendance_clerk'").query(Long.class).single();
        assertThat(counts(ENGINE.compute(ds, tenant, clerkA, false)))
                .containsKeys("unsubmitted_attendance", "pending_absence_excuses");

        jdbc.sql("DELETE FROM dbo.role_permissions WHERE role_id = ? AND permission_key = N'todos.attendance_not_taken'")
                .param(clerkRoleId).update();
        try {
            Map<String, Long> after = counts(ENGINE.compute(ds, tenant, clerkA, false));
            assertThat(after).doesNotContainKeys("unsubmitted_attendance", "pending_absence_excuses");
            assertThat(after).containsKey("unexcused_absence_streak");
        } finally {
            jdbc.sql("INSERT INTO dbo.role_permissions (role_id, permission_key) VALUES (?, N'todos.attendance_not_taken')")
                    .param(clerkRoleId).update();
        }
    }

    @Test
    void dualRoleUserGetsClerkRulesOnlyAtSchoolAAndTeacherRulesOnlyAtSchoolB() {
        long dual = insert("INSERT INTO dbo.users (email, display_name) VALUES (N'dual@x.test', N'Dual Role')");
        jdbc.sql("INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id) SELECT ?, id, ? FROM dbo.roles WHERE role_key = N'attendance_clerk'")
                .params(dual, schoolA).update();
        jdbc.sql("INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id) SELECT ?, id, ? FROM dbo.roles WHERE role_key = N'teacher'")
                .params(dual, schoolB).update();
        // Dual user teaches sb1 at school B (and also has a section_teachers row on s1 at school A, which their
        // teacher assignment does NOT cover — teacher rules must stay strictly scoped to school B!).
        teaches(dual, sb1, null, null);
        teaches(dual, s1, null, null);
        try {
            TodoResult result = ENGINE.compute(ds, tenant, dual, false);
            List<TodoItem> unsub = result.items().stream()
                    .filter(i -> i.ruleId().equals("unsubmitted_attendance")).toList();
            assertThat(unsub).hasSize(2);
            // Office summary: ONLY school A (count 3, never school B).
            assertThat(unsub).filteredOn(i -> i.schoolId() != null).singleElement().satisfies(i -> {
                assertThat(i.schoolId()).isEqualTo(schoolA);
                assertThat(i.count()).isEqualTo(3);
                assertThat(i.href()).isEqualTo("/attendance/clerk");
            });
            // Teacher own classes: ONLY school B's sb1 (count 1, pointing to sb1).
            assertThat(unsub).filteredOn(i -> i.schoolId() == null).singleElement().satisfies(i -> {
                assertThat(i.schoolName()).isEqualTo("My classes");
                assertThat(i.count()).isEqualTo(1);
                assertThat(i.href()).isEqualTo("/attendance/sections/" + sb1);
            });
            // Clerk Count Day & pending excuses are strictly school A, never school B.
            assertThat(result.items()).filteredOn(i -> i.schoolId() != null)
                    .allSatisfy(i -> assertThat(i.schoolId()).isEqualTo(schoolA));
            assertThat(result.items()).extracting(TodoItem::key).noneMatch(k -> k.contains(":s" + schoolB));
        } finally {
            jdbc.sql("DELETE FROM dbo.section_teachers WHERE user_id = ?").param(dual).update();
            jdbc.sql("DELETE FROM dbo.user_role_assignments WHERE user_id = ?").param(dual).update();
            jdbc.sql("DELETE FROM dbo.users WHERE id = ?").param(dual).update();
        }
    }

    @Test
    void absenceStreakRequiresConsecutiveUnverifiedDaysAndIgnoresClerkLockedDays() {
        long tempStudent = student(schoolA, "STK-1", "Sam", "Streak", "9900009991", true, "1.00", false, "01", null);
        // 3 unexcused days with a present day in the middle -> NOT 3 consecutive.
        absence(tempStudent, schoolA, "2026-10-01", "absent_unexcused");
        absence(tempStudent, schoolA, "2026-10-02", "present");
        absence(tempStudent, schoolA, "2026-10-05", "absent_unexcused");
        absence(tempStudent, schoolA, "2026-10-06", "absent_unexcused");
        // Another student with 3 consecutive unexcused days, where the middle day is clerk-locked -> NOT unverified.
        long lockedStudent = student(schoolA, "STK-2", "Sky", "Locked", "9900009992", true, "1.00", false, "01", null);
        absence(lockedStudent, schoolA, "2026-10-02", "absent_unexcused");
        absence(lockedStudent, schoolA, "2026-10-05", "absent_unexcused");
        absence(lockedStudent, schoolA, "2026-10-06", "absent_unexcused");
        jdbc.sql("INSERT INTO dbo.attendance_records (student_id, section_id, school_id, attendance_date, attendance_code_id, clerk_locked, locked_at) "
                + "SELECT ?, ?, ?, '2026-10-05', id, 1, SYSUTCDATETIME() FROM dbo.attendance_codes WHERE code = N'A'")
                .params(lockedStudent, s1, schoolA).update();
        try {
            // School A streak count stays 1 (only a5).
            assertThat(counts(ENGINE.compute(ds, tenant, clerkA, false))).containsEntry("unexcused_absence_streak", 1L);
        } finally {
            jdbc.sql("DELETE FROM dbo.attendance_records WHERE student_id IN (?, ?)").params(tempStudent, lockedStudent).update();
            jdbc.sql("DELETE FROM dbo.daily_attendances WHERE student_id IN (?, ?)").params(tempStudent, lockedStudent).update();
            jdbc.sql("DELETE FROM dbo.student_guardians WHERE student_id IN (?, ?)").params(tempStudent, lockedStudent).update();
            jdbc.sql("DELETE FROM dbo.enrollments WHERE student_id IN (?, ?)").params(tempStudent, lockedStudent).update();
            jdbc.sql("DELETE FROM dbo.students WHERE id IN (?, ?)").params(tempStudent, lockedStudent).update();
        }
    }

    @Test
    void scheduleChangeNotifiesTeachersOfRecentAddsAndDropsInLastThreeDays() {
        long newcomer = student(schoolA, "CHG-1", "Tess", "New", "9900008881", true, "1.00", false, "01", null);
        long dropper = student(schoolA, "CHG-2", "Uma", "Drop", "9900008882", true, "1.00", false, "01", null);
        // Added 2 days ago, dropped 1 day ago (clock is 2026-10-07).
        jdbc.sql("INSERT INTO dbo.student_schedules (student_id, section_id, start_date, status) VALUES (?, ?, '2026-10-05', N'active')")
                .params(newcomer, s1).update();
        jdbc.sql("INSERT INTO dbo.student_schedules (student_id, section_id, start_date, end_date, status) VALUES (?, ?, '2026-08-25', '2026-10-06', N'dropped')")
                .params(dropper, s1).update();
        try {
            TodoResult result = ENGINE.compute(ds, tenant, teacher1, false);
            assertThat(counts(result)).containsEntry("schedule_change", 2L);
            assertThat(item(result, "schedule_change").href()).isEqualTo("/attendance/sections/" + s1);
            // Registrars do not have todos.schedule_change.
            assertThat(counts(ENGINE.compute(ds, tenant, registrarA, false))).doesNotContainKey("schedule_change");
        } finally {
            jdbc.sql("DELETE FROM dbo.student_schedules WHERE student_id IN (?, ?)").params(newcomer, dropper).update();
            jdbc.sql("DELETE FROM dbo.student_guardians WHERE student_id IN (?, ?)").params(newcomer, dropper).update();
            jdbc.sql("DELETE FROM dbo.enrollments WHERE student_id IN (?, ?)").params(newcomer, dropper).update();
            jdbc.sql("DELETE FROM dbo.students WHERE id IN (?, ?)").params(newcomer, dropper).update();
        }
    }

    // ---- Count Day C1 & M1 ------------------------------------------------------------------------------------

    @Test
    void countDayFlagsInWindowNeedsPriorAndUnmarkedBeforeDeadlineWithEarliestReturnDeadline() {
        TodoResult result = ENGINE.compute(ds, tenant, registrarA, false);

        assertThat(result.items().getFirst().severity()).isEqualTo(TodoSeverity.CRITICAL);
        assertThat(result.items()).allSatisfy(i -> {
            assertThat(i.severity().label()).isNotBlank();
            assertThat(i.href() == null || i.href().startsWith("/")).isTrue();
            String text = i.title() + i.description();
            assertThat(text).doesNotContain("Ada").doesNotContain("Five").doesNotContain("A1");
        });
        List<Integer> severities = result.items().stream().map(i -> i.severity().ordinal()).toList();
        assertThat(severities).isSorted();

        TodoItem countDay = item(result, "count_day_eligibility_audit");
        // a5 (in_window), a4 (needs_prior_attendance), a1 (unmarked) = 3; a3 (not_counted) is NOT flagged.
        assertThat(countDay.count()).isEqualTo(3);
        assertThat(countDay.description())
                .contains("1 in return window")
                .contains("1 need prior attendance")
                .contains("1 unmarked on Count Day")
                .contains("earliest return deadline 2026-10-15")
                .doesNotContain("not counted")
                .doesNotContain("part of their FTE");
        assertThat(countDay.key()).isEqualTo("count_day_eligibility_audit:s" + schoolA + ":2026-10-01");
        assertThat(countDay.canSnooze()).isTrue();
    }

    @Test
    void countDayUsesCalendarDaysOnlyAndIgnoresJsonFallback() {
        // Put a fall count day in state_fields_json for 2026-11-15 with NO calendar_days row; must be ignored (M1).
        jdbc.sql("UPDATE dbo.school_years SET state_fields_json = N'{\"count_day_fall_on\":\"2026-11-15\"}' WHERE id = 1").update();
        try {
            Clock november = Clock.fixed(Instant.parse("2026-11-20T10:30:00Z"), ZoneOffset.UTC);
            TodoEngine later = new TodoEngine(REACHES, "MI", november, getClass().getClassLoader());
            assertThat(counts(later.compute(ds, tenant, registrarA, false))).doesNotContainKey("count_day_eligibility_audit");
        } finally {
            jdbc.sql("UPDATE dbo.school_years SET state_fields_json = N'{}' WHERE id = 1").update();
        }
    }

    @Test
    void theCountDayLineGoesQuietOnceItsWindowHasClosed() {
        Clock november = Clock.fixed(Instant.parse("2026-11-20T10:30:00Z"), ZoneOffset.UTC);
        TodoEngine later = new TodoEngine(REACHES, "MI", november, getClass().getClassLoader());

        assertThat(counts(later.compute(ds, tenant, registrarA, false))).doesNotContainKey("count_day_eligibility_audit");
    }

    @Test
    void aStateWithNoInstalledPackSimplyHasNoCountDayLine() {
        TodoEngine other = new TodoEngine(REACHES, "ZZ", CLOCK, getClass().getClassLoader());

        Map<String, Long> counts = counts(other.compute(ds, tenant, registrarA, false));
        assertThat(counts).doesNotContainKey("count_day_eligibility_audit").containsKey("missing_state_student_id");
    }

    @Test
    void anInactiveUserReachesNothing() {
        long inactive = user("gone", "registrar", schoolA);
        jdbc.sql("UPDATE dbo.users SET status = N'inactive' WHERE id = ?").param(inactive).update();

        assertThat(ENGINE.compute(ds, tenant, inactive, false).items()).isEmpty();
        assertThat(STAFF_TODAY.forUser(ds, inactive)).isNull();
    }

    @Test
    void computingTheWholeHomeStaysWithinTheBudget() {
        for (int i = 0; i < 3; i++) {
            HomeReach reach = REACHES.reachOf(ds, registrarA);
            ENGINE.compute(ds, tenant, reach, false);
        }
        long trip = median(7, () -> jdbc.sql("SELECT COUNT(*) FROM dbo.schools").query(Long.class).single());
        long home = median(7, () -> {
            HomeReach reach = REACHES.reachOf(ds, registrarA);
            TEACHER_NOW.forReach(ds, reach);
            STAFF_TODAY.forReach(ds, reach);
            ENGINE.compute(ds, tenant, reach, false);
        });
        long budget = Math.max(150, 60 * trip);
        System.out.println("Home compute median: " + home + " ms; one round trip: " + trip + " ms; budget: " + budget + " ms");
        assertThat(home).as("median ms (shared reach + cached Count Day), round trip " + trip + " ms").isLessThanOrEqualTo(budget);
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

    // ---- dismissals (I1 single-rule + I5 year/count resurfacing) ----------------------------------------------

    @Test
    void dismissingHidesAnItemUntilItIsRestoredAndOnlyForThePersonWhoDismissedIt() {
        String key = "missing_guardian_contact:y1:s" + schoolA + ":c1";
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
        assertThat(shown.items().getLast().key()).isEqualTo(key);
        long otherRegistrar = user("registrar.a2", "registrar", schoolA);
        assertThat(keys(ENGINE.compute(ds, tenant, otherRegistrar, false))).contains(key);

        assertThat(ENGINE.restoreTodo(ds, registrarA, key)).isTrue();
        assertThat(keys(ENGINE.compute(ds, tenant, registrarA, false))).contains(key);
        assertThat(ENGINE.restoreTodo(ds, registrarA, key)).isFalse();
    }

    @Test
    void undatedDismissalIncludesSchoolYearAndResurfacesWhenCountIncreases() {
        String key1 = "missing_guardian_contact:y1:s" + schoolA + ":c1";
        ENGINE.dismiss(ds, tenant, registrarA, key1, false);
        assertThat(keys(ENGINE.compute(ds, tenant, registrarA, false))).doesNotContain(key1);

        // Add a second student with no guardian at school A -> count rises from 1 to 2 -> item resurfaces!
        long extra = student(schoolA, "NG-2", "Zoe", "NoGuard", "9900007777", false, "1.00", false, "01", null);
        try {
            String key2 = "missing_guardian_contact:y1:s" + schoolA + ":c2";
            TodoResult afterIncrease = ENGINE.compute(ds, tenant, registrarA, false);
            assertThat(keys(afterIncrease)).contains(key2);
            assertThat(item(afterIncrease, "missing_guardian_contact").count()).isEqualTo(2);
        } finally {
            jdbc.sql("DELETE FROM dbo.enrollments WHERE student_id = ?").param(extra).update();
            jdbc.sql("DELETE FROM dbo.students WHERE id = ?").param(extra).update();
            ENGINE.restoreTodo(ds, registrarA, key1);
        }
    }

    @Test
    void aSnoozeComesBackWhenItEndsAndDismissingTwiceIsHarmless() {
        String key = "fte_imbalance_alert:y1:s" + schoolA + ":c1";
        ENGINE.dismissTodo(ds, registrarA, schoolA, key, Instant.now().plusSeconds(3600));
        ENGINE.dismissTodo(ds, registrarA, schoolA, key, Instant.now().plusSeconds(7200));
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
        String own = "missing_state_student_id:y1:s" + schoolA + ":c1";
        ENGINE.dismiss(ds, tenant, registrarA, own, true);
        Map<String, Object> row = jdbc.sql("SELECT school_id, snoozed_until FROM dbo.todo_dismissals WHERE user_id = ? AND todo_key = ?")
                .params(registrarA, own).query((rs, n) -> Map.<String, Object>of("school", rs.getLong("school_id"),
                        "until", rs.getTimestamp("snoozed_until") != null))
                .single();
        assertThat(row).containsEntry("school", schoolA).containsEntry("until", true);
        ENGINE.restoreTodo(ds, registrarA, own);

        assertThatThrownBy(() -> ENGINE.dismiss(ds, tenant, registrarA, "missing_state_student_id:y1:s" + schoolB + ":c3", false))
                .isInstanceOf(NoSuchElementException.class);
        assertThatThrownBy(() -> ENGINE.dismiss(ds, tenant, registrarA, "made_up:s1", false))
                .isInstanceOf(NoSuchElementException.class);
        assertThatThrownBy(() -> ENGINE.dismiss(ds, tenant, teacher1, own, false)).isInstanceOf(NoSuchElementException.class);
        assertThatThrownBy(() -> ENGINE.dismissTodo(ds, registrarA, schoolA, "bad key with spaces", null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(jdbc.sql("SELECT COUNT(*) FROM dbo.todo_dismissals WHERE todo_key LIKE N'%:s" + schoolB + "%' OR todo_key = N'made_up:s1'")
                .query(Long.class).single()).isZero();
    }

    @Test
    void anUnsubmittedAttendanceDismissalIsForTodayOnly() {
        String today = "unsubmitted_attendance:s" + schoolA + ":2026-10-07";
        assertThat(keys(ENGINE.compute(ds, tenant, clerkA, false))).contains(today);
        ENGINE.dismiss(ds, tenant, clerkA, today, false);

        TodoEngine tomorrow = new TodoEngine(REACHES, "MI", Clock.fixed(Instant.parse("2026-10-08T10:30:00Z"), ZoneOffset.UTC),
                getClass().getClassLoader());
        assertThat(keys(tomorrow.compute(ds, tenant, clerkA, false))).contains("unsubmitted_attendance:s" + schoolA + ":2026-10-08");
        ENGINE.restoreTodo(ds, clerkA, today);
    }

    // ---- plugin rules: SPI, C3 SQL smuggling, I2 budget & LinkageError ----------------------------------------

    @Test
    void rulesFromAnInstalledProviderAreMergedWithTheBuiltInsAndRunAsTheSignedInPerson() throws Exception {
        try (URLClassLoader loader = loaderWithProviders(PluginProvider.class)) {
            TodoEngine engine = new TodoEngine(REACHES, "MI", CLOCK, loader, Duration.ofSeconds(60));
            assertThat(engine.pluginRuleIds()).containsExactlyInAnyOrder("test.no-roll-call", "test.big-rooms");

            TodoResult district = engine.compute(ds, tenant, districtAdmin, false);
            assertThat(counts(district)).containsEntry("missing_state_student_id", 4L).containsEntry("test.no-roll-call", 1L);
            TodoItem plugin = item(district, "test.no-roll-call");
            assertThat(plugin.custom()).isTrue();
            assertThat(plugin.severity()).isEqualTo(TodoSeverity.INFO);
            assertThat(plugin.title()).isEqualTo("Sections that skip roll call");
            assertThat(counts(district)).doesNotContainKey("test.big-rooms");

            assertThat(counts(engine.compute(ds, tenant, registrarB, false))).doesNotContainKey("test.no-roll-call");
            engine.dismiss(ds, tenant, districtAdmin, plugin.key(), false);
            assertThat(keys(engine.compute(ds, tenant, districtAdmin, false))).doesNotContain(plugin.key());
            engine.restoreTodo(ds, districtAdmin, plugin.key());
        }
    }

    @Test
    void adversarialPluginWhereClauseSqlSmugglingAndBadResultShapesAreRejectedFailClosed() throws Exception {
        try (URLClassLoader loader = loaderWithProviders(HostileProvider.class)) {
            TodoEngine engine = new TodoEngine(REACHES, "MI", CLOCK, loader, Duration.ofSeconds(60));

            TodoResult result = engine.compute(ds, tenant, districtAdmin, false);

            assertThat(result.skippedRules()).containsExactlyInAnyOrder(
                    "evil.drop", "evil.base-table", "evil.unknown-view", "evil.union-smuggle", "evil.top-having");
            assertThat(counts(result)).doesNotContainKeys(
                    "evil.drop", "evil.base-table", "evil.unknown-view", "evil.union-smuggle", "evil.top-having");
            assertThat(counts(result)).containsKey("missing_state_student_id");
            assertThat(jdbc.sql("SELECT COUNT(*) FROM dbo.students").query(Long.class).single()).isEqualTo(9);
        }

        // Direct unit checks for C3 fail-closed result shape guards: >1 row, wrong column name, extra column, non-numeric.
        assertThatThrownBy(() -> SpiTodoRules.extractCount(
                new SisQueryResult(List.of("student_id"), List.of(Map.of("student_id", 42L)), 1)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> SpiTodoRules.extractCount(
                new SisQueryResult(List.of("n", "extra"), List.of(Map.of("n", 1L, "extra", 2L)), 1)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> SpiTodoRules.extractCount(
                new SisQueryResult(List.of("n"), List.of(Map.of("n", 1L), Map.of("n", 2L)), 1)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> SpiTodoRules.extractCount(
                new SisQueryResult(List.of("n"), List.of(Map.of("n", "not-a-number")), 1)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(SpiTodoRules.extractCount(new SisQueryResult(List.of("N"), List.of(Map.of("N", 7)), 1))).isEqualTo(7L);
    }

    @Test
    void aHangingPluginReturnsWithinBudgetWithoutFailingHome() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        SpiTodoRules.QueryExecutor hanging = (t, uid, sql, timeout) -> {
            try {
                release.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return new SisQueryResult(List.of("n"), List.of(Map.of("n", 99)), 5000);
        };
        try (URLClassLoader loader = loaderWithProviders(PluginProvider.class)) {
            TodoEngine engine = new TodoEngine(REACHES, "MI", CLOCK, loader, Duration.ofMillis(400), hanging);
            long started = System.nanoTime();
            TodoResult result = engine.compute(ds, tenant, districtAdmin, false);
            long elapsedMs = (System.nanoTime() - started) / 1_000_000;

            assertThat(elapsedMs).as("must return near the 400 ms budget, not wait for the 10s hang").isLessThan(2000L);
            assertThat(result.skippedRules()).containsExactlyInAnyOrder("test.no-roll-call", "test.big-rooms");
            assertThat(counts(result)).containsKey("missing_state_student_id");
        } finally {
            release.countDown();
        }
    }

    @Test
    void aProviderThrowingLinkageErrorIsIsolatedAndHealthyProvidersStillRun() throws Exception {
        try (URLClassLoader loader = loaderWithProviders(LinkageErrorProvider.class, PluginProvider.class)) {
            TodoEngine engine = new TodoEngine(REACHES, "MI", CLOCK, loader, Duration.ofSeconds(60));

            assertThat(engine.pluginRuleIds()).containsExactlyInAnyOrder("test.no-roll-call", "test.big-rooms");
            TodoResult result = engine.compute(ds, tenant, districtAdmin, false);
            assertThat(counts(result)).containsEntry("test.no-roll-call", 1L);
        }
    }

    @Test
    void aProviderCannotTakeABuiltInRulesIdOrUseAMalformedOne() throws Exception {
        try (URLClassLoader loader = loaderWithProviders(CollidingProvider.class)) {
            TodoEngine engine = new TodoEngine(REACHES, "MI", CLOCK, loader, Duration.ofSeconds(60));

            assertThat(engine.pluginRuleIds()).containsExactly("fine.rule");
        }
    }

    // ---- fixtures ---------------------------------------------------------------------------------------------

    @SafeVarargs
    private static URLClassLoader loaderWithProviders(Class<? extends TodoRuleProvider>... providers) throws IOException {
        Path dir = Files.createTempDirectory("todo-providers");
        Path services = Files.createDirectories(dir.resolve("META-INF/services"));
        StringBuilder content = new StringBuilder();
        for (Class<? extends TodoRuleProvider> p : providers) {
            content.append(p.getName()).append('\n');
        }
        Files.writeString(services.resolve("org.hydrogen.spi.TodoRuleProvider"), content.toString());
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
                    new TodoRule("evil.unknown-view", "Unknown view", "", Severity.CRITICAL, "reporting.no_such_view", "1 = 1"),
                    new TodoRule("evil.union-smuggle", "Smuggle", "", Severity.CRITICAL, "reporting.sections_v",
                            "1 = 1) HAVING (1 = 0) UNION ALL SELECT TOP 1 student_id FROM reporting.students_v WHERE (last_name = N'Smith'"),
                    new TodoRule("evil.top-having", "Top having", "", Severity.CRITICAL, "reporting.sections_v",
                            "1 = 1 GROUP BY school_id HAVING COUNT(*) > 0"));
        }
    }

    public static final class LinkageErrorProvider implements TodoRuleProvider {
        @Override
        public List<TodoRule> rules() {
            throw new NoClassDefFoundError("com/example/MissingPluginDependency");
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

    private static TodoItem item(TodoResult result, String ruleId) {
        return result.items().stream().filter(i -> i.ruleId().equals(ruleId)).findFirst().orElseThrow();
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
            String fte, boolean withdrawn, String entryCode, String exitCode) {
        long id = insert("INSERT INTO dbo.students (school_id, sis_id, first_name, last_name, grade_level, state_student_id) VALUES ("
                + school + ", N'" + sis + "', N'" + first + "', N'" + last + "', N'09', " + (stateId == null ? "NULL" : "N'" + stateId + "'") + ")");
        jdbc.sql("INSERT INTO dbo.enrollments (student_id, school_id, school_year_id, grade_level, start_date, end_date, is_primary, enrollment_role, fte, entry_code, exit_code) VALUES ("
                + id + ", " + school + ", 1, N'09', '2026-08-25', " + (withdrawn ? "'2026-09-20'" : "NULL")
                + ", 1, N'home', " + fte + ", "
                + (entryCode == null ? "NULL" : "N'" + entryCode + "'") + ", "
                + (exitCode == null ? "NULL" : "N'" + exitCode + "'") + ")").update();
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
