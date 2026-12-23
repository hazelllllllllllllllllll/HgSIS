package org.hydrogen.state.oh.attendance;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.ServiceLoader;
import org.hydrogen.spi.StateCompliancePack;
import org.hydrogen.spi.attendance.CountDayInput;
import org.hydrogen.spi.attendance.CountDayInput.CalendarDay;
import org.hydrogen.spi.attendance.CountDayInput.Enrollment;
import org.hydrogen.spi.attendance.CountDayInput.School;
import org.hydrogen.spi.attendance.CountDayReport;
import org.hydrogen.spi.attendance.CountDayReport.Row;
import org.hydrogen.spi.attendance.CountDayReport.Status;
import org.hydrogen.state.oh.attendance.OhioEmisAdmAuditor.AdmAuditResult;
import org.hydrogen.state.oh.emis.OhioEmisReportingPack;
import org.junit.jupiter.api.Test;

/**
 * Pure-JVM unit tests for {@link OhioEmisAdmAuditor} covering active-date overlap, calendar-day proration (scale 4
 * HALF_UP), per-student split-enrollment FTE capping, percent-of-time bounds, deterministic ordering, and zero-PII
 * validation issues.
 */
class OhioEmisAdmAuditorTest {

    private static final LocalDate FUNDING_DATE = LocalDate.of(2026, 10, 7);
    private final OhioEmisAdmAuditor auditor = new OhioEmisAdmAuditor();

    @Test
    void bothOhioPacksWireRealAdmAuditorAndReportingPack() {
        CountDayInput empty = input(FUNDING_DATE, List.of(), List.of(), List.of(), null);
        int ohioPacks = 0;
        for (StateCompliancePack pack : ServiceLoader.load(StateCompliancePack.class)) {
            if (!"OH".equals(pack.stateCode())) {
                continue;
            }
            ohioPacks++;
            assertThat(pack.countDayAuditor()).isInstanceOf(OhioEmisAdmAuditor.class);
            assertThat(pack.reportingPack()).isPresent();
            assertThat(pack.reportingPack().orElseThrow()).isInstanceOf(OhioEmisReportingPack.class);

            CountDayReport report = pack.countDayAuditor().audit(empty);
            assertThat(report.countDay()).isEqualTo(FUNDING_DATE);
            assertThat(report.rows()).isEmpty();
            assertThat(report.summary().countableFte()).isEqualByComparingTo("0.0000");
        }
        assertThat(ohioPacks).isEqualTo(2);
    }

    @Test
    void nullInputIsRejectedWithNullPointerException() {
        assertThatThrownBy(() -> auditor.audit(null))
                .isInstanceOf(NullPointerException.class);
    }

    @Test
    void filtersActiveDateOverlapOnFundingDateAndOrdersRowsDeterministically() {
        List<School> schools = List.of(new School(1L, "daily"), new School(2L, "period"));
        List<Enrollment> enrollments = List.of(
                // Active on funding date (Zara)
                new Enrollment(30L, 3L, 1L, new BigDecimal("1.00"),
                        LocalDate.of(2026, 8, 20), null, "Zara", "Zephyr"),
                // Exited day before funding date -> excluded
                new Enrollment(31L, 4L, 1L, new BigDecimal("1.00"),
                        LocalDate.of(2026, 8, 20), LocalDate.of(2026, 10, 6), "Early", "Exit"),
                // Entered day after funding date -> excluded
                new Enrollment(32L, 5L, 1L, new BigDecimal("1.00"),
                        LocalDate.of(2026, 10, 8), null, "Late", "Entry"),
                // Active exact boundary (entry == fundingDate == exit)
                new Enrollment(10L, 1L, 2L, new BigDecimal("0.75"),
                        FUNDING_DATE, FUNDING_DATE, "alex", "adams"),
                // Same name, higher enrollment id -> deterministic tiebreak
                new Enrollment(11L, 2L, 1L, new BigDecimal("0.50"),
                        LocalDate.of(2026, 9, 1), LocalDate.of(2027, 5, 30), "Alex", "Adams"));

        CountDayReport report = auditor.audit(input(FUNDING_DATE, schools, List.of(), enrollments, null));

        assertThat(report.rows()).hasSize(3);
        assertThat(report.rows()).extracting(Row::enrollmentId).containsExactly(10L, 11L, 30L);
        assertThat(report.rows()).extracting(Row::status)
                .containsExactly(Status.COUNTED_FULL, Status.COUNTED_FULL, Status.COUNTED_FULL);
        assertThat(report.summary().totalStudents()).isEqualTo(3);
        assertThat(report.summary().countedFull()).isEqualTo(3);
        assertThat(report.summary().enrolledFte()).isEqualByComparingTo("2.2500");
        assertThat(report.summary().countableFte()).isEqualByComparingTo("2.2500");
        assertThat(report.rows()).allSatisfy(row -> {
            assertThat(row.tenDayDeadline()).isNull();
            assertThat(row.thirtyDayDeadline()).isNull();
        });
    }

    @Test
    void proratesByCalendarInstructionalDaysWithScaleFourHalfUp() {
        // 3 instructional days in district calendar plus 1 holiday (excluded from denominator)
        List<CalendarDay> calendar = List.of(
                new CalendarDay(null, LocalDate.of(2026, 10, 5), "instructional", null, null),
                new CalendarDay(null, LocalDate.of(2026, 10, 6), "instructional", null, null),
                new CalendarDay(null, LocalDate.of(2026, 10, 7), "count_day", null, null),
                new CalendarDay(null, LocalDate.of(2026, 10, 8), "holiday", null, null),
                // School 2 overrides Oct 8 to instructional -> 4 instructional days at school 2
                new CalendarDay(2L, LocalDate.of(2026, 10, 8), "instructional", null, null));

        List<School> schools = List.of(new School(1L, "daily"), new School(2L, "daily"));
        List<Enrollment> enrollments = List.of(
                // Enrolled 1 of 3 instructional days -> 1/3 = 0.3333
                new Enrollment(1L, 101L, 1L, new BigDecimal("1.00"),
                        LocalDate.of(2026, 10, 7), LocalDate.of(2026, 10, 7), "A", "Alpha"),
                // Enrolled 2 of 3 instructional days -> 2/3 = 0.6667
                new Enrollment(2L, 102L, 1L, new BigDecimal("1.00"),
                        LocalDate.of(2026, 10, 6), LocalDate.of(2026, 10, 7), "B", "Beta"),
                // School 2: enrolled 2 of 4 instructional days at 0.80 FTE -> 0.80 * 0.5000 = 0.4000
                new Enrollment(3L, 103L, 2L, new BigDecimal("0.80"),
                        LocalDate.of(2026, 10, 7), LocalDate.of(2026, 10, 8), "C", "Gamma"));

        AdmAuditResult result = auditor.auditAdm(input(FUNDING_DATE, schools, calendar, enrollments, null));

        assertThat(result.issues()).isEmpty();
        assertThat(result.report().rows()).hasSize(3);

        Row r1 = result.report().rows().get(0);
        assertThat(r1.countableFte()).isEqualTo(new BigDecimal("0.3333"));
        assertThat(r1.status()).isEqualTo(Status.PARTIAL_FTE);
        assertThat(r1.countedClasses()).isEqualTo(1);
        assertThat(r1.totalClasses()).isEqualTo(3);

        Row r2 = result.report().rows().get(1);
        assertThat(r2.countableFte()).isEqualTo(new BigDecimal("0.6667"));
        assertThat(r2.status()).isEqualTo(Status.PARTIAL_FTE);

        Row r3 = result.report().rows().get(2);
        assertThat(r3.countableFte()).isEqualTo(new BigDecimal("0.4000"));
        assertThat(r3.status()).isEqualTo(Status.PARTIAL_FTE);
        assertThat(r3.countedClasses()).isEqualTo(2);
        assertThat(r3.totalClasses()).isEqualTo(4);
    }

    @Test
    void capsSplitEnrollmentsAtOnePointZeroPerStudent() {
        List<School> schools = List.of(new School(1L, "daily"), new School(2L, "period"));
        List<Enrollment> enrollments = List.of(
                // Student 200: 0.60 + 0.40 = 1.0000 -> no cap warning
                new Enrollment(1L, 200L, 1L, new BigDecimal("0.60"),
                        LocalDate.of(2026, 8, 25), null, "Maya", "Alpha"),
                new Enrollment(2L, 200L, 2L, new BigDecimal("0.40"),
                        LocalDate.of(2026, 8, 25), null, "Maya", "Alpha"),
                // Student 201: 0.70 + 0.50 = 1.2000 -> capped to 0.7000 + 0.3000 = 1.0000
                new Enrollment(3L, 201L, 1L, new BigDecimal("0.70"),
                        LocalDate.of(2026, 8, 25), null, "Noah", "Beta"),
                new Enrollment(4L, 201L, 2L, new BigDecimal("0.50"),
                        LocalDate.of(2026, 8, 25), null, "Noah", "Beta"),
                // Student 202: 1.00 + 0.50 = 1.5000 -> capped to 1.0000 + 0.0000
                new Enrollment(5L, 202L, 1L, new BigDecimal("1.00"),
                        LocalDate.of(2026, 8, 25), null, "Owen", "Gamma"),
                new Enrollment(6L, 202L, 2L, new BigDecimal("0.50"),
                        LocalDate.of(2026, 8, 25), null, "Owen", "Gamma"));

        AdmAuditResult result = auditor.auditAdm(input(FUNDING_DATE, schools, List.of(), enrollments, null));

        List<Row> rows = result.report().rows();
        assertThat(rows).hasSize(6);

        // Student 200: exact 1.0000
        assertThat(rows.get(0).countableFte()).isEqualTo(new BigDecimal("0.6000"));
        assertThat(rows.get(1).countableFte()).isEqualTo(new BigDecimal("0.4000"));
        assertThat(rows.get(0).status()).isEqualTo(Status.COUNTED_FULL);
        assertThat(rows.get(1).status()).isEqualTo(Status.COUNTED_FULL);

        // Student 201: 0.7000 + 0.3000 = 1.0000
        assertThat(rows.get(2).countableFte()).isEqualTo(new BigDecimal("0.7000"));
        assertThat(rows.get(3).countableFte()).isEqualTo(new BigDecimal("0.3000"));
        assertThat(rows.get(2).status()).isEqualTo(Status.COUNTED_FULL);
        assertThat(rows.get(3).status()).isEqualTo(Status.PARTIAL_FTE);

        // Student 202: 1.0000 + 0.0000 = 1.0000
        assertThat(rows.get(4).countableFte()).isEqualTo(new BigDecimal("1.0000"));
        assertThat(rows.get(5).countableFte()).isEqualTo(new BigDecimal("0.0000"));
        assertThat(rows.get(4).status()).isEqualTo(Status.COUNTED_FULL);
        assertThat(rows.get(5).status()).isEqualTo(Status.NOT_COUNTED);

        assertThat(result.report().summary().countableFte()).isEqualTo(new BigDecimal("3.0000"));
        assertThat(result.issues())
                .extracting(OhioEmisAdmAuditor.AdmValidationIssue::code)
                .containsExactly(
                        OhioEmisAdmAuditor.ISSUE_FTE_SPLIT_EXCEEDS_ONE,
                        OhioEmisAdmAuditor.ISSUE_FTE_SPLIT_EXCEEDS_ONE);
    }

    @Test
    void flagsInvalidDatesAndOutOfRangeFtesWithZeroPiiInDiagnostics() {
        String secretLast = "SecretLastName99";
        String secretFirst = "SecretFirstName99";
        List<Enrollment> enrollments = List.of(
                // Inverted dates
                new Enrollment(1L, 301L, 1L, new BigDecimal("1.00"),
                        LocalDate.of(2026, 10, 20), LocalDate.of(2026, 10, 1), secretFirst, secretLast),
                // Zero FTE
                new Enrollment(2L, 302L, 1L, BigDecimal.ZERO,
                        LocalDate.of(2026, 8, 25), null, secretFirst, secretLast),
                // Negative FTE
                new Enrollment(3L, 303L, 1L, new BigDecimal("-0.25"),
                        LocalDate.of(2026, 8, 25), null, secretFirst, secretLast),
                // Over 1.00 FTE
                new Enrollment(4L, 304L, 1L, new BigDecimal("1.0001"),
                        LocalDate.of(2026, 8, 25), null, secretFirst, secretLast),
                // Null FTE
                new Enrollment(5L, 305L, 1L, null,
                        LocalDate.of(2026, 8, 25), null, secretFirst, secretLast),
                // Hostile huge exponent BigDecimal
                new Enrollment(6L, 306L, 1L, new BigDecimal("1E+50000000"),
                        LocalDate.of(2026, 8, 25), null, secretFirst, secretLast));

        AdmAuditResult result = auditor.auditAdm(input(FUNDING_DATE, List.of(new School(1L, "daily")),
                List.of(), enrollments, null));

        assertThat(result.hasErrors()).isTrue();
        assertThat(result.report().rows()).hasSize(6);
        assertThat(result.report().rows()).allSatisfy(r -> {
            assertThat(r.status()).isEqualTo(Status.NOT_COUNTED);
            assertThat(r.countableFte()).isEqualTo(OhioEmisAdmAuditor.ZERO_FTE);
        });
        assertThat(result.issues()).hasSize(6);
        assertThat(result.issues().get(0).code()).isEqualTo(OhioEmisAdmAuditor.ISSUE_INVALID_DATE_RANGE);
        for (int i = 1; i < 6; i++) {
            assertThat(result.issues().get(i).code()).isEqualTo(OhioEmisAdmAuditor.ISSUE_FTE_OUT_OF_RANGE);
        }
        assertThat(result.issues()).allSatisfy(issue -> {
            assertThat(issue.message()).doesNotContain(secretLast).doesNotContain(secretFirst);
        });
    }

    @Test
    void respectsCaseloadFilterAndDirectCalendarDayProrationHelper() {
        List<Enrollment> enrollments = List.of(
                new Enrollment(1L, 10L, 1L, new BigDecimal("1.00"), LocalDate.of(2026, 8, 25), null, "A", "A"),
                new Enrollment(2L, 20L, 1L, new BigDecimal("1.00"), LocalDate.of(2026, 8, 25), null, "B", "B"));

        CountDayReport filtered = auditor.audit(input(FUNDING_DATE, List.of(new School(1L, "daily")),
                List.of(), enrollments, List.of(20L)));
        assertThat(filtered.rows()).singleElement().extracting(Row::studentId).isEqualTo(20L);

        CountDayReport emptyCaseload = auditor.audit(input(FUNDING_DATE, List.of(new School(1L, "daily")),
                List.of(), enrollments, List.of()));
        assertThat(emptyCaseload.rows()).isEmpty();

        // Direct inclusive calendar-day proration helper: 30-day September, enrolled Sept 16..30 (15 of 30 days)
        BigDecimal half = OhioEmisAdmAuditor.prorateCalendarDays(
                LocalDate.of(2026, 9, 1), LocalDate.of(2026, 9, 30),
                LocalDate.of(2026, 9, 16), LocalDate.of(2026, 9, 30));
        assertThat(half).isEqualTo(new BigDecimal("0.5000"));

        // 1 of 3 days -> 0.3333
        BigDecimal oneThird = OhioEmisAdmAuditor.prorateCalendarDays(
                LocalDate.of(2026, 10, 1), LocalDate.of(2026, 10, 3),
                LocalDate.of(2026, 10, 2), LocalDate.of(2026, 10, 2));
        assertThat(oneThird).isEqualTo(new BigDecimal("0.3333"));

        // Non-overlapping -> 0.0000
        BigDecimal none = OhioEmisAdmAuditor.prorateCalendarDays(
                LocalDate.of(2026, 10, 1), LocalDate.of(2026, 10, 31),
                LocalDate.of(2026, 11, 1), LocalDate.of(2026, 11, 30));
        assertThat(none).isEqualTo(new BigDecimal("0.0000"));

        assertThatThrownBy(() -> OhioEmisAdmAuditor.prorateCalendarDays(
                LocalDate.of(2026, 10, 10), LocalDate.of(2026, 10, 1), null, null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> OhioEmisAdmAuditor.prorateRatio(5, 0))
                .isInstanceOf(IllegalArgumentException.class);
    }

    private static CountDayInput input(
            LocalDate fundingDate,
            List<School> schools,
            List<CalendarDay> calendarDays,
            List<Enrollment> enrollments,
            List<Long> studentIds) {
        return new CountDayInput(
                fundingDate,
                fundingDate,
                schools,
                List.of(),
                List.of(),
                calendarDays,
                new ArrayList<>(enrollments),
                List.of(),
                List.of(),
                List.of(),
                List.of(),
                List.of(),
                studentIds);
    }
}
