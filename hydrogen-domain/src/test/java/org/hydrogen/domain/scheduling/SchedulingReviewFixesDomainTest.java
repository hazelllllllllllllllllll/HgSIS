package org.hydrogen.domain.scheduling;

import static org.assertj.core.api.Assertions.assertThat;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.lock.AppLockService;
import org.hydrogen.db.migration.HydrogenMigrator;
import org.hydrogen.domain.enrollment.ServiceResult;
import org.hydrogen.domain.roles.StudentScopeService;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.testcontainers.mssqlserver.MSSQLServerContainer;

/**
 * Regression tests for the M2 Task 2 review findings (C1, I1, I2, I5, I6 and the minor fixes), each against
 * its own fresh schools in a dedicated SQL Server 2022 database.
 */
class SchedulingReviewFixesDomainTest {

    private static final MSSQLServerContainer SQL_SERVER =
            new MSSQLServerContainer("mcr.microsoft.com/mssql/server:2022-latest").withReuse(true);

    static {
        SQL_SERVER.start();
    }

    private static HikariDataSource ds;
    private static JdbcClient jdbc;
    private static BellScheduleService bellSchedules;
    private static CourseSectionService courseSections;
    private static StudentScheduleService studentSchedules;
    private static SchedulingScopeService schedulingScope;

    private static long districtId;
    private static long schoolYearId;
    private static long registrarId;
    private static int schoolSeq;

    @BeforeAll
    static void setUpDatabase() throws SQLException {
        String dbName = "sched_fix_" + UUID.randomUUID().toString().replace("-", "").substring(0, 10);
        try (Connection c = DriverManager.getConnection(
                        SQL_SERVER.getJdbcUrl(), SQL_SERVER.getUsername(), SQL_SERVER.getPassword());
                Statement s = c.createStatement()) {
            s.execute("CREATE DATABASE " + dbName);
        }
        String url = "jdbc:sqlserver://" + SQL_SERVER.getHost() + ":" + SQL_SERVER.getMappedPort(1433)
                + ";databaseName=" + dbName + ";encrypt=true;trustServerCertificate=true";
        HikariConfig cfg = new HikariConfig();
        cfg.setJdbcUrl(url);
        cfg.setUsername(SQL_SERVER.getUsername());
        cfg.setPassword(SQL_SERVER.getPassword());
        cfg.setMaximumPoolSize(8);
        ds = new HikariDataSource(cfg);

        new HydrogenMigrator().migrateDistrict(new TenantDescriptor(
                "schedfix", "Scheduling Fix District", Set.of("schedfix.test"), url, null, null, null, null, null,
                TenantDescriptor.STATUS_ACTIVE), ds);

        jdbc = JdbcClient.create(ds);
        districtId = insert("INSERT INTO dbo.districts (slug, name) VALUES (N'schedfix', N'Scheduling Fix District')");
        schoolYearId = insert("INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) "
                + "VALUES (N'2026-27', '2026-08-25', '2027-06-12', 1)");
        registrarId = insert("INSERT INTO dbo.users (email, display_name) VALUES (N'reg@schedfix.test', N'Riley Registrar')");

        bellSchedules = new BellScheduleService();
        courseSections = new CourseSectionService();
        studentSchedules = new StudentScheduleService(new AppLockService(), new ScheduleConflictChecker());
        schedulingScope = new SchedulingScopeService(new StudentScopeService());
    }

    @AfterAll
    static void tearDown() {
        if (ds != null) {
            ds.close();
        }
    }

    // ---- C1: uncapped sections ----------------------------------------------------------------------

    @Test
    void sectionWithNullCapAcceptsEnrollmentsAndMapsSchoolIdsWithoutLosingNulls() {
        long school = school("Uncapped High");
        long period = period(school, "U1", LocalTime.of(8, 0), LocalTime.of(8, 50));
        long course = course("UNCAP-1");
        long section = section(school, null, course, "U-01", period, null, null);
        assertThat(courseSections.findSection(ds, section).orElseThrow().maxEnrollment()).isNull();

        for (int i = 0; i < 3; i++) {
            long student = student(school, "UNC-" + i);
            ServiceResult<Long> result = studentSchedules.enrollInSection(ds, registrarId,
                    new EnrollStudentRequest(student, section, LocalDate.of(2026, 9, 1), null, null));
            assertThat(result.ok()).as("enrollment %d into an uncapped section: %s", i, result.problems()).isTrue();
        }

        // District-wide course and term keep a NULL school, school-bound ones keep theirs
        long schoolCourse = courseSections.createCourse(ds, new CourseInput(
                districtId, school, "UNCAP-S", "School-only", null, null, null, null, null, false)).value();
        assertThat(courseSections.findCourse(ds, course).orElseThrow().schoolId()).isNull();
        assertThat(courseSections.findCourse(ds, schoolCourse).orElseThrow().schoolId()).isEqualTo(school);
        long districtTerm = insert("INSERT INTO dbo.terms (school_year_id, school_id, code, name, term_kind, starts_on, ends_on, is_current) "
                + "VALUES (" + schoolYearId + ", NULL, N'DW', N'District Year', N'year', '2026-08-25', '2027-06-12', 0)");
        assertThat(courseSections.listTerms(ds, schoolYearId, school))
                .filteredOn(t -> t.id() == districtTerm)
                .singleElement()
                .satisfies(t -> assertThat(t.schoolId()).isNull());
    }

    // ---- I2: host link ------------------------------------------------------------------------------

    @Test
    void hostSchoolRequiresAnActiveProgramLinkFromTheOfferingSchool() {
        long offering = school("Link Sender");
        long linkedHost = school("Linked Center");
        long unlinkedHost = school("Unlinked Center");
        long inactiveHost = school("Inactive Link Center");
        link(offering, linkedHost, true);
        link(offering, inactiveHost, false);
        long course = course("LINK-1");

        ServiceResult<Long> unlinked = courseSections.createSection(ds, new SectionInput(
                schoolYearId, null, offering, unlinkedHost, course, "L-1", null, null, null, 20, true));
        assertThat(unlinked.ok()).isFalse();
        assertThat(unlinked.problems()).anyMatch(p -> p.field().equals("hostSchoolId"));

        ServiceResult<Long> inactive = courseSections.createSection(ds, new SectionInput(
                schoolYearId, null, offering, inactiveHost, course, "L-2", null, null, null, 20, true));
        assertThat(inactive.ok()).isFalse();
        assertThat(inactive.problems()).anyMatch(p -> p.field().equals("hostSchoolId"));

        ServiceResult<Long> linked = courseSections.createSection(ds, new SectionInput(
                schoolYearId, null, offering, linkedHost, course, "L-3", null, null, null, 20, true));
        assertThat(linked.ok()).as("%s", linked.problems()).isTrue();

        // Updating a section to point at an unlinked host is refused too
        ServiceResult<Void> update = courseSections.updateSection(ds, linked.value(), new SectionInput(
                schoolYearId, null, offering, unlinkedHost, course, "L-3", null, null, null, 20, true), true);
        assertThat(update.ok()).isFalse();
        assertThat(update.problems()).anyMatch(p -> p.field().equals("hostSchoolId"));
    }

    // ---- I6: section parts must belong to the right schools -----------------------------------------

    @Test
    void sectionRefusesAnotherSchoolsPeriodCourseOrTerm() {
        long offering = school("Parts High");
        long host = school("Parts Center");
        long foreign = school("Parts Foreign");
        link(offering, host, true);
        long offeringPeriod = period(offering, "PP1", LocalTime.of(8, 0), LocalTime.of(8, 50));
        long hostPeriod = period(host, "HP1", LocalTime.of(8, 0), LocalTime.of(8, 50));
        long foreignPeriod = period(foreign, "FP1", LocalTime.of(8, 0), LocalTime.of(8, 50));
        long districtCourse = course("PARTS-D");
        long foreignCourse = courseSections.createCourse(ds, new CourseInput(
                districtId, foreign, "PARTS-F", "Foreign course", null, null, null, null, null, false)).value();
        long offeringTerm = term(offering, "PT1");
        long foreignTerm = term(foreign, "FT1");

        ServiceResult<Long> foreignPeriodResult = courseSections.createSection(ds, new SectionInput(
                schoolYearId, null, offering, null, districtCourse, "P-1", foreignPeriod, null, null, 20, true));
        assertThat(foreignPeriodResult.problems()).anyMatch(p -> p.field().equals("bellPeriodId"));

        // A hosted section meets on the host's bells, so the offering school's own period is refused
        ServiceResult<Long> offeringPeriodWhenHosted = courseSections.createSection(ds, new SectionInput(
                schoolYearId, null, offering, host, districtCourse, "P-2", offeringPeriod, null, null, 20, true));
        assertThat(offeringPeriodWhenHosted.problems()).anyMatch(p -> p.field().equals("bellPeriodId"));

        ServiceResult<Long> foreignCourseResult = courseSections.createSection(ds, new SectionInput(
                schoolYearId, null, offering, null, foreignCourse, "P-3", offeringPeriod, null, null, 20, true));
        assertThat(foreignCourseResult.problems()).anyMatch(p -> p.field().equals("courseId"));

        ServiceResult<Long> foreignTermResult = courseSections.createSection(ds, new SectionInput(
                schoolYearId, foreignTerm, offering, null, districtCourse, "P-4", offeringPeriod, null, null, 20, true));
        assertThat(foreignTermResult.problems()).anyMatch(p -> p.field().equals("termId"));

        assertThat(courseSections.createSection(ds, new SectionInput(
                schoolYearId, offeringTerm, offering, null, districtCourse, "P-5", offeringPeriod, null, null, 20, true)).ok())
                .isTrue();
        assertThat(courseSections.createSection(ds, new SectionInput(
                schoolYearId, offeringTerm, offering, host, districtCourse, "P-6", hostPeriod, null, null, 20, true)).ok())
                .isTrue();
    }

    // ---- I5: rotation codes across calendars --------------------------------------------------------

    @Test
    void crossSchoolConflictIsDecidedByActualMeetingDatesNotLiteralDayCodes() {
        long home = school("Calendar Home");
        long host = school("Calendar Host");
        link(home, host, true);
        long homeP1 = period(home, "CH1", LocalTime.of(8, 0), LocalTime.of(8, 50));
        long hostP1 = period(host, "CC1", LocalTime.of(8, 0), LocalTime.of(8, 50));
        long homeP2 = period(home, "CH2", LocalTime.of(10, 0), LocalTime.of(10, 50));
        long hostP2 = period(host, "CC2", LocalTime.of(10, 0), LocalTime.of(10, 50));
        long course = course("CAL-1");

        // Home runs A/B, the host runs its own C/D/A days on different dates
        day(home, LocalDate.of(2026, 9, 1), "A");
        day(home, LocalDate.of(2026, 9, 2), "B");
        day(home, LocalDate.of(2026, 9, 3), "B");
        day(host, LocalDate.of(2026, 9, 1), "C");
        day(host, LocalDate.of(2026, 9, 2), "D");
        day(host, LocalDate.of(2026, 9, 3), "A");

        long homeA = section(home, null, course, "CAL-HA", homeP1, "A", null);
        long hostC = section(home, host, course, "CAL-XC", hostP1, "C", null);
        long homeA2 = section(home, null, course, "CAL-HA2", homeP2, "A", null);
        long hostA2 = section(home, host, course, "CAL-XA2", hostP2, "A", null);

        LocalDate start = LocalDate.of(2026, 9, 1);

        // Home A and host C both meet on 2026-09-01 at 08:00: a real conflict, although "A" <> "C"
        long s1 = student(home, "CAL-S1");
        assertThat(studentSchedules.enrollInSection(ds, registrarId,
                new EnrollStudentRequest(s1, homeA, start, LocalDate.of(2026, 9, 3), null)).ok()).isTrue();
        ServiceResult<Long> clash = studentSchedules.enrollInSection(ds, registrarId,
                new EnrollStudentRequest(s1, hostC, start, LocalDate.of(2026, 9, 3), null));
        assertThat(clash.ok()).isFalse();
        assertThat(clash.problems()).anyMatch(p -> p.message().contains("CAL-HA"));

        // Home A (2026-09-01) and host A (2026-09-03) never share a date: no conflict, although "A" = "A"
        long s2 = student(home, "CAL-S2");
        assertThat(studentSchedules.enrollInSection(ds, registrarId,
                new EnrollStudentRequest(s2, homeA2, start, LocalDate.of(2026, 9, 3), null)).ok()).isTrue();
        ServiceResult<Long> disjoint = studentSchedules.enrollInSection(ds, registrarId,
                new EnrollStudentRequest(s2, hostA2, start, LocalDate.of(2026, 9, 3), null));
        assertThat(disjoint.ok()).as("%s", disjoint.problems()).isTrue();
    }

    @Test
    void crossSchoolConflictUsesTheBellScheduleRunningThatDay() {
        long home = school("Bells Home");
        long host = school("Bells Host");
        link(home, host, true);
        long regular = bellSchedules.createSchedule(ds, new BellScheduleInput(
                home, schoolYearId, "Bells Regular", "regular", true)).value();
        long assembly = bellSchedules.createSchedule(ds, new BellScheduleInput(
                home, schoolYearId, "Bells Assembly", "assembly", false)).value();
        long homeP1 = bellSchedules.createPeriod(ds, new BellPeriodInput(
                regular, 1, "BP1", "Period 1", LocalTime.of(8, 0), LocalTime.of(8, 50), 50, false, true, 1)).value();
        // On the assembly schedule, period BP1 runs an hour later
        bellSchedules.createPeriod(ds, new BellPeriodInput(
                assembly, 1, "BP1", "Period 1 (assembly)", LocalTime.of(9, 0), LocalTime.of(9, 50), 50, false, true, 1));
        long hostP1 = period(host, "BX1", LocalTime.of(8, 0), LocalTime.of(8, 50));
        long course = course("BELL-1");

        // The only shared date runs the assembly schedule at home
        bellSchedules.upsertRotationDay(ds, new RotationDayInput(
                home, schoolYearId, LocalDate.of(2026, 9, 1), true, null, assembly, "Assembly"));
        day(host, LocalDate.of(2026, 9, 1), null);

        long homeDaily = section(home, null, course, "BELL-H", homeP1, null, null);
        long hostDaily = section(home, host, course, "BELL-X", hostP1, null, null);
        long student = student(home, "BELL-S1");
        LocalDate start = LocalDate.of(2026, 9, 1);
        assertThat(studentSchedules.enrollInSection(ds, registrarId,
                new EnrollStudentRequest(student, homeDaily, start, LocalDate.of(2026, 9, 1), null)).ok()).isTrue();
        ServiceResult<Long> result = studentSchedules.enrollInSection(ds, registrarId,
                new EnrollStudentRequest(student, hostDaily, start, LocalDate.of(2026, 9, 1), null));
        assertThat(result.ok()).as("%s", result.problems()).isTrue();
    }

    @Test
    void anAToFRotationHasNoFalseAVersusFConflicts() {
        // Same school: the literal path, where the calendar defines F as a rotation day, not Friday
        long school = school("Six Day High");
        LocalDate date = LocalDate.of(2026, 9, 1);
        for (String code : List.of("A", "B", "C", "D", "E", "F")) {
            day(school, date, code);
            date = date.plusDays(1);
        }
        long p1 = period(school, "SD1", LocalTime.of(8, 0), LocalTime.of(8, 50));
        long course = course("SIX-1");
        long dayA = section(school, null, course, "SIX-A", p1, "A", null);
        long dayF = section(school, null, course, "SIX-F", p1, "F", null);
        long student = student(school, "SIX-S1");
        LocalDate start = LocalDate.of(2026, 9, 1);
        assertThat(studentSchedules.enrollInSection(ds, registrarId,
                new EnrollStudentRequest(student, dayA, start, null, null)).ok()).isTrue();
        ServiceResult<Long> sameSchool = studentSchedules.enrollInSection(ds, registrarId,
                new EnrollStudentRequest(student, dayF, start, null, null));
        assertThat(sameSchool.ok()).as("%s", sameSchool.problems()).isTrue();

        // Across schools: A days at one school and F days at the other fall on different dates
        long other = school("Six Day Center");
        link(school, other, true);
        LocalDate otherDate = LocalDate.of(2026, 9, 1);
        for (String code : List.of("F", "E", "D", "C", "B", "A")) {
            day(other, otherDate, code);
            otherDate = otherDate.plusDays(1);
        }
        long p2 = period(school, "SD2", LocalTime.of(10, 0), LocalTime.of(10, 50));
        long otherP2 = period(other, "SX2", LocalTime.of(10, 0), LocalTime.of(10, 50));
        long homeA = section(school, null, course, "SIX-A2", p2, "A", null);
        long centerF = section(school, other, course, "SIX-F2", otherP2, "F", null);
        long student2 = student(school, "SIX-S2");
        assertThat(studentSchedules.enrollInSection(ds, registrarId,
                new EnrollStudentRequest(student2, homeA, start, LocalDate.of(2026, 9, 6), null)).ok()).isTrue();
        // home A = 2026-09-01; the center's F = 2026-09-01 too, so this one IS a conflict...
        assertThat(studentSchedules.enrollInSection(ds, registrarId,
                new EnrollStudentRequest(student2, centerF, start, LocalDate.of(2026, 9, 6), null)).ok()).isFalse();
        // ...while the center's A (2026-09-06, a Sunday nobody listed as F at home) is not
        long centerA = section(school, other, course, "SIX-A3", otherP2, "A", null);
        long student3 = student(school, "SIX-S3");
        assertThat(studentSchedules.enrollInSection(ds, registrarId,
                new EnrollStudentRequest(student3, homeA, start, LocalDate.of(2026, 9, 6), null)).ok()).isTrue();
        ServiceResult<Long> crossAF = studentSchedules.enrollInSection(ds, registrarId,
                new EnrollStudentRequest(student3, centerA, start, LocalDate.of(2026, 9, 6), null));
        assertThat(crossAF.ok()).as("%s", crossAF.problems()).isTrue();

        // Two weekday-letter codes compare as weekday sets; anything else differing is a separate label
        assertThat(ScheduleConflictChecker.rotationDaysOverlap("A", "F")).isFalse();
        assertThat(ScheduleConflictChecker.rotationDaysOverlap("MWF", "F")).isTrue();
        assertThat(ScheduleConflictChecker.rotationDaysOverlap("MWF", "M")).isTrue();
        assertThat(ScheduleConflictChecker.rotationDaysOverlap("MWF", "MW")).isTrue();
        assertThat(ScheduleConflictChecker.rotationDaysOverlap("MWF", "TR")).isFalse();
        assertThat(ScheduleConflictChecker.rotationDaysOverlap("A", "MWF")).isFalse();
        assertThat(ScheduleConflictChecker.rotationDaysOverlap(null, "A")).isTrue();
    }

    @Test
    void dayCodesAreOpaqueAtASchoolWithNoCalendarAndWeekdaysOnlyWhereTheCalendarSaysSo() {
        // No rotation_days at all: A and F are just labels, so no false conflict
        long unseeded = school("No Calendar High");
        long p1 = period(unseeded, "NC1", LocalTime.of(8, 0), LocalTime.of(8, 50));
        long course = course("NOCAL-1");
        long dayA = section(unseeded, null, course, "NC-A", p1, "A", null);
        long dayF = section(unseeded, null, course, "NC-F", p1, "F", null);
        long student = student(unseeded, "NC-S1");
        LocalDate start = LocalDate.of(2026, 9, 1);
        assertThat(studentSchedules.enrollInSection(ds, registrarId,
                new EnrollStudentRequest(student, dayA, start, null, null)).ok()).isTrue();
        assertThat(studentSchedules.enrollInSection(ds, registrarId,
                new EnrollStudentRequest(student, dayF, start, null, null)).ok()).isTrue();

        // A weekday calendar (rows, no rotation codes): MWF and M share Mondays, MWF and TR never meet
        long weekday = school("Weekday High");
        day(weekday, LocalDate.of(2026, 9, 1), null);
        long w1 = period(weekday, "WK1", LocalTime.of(8, 0), LocalTime.of(8, 50));
        long mwf = section(weekday, null, course, "WK-MWF", w1, "MWF", null);
        long tr = section(weekday, null, course, "WK-TR", w1, "TR", null);
        long mon = section(weekday, null, course, "WK-M", w1, "M", null);
        long student2 = student(weekday, "WK-S1");
        assertThat(studentSchedules.enrollInSection(ds, registrarId,
                new EnrollStudentRequest(student2, mwf, start, null, null)).ok()).isTrue();
        assertThat(studentSchedules.enrollInSection(ds, registrarId,
                new EnrollStudentRequest(student2, tr, start, null, null)).ok()).isTrue();
        assertThat(studentSchedules.enrollInSection(ds, registrarId,
                new EnrollStudentRequest(student2, mon, start, null, null)).ok()).isFalse();
    }

    // ---- Re-review: partly seeded calendars (C-1), day-code semantics (I-1), bell fallback (M-2) -----

    @Test
    void holidayOnlyCalendarStillChecksEveryOtherWeekday() {
        long home = school("Holiday Home");
        long center = school("Holiday Center");
        link(home, center, true);
        // The center has entered only its winter break
        dayOff(center, LocalDate.of(2026, 12, 24));
        long homeP = period(home, "HH1", LocalTime.of(8, 0), LocalTime.of(8, 50));
        long centerP = period(center, "HC1", LocalTime.of(8, 0), LocalTime.of(8, 50));
        long course = course("HOL-1");
        long homeDaily = section(home, null, course, "HOL-H", homeP, null, null);
        long centerDaily = section(home, center, course, "HOL-C", centerP, null, null);
        long student = student(home, "HOL-S1");
        LocalDate spring = LocalDate.of(2027, 3, 1);
        assertThat(studentSchedules.enrollInSection(ds, registrarId,
                new EnrollStudentRequest(student, homeDaily, spring, null, null)).ok()).isTrue();
        ServiceResult<Long> clash = studentSchedules.enrollInSection(ds, registrarId,
                new EnrollStudentRequest(student, centerDaily, spring, null, null));
        assertThat(clash.ok()).isFalse();
        assertThat(clash.problems()).anyMatch(p -> p.message().contains("HOL-H"));
    }

    @Test
    void septemberOnlyCalendarStillChecksSpringDates() {
        long home = school("Sept Home");
        long center = school("Sept Center");
        link(home, center, true);
        for (int d = 1; d <= 4; d++) {
            day(center, LocalDate.of(2026, 9, d), d % 2 == 1 ? "A" : "B");
        }
        long homeP = period(home, "SH1", LocalTime.of(8, 0), LocalTime.of(8, 50));
        long centerP = period(center, "SC1", LocalTime.of(8, 0), LocalTime.of(8, 50));
        long course = course("SEPT-1");
        long homeDaily = section(home, null, course, "SEPT-H", homeP, null, null);
        long centerA = section(home, center, course, "SEPT-C", centerP, "A", null);
        long student = student(home, "SEPT-S1");
        LocalDate spring = LocalDate.of(2027, 3, 1);
        assertThat(studentSchedules.enrollInSection(ds, registrarId,
                new EnrollStudentRequest(student, homeDaily, spring, null, null)).ok()).isTrue();
        // Spring dates have no row, so the day code is unknown and the Day A class is assumed to meet
        assertThat(studentSchedules.enrollInSection(ds, registrarId,
                new EnrollStudentRequest(student, centerA, spring, null, null)).ok()).isFalse();
    }

    @Test
    void travelBufferIsEnforcedOnDatesWithoutACalendarRow() {
        long home = school("Gap Home");
        long center = school("Gap Center");
        link(home, center, true);
        courseSections.setTravelBuffer(ds, home, center, 15);
        dayOff(center, LocalDate.of(2026, 11, 26));
        long homeP = period(home, "GH1", LocalTime.of(8, 0), LocalTime.of(8, 50));
        long centerP = period(center, "GC1", LocalTime.of(9, 0), LocalTime.of(9, 50));
        long course = course("GAP-1");
        long homeDaily = section(home, null, course, "GAP-H", homeP, null, null);
        long centerDaily = section(home, center, course, "GAP-C", centerP, null, null);
        long student = student(home, "GAP-S1");
        LocalDate spring = LocalDate.of(2027, 3, 1);
        assertThat(studentSchedules.enrollInSection(ds, registrarId,
                new EnrollStudentRequest(student, homeDaily, spring, null, null)).ok()).isTrue();
        ServiceResult<Long> refused = studentSchedules.enrollInSection(ds, registrarId,
                new EnrollStudentRequest(student, centerDaily, spring, null, null));
        assertThat(refused.ok()).isFalse();
        assertThat(refused.problems()).anyMatch(p -> p.message().contains("15") && p.message().contains("10"));
    }

    @Test
    void weekdayLetterCodesCompareAsWeekdaysWhileRotationLabelsStaySeparate() {
        // Same building, no calendar: MWF and M share Mondays
        long plain = school("Letters High");
        long p1 = period(plain, "LT1", LocalTime.of(8, 0), LocalTime.of(8, 50));
        long course = course("LET-1");
        long mwf = section(plain, null, course, "LET-MWF", p1, "MWF", null);
        long mon = section(plain, null, course, "LET-M", p1, "M", null);
        long s1 = student(plain, "LET-S1");
        LocalDate start = LocalDate.of(2026, 9, 1);
        assertThat(studentSchedules.enrollInSection(ds, registrarId,
                new EnrollStudentRequest(s1, mwf, start, null, null)).ok()).isTrue();
        assertThat(studentSchedules.enrollInSection(ds, registrarId,
                new EnrollStudentRequest(s1, mon, start, null, null)).ok()).isFalse();

        // Same building, holiday-only calendar: A and F are still separate labels
        long holiday = school("Holiday Rotation High");
        dayOff(holiday, LocalDate.of(2026, 12, 24));
        long h1 = period(holiday, "HR1", LocalTime.of(8, 0), LocalTime.of(8, 50));
        long dayA = section(holiday, null, course, "HR-A", h1, "A", null);
        long dayF = section(holiday, null, course, "HR-F", h1, "F", null);
        long s2 = student(holiday, "HR-S1");
        assertThat(studentSchedules.enrollInSection(ds, registrarId,
                new EnrollStudentRequest(s2, dayA, start, null, null)).ok()).isTrue();
        ServiceResult<Long> af = studentSchedules.enrollInSection(ds, registrarId,
                new EnrollStudentRequest(s2, dayF, start, null, null));
        assertThat(af.ok()).as("%s", af.problems()).isTrue();

        // Across buildings, A vs B is decided by real dates: home A and center B both fall on 2026-09-01
        long home = school("AB Home");
        long center = school("AB Center");
        link(home, center, true);
        day(home, LocalDate.of(2026, 9, 1), "A");
        day(home, LocalDate.of(2026, 9, 2), "B");
        day(center, LocalDate.of(2026, 9, 1), "B");
        day(center, LocalDate.of(2026, 9, 2), "A");
        long homeP = period(home, "AB1", LocalTime.of(8, 0), LocalTime.of(8, 50));
        long centerP = period(center, "AC1", LocalTime.of(8, 0), LocalTime.of(8, 50));
        long homeA = section(home, null, course, "AB-HA", homeP, "A", null);
        long centerB = section(home, center, course, "AB-CB", centerP, "B", null);
        long centerA = section(home, center, course, "AB-CA", centerP, "A", null);
        LocalDate end = LocalDate.of(2026, 9, 2);
        long s3 = student(home, "AB-S1");
        assertThat(studentSchedules.enrollInSection(ds, registrarId,
                new EnrollStudentRequest(s3, homeA, start, end, null)).ok()).isTrue();
        assertThat(studentSchedules.enrollInSection(ds, registrarId,
                new EnrollStudentRequest(s3, centerB, start, end, null)).ok()).isFalse();
        ServiceResult<Long> disjoint = studentSchedules.enrollInSection(ds, registrarId,
                new EnrollStudentRequest(s3, centerA, start, end, null));
        assertThat(disjoint.ok()).as("%s", disjoint.problems()).isTrue();
    }

    @Test
    void aDayScheduleWithoutTheSectionsPeriodFallsBackToTheSectionsOwnTimes() {
        long home = school("Fallback Home");
        long host = school("Fallback Host");
        link(home, host, true);
        long regular = bellSchedules.createSchedule(ds, new BellScheduleInput(
                home, schoolYearId, "Fallback Regular", "regular", true)).value();
        long testing = bellSchedules.createSchedule(ds, new BellScheduleInput(
                home, schoolYearId, "Fallback Testing", "testing", false)).value();
        long homeP1 = bellSchedules.createPeriod(ds, new BellPeriodInput(
                regular, 1, "FB1", "Period 1", LocalTime.of(8, 0), LocalTime.of(8, 50), 50, false, true, 1)).value();
        // The testing schedule has no FB1 at all
        bellSchedules.createPeriod(ds, new BellPeriodInput(
                testing, 1, "TEST", "Testing block", LocalTime.of(8, 0), LocalTime.of(11, 0), 180, false, true, 1));
        bellSchedules.upsertRotationDay(ds, new RotationDayInput(
                home, schoolYearId, LocalDate.of(2026, 9, 1), true, null, testing, "State testing"));
        day(host, LocalDate.of(2026, 9, 1), null);
        long hostP1 = period(host, "FX1", LocalTime.of(8, 0), LocalTime.of(8, 50));
        long course = course("FALL-1");
        long homeDaily = section(home, null, course, "FALL-H", homeP1, null, null);
        long hostDaily = section(home, host, course, "FALL-X", hostP1, null, null);
        long student = student(home, "FALL-S1");
        LocalDate day = LocalDate.of(2026, 9, 1);
        assertThat(studentSchedules.enrollInSection(ds, registrarId,
                new EnrollStudentRequest(student, homeDaily, day, day, null)).ok()).isTrue();
        assertThat(studentSchedules.enrollInSection(ds, registrarId,
                new EnrollStudentRequest(student, hostDaily, day, day, null)).ok()).isFalse();
    }

    @Test
    void hostStaffWithoutASchedulingOrSectionsPermissionCannotSeeHostedRosters() {
        long home = school("Nurse Home");
        long host = school("Nurse Host");
        link(home, host, true);
        long section = section(home, host, course("NURSE-1"), "NU-1", null, null, null);
        jdbc.sql("""
                INSERT INTO dbo.roles (role_key, name, built_in, reach, scope_rule, assignable_by)
                VALUES (N'test_nurse', N'Test nurse', 0, N'open_enrollments', N'either', N'school_admins')
                """).update();
        long nurse = insert("INSERT INTO dbo.users (email, display_name) VALUES (N'nurse@schedfix.test', N'Nico Nurse')");
        assignRole(nurse, "test_nurse", host);
        Section sec = courseSections.findSection(ds, section).orElseThrow();
        assertThat(schedulingScope.rosterVisibility(ds, nurse, sec)).isEmpty();
    }

    // ---- Capacity: warning with override, peak seats, future drops, last-seat race ------------------

    @Test
    void fullSectionNeedsAnExplicitOverrideWhichIsRecordedWithTheActor() {
        long school = school("Override High");
        long period = period(school, "OV1", LocalTime.of(8, 0), LocalTime.of(8, 50));
        long section = section(school, null, course("OVER-1"), "OV-01", period, null, 1);
        long first = student(school, "OV-S1");
        long second = student(school, "OV-S2");
        LocalDate start = LocalDate.of(2026, 9, 1);
        assertThat(studentSchedules.enrollInSection(ds, registrarId,
                new EnrollStudentRequest(first, section, start, null, null)).ok()).isTrue();

        ServiceResult<Long> blocked = studentSchedules.enrollInSection(ds, registrarId,
                new EnrollStudentRequest(second, section, start, null, null));
        assertThat(blocked.ok()).isFalse();
        assertThat(blocked.problems()).anyMatch(p -> p.field().equals(StudentScheduleService.CAPACITY_FIELD));

        ServiceResult<Long> overridden = studentSchedules.enrollInSection(ds, registrarId,
                new EnrollStudentRequest(second, section, start, null, null, true));
        assertThat(overridden.ok()).as("%s", overridden.problems()).isTrue();
        String recorded = jdbc.sql("""
                SELECT CONCAT(new_value, '@', CAST(actor_user_id AS NVARCHAR(20)))
                FROM dbo.record_changes
                WHERE table_name = N'student_schedules' AND record_id = ? AND column_name = N'capacity_override'
                """).param(overridden.value()).query(String.class).single();
        assertThat(recorded).contains("1 of 1").endsWith("@" + registrarId);
    }

    @Test
    void capacityCountsPeakConcurrentSeatsNotEveryOverlappingSeat() {
        long school = school("Peak High");
        long period = period(school, "PK1", LocalTime.of(8, 0), LocalTime.of(8, 50));
        long section = section(school, null, course("PEAK-1"), "PK-01", period, null, 2);
        // Seat 1 runs Sept 1-15, seat 2 starts Sept 20: never more than one at a time
        assertThat(studentSchedules.enrollInSection(ds, registrarId, new EnrollStudentRequest(
                student(school, "PK-S1"), section, LocalDate.of(2026, 9, 1), LocalDate.of(2026, 9, 15), null)).ok()).isTrue();
        assertThat(studentSchedules.enrollInSection(ds, registrarId, new EnrollStudentRequest(
                student(school, "PK-S2"), section, LocalDate.of(2026, 9, 20), null, null)).ok()).isTrue();
        ServiceResult<Long> third = studentSchedules.enrollInSection(ds, registrarId, new EnrollStudentRequest(
                student(school, "PK-S3"), section, LocalDate.of(2026, 9, 1), null, null));
        assertThat(third.ok()).as("%s", third.problems()).isTrue();
        // ...but now Sept 1-15 and Sept 20 onward each hold two seats
        ServiceResult<Long> fourth = studentSchedules.enrollInSection(ds, registrarId, new EnrollStudentRequest(
                student(school, "PK-S4"), section, LocalDate.of(2026, 9, 16), LocalDate.of(2026, 9, 25), null));
        assertThat(fourth.ok()).isFalse();
        assertThat(fourth.problems()).anyMatch(p -> p.field().equals(StudentScheduleService.CAPACITY_FIELD));
    }

    @Test
    void futureDatedDropKeepsTheStudentOnTheRosterAndHoldingTheSeatUntilTheDropDate() {
        long school = school("Future Drop High");
        long period = period(school, "FD1", LocalTime.of(8, 0), LocalTime.of(8, 50));
        long section = section(school, null, course("FDROP-1"), "FD-01", period, null, 1);
        long leaver = student(school, "FD-S1");
        long joiner = student(school, "FD-S2");
        LocalDate dropDate = LocalDate.now().plusDays(30);
        long scheduleId = studentSchedules.enrollInSection(ds, registrarId,
                new EnrollStudentRequest(leaver, section, LocalDate.now().minusDays(10), null, null)).value();

        assertThat(studentSchedules.dropFromSection(ds, registrarId, scheduleId, dropDate).ok()).isTrue();

        // Still on today's roster (default view) and on the roster the day before the drop date...
        assertThat(studentSchedules.sectionRoster(ds, section, null)).extracting(RosterEntry::studentId).containsExactly(leaver);
        assertThat(studentSchedules.sectionRoster(ds, section, dropDate.minusDays(1)))
                .extracting(RosterEntry::studentId).containsExactly(leaver);
        // ...but gone on the drop date
        assertThat(studentSchedules.sectionRoster(ds, section, dropDate)).isEmpty();
        // The student's own schedule on a given date follows the same leave-day rule
        assertThat(studentSchedules.studentSchedule(ds, leaver, dropDate.minusDays(1)))
                .extracting(StudentScheduleEntry::sectionId).containsExactly(section);
        assertThat(studentSchedules.studentSchedule(ds, leaver, dropDate)).isEmpty();
        // The seat count and the student's own tab agree, and the pending seat cannot be taken twice
        assertThat(courseSections.findSection(ds, section).orElseThrow().activeEnrollmentCount()).isEqualTo(1);
        assertThat(studentSchedules.studentSchedule(ds, leaver, null)).extracting(StudentScheduleEntry::sectionId).containsExactly(section);
        assertThat(studentSchedules.studentPastSchedule(ds, leaver)).isEmpty();
        assertThat(studentSchedules.enrollInSection(ds, registrarId,
                new EnrollStudentRequest(leaver, section, LocalDate.now(), null, null, true)).ok()).isFalse();

        // The seat stays taken until the drop date, then frees up
        ServiceResult<Long> tooEarly = studentSchedules.enrollInSection(ds, registrarId,
                new EnrollStudentRequest(joiner, section, LocalDate.now(), null, null));
        assertThat(tooEarly.problems()).anyMatch(p -> p.field().equals(StudentScheduleService.CAPACITY_FIELD));
        assertThat(studentSchedules.enrollInSection(ds, registrarId,
                new EnrollStudentRequest(joiner, section, dropDate, null, null)).ok()).isTrue();
    }

    @Test
    void twoConcurrentEnrollsForTheLastSeatGiveExactlyOneSuccess() throws Exception {
        long school = school("Race High");
        long period = period(school, "RC1", LocalTime.of(8, 0), LocalTime.of(8, 50));
        long section = section(school, null, course("RACE-1"), "RC-01", period, null, 1);
        int contenders = 4;
        List<Long> students = new ArrayList<>();
        for (int i = 0; i < contenders; i++) {
            students.add(student(school, "RC-S" + i));
        }
        CyclicBarrier barrier = new CyclicBarrier(contenders);
        ExecutorService pool = Executors.newFixedThreadPool(contenders);
        try {
            List<Future<ServiceResult<Long>>> results = new ArrayList<>();
            for (long studentId : students) {
                Callable<ServiceResult<Long>> enroll = () -> {
                    barrier.await(10, TimeUnit.SECONDS);
                    return studentSchedules.enrollInSection(ds, registrarId,
                            new EnrollStudentRequest(studentId, section, LocalDate.of(2026, 9, 1), null, null));
                };
                results.add(pool.submit(enroll));
            }
            int ok = 0;
            for (Future<ServiceResult<Long>> f : results) {
                ServiceResult<Long> r = f.get(60, TimeUnit.SECONDS);
                if (r.ok()) {
                    ok++;
                } else {
                    assertThat(r.problems()).anyMatch(p -> p.field().equals(StudentScheduleService.CAPACITY_FIELD)
                            || p.message().equals(SchedulingDb.BUSY));
                }
            }
            assertThat(ok).isEqualTo(1);
        } finally {
            pool.shutdownNow();
        }
        assertThat(jdbc.sql("SELECT COUNT(*) FROM dbo.student_schedules WHERE section_id = ?")
                .param(section).query(Long.class).single()).isEqualTo(1L);
        // The lock timeout set for the enroll does not leak onto the pooled connection
        assertThat(jdbc.sql("SELECT @@LOCK_TIMEOUT").query(Integer.class).single()).isEqualTo(-1);
    }

    @Test
    void lockTimeoutErrorsReadAsBusy() {
        java.sql.SQLException timeout = new java.sql.SQLException("Lock request time out period exceeded.", "S0001", 1222);
        assertThat(SchedulingDb.asProblem(new RuntimeException(timeout))).isNotNull()
                .satisfies(p -> assertThat(p.message()).isEqualTo(SchedulingDb.BUSY));
    }

    // ---- CSV hardening -------------------------------------------------------------------------------

    @Test
    void csvNeutralizesCellsStartingWithBareTabOrCarriageReturn() {
        assertThat(StudentScheduleService.neutralizeFormula("\tplain")).isEqualTo("'\tplain");
        assertThat(StudentScheduleService.neutralizeFormula("\rplain")).isEqualTo("'\rplain");
        assertThat(StudentScheduleService.neutralizeFormula("plain")).isEqualTo("plain");
        RosterEntry tabbed = new RosterEntry(1, 1, 1, "\t=1+1", "A", "B", "\rB, A", "10", 1, "Home", null,
                LocalDate.of(2026, 9, 1), null, "active");
        String csv = studentSchedules.exportRosterCsv(List.of(tabbed));
        assertThat(csv).contains("'\t=1+1").contains("\"'\rB, A\"");
    }

    // ---- Actor context on section writes -------------------------------------------------------------

    @Test
    void sectionCreateAndUpdateRunUnderTheActorContext() {
        // sections has no audit trigger of its own; this test-only trigger captures the session actor
        jdbc.sql("""
                CREATE OR ALTER TRIGGER dbo.trg_test_sections_actor ON dbo.sections AFTER INSERT, UPDATE AS
                BEGIN
                    SET NOCOUNT ON;
                    INSERT INTO dbo.record_changes (table_name, record_id, operation, column_name, new_value, actor_user_id)
                    SELECT N'sections_test', i.id, 'UPDATE', N'actor_probe', N'probe',
                           TRY_CAST(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)) AS BIGINT)
                    FROM inserted i;
                END
                """).update();
        try {
            long school = school("Actor High");
            long course = course("ACTOR-1");
            long sectionId = courseSections.createSection(ds, registrarId, new SectionInput(
                    schoolYearId, null, school, null, course, "AC-1", null, null, null, 20, true)).value();
            assertThat(courseSections.updateSection(ds, registrarId, sectionId, new SectionInput(
                    schoolYearId, null, school, null, course, "AC-1", null, null, "Room 9", 20, true), true).ok()).isTrue();
            List<Long> actors = jdbc.sql("""
                    SELECT actor_user_id FROM dbo.record_changes
                    WHERE table_name = N'sections_test' AND record_id = ? ORDER BY id
                    """).param(sectionId).query(Long.class).list();
            assertThat(actors).containsExactly(registrarId, registrarId);
        } finally {
            jdbc.sql("DROP TRIGGER dbo.trg_test_sections_actor").update();
        }
    }

    // ---- I1 / I7: roster visibility and student search, set-based ----------------------------------

    @Test
    void counselorSeesTheSectionButOnlyStudentsTheScopeServiceResolves() {
        long school = school("Caseload High");
        long section = section(school, null, course("CASE-1"), "CS-01", null, null, null);
        long s1 = student(school, "CS-S1");
        studentSchedules.enrollInSection(ds, registrarId, new EnrollStudentRequest(s1, section, LocalDate.of(2026, 9, 1), null, null));
        long counselor = insert("INSERT INTO dbo.users (email, display_name) VALUES (N'counselor@schedfix.test', N'Casey Counselor')");
        long registrar = insert("INSERT INTO dbo.users (email, display_name) VALUES (N'case.reg@schedfix.test', N'Case Registrar')");
        assignRole(counselor, "counselor", school);
        assignRole(registrar, "registrar", school);
        Section sec = courseSections.findSection(ds, section).orElseThrow();

        RosterVisibility counselorView = schedulingScope.rosterVisibility(ds, counselor, sec).orElseThrow();
        assertThat(studentSchedules.sectionRoster(ds, section, null, counselorView).rows()).isEmpty();

        RosterVisibility registrarView = schedulingScope.rosterVisibility(ds, registrar, sec).orElseThrow();
        ScopedRoster registrarRoster = studentSchedules.sectionRoster(ds, section, null, registrarView);
        assertThat(registrarRoster.rows()).extracting(RosterEntry::studentId).containsExactly(s1);
        assertThat(registrarRoster.fullViewStudentIds()).containsExactly(s1);

        // Search is scoped and capped in SQL
        for (int i = 0; i < 25; i++) {
            student(school, "SRCH-" + i);
        }
        assertThat(schedulingScope.searchSchedulableStudents(ds, registrar, "SRCH", 20)).hasSize(20);
        assertThat(schedulingScope.searchSchedulableStudents(ds, counselor, "SRCH", 20)).isEmpty();
        assertThat(schedulingScope.searchSchedulableStudents(ds, registrar, "", 20)).isEmpty();
    }

    // ---- helpers -------------------------------------------------------------------------------------

    private static long school(String name) {
        return insert("INSERT INTO dbo.schools (district_id, name) VALUES (" + districtId + ", N'" + name + " " + (++schoolSeq) + "')");
    }

    private static void link(long sending, long host, boolean active) {
        jdbc.sql("""
                INSERT INTO dbo.school_program_links (sending_school_id, host_school_id, program_name, active)
                VALUES (?, ?, N'Shared program', ?)
                """).params(sending, host, active).update();
    }

    private static long period(long schoolId, String code, LocalTime starts, LocalTime ends) {
        long schedule = bellSchedules.listSchedules(ds, schoolId, schoolYearId).stream()
                .findFirst()
                .map(BellSchedule::id)
                .orElseGet(() -> bellSchedules.createSchedule(ds, new BellScheduleInput(
                        schoolId, schoolYearId, "Regular " + code, "regular", true)).value());
        return bellSchedules.createPeriod(ds, new BellPeriodInput(
                schedule, 1, code, "Period " + code, starts, ends, 50, false, true, 1)).value();
    }

    private static long course(String code) {
        return courseSections.createCourse(ds, new CourseInput(
                districtId, null, code, "Course " + code, null, null, new BigDecimal("1.00"), "standard", null, false)).value();
    }

    private static long term(long schoolId, String code) {
        return insert("INSERT INTO dbo.terms (school_year_id, school_id, code, name, term_kind, starts_on, ends_on, is_current) "
                + "VALUES (" + schoolYearId + ", " + schoolId + ", N'" + code + "', N'Term " + code
                + "', N'semester', '2026-08-25', '2027-01-15', 0)");
    }

    private static long section(long schoolId, Long hostId, long courseId, String number, Long periodId, String day, Integer max) {
        ServiceResult<Long> result = courseSections.createSection(ds, new SectionInput(
                schoolYearId, null, schoolId, hostId, courseId, number, periodId, day, null, max, true));
        assertThat(result.ok()).as("creating section %s: %s", number, result.problems()).isTrue();
        return result.value();
    }

    private static void dayOff(long schoolId, LocalDate date) {
        assertThat(bellSchedules.upsertRotationDay(ds, new RotationDayInput(
                schoolId, schoolYearId, date, false, null, null, "Closed")).ok()).isTrue();
    }

    private static void day(long schoolId, LocalDate date, String code) {
        assertThat(bellSchedules.upsertRotationDay(ds, new RotationDayInput(
                schoolId, schoolYearId, date, true, code, null, null)).ok()).isTrue();
    }

    private static long student(long schoolId, String sisId) {
        long studentId = SchedulingDb.insertId(jdbc, """
                INSERT INTO dbo.students (school_id, sis_id, first_name, last_name, grade_level, status)
                VALUES (?, ?, N'Test', ?, N'10', N'active')
                """, schoolId, sisId, "Student " + sisId);
        SchedulingDb.insertId(jdbc, """
                INSERT INTO dbo.enrollments (student_id, school_id, school_year_id, grade_level, start_date, status, is_primary, enrollment_role, fte)
                VALUES (?, ?, ?, N'10', '2026-08-25', N'active', 1, N'home', 1.00)
                """, studentId, schoolId, schoolYearId);
        return studentId;
    }

    private static void assignRole(long userId, String roleKey, Long schoolId) {
        jdbc.sql("""
                INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id)
                SELECT ?, id, ? FROM dbo.roles WHERE role_key = ?
                """).params(userId, SchedulingDb.bigint(schoolId), roleKey).update();
    }

    private static long insert(String sql) {
        return jdbc.sql(sql + "; SELECT CAST(SCOPE_IDENTITY() AS BIGINT)").query(Long.class).single();
    }
}
