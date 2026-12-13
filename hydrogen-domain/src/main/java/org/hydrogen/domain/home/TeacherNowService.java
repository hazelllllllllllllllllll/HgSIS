package org.hydrogen.domain.home;

import java.sql.Time;
import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import javax.sql.DataSource;
import org.hydrogen.domain.home.TeacherNow.Slot;
import org.hydrogen.domain.home.TeacherNow.SlotState;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * Teacher Now: today's classes for one teacher, from one query (sections that meet today, their teachers' in-date
 * rows, their periods, the roster head count and whether attendance was submitted). The submission check is a
 * lookup on {@code uq_attendance_submissions (section_id, attendance_date)}, never a scan of marks.
 *
 * <p>Only sections the person teaches today, at schools their own-classes role covers, appear: an assignment that
 * ended yesterday, or a teacher row dated in the future, gives nothing.
 */
@Component
public class TeacherNowService {

    private final HomeReachService reaches;
    private final Clock clock;

    @Autowired
    public TeacherNowService(
            HomeReachService reaches,
            @Value("${hydrogen.district-time-zone:America/Detroit}") String timeZone) {
        this(reaches, Clock.system(ZoneId.of(timeZone)));
    }

    public TeacherNowService(HomeReachService reaches, Clock clock) {
        this.reaches = Objects.requireNonNull(reaches, "reaches");
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    /** The card for {@code userId}, or null when they hold no own-classes role (so Home shows no Teacher Now). */
    public TeacherNow forUser(DataSource ds, long userId) {
        return forReach(ds, reaches.reachOf(ds, userId));
    }

    /** The card using a precomputed {@link HomeReach}, avoiding redundant role/scope queries. */
    public TeacherNow forReach(DataSource ds, HomeReach reach) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(reach, "reach");
        return reach.hasTeaching() ? compute(ds, reach) : null;
    }

    TeacherNow compute(DataSource ds, HomeReach reach) {
        LocalDate today = LocalDate.now(clock);
        LocalTime now = LocalTime.now(clock);
        long schoolYear = HomeSql.currentSchoolYear(ds);
        Map<String, Object> params = HomeSql.params(reach, schoolYear, today);
        String sql = HomeSql.DAY_INFO_CTE + """

                SELECT s.id AS section_id, c.title AS course_title, s.section_number, s.room, s.takes_attendance,
                       bp.code AS period_code, bp.name AS period_name, bp.starts_at, bp.ends_at, bp.sort_order,
                       di.day_code, di.day_type,
                       (SELECT COUNT(*) FROM dbo.student_schedules ss
                         WHERE ss.section_id = s.id AND ss.status = N'active' AND ss.start_date <= :today
                           AND (ss.end_date IS NULL OR ss.end_date >= :today)) AS roster_count,
                       CASE WHEN EXISTS (SELECT 1 FROM dbo.attendance_submissions a
                                         WHERE a.section_id = s.id AND a.attendance_date = :today)
                            THEN 1 ELSE 0 END AS submitted
                """ + HomeSql.MEETS_TODAY_FROM + "\n  AND " + HomeSql.teacherPredicate(reach);
        List<Row> rows = HomeSql.bind(JdbcClient.create(ds), sql, params)
                .query((rs, n) -> {
                    Time starts = rs.getTime("starts_at");
                    Time ends = rs.getTime("ends_at");
                    return new Row(rs.getLong("section_id"), rs.getString("course_title"), rs.getString("section_number"),
                            rs.getString("room"), rs.getBoolean("takes_attendance"), rs.getString("period_code"),
                            rs.getString("period_name"), starts == null ? null : starts.toLocalTime(),
                            ends == null ? null : ends.toLocalTime(), rs.getInt("sort_order"), rs.getString("day_code"),
                            rs.getString("day_type"), rs.getInt("roster_count"), rs.getInt("submitted") == 1);
                })
                .list();
        // A section can be listed twice if a teacher holds two assignments on it; one slot per section.
        List<Row> ordered = rows.stream()
                .collect(java.util.stream.Collectors.toMap(Row::sectionId, r -> r, (a, b) -> a, java.util.LinkedHashMap::new))
                .values().stream()
                .sorted(Comparator
                        .comparing((Row r) -> r.startsAt() == null ? LocalTime.MAX : r.startsAt())
                        .thenComparingInt(Row::sortOrder)
                        .thenComparingLong(Row::sectionId))
                .toList();
        return build(today, now, ordered);
    }

    private static TeacherNow build(LocalDate today, LocalTime now, List<Row> rows) {
        if (rows.isEmpty()) {
            return new TeacherNow(today, now, TeacherNow.State.NO_CLASSES_TODAY, "", List.of());
        }
        LocalTime nextStart = null; // classes that start together are all "next"
        for (Row row : rows) {
            if (row.startsAt() != null && row.startsAt().isAfter(now)) {
                nextStart = row.startsAt();
                break;
            }
        }
        List<Slot> slots = new ArrayList<>();
        boolean anyNow = false;
        boolean anyTimed = false;
        boolean allDone = true;
        for (Row row : rows) {
            SlotState state;
            if (row.startsAt() == null || row.endsAt() == null) {
                state = SlotState.ALL_DAY;
            } else {
                anyTimed = true;
                if (!now.isBefore(row.endsAt())) {
                    state = SlotState.DONE;
                } else if (!now.isBefore(row.startsAt())) {
                    state = SlotState.NOW;
                    anyNow = true;
                } else {
                    state = row.startsAt().equals(nextStart) ? SlotState.NEXT : SlotState.LATER;
                }
                if (state != SlotState.DONE) {
                    allDone = false;
                }
            }
            slots.add(new Slot(row.sectionId(), row.course(), row.sectionNumber(), row.room(), row.periodCode(),
                    row.periodName(), row.startsAt(), row.endsAt(), state, row.roster(), row.takesAttendance(),
                    row.submitted(), row.takesAttendance() ? "/attendance/sections/" + row.sectionId() : null));
        }
        TeacherNow.State state;
        if (anyNow) {
            state = TeacherNow.State.IN_CLASS;
        } else if (!anyTimed) {
            state = TeacherNow.State.IN_CLASS; // only all-day classes: the day is the class
        } else if (allDone) {
            state = TeacherNow.State.AFTER_SCHOOL;
        } else if (slots.stream().anyMatch(s -> s.state() == SlotState.DONE)) {
            state = TeacherNow.State.BETWEEN_CLASSES;
        } else {
            state = TeacherNow.State.BEFORE_SCHOOL;
        }
        return new TeacherNow(today, now, state, dayLabel(rows.getFirst()), slots);
    }

    private static String dayLabel(Row row) {
        List<String> parts = new ArrayList<>();
        if (row.dayCode() != null && !row.dayCode().isBlank()) {
            parts.add("Day " + row.dayCode());
        }
        if ("count_day".equals(row.dayType())) {
            parts.add("Count Day");
        } else if ("half_day".equals(row.dayType())) {
            parts.add("Half day");
        }
        return String.join(" · ", parts);
    }

    private record Row(long sectionId, String course, String sectionNumber, String room, boolean takesAttendance,
            String periodCode, String periodName, LocalTime startsAt, LocalTime endsAt, int sortOrder, String dayCode,
            String dayType, int roster, boolean submitted) {}
}
