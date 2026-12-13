package org.hydrogen.domain.scheduling;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.DayOfWeek;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import javax.sql.DataSource;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Checks whether assigning a student to a candidate section conflicts with any of the student's scheduled
 * classes — enforcing both period clock-time overlap and cross-campus travel buffers across different physical
 * buildings ({@code COALESCE(host_school_id, school_id)}).
 *
 * <p><b>Day codes are opaque rotation codes</b> ({@code A}, {@code F}, {@code MWF} are just labels) unless the
 * school's calendar defines weekday semantics: it has {@code rotation_days} rows for the year and none of them
 * carries a day code (a weekday-only school). Only then is a code made of the letters {@code M T W R F} read as
 * those weekdays. Consequence: at a school with no calendar yet, or one running a rotation, {@code MWF} and
 * {@code F} are different labels and do not conflict in the same building.
 *
 * <p><b>Same building.</b> Two sections meeting in the same building share one rotation calendar, so their
 * day codes are compared directly ({@link #rotationDaysOverlap(String, String, boolean)}).
 *
 * <p><b>Different buildings.</b> Each school keeps its own {@code rotation_days}, so "A" at one building says
 * nothing about "A" at another. The conflict is decided by actual meeting dates: over the dates both seats are
 * held, a date counts when both sections meet on it, using each building's calendar:
 * <ul>
 *   <li>A school with {@code rotation_days} rows in the year is in session only on rows with
 *       {@code in_session = 1}; dates without a row are not school days (as in
 *       {@link BellScheduleService#resolveDay}).
 *   <li>A school with no rows yet is assumed in session every Monday to Friday, with an unknown day code.
 *   <li>A section with no day code (or {@code DAILY}/{@code MTWRF}/{@code ALL}) meets every session day. A code
 *       the school's calendar uses meets on days carrying that code. Where the calendar defines weekday
 *       semantics, a code made only of {@code M T W R F} meets on those weekdays. Any other code, or any code on
 *       a day whose code is unknown, is assumed to meet, so a missing calendar never hides a double booking.
 *   <li>Times come from the section's own bell period, unless that day's {@code rotation_days} row names a
 *       different bell schedule: then the period with the same code on that schedule gives the times, and a
 *       section whose period that schedule omits does not meet that day. A day with no named schedule uses
 *       the section's own period times (not the school's default schedule, unlike
 *       {@link BellScheduleService#resolveDay}), since a section's period already belongs to its regular bells.
 * </ul>
 */
public final class ScheduleConflictChecker {

    private static final Set<Character> WEEKDAY_LETTERS = Set.of('M', 'T', 'W', 'R', 'F');
    private static final int MAX_DAYS_CHECKED = 400;

    private record SectionSlot(
            long sectionId,
            long schoolYearId,
            LocalDate yearStartsOn,
            LocalDate yearEndsOn,
            Long termId,
            LocalDate termStartsOn,
            LocalDate termEndsOn,
            long effectiveSchoolId,
            String effectiveSchoolName,
            String courseCode,
            String courseTitle,
            String sectionNumber,
            Long bellPeriodId,
            Long bellScheduleId,
            String periodCode,
            LocalTime startsAt,
            LocalTime endsAt,
            String rotationDayCode,
            LocalDate seatStartDate,
            LocalDate seatEndDate) {}

    private record DayRow(boolean inSession, String dayCode, Long bellScheduleId) {}

    private record Times(LocalTime startsAt, LocalTime endsAt) {}

    /** One building's rotation calendar for the candidate's school year. */
    private record SchoolCalendar(
            Map<LocalDate, DayRow> days, Set<String> definedCodes, Map<Long, Map<String, Times>> alternatePeriods) {

        boolean seeded() {
            return !days.isEmpty();
        }

        /** A calendar with rows but no rotation codes: weekday letters mean weekdays here. */
        boolean weekdaySemantics() {
            return seeded() && definedCodes.isEmpty();
        }
    }

    public List<ScheduleConflict> checkConflicts(
            DataSource ds,
            long studentId,
            long candidateSectionId,
            LocalDate startDate,
            LocalDate endDate) {
        Objects.requireNonNull(ds, "ds");
        return checkConflicts(JdbcClient.create(ds), studentId, candidateSectionId, startDate, endDate, null);
    }

    public List<ScheduleConflict> checkConflicts(
            JdbcClient jdbc,
            long studentId,
            long candidateSectionId,
            LocalDate startDate,
            LocalDate endDate,
            Long ignoreScheduleId) {
        Objects.requireNonNull(jdbc, "jdbc");
        Objects.requireNonNull(startDate, "startDate");

        Optional<SectionSlot> candidateOpt = loadCandidateSlot(jdbc, candidateSectionId, startDate, endDate);
        if (candidateOpt.isEmpty()) {
            return List.of();
        }
        SectionSlot candidate = candidateOpt.get();
        if (candidate.bellPeriodId() == null || candidate.startsAt() == null || candidate.endsAt() == null) {
            return List.of();
        }

        List<SectionSlot> existing = loadExistingSlots(jdbc, studentId, ignoreScheduleId, startDate);
        List<ScheduleConflict> conflicts = new ArrayList<>();
        Map<Long, SchoolCalendar> calendars = new HashMap<>();

        for (SectionSlot other : existing) {
            if (other.sectionId() == candidate.sectionId()) {
                continue;
            }
            if (other.bellPeriodId() == null || other.startsAt() == null || other.endsAt() == null) {
                continue;
            }
            if (!dateRangesOverlap(candidate, other)) {
                continue;
            }
            ScheduleConflict conflict = candidate.effectiveSchoolId() == other.effectiveSchoolId()
                    ? sameBuildingConflict(jdbc, candidate, other, calendars)
                    : crossBuildingConflict(jdbc, candidate, other, calendars);
            if (conflict != null) {
                conflicts.add(conflict);
            }
        }
        return List.copyOf(conflicts);
    }

    private ScheduleConflict sameBuildingConflict(
            JdbcClient jdbc, SectionSlot candidate, SectionSlot other, Map<Long, SchoolCalendar> calendars) {
        SchoolCalendar calendar = calendar(jdbc, candidate.effectiveSchoolId(), candidate, calendars);
        if (!rotationDaysOverlap(candidate.rotationDayCode(), other.rotationDayCode(), calendar.weekdaySemantics())) {
            return null;
        }
        if (overlaps(candidate.startsAt(), candidate.endsAt(), other.startsAt(), other.endsAt())) {
            return timeOverlap(other, other.startsAt(), other.endsAt(), null);
        }
        return null;
    }

    private ScheduleConflict crossBuildingConflict(
            JdbcClient jdbc, SectionSlot candidate, SectionSlot other, Map<Long, SchoolCalendar> calendars) {
        SchoolCalendar candidateCalendar = calendar(jdbc, candidate.effectiveSchoolId(), candidate, calendars);
        SchoolCalendar otherCalendar = calendar(jdbc, other.effectiveSchoolId(), candidate, calendars);
        LocalDate from = max(effectiveStart(candidate), effectiveStart(other));
        LocalDate to = min(effectiveEnd(candidate), effectiveEnd(other));
        Map<Boolean, Integer> buffers = new HashMap<>(); // keyed by "other section comes first", one lookup each way
        int checked = 0;
        for (LocalDate d = from; !d.isAfter(to) && checked < MAX_DAYS_CHECKED; d = d.plusDays(1), checked++) {
            Times a = meetingTimes(candidate, d, candidateCalendar);
            if (a == null) {
                continue;
            }
            Times b = meetingTimes(other, d, otherCalendar);
            if (b == null) {
                continue;
            }
            if (overlaps(a.startsAt(), a.endsAt(), b.startsAt(), b.endsAt())) {
                return timeOverlap(other, b.startsAt(), b.endsAt(), d);
            }
            boolean otherFirst = !b.endsAt().isAfter(a.startsAt());
            long fromSchool = otherFirst ? other.effectiveSchoolId() : candidate.effectiveSchoolId();
            long toSchool = otherFirst ? candidate.effectiveSchoolId() : other.effectiveSchoolId();
            long gap = otherFirst
                    ? Duration.between(b.endsAt(), a.startsAt()).toMinutes()
                    : Duration.between(a.endsAt(), b.startsAt()).toMinutes();
            int required = buffers.computeIfAbsent(otherFirst, k -> resolveTravelBufferMinutes(jdbc, fromSchool, toSchool));
            if (required > 0 && gap < required) {
                String fromName = otherFirst ? other.effectiveSchoolName() : candidate.effectiveSchoolName();
                String toName = otherFirst ? candidate.effectiveSchoolName() : other.effectiveSchoolName();
                String msg = "Cross-campus travel conflict with " + other.courseCode() + " §" + other.sectionNumber()
                        + " on " + d + ": travel between " + fromName + " and " + toName
                        + " requires " + required + " minutes, but only " + gap + " minutes are available.";
                return new ScheduleConflict(ScheduleConflict.Kind.TRAVEL_BUFFER, other.sectionId(),
                        other.courseCode(), other.courseTitle(), other.sectionNumber(), msg);
            }
        }
        return null;
    }

    private static ScheduleConflict timeOverlap(SectionSlot other, LocalTime starts, LocalTime ends, LocalDate on) {
        String dayLabel = other.rotationDayCode() == null || other.rotationDayCode().isBlank()
                ? "Daily"
                : "Day " + other.rotationDayCode();
        String msg = "Schedule conflict with " + other.courseCode() + " §" + other.sectionNumber()
                + " (" + other.periodCode() + " " + starts + "–" + ends + ", " + dayLabel + ")"
                + (on == null ? "" : " on " + on) + ".";
        return new ScheduleConflict(ScheduleConflict.Kind.TIME_OVERLAP, other.sectionId(),
                other.courseCode(), other.courseTitle(), other.sectionNumber(), msg);
    }

    /** When {@code slot} meets on {@code date} at its building, and at what times; {@code null} if it does not. */
    private static Times meetingTimes(SectionSlot slot, LocalDate date, SchoolCalendar calendar) {
        String dayCode;
        Long daySchedule;
        if (calendar.seeded()) {
            DayRow row = calendar.days().get(date);
            if (row == null || !row.inSession()) {
                return null;
            }
            dayCode = SchedulingDb.cleanUpper(row.dayCode());
            daySchedule = row.bellScheduleId();
        } else {
            if (date.getDayOfWeek() == DayOfWeek.SATURDAY || date.getDayOfWeek() == DayOfWeek.SUNDAY) {
                return null;
            }
            dayCode = null;
            daySchedule = null;
        }
        if (!meetsOnDay(normalizeDayCode(slot.rotationDayCode()), date, dayCode, calendar)) {
            return null;
        }
        if (daySchedule != null && slot.bellScheduleId() != null && !daySchedule.equals(slot.bellScheduleId())) {
            Map<String, Times> alternate = calendar.alternatePeriods().getOrDefault(daySchedule, Map.of());
            String code = slot.periodCode() == null ? null : slot.periodCode().toUpperCase(Locale.ROOT);
            return code == null ? null : alternate.get(code);
        }
        return new Times(slot.startsAt(), slot.endsAt());
    }

    private static boolean meetsOnDay(String sectionCode, LocalDate date, String dayCode, SchoolCalendar calendar) {
        if (sectionCode == null) {
            return true;
        }
        if (calendar.definedCodes().contains(sectionCode)) {
            return dayCode == null || dayCode.equals(sectionCode);
        }
        if (calendar.weekdaySemantics() && isPureWeekdayPattern(sectionCode)) {
            Character letter = weekdayLetter(date);
            return letter != null && sectionCode.indexOf(letter) >= 0;
        }
        return true;
    }

    private static Character weekdayLetter(LocalDate date) {
        return switch (date.getDayOfWeek()) {
            case MONDAY -> 'M';
            case TUESDAY -> 'T';
            case WEDNESDAY -> 'W';
            case THURSDAY -> 'R';
            case FRIDAY -> 'F';
            default -> null;
        };
    }

    private static SchoolCalendar calendar(
            JdbcClient jdbc, long schoolId, SectionSlot candidate, Map<Long, SchoolCalendar> cache) {
        return cache.computeIfAbsent(schoolId, id -> loadCalendar(jdbc, id, candidate.yearStartsOn(), candidate.yearEndsOn()));
    }

    private static SchoolCalendar loadCalendar(JdbcClient jdbc, long schoolId, LocalDate from, LocalDate to) {
        Map<LocalDate, DayRow> days = new HashMap<>();
        Set<String> codes = new HashSet<>();
        jdbc.sql("""
                SELECT calendar_date, in_session, day_code, bell_schedule_id
                FROM dbo.rotation_days
                WHERE school_id = ? AND calendar_date >= ? AND calendar_date <= ?
                """)
                .params(schoolId, SchedulingDb.date(from), SchedulingDb.date(to))
                .query(rs -> {
                    long bs = rs.getLong("bell_schedule_id");
                    Long scheduleId = rs.wasNull() ? null : bs;
                    String code = rs.getString("day_code");
                    days.put(rs.getObject("calendar_date", LocalDate.class),
                            new DayRow(rs.getBoolean("in_session"), code, scheduleId));
                    String clean = SchedulingDb.cleanUpper(code);
                    if (clean != null) {
                        codes.add(clean);
                    }
                });
        Map<Long, Map<String, Times>> alternates = new HashMap<>();
        if (!days.isEmpty()) {
            jdbc.sql("""
                    SELECT bp.bell_schedule_id, bp.code, bp.starts_at, bp.ends_at
                    FROM dbo.bell_periods bp
                    WHERE bp.bell_schedule_id IN (
                        SELECT DISTINCT rd.bell_schedule_id FROM dbo.rotation_days rd
                        WHERE rd.school_id = ? AND rd.calendar_date >= ? AND rd.calendar_date <= ?
                          AND rd.bell_schedule_id IS NOT NULL)
                    """)
                    .params(schoolId, SchedulingDb.date(from), SchedulingDb.date(to))
                    .query(rs -> {
                        alternates.computeIfAbsent(rs.getLong("bell_schedule_id"), k -> new HashMap<>())
                                .put(rs.getString("code").toUpperCase(Locale.ROOT), new Times(
                                        rs.getObject("starts_at", LocalTime.class),
                                        rs.getObject("ends_at", LocalTime.class)));
                    });
        }
        return new SchoolCalendar(days, codes, alternates);
    }

    /**
     * Resolves required travel minutes between two different buildings:
     * <ol>
     *   <li>{@code dbo.campus_travel_buffers} exact direction {@code (from, to)}
     *   <li>{@code dbo.campus_travel_buffers} symmetric reverse direction {@code (to, from)}
     *   <li>{@code dbo.school_program_links.travel_buffer_minutes} (symmetric active link)
     *   <li>Shared {@code dbo.campuses.passing_minutes} when both schools belong to the same campus
     * </ol>
     */
    public int resolveTravelBufferMinutes(JdbcClient jdbc, long fromSchoolId, long toSchoolId) {
        if (fromSchoolId == toSchoolId) {
            return 0;
        }
        Optional<Integer> direct = jdbc.sql("""
                SELECT travel_minutes FROM dbo.campus_travel_buffers
                WHERE from_school_id = ? AND to_school_id = ?
                """).params(fromSchoolId, toSchoolId).query(Integer.class).optional();
        if (direct.isPresent()) {
            return direct.get();
        }

        Optional<Integer> symmetric = jdbc.sql("""
                SELECT travel_minutes FROM dbo.campus_travel_buffers
                WHERE from_school_id = ? AND to_school_id = ?
                """).params(toSchoolId, fromSchoolId).query(Integer.class).optional();
        if (symmetric.isPresent()) {
            return symmetric.get();
        }

        Optional<Integer> programLink = jdbc.sql("""
                SELECT MAX(CAST(travel_buffer_minutes AS INT))
                FROM dbo.school_program_links
                WHERE active = 1
                  AND ((sending_school_id = ? AND host_school_id = ?)
                    OR (sending_school_id = ? AND host_school_id = ?))
                """).params(fromSchoolId, toSchoolId, toSchoolId, fromSchoolId)
                .query((rs, n) -> {
                    int val = rs.getInt(1);
                    return rs.wasNull() ? null : val;
                })
                .optional()
                .flatMap(Optional::ofNullable);
        if (programLink.isPresent()) {
            return programLink.get();
        }

        Optional<Integer> sharedCampusPassing = jdbc.sql("""
                SELECT CAST(ca.passing_minutes AS INT)
                FROM dbo.schools s1
                JOIN dbo.schools s2 ON s2.campus_id = s1.campus_id
                JOIN dbo.campuses ca ON ca.id = s1.campus_id
                WHERE s1.id = ? AND s2.id = ? AND ca.passing_minutes IS NOT NULL
                """).params(fromSchoolId, toSchoolId).query(Integer.class).optional();
        return sharedCampusPassing.orElse(0);
    }

    /** {@link #rotationDaysOverlap(String, String, boolean)} with opaque codes (no weekday semantics). */
    public static boolean rotationDaysOverlap(String codeA, String codeB) {
        return rotationDaysOverlap(codeA, codeB, false);
    }

    /**
     * Day-code compatibility for two sections in the same building. {@code NULL} (daily) conflicts with any
     * day; equal codes conflict; otherwise codes are opaque rotation codes and do not conflict, so an A–F
     * rotation never reads {@code F} as Friday. Only when {@code weekdaySemantics} (the building's calendar is a
     * weekday calendar, see the class note) is a code of {@code M T W R F} letters read as weekdays:
     * {@code MWF} vs {@code TR} do not conflict, {@code MWF} vs {@code F} do, and any other code is assumed to
     * fall on some weekday and so overlaps a weekday pattern.
     */
    public static boolean rotationDaysOverlap(String codeA, String codeB, boolean weekdaySemantics) {
        String a = normalizeDayCode(codeA);
        String b = normalizeDayCode(codeB);
        if (a == null || b == null) {
            return true;
        }
        if (a.equals(b)) {
            return true;
        }
        if (!weekdaySemantics) {
            return false;
        }
        boolean aWeekdays = isPureWeekdayPattern(a);
        boolean bWeekdays = isPureWeekdayPattern(b);
        if (aWeekdays && bWeekdays) {
            for (int i = 0; i < b.length(); i++) {
                if (a.indexOf(b.charAt(i)) >= 0) {
                    return true;
                }
            }
            return false;
        }
        return aWeekdays != bWeekdays;
    }

    private static String normalizeDayCode(String code) {
        String cleaned = SchedulingDb.cleanUpper(code);
        if (cleaned == null || "DAILY".equals(cleaned) || "MTWRF".equals(cleaned) || "ALL".equals(cleaned)) {
            return null;
        }
        return cleaned;
    }

    private static boolean isPureWeekdayPattern(String code) {
        for (int i = 0; i < code.length(); i++) {
            if (!WEEKDAY_LETTERS.contains(code.charAt(i))) {
                return false;
            }
        }
        return true;
    }

    private static boolean overlaps(LocalTime aStart, LocalTime aEnd, LocalTime bStart, LocalTime bEnd) {
        return aStart.isBefore(bEnd) && bStart.isBefore(aEnd);
    }

    private static boolean dateRangesOverlap(SectionSlot a, SectionSlot b) {
        // Different non-overlapping school years cannot conflict.
        if (a.schoolYearId() != b.schoolYearId()
                && (a.yearEndsOn().isBefore(b.yearStartsOn()) || b.yearEndsOn().isBefore(a.yearStartsOn()))) {
            return false;
        }
        if (!rangesOverlap(a.seatStartDate(), a.seatEndDate(), b.seatStartDate(), b.seatEndDate())) {
            return false;
        }
        LocalDate aStart = effectiveStart(a);
        LocalDate aEnd = minDate(a.seatEndDate(), a.termEndsOn());
        if (aEnd != null && aEnd.isBefore(aStart)) {
            return false;
        }
        LocalDate bStart = effectiveStart(b);
        LocalDate bEnd = minDate(b.seatEndDate(), b.termEndsOn());
        if (bEnd != null && bEnd.isBefore(bStart)) {
            return false;
        }
        return rangesOverlap(aStart, aEnd, bStart, bEnd);
    }

    /** First day the seat is held inside its term. */
    private static LocalDate effectiveStart(SectionSlot s) {
        return s.termStartsOn() != null && s.termStartsOn().isAfter(s.seatStartDate()) ? s.termStartsOn() : s.seatStartDate();
    }

    /** Last day the seat is held: its end date, the term end or the school-year end, whichever is first. */
    private static LocalDate effectiveEnd(SectionSlot s) {
        LocalDate end = minDate(s.seatEndDate(), s.termEndsOn());
        return minDate(end, s.yearEndsOn());
    }

    private static boolean rangesOverlap(LocalDate aStart, LocalDate aEnd, LocalDate bStart, LocalDate bEnd) {
        return (aEnd == null || !aEnd.isBefore(bStart))
                && (bEnd == null || !bEnd.isBefore(aStart));
    }

    private static LocalDate minDate(LocalDate d1, LocalDate d2) {
        if (d1 == null) {
            return d2;
        }
        if (d2 == null) {
            return d1;
        }
        return d1.isBefore(d2) ? d1 : d2;
    }

    private static LocalDate min(LocalDate a, LocalDate b) {
        return a.isBefore(b) ? a : b;
    }

    private static LocalDate max(LocalDate a, LocalDate b) {
        return a.isAfter(b) ? a : b;
    }

    private static final String SLOT_COLUMNS = """
            SELECT s.id AS section_id, s.school_year_id, sy.starts_on AS year_starts_on, sy.ends_on AS year_ends_on,
                   s.term_id, t.starts_on AS term_starts_on, t.ends_on AS term_ends_on,
                   COALESCE(s.host_school_id, s.school_id) AS effective_school_id,
                   COALESCE(hsc.name, sc.name) AS effective_school_name,
                   c.course_code, c.title AS course_title, s.section_number,
                   s.bell_period_id, bp.bell_schedule_id, bp.code AS period_code, bp.starts_at, bp.ends_at,
                   s.rotation_day_code""";

    private static final String SLOT_JOINS = """
            JOIN dbo.school_years sy ON sy.id = s.school_year_id
            JOIN dbo.schools sc ON sc.id = s.school_id
            JOIN dbo.courses c ON c.id = s.course_id
            LEFT JOIN dbo.schools hsc ON hsc.id = s.host_school_id
            LEFT JOIN dbo.terms t ON t.id = s.term_id
            LEFT JOIN dbo.bell_periods bp ON bp.id = s.bell_period_id
            """;

    private static Optional<SectionSlot> loadCandidateSlot(
            JdbcClient jdbc, long sectionId, LocalDate startDate, LocalDate endDate) {
        return jdbc.sql(SLOT_COLUMNS + " FROM dbo.sections s " + SLOT_JOINS + " WHERE s.id = ?")
                .param(sectionId)
                .query((rs, n) -> mapSlot(rs, startDate, endDate))
                .optional();
    }

    /**
     * The student's held seats: active ones, plus dropped ones whose drop date is still after the candidate's
     * start (a dropped seat's {@code end_date} is the day the student leaves, so it is held until the day before).
     */
    private static List<SectionSlot> loadExistingSlots(
            JdbcClient jdbc, long studentId, Long ignoreScheduleId, LocalDate candidateStart) {
        return jdbc.sql(SLOT_COLUMNS + """
                       , ss.start_date AS seat_start_date, ss.end_date AS seat_end_date, ss.status AS seat_status
                FROM dbo.student_schedules ss
                JOIN dbo.sections s ON s.id = ss.section_id
                """ + SLOT_JOINS + """
                WHERE ss.student_id = ?
                  AND (ss.status = N'active' OR (ss.status = N'dropped' AND ss.end_date > ? AND ss.end_date > ss.start_date))
                  AND ss.id <> ?
                """)
                .params(studentId, SchedulingDb.date(candidateStart), ignoreScheduleId == null ? 0L : ignoreScheduleId)
                .query((rs, n) -> {
                    LocalDate seatEnd = rs.getObject("seat_end_date", LocalDate.class);
                    if ("dropped".equalsIgnoreCase(rs.getString("seat_status")) && seatEnd != null) {
                        seatEnd = seatEnd.minusDays(1);
                    }
                    return mapSlot(rs, rs.getObject("seat_start_date", LocalDate.class), seatEnd);
                })
                .list();
    }

    private static SectionSlot mapSlot(ResultSet rs, LocalDate seatStart, LocalDate seatEnd) throws SQLException {
        long term = rs.getLong("term_id");
        Long termId = rs.wasNull() ? null : term;
        long bp = rs.getLong("bell_period_id");
        Long bellPeriodId = rs.wasNull() ? null : bp;
        long bs = rs.getLong("bell_schedule_id");
        Long bellScheduleId = rs.wasNull() ? null : bs;
        return new SectionSlot(
                rs.getLong("section_id"),
                rs.getLong("school_year_id"),
                rs.getObject("year_starts_on", LocalDate.class),
                rs.getObject("year_ends_on", LocalDate.class),
                termId,
                rs.getObject("term_starts_on", LocalDate.class),
                rs.getObject("term_ends_on", LocalDate.class),
                rs.getLong("effective_school_id"),
                rs.getString("effective_school_name"),
                rs.getString("course_code"),
                rs.getString("course_title"),
                rs.getString("section_number"),
                bellPeriodId,
                bellScheduleId,
                rs.getString("period_code"),
                rs.getObject("starts_at", LocalTime.class),
                rs.getObject("ends_at", LocalTime.class),
                rs.getString("rotation_day_code"),
                seatStart,
                seatEnd);
    }
}
