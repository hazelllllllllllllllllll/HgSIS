package org.hydrogen.domain.scheduling;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import javax.sql.DataSource;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Checks whether assigning a student to a candidate section conflicts with any of the student's active
 * scheduled classes — enforcing both period clock-time overlap on compatible rotation days and cross-campus
 * travel buffers across different physical buildings ({@code COALESCE(host_school_id, school_id)}).
 */
public final class ScheduleConflictChecker {

    private static final Set<Character> WEEKDAY_LETTERS = Set.of('M', 'T', 'W', 'R', 'F');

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
            String periodCode,
            LocalTime startsAt,
            LocalTime endsAt,
            String rotationDayCode,
            LocalDate seatStartDate,
            LocalDate seatEndDate) {}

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

        List<SectionSlot> existing = loadExistingActiveSlots(jdbc, studentId, ignoreScheduleId);
        List<ScheduleConflict> conflicts = new ArrayList<>();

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
            if (!rotationDaysOverlap(candidate.rotationDayCode(), other.rotationDayCode())) {
                continue;
            }

            // 1. Direct clock-time overlap: starts_at < other.ends_at && other.starts_at < ends_at
            if (candidate.startsAt().isBefore(other.endsAt()) && other.startsAt().isBefore(candidate.endsAt())) {
                String dayLabel = other.rotationDayCode() == null || other.rotationDayCode().isBlank()
                        ? "Daily"
                        : "Day " + other.rotationDayCode();
                String msg = "Schedule conflict with " + other.courseCode() + " §" + other.sectionNumber()
                        + " (" + other.periodCode() + " " + other.startsAt() + "–" + other.endsAt() + ", " + dayLabel + ").";
                conflicts.add(new ScheduleConflict(
                        ScheduleConflict.Kind.TIME_OVERLAP,
                        other.sectionId(),
                        other.courseCode(),
                        other.courseTitle(),
                        other.sectionNumber(),
                        msg));
                continue;
            }

            // 2. Cross-campus travel buffer when the two sections meet in different physical buildings
            if (candidate.effectiveSchoolId() != other.effectiveSchoolId()) {
                long fromSchoolId;
                String fromSchoolName;
                long toSchoolId;
                String toSchoolName;
                long gapMinutes;

                if (!other.endsAt().isAfter(candidate.startsAt())) {
                    fromSchoolId = other.effectiveSchoolId();
                    fromSchoolName = other.effectiveSchoolName();
                    toSchoolId = candidate.effectiveSchoolId();
                    toSchoolName = candidate.effectiveSchoolName();
                    gapMinutes = Duration.between(other.endsAt(), candidate.startsAt()).toMinutes();
                } else {
                    fromSchoolId = candidate.effectiveSchoolId();
                    fromSchoolName = candidate.effectiveSchoolName();
                    toSchoolId = other.effectiveSchoolId();
                    toSchoolName = other.effectiveSchoolName();
                    gapMinutes = Duration.between(candidate.endsAt(), other.startsAt()).toMinutes();
                }

                int requiredBuffer = resolveTravelBufferMinutes(jdbc, fromSchoolId, toSchoolId);
                if (requiredBuffer > 0 && gapMinutes < requiredBuffer) {
                    String msg = "Cross-campus travel conflict with " + other.courseCode() + " §" + other.sectionNumber()
                            + ": travel between " + fromSchoolName + " and " + toSchoolName
                            + " requires " + requiredBuffer + " minutes, but only " + gapMinutes + " minutes are available.";
                    conflicts.add(new ScheduleConflict(
                            ScheduleConflict.Kind.TRAVEL_BUFFER,
                            other.sectionId(),
                            other.courseCode(),
                            other.courseTitle(),
                            other.sectionNumber(),
                            msg));
                }
            }
        }
        return List.copyOf(conflicts);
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

    /**
     * Rotation-day compatibility: {@code NULL} (daily) conflicts with any day; {@code 'A'} conflicts with
     * {@code 'A'} or {@code NULL}, NOT {@code 'B'}. Multi-letter weekday patterns ({@code MWF} vs {@code TR})
     * conflict only if they share a weekday, while rotating codes ({@code A}/{@code B}) overlap weekday sets.
     */
    public static boolean rotationDaysOverlap(String codeA, String codeB) {
        String a = normalizeDayCode(codeA);
        String b = normalizeDayCode(codeB);
        if (a == null || b == null) {
            return true;
        }
        if (a.equals(b)) {
            return true;
        }
        boolean aWeekdays = isPureWeekdayPattern(a);
        boolean bWeekdays = isPureWeekdayPattern(b);
        if (aWeekdays && bWeekdays) {
            Set<Character> chars = new HashSet<>();
            for (int i = 0; i < a.length(); i++) {
                chars.add(a.charAt(i));
            }
            for (int i = 0; i < b.length(); i++) {
                if (chars.contains(b.charAt(i))) {
                    return true;
                }
            }
            return false;
        }
        if (aWeekdays != bWeekdays) {
            // Rotating days (A/B) land across all weekdays, so they overlap fixed weekday patterns (MWF/TR).
            return true;
        }
        return false;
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

    private static boolean dateRangesOverlap(SectionSlot a, SectionSlot b) {
        // Different non-overlapping school years cannot conflict.
        if (a.schoolYearId() != b.schoolYearId()
                && (a.yearEndsOn().isBefore(b.yearStartsOn()) || b.yearEndsOn().isBefore(a.yearStartsOn()))) {
            return false;
        }
        // Raw seat start/end range check
        if (!rangesOverlap(a.seatStartDate(), a.seatEndDate(), b.seatStartDate(), b.seatEndDate())) {
            return false;
        }
        // Term-bounded date range check when either section is scoped to a term
        LocalDate aStart = a.termStartsOn() != null && a.termStartsOn().isAfter(a.seatStartDate())
                ? a.termStartsOn()
                : a.seatStartDate();
        LocalDate aEnd = minDate(a.seatEndDate(), a.termEndsOn());
        if (aEnd != null && aEnd.isBefore(aStart)) {
            return false;
        }

        LocalDate bStart = b.termStartsOn() != null && b.termStartsOn().isAfter(b.seatStartDate())
                ? b.termStartsOn()
                : b.seatStartDate();
        LocalDate bEnd = minDate(b.seatEndDate(), b.termEndsOn());
        if (bEnd != null && bEnd.isBefore(bStart)) {
            return false;
        }

        return rangesOverlap(aStart, aEnd, bStart, bEnd);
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

    private static Optional<SectionSlot> loadCandidateSlot(
            JdbcClient jdbc, long sectionId, LocalDate startDate, LocalDate endDate) {
        return jdbc.sql("""
                SELECT s.id AS section_id, s.school_year_id, sy.starts_on AS year_starts_on, sy.ends_on AS year_ends_on,
                       s.term_id, t.starts_on AS term_starts_on, t.ends_on AS term_ends_on,
                       COALESCE(s.host_school_id, s.school_id) AS effective_school_id,
                       COALESCE(hsc.name, sc.name) AS effective_school_name,
                       c.course_code, c.title AS course_title, s.section_number,
                       s.bell_period_id, bp.code AS period_code, bp.starts_at, bp.ends_at,
                       s.rotation_day_code
                FROM dbo.sections s
                JOIN dbo.school_years sy ON sy.id = s.school_year_id
                JOIN dbo.schools sc ON sc.id = s.school_id
                JOIN dbo.courses c ON c.id = s.course_id
                LEFT JOIN dbo.schools hsc ON hsc.id = s.host_school_id
                LEFT JOIN dbo.terms t ON t.id = s.term_id
                LEFT JOIN dbo.bell_periods bp ON bp.id = s.bell_period_id
                WHERE s.id = ?
                """)
                .param(sectionId)
                .query((rs, n) -> mapSlot(rs, startDate, endDate))
                .optional();
    }

    private static List<SectionSlot> loadExistingActiveSlots(JdbcClient jdbc, long studentId, Long ignoreScheduleId) {
        return jdbc.sql("""
                SELECT s.id AS section_id, s.school_year_id, sy.starts_on AS year_starts_on, sy.ends_on AS year_ends_on,
                       s.term_id, t.starts_on AS term_starts_on, t.ends_on AS term_ends_on,
                       COALESCE(s.host_school_id, s.school_id) AS effective_school_id,
                       COALESCE(hsc.name, sc.name) AS effective_school_name,
                       c.course_code, c.title AS course_title, s.section_number,
                       s.bell_period_id, bp.code AS period_code, bp.starts_at, bp.ends_at,
                       s.rotation_day_code,
                       ss.start_date AS seat_start_date, ss.end_date AS seat_end_date
                FROM dbo.student_schedules ss
                JOIN dbo.sections s ON s.id = ss.section_id
                JOIN dbo.school_years sy ON sy.id = s.school_year_id
                JOIN dbo.schools sc ON sc.id = s.school_id
                JOIN dbo.courses c ON c.id = s.course_id
                LEFT JOIN dbo.schools hsc ON hsc.id = s.host_school_id
                LEFT JOIN dbo.terms t ON t.id = s.term_id
                LEFT JOIN dbo.bell_periods bp ON bp.id = s.bell_period_id
                WHERE ss.student_id = ?
                  AND ss.status = N'active'
                  AND ss.id <> ?
                """)
                .params(studentId, ignoreScheduleId == null ? 0L : ignoreScheduleId)
                .query((rs, n) -> mapSlot(
                        rs,
                        rs.getObject("seat_start_date", LocalDate.class),
                        rs.getObject("seat_end_date", LocalDate.class)))
                .list();
    }

    private static SectionSlot mapSlot(ResultSet rs, LocalDate seatStart, LocalDate seatEnd) throws SQLException {
        long term = rs.getLong("term_id");
        Long termId = rs.wasNull() ? null : term;
        long bp = rs.getLong("bell_period_id");
        Long bellPeriodId = rs.wasNull() ? null : bp;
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
                rs.getString("period_code"),
                rs.getObject("starts_at", LocalTime.class),
                rs.getObject("ends_at", LocalTime.class),
                rs.getString("rotation_day_code"),
                seatStart,
                seatEnd);
    }
}
