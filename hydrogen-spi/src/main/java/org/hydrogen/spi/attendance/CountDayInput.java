package org.hydrogen.spi.attendance;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.List;
import java.util.Objects;

/**
 * Everything a Count Day audit needs, as plain pre-loaded data (no SQL, no entities). The caller scopes every
 * collection to ONE school year; the auditor does the PAM logic only.
 *
 * @param countDay           the Count Day being audited
 * @param asOf               "today" for the purpose of deciding whether a return window is still open
 * @param schools            the schools in scope
 * @param bellSchedules      bell schedules of the period-attendance schools
 * @param periods            every period of every bell schedule
 * @param calendarDays       district-wide ({@code schoolId == null}) and per-school calendar overrides
 * @param enrollments        enrollments (any date range; the auditor keeps those active on Count Day)
 * @param sections           sections of the period-attendance schools
 * @param sectionEnrollments student-to-section links
 * @param attendanceCodes    the attendance code table
 * @param attendanceRecords  period / section / daily-stamped attendance records
 * @param dailyAttendances   rolled-up daily attendance rows
 * @param studentIds         optional caseload filter; {@code null} means everyone, an empty list means no one
 */
public record CountDayInput(
        LocalDate countDay,
        LocalDate asOf,
        List<School> schools,
        List<BellSchedule> bellSchedules,
        List<Period> periods,
        List<CalendarDay> calendarDays,
        List<Enrollment> enrollments,
        List<Section> sections,
        List<SectionEnrollment> sectionEnrollments,
        List<AttendanceCode> attendanceCodes,
        List<AttendanceRecord> attendanceRecords,
        List<DailyAttendance> dailyAttendances,
        List<Long> studentIds) {

    public CountDayInput {
        Objects.requireNonNull(countDay, "countDay");
        asOf = asOf == null ? countDay : asOf;
        schools = copy(schools);
        bellSchedules = copy(bellSchedules);
        periods = copy(periods);
        calendarDays = copy(calendarDays);
        enrollments = copy(enrollments);
        sections = copy(sections);
        sectionEnrollments = copy(sectionEnrollments);
        attendanceCodes = copy(attendanceCodes);
        attendanceRecords = copy(attendanceRecords);
        dailyAttendances = copy(dailyAttendances);
        studentIds = studentIds == null ? null : List.copyOf(studentIds);
    }

    private static <T> List<T> copy(List<T> list) {
        return list == null ? List.of() : List.copyOf(list);
    }

    /** {@code attendanceMode} is {@code daily} (K-5 style) or {@code period} (6-12 style). */
    public record School(long id, String attendanceMode) {
        public boolean daily() {
            return "daily".equals(attendanceMode);
        }
    }

    public record BellSchedule(long id, long schoolId, boolean defaultSchedule) {}

    public record Period(long id, long bellScheduleId, String code, LocalTime startsAt, boolean attendancePeriod) {}

    /**
     * @param schoolId   {@code null} for a district-wide day
     * @param dayType    {@code instructional}, {@code half_day}, {@code count_day} count as instruction;
     *                   {@code holiday}, {@code snow_day}, {@code pd_day} (and anything else) do not
     * @param rotation   {@code A} / {@code B} for A/B schedules, else {@code null}
     * @param bellScheduleId the bell schedule in force that day, if it overrides the school default
     */
    public record CalendarDay(Long schoolId, LocalDate date, String dayType, String rotation, Long bellScheduleId) {}

    public record Enrollment(long id, long studentId, long schoolId, BigDecimal fte, LocalDate entryDate,
                             LocalDate exitDate, String firstName, String lastName) {}

    /** {@code endedOn} is the calendar date the section ended, or {@code null}. */
    public record Section(long id, long schoolId, LocalDate endedOn, List<Term> terms, List<Meeting> meetings) {
        public Section {
            terms = terms == null ? List.of() : List.copyOf(terms);
            meetings = meetings == null ? List.of() : List.copyOf(meetings);
        }
    }

    public record Term(LocalDate startsOn, LocalDate endsOn) {}

    /** {@code dayPattern}: {@code MTWRF MWF TR M T W R F} (weekdays) or {@code A} / {@code B} (rotation days). */
    public record Meeting(long periodId, String dayPattern) {}

    /** {@code endedOn} is the calendar date the link ended, or {@code null}. */
    public record SectionEnrollment(long studentId, long sectionId, String state, LocalDate startsOn,
                                    LocalDate endsOn, LocalDate endedOn) {}

    public record AttendanceCode(String code, String category, boolean countsAsPresent) {}

    /** {@code sectionId} and/or {@code periodId} are {@code null} for clerk / daily stamps. */
    public record AttendanceRecord(long studentId, long schoolId, LocalDate date, Long sectionId, Long periodId,
                                   String code) {}

    /** {@code status}: {@code present}, {@code half_day}, {@code absent}, {@code unmarked}, ... */
    public record DailyAttendance(long studentId, long schoolId, LocalDate date, String status, boolean excused) {}
}
