package org.hydrogen.hub.service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.hydrogen.hub.model.CountyAlert;
import org.hydrogen.hub.model.CountyDistrict;
import org.hydrogen.hub.model.CountyMetricPoint;
import org.hydrogen.hub.model.CountySnapshot;
import org.hydrogen.hub.repository.CountyMetricsRepository;
import org.hydrogen.hub.service.CountySummaryView.AlertRow;
import org.hydrogen.hub.service.CountySummaryView.DistrictSummaryRow;
import org.hydrogen.hub.suppression.SmallCellSuppressor;
import org.hydrogen.hub.suppression.SuppressedCount;
import org.hydrogen.hub.suppression.SuppressedRate;

/**
 * Builds the aggregate county superintendent summary while re-enforcing {@link
 * SmallCellSuppressor} on every metric cell on the read path as defense-in-depth.
 */
public class CountySummaryService {

    private final CountyMetricsRepository repository;
    private final SmallCellSuppressor suppressor;

    public CountySummaryService(CountyMetricsRepository repository, SmallCellSuppressor suppressor) {
        this.repository = Objects.requireNonNull(repository, "repository");
        this.suppressor = Objects.requireNonNull(suppressor, "suppressor");
    }

    public CountySummaryView buildSummary() {
        List<CountyDistrict> districts = repository.findActiveDistricts().stream()
                .filter(CountyDistrict::active)
                .sorted(Comparator.comparing(CountyDistrict::displayName, String.CASE_INSENSITIVE_ORDER))
                .toList();

        Map<String, CountySnapshot> latestBySlug = new HashMap<>();
        for (CountySnapshot snapshot : repository.findLatestSnapshots()) {
            latestBySlug.putIfAbsent(snapshot.districtSlug(), snapshot);
        }

        Map<String, String> districtNames = new HashMap<>();
        for (CountyDistrict district : districts) {
            districtNames.put(district.slug(), district.displayName());
        }

        List<DistrictSummaryRow> rows = new ArrayList<>(districts.size());
        LocalDate latestDate = null;
        String schoolYear = null;
        int reportingCount = 0;
        int suppressedDistrictCount = 0;

        int enrollmentSum = 0;
        int visibleEnrollmentDistricts = 0;
        int chronicAbsentSum = 0;
        int visibleChronicDistricts = 0;
        long attendanceWeightedBpsSum = 0;
        int attendanceWeightTotal = 0;
        long graduationWeightedBpsSum = 0;
        int graduationWeightTotal = 0;

        for (CountyDistrict district : districts) {
            CountySnapshot snapshot = latestBySlug.get(district.slug());
            if (snapshot == null) {
                rows.add(new DistrictSummaryRow(
                        district.slug(),
                        district.displayName(),
                        district.districtCode(),
                        null,
                        null,
                        false,
                        false,
                        SuppressedCount.notReported(),
                        SuppressedRate.notReported(),
                        SuppressedCount.notReported(),
                        SuppressedRate.notReported(),
                        district.lastSnapshotAt()));
                continue;
            }

            reportingCount++;
            if (latestDate == null || snapshot.snapshotDate().isAfter(latestDate)) {
                latestDate = snapshot.snapshotDate();
                schoolYear = snapshot.schoolYear();
            }

            SuppressedCount enrollment =
                    suppressor.suppressCount(snapshot.totalEnrollment(), snapshot.totalEnrollment() == null);

            Integer visibleEnrollment = enrollment.suppressed() ? null : enrollment.count();

            SuppressedRate attendanceRate =
                    suppressor.suppressStoredRateBps(snapshot.attendanceRateBps(), visibleEnrollment, false);

            SuppressedCount chronicAbsent = suppressChronicAbsent(snapshot, enrollment);

            // Graduation rate MUST be suppressed against the senior graduation cohort size (NOT total
            // enrollment), so a large district with <10 graduating seniors never leaks student outcomes.
            SuppressedRate graduationRate = snapshot.graduationRateBps() == null
                    ? SuppressedRate.notReported()
                    : suppressor.suppressStoredRateBps(
                            snapshot.graduationRateBps(), snapshot.graduationCohortCount(), true);

            boolean anySuppressed = enrollment.suppressed()
                    || attendanceRate.suppressed()
                    || chronicAbsent.suppressed()
                    || graduationRate.suppressed();
            if (anySuppressed) {
                suppressedDistrictCount++;
            }

            // County totals include ONLY unsuppressed district cells so subtraction can never
            // reconstruct a suppressed district's count.
            if (!enrollment.suppressed() && enrollment.count() != null) {
                int weight = enrollment.count();
                enrollmentSum += weight;
                visibleEnrollmentDistricts++;
                if (!attendanceRate.suppressed() && attendanceRate.rateBps() != null && weight > 0) {
                    attendanceWeightedBpsSum += (long) attendanceRate.rateBps() * weight;
                    attendanceWeightTotal += weight;
                }
            }
            if (!graduationRate.suppressed()
                    && graduationRate.rateBps() != null
                    && snapshot.graduationCohortCount() != null
                    && snapshot.graduationCohortCount() > 0) {
                int cohortWeight = snapshot.graduationCohortCount();
                graduationWeightedBpsSum += (long) graduationRate.rateBps() * cohortWeight;
                graduationWeightTotal += cohortWeight;
            }
            if (!chronicAbsent.suppressed() && chronicAbsent.count() != null) {
                chronicAbsentSum += chronicAbsent.count();
                visibleChronicDistricts++;
            }

            rows.add(new DistrictSummaryRow(
                    district.slug(),
                    district.displayName(),
                    district.districtCode(),
                    snapshot.schoolYear(),
                    snapshot.snapshotDate(),
                    true,
                    anySuppressed,
                    enrollment,
                    attendanceRate,
                    chronicAbsent,
                    graduationRate,
                    district.lastSnapshotAt()));
        }

        SuppressedCount countyEnrollment = visibleEnrollmentDistricts == 0
                ? SuppressedCount.notReported()
                : suppressor.suppressCount(enrollmentSum);
        SuppressedCount countyChronicAbsent = visibleChronicDistricts == 0
                ? SuppressedCount.notReported()
                : suppressor.suppressCount(chronicAbsentSum);
        SuppressedRate countyAttendance = weightedRate(attendanceWeightedBpsSum, attendanceWeightTotal, false);
        SuppressedRate countyGraduation = weightedRate(graduationWeightedBpsSum, graduationWeightTotal, true);

        List<AlertRow> alerts = repository.findActiveAlerts().stream()
                .map(alert -> toAlertRow(alert, districtNames))
                .toList();

        return new CountySummaryView(
                schoolYear != null ? schoolYear : "Current",
                latestDate,
                districts.size(),
                reportingCount,
                suppressedDistrictCount,
                suppressor.threshold(),
                countyEnrollment,
                countyAttendance,
                countyChronicAbsent,
                countyGraduation,
                rows,
                alerts);
    }

    /**
     * Applies primary + complementary suppression across the latest subgroup breakdown for one
     * district and metric key.
     */
    public Map<String, SuppressedCount> buildSuppressedSubgroupBreakdown(String districtSlug, String metricKey) {
        List<CountyMetricPoint> series = repository.findMetricSeries(districtSlug, metricKey);
        if (series.isEmpty()) {
            return Map.of();
        }
        LocalDate latestPeriod = series.stream()
                .map(CountyMetricPoint::periodDate)
                .max(Comparator.naturalOrder())
                .orElseThrow();

        Map<String, Integer> rawSubgroups = new LinkedHashMap<>();
        Set<String> preSuppressed = new LinkedHashSet<>();
        for (CountyMetricPoint point : series) {
            if (!point.periodDate().equals(latestPeriod)) {
                continue;
            }
            if (point.suppressed() || point.numerator() == null) {
                rawSubgroups.put(point.subgroupKey(), null);
                preSuppressed.add(point.subgroupKey());
            } else {
                rawSubgroups.put(point.subgroupKey(), point.numerator());
            }
        }

        return suppressor.suppressBreakdown(rawSubgroups, preSuppressed);
    }

    private SuppressedCount suppressChronicAbsent(CountySnapshot snapshot, SuppressedCount enrollment) {
        if (enrollment.suppressed()) {
            return SuppressedCount.primary(suppressor.threshold());
        }
        SuppressedCount countResult =
                suppressor.suppressCount(snapshot.chronicAbsentCount(), snapshot.chronicAbsentSuppressed());
        if (countResult.suppressed()) {
            return countResult;
        }
        Integer total = enrollment.count();
        Integer chronic = countResult.count();
        if (total != null && chronic != null && chronic <= total) {
            SuppressedRate rateCheck = suppressor.suppressRate(chronic, total);
            if (rateCheck.suppressed()) {
                return new SuppressedCount(
                        true, null, "<" + suppressor.threshold(), rateCheck.reason());
            }
        }
        return countResult;
    }

    private SuppressedRate weightedRate(long weightedBpsSum, int weightTotal, boolean protectTraitComplement) {
        if (weightTotal == 0) {
            return SuppressedRate.notReported();
        }
        int avgBps = BigDecimal.valueOf(weightedBpsSum)
                .divide(BigDecimal.valueOf(weightTotal), 0, RoundingMode.HALF_UP)
                .intValueExact();
        return suppressor.suppressStoredRateBps(avgBps, weightTotal, protectTraitComplement);
    }

    private static AlertRow toAlertRow(CountyAlert alert, Map<String, String> districtNames) {
        String districtName = districtNames.getOrDefault(alert.districtSlug(), alert.districtSlug());
        return new AlertRow(
                alert.id(),
                alert.districtSlug(),
                districtName,
                alert.severity(),
                formatSeverity(alert.severity()),
                alert.category(),
                alert.summaryText(),
                alert.createdAt());
    }

    private static String formatSeverity(String severity) {
        return switch (severity.toLowerCase(Locale.ROOT)) {
            case "critical" -> "Critical";
            case "warning" -> "Warning";
            case "info" -> "Info";
            default -> severity;
        };
    }
}
