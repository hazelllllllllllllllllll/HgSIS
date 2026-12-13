package org.hydrogen.domain.home;

import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import javax.sql.DataSource;
import org.hydrogen.domain.home.StaffToday.UnsubmittedRoster;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * Staff Today: the day's attendance and records pulse for someone whose role covers whole schools. Every figure is
 * scoped to the schools of the person's office assignments (all schools for a district-wide role) and, for students,
 * to {@code StudentScopeService}'s filter; another school's numbers are never read.
 */
@Component
public class StaffTodayService {

    /** The most unsubmitted classes Home lists by name; the rest are counted. */
    public static final int LIST_LIMIT = 12;

    private final HomeReachService reaches;
    private final Clock clock;

    @Autowired
    public StaffTodayService(HomeReachService reaches) {
        this(reaches, Clock.systemDefaultZone());
    }

    public StaffTodayService(HomeReachService reaches, Clock clock) {
        this.reaches = Objects.requireNonNull(reaches, "reaches");
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    /** The pulse for {@code userId}, or null when they hold no office-reach role (so Home shows no Staff Today). */
    public StaffToday forUser(DataSource ds, long userId) {
        HomeReach reach = reaches.reachOf(ds, userId);
        return reach.hasOffice() ? compute(ds, reach) : null;
    }

    StaffToday compute(DataSource ds, HomeReach reach) {
        LocalDate today = LocalDate.now(clock);
        LocalTime now = LocalTime.now(clock);
        long schoolYear = HomeSql.currentSchoolYear(ds);
        JdbcClient jdbc = JdbcClient.create(ds);
        BuiltInTodoRules rules = new BuiltInTodoRules(ds, reach, schoolYear, today, now);

        List<String> schools = reach.officeDistrictWide()
                ? List.of()
                : HomeSql.bind(jdbc, "SELECT name FROM dbo.schools WHERE id IN (:ids) ORDER BY name",
                        Map.of("ids", HomeSql.idsOrNone(reach.officeSchoolIds()))).query(String.class).list();

        Map<String, Object> p = new LinkedHashMap<>(HomeSql.params(reach, schoolYear, today));
        p.put("officeAll", reach.officeDistrictWide() ? 1 : 0);
        p.put("nowTime", now.withNano(0).toString());
        p.put("dailyDue", BuiltInTodoRules.DAILY_ATTENDANCE_DUE.toString());

        int[] totals = HomeSql.bind(jdbc, String.join("\n",
                HomeSql.DAY_INFO_CTE,
                "SELECT COUNT(*) AS expected, COALESCE(SUM(x.submitted), 0) AS submitted FROM (",
                "  SELECT DISTINCT s.id AS sid,",
                "         CASE WHEN EXISTS (SELECT 1 FROM dbo.attendance_submissions a",
                "                           WHERE a.section_id = s.id AND a.attendance_date = :today) THEN 1 ELSE 0 END AS submitted",
                HomeSql.MEETS_TODAY_FROM,
                "    AND s.takes_attendance = 1 AND " + HomeSql.officeSectionPredicate(reach),
                ") x"), p)
                .query((rs, n) -> new int[] {rs.getInt("expected"), rs.getInt("submitted")}).single();

        List<UnsubmittedRoster> unsubmitted = new ArrayList<>(HomeSql.bind(jdbc, String.join("\n",
                HomeSql.DAY_INFO_CTE,
                "SELECT s.id AS sid, c.title, s.section_number, MIN(bp.code) AS period_code,",
                "       MIN(COALESCE(bp.starts_at, CAST('23:59:59' AS TIME(0)))) AS first_start,",
                "       (SELECT STRING_AGG(u.display_name, N', ') WITHIN GROUP (ORDER BY u.display_name)",
                "          FROM dbo.section_teachers st JOIN dbo.users u ON u.id = st.user_id",
                "         WHERE st.section_id = s.id AND st.active = 1",
                "           AND (st.starts_on IS NULL OR st.starts_on <= :today)",
                "           AND (st.ends_on IS NULL OR st.ends_on >= :today)) AS teachers",
                HomeSql.MEETS_TODAY_FROM,
                "  AND s.takes_attendance = 1 AND " + HomeSql.officeSectionPredicate(reach),
                "  AND NOT EXISTS (SELECT 1 FROM dbo.attendance_submissions sub",
                "                  WHERE sub.section_id = s.id AND sub.attendance_date = :today)",
                "  AND ((s.bell_period_id IS NULL AND CAST(:nowTime AS TIME(0)) >= CAST(:dailyDue AS TIME(0)))",
                "       OR (bp.starts_at IS NOT NULL AND bp.starts_at <= CAST(:nowTime AS TIME(0))))",
                "GROUP BY s.id, c.title, s.section_number",
                "ORDER BY first_start, s.id"), p)
                .query((rs, n) -> new UnsubmittedRoster(rs.getLong("sid"), rs.getString("title"),
                        rs.getString("section_number"), rs.getString("period_code"),
                        rs.getString("teachers") == null ? "No teacher assigned" : rs.getString("teachers"),
                        "/attendance/sections/" + rs.getLong("sid")))
                .list());
        int unsubmittedTotal = unsubmitted.size();
        if (unsubmitted.size() > LIST_LIMIT) {
            unsubmitted = unsubmitted.subList(0, LIST_LIMIT);
        }
        Integer percent = totals[0] == 0 ? null : Math.round(100f * totals[1] / totals[0]);
        return new StaffToday(today, reach.officeDistrictWide(), schools, sum(rules.enrolledStudents()), totals[0],
                totals[1], percent, unsubmitted, unsubmittedTotal, sum(rules.pendingExcuses()),
                sum(rules.unexcusedToday()), sum(rules.missingStateIds()));
    }

    private static long sum(Map<Long, Long> bySchool) {
        return bySchool.values().stream().mapToLong(Long::longValue).sum();
    }
}
