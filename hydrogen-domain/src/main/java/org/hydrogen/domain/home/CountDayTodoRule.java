package org.hydrogen.domain.home;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import javax.sql.DataSource;
import org.hydrogen.domain.home.BuiltInTodoRules.Finding;
import org.hydrogen.domain.home.BuiltInTodoRules.Rule;
import org.hydrogen.domain.home.HomeReach.PermissionScope;
import org.hydrogen.spi.StateCompliancePack;
import org.hydrogen.spi.attendance.CountDayReport;
import org.hydrogen.state.mi.StateCompliancePackRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * The state's Count Day 10/30-day window risk audit, run over the students the person may see, and reduced to one line
 * per school: how many students are unmarked, in the 10/30-day return window, or missing prior attendance before the
 * return deadlines expire.
 *
 * <p>Only runs while it can matter: from Count Day itself until {@link #WINDOW_DAYS} days after (the longest return
 * window), and results are cached in memory for {@link #CACHE_TTL} (bounded to {@link #CACHE_MAX_ENTRIES} entries) so
 * Home refreshes do not rescan attendance on every request. The state's pack is found by
 * {@code (hydrogen.state-code, school year start)} in a registry built once; no pack for that state and year (or a
 * registry that failed to build) simply means no Count Day line, never an error on Home.
 */
final class CountDayTodoRule {

    static final Rule RULE = new Rule("count_day_eligibility_audit", "Count Day 10/30-day risk",
            "Students whose Count Day attendance is unmarked, in the 10/30-day return window, or missing prior attendance.",
            TodoSeverity.CRITICAL, null);

    /** Statuses of {@link CountDayReport.Status} that represent active 10/30-day risk. */
    static final List<String> FLAGGED = List.of(
            CountDayReport.Status.IN_WINDOW,
            CountDayReport.Status.NEEDS_PRIOR_ATTENDANCE,
            CountDayReport.Status.UNMARKED);

    /** Days after Count Day the line stays on Home: the state's 30-day return window plus a few days to finish. */
    static final int WINDOW_DAYS = 35;

    static final Duration CACHE_TTL = Duration.ofMinutes(5);
    static final int CACHE_MAX_ENTRIES = 256;

    private static final Logger log = LoggerFactory.getLogger(CountDayTodoRule.class);

    private final StateCompliancePackRegistry registry;
    private final String stateCode;
    private final Map<CacheKey, CacheEntry> cache = Collections.synchronizedMap(
            new LinkedHashMap<>(64, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<CacheKey, CacheEntry> eldest) {
                    return size() > CACHE_MAX_ENTRIES;
                }
            });

    CountDayTodoRule(StateCompliancePackRegistry registry, String stateCode) {
        this.registry = registry;
        this.stateCode = stateCode;
    }

    List<Finding> evaluate(DataSource ds, String districtSlug, HomeReach reach, PermissionScope countDayScope,
            long schoolYear, LocalDate today, List<Long> reachSchoolIds, Clock clock) {
        if (registry == null || reachSchoolIds.isEmpty() || countDayScope.isEmpty()) {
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

        List<Long> sortedSchools = reachSchoolIds.stream().distinct().sorted().toList();
        String filterKey = reach.studentFilter().sql() + "|" + reach.studentFilter().params();
        CacheKey cacheKey = new CacheKey(districtSlug, sortedSchools, countDay.get(), today, filterKey);
        Instant now = clock.instant();
        Map<Long, SchoolAudit> bySchool = cached(cacheKey, now);
        if (bySchool == null) {
            boolean unrestricted = countDayScope.districtWide() && reach.studentFilter().isUnrestricted();
            var input = new CountDayInputLoader(ds).load(countDay.get(), today, schoolYear, yearStart.get(),
                    sortedSchools, reach.studentFilter(), unrestricted);
            CountDayReport report = pack.get().countDayAuditor().audit(input);
            bySchool = summarizeBySchool(report, sortedSchools);
            cache.put(cacheKey, new CacheEntry(bySchool, now.plus(CACHE_TTL)));
        }
        return findings(countDayScope, countDay.get(), bySchool);
    }

    void clearCache() {
        cache.clear();
    }

    private Map<Long, SchoolAudit> cached(CacheKey key, Instant now) {
        CacheEntry entry = cache.get(key);
        if (entry == null) {
            return null;
        }
        if (!now.isBefore(entry.expiresAt())) {
            cache.remove(key, entry);
            return null;
        }
        return entry.bySchool();
    }

    private static Map<Long, SchoolAudit> summarizeBySchool(CountDayReport report, List<Long> reachSchoolIds) {
        Map<Long, Integer> totals = new LinkedHashMap<>();
        Map<Long, Map<String, Integer>> byStatus = new LinkedHashMap<>();
        Map<Long, LocalDate> earliestDeadlines = new LinkedHashMap<>();
        Set<Long> reachSet = new HashSet<>(reachSchoolIds);
        Set<String> seen = new HashSet<>();

        for (CountDayReport.Row row : report.rows()) {
            if (!FLAGGED.contains(row.status()) || !reachSet.contains(row.schoolId())
                    || !seen.add(row.schoolId() + "|" + row.studentId())) {
                continue; // a student with two enrollments at one school is one student
            }
            long schoolId = row.schoolId();
            totals.merge(schoolId, 1, Integer::sum);
            byStatus.computeIfAbsent(schoolId, k -> new LinkedHashMap<>()).merge(row.status(), 1, Integer::sum);
            LocalDate deadline = earliestDeadline(row);
            if (deadline != null) {
                earliestDeadlines.merge(schoolId, deadline, CountDayTodoRule::minDate);
            }
        }
        Map<Long, SchoolAudit> result = new LinkedHashMap<>();
        for (var entry : totals.entrySet()) {
            long schoolId = entry.getKey();
            result.put(schoolId, new SchoolAudit(
                    entry.getValue(),
                    Map.copyOf(byStatus.getOrDefault(schoolId, Map.of())),
                    earliestDeadlines.get(schoolId)));
        }
        return Map.copyOf(result);
    }

    private static LocalDate earliestDeadline(CountDayReport.Row row) {
        LocalDate best = null;
        for (CountDayReport.MissedClass missed : row.missedClasses()) {
            if (missed.deadline() != null
                    && (CountDayReport.MissedStatus.IN_WINDOW.equals(missed.status())
                            || CountDayReport.MissedStatus.NEEDS_PRIOR_ATTENDANCE.equals(missed.status()))) {
                best = minDate(best, missed.deadline());
            }
        }
        if (best == null && row.tenDayDeadline() != null) {
            best = row.tenDayDeadline();
        }
        return best;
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

    private static List<Finding> findings(PermissionScope countDayScope, LocalDate countDay,
            Map<Long, SchoolAudit> bySchool) {
        String suffix = ":" + countDay;
        List<Finding> findings = new ArrayList<>();
        if (countDayScope.districtWide()) {
            int total = bySchool.values().stream().mapToInt(SchoolAudit::flaggedCount).sum();
            if (total > 0) {
                Map<String, Integer> merged = new LinkedHashMap<>();
                LocalDate earliest = null;
                for (SchoolAudit audit : bySchool.values()) {
                    audit.byStatus().forEach((k, v) -> merged.merge(k, v, Integer::sum));
                    earliest = minDate(earliest, audit.earliestDeadline());
                }
                findings.add(new Finding(RULE, null, "district", total, RULE.href(), suffix,
                        detail(merged, earliest), TodoSeverity.CRITICAL, true));
            }
            return findings;
        }
        bySchool.entrySet().stream()
                .filter(e -> countDayScope.covers(e.getKey()) && e.getValue().flaggedCount() > 0)
                .sorted(Map.Entry.comparingByKey())
                .forEach(e -> findings.add(new Finding(RULE, e.getKey(), "s" + e.getKey(),
                        e.getValue().flaggedCount(), RULE.href(), suffix,
                        detail(e.getValue().byStatus(), e.getValue().earliestDeadline()),
                        TodoSeverity.CRITICAL, true)));
        return findings;
    }

    private static String detail(Map<String, Integer> statuses, LocalDate earliestDeadline) {
        List<String> parts = new ArrayList<>();
        add(parts, statuses, CountDayReport.Status.IN_WINDOW, "in return window");
        add(parts, statuses, CountDayReport.Status.NEEDS_PRIOR_ATTENDANCE, "need prior attendance");
        add(parts, statuses, CountDayReport.Status.UNMARKED, "unmarked on Count Day");
        String summary = String.join(", ", parts);
        if (earliestDeadline != null) {
            return summary.isEmpty()
                    ? "earliest return deadline " + earliestDeadline
                    : summary + "; earliest return deadline " + earliestDeadline;
        }
        return summary;
    }

    private static void add(List<String> parts, Map<String, Integer> statuses, String status, String words) {
        Integer count = statuses.get(status);
        if (count != null && count > 0) {
            parts.add(count + " " + words);
        }
    }

    /**
     * The latest Count Day on or before today that is still within {@link #WINDOW_DAYS}, sourced solely from
     * {@code dbo.calendar_days} ({@code day_type = 'count_day'}, district-wide or at a school in scope).
     */
    private static Optional<LocalDate> countDay(JdbcClient jdbc, long schoolYear, LocalDate today, List<Long> schoolIds) {
        List<java.sql.Date> dates = jdbc.sql("""
                        SELECT cd.calendar_date FROM dbo.calendar_days cd
                        WHERE cd.school_year_id = :sy AND cd.day_type = N'count_day'
                          AND cd.calendar_date <= :today AND cd.calendar_date >= :earliest
                          AND (cd.school_id IS NULL OR cd.school_id IN (:schools))""")
                .param("sy", schoolYear).param("today", today).param("earliest", today.minusDays(WINDOW_DAYS))
                .param("schools", schoolIds)
                .query(java.sql.Date.class).list();
        return dates.stream().filter(d -> d != null).map(java.sql.Date::toLocalDate)
                .filter(d -> !d.isAfter(today) && !d.isBefore(today.minusDays(WINDOW_DAYS)))
                .max(LocalDate::compareTo);
    }

    private record CacheKey(String districtSlug, List<Long> sortedSchoolIds, LocalDate countDay, LocalDate today,
            String filterKey) {}

    private record SchoolAudit(int flaggedCount, Map<String, Integer> byStatus, LocalDate earliestDeadline) {}

    private record CacheEntry(Map<Long, SchoolAudit> bySchool, Instant expiresAt) {}
}
