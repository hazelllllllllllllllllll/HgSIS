package org.hydrogen.state.mi.attendance;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.hydrogen.spi.CountDayAuditor;
import org.hydrogen.spi.attendance.CountDayInput;
import org.hydrogen.spi.attendance.CountDayReport;
import org.hydrogen.spi.attendance.CountDayReport.MissedClass;
import org.hydrogen.spi.attendance.CountDayReport.MissedStatus;
import org.hydrogen.spi.attendance.CountDayReport.Row;
import org.hydrogen.spi.attendance.CountDayReport.Status;
import org.hydrogen.spi.attendance.CountDayReport.Summary;

/**
 * Michigan 2026-27 Pupil Accounting Manual (sections 1-5, MCL 388.1606(8)) Count Day eligibility across K-5 daily
 * schools and 6-12 period schools: the per-class 10-instructional-day unexcused rule with a prior-attendance check, the
 * 30-calendar-day excused return window, and prorated FTE. Port of {@code Attendance::CountDayAudit} (l24-sis).
 *
 * <p>Pure and stateless: a new evaluation context is created per call, so one instance is safe to share.
 */
public final class MichiganCountDayAudit implements CountDayAuditor {

    private static final Set<String> INSTRUCTIONAL_DAY_TYPES = Set.of("instructional", "half_day", "count_day");
    private static final BigDecimal ZERO_FTE = new BigDecimal("0.00");
    private static final Map<String, Set<Integer>> WEEKDAYS_BY_PATTERN = Map.of(
            "MTWRF", Set.of(1, 2, 3, 4, 5), "MWF", Set.of(1, 3, 5), "TR", Set.of(2, 4),
            "M", Set.of(1), "T", Set.of(2), "W", Set.of(3), "R", Set.of(4), "F", Set.of(5));

    @Override
    public CountDayReport audit(CountDayInput input) {
        return new Evaluation(input).run();
    }

    // ---------------------------------------------------------------------------------------------------------

    private record Key(long studentId, long schoolId) {}

    private record SectionKey(long studentId, long schoolId, long sectionId) {}

    private record PeriodKey(long studentId, long schoolId, String periodCode) {}

    private record Mark(Long sectionId, Long periodId, String periodCode, String code, String category,
                        boolean countsAsPresent) {}

    private record DailyMark(String status, boolean excused) {}

    private record ScheduleContext(CountDayInput.BellSchedule active, Set<Long> allowedPeriodIds,
                                   Map<String, CountDayInput.Period> periodsByCode) {}

    private record ScheduledClass(long sectionId, Long periodId, String periodCode, double sortTime) {}

    private record Outcome(boolean counted, MissedClass missed) {}

    private record ClassResult(int total, int counted, List<MissedClass> missed) {}

    private static final class Evaluation {
        private final CountDayInput in;
        private final LocalDate countDay;
        private final LocalDate asOf;
        private final Map<Long, CountDayInput.School> schoolsById = new LinkedHashMap<>();
        private final Map<Long, CountDayInput.Period> periodsById = new HashMap<>();
        private final Map<String, CountDayInput.AttendanceCode> codes = new HashMap<>();

        private final Map<LocalDate, CountDayInput.CalendarDay> districtDays = new HashMap<>();
        private final Map<Long, Map<LocalDate, CountDayInput.CalendarDay>> schoolDays = new HashMap<>();
        private LocalDate thirtyDayDeadline;
        private LocalDate fortyFiveDayDeadline;
        private final Map<Long, LocalDate> tenDayDeadlines = new HashMap<>();
        private final Map<Long, Boolean> instructionalOnCountDay = new HashMap<>();
        private final Map<Long, ScheduleContext> scheduleContexts = new HashMap<>();
        private final Map<Long, List<ScheduledClass>> resolvedSectionClasses = new HashMap<>();

        private final Map<Key, List<Long>> sectionEnrollmentsByKey = new HashMap<>();
        private final Map<Long, CountDayInput.Section> sectionsById = new HashMap<>();

        private final Map<Key, List<Mark>> countDayMarks = new HashMap<>();
        private final Set<Key> priorAny = new HashSet<>();
        private final Set<SectionKey> priorSection = new HashSet<>();
        private final Set<PeriodKey> priorPeriod = new HashSet<>();
        private final Map<Key, LocalDate> returnAny = new HashMap<>();
        private final Map<SectionKey, LocalDate> returnSection = new HashMap<>();
        private final Map<PeriodKey, LocalDate> returnPeriod = new HashMap<>();

        private final Map<Key, DailyMark> dailyCountDay = new HashMap<>();
        private final Set<Key> dailyPrior = new HashSet<>();
        private final Map<Key, LocalDate> dailyReturn = new HashMap<>();

        Evaluation(CountDayInput in) {
            this.in = in;
            this.countDay = in.countDay();
            this.asOf = in.asOf();
            for (CountDayInput.School s : in.schools()) {
                if (!"daily".equals(s.attendanceMode()) && !"period".equals(s.attendanceMode())) {
                    throw new IllegalArgumentException("school " + s.id() + " has unknown attendanceMode '"
                            + s.attendanceMode() + "' (expected daily or period)");
                }
                schoolsById.putIfAbsent(s.id(), s);
            }
            in.periods().forEach(p -> periodsById.put(p.id(), p));
            in.attendanceCodes().forEach(c -> codes.put(c.code(), c));
        }

        CountDayReport run() {
            if (schoolsById.isEmpty() || (in.studentIds() != null && in.studentIds().isEmpty())) {
                return empty();
            }
            List<CountDayInput.Enrollment> enrollments = loadEnrollments();
            if (enrollments.isEmpty()) {
                return empty();
            }
            preload(enrollments);

            List<Row> rows = new ArrayList<>();
            for (CountDayInput.Enrollment enrollment : enrollments) {
                rows.add(buildRow(enrollment, schoolsById.get(enrollment.schoolId())));
            }
            return new CountDayReport(countDay, summarize(rows), rows);
        }

        private CountDayReport empty() {
            return new CountDayReport(countDay, summarize(List.of()), List.of());
        }

        // ---- loading ---------------------------------------------------------------------------------------

        private List<CountDayInput.Enrollment> loadEnrollments() {
            Set<Long> caseload = in.studentIds() == null ? null : new HashSet<>(in.studentIds());
            return in.enrollments().stream()
                    .filter(e -> schoolsById.containsKey(e.schoolId()))
                    .filter(e -> e.entryDate() == null || !e.entryDate().isAfter(countDay))
                    .filter(e -> e.exitDate() == null || !e.exitDate().isBefore(countDay))
                    .filter(e -> caseload == null || caseload.contains(e.studentId()))
                    .sorted(Comparator
                            .comparing((CountDayInput.Enrollment e) -> lower(e.lastName()))
                            .thenComparing(e -> lower(e.firstName()))
                            .thenComparingLong(CountDayInput.Enrollment::studentId)
                            .thenComparingLong(CountDayInput.Enrollment::id))
                    .toList();
        }

        private static String lower(String s) {
            return s == null ? "" : s.toLowerCase(Locale.ROOT);
        }

        private void preload(List<CountDayInput.Enrollment> enrollments) {
            Set<Long> activeSchoolIds = new HashSet<>();
            Set<Long> activeStudentIds = new HashSet<>();
            enrollments.forEach(e -> {
                activeSchoolIds.add(e.schoolId());
                activeStudentIds.add(e.studentId());
            });
            indexCalendar();
            thirtyDayDeadline = countDay.plusDays(30);
            fortyFiveDayDeadline = countDay.plusDays(45);
            for (long schoolId : activeSchoolIds) {
                tenDayDeadlines.put(schoolId, computeTenDayDeadline(schoolId));
                instructionalOnCountDay.put(schoolId, isInstructional(countDay, calendarDayFor(schoolId, countDay)));
            }

            Set<Long> periodSchoolIds = new HashSet<>();
            Set<Long> dailySchoolIds = new HashSet<>();
            for (long schoolId : activeSchoolIds) {
                if (schoolsById.get(schoolId).daily()) {
                    dailySchoolIds.add(schoolId);
                } else {
                    periodSchoolIds.add(schoolId);
                }
            }
            if (!periodSchoolIds.isEmpty()) {
                Set<Long> periodStudents = new HashSet<>();
                enrollments.stream().filter(e -> periodSchoolIds.contains(e.schoolId()))
                        .forEach(e -> periodStudents.add(e.studentId()));
                preloadPeriodSchedules(periodSchoolIds);
                preloadSectionEnrollments(periodSchoolIds, periodStudents);
            }
            preloadAttendanceRecords(activeSchoolIds, activeStudentIds);
            if (!dailySchoolIds.isEmpty()) {
                Set<Long> dailyStudents = new HashSet<>();
                enrollments.stream().filter(e -> dailySchoolIds.contains(e.schoolId()))
                        .forEach(e -> dailyStudents.add(e.studentId()));
                preloadDailyAttendances(dailySchoolIds, dailyStudents);
            }
        }

        private void indexCalendar() {
            for (CountDayInput.CalendarDay day : in.calendarDays()) {
                if (day.date().isBefore(countDay)) {
                    continue;
                }
                if (day.schoolId() == null) {
                    districtDays.put(day.date(), day);
                } else {
                    schoolDays.computeIfAbsent(day.schoolId(), k -> new HashMap<>()).put(day.date(), day);
                }
            }
        }

        private CountDayInput.CalendarDay calendarDayFor(long schoolId, LocalDate date) {
            Map<LocalDate, CountDayInput.CalendarDay> own = schoolDays.get(schoolId);
            CountDayInput.CalendarDay day = own == null ? null : own.get(date);
            return day != null ? day : districtDays.get(date);
        }

        /** A calendar entry decides by its day type; a day with no entry is instructional unless it is a weekend. */
        private static boolean isInstructional(LocalDate date, CountDayInput.CalendarDay day) {
            if (day != null) {
                return INSTRUCTIONAL_DAY_TYPES.contains(day.dayType());
            }
            DayOfWeek dow = date.getDayOfWeek();
            return dow != DayOfWeek.SATURDAY && dow != DayOfWeek.SUNDAY;
        }

        /** The 10th instructional day strictly after Count Day (searching at most 365 days). */
        private LocalDate computeTenDayDeadline(long schoolId) {
            int count = 0;
            LocalDate candidate = countDay;
            LocalDate limit = countDay.plusDays(365);
            while (count < 10 && candidate.isBefore(limit)) {
                candidate = candidate.plusDays(1);
                if (isInstructional(candidate, calendarDayFor(schoolId, candidate))) {
                    count++;
                }
            }
            return candidate;
        }

        private void preloadPeriodSchedules(Set<Long> periodSchoolIds) {
            List<CountDayInput.BellSchedule> schedules = in.bellSchedules().stream()
                    .filter(b -> periodSchoolIds.contains(b.schoolId()))
                    .sorted(Comparator.comparingLong(CountDayInput.BellSchedule::id)).toList();
            Map<Long, CountDayInput.BellSchedule> schedulesById = new HashMap<>();
            schedules.forEach(s -> schedulesById.put(s.id(), s));

            for (long schoolId : periodSchoolIds) {
                List<CountDayInput.BellSchedule> own = schedules.stream().filter(s -> s.schoolId() == schoolId).toList();
                CountDayInput.BellSchedule defaultSchedule = own.stream().filter(CountDayInput.BellSchedule::defaultSchedule)
                        .findFirst().orElse(own.isEmpty() ? null : own.getFirst());
                CountDayInput.CalendarDay day = calendarDayFor(schoolId, countDay);
                CountDayInput.BellSchedule active = day != null && day.bellScheduleId() != null
                        && schedulesById.containsKey(day.bellScheduleId())
                        ? schedulesById.get(day.bellScheduleId()) : defaultSchedule;

                Set<Long> allowed = new HashSet<>();
                Map<String, CountDayInput.Period> byCode = new HashMap<>();
                if (active != null) {
                    List<CountDayInput.Period> periods = in.periods().stream()
                            .filter(p -> p.bellScheduleId() == active.id()).toList();
                    List<CountDayInput.Period> flagged = periods.stream().filter(CountDayInput.Period::attendancePeriod).toList();
                    (flagged.isEmpty() ? periods : flagged).forEach(p -> allowed.add(p.id()));
                    periods.forEach(p -> byCode.put(p.code().toLowerCase(Locale.ROOT), p));
                }
                scheduleContexts.put(schoolId, new ScheduleContext(active, allowed, byCode));
            }
        }

        private void preloadSectionEnrollments(Set<Long> periodSchoolIds, Set<Long> periodStudents) {
            Map<Long, CountDayInput.Section> candidateSections = new HashMap<>();
            for (CountDayInput.Section s : in.sections()) {
                if (periodSchoolIds.contains(s.schoolId())
                        && (s.endedOn() == null || !s.endedOn().isBefore(countDay))) {
                    candidateSections.put(s.id(), s);
                }
            }
            for (CountDayInput.SectionEnrollment se : in.sectionEnrollments()) {
                CountDayInput.Section section = candidateSections.get(se.sectionId());
                if (section == null || !periodStudents.contains(se.studentId())) {
                    continue;
                }
                boolean started = se.startsOn() == null || !se.startsOn().isAfter(countDay);
                boolean notEnded = se.endsOn() == null || !se.endsOn().isBefore(countDay);
                boolean notEndedAt = se.endedOn() == null || !se.endedOn().isBefore(countDay);
                boolean notDroppedWithoutEnd = !"dropped".equals(se.state()) || se.endedOn() != null || se.endsOn() != null;
                if (started && notEnded && notEndedAt && notDroppedWithoutEnd) {
                    sectionEnrollmentsByKey.computeIfAbsent(new Key(se.studentId(), section.schoolId()), k -> new ArrayList<>())
                            .add(section.id());
                    sectionsById.put(section.id(), section);
                }
            }
        }

        private void preloadAttendanceRecords(Set<Long> schoolIds, Set<Long> studentIds) {
            for (CountDayInput.AttendanceRecord r : in.attendanceRecords()) {
                if (!schoolIds.contains(r.schoolId()) || !studentIds.contains(r.studentId())) {
                    continue;
                }
                CountDayInput.AttendanceCode code = codes.get(r.code());
                if (code == null) {
                    continue; // an inner join with the code table in the oracle
                }
                boolean onCountDay = r.date().equals(countDay);
                if (!onCountDay && !code.countsAsPresent()) {
                    continue;
                }
                CountDayInput.Period period = r.periodId() == null ? null : periodsById.get(r.periodId());
                String periodCode = period == null ? null : period.code();
                Key key = new Key(r.studentId(), r.schoolId());
                if (onCountDay) {
                    countDayMarks.computeIfAbsent(key, k -> new ArrayList<>()).add(new Mark(
                            r.sectionId(), r.periodId(), periodCode, code.code(), code.category(), code.countsAsPresent()));
                } else if (r.date().isBefore(countDay)) {
                    priorAny.add(key);
                    if (r.sectionId() != null) {
                        priorSection.add(new SectionKey(r.studentId(), r.schoolId(), r.sectionId()));
                    } else if (periodCode != null) {
                        priorPeriod.add(new PeriodKey(r.studentId(), r.schoolId(), periodCode.toUpperCase(Locale.ROOT)));
                    }
                } else {
                    earliest(returnAny, key, r.date());
                    if (r.sectionId() != null) {
                        earliest(returnSection, new SectionKey(r.studentId(), r.schoolId(), r.sectionId()), r.date());
                    } else if (periodCode != null) {
                        earliest(returnPeriod, new PeriodKey(r.studentId(), r.schoolId(), periodCode.toUpperCase(Locale.ROOT)),
                                r.date());
                    }
                }
            }
        }

        private void preloadDailyAttendances(Set<Long> dailySchoolIds, Set<Long> dailyStudents) {
            for (CountDayInput.DailyAttendance d : in.dailyAttendances()) {
                if (!dailySchoolIds.contains(d.schoolId()) || !dailyStudents.contains(d.studentId())) {
                    continue;
                }
                Key key = new Key(d.studentId(), d.schoolId());
                boolean present = isPresentStatus(d.status());
                if (d.date().equals(countDay)) {
                    dailyCountDay.put(key, new DailyMark(d.status(), d.excused()));
                } else if (present && d.date().isBefore(countDay)) {
                    dailyPrior.add(key);
                } else if (present && d.date().isAfter(countDay)) {
                    earliest(dailyReturn, key, d.date());
                }
            }
        }

        private static boolean isPresentStatus(String status) {
            return "present".equals(status) || "half_day".equals(status) || "half_day_present".equals(status);
        }

        private static boolean isExcusedCategory(String category) {
            return "excused_absent".equals(category) || "absent_excused".equals(category);
        }

        private static boolean isSuspendedCategory(String category) {
            return "suspended".equals(category) || "suspended_oss".equals(category) || "expelled".equals(category);
        }

        private static <K> void earliest(Map<K, LocalDate> map, K key, LocalDate date) {
            map.merge(key, date, (a, b) -> a.isBefore(b) ? a : b);
        }

        private static LocalDate minDate(LocalDate a, LocalDate b) {
            if (a == null) {
                return b;
            }
            if (b == null) {
                return a;
            }
            return a.isBefore(b) ? a : b;
        }

        // ---- per-student evaluation --------------------------------------------------------------------------

        private Row buildRow(CountDayInput.Enrollment enrollment, CountDayInput.School school) {
            LocalDate tenDay = tenDayDeadlines.get(school.id());
            BigDecimal enrolled = (enrollment.fte() == null ? BigDecimal.ZERO : enrollment.fte())
                    .setScale(2, RoundingMode.HALF_UP);
            ClassResult result = school.daily() ? evaluateDaily(enrollment, school, tenDay)
                    : evaluatePeriod(enrollment, school, tenDay);

            BigDecimal countable = result.total() > 0
                    ? enrolled.multiply(BigDecimal.valueOf(result.counted()))
                            .divide(BigDecimal.valueOf(result.total()), 2, RoundingMode.HALF_UP)
                    : ZERO_FTE;
            String status = overallStatus(result.total(), result.counted(), result.missed());
            return new Row(enrollment.studentId(), school.id(), enrollment.id(), status, enrolled, countable,
                    result.total(), result.counted(), result.missed(), tenDay, thirtyDayDeadline);
        }

        private ClassResult evaluateDaily(CountDayInput.Enrollment enrollment, CountDayInput.School school, LocalDate tenDay) {
            Key key = new Key(enrollment.studentId(), school.id());
            Mark mark = countDayMarks.getOrDefault(key, List.of()).stream()
                    .filter(m -> m.periodId() == null).findFirst().orElse(null);
            DailyMark daily = dailyCountDay.get(key);

            boolean prior = priorAny.contains(key) || dailyPrior.contains(key);
            LocalDate earliestReturn = minDate(returnAny.get(key), dailyReturn.get(key));

            boolean unmarked;
            boolean present;
            boolean excused;
            boolean suspended;
            String code;
            if (mark != null) {
                unmarked = false;
                present = mark.countsAsPresent();
                suspended = !present && isSuspendedCategory(mark.category());
                excused = !present && !suspended && isExcusedCategory(mark.category());
                code = mark.code();
            } else if (daily != null && !"unmarked".equals(daily.status())) {
                unmarked = false;
                present = isPresentStatus(daily.status());
                suspended = !present && isSuspendedCategory(daily.status());
                excused = !present && !suspended && (daily.excused() || "absent_excused".equals(daily.status()));
                code = present ? "P" : suspended ? "OSS" : excused ? "E" : "A";
            } else {
                unmarked = true;
                present = false;
                excused = false;
                suspended = false;
                code = null;
            }

            Outcome outcome = classOutcome(null, null, unmarked, present, excused, suspended, code, prior, earliestReturn, tenDay);
            return new ClassResult(1, outcome.counted() ? 1 : 0,
                    outcome.missed() == null ? List.of() : List.of(outcome.missed()));
        }

        private ClassResult evaluatePeriod(CountDayInput.Enrollment enrollment, CountDayInput.School school, LocalDate tenDay) {
            List<ScheduledClass> scheduled = scheduledClasses(enrollment, school);
            if (scheduled.isEmpty()) {
                return new ClassResult(0, 0, List.of());
            }
            Key key = new Key(enrollment.studentId(), school.id());
            List<Mark> marks = countDayMarks.getOrDefault(key, List.of());

            int counted = 0;
            List<MissedClass> missed = new ArrayList<>();
            for (ScheduledClass entry : scheduled) {
                Mark mark = findClassMark(marks, entry.sectionId(), entry.periodId(), entry.periodCode());
                boolean prior = classPriorAttended(enrollment.studentId(), school.id(), entry.sectionId(), entry.periodCode());
                LocalDate earliestReturn = classEarliestReturn(enrollment.studentId(), school.id(), entry.sectionId(), entry.periodCode());
                boolean present = mark != null && mark.countsAsPresent();
                boolean suspended = mark != null && !present && isSuspendedCategory(mark.category());
                boolean excused = mark != null && !present && !suspended && isExcusedCategory(mark.category());
                Outcome outcome = classOutcome(entry.sectionId(), entry.periodCode(), mark == null,
                        present, excused, suspended,
                        mark == null ? null : mark.code(), prior, earliestReturn, tenDay);
                if (outcome.counted()) {
                    counted++;
                }
                if (outcome.missed() != null) {
                    missed.add(outcome.missed());
                }
            }
            return new ClassResult(scheduled.size(), counted, missed);
        }

        private List<ScheduledClass> scheduledClasses(CountDayInput.Enrollment enrollment, CountDayInput.School school) {
            if (!Boolean.TRUE.equals(instructionalOnCountDay.get(school.id()))) {
                return List.of();
            }
            List<Long> sectionIds = sectionEnrollmentsByKey.get(new Key(enrollment.studentId(), school.id()));
            if (sectionIds == null || sectionIds.isEmpty()) {
                return List.of();
            }
            Set<List<Long>> seen = new HashSet<>();
            List<ScheduledClass> entries = new ArrayList<>();
            for (long sectionId : sectionIds) {
                for (ScheduledClass entry : resolvedClassesFor(sectionId, school.id())) {
                    List<Long> dedupKey = java.util.Arrays.asList(entry.sectionId(), entry.periodId());
                    if (seen.add(dedupKey)) {
                        entries.add(entry);
                    }
                }
            }
            if (entries.size() <= 1) {
                return entries;
            }
            return entries.stream().sorted(Comparator
                    .comparingDouble(ScheduledClass::sortTime)
                    .thenComparing(e -> e.periodCode() == null ? "" : e.periodCode())
                    .thenComparingLong(ScheduledClass::sectionId)).toList();
        }

        private List<ScheduledClass> resolvedClassesFor(long sectionId, long schoolId) {
            List<ScheduledClass> cached = resolvedSectionClasses.get(sectionId);
            if (cached != null) {
                return cached;
            }
            List<ScheduledClass> computed = computeResolvedClasses(sectionId, schoolId);
            resolvedSectionClasses.put(sectionId, computed);
            return computed;
        }

        private List<ScheduledClass> computeResolvedClasses(long sectionId, long schoolId) {
            CountDayInput.Section section = sectionsById.get(sectionId);
            if (!activeOnCountDay(section)) {
                return List.of();
            }
            List<CountDayInput.Meeting> meetings = section.meetings().stream()
                    .filter(m -> periodsById.containsKey(m.periodId())).toList();
            if (meetings.isEmpty()) {
                return List.of(new ScheduledClass(sectionId, null, null, Double.POSITIVE_INFINITY));
            }
            ScheduleContext context = scheduleContexts.get(schoolId);
            if (context == null || context.active() == null) {
                return List.of();
            }
            CountDayInput.CalendarDay resolvedDay = calendarDayFor(schoolId, countDay);
            Set<Long> seenPeriods = new HashSet<>();
            List<ScheduledClass> entries = new ArrayList<>();
            for (CountDayInput.Meeting meeting : meetings) {
                if (!dayPatternMatches(meeting.dayPattern(), resolvedDay)) {
                    continue;
                }
                CountDayInput.Period meetingPeriod = periodsById.get(meeting.periodId());
                long effectiveId;
                String effectiveCode;
                double sortTime;
                if (context.active().id() == meetingPeriod.bellScheduleId()) {
                    effectiveId = meetingPeriod.id();
                    effectiveCode = meetingPeriod.code();
                    sortTime = meetingPeriod.startsAt().toSecondOfDay();
                } else {
                    CountDayInput.Period mapped = context.periodsByCode().get(meetingPeriod.code().toLowerCase(Locale.ROOT));
                    if (mapped == null) {
                        continue;
                    }
                    effectiveId = mapped.id();
                    effectiveCode = mapped.code();
                    sortTime = mapped.startsAt().toSecondOfDay();
                }
                if (!context.allowedPeriodIds().contains(effectiveId) || !seenPeriods.add(effectiveId)) {
                    continue;
                }
                entries.add(new ScheduledClass(sectionId, effectiveId, effectiveCode, sortTime));
            }
            return entries;
        }

        private boolean activeOnCountDay(CountDayInput.Section section) {
            if (section.terms().isEmpty()) {
                return true;
            }
            return section.terms().stream().anyMatch(t ->
                    !t.startsOn().isAfter(countDay) && !t.endsOn().isBefore(countDay));
        }

        private boolean dayPatternMatches(String pattern, CountDayInput.CalendarDay day) {
            if ("A".equals(pattern) || "B".equals(pattern)) {
                return day != null && pattern.equals(day.rotation());
            }
            Set<Integer> weekdays = WEEKDAYS_BY_PATTERN.get(pattern);
            return weekdays != null && weekdays.contains(countDay.getDayOfWeek().getValue() % 7);
        }

        private static Mark findClassMark(List<Mark> marks, long sectionId, Long periodId, String periodCode) {
            if (periodId != null) {
                for (Mark m : marks) {
                    if (periodId.equals(m.periodId()) && m.sectionId() != null && m.sectionId() == sectionId) {
                        return m;
                    }
                }
                for (Mark m : marks) {
                    if (periodId.equals(m.periodId()) && m.sectionId() == null) {
                        return m;
                    }
                }
                for (Mark m : marks) {
                    if (m.sectionId() != null && m.sectionId() == sectionId && m.periodCode() != null
                            && m.periodCode().equalsIgnoreCase(periodCode)) {
                        return m;
                    }
                }
                return null;
            }
            for (Mark m : marks) {
                if (m.sectionId() != null && m.sectionId() == sectionId) {
                    return m;
                }
            }
            return null;
        }

        private boolean classPriorAttended(long studentId, long schoolId, long sectionId, String periodCode) {
            if (priorSection.contains(new SectionKey(studentId, schoolId, sectionId))) {
                return true;
            }
            return periodCode != null && !periodCode.isEmpty()
                    && priorPeriod.contains(new PeriodKey(studentId, schoolId, periodCode.toUpperCase(Locale.ROOT)));
        }

        private LocalDate classEarliestReturn(long studentId, long schoolId, long sectionId, String periodCode) {
            LocalDate best = returnSection.get(new SectionKey(studentId, schoolId, sectionId));
            if (periodCode != null && !periodCode.isEmpty()) {
                best = minDate(best, returnPeriod.get(new PeriodKey(studentId, schoolId, periodCode.toUpperCase(Locale.ROOT))));
            }
            return best;
        }

        private Outcome classOutcome(Long sectionId, String periodCode, boolean unmarked, boolean present, boolean excused,
                                     boolean suspended, String code, boolean priorAttended, LocalDate earliestReturn, LocalDate tenDay) {
            if (unmarked) {
                return new Outcome(false, new MissedClass(sectionId, periodCode, null, false, priorAttended,
                        MissedStatus.UNMARKED, null, null));
            }
            if (present) {
                return new Outcome(true, null);
            }
            LocalDate deadline = suspended ? fortyFiveDayDeadline : (excused ? thirtyDayDeadline : tenDay);

            if (!excused && !priorAttended) {
                return new Outcome(false, new MissedClass(sectionId, periodCode, code, false, false,
                        MissedStatus.NEEDS_PRIOR_ATTENDANCE, deadline, null));
            }
            if (earliestReturn != null && !earliestReturn.isAfter(deadline)) {
                return new Outcome(true, new MissedClass(sectionId, periodCode, code, excused, priorAttended,
                        MissedStatus.RETURNED, deadline, earliestReturn));
            }
            String status = !asOf.isAfter(deadline) ? MissedStatus.IN_WINDOW : MissedStatus.MISSED;
            return new Outcome(false, new MissedClass(sectionId, periodCode, code, excused, priorAttended, status, deadline, null));
        }

        private static String overallStatus(int total, int counted, List<MissedClass> missed) {
            if (total == 0) {
                return Status.NOT_COUNTED;
            }
            if (counted == total) {
                return Status.COUNTED_FULL;
            }
            Set<String> statuses = new HashSet<>();
            missed.forEach(m -> statuses.add(m.status()));
            if (statuses.contains(MissedStatus.IN_WINDOW)) {
                return Status.IN_WINDOW;
            }
            if (statuses.contains(MissedStatus.NEEDS_PRIOR_ATTENDANCE)) {
                return Status.NEEDS_PRIOR_ATTENDANCE;
            }
            if (statuses.contains(MissedStatus.UNMARKED)) {
                return Status.UNMARKED;
            }
            return counted > 0 ? Status.PARTIAL_FTE : Status.NOT_COUNTED;
        }

        private static Summary summarize(List<Row> rows) {
            Map<String, Integer> counts = new HashMap<>();
            BigDecimal enrolled = ZERO_FTE;
            BigDecimal countable = ZERO_FTE;
            for (Row row : rows) {
                counts.merge(row.status(), 1, Integer::sum);
                enrolled = enrolled.add(row.enrolledFte());
                countable = countable.add(row.countableFte());
            }
            return new Summary(rows.size(), counts.getOrDefault(Status.COUNTED_FULL, 0),
                    counts.getOrDefault(Status.IN_WINDOW, 0), counts.getOrDefault(Status.NEEDS_PRIOR_ATTENDANCE, 0),
                    counts.getOrDefault(Status.UNMARKED, 0), counts.getOrDefault(Status.PARTIAL_FTE, 0),
                    counts.getOrDefault(Status.NOT_COUNTED, 0), enrolled.setScale(2, RoundingMode.HALF_UP),
                    countable.setScale(2, RoundingMode.HALF_UP));
        }
    }
}
