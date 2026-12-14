package org.hydrogen.worker.county;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Date;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import javax.sql.DataSource;
import org.hydrogen.worker.county.CountySmallCellSuppressor.SuppressedCount;
import org.hydrogen.worker.county.CountySmallCellSuppressor.SuppressedRate;
import org.hydrogen.worker.county.CountySnapshotPayload.SubgroupMetricPoint;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Computes strictly aggregate district metrics purely in SQL and applies {@link CountySmallCellSuppressor}
 * ({@code n < 10}) BEFORE returning a {@link CountySnapshotPayload}.
 *
 * <p>No individual student rows (names, SIS IDs, UICs, DOBs) are ever selected into Java memory.
 */
public class CountySnapshotAggregator {

    private static final BigDecimal TEN_THOUSAND = BigDecimal.valueOf(10_000);

    private final CountySmallCellSuppressor suppressor;
    private final Clock clock;

    public CountySnapshotAggregator() {
        this(new CountySmallCellSuppressor(), Clock.systemUTC());
    }

    public CountySnapshotAggregator(CountySmallCellSuppressor suppressor, Clock clock) {
        this.suppressor = Objects.requireNonNull(suppressor, "suppressor");
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    /** Checks {@code dbo.district_modules} to see whether this district opted into {@code county_hub}. */
    public boolean isCountyHubEnabled(DataSource ds) {
        Objects.requireNonNull(ds, "ds");
        Optional<Boolean> enabled = JdbcClient.create(ds)
                .sql("SELECT enabled FROM dbo.district_modules WHERE module_key = N'county_hub'")
                .query(Boolean.class)
                .optional();
        return enabled.orElse(false);
    }

    /**
     * Computes a PII-free, small-cell-suppressed aggregate {@link CountySnapshotPayload} for one district on
     * {@code snapshotDate}.
     */
    public CountySnapshotPayload aggregate(DataSource ds, String districtSlug, LocalDate snapshotDate) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(districtSlug, "districtSlug");
        Objects.requireNonNull(snapshotDate, "snapshotDate");

        JdbcClient jdbc = JdbcClient.create(ds);
        SchoolYearWindow year = resolveCurrentSchoolYear(jdbc, snapshotDate);

        // 1. Total active primary enrollment (aggregate COUNT only).
        int rawEnrollment = queryTotalEnrollment(jdbc);
        SuppressedCount enrollment = suppressor.suppressCount(rawEnrollment);

        // 2. Attendance rate (basis points) and chronic absenteeism (students missing >= 10% scheduled minutes).
        AttendanceAggregate att = queryAttendanceAggregate(jdbc, year, snapshotDate);
        SuppressedRate attendanceRate = enrollment.suppressed()
                ? SuppressedRate.hidden()
                : suppressor.suppressContinuousRateBps(att.attendanceRateBps(), att.evaluatedStudents());

        SuppressedCount chronicCount;
        SuppressedRate chronicRate;
        if (enrollment.suppressed()) {
            chronicCount = SuppressedCount.hidden();
            chronicRate = SuppressedRate.hidden();
        } else if (att.evaluatedStudents() == 0) {
            chronicCount = SuppressedCount.visible(0);
            chronicRate = SuppressedRate.notReported();
        } else {
            SuppressedCount countCheck = suppressor.suppressCount(att.chronicAbsentStudents());
            SuppressedRate rateCheck =
                    suppressor.suppressRate(att.chronicAbsentStudents(), att.evaluatedStudents(), true);
            if (countCheck.suppressed() || rateCheck.suppressed()) {
                chronicCount = SuppressedCount.hidden();
                chronicRate = SuppressedRate.hidden();
            } else {
                chronicCount = countCheck;
                chronicRate = rateCheck;
            }
        }

        // 3. Senior graduation cohort size & graduation rate (suppressed against cohort size, NEVER total enrollment!).
        GraduationAggregate grad = queryGraduationAggregate(jdbc, year);
        Integer gradCohortOut;
        boolean gradCohortSuppressed;
        Integer gradRateBpsOut;
        boolean gradRateSuppressed;
        if (grad.cohortCount() == 0) {
            gradCohortOut = null;
            gradCohortSuppressed = false;
            gradRateBpsOut = null;
            gradRateSuppressed = false;
        } else {
            SuppressedCount cohortCell = suppressor.suppressCount(grad.cohortCount());
            SuppressedRate gradRate = suppressor.suppressRate(grad.graduatedCount(), grad.cohortCount(), true);
            gradCohortSuppressed = cohortCell.suppressed();
            gradCohortOut = cohortCell.count();
            gradRateSuppressed = gradRate.suppressed();
            gradRateBpsOut = gradRate.rateBps();
        }

        // 4. Subgroup breakdowns (e.g. active SpEd plan counts by type, with primary + complementary suppression).
        List<SubgroupMetricPoint> subgroupPoints = buildSubgroupMetrics(jdbc, snapshotDate, rawEnrollment);

        return new CountySnapshotPayload(
                CountySnapshotPayload.CURRENT_SCHEMA_VERSION,
                districtSlug,
                year.name(),
                snapshotDate,
                enrollment.count(),
                enrollment.suppressed(),
                attendanceRate.rateBps(),
                attendanceRate.suppressed(),
                chronicCount.count(),
                chronicCount.suppressed(),
                chronicRate.rateBps(),
                gradCohortOut,
                gradCohortSuppressed,
                gradRateBpsOut,
                gradRateSuppressed,
                suppressor.threshold(),
                subgroupPoints,
                Instant.now(clock));
    }

    private record SchoolYearWindow(Long id, String name, LocalDate startsOn, LocalDate endsOn) {
        int graduationYear() {
            return endsOn.getYear();
        }
    }

    private record AttendanceAggregate(int evaluatedStudents, Integer attendanceRateBps, int chronicAbsentStudents) {}

    private record GraduationAggregate(int cohortCount, int graduatedCount) {}

    private SchoolYearWindow resolveCurrentSchoolYear(JdbcClient jdbc, LocalDate snapshotDate) {
        Optional<SchoolYearWindow> current = jdbc.sql("""
                        SELECT TOP 1 id, name, starts_on, ends_on
                        FROM dbo.school_years
                        WHERE is_current = 1
                        ORDER BY id DESC
                        """)
                .query((rs, n) -> new SchoolYearWindow(
                        rs.getLong("id"),
                        rs.getString("name"),
                        rs.getDate("starts_on").toLocalDate(),
                        rs.getDate("ends_on").toLocalDate()))
                .optional();
        if (current.isPresent()) {
            return current.get();
        }
        int startYear = snapshotDate.getMonthValue() >= 7 ? snapshotDate.getYear() : snapshotDate.getYear() - 1;
        String label = startYear + "-" + String.format("%02d", (startYear + 1) % 100);
        return new SchoolYearWindow(null, label, LocalDate.of(startYear, 7, 1), LocalDate.of(startYear + 1, 6, 30));
    }

    private int queryTotalEnrollment(JdbcClient jdbc) {
        Integer count = jdbc.sql("""
                        SELECT COUNT(DISTINCT e.student_id)
                        FROM dbo.enrollments e
                        WHERE e.is_primary = 1
                          AND e.end_date IS NULL
                        """)
                .query(Integer.class)
                .single();
        return count == null ? 0 : count;
    }

    private AttendanceAggregate queryAttendanceAggregate(
            JdbcClient jdbc, SchoolYearWindow year, LocalDate snapshotDate) {
        return jdbc.sql("""
                        WITH per_student AS (
                            SELECT da.student_id,
                                   SUM(CAST(da.minutes_present AS BIGINT)) AS total_present,
                                   SUM(CAST(da.minutes_scheduled AS BIGINT)) AS total_scheduled,
                                   AVG(CAST(da.attendance_ratio AS DECIMAL(9,6))) AS avg_ratio
                            FROM dbo.daily_attendances da
                            WHERE da.attendance_date >= ?
                              AND da.attendance_date <= ?
                              AND da.daily_status <> N'not_in_session'
                            GROUP BY da.student_id
                        )
                        SELECT COUNT(*) AS evaluated_students,
                               ISNULL(SUM(total_present), 0) AS sum_present,
                               ISNULL(SUM(total_scheduled), 0) AS sum_scheduled,
                               AVG(avg_ratio) AS overall_avg_ratio,
                               ISNULL(SUM(CASE
                                   WHEN (total_scheduled > 0 AND total_present * 10 < total_scheduled * 9)
                                     OR (total_scheduled = 0 AND avg_ratio < 0.900000)
                                   THEN 1 ELSE 0 END), 0) AS chronic_absent_students
                        FROM per_student
                        """)
                .params(Date.valueOf(year.startsOn()), Date.valueOf(snapshotDate))
                .query((rs, n) -> {
                    int evaluated = rs.getInt("evaluated_students");
                    long sumPresent = rs.getLong("sum_present");
                    long sumScheduled = rs.getLong("sum_scheduled");
                    BigDecimal avgRatio = rs.getBigDecimal("overall_avg_ratio");
                    int chronic = rs.getInt("chronic_absent_students");

                    Integer rateBps = null;
                    if (evaluated > 0) {
                        if (sumScheduled > 0) {
                            rateBps = BigDecimal.valueOf(sumPresent)
                                    .multiply(TEN_THOUSAND)
                                    .divide(BigDecimal.valueOf(sumScheduled), 0, RoundingMode.HALF_UP)
                                    .intValueExact();
                        } else if (avgRatio != null) {
                            rateBps = avgRatio.multiply(TEN_THOUSAND)
                                    .setScale(0, RoundingMode.HALF_UP)
                                    .intValueExact();
                        }
                        if (rateBps != null) {
                            rateBps = Math.max(0, Math.min(10_000, rateBps));
                        }
                    }
                    return new AttendanceAggregate(evaluated, rateBps, chronic);
                })
                .single();
    }

    private GraduationAggregate queryGraduationAggregate(JdbcClient jdbc, SchoolYearWindow year) {
        return jdbc.sql("""
                        WITH cohort AS (
                            SELECT s.id AS student_id,
                                   CASE
                                       WHEN LOWER(s.status) = N'graduated' THEN 1
                                       WHEN EXISTS (
                                           SELECT 1 FROM dbo.enrollments e
                                           WHERE e.student_id = s.id
                                             AND (LOWER(e.status) = N'graduated'
                                                  OR UPPER(ISNULL(e.exit_code, N'')) IN (N'01', N'02', N'03', N'04', N'05', N'06', N'GRAD'))
                                       ) THEN 1
                                       ELSE 0
                                   END AS graduated
                            FROM dbo.students s
                            WHERE s.graduation_cohort_year = ?
                               OR (s.graduation_cohort_year IS NULL AND s.grade_level = N'12')
                        )
                        SELECT COUNT(*) AS cohort_count,
                               ISNULL(SUM(graduated), 0) AS graduated_count
                        FROM cohort
                        """)
                .param(year.graduationYear())
                .query((rs, n) -> new GraduationAggregate(
                        rs.getInt("cohort_count"),
                        rs.getInt("graduated_count")))
                .single();
    }

    private record SupportPlanPartition(int totalEnrollment, int iep, int plan504Only) {
        int generalEd() {
            return totalEnrollment - iep - plan504Only;
        }
    }

    /**
     * One mutually exclusive partition of open primary enrollments: {@code iep}, {@code plan_504_only} (a 504 plan and
     * no IEP), and {@code general_ed}, so {@code iep + plan_504_only + general_ed == total_enrollment} and every
     * numerator is at most the denominator. Plans of students without an open primary enrollment never count.
     */
    private SupportPlanPartition querySupportPlanPartition(JdbcClient jdbc) {
        return jdbc.sql("""
                        WITH enrolled AS (
                            SELECT DISTINCT e.student_id
                            FROM dbo.enrollments e
                            WHERE e.is_primary = 1
                              AND e.end_date IS NULL
                        ),
                        classified AS (
                            SELECT en.student_id,
                                   CASE WHEN EXISTS (
                                       SELECT 1 FROM dbo.support_plans sp
                                       WHERE sp.student_id = en.student_id
                                         AND sp.status = N'active' AND sp.plan_type = N'iep') THEN 1 ELSE 0 END AS has_iep,
                                   CASE WHEN EXISTS (
                                       SELECT 1 FROM dbo.support_plans sp
                                       WHERE sp.student_id = en.student_id
                                         AND sp.status = N'active' AND sp.plan_type = N'plan_504') THEN 1 ELSE 0 END AS has_504
                            FROM enrolled en
                        )
                        SELECT COUNT(*) AS total_enrollment,
                               ISNULL(SUM(CASE WHEN has_iep = 1 THEN 1 ELSE 0 END), 0) AS iep_count,
                               ISNULL(SUM(CASE WHEN has_iep = 0 AND has_504 = 1 THEN 1 ELSE 0 END), 0) AS plan_504_only_count
                        FROM classified
                        """)
                .query((rs, n) -> new SupportPlanPartition(
                        rs.getInt("total_enrollment"),
                        rs.getInt("iep_count"),
                        rs.getInt("plan_504_only_count")))
                .single();
    }

    private List<SubgroupMetricPoint> buildSubgroupMetrics(
            JdbcClient jdbc, LocalDate snapshotDate, int rawEnrollment) {
        if (rawEnrollment == 0) {
            return List.of();
        }
        SupportPlanPartition partition = querySupportPlanPartition(jdbc);
        int denominator = partition.totalEnrollment();

        Map<String, Integer> rawBreakdown = new LinkedHashMap<>();
        rawBreakdown.put("iep", partition.iep());
        rawBreakdown.put("plan_504_only", partition.plan504Only());
        rawBreakdown.put("general_ed", partition.generalEd());

        // Apply primary + complementary suppression across the partition BEFORE leaving the district!
        Map<String, SuppressedCount> suppressed = suppressor.suppressBreakdown(rawBreakdown);
        boolean denSuppressed = suppressor.suppressCount(denominator).suppressed();

        List<SubgroupMetricPoint> points = new ArrayList<>(suppressed.size());
        for (Map.Entry<String, SuppressedCount> entry : suppressed.entrySet()) {
            SuppressedCount cell = entry.getValue();
            boolean hide = cell.suppressed() || denSuppressed;
            points.add(new SubgroupMetricPoint(
                    "support_plan_distribution",
                    entry.getKey(),
                    snapshotDate,
                    hide ? null : cell.count(),
                    hide ? null : denominator,
                    hide));
        }
        return points;
    }
}
