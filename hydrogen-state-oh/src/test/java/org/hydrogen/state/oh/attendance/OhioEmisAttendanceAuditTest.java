package org.hydrogen.state.oh.attendance;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.List;
import org.hydrogen.spi.attendance.CountDayInput;
import org.hydrogen.spi.attendance.CountDayInput.AttendanceCode;
import org.hydrogen.spi.attendance.CountDayInput.AttendanceRecord;
import org.hydrogen.spi.attendance.CountDayInput.BellSchedule;
import org.hydrogen.spi.attendance.CountDayInput.CalendarDay;
import org.hydrogen.spi.attendance.CountDayInput.DailyAttendance;
import org.hydrogen.spi.attendance.CountDayInput.Enrollment;
import org.hydrogen.spi.attendance.CountDayInput.Meeting;
import org.hydrogen.spi.attendance.CountDayInput.Period;
import org.hydrogen.spi.attendance.CountDayInput.School;
import org.hydrogen.spi.attendance.CountDayInput.Section;
import org.hydrogen.spi.attendance.CountDayInput.SectionEnrollment;
import org.hydrogen.spi.attendance.CountDayReport;
import org.hydrogen.spi.attendance.CountDayReport.Row;
import org.hydrogen.spi.attendance.CountDayReport.Status;
import org.hydrogen.state.oh.attendance.OhioEmisAttendanceAudit.Hb410Status;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class OhioEmisAttendanceAuditTest {

    private static final LocalDate COUNT_DAY = LocalDate.of(2026, 10, 7); // a Wednesday
    private final OhioEmisAttendanceAudit audit = new OhioEmisAttendanceAudit();

    private static BigDecimal bd(String s) {
        return new BigDecimal(s);
    }

    // ---- FTE from hours ------------------------------------------------------------------------------------

    @ParameterizedTest
    @CsvSource({
        "0,8,0.00",
        "8,0,0.00",
        "4,8,0.50",
        "8,8,1.00",
        "9,8,1.00",
        "7.999,8,1.00",
        "1,3,0.33",
        "2,3,0.67",
        "0.005,1,0.01",
        "0.004999999,1,0.00",
        "-3,8,0.00",
        "3,-8,0.00",
        "0.00001,8,0.00",
        "100000,0.0001,1.00"
    })
    void fteFromHoursIsExactBoundedAndScaleTwo(String attended, String required, String expected) {
        BigDecimal fte = OhioEmisAttendanceAudit.calculateFteFromHours(bd(attended), bd(required));
        assertThat(fte).isEqualTo(bd(expected));
        assertThat(fte.scale()).isEqualTo(2);
        assertThat(fte).isBetween(bd("0.00"), bd("1.00"));
    }

    @Test
    void fteFromHoursTreatsNullAsZeroAndRejectsAbsurdHours() {
        assertThat(OhioEmisAttendanceAudit.calculateFteFromHours(null, bd("8"))).isEqualTo(bd("0.00"));
        assertThat(OhioEmisAttendanceAudit.calculateFteFromHours(bd("8"), null)).isEqualTo(bd("0.00"));
        // negligible magnitudes are zero, never an allocation bomb
        assertThat(OhioEmisAttendanceAudit.calculateFteFromHours(bd("1E-50000000"), bd("8"))).isEqualTo(bd("0.00"));
        assertThat(OhioEmisAttendanceAudit.calculateFteFromHours(bd("8"), bd("1E-50000000"))).isEqualTo(bd("0.00"));
        assertThatThrownBy(() -> OhioEmisAttendanceAudit.calculateFteFromHours(bd("1E+50000000"), bd("8")))
                .isInstanceOf(IllegalArgumentException.class);
        // precision 2 / scale -2147483647: the magnitude does not fit an int and must not wrap to "tiny"
        assertThatThrownBy(() -> OhioEmisAttendanceAudit.calculateFteFromHours(bd("10E+2147483647"), bd("8")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> OhioEmisAttendanceAudit.calculateFteFromHours(
                new BigDecimal(BigInteger.TEN, Integer.MIN_VALUE + 1), bd("8")))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void fteClampBoundsEveryEnrolledFte() {
        assertThat(OhioEmisAttendanceAudit.clampFte(null)).isEqualTo(bd("0.00"));
        assertThat(OhioEmisAttendanceAudit.clampFte(bd("-0.50"))).isEqualTo(bd("0.00"));
        assertThat(OhioEmisAttendanceAudit.clampFte(bd("0"))).isEqualTo(bd("0.00"));
        assertThat(OhioEmisAttendanceAudit.clampFte(bd("0.495"))).isEqualTo(bd("0.50"));
        assertThat(OhioEmisAttendanceAudit.clampFte(bd("0.994"))).isEqualTo(bd("0.99"));
        assertThat(OhioEmisAttendanceAudit.clampFte(bd("0.995"))).isEqualTo(bd("1.00"));
        assertThat(OhioEmisAttendanceAudit.clampFte(bd("1.004"))).isEqualTo(bd("1.00"));
        assertThat(OhioEmisAttendanceAudit.clampFte(bd("2.50"))).isEqualTo(bd("1.00"));
        assertThat(OhioEmisAttendanceAudit.clampFte(bd("1E+50000000"))).isEqualTo(bd("1.00"));
        assertThat(OhioEmisAttendanceAudit.clampFte(bd("10E+2147483647"))).isEqualTo(bd("1.00"));
        assertThat(OhioEmisAttendanceAudit.clampFte(bd("1E-50000000"))).isEqualTo(bd("0.00"));
        assertThat(OhioEmisAttendanceAudit.clampFte(bd("0.333333333333333333"))).isEqualTo(bd("0.33"));
        assertThat(OhioEmisAttendanceAudit.clampFte(bd("0.12345")).scale()).isEqualTo(2);
    }

    // ---- HB 410 thresholds ---------------------------------------------------------------------------------

    @ParameterizedTest
    @CsvSource({
        "29.99,false", "30.00,true", "30,true", "29.9999999999999,false", "29.995,false", "31,true"
    })
    void habitualTruancyConsecutiveThresholdIs30UnexcusedHours(String hours, boolean truant) {
        Hb410Status s = OhioEmisAttendanceAudit.evaluateHb410(bd(hours), bd("0"), bd("0"), bd("0"), bd("0"));
        assertThat(s.habituallyTruant()).isEqualTo(truant);
        assertThat(s.excessiveAbsences()).isFalse();
        assertThat(s.triggeredRules().contains("hb410_habitual_truancy_30h_consecutive")).isEqualTo(truant);
    }

    @ParameterizedTest
    @CsvSource({"41.99,false", "42.00,true", "42,true", "41.9999999999,false"})
    void habitualTruancyMonthlyThresholdIs42UnexcusedHours(String hours, boolean truant) {
        Hb410Status s = OhioEmisAttendanceAudit.evaluateHb410(bd("0"), bd(hours), bd("0"), bd("0"), bd("0"));
        assertThat(s.habituallyTruant()).isEqualTo(truant);
        assertThat(s.triggeredRules().contains("hb410_habitual_truancy_42h_month")).isEqualTo(truant);
    }

    @ParameterizedTest
    @CsvSource({"71.99,false", "72.00,true", "72,true", "71.9999999999999999,false"})
    void habitualTruancyYearlyThresholdIs72UnexcusedHours(String hours, boolean truant) {
        Hb410Status s = OhioEmisAttendanceAudit.evaluateHb410(bd("0"), bd("0"), bd(hours), bd("0"), bd("0"));
        assertThat(s.habituallyTruant()).isEqualTo(truant);
        assertThat(s.triggeredRules().contains("hb410_habitual_truancy_72h_year")).isEqualTo(truant);
    }

    @ParameterizedTest
    @CsvSource({"37.99,false", "38.00,true", "38,true"})
    void excessiveAbsenceMonthlyThresholdIs38TotalHours(String hours, boolean excessive) {
        Hb410Status s = OhioEmisAttendanceAudit.evaluateHb410(bd("0"), bd("0"), bd("0"), bd(hours), bd("0"));
        assertThat(s.excessiveAbsences()).isEqualTo(excessive);
        assertThat(s.habituallyTruant()).isFalse();
        assertThat(s.triggeredRules().contains("hb410_excessive_absences_38h_month")).isEqualTo(excessive);
    }

    @ParameterizedTest
    @CsvSource({"64.99,false", "65.00,true", "65,true"})
    void excessiveAbsenceYearlyThresholdIs65TotalHours(String hours, boolean excessive) {
        Hb410Status s = OhioEmisAttendanceAudit.evaluateHb410(bd("0"), bd("0"), bd("0"), bd("0"), bd(hours));
        assertThat(s.excessiveAbsences()).isEqualTo(excessive);
        assertThat(s.triggeredRules().contains("hb410_excessive_absences_65h_year")).isEqualTo(excessive);
    }

    @Test
    void hb410NullAndNegativeHoursAreZeroAndEveryRuleCanFireTogether() {
        Hb410Status none = OhioEmisAttendanceAudit.evaluateHb410(null, bd("-5"), null, bd("-1"), null);
        assertThat(none.habituallyTruant()).isFalse();
        assertThat(none.excessiveAbsences()).isFalse();
        assertThat(none.triggeredRules()).isEmpty();

        Hb410Status all = OhioEmisAttendanceAudit.evaluateHb410(bd("30"), bd("42"), bd("72"), bd("38"), bd("65"));
        assertThat(all.habituallyTruant()).isTrue();
        assertThat(all.excessiveAbsences()).isTrue();
        assertThat(all.triggeredRules()).containsExactly(
                "hb410_habitual_truancy_30h_consecutive", "hb410_habitual_truancy_42h_month",
                "hb410_habitual_truancy_72h_year", "hb410_excessive_absences_38h_month",
                "hb410_excessive_absences_65h_year");
        assertThatThrownBy(() -> all.triggeredRules().add("x")).isInstanceOf(UnsupportedOperationException.class);
    }

    @Test
    void hb410RejectsAbsurdHoursInsteadOfAllocatingForThem() {
        assertThatThrownBy(() -> OhioEmisAttendanceAudit.evaluateHb410(
                bd("1E+50000000"), bd("0"), bd("0"), bd("0"), bd("0"))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> OhioEmisAttendanceAudit.evaluateHb410(
                bd("0"), bd("0"), bd("10E+2147483647"), bd("0"), bd("0"))).isInstanceOf(IllegalArgumentException.class);
        assertThat(OhioEmisAttendanceAudit.evaluateHb410(bd("1E-50000000"), bd("0"), bd("0"), bd("0"), bd("0"))
                .habituallyTruant()).isFalse();
    }

    // ---- Count Day audit through the SPI -------------------------------------------------------------------

    private static final List<AttendanceCode> CODES = List.of(
            new AttendanceCode("P", "present", true),
            new AttendanceCode("A", "unexcused_absent", false),
            new AttendanceCode("E", "excused_absent", false));

    private static Enrollment enrollment(long id, String last, String fte) {
        return new Enrollment(id, id, 1, fte == null ? null : bd(fte), LocalDate.of(2026, 8, 25), null, "Pat", last);
    }

    private static DailyAttendance daily(long student, LocalDate date, String status, boolean excused) {
        return new DailyAttendance(student, 1, date, status, excused);
    }

    private CountDayInput dailySchoolInput(LocalDate asOf) {
        LocalDate before = LocalDate.of(2026, 10, 5);
        LocalDate after = LocalDate.of(2026, 10, 9);
        return new CountDayInput(COUNT_DAY, asOf, List.of(new School(1, "daily")), List.of(), List.of(), List.of(),
                List.of(
                        enrollment(1, "Adams", "1.00"),
                        enrollment(2, "Brown", "1.00"),
                        enrollment(3, "Clark", "1.00"),
                        enrollment(4, "Davis", "1.00"),
                        enrollment(5, "Evans", "0.50"),
                        enrollment(6, "Foster", "2.50"),
                        enrollment(7, "Green", "1.00"),
                        enrollment(8, "Hill", "1.00")),
                List.of(), List.of(), CODES, List.of(),
                List.of(
                        daily(1, COUNT_DAY, "present", false),
                        daily(2, COUNT_DAY, "absent", false),
                        daily(3, COUNT_DAY, "half_day", false),
                        daily(4, COUNT_DAY, "unmarked", false),
                        daily(5, COUNT_DAY, "present", false),
                        daily(6, COUNT_DAY, "present", false),
                        daily(7, before, "present", false),
                        daily(7, COUNT_DAY, "absent", false),
                        daily(7, after, "present", false),
                        daily(8, before, "present", false),
                        daily(8, COUNT_DAY, "absent", false)),
                null);
    }

    @Test
    void dailySchoolCountsFtePerStudentWithExactDecimals() {
        CountDayReport report = audit.audit(dailySchoolInput(COUNT_DAY));

        assertThat(report.countDay()).isEqualTo(COUNT_DAY);
        assertThat(report.rows()).extracting(Row::studentId).containsExactly(1L, 2L, 3L, 4L, 5L, 6L, 7L, 8L);
        assertThat(report.rows()).extracting(Row::status).containsExactly(
                Status.COUNTED_FULL, Status.NEEDS_PRIOR_ATTENDANCE, Status.PARTIAL_FTE, Status.UNMARKED,
                Status.COUNTED_FULL, Status.COUNTED_FULL, Status.COUNTED_FULL, Status.IN_WINDOW);
        assertThat(report.rows()).extracting(Row::enrolledFte).containsExactly(
                bd("1.00"), bd("1.00"), bd("1.00"), bd("1.00"), bd("0.50"), bd("1.00"), bd("1.00"), bd("1.00"));
        assertThat(report.rows()).extracting(Row::countableFte).containsExactly(
                bd("1.00"), bd("0.00"), bd("0.50"), bd("0.00"), bd("0.50"), bd("1.00"), bd("1.00"), bd("0.00"));
        report.rows().forEach(r -> {
            assertThat(r.enrolledFte()).isBetween(bd("0.00"), bd("1.00"));
            assertThat(r.countableFte()).isBetween(bd("0.00"), r.enrolledFte());
            assertThat(r.countableFte().scale()).isEqualTo(2);
            assertThat(r.tenDayDeadline()).isEqualTo(LocalDate.of(2026, 10, 21));
            assertThat(r.thirtyDayDeadline()).isEqualTo(LocalDate.of(2026, 11, 6));
        });

        CountDayReport.Summary s = report.summary();
        assertThat(s.totalStudents()).isEqualTo(8);
        assertThat(s.countedFull()).isEqualTo(4);
        assertThat(s.inWindow()).isEqualTo(1);
        assertThat(s.needsPriorAttendance()).isEqualTo(1);
        assertThat(s.unmarked()).isEqualTo(1);
        assertThat(s.partialFte()).isEqualTo(1);
        assertThat(s.notCounted()).isZero();
        assertThat(s.enrolledFte()).isEqualTo(bd("7.50"));
        assertThat(s.countableFte()).isEqualTo(bd("4.00"));
    }

    @Test
    void anAbsenceWithPriorAttendanceThatNeverReturnsIsNotCountedOnceTheWindowCloses() {
        CountDayReport report = audit.audit(dailySchoolInput(LocalDate.of(2026, 12, 1)));

        Row hill = report.rows().stream().filter(r -> r.studentId() == 8).findFirst().orElseThrow();
        assertThat(hill.status()).isEqualTo(Status.NOT_COUNTED);
        assertThat(hill.countableFte()).isEqualTo(bd("0.00"));
        assertThat(hill.missedClasses()).singleElement().satisfies(m -> {
            assertThat(m.status()).isEqualTo(CountDayReport.MissedStatus.MISSED);
            assertThat(m.priorAttended()).isTrue();
        });
        Row green = report.rows().stream().filter(r -> r.studentId() == 7).findFirst().orElseThrow();
        assertThat(green.status()).isEqualTo(Status.COUNTED_FULL);
        assertThat(green.missedClasses()).singleElement().satisfies(m -> {
            assertThat(m.status()).isEqualTo(CountDayReport.MissedStatus.RETURNED);
            assertThat(m.returnedOn()).isEqualTo(LocalDate.of(2026, 10, 9));
        });
    }

    @Test
    void anExcusedAbsenceNeedsNoPriorAttendanceAndGetsThe30DayWindow() {
        CountDayInput in = new CountDayInput(COUNT_DAY, COUNT_DAY.plusDays(15), List.of(new School(1, "daily")),
                List.of(), List.of(), List.of(), List.of(enrollment(1, "Adams", "1.00")), List.of(), List.of(), CODES,
                List.of(), List.of(daily(1, COUNT_DAY, "absent", true)), null);

        Row row = audit.audit(in).rows().getFirst();

        // 15 days after Count Day is past the 10-instructional-day window but inside the 30-day excused window
        assertThat(row.status()).isEqualTo(Status.IN_WINDOW);
        assertThat(row.missedClasses()).singleElement().satisfies(m -> {
            assertThat(m.excused()).isTrue();
            assertThat(m.deadline()).isEqualTo(LocalDate.of(2026, 11, 6));
        });
    }

    @Test
    void anEmptyCaseloadAndNoSchoolsYieldEmptyReports() {
        CountDayReport none = audit.audit(new CountDayInput(COUNT_DAY, null, List.of(new School(1, "daily")),
                List.of(), List.of(), List.of(), List.of(enrollment(1, "Adams", "1.00")), List.of(), List.of(), CODES,
                List.of(), List.of(daily(1, COUNT_DAY, "present", false)), List.of()));
        assertThat(none.rows()).isEmpty();
        assertThat(none.summary().totalStudents()).isZero();
        assertThat(none.summary().enrolledFte()).isEqualTo(bd("0.00"));

        CountDayReport noSchools = audit.audit(new CountDayInput(COUNT_DAY, null, List.of(), List.of(), List.of(),
                List.of(), List.of(enrollment(1, "Adams", "1.00")), List.of(), List.of(), CODES, List.of(), List.of(), null));
        assertThat(noSchools.rows()).isEmpty();
    }

    @Test
    void anUnknownAttendanceModeIsRejected() {
        assertThatThrownBy(() -> audit.audit(new CountDayInput(COUNT_DAY, null, List.of(new School(1, "hourly")),
                List.of(), List.of(), List.of(), List.of(), List.of(), List.of(), CODES, List.of(), List.of(), null)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("hourly");
    }

    private CountDayInput periodSchoolInput(List<CalendarDay> calendar) {
        Enrollment e = new Enrollment(10, 50, 2, bd("1.00"), LocalDate.of(2026, 8, 25), null, "Pat", "Ng");
        return new CountDayInput(COUNT_DAY, COUNT_DAY, List.of(new School(2, "period")),
                List.of(new BellSchedule(10, 2, true)),
                List.of(new Period(100, 10, "P1", LocalTime.of(8, 0), true), new Period(101, 10, "P2", LocalTime.of(9, 0), true)),
                calendar, List.of(e),
                List.of(new Section(1000, 2, null, List.of(), List.of(new Meeting(100, "MTWRF"))),
                        new Section(1001, 2, null, List.of(), List.of(new Meeting(101, "MTWRF")))),
                List.of(new SectionEnrollment(50, 1000, "enrolled", null, null, null),
                        new SectionEnrollment(50, 1001, "enrolled", null, null, null)),
                CODES,
                List.of(new AttendanceRecord(50, 2, COUNT_DAY, 1000L, 100L, "P"),
                        new AttendanceRecord(50, 2, COUNT_DAY, 1001L, 101L, "A"),
                        new AttendanceRecord(50, 2, LocalDate.of(2026, 10, 5), 1001L, 101L, "P")),
                List.of(), null);
    }

    @Test
    void aPeriodSchoolCountsTheFractionOfClassesAttended() {
        Row row = audit.audit(periodSchoolInput(List.of())).rows().getFirst();

        assertThat(row.totalClasses()).isEqualTo(2);
        assertThat(row.countedClasses()).isEqualTo(1);
        assertThat(row.enrolledFte()).isEqualTo(bd("1.00"));
        assertThat(row.countableFte()).isEqualTo(bd("0.50"));
        assertThat(row.status()).isEqualTo(Status.IN_WINDOW);
        assertThat(row.missedClasses()).singleElement().satisfies(m -> {
            assertThat(m.periodCode()).isEqualTo("P2");
            assertThat(m.sectionId()).isEqualTo(1001L);
            assertThat(m.priorAttended()).isTrue();
            assertThat(m.status()).isEqualTo(CountDayReport.MissedStatus.IN_WINDOW);
        });
    }

    @Test
    void aNonInstructionalCountDayCountsNothingAtAPeriodSchool() {
        Row row = audit.audit(periodSchoolInput(List.of(new CalendarDay(null, COUNT_DAY, "holiday", null, null))))
                .rows().getFirst();

        assertThat(row.totalClasses()).isZero();
        assertThat(row.status()).isEqualTo(Status.NOT_COUNTED);
        assertThat(row.countableFte()).isEqualTo(bd("0.00"));
    }

    @Test
    void enrolledFteOfNullOrNegativeIsZeroNeverNegative() {
        CountDayInput in = new CountDayInput(COUNT_DAY, COUNT_DAY, List.of(new School(1, "daily")), List.of(),
                List.of(), List.of(),
                List.of(enrollment(1, "Adams", null), enrollment(2, "Brown", "-3.00"), enrollment(3, "Clark", "1E+50000000"),
                        enrollment(4, "Davis", "1E-50000000")),
                List.of(), List.of(), CODES, List.of(),
                List.of(daily(1, COUNT_DAY, "present", false), daily(2, COUNT_DAY, "present", false),
                        daily(3, COUNT_DAY, "present", false), daily(4, COUNT_DAY, "present", false)),
                null);

        CountDayReport report = audit.audit(in);

        assertThat(report.rows()).extracting(Row::enrolledFte)
                .containsExactly(bd("0.00"), bd("0.00"), bd("1.00"), bd("0.00"));
        assertThat(report.rows()).extracting(Row::countableFte)
                .containsExactly(bd("0.00"), bd("0.00"), bd("1.00"), bd("0.00"));
    }
}
