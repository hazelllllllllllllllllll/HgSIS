package org.hydrogen.domain.attendance;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.sql.SQLException;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.hydrogen.core.tenant.TenantContext;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.domain.roles.StudentScopeService;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

/**
 * The daily rollup's rules on SQL Server 2022: the ratio is over recorded periods only (review finding C1), the
 * thresholds are spec 3a's 0.75 / 0.50 and configurable per district (I9), a past date uses that date's home school,
 * and the nightly sweep writes nothing for a day off or a student with nothing recorded (I2).
 */
class AttendanceRollupRulesTest {

    private static AttendanceTestDb db;
    private static DailyAttendanceRollupService rollup;
    private static TakeClassAttendanceService takeClass;
    private static RecordClerkMarkService clerkMark;
    private static long p3;
    private static long p4;

    @BeforeAll
    static void startDb() throws SQLException {
        db = AttendanceTestDb.create();
        rollup = new DailyAttendanceRollupService();
        AttendanceCodeRepository codes = new AttendanceCodeRepository();
        takeClass = new TakeClassAttendanceService(codes, rollup);
        clerkMark = new RecordClerkMarkService(new AttendanceAccessService(new StudentScopeService()), codes, rollup);
        p3 = db.createHomePeriod(4, "P3", LocalTime.of(10, 0), LocalTime.of(10, 50), 50, 25);
        p4 = db.createHomePeriod(5, "P4", LocalTime.of(11, 0), LocalTime.of(11, 50), 50, 26);
    }

    @AfterAll
    static void stopDb() {
        if (db != null) {
            db.close();
        }
    }

    private static TakeClassAttendanceService.MarkInput mark(String code) {
        return TakeClassAttendanceService.MarkInput.ofCode(code);
    }

    @Test
    void at805WithOnlyFirstHourTakenAsPresentTheDayIsPresentNotAbsent() {
        LocalDate day = LocalDate.of(2026, 10, 12);
        long c1 = db.createCourse(db.homeSchoolId, "R805-1", "Algebra");
        long c2 = db.createCourse(db.homeSchoolId, "R805-2", "Biology");
        long c3 = db.createCourse(db.homeSchoolId, "R805-3", "Welding");
        long s1 = db.createSection(db.homeSchoolId, null, c1, "01", db.period1Home, null);
        long s2 = db.createSection(db.homeSchoolId, null, c2, "01", db.period2Home, null);
        long s3 = db.createSection(db.homeSchoolId, db.hostSchoolId, c3, "01", db.periodBlockHost, null);
        long student = db.createStudentWithEnrollment(db.homeSchoolId, "R805-001", "Ari", "Early", "10");
        for (long s : List.of(s1, s2, s3)) {
            db.enrollInSection(student, s, LocalDate.of(2026, 8, 25));
        }

        assertThat(takeClass.submitSectionAttendance(db.ds, db.teacherUser, s1, day, Map.of(student, mark("P"))).ok())
                .isTrue();

        var daily = rollup.findDailyAttendance(db.ds, student, day).orElseThrow();
        assertThat(daily.dailyStatus()).isEqualTo("present");
        assertThat(daily.attendanceRatio()).isEqualByComparingTo("1.0000");
        assertThat(daily.minutesPresent()).isEqualTo(50);
        assertThat(daily.minutesScheduled()).isEqualTo(250); // every scheduled minute, taken or not
    }

    @Test
    void aFullyTakenDayClassifiesExactlyAsL24RollupDoes() {
        long[] sections = new long[4];
        long[] periods = {db.period1Home, db.period2Home, p3, p4};
        for (int i = 0; i < 4; i++) {
            long course = db.createCourse(db.homeSchoolId, "RFULL-" + i, "Course " + i);
            sections[i] = db.createSection(db.homeSchoolId, null, course, "01", periods[i], null);
        }
        // l24 rollup.rb classify_period_day: pct = present * 100 / recorded; >= 75 present, >= 50 half day, else
        // absent (excused when every absent period is excused). Four equal 50-minute periods, so minutes and periods
        // give the same ratio.
        record Case(String sisId, List<String> codes, String l24Status, String expected, String ratio) {}
        List<Case> cases = List.of(
                new Case("RF-1", List.of("P", "P", "P", "P"), "present", "present", "1.0000"),
                new Case("RF-2", List.of("P", "P", "P", "A"), "present", "present", "0.7500"),
                new Case("RF-3", List.of("P", "T", "A", "A"), "half_day", "half_day_present", "0.5000"),
                new Case("RF-4", List.of("P", "A", "A", "A"), "absent", "absent_unexcused", "0.2500"),
                new Case("RF-5", List.of("E", "E", "A", "A"), "absent", "absent_unexcused", "0.0000"),
                new Case("RF-6", List.of("E", "E", "E", "E"), "absent (excused)", "absent_excused", "0.0000"));
        LocalDate day = LocalDate.of(2026, 10, 13);
        for (Case c : cases) {
            long student = db.createStudentWithEnrollment(db.homeSchoolId, c.sisId(), "Full", c.sisId(), "11");
            for (int i = 0; i < 4; i++) {
                db.enrollInSection(student, sections[i], LocalDate.of(2026, 8, 25));
            }
            for (int i = 0; i < 4; i++) {
                String code = c.codes().get(i);
                if (code.equals("E")) {
                    assertThat(clerkMark.recordMark(db.ds, db.homeClerkUser, RecordClerkMarkService.ClerkMarkRequest
                            .forSection(student, sections[i], day, "E", true, null)).ok()).isTrue();
                } else {
                    assertThat(takeClass.submitSectionAttendance(
                            db.ds, db.teacherUser, sections[i], day, Map.of(student, mark(code))).ok()).isTrue();
                }
            }
            var daily = rollup.findDailyAttendance(db.ds, student, day).orElseThrow();
            assertThat(daily.dailyStatus()).as("%s %s (l24: %s)", c.sisId(), c.codes(), c.l24Status())
                    .isEqualTo(c.expected());
            assertThat(daily.attendanceRatio()).as(c.sisId()).isEqualByComparingTo(c.ratio());
            assertThat(daily.minutesScheduled()).isEqualTo(200);
        }
    }

    @Test
    void aSectionNobodySubmittedNeverDragsTheRatioDownOrCountsAsAbsent() {
        LocalDate day = LocalDate.of(2026, 10, 14);
        long c1 = db.createCourse(db.homeSchoolId, "RNS-1", "Taken");
        long c2 = db.createCourse(db.homeSchoolId, "RNS-2", "Never taken");
        long taken = db.createSection(db.homeSchoolId, null, c1, "01", db.period1Home, null);
        long neverTaken = db.createSection(db.homeSchoolId, null, c2, "01", db.period2Home, null);
        long both = db.createStudentWithEnrollment(db.homeSchoolId, "RNS-001", "Bo", "Both", "10");
        long onlyUntaken = db.createStudentWithEnrollment(db.homeSchoolId, "RNS-002", "Una", "Untaken", "10");
        db.enrollInSection(both, taken, LocalDate.of(2026, 8, 25));
        db.enrollInSection(both, neverTaken, LocalDate.of(2026, 8, 25));
        db.enrollInSection(onlyUntaken, neverTaken, LocalDate.of(2026, 8, 25));

        assertThat(takeClass.submitSectionAttendance(db.ds, db.teacherUser, taken, day, Map.of(both, mark("P"))).ok())
                .isTrue();
        // The nightly reconciliation runs with the second section still never submitted.
        rollup.recomputeDistrictForDate(db.ds, null, day);

        var bothDaily = rollup.findDailyAttendance(db.ds, both, day).orElseThrow();
        assertThat(bothDaily.dailyStatus()).isEqualTo("present");
        assertThat(bothDaily.attendanceRatio()).isEqualByComparingTo("1.0000");
        assertThat(bothDaily.minutesScheduled()).isEqualTo(100);
        // Nothing recorded at all: no row, never an unexcused absence.
        assertThat(rollup.findDailyAttendance(db.ds, onlyUntaken, day)).isEmpty();
    }

    @Test
    void thresholdsComeFromPropertiesWithAPerDistrictOverride() throws Exception {
        LocalDate day = LocalDate.of(2026, 10, 15);
        long[] sections = new long[4];
        long[] periods = {db.period1Home, db.period2Home, p3, p4};
        for (int i = 0; i < 4; i++) {
            long course = db.createCourse(db.homeSchoolId, "RTH-" + i, "Course " + i);
            sections[i] = db.createSection(db.homeSchoolId, null, course, "01", periods[i], null);
        }
        long student = db.createStudentWithEnrollment(db.homeSchoolId, "RTH-001", "Tia", "Threshold", "12");
        for (long s : sections) {
            db.enrollInSection(student, s, LocalDate.of(2026, 8, 25));
        }
        List<String> codes = List.of("P", "P", "P", "A"); // 0.75
        for (int i = 0; i < 4; i++) {
            takeClass.submitSectionAttendance(db.ds, db.teacherUser, sections[i], day, Map.of(student, mark(codes.get(i))));
        }
        assertThat(rollup.findDailyAttendance(db.ds, student, day).orElseThrow().dailyStatus()).isEqualTo("present");

        MockEnvironment env = new MockEnvironment()
                .withProperty(AttendanceSettings.PRESENT_PROPERTY, "0.80")
                .withProperty(AttendanceSettings.HALF_DAY_PROPERTY, "0.40")
                .withProperty("hydrogen.attendance.districts.att.present-threshold", "0.90")
                .withProperty("hydrogen.attendance.districts.att.half-day-threshold", "0.80");
        AttendanceSettings settings = AttendanceSettings.from(env, null);
        assertThat(settings.defaultThresholds().present()).isEqualByComparingTo("0.80");
        assertThat(settings.thresholdsFor("other-district").halfDay()).isEqualByComparingTo("0.40");
        DailyAttendanceRollupService configured = new DailyAttendanceRollupService(settings);

        // Outside any district the property defaults apply: 0.75 < 0.80 -> half day.
        configured.recomputeForStudents(db.ds, null, day, List.of(student));
        assertThat(rollup.findDailyAttendance(db.ds, student, day).orElseThrow().dailyStatus())
                .isEqualTo("half_day_present");

        // District "att" overrides: 0.75 < 0.80 half-day -> absent.
        TenantDescriptor att = new TenantDescriptor("att", "Attendance District", Set.of("att.test"), "jdbc:unused",
                null, null, null, null, null, TenantDescriptor.STATUS_ACTIVE);
        TenantContext.runAs(att, () -> configured.recomputeForStudents(db.ds, null, day, List.of(student)));
        assertThat(rollup.findDailyAttendance(db.ds, student, day).orElseThrow().dailyStatus())
                .isEqualTo("absent_unexcused");
    }

    @Test
    void halfDayNeedsHalfTheRecordedTimeNotAQuarter() {
        LocalDate day = LocalDate.of(2026, 10, 16);
        long[] sections = new long[4];
        long[] periods = {db.period1Home, db.period2Home, p3, p4};
        for (int i = 0; i < 4; i++) {
            long course = db.createCourse(db.homeSchoolId, "RQ-" + i, "Course " + i);
            sections[i] = db.createSection(db.homeSchoolId, null, course, "01", periods[i], null);
        }
        long student = db.createStudentWithEnrollment(db.homeSchoolId, "RQ-001", "Quinn", "Quarter", "12");
        for (long s : sections) {
            db.enrollInSection(student, s, LocalDate.of(2026, 8, 25));
        }
        List<String> codes = List.of("P", "A", "A", "A"); // 0.25: a half day before, an absence now
        for (int i = 0; i < 4; i++) {
            takeClass.submitSectionAttendance(db.ds, db.teacherUser, sections[i], day, Map.of(student, mark(codes.get(i))));
        }
        var daily = rollup.findDailyAttendance(db.ds, student, day).orElseThrow();
        assertThat(daily.attendanceRatio()).isEqualByComparingTo(new BigDecimal("0.2500"));
        assertThat(daily.dailyStatus()).isEqualTo("absent_unexcused");
        assertThat(AttendanceSettings.defaults().defaultThresholds().halfDay()).isEqualByComparingTo("0.50");
    }

    @Test
    void recomputingAPastDateUsesTheHomeSchoolOfThatDate() {
        LocalDate before = LocalDate.of(2026, 10, 20);
        long course = db.createCourse(db.homeSchoolId, "RHS-1", "History");
        long section = db.createSection(db.homeSchoolId, null, course, "01", db.period1Home, null);
        long student = db.createStudentWithEnrollment(db.homeSchoolId, "RHS-001", "Hal", "Moved", "10");
        db.enrollInSection(student, section, LocalDate.of(2026, 8, 25));
        takeClass.submitSectionAttendance(db.ds, db.teacherUser, section, before, Map.of(student, mark("P")));

        db.transferStudent(student, db.otherSchoolId, LocalDate.of(2026, 10, 31));
        rollup.recomputeForStudents(db.ds, null, before, List.of(student));

        assertThat(rollup.findDailyAttendance(db.ds, student, before).orElseThrow().homeSchoolId())
                .isEqualTo(db.homeSchoolId);
    }

    @Test
    void theNightlySweepSkipsDaysOffAndNeverWritesNotInSession() {
        long course = db.createCourse(db.homeSchoolId, "RSW-1", "Sweep");
        long section = db.createSection(db.homeSchoolId, null, course, "01", db.period1Home, null);
        long student = db.createStudentWithEnrollment(db.homeSchoolId, "RSW-001", "Sam", "Sweep", "10");
        db.enrollInSection(student, section, LocalDate.of(2026, 8, 25));
        LocalDate saturday = LocalDate.of(2026, 10, 24);
        LocalDate monday = LocalDate.of(2026, 10, 26);

        assertThat(rollup.isInstructionalDay(db.ds, saturday)).isFalse();
        assertThat(rollup.recomputeDistrictForDate(db.ds, null, saturday)).isZero();
        assertThat(rollup.recomputeDistrictForDate(db.ds, null, monday)).isZero();
        Long rows = db.jdbc().sql("""
                        SELECT COUNT(*) FROM dbo.daily_attendances
                        WHERE (attendance_date IN (?, ?) AND student_id = ?) OR daily_status = N'not_in_session'
                        """)
                .params(AttendanceDb.date(saturday), AttendanceDb.date(monday), student)
                .query(Long.class)
                .single();
        assertThat(rows).isZero();
        assertThat(AttendanceSettings.defaults().rollupBatchSize()).isLessThanOrEqualTo(500);
    }
}
