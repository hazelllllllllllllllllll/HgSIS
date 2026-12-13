package org.hydrogen.hub.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import org.hydrogen.hub.model.CountyAlert;
import org.hydrogen.hub.model.CountyDistrict;
import org.hydrogen.hub.model.CountyMetricPoint;
import org.hydrogen.hub.model.CountySnapshot;
import org.hydrogen.hub.repository.CountyMetricsRepository;
import org.hydrogen.hub.suppression.SmallCellSuppressor;
import org.hydrogen.hub.suppression.SuppressedCount;
import org.hydrogen.hub.suppression.SuppressionReason;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

class CountySummaryServiceTest {

    @Test
    void emptyRepositoryProducesCleanEmptySummary() {
        CountySummaryService service = new CountySummaryService(emptyRepo(), new SmallCellSuppressor());

        CountySummaryView summary = service.buildSummary();

        assertThat(summary.activeDistrictCount()).isZero();
        assertThat(summary.reportingDistrictCount()).isZero();
        assertThat(summary.suppressedDistrictCount()).isZero();
        assertThat(summary.countyTotalEnrollment().count()).isEqualTo(0);
        assertThat(summary.countyAttendanceRate().displayLabel()).isEqualTo("Not reported");
        assertThat(summary.countyGraduationRate().displayLabel()).isEqualTo("Not reported");
        assertThat(summary.districts()).isEmpty();
        assertThat(summary.alerts()).isEmpty();
    }

    @Test
    void nearHundredPercentChronicAbsenceIsSuppressedOnReadPathAndExcludedFromJson() {
        Instant now = Instant.parse("2026-12-13T09:00:00Z");
        CountyMetricsRepository repo = new CountyMetricsRepository() {
            @Override
            public List<CountyDistrict> findActiveDistricts() {
                return List.of(
                        new CountyDistrict("alpha", "Alpha Schools", "82001", true, now),
                        new CountyDistrict("beta", "Beta Academy", "82002", true, null));
            }

            @Override
            public List<CountySnapshot> findLatestSnapshots() {
                // 96/100 chronic absent -> complement is 4 (<10) -> must suppress even if stored unsuppressed!
                return List.of(new CountySnapshot(
                        1L, "alpha", "2026-27", LocalDate.of(2026, 12, 12), 100, 9100, 96, false, 8800, now));
            }

            @Override
            public List<CountyMetricPoint> findMetricSeries(String districtSlug, String metricKey) {
                return List.of();
            }

            @Override
            public List<CountyAlert> findActiveAlerts() {
                return List.of();
            }
        };

        CountySummaryService service = new CountySummaryService(repo, new SmallCellSuppressor());
        CountySummaryView summary = service.buildSummary();

        assertThat(summary.activeDistrictCount()).isEqualTo(2);
        assertThat(summary.reportingDistrictCount()).isEqualTo(1);
        assertThat(summary.districts().get(0).chronicAbsent().suppressed()).isTrue();
        assertThat(summary.districts().get(0).chronicAbsent().count()).isNull();
        assertThat(summary.districts().get(0).chronicAbsent().reason())
                .isEqualTo(SuppressionReason.RATE_SMALL_COMPLEMENT);
        assertThat(summary.districts().get(1).reported()).isFalse();

        // Jackson 3 serialization check: suppressed raw count (96) never appears in serialized JSON
        String json = new ObjectMapper().writeValueAsString(summary);
        assertThat(json).contains("\"displayLabel\":\"<10\"");
        assertThat(json).doesNotContain("\"count\":96");
    }

    @Test
    void subgroupBreakdownAppliesComplementarySuppressionOnLatestPeriod() {
        Instant now = Instant.parse("2026-12-13T09:00:00Z");
        LocalDate oldPeriod = LocalDate.of(2026, 11, 1);
        LocalDate latestPeriod = LocalDate.of(2026, 12, 1);
        CountyMetricsRepository repo = new CountyMetricsRepository() {
            @Override
            public List<CountyDistrict> findActiveDistricts() {
                return List.of();
            }

            @Override
            public List<CountySnapshot> findLatestSnapshots() {
                return List.of();
            }

            @Override
            public List<CountyMetricPoint> findMetricSeries(String districtSlug, String metricKey) {
                return List.of(
                        new CountyMetricPoint(1L, districtSlug, metricKey, "grade_09", oldPeriod, 30, 100, false, now),
                        new CountyMetricPoint(2L, districtSlug, metricKey, "grade_09", latestPeriod, 40, 200, false, now),
                        new CountyMetricPoint(3L, districtSlug, metricKey, "grade_10", latestPeriod, 5, 200, false, now),
                        new CountyMetricPoint(4L, districtSlug, metricKey, "grade_11", latestPeriod, 14, 200, false, now),
                        new CountyMetricPoint(5L, districtSlug, metricKey, "grade_12", latestPeriod, 28, 200, false, now));
            }

            @Override
            public List<CountyAlert> findActiveAlerts() {
                return List.of();
            }
        };

        CountySummaryService service = new CountySummaryService(repo, new SmallCellSuppressor());
        Map<String, SuppressedCount> breakdown =
                service.buildSuppressedSubgroupBreakdown("alpha", "chronic_absence");

        assertThat(breakdown.get("grade_09").suppressed()).isFalse();
        assertThat(breakdown.get("grade_10").suppressed()).isTrue();
        assertThat(breakdown.get("grade_10").reason()).isEqualTo(SuppressionReason.PRIMARY);
        assertThat(breakdown.get("grade_11").suppressed()).isTrue();
        assertThat(breakdown.get("grade_11").reason()).isEqualTo(SuppressionReason.COMPLEMENTARY);
        assertThat(breakdown.get("grade_12").suppressed()).isFalse();
    }

    private static CountyMetricsRepository emptyRepo() {
        return new CountyMetricsRepository() {
            @Override
            public List<CountyDistrict> findActiveDistricts() {
                return List.of();
            }

            @Override
            public List<CountySnapshot> findLatestSnapshots() {
                return List.of();
            }

            @Override
            public List<CountyMetricPoint> findMetricSeries(String districtSlug, String metricKey) {
                return List.of();
            }

            @Override
            public List<CountyAlert> findActiveAlerts() {
                return List.of();
            }
        };
    }
}
