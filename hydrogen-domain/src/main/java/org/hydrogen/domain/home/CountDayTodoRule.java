package org.hydrogen.domain.home;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import javax.sql.DataSource;
import org.hydrogen.domain.home.BuiltInTodoRules.Finding;
import org.hydrogen.domain.home.BuiltInTodoRules.Rule;
import org.hydrogen.spi.StateCompliancePack;
import org.hydrogen.spi.attendance.CountDayReport;
import org.hydrogen.state.mi.StateCompliancePackRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Rule nine: the state's Count Day eligibility audit, run over the students the person may see, and reduced to one
 * line per school: how many students still need attention before the state's deadlines.
 *
 * <p>Only runs while it can matter: from Count Day itself until {@link #WINDOW_DAYS} days after (the longest return
 * window), because the audit loads a year of attendance and the Home page has a 150 ms budget. The state's pack is
 * found by {@code (hydrogen.state-code, school year start)} in a registry built once; no pack for that state and year
 * (or a registry that failed to build) simply means no Count Day line, never an error on Home.
 */
final class CountDayTodoRule {

    static final Rule RULE = new Rule("count_day_eligibility_audit", "Count Day eligibility",
            "Students whose Count Day attendance is not yet settled for state funding.", TodoSeverity.CRITICAL,
            "/attendance/count-day");

    /** Statuses of {@link CountDayReport.Status} that need someone to act. */
    static final List<String> FLAGGED = List.of(CountDayReport.Status.NEEDS_PRIOR_ATTENDANCE,
            CountDayReport.Status.UNMARKED, CountDayReport.Status.NOT_COUNTED, CountDayReport.Status.PARTIAL_FTE);

    /** Days after Count Day the line stays on Home: the state's 30-day return window plus a few days to finish. */
    static final int WINDOW_DAYS = 35;

    private static final Logger log = LoggerFactory.getLogger(CountDayTodoRule.class);

    private final StateCompliancePackRegistry registry;
    private final String stateCode;

    CountDayTodoRule(StateCompliancePackRegistry registry, String stateCode) {
        this.registry = registry;
        this.stateCode = stateCode;
    }

    List<Finding> evaluate(DataSource ds, HomeReach reach, long schoolYear, LocalDate today, List<Long> reachSchoolIds) {
        if (registry == null || reachSchoolIds.isEmpty()) {
            return List.of();
        }
        JdbcClient jdbc = JdbcClient.create(ds);
        Optional<LocalDate> yearStart = jdbc.sql("SELECT starts_on FROM dbo.school_years WHERE id = ?").param(schoolYear)
                .query((rs, n) -> rs.getDate(1).toLocalDate()).optional();
        if (yearStart.isEmpty()) {
            return List.of();
        }
        Optional<LocalDate> countDay = countDay(jdbc, schoolYear, today, reachSchoolIds);
        if (countDay.isEmpty()) {
            return List.of();
        }
        Optional<StateCompliancePack> pack = registry.find(stateCode, yearStart.get().getYear());
        if (pack.isEmpty()) {
            log.debug("No {} compliance pack for school year starting {}; Count Day line skipped", stateCode,
                    yearStart.get().getYear());
            return List.of();
        }
        var input = new CountDayInputLoader(ds).load(countDay.get(), today, schoolYear, yearStart.get(), reachSchoolIds,
                reach.studentFilter(), reach.officeDistrictWide() && reach.studentFilter().isUnrestricted());
        CountDayReport report = pack.get().countDayAuditor().audit(input);

        Map<Long, int[]> bySchool = new LinkedHashMap<>(); // school -> {flagged, critical}
        Map<Long, Map<String, Integer>> byStatus = new LinkedHashMap<>();
        java.util.Set<Long> reachSet = new java.util.HashSet<>(reachSchoolIds);
        java.util.Set<String> seen = new java.util.HashSet<>();
        for (CountDayReport.Row row : report.rows()) {
            if (!FLAGGED.contains(row.status()) || !reachSet.contains(row.schoolId())
                    || !seen.add(row.schoolId() + "|" + row.studentId())) {
                continue; // a student with two enrollments at one school is one student
            }
            int[] counts = bySchool.computeIfAbsent(row.schoolId(), k -> new int[2]);
            counts[0]++;
            if (CountDayReport.Status.NEEDS_PRIOR_ATTENDANCE.equals(row.status())
                    || CountDayReport.Status.UNMARKED.equals(row.status())) {
                counts[1]++;
            }
            byStatus.computeIfAbsent(row.schoolId(), k -> new LinkedHashMap<>()).merge(row.status(), 1, Integer::sum);
        }
        return findings(reach, countDay.get(), bySchool, byStatus);
    }

    private List<Finding> findings(HomeReach reach, LocalDate countDay, Map<Long, int[]> bySchool,
            Map<Long, Map<String, Integer>> byStatus) {
        String suffix = ":" + countDay;
        List<Finding> findings = new ArrayList<>();
        if (reach.officeDistrictWide()) {
            int total = bySchool.values().stream().mapToInt(c -> c[0]).sum();
            if (total > 0) {
                Map<String, Integer> merged = new LinkedHashMap<>();
                byStatus.values().forEach(m -> m.forEach((k, v) -> merged.merge(k, v, Integer::sum)));
                boolean critical = bySchool.values().stream().anyMatch(c -> c[1] > 0);
                findings.add(new Finding(RULE, null, "district", total, RULE.href(), suffix, detail(merged),
                        critical ? TodoSeverity.CRITICAL : TodoSeverity.WARNING));
            }
            return findings;
        }
        bySchool.entrySet().stream().sorted(Map.Entry.comparingByKey()).forEach(e -> {
            if (e.getValue()[0] > 0) {
                findings.add(new Finding(RULE, e.getKey(), "s" + e.getKey(), e.getValue()[0], RULE.href(), suffix,
                        detail(byStatus.get(e.getKey())), e.getValue()[1] > 0 ? TodoSeverity.CRITICAL : TodoSeverity.WARNING));
            }
        });
        return findings;
    }

    private static String detail(Map<String, Integer> statuses) {
        List<String> parts = new ArrayList<>();
        add(parts, statuses, CountDayReport.Status.NEEDS_PRIOR_ATTENDANCE, "need prior attendance");
        add(parts, statuses, CountDayReport.Status.UNMARKED, "unmarked on Count Day");
        add(parts, statuses, CountDayReport.Status.NOT_COUNTED, "not counted");
        add(parts, statuses, CountDayReport.Status.PARTIAL_FTE, "counted for part of their FTE");
        return String.join(", ", parts);
    }

    private static void add(List<String> parts, Map<String, Integer> statuses, String status, String words) {
        Integer count = statuses.get(status);
        if (count != null && count > 0) {
            parts.add(count + " " + words);
        }
    }

    /**
     * The latest Count Day on or before today that is still within {@link #WINDOW_DAYS}: a {@code count_day} entry on
     * the school calendar (district-wide or at a school of the person's reach), or a date in the school year's
     * {@code state_fields_json} under {@code count_day_fall_on} / {@code count_day_spring_on}.
     */
    private static Optional<LocalDate> countDay(JdbcClient jdbc, long schoolYear, LocalDate today, List<Long> schoolIds) {
        List<java.sql.Date> dates = new ArrayList<>(jdbc.sql("""
                        SELECT cd.calendar_date FROM dbo.calendar_days cd
                        WHERE cd.school_year_id = :sy AND cd.day_type = N'count_day'
                          AND cd.calendar_date <= :today AND cd.calendar_date >= :earliest
                          AND (cd.school_id IS NULL OR cd.school_id IN (:schools))""")
                .param("sy", schoolYear).param("today", today).param("earliest", today.minusDays(WINDOW_DAYS))
                .param("schools", schoolIds)
                .query(java.sql.Date.class).list());
        for (String key : List.of("$.count_day_fall_on", "$.count_day_spring_on")) {
            dates.addAll(jdbc.sql("SELECT TRY_CAST(JSON_VALUE(state_fields_json, ?) AS DATE) FROM dbo.school_years WHERE id = ?")
                    .param(key).param(schoolYear)
                    .query((rs, n) -> rs.getDate(1)).list());
        }
        return dates.stream().filter(d -> d != null).map(java.sql.Date::toLocalDate)
                .filter(d -> !d.isAfter(today) && !d.isBefore(today.minusDays(WINDOW_DAYS)))
                .max(LocalDate::compareTo);
    }
}
