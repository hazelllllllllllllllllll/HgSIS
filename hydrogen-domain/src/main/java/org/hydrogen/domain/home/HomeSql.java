package org.hydrogen.domain.home;

import java.time.LocalDate;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import javax.sql.DataSource;
import org.hydrogen.domain.home.HomeReach.PermissionScope;
import org.hydrogen.domain.roles.StudentScopeService.ScopeFilter;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * The SQL Home shares. One definition of "this section meets today" serves Teacher Now, Staff Today and the
 * unsubmitted-attendance rule, so the three can never disagree about which classes are on.
 *
 * <p>A section meets today when it is active in the current school year, its term (if any) covers today, the building
 * where it physically meets ({@code COALESCE(s.host_school_id, s.school_id)}) is in session today, and its rotation
 * code (if any) matches today's rotation day (from {@code rotation_days.day_code}, falling back to
 * {@code calendar_days.rotation}). The school is in session when its calendar entry for the date (the school's own,
 * else the district's) is instructional, half day or Count Day; with no entry, on a weekday. A rotation day row can
 * also close the day ({@code in_session = 0}) or switch the bell schedule; the section's period is then found by code
 * in the schedule in force. A section with no bell period meets all day.
 */
final class HomeSql {

    /** Named parameters every query built here uses: {@code today}, {@code weekday}, {@code sy}. */
    static final String DAY_INFO_CTE = """
            WITH day_info AS (
                SELECT sch.id AS school_id,
                       COALESCE(cds.day_type, cdd.day_type) AS day_type,
                       rd.in_session AS rd_in_session,
                       COALESCE(rd.day_code,
                                cds.rotation COLLATE Latin1_General_100_CI_AS,
                                cdd.rotation COLLATE Latin1_General_100_CI_AS) AS day_code,
                       rd.bell_schedule_id AS override_schedule_id
                FROM dbo.schools sch
                LEFT JOIN dbo.calendar_days cds ON cds.school_year_id = :sy AND cds.school_id = sch.id AND cds.calendar_date = :today
                LEFT JOIN dbo.calendar_days cdd ON cdd.school_year_id = :sy AND cdd.school_id IS NULL AND cdd.calendar_date = :today
                LEFT JOIN dbo.rotation_days rd ON rd.school_id = sch.id AND rd.calendar_date = :today
            )""";

    /** The FROM/WHERE shared by every "sections that meet today" query; callers add their own AND clauses. */
    static final String MEETS_TODAY_FROM = """
            FROM dbo.sections s
            JOIN dbo.courses c ON c.id = s.course_id
            JOIN day_info di ON di.school_id = COALESCE(s.host_school_id, s.school_id)
            LEFT JOIN dbo.terms t ON t.id = s.term_id
            LEFT JOIN dbo.bell_periods bp0 ON bp0.id = s.bell_period_id
            LEFT JOIN dbo.bell_periods bp ON bp.bell_schedule_id = COALESCE(di.override_schedule_id, bp0.bell_schedule_id)
                                         AND bp.code = bp0.code
            WHERE s.active = 1
              AND s.school_year_id = :sy
              AND (s.term_id IS NULL OR (t.starts_on <= :today AND t.ends_on >= :today))
              AND (CASE WHEN di.day_type IS NULL THEN :weekday
                        WHEN di.day_type IN (N'instructional', N'half_day', N'count_day') THEN 1 ELSE 0 END) = 1
              AND (di.rd_in_session IS NULL OR di.rd_in_session = 1)
              AND (s.rotation_day_code IS NULL OR s.rotation_day_code = di.day_code)
              AND (s.bell_period_id IS NULL OR bp.id IS NOT NULL)""";

    /** The person teaches the section today (active, in-date section_teachers row) at a school their own-classes role covers. */
    static String teacherPredicate(HomeReach reach) {
        return teacherPredicate(reach.teacherScope(), "teacherSchools");
    }

    /** The person teaches the section today at a school within {@code scope}, binding school IDs under {@code paramName}. */
    static String teacherPredicate(PermissionScope scope, String paramName) {
        String where = scope.districtWide()
                ? "1 = 1"
                : "(s.school_id IN (:" + paramName + ") OR s.host_school_id IN (:" + paramName + "))";
        return """
                EXISTS (SELECT 1 FROM dbo.section_teachers st
                        WHERE st.section_id = s.id AND st.user_id = :userId AND st.active = 1
                          AND (st.starts_on IS NULL OR st.starts_on <= :today)
                          AND (st.ends_on IS NULL OR st.ends_on >= :today))
                AND\s""" + where;
    }

    /** The section is offered or hosted at a school the person's office roles cover. */
    static String officeSectionPredicate(HomeReach reach) {
        return officeSectionPredicate(reach.officeScope(), "officeSchools");
    }

    /** The section is offered or hosted at a school within {@code scope}, binding school IDs under {@code paramName}. */
    static String officeSectionPredicate(PermissionScope scope, String paramName) {
        return scope.districtWide()
                ? "1 = 1"
                : "(s.school_id IN (:" + paramName + ") OR s.host_school_id IN (:" + paramName + "))";
    }

    /** Active, in-date teacher assignments exist for the section. */
    static final String HAS_TEACHER = """
            EXISTS (SELECT 1 FROM dbo.section_teachers st
                    WHERE st.section_id = s.id AND st.active = 1
                      AND (st.starts_on IS NULL OR st.starts_on <= :today)
                      AND (st.ends_on IS NULL OR st.ends_on >= :today))""";

    private HomeSql() {}

    /** Parameters for one call: the day, the person and the schools of their reach. Never empty IN lists. */
    static Map<String, Object> params(HomeReach reach, long schoolYearId, LocalDate today) {
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("today", today);
        params.put("weekday", today.getDayOfWeek().getValue() <= 5 ? 1 : 0);
        params.put("sy", schoolYearId);
        params.put("userId", reach.userId());
        params.put("officeSchools", idsOrNone(reach.officeSchoolIds()));
        params.put("teacherSchools", idsOrNone(reach.teacherSchoolIds()));
        return params;
    }

    /** SQL Server rejects {@code IN ()}; -1 is no school. */
    static List<Long> idsOrNone(java.util.Collection<Long> ids) {
        return ids.isEmpty() ? List.of(-1L) : List.copyOf(ids);
    }

    /** The current school year's id, or -1 when none is current (so nothing meets and nothing is counted). */
    static long currentSchoolYear(DataSource ds) {
        return JdbcClient.create(ds).sql("SELECT id FROM dbo.school_years WHERE is_current = 1")
                .query(Long.class).optional().orElse(-1L);
    }

    /**
     * Rewrites a {@code StudentScopeService} filter's positional {@code ?} placeholders to named ones and adds its
     * parameters to {@code params}, so it can sit in a query that uses named parameters. The filter text never
     * contains a literal question mark.
     */
    static String named(ScopeFilter filter, Map<String, Object> params) {
        StringBuilder sql = new StringBuilder();
        int next = 0;
        for (char ch : filter.sql().toCharArray()) {
            if (ch == '?') {
                String name = "sf" + next;
                sql.append(':').append(name);
                params.put(name, filter.params().get(next));
                next++;
            } else {
                sql.append(ch);
            }
        }
        return sql.toString();
    }

    /** {@code JdbcClient} statement with the map bound by name. */
    static JdbcClient.StatementSpec bind(JdbcClient jdbc, String sql, Map<String, Object> params) {
        JdbcClient.StatementSpec spec = jdbc.sql(sql);
        for (var entry : params.entrySet()) {
            spec = spec.param(entry.getKey(), entry.getValue());
        }
        return spec;
    }

    static List<Long> copyIds(java.util.Collection<Long> ids) {
        return new ArrayList<>(ids);
    }

    static LocalTime time(java.sql.Time value) {
        return value == null ? null : value.toLocalTime();
    }
}
